"""
server.py — RMTT/Tello 上位机服务

  - WebSocket /ws        : 双向 JSON（连接/指令/摇杆/状态推送）
  - GET     /video.mjpg  : MJPEG 实时视频（由 UDP 11111 的 H.264 解码而来）
  - GET/POST /api/wifi/* : 电脑接入无人机 WiFi（netsh）
  - GET     /            : 控制台网页（web/index.html）

启动: python server.py   默认 http://127.0.0.1:8000
"""
from __future__ import annotations

import asyncio
import json
import os
import threading
import time
from typing import Optional, Set

from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

import tello
import wifi_helper

try:
    import av  # PyAV — H.264 解码
    HAS_AV = True
except ImportError:
    HAS_AV = False

try:
    import cv2
    HAS_CV2 = True
except ImportError:
    HAS_CV2 = False

BASE = os.path.dirname(os.path.abspath(__file__))
HOST, PORT = "127.0.0.1", 8000

app = FastAPI(title="RMTT Controller")


# ======================================================================
# 视频流：后台线程解码 H.264 -> 最新 JPEG 帧
# ======================================================================
class VideoStreamer:
    UDP_URL = "udp://0.0.0.0:11111?overrun_nonfatal=1&fifo_size=5000000&buffer_size=1000000"

    def __init__(self) -> None:
        self.running = False
        self.jpeg: Optional[bytes] = None
        self.fps = 0.0
        self._thread: Optional[threading.Thread] = None
        self._stop = threading.Event()
        self._frame_count = 0
        self._fps_stamp = time.time()

    def start(self) -> bool:
        if self.running:
            return True
        if not HAS_AV:
            print("[video] 未安装 PyAV，无法解码视频 (pip install av)")
            return False
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, daemon=True, name="video")
        self._thread.start()
        return True

    def stop(self) -> None:
        self._stop.set()
        self.running = False

    def _loop(self) -> None:
        print(f"[video] 打开 {self.UDP_URL}")
        self.running = True
        container = None
        try:
            container = av.open(self.UDP_URL, timeout=10)
            stream = container.streams.video[0]
            for frame in container.decode(stream):
                if self._stop.is_set():
                    break
                img = frame.to_ndarray(format="bgr24")
                ok, buf = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 80])
                if ok:
                    self.jpeg = buf.tobytes()
                    self._frame_count += 1
                    now = time.time()
                    if now - self._fps_stamp >= 1.0:
                        self.fps = self._frame_count / (now - self._fps_stamp)
                        self._frame_count = 0
                        self._fps_stamp = now
        except Exception as exc:  # noqa: BLE001
            print(f"[video] 结束: {exc.__class__.__name__}: {exc}")
        finally:
            if container:
                try:
                    container.close()
                except Exception:
                    pass
            self.running = False
            print("[video] 线程退出")

    def placeholder(self) -> bytes:
        import numpy as np
        img = np.zeros((360, 640, 3), dtype=np.uint8)
        msg = "No video signal - press [streamon]".encode()
        if HAS_CV2:
            cv2.putText(img, "No video signal", (150, 170),
                        cv2.FONT_HERSHEY_SIMPLEX, 1.1, (80, 80, 80), 2)
            cv2.putText(img, "send streamon first", (185, 210),
                        cv2.FONT_HERSHEY_SIMPLEX, 0.7, (60, 60, 60), 1)
        ok, buf = cv2.imencode(".jpg", img)
        return buf.tobytes() if ok else b""


video = VideoStreamer()

PLACEHOLDER = None  # lazy


# ======================================================================
# 无人机驱动（单实例）
# ======================================================================
tello_client: Optional[tello.TelloRMTT] = None
clients: Set[WebSocket] = set()
flying = False
last_activity = time.time()


async def broadcast(payload: dict) -> None:
    dead = []
    text = json.dumps(payload, ensure_ascii=False)
    for ws in list(clients):
        try:
            await ws.send_text(text)
        except Exception:
            dead.append(ws)
    for ws in dead:
        clients.discard(ws)


def _on_state(state: tello.TelloState) -> None:  # 线程回调里只做记录
    pass


async def state_pusher() -> None:
    while True:
        if tello_client is not None and tello_client.state.timestamp > 0 and clients:
            fresh = time.time() - tello_client.state.timestamp < 3.0
            await broadcast({
                "type": "state",
                "data": tello_client.state.data if fresh else {},
                "raw": tello_client.state.raw if fresh else "",
                "ts": tello_client.state.timestamp,
            })
        await asyncio.sleep(0.2)


@app.on_event("startup")
async def _startup() -> None:
    asyncio.create_task(state_pusher())


@app.on_event("shutdown")
async def _shutdown() -> None:
    global tello_client
    video.stop()
    if tello_client is not None:
        await tello_client.stop(emergency_on_stop=flying)
        tello_client = None


# ======================================================================
# REST
# ======================================================================
@app.get("/")
async def index():
    return FileResponse(os.path.join(BASE, "web", "index.html"))


@app.get("/api/health")
async def health():
    return {"ok": True, "drone": tello_client is not None and tello_client.connected,
            "video": video.running, "fps": round(video.fps, 1)}


@app.get("/api/wifi/scan")
async def wifi_scan():
    ssids = wifi_helper.scan_networks()
    return {"ssids": ssids, "drone_ssids": wifi_helper.find_drone_ssids(ssids),
            "current": wifi_helper.current_ssid()}


class SsidBody(BaseModel):
    ssid: str


@app.post("/api/wifi/connect")
async def wifi_connect(body: SsidBody):
    ok, msg = wifi_helper.connect_ssid(body.ssid.strip())
    return {"ok": ok, "msg": msg}


@app.post("/api/wifi/disconnect")
async def wifi_disconnect():
    ok, msg = wifi_helper.disconnect_all()
    return {"ok": ok, "msg": msg}


@app.get("/video.mjpg")
async def video_mjpg():
    boundary = "rmttframe"

    async def gen():
        global PLACEHOLDER
        while True:
            jpg = video.jpeg
            if jpg is None:
                if PLACEHOLDER is None:
                    PLACEHOLDER = video.placeholder()
                jpg = PLACEHOLDER
            head = ("--" + boundary + "\r\n"
                    "Content-Type: image/jpeg\r\n"
                    "Content-Length: " + str(len(jpg)) + "\r\n\r\n").encode()
            yield head + jpg + b"\r\n"
            await asyncio.sleep(1 / 30)

    return StreamingResponse(gen(), media_type=f"multipart/x-mixed-replace; boundary={boundary}")


# ======================================================================
# WebSocket 控制通道
# ======================================================================
async def do_connect() -> dict:
    global tello_client, flying
    if tello_client is None:
        tello_client = tello.TelloRMTT(on_state=_on_state)
        await tello_client.start()
    try:
        info = await tello_client.handshake()
        ok = info.get("command", "").lower().startswith("ok")
        await broadcast({"type": "conn", "connected": ok, "info": info})
        return {"ok": ok, "info": info}
    except Exception as exc:  # noqa: BLE001
        msg = f"{exc.__class__.__name__}: {exc}"
        await broadcast({"type": "conn", "connected": False, "info": {"error": msg}})
        return {"ok": False, "info": {"error": msg}}


async def do_cmd(cmd: str) -> dict:
    global flying
    if tello_client is None:
        return {"type": "resp", "cmd": cmd, "resp": "<未启动 UDP，请先连接>"}
    low = cmd.strip().lower()
    if low in ("takeoff",):
        flying = True
    elif low in ("land", "palm land", "emergency"):
        flying = False
    try:
        resp = await tello_client.command(cmd)
    except asyncio.TimeoutError:
        resp = "<超时无回复>"
    except Exception as exc:  # noqa: BLE001
        resp = f"<{exc.__class__.__name__}>"
    return {"type": "resp", "cmd": cmd, "resp": resp}


@app.websocket("/ws")
async def ws_endpoint(ws: WebSocket):
    global last_activity
    await ws.accept()
    clients.add(ws)
    try:
        await ws.send_text(json.dumps({
            "type": "hello",
            "connected": bool(tello_client and tello_client.connected),
            "video": video.running,
            "has_av": HAS_AV,
        }, ensure_ascii=False))
        while True:
            raw = await ws.receive_text()
            last_activity = time.time()
            try:
                msg = json.loads(raw)
            except json.JSONDecodeError:
                continue
            mtype = msg.get("type")

            if mtype == "connect":
                res = await do_connect()
                await ws.send_text(json.dumps({"type": "connect_result", **res}, ensure_ascii=False))

            elif mtype == "disconnect":
                if tello_client is not None:
                    await tello_client.stop(emergency_on_stop=flying)
                await broadcast({"type": "conn", "connected": False, "info": {}})

            elif mtype == "cmd":
                out = await do_cmd(str(msg.get("cmd", "")))
                if str(msg.get("cmd", "")).strip().lower() == "streamon":
                    await asyncio.sleep(0.3)
                    video.start()
                    out["video"] = video.running
                elif str(msg.get("cmd", "")).strip().lower() == "streamoff":
                    video.stop()
                    out["video"] = False
                await ws.send_text(json.dumps(out, ensure_ascii=False))

            elif mtype == "rc":
                if tello_client is not None and tello_client.connected:
                    try:
                        a = max(-100, min(100, int(msg.get("a", 0))))
                        b = max(-100, min(100, int(msg.get("b", 0))))
                        c = max(-100, min(100, int(msg.get("c", 0))))
                        d = max(-100, min(100, int(msg.get("d", 0))))
                        await tello_client.rc(a, b, c, d)
                    except (ValueError, TypeError):
                        pass

            elif mtype == "ping":
                await ws.send_text('{"type":"pong"}')
    except WebSocketDisconnect:
        pass
    finally:
        clients.discard(ws)
        # 最后一个客户端离开时归零摇杆，防止无人机漂移
        if not clients and tello_client is not None and tello_client.connected:
            try:
                await tello_client.rc(0, 0, 0, 0)
            except Exception:
                pass


# 静态资源（style.css / app.js）
app.mount("/static", StaticFiles(directory=os.path.join(BASE, "web")), name="static")


if __name__ == "__main__":
    import uvicorn
    print(f"RMTT 控制台: http://{HOST}:{PORT}")
    uvicorn.run(app, host=HOST, port=PORT, log_level="info")
