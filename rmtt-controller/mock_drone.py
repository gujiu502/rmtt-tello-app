"""
mock_drone.py — 虚拟 RMTT/Tello，用于没有真机时测试上位机。

模拟内容:
  - UDP 8889: 回复 ok / 查询值 / error(非法指令)，支持 takeoff/land/rc/streamon 等
  - UDP 8890: 每 100ms 向「最后发命令的客户端」的 8890 端口推送状态串
    （与真机行为一致：状态发到客户端 IP:8890）

用法: python mock_drone.py   （Ctrl+C 退出）
"""
from __future__ import annotations

import asyncio
import math
import random
import time

CMD_PORT, STATE_PORT = 8889, 8890


class MockDrone:
    def __init__(self):
        self.flying = False
        self.battery = 87.0
        self.height = 0.0
        self.t0 = time.time()
        self.speed = 50
        self.rc = (0, 0, 0, 0)

    # ---------------- 命令处理 ----------------
    def handle(self, cmd: str) -> str | None:
        low = cmd.strip().lower()
        ok = "ok"

        if low == "command":
            return ok
        if low == "takeoff":
            self.flying = True
            self.height = random.uniform(8, 12)
            return ok
        if low in ("land", "palm land", "emergency"):
            self.flying = False
            self.height = 0
            return ok
        if low.startswith("rc "):
            try:
                _, a, b, c, d = low.split()
                self.rc = tuple(int(x) for x in (a, b, c, d))
                return ok
            except ValueError:
                return "error"
        if low == "streamon":
            print("[mock] streamon（本模拟器不输出视频流）")
            return ok
        if low == "streamoff":
            return ok
        if low.startswith("speed ") and not low.endswith("?"):
            try:
                self.speed = max(10, min(100, int(low.split()[1])))
                return ok
            except (ValueError, IndexError):
                return "error"
        if low == "battery?":
            return str(int(self.battery))
        if low == "time?":
            return str(int(time.time() - self.t0)) if self.flying else "0"
        if low == "height?":
            return str(int(self.height))
        if low == "speed?":
            return str(self.speed)
        if low == "wifi?":
            return "-50"
        if low == "sdk?":
            return "30.10.2014"
        if low == "sn?":
            return "MOCKSN0000000TT1"
        if low == "temp?":
            return "55-62"
        if low == "attitude?":
            return f"{random.uniform(-2,2):.1f},{random.uniform(-2,2):.1f},{random.uniform(-5,5):.1f}"
        if low == "barometer?":
            return f"{101.2 + self.height/100:.2f}"
        if low == "tof?":
            return str(int(self.height * 10) + 5)
        if low.startswith("ext "):
            print(f"[mock] EXT -> {cmd.strip()}")
            return ok
        if low.startswith(("up ", "down ", "left ", "right ", "forward ", "back ",
                           "cw ", "ccw ", "flip ", "go ", "curve ", "jump ",
                           "ap ", "wifi ")):
            if low.startswith("up "):
                self.height += int(low.split()[1])
            if low.startswith("down "):
                self.height = max(0, self.height - int(low.split()[1]))
            return ok
        return "error"

    # ---------------- 状态串 ----------------
    def state_string(self) -> str:
        t = time.time() - self.t0
        pitch = math.sin(t / 2) * 1.5
        roll = math.cos(t / 2.7) * 1.5
        yaw = (t * 7) % 360
        tof = int(self.height * 10) + 5
        return (
            f"mid:-1;x:0;y:0;z:0;mpry:{pitch:.1f},{roll:.1f},{yaw:.1f};"
            f"pitch:{pitch:.1f};roll:{roll:.1f};yaw:{yaw:.1f};"
            f"vgx:{self.rc[0]};vgy:{self.rc[1]};vgz:{self.rc[2]};"
            f"templ:{random.randint(52,58)};temph:{random.randint(60,66)};"
            f"tof:{tof};h:{int(self.height)};"
            f"bat:{int(self.battery)};baro:{101.2 + self.height/100:.2f};"
            f"time:{int(t) if self.flying else 0};agx:0.0;agy:0.0;agz:0.0;"
        )


async def main() -> None:
    md = MockDrone()
    loop = asyncio.get_running_loop()
    peer: dict = {}

    class CmdProto(asyncio.DatagramProtocol):
        def connection_made(self, transport):
            self.transport = transport
            print(f"[mock] 命令端口就绪 :{CMD_PORT}（等待上位机…）")

        def datagram_received(self, data, addr):
            peer["addr"] = addr
            cmd = data.decode("utf-8", errors="replace").strip()
            resp = md.handle(cmd)
            print(f"[mock] <- {addr[0]}:{addr[1]} '{cmd}' -> {resp}")
            if resp is not None:
                self.transport.sendto(resp.encode(), addr)

    transport, _ = await loop.create_datagram_endpoint(CmdProto, local_addr=("0.0.0.0", CMD_PORT))

    async def state_loop():
        while True:
            addr = peer.get("addr")
            if addr:
                try:
                    # 与真机一致：状态发到客户端 IP:8890
                    transport.sendto(md.state_string().encode(), (addr[0], STATE_PORT))
                except Exception:
                    pass
            if md.flying:
                md.battery = max(5.0, md.battery - 0.005)
                md.height = max(0.0, min(300.0, md.height + md.rc[2] * 0.002))
            await asyncio.sleep(0.1)

    print("[mock] 状态将推送到客户端 :8890")
    await state_loop()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        print("\n[mock] 已退出")
