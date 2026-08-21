"""
tello.py — 异步 UDP 驱动，适配 DJI Tello / Tello EDU / RoboMaster TT (RMTT)

协议要点（与官方 SDK 一致）:
  - 命令通道 : UDP 8889  发送文本指令, 回复 "ok" / "error" / 查询值
  - 状态通道 : UDP 8890  无人机周期推送 "key:value; key:value; ..." 状态串
  - 视频流   : UDP 11111 streamon 后推送 H.264 裸流（由 server.py 解码）

首次连接必须先发送 "command" 进入 SDK 模式。
"""
from __future__ import annotations

import asyncio
import os
import time
from dataclasses import dataclass, field
from typing import Callable, Dict, Optional

# 默认真机地址；本机联调模拟器时可设环境变量 RMTT_DRONE_IP=127.0.0.1
DEFAULT_DRONE_IP = os.environ.get("RMTT_DRONE_IP", "192.168.10.1")

CMD_PORT = 8889
STATE_PORT = 8890
VIDEO_PORT = 11111


@dataclass
class TelloState:
    """最近一次状态帧（全部原始键值 + 时间戳）"""
    raw: str = ""
    data: Dict[str, float] = field(default_factory=dict)
    timestamp: float = 0.0

    def update(self, raw: str) -> None:
        self.raw = raw
        self.timestamp = time.time()
        for chunk in raw.split(";"):
            chunk = chunk.strip()
            if ":" not in chunk:
                continue
            k, _, v = chunk.partition(":")
            try:
                self.data[k.strip()] = float(v)
            except ValueError:
                pass


class TelloRMTT:
    """
    用法::

        tello = TelloRMTT()
        await tello.start()                 # 绑定端口并监听
        resp = await tello.command("command")   # 进入 SDK 模式
        resp = await tello.command("battery?")
    """

    def __init__(self,
                 drone_ip: str = DEFAULT_DRONE_IP,
                 on_state: Optional[Callable[[TelloState], None]] = None,
                 command_timeout: float = 7.0):
        self.drone_ip = drone_ip
        self.on_state = on_state
        self.command_timeout = command_timeout

        self.state = TelloState()
        self.connected = False          # 已收到 "ok" (SDK 握手成功)
        self.last_cmd_resp: str = ""

        self._transport: Optional[asyncio.DatagramTransport] = None
        self._state_transport: Optional[asyncio.DatagramTransport] = None
        self._pending: Dict[asyncio.Future, str] = {}
        self._cmd_queue: asyncio.Queue = asyncio.Queue(maxsize=32)
        self._worker: Optional[asyncio.Task] = None
        self._rc_last = (0, 0, 0, 0)
        self._rc_stamp = 0.0

    # ------------------------------------------------------------------ 启停

    async def start(self) -> None:
        loop = asyncio.get_running_loop()
        self._transport, _ = await loop.create_datagram_endpoint(
            lambda _ip=self.drone_ip: _CmdProtocol(self),
            remote_addr=(self.drone_ip, CMD_PORT))
        # 状态监听绑定本机 8890
        self._state_transport, _ = await loop.create_datagram_endpoint(
            lambda: _StateProtocol(self), local_addr=("0.0.0.0", STATE_PORT))
        if self._worker is None or self._worker.done():
            self._worker = asyncio.create_task(self._command_worker())

    async def stop(self, emergency_on_stop: bool = True) -> None:
        if self._worker and not self._worker.done():
            self._worker.cancel()
        try:
            if emergency_on_stop and self.connected:
                await asyncio.wait_for(self.send_command("emergency"), timeout=2.0)
        except Exception:
            pass
        self.connected = False
        for t in (self._transport, self._state_transport):
            try:
                if t:
                    t.close()
            except Exception:
                pass
        self._transport = self._state_transport = None

    # ------------------------------------------------------------------ 指令

    async def send_command(self, cmd: str, timeout: Optional[float] = None) -> str:
        """发送一条指令并等待回复文本。"""
        if self._transport is None:
            raise ConnectionError("UDP 未启动")
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        cmd = cmd.strip()
        self._pending[fut] = cmd
        self._transport.sendto(cmd.encode("utf-8"))
        try:
            return await asyncio.wait_for(fut, timeout or self.command_timeout)
        finally:
            self._pending.pop(fut, None)

    async def command(self, cmd: str) -> str:
        """对外主入口：进入 SDK 模式后的一切指令。"""
        return await self.send_command(cmd)

    async def rc(self, a: int, b: int, c: int, d: int) -> None:
        """摇杆指令限频 ~20Hz，避免刷爆命令队列。"""
        now = time.time()
        if now - self._rc_stamp < 0.05 and (a, b, c, d) == self._rc_last:
            return
        self._rc_stamp = now
        self._rc_last = (a, b, c, d)
        try:
            self._cmd_queue.put_nowait(("rc", f"rc {a} {b} {c} {d}"))
        except asyncio.QueueFull:
            pass

    async def _command_worker(self) -> None:
        while True:
            kind, cmd = await self._cmd_queue.get()
            try:
                await self.send_command(cmd, timeout=2.0)
            except asyncio.TimeoutError:
                pass
            except Exception:
                pass
            await asyncio.sleep(0.03)

    def _feed_response(self, data: bytes) -> None:
        text = data.decode("utf-8", errors="replace").strip()
        if not text:
            return
        self.last_cmd_resp = text
        if text.lower().startswith("ok"):
            if not self.connected:
                self.connected = True
        elif "error" in text.lower() and "EscapeKey" in text:
            # Tello 在某些固件下会主动推 EscapeKey 错误，忽略即可
            return
        # FIFO：一条回复只唤醒最早的等待指令（与真机串行应答一致）
        for fut in list(self._pending.keys()):
            if not fut.done():
                self._pending.pop(fut, None)
                fut.set_result(text)
                break

    # ------------------------------------------------------------------ 便捷查询

    async def handshake(self) -> Dict[str, str]:
        """进入 SDK 模式并抓取基础信息。command 失败则快速返回。"""
        out: Dict[str, str] = {}
        try:
            out["command"] = await self.send_command("command", timeout=3.5)
        except Exception as exc:
            out["command"] = "<no-response>"
            out["error"] = f"无法连接 {self.drone_ip}:8889（{exc.__class__.__name__}），请确认电脑已接入无人机WiFi"
            return out

        async def ask(q: str) -> tuple:
            try:
                return q, await self.send_command(q, timeout=3.0)
            except Exception:
                return q, "<no-response>"

        for q, r in await asyncio.gather(ask("sdk?"), ask("sn?"), ask("battery?")):
            out[q] = r
        return out


class _CmdProtocol(asyncio.DatagramProtocol):
    def __init__(self, tello: TelloRMTT):
        self.tello = tello

    def connection_made(self, transport): pass

    def datagram_received(self, data: bytes, addr):
        self.tello._feed_response(data)

    def error_received(self, exc): pass


class _StateProtocol(asyncio.DatagramProtocol):
    def __init__(self, tello: TelloRMTT):
        self.tello = tello

    def datagram_received(self, data: bytes, addr):
        try:
            self.tello.state.update(data.decode("utf-8", errors="replace"))
            if self.tello.on_state:
                self.tello.on_state(self.tello.state)
        except Exception:
            pass
