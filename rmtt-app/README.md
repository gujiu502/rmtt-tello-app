# RMTT 操控（Android APK）

复刻官方全屏图传操控页布局的 RoboMaster TT / Tello 安卓上位机（纯 Java，零第三方依赖）。

## 界面

- 全屏实时图传背景（UDP 11111 H.264 MediaCodec 硬解）
- 底部左右半透明摇杆：左＝油门·偏航，右＝前后·左右
- 底部中央：一键起降 · Stop悬停 · 紧急停止 · 操控开关（防误触锁定）
- 左栏：返回 / 图传开·关 / 相册 / RMTT灯效点阵 / 控制台
- 右栏：速度循环 / 拍照 / 录像（连拍序列帧）
- 顶栏：说明 · 翻转特技 · 弹跳 · 掌上降落 · 更多 · 连接状态 · 电量遥测
- 打开App自动握手；电量<15%自动告警；退出时飞行中自动急停保护

## 构建

    双击 build-apk.bat
    （手动工具链：本机 aapt2 + javac + d8 + zipalign + apksigner，无需 Gradle）

产物：E:\tello\RMTT-debug.apk（约 70KB）

## 安装使用

1. 把 RMTT-debug.apk 传到手机安装（允许未知来源）
2. 手机 WiFi 连上无人机热点 RMTT-xxxxxx
3. 打开 App 等待右上角变「●已连接」
4. 「图传开」→「一键起飞」→ 摇杆飞行

## 协议

命令 UDP 8889 · 状态 UDP 8890 · 视频 H.264 UDP 11111（与官方 SDK 一致）

RMTT 扩展指令在「灯效」面板：EXT led（顶部LED 4种模式+RGB）、
EXT mled c/p/s/sl/g（点阵清屏/预设/滚动/静态/单像素，含8×8绘制器）。
