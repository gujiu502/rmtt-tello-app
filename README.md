# RMTT Tello Controller

RoboMaster TT / Tello EDU 开源上位机复刻：

- `rmtt-controller/` —— **电脑网页控制台**：Python(FastAPI) + WebSocket 桥接 UDP，浏览器摇杆飞行、图传、遥测、RMTT 灯效点阵、WiFi 管理
- `rmtt-app/` —— **安卓 App**：纯 Java 全屏图传 HUD（复刻官方操控页布局），MediaCodec 硬解，已签名 APK 一键构建

## 实际运行界面

![RMTT操控 App 实际运行界面](docs/ui-screenshot.jpg)

> 免责声明：仅供学习研究。Tello / RoboMaster 是 DJI / Ryze 商标；本项目与官方无关。
> 飞行安全：紧急停桨会直接坠落；电量 <20% 立即降落；室内空旷场地飞行。

## 协议（与官方 SDK 一致）

| 通道 | 端口 | 说明 |
|---|---|---|
| 命令 | UDP 8889 | 文本指令 ok / error |
| 状态 | UDP 8890 | key:value;… 状态流 |
| 视频 | UDP 11111 | H.264 裸流 |

## 快速开始

### 电脑版

    cd rmtt-controller
    pip install -r requirements.txt
    python server.py          # http://127.0.0.1:8000
    python mock_drone.py      # 可选：无真机模拟器

### 安卓版

    cd rmtt-app && build-apk.bat   # 手动工具链 aapt2+javac+d8+apksigner
    产物：E:\tello\RMTT-debug.apk

手机连无人机热点 RMTT-xxxxxx → 打开 App 自动握手 → 图传 → 一键起飞。

详细说明见各子目录 README。
