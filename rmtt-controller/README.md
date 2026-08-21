# RMTT 控制台（RoboMaster TT / Tello EDU 上位机）

一个本地网页版无人机控制台：电脑接入无人机 WiFi 后，通过浏览器完成
**连接 → 图传 → 遥测 → 摇杆/键盘飞行 → RMTT 灯光与 8×8 点阵 → WiFi 管理**。

## 协议（与官方 SDK 一致）

| 通道 | 端口 | 说明 |
|---|---|---|
| 命令 | UDP 8889 | 文本指令，回复 ok / error / 数值 |
| 状态 | UDP 8890 | 无人机周期推送 key:value;… 状态串 |
| 视频 | UDP 11111 | streamon 后推送 H.264 裸流 |

## 安装

```
cd rmtt-controller
pip install -r requirements.txt
```

## 运行（真机）

1. 开机无人机，双击 `start.bat`（或 `python server.py`）
2. 浏览器打开 <http://127.0.0.1:8000>
3. 「WiFi 管理」页 → 扫描 → 一键连接 `RMTT-xxxxxx` 热点
4. 右上「连接无人机」→「开启图传」→ 起飞

## 没有真机？先玩模拟器

```
python mock_drone.py      # 窗口 1：虚拟无人机
python server.py          # 窗口 2：控制台服务
```

然后照常打开网页连接（模拟器无视频流，其余功能全部可用）。

## 操作方式

- **摇杆**：鼠标/触摸拖动左右两个圆盘（左=油门+偏航，右=前后+左右）
- **键盘**：W/S 油门，A/D 偏航，↑↓ 前后，←→ 左右，Space 回中
- **Enter** 起飞，**Backspace** 降落，**X** 急停（需连按两次确认）
- **控制台**：任意原始 SDK 指令，如 `battery?`、`flip f`、`EXT led 3 255 0 0`

## RMTT 扩展指令（EXT）

| 指令 | 说明 |
|---|---|
| `EXT led <mode> <r> <g> <b>` | 顶部 LED：0 熄灭 / 1 常亮 / 2 闪烁 / 3 呼吸 |
| `EXT mled c` | 清空点阵 |
| `EXT mled p <n>` | 显示预设图案 |
| `EXT mled s <text>` | 滚动显示文字 |
| `EXT mled sl <text>` | 静态显示文字 |
| `EXT mled g <x> <y> on/off` | 点亮单个像素（网页里有 8×8 绘制器） |

> 不同固件 EXT 子参数略有差异，控制台可直接发送任何原始指令调试。

## 安全须知

- `emergency` 会**直接停桨坠落**，仅紧急情况使用
- 关闭网页会自动把摇杆归零，但不会自动降落
- 电量 < 20% 请立即降落；室内空旷场地飞行
- 修改无人机热点（wifi/ap 指令）后需用新名称重新连接

## 文件结构

```
rmtt-controller/
├── server.py        FastAPI 服务：WebSocket 桥 + MJPEG 图传 + WiFi 助手
├── tello.py         异步 UDP 驱动（8889/8890/11111）
├── wifi_helper.py   netsh 扫描/连接 RMTT-xxx 热点
├── mock_drone.py    虚拟无人机（离线测试）
├── web/             前端（index.html + app.js + style.css）
├── requirements.txt
└── start.bat        一键启动
```
