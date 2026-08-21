package com.rmtt.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 全屏图传 + 悬浮控制层 v2：
 *  姿态仪表盘 · 调试浮层 · 实时遥测面板 · 图传卡死自动重启
 *  松杆自动回正（持续rc）· 降落即时修正+高度看门狗 · 摇杆模式互换 · 自动更新
 */
public class MainActivity extends Activity {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final TelloClient tello = new TelloClient();
    private H264Decoder decoder;
    private android.content.SharedPreferences prefs;

    private SurfaceView surface;
    private TextView connPill, takeoffBtn, speedBtn, recordBtn, armBtn, streamBtn;
    private TextView camBtn, htText;
    private BatteryView batteryView;
    private AttitudeIndicator attitude;
    private TextView debugTv;

    private boolean streaming = false, recording = false;
    private File recordDir;
    private int speedIdx = 2;

    // 图传看门狗
    private long lastVideoPackets = -1;
    private int videoRetry = 0;
    private long streamStartAt = 0;

    // 降落看门狗：飞行中高度连续为0则自动复位按钮
    private int lowHeightCount = 0;

    private final int[] speedPresets = {20, 40, 60, 80, 100};

    private final Runnable connectRunnable = new Runnable() {
        @Override public void run() {
            if (!tello.connected) {
                tello.connect();
                main.postDelayed(this, 3000);
            }
        }
    };

    private final Runnable recordTick = new Runnable() {
        @Override public void run() {
            if (!recording) return;
            pixelCopyTo(bmp -> {
                if (bmp != null && recordDir != null) {
                    File f = new File(recordDir, "f" + System.currentTimeMillis() + ".jpg");
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out);
                    } catch (Exception ignored) {}
                }
            });
            main.postDelayed(this, 400);
        }
    };

    /** 图传健康看门狗：无数据自动重启 streamon（最多2次），并刷新调试浮层 */
    private final Runnable videoWatchdog = new Runnable() {
        @Override public void run() {
            refreshDebugOverlay();
            if (streaming && decoder != null) {
                long p = decoder.packets.get();
                long aliveMs = System.currentTimeMillis() - streamStartAt;
                if (p == lastVideoPackets && aliveMs > 12000) {
                    videoRetry++;
                    if (videoRetry <= 1) {
                        toast("图传无数据，自动重试 1/1");
                        restartStream();
                    } else if (videoRetry == 3) {
                        toast("多次无视频：确认手机连的是无人机WiFi；「控制台」可看诊断");
                    }
                } else if (p != lastVideoPackets) {
                    videoRetry = 0;
                }
                lastVideoPackets = p;
            }
            main.postDelayed(this, 3000);
        }
    };

    private WifiManager.WifiLock wifiLock;

    // ---------------------------------------------------------------- 生命周期

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("rmtt", MODE_PRIVATE);

        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "rmtt");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();

        buildUi();

        tello.onConnectionChanged = (ok, msg) -> runOnUiThread(() -> {
            connPill.setText(ok ? "●已连接" : "●未连接");
            toast(msg);
            if (!ok) {
                attitude.setVisibility(View.GONE);
            } else if (prefs.getBoolean("downvision", false)) {
                tello.commandAsync("downvision 1", 2000, null);
            }
        });
        tello.onState = m -> runOnUiThread(() -> updateTelemetry(m));

        tello.startRcLoop();
        main.postDelayed(connectRunnable, 600);
        main.postDelayed(videoWatchdog, 6000);

        // 启动静默检查更新
        Updater.check(this, true, null);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacks(connectRunnable);
        main.removeCallbacks(recordTick);
        main.removeCallbacks(videoWatchdog);
        if (decoder != null) decoder.stop();
        tello.disconnect(tello.flying);
        try { wifiLock.release(); } catch (Exception ignored) {}
    }

    // ---------------------------------------------------------------- UI 构建

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private TextView hudButton(String text, int bg, int fg, Runnable action) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), dp(9), dp(14), dp(9));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(16));
        gd.setStroke(dp(1), 0xFF4FA3E3);   // 蓝色描边：任何背景都清晰可见
        tv.setBackground(gd);
        tv.setOnClickListener(v -> action.run());
        return tv;
    }

    private TextView hudButton(String text, Runnable action) {
        return hudButton(text, 0xD9283646, Color.WHITE, action);
    }

    private View space(int px) {
        View v = new View(this);
        v.setMinimumWidth(px);
        return v;
    }

    private FrameLayout.LayoutParams frameParams(int w, int h, int gravity, int l, int t, int r, int b) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h, gravity);
        p.setMargins(l, t, r, b);
        return p;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF141414);

        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 姿态仪表盘（右上）
        attitude = new AttitudeIndicator(this);
        attitude.setVisibility(View.GONE);
        root.addView(attitude, frameParams(dp(124), dp(124),
                Gravity.TOP | Gravity.RIGHT, 0, dp(52), dp(8), 0));

        // 调试浮层（左上，默认隐藏）
        debugTv = new TextView(this);
        debugTv.setTextSize(10f);
        debugTv.setTextColor(0xFF7CE87C);
        debugTv.setTypeface(Typeface.MONOSPACE);
        debugTv.setBackground(new GradientDrawable());
        debugTv.setVisibility(prefs.getBoolean("debug_overlay", false) ? View.VISIBLE : View.GONE);
        root.addView(debugTv, frameParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT, dp(10), dp(52), 0, 0));

        htText = new TextView(this);
        htText.setTextSize(12f);
        htText.setTextColor(0xE6FFFFFF);
        htText.setTypeface(Typeface.MONOSPACE);
        root.addView(htText, frameParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT, 0, dp(180), dp(10), 0));

        // 顶栏
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setPadding(dp(8), dp(6), dp(8), dp(6));
        top.addView(hudButton("说明", this::showHelp));
        top.addView(space(dp(8)));
        top.addView(hudButton("翻转", this::showFlipMenu));
        top.addView(space(dp(8)));
        top.addView(hudButton("弹跳", () -> tello.commandAsync("bounce")));
        top.addView(space(dp(8)));
        top.addView(hudButton("掌上降落", () -> doLand("palm land")));
        top.addView(space(dp(8)));
        top.addView(hudButton("更多", this::showMoreMenu));
        View spacer = new View(this);
        top.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        connPill = hudButton("●未连接", 0xB3331016, 0xFFFF7086,
                () -> { if (!tello.connected) tello.connect(); });
        top.addView(connPill);
        top.addView(space(dp(6)));
        batteryView = new BatteryView(this);
        batteryView.setOnClickListener(v -> showTelemetry());
        top.addView(batteryView, new LinearLayout.LayoutParams(dp(92), dp(28)));
        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // 左功能栏
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        streamBtn = hudButton("图传开", this::toggleStream);
        left.addView(streamBtn); left.addView(space(dp(10)));
        camBtn = hudButton(camLabel(), this::toggleCam);
        left.addView(camBtn); left.addView(space(dp(10)));
        left.addView(hudButton("相册", this::showAlbum)); left.addView(space(dp(10)));
        left.addView(hudButton("灯效", this::showLightPanel)); left.addView(space(dp(10)));
        left.addView(hudButton("控制台", this::showConsole));
        root.addView(left, frameParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, dp(6), 0, 0, 0));

        // 右功能栏（姿态仪下方）
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.RIGHT);
        speedBtn = hudButton(speedLabel(), () -> showSpeedDialog());
        right.addView(speedBtn); right.addView(space(dp(10)));
        right.addView(hudButton("拍照", this::takePhoto)); right.addView(space(dp(10)));
        recordBtn = hudButton("录像", this::toggleRecord);
        right.addView(recordBtn);
        root.addView(right, frameParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, dp(6), dp(40)));

        // 底部摇杆与飞行键
        int stickSize = dp(140);

        JoystickView leftStick = new JoystickView(this, "油门", "偏航",
                (x, y) -> applyStick(x, y, true));
        root.addView(leftStick, frameParams(stickSize, stickSize,
                Gravity.BOTTOM | Gravity.LEFT, dp(24), 0, 0, dp(28)));

        JoystickView rightStick = new JoystickView(this, "", "前后/左右",
                (x, y) -> applyStick(x, y, false));
        root.addView(rightStick, frameParams(stickSize, stickSize,
                Gravity.BOTTOM | Gravity.RIGHT, 0, 0, dp(24), dp(28)));

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        takeoffBtn = hudButton("一键起飞", 0xCC146B4E, Color.WHITE, this::toggleTakeoff);
        center.addView(takeoffBtn, new LinearLayout.LayoutParams(dp(120), dp(40)));
        center.addView(space(dp(8)));
        center.addView(hudButton("Stop 悬停", 0xB33A3A3A, Color.WHITE, () -> {
            tello.zeroRc();
            tello.commandAsync("stop");
        }), new LinearLayout.LayoutParams(dp(120), dp(36)));
        center.addView(space(dp(8)));
        center.addView(hudButton("紧急停止", 0xE6D32F2F, Color.WHITE, () -> {
            tello.flying = false;
            takeoffBtn.setText("一键起飞");
            tello.commandAsync("emergency");
        }), new LinearLayout.LayoutParams(dp(120), dp(44)));
        center.addView(space(dp(8)));
        armBtn = hudButton("操控开关:开", 0xCC14654A, Color.WHITE, () -> {
            tello.armed = !tello.armed;
            armBtn.setText(tello.armed ? "操控开关:开" : "操控开关:关");
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(tello.armed ? 0xCC14654A : 0xB34A3A12);
            gd.setCornerRadius(dp(16));
            armBtn.setBackground(gd);
            if (!tello.armed) tello.zeroRc();
        });
        center.addView(armBtn, new LinearLayout.LayoutParams(dp(120), dp(34)));

        root.addView(center, frameParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, 0, 0, dp(30)));

        setContentView(root);
    }

    /** 摇杆→rc 映射（支持左手油门/右手油门互换） */
    private void applyStick(int x, int y, boolean left) {
        boolean swap = prefs.getBoolean("swap_sticks", false);
        if (!swap) {
            if (left) { tello.rcC = y; tello.rcD = x; }
            else      { tello.rcB = y; tello.rcA = x; }
        } else {
            if (left) { tello.rcB = y; tello.rcA = x; }
            else      { tello.rcC = y; tello.rcD = x; }
        }
    }

    // ---------------------------------------------------------------- 遥测 + 看门狗

    private void updateTelemetry(Map<String, Float> m) {
        Float batF = m.get("bat"), hF = m.get("h"), tF = m.get("time");
        batteryView.setBattery(batF == null ? -1 : batF.intValue());
        htText.setText("h:" + (hF != null ? Math.round(hF) : "--") + "dm  t:"
                + (tF != null && tF > 0 ? Math.round(tF) : 0) + "s");

        // 姿态仪
        if (tello.connected) {
            attitude.setVisibility(View.VISIBLE);
            attitude.update(nvl(m.get("pitch")), nvl(m.get("roll")), nvl(m.get("yaw")), tello.stateAgeSec());
        }

        // 低电量告警
        if (batF != null && batF < 15) toast("⚠ 电量低，请立即降落！");

        // 降落看门狗：飞行中高度持续≈0 → 复位按钮
        if (tello.flying) {
            if (hF != null && hF <= 2) lowHeightCount++; else lowHeightCount = 0;
            if (lowHeightCount >= 25) {
                tello.flying = false;
                lowHeightCount = 0;
                takeoffBtn.setText("一键起飞");
                toast("检测到无人机已落地，按钮已复位");
            }
        } else {
            lowHeightCount = 0;
        }

        refreshDebugOverlay();
    }

    private float nvl(Float f) { return f == null ? 0f : f; }

    private void refreshDebugOverlay() {
        if (debugTv.getVisibility() != View.VISIBLE) return;
        StringBuilder sb = new StringBuilder();
        sb.append("RC ").append(tello.rcA).append(",").append(tello.rcB).append(",")
          .append(tello.rcC).append(",").append(tello.rcD);
        sb.append("\n状态包:").append(tello.statePackets.get())
          .append(" age:").append(String.format(Locale.US, "%.1fs", tello.stateAgeSec()));
        sb.append("\n解码: ").append(decoder != null ? decoder.stats() : "未启动");
        Map<String, String> q = tello.queryValues();
        if (q.containsKey("wifi?")) sb.append("\nwifi:").append(q.get("wifi?"));
        debugTv.setText(sb.toString());
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------- 飞行操作

    private String speedLabel() { return "速度:" + tello.speedCmS; }

    private void showSpeedDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(14), dp(20), dp(6));
        final TextView val = new TextView(this);
        val.setTextColor(Color.WHITE);
        val.setTextSize(18f);
        val.setGravity(Gravity.CENTER);
        val.setText("速度 " + tello.speedCmS + " cm/s");
        box.addView(val);
        SeekBar sb = new SeekBar(this);
        sb.setMax(90);                       // 10..100
        sb.setProgress(Math.max(10, Math.min(100, tello.speedCmS)) - 10);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                val.setText("速度 " + (p + 10) + " cm/s");
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        box.addView(sb);
        new AlertDialog.Builder(this)
                .setTitle("飞行速度")
                .setView(box)
                .setPositiveButton("设定", (d, w) -> {
                    int v = sb.getProgress() + 10;
                    tello.speedCmS = v;
                    speedBtn.setText(speedLabel());
                    tello.commandAsync("speed " + v);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toggleTakeoff() {
        if (!tello.connected) { toast("未连接无人机"); return; }
        if (tello.lastBattery >= 0 && tello.lastBattery < 10) {
            toast("电量过低（" + tello.lastBattery + "%），禁止起飞"); return;
        }
        if (!tello.flying) {
            tello.commandAsync("takeoff", 6000, resp -> {
                if (resp.toLowerCase().startsWith("ok")) {
                    tello.flying = true;
                    runOnUiThread(() -> takeoffBtn.setText("一键降落"));
                } else runOnUiThread(() -> toast("起飞失败：" + resp));
            });
        } else doLand("land");
    }

    /** 降落：立即复位按钮（乐观更新），失败再提示 */
    private void doLand(String cmd) {
        tello.flying = false;
        takeoffBtn.setText("一键起飞");
        tello.zeroRc();
        tello.commandAsync(cmd, 8000, resp -> {
            if (!resp.toLowerCase().startsWith("ok"))
                runOnUiThread(() -> toast(cmd + " 回复：" + resp));
        });
    }

    // ---------------------------------------------------------------- 图传

    private String camLabel() {
        return prefs.getBoolean("downvision", false) ? "镜头:下视" : "镜头:前视";
    }

    /** RMTT 双摄：downvision 0=前视 1=下视 */
    private void toggleCam() {
        final boolean target = !prefs.getBoolean("downvision", false);
        tello.commandAsync("downvision " + (target ? "1" : "0"), 3000, resp -> {
            if (resp.toLowerCase().startsWith("ok")) {
                prefs.edit().putBoolean("downvision", target).apply();
                runOnUiThread(() -> {
                    camBtn.setText(camLabel());
                    toast(target ? "已切到下视摄像头" : "已切到前视摄像头");
                });
                if (streaming) runOnUiThread(this::restartStream);
            } else runOnUiThread(() -> toast("切换失败：" + resp));
        });
    }

    private void toggleStream() {
        if (!streaming) {
            tello.commandAsync("streamon", 8000, resp -> {
                if (resp.toLowerCase().startsWith("ok")) {
                    streaming = true;
                    videoRetry = 0;
                    lastVideoPackets = -1;
                    streamStartAt = System.currentTimeMillis();
                    runOnUiThread(() -> {
                        streamBtn.setText("图传关");
                        debugTv.setVisibility(View.VISIBLE);   // 流式期间常显统计
                    });
                    startDecoder();
                } else runOnUiThread(() -> toast("图传开启失败：" + resp));
            });
        } else {
            tello.commandAsync("streamoff");
            streaming = false;
            if (decoder != null) decoder.stop();
            decoder = null;
            streamBtn.setText("图传开");
            debugTv.setVisibility(prefs.getBoolean("debug_overlay", false) ? View.VISIBLE : View.GONE);
        }
    }

    private void restartStream() {
        tello.commandAsync("streamoff");
        if (decoder != null) decoder.stop();
        decoder = null;
        main.postDelayed(() -> tello.commandAsync("streamon", 8000, resp -> {
            if (resp.toLowerCase().startsWith("ok")) {
                streamStartAt = System.currentTimeMillis();
                lastVideoPackets = -1;
                startDecoder();
            }
        }), 900);
    }

    private void startDecoder() {
        Surface surf = surface.getHolder().getSurface();
        if (surf == null || !surf.isValid()) return;
        if (decoder != null) decoder.stop();
        decoder = new H264Decoder(surf);
        decoder.start();
    }

    // ---------------------------------------------------------------- 拍照/录像

    private interface BmpCb { void on(Bitmap b); }

    private void pixelCopyTo(final BmpCb done) {
        try {
            Bitmap bmp = Bitmap.createBitmap(surface.getWidth(), surface.getHeight(), Bitmap.Config.ARGB_8888);
            android.view.PixelCopy.request(surface, bmp, result ->
                    done.on(result == android.view.PixelCopy.SUCCESS ? bmp : null), main);
        } catch (Exception e) {
            done.on(null);
        }
    }

    private File photoDir() {
        File d = new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "RMTT");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private String ts() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date());
    }

    private void takePhoto() {
        if (!streaming) { toast("请先开启图传"); return; }
        pixelCopyTo(bmp -> {
            if (bmp == null) { toast("截图失败"); return; }
            File f = new File(photoDir(), "IMG_" + ts() + ".jpg");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
            } catch (Exception ignored) {}
            toast("已保存：" + f.getAbsolutePath());
        });
    }

    private void toggleRecord() {
        if (!recording) {
            if (!streaming) { toast("请先开启图传"); return; }
            recordDir = new File(photoDir(), "REC_" + ts());
            recordDir.mkdirs();
            recording = true;
            recordBtn.setText("■停录");
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(0xE6D32F2F); gd.setCornerRadius(dp(16));
            recordBtn.setBackground(gd);
            main.postDelayed(recordTick, 200);
            toast("开始录像（连拍序列帧）");
        } else {
            recording = false;
            main.removeCallbacks(recordTick);
            recordBtn.setText("录像");
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(0xD9283646); gd.setCornerRadius(dp(16));
            gd.setStroke(dp(1), 0xFF4FA3E3);
            recordBtn.setBackground(gd);
            toast("已保存到：" + (recordDir != null ? recordDir.getAbsolutePath() : ""));
        }
    }

    // ---------------------------------------------------------------- 对话框

    private void dlg(String title, View view) {
        AlertDialog d = new AlertDialog.Builder(this).setTitle(title).setView(view)
                .setPositiveButton("关闭", null).create();
        d.show();
        if (d.getWindow() != null)
            d.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void showHelp() {
        TextView tv = new TextView(this);
        tv.setPadding(dp(20), dp(12), dp(20), dp(12));
        tv.setTextSize(14f);
        tv.setText("① 手机WiFi连接无人机热点 RMTT-xxxxxx\n"
                + "② 打开App自动握手（UDP 8889）\n"
                + "③ 「图传开」看实时画面（UDP 11111）\n"
                + "     无画面会自动重试2次；仍不行请确认WiFi\n"
                + "④ 一键起飞后：左摇杆＝油门+偏航 右摇杆＝前后+左右\n"
                + "     松手自动回中悬停（rc持续发送）\n"
                + "⑤ 点电量条打开完整遥测面板（姿态/TOF/气压…）\n"
                + "⑥ 「紧急停止」直接停桨坠落——仅紧急使用！\n"
                + "⑦ 电量<20%立即降落\n\n"
                + "更多→设置：摇杆左右手互换 / 调试浮层开关\n"
                + "更多→检查更新：在线升级App");
        dlg("RMTT 操控 v" + Updater.VERSION_NAME + " · 使用说明", tv);
    }

    private void showFlipMenu() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setPadding(dp(16), dp(10), dp(16), dp(10));
        String[][] flips = {{"前翻", "flip f"}, {"后翻", "flip b"}, {"左翻", "flip l"}, {"右翻", "flip r"}};
        for (final String[] pair : flips) {
            l.addView(hudButton(pair[0], () -> tello.commandAsync(pair[1])));
            l.addView(space(dp(8)));
        }
        dlg("翻滚特技（需飞行中）", l);
    }

    private void showMoreMenu() {
        String[] items = {"切换速度…", "设置…", "检查更新", "重启无人机(reboot)", "使用说明"};
        new AlertDialog.Builder(this).setTitle("更多").setItems(items, (d, which) -> {
            switch (which) {
                case 0: showSpeedDialog(); break;
                case 1: showSettings(); break;
                case 2: toast("正在检查更新…"); Updater.check(this, false, null); break;
                case 3: tello.commandAsync("reboot"); break;
                case 4: showHelp(); break;
            }
        }).show();
    }

    private void showSettings() {
        boolean swap = prefs.getBoolean("swap_sticks", false);
        boolean dbg = prefs.getBoolean("debug_overlay", false);
        String[] items = {
                "摇杆模式：" + (swap ? "右手油门（已互换）" : "左手油门（默认）"),
                "调试浮层：" + (dbg ? "开" : "关"),
                "关于 / 版本"
        };
        new AlertDialog.Builder(this).setTitle("设置").setItems(items, (d, which) -> {
            switch (which) {
                case 0:
                    prefs.edit().putBoolean("swap_sticks", !swap).apply();
                    toast("已切换为" + (!swap ? "右手油门" : "左手油门") + "，摇杆映射立即生效");
                    break;
                case 1:
                    prefs.edit().putBoolean("debug_overlay", !dbg).apply();
                    debugTv.setVisibility(!dbg ? View.VISIBLE : View.GONE);
                    refreshDebugOverlay();
                    break;
                case 2:
                    toast("RMTT操控 v" + Updater.VERSION_NAME + " (code " + Updater.VERSION_CODE + ")\nGitHub: gujiu502/rmtt-tello-app");
                    break;
            }
        }).show();
    }

    /** 完整实时遥测面板（点电量条打开） */
    private void showTelemetry() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(10), dp(20), dp(10));
        final List<TextView[]> rows = new ArrayList<>();
        String[] names = {"电池 bat", "高度 h(dm)", "TOF(mm)", "飞行时长(s)", "俯仰 pitch",
                "横滚 roll", "偏航 yaw", "速度 vg x/y/z", "气压 baro", "温度 templ/h",
                "信号 wifi(dBm)", "SDK", "SN", "状态包/年龄", "RC a,b,c,d"};
        for (String n : names) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            TextView k = new TextView(this);
            k.setText(n);
            k.setTextColor(0xFF8899AA);
            k.setTextSize(12f);
            k.setLayoutParams(new LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView v = new TextView(this);
            v.setTextColor(Color.WHITE);
            v.setTextSize(13f);
            v.setTypeface(Typeface.MONOSPACE);
            row.addView(k);
            row.addView(v);
            col.addView(row);
            rows.add(new TextView[]{v});
        }
        AlertDialog d = new AlertDialog.Builder(this).setTitle("实时遥测（自动刷新）")
                .setView(col).setPositiveButton("关闭", null).create();
        d.show();

        final Handler h = new Handler();
        Runnable refresh = new Runnable() {
            @Override public void run() {
                if (!d.isShowing()) return;
                Map<String, Float> s = tello.snapshotState();
                Map<String, String> q = tello.queryValues();
                set(rows, 0, s.get("bat") != null ? s.get("bat").intValue() + "%" : (q.containsKey("battery?") ? q.get("battery?") + "%" : "--"));
                set(rows, 1, s.get("h") != null ? fmt(s.get("h")) : "--");
                set(rows, 2, s.get("tof") != null ? fmt(s.get("tof")) : "--");
                set(rows, 3, s.get("time") != null ? fmt(s.get("time")) : "--");
                set(rows, 4, s.get("pitch") != null ? String.format(Locale.US, "%+.1f°", s.get("pitch")) : "--");
                set(rows, 5, s.get("roll") != null ? String.format(Locale.US, "%+.1f°", s.get("roll")) : "--");
                set(rows, 6, s.get("yaw") != null ? String.format(Locale.US, "%+.1f°", s.get("yaw")) : "--");
                set(rows, 7, s.get("vgx") != null ? Math.round(s.get("vgx")) + "," + Math.round(s.get("vgy")) + "," + Math.round(s.get("vgz")) : "--");
                set(rows, 8, s.get("baro") != null ? String.format(Locale.US, "%.2f kPa", s.get("baro")) : "--");
                set(rows, 9, s.get("templ") != null ? Math.round(s.get("templ")) + "-" + Math.round(s.get("temph")) + "℃" : "--");
                set(rows, 10, s.get("wifi") != null || q.containsKey("wifi?") ? "" + (s.get("wifi") != null ? s.get("wifi").intValue() : q.get("wifi?")) : "--");
                set(rows, 11, q.containsKey("sdk?") ? q.get("sdk?") : "--");
                set(rows, 12, q.containsKey("sn?") ? q.get("sn?") : "--");
                set(rows, 13, tello.statePackets.get() + " / " + String.format(Locale.US, "%.1fs", tello.stateAgeSec()));
                set(rows, 14, tello.rcA + "," + tello.rcB + "," + tello.rcC + "," + tello.rcD);
                h.postDelayed(this, 500);
            }
        };
        h.post(refresh);
        d.setOnDismissListener(dialog -> h.removeCallbacksAndMessages(null));
    }

    private void set(List<TextView[]> rows, int i, String val) {
        if (i < rows.size()) rows.get(i)[0].setText(val);
    }

    private String fmt(Float f) { return f == null ? "--" : String.valueOf(Math.round(f)); }

    private void showAlbum() {
        List<File> files = new ArrayList<>();
        File[] all = photoDir().listFiles();
        int recCount = 0;
        if (all != null) for (File f : all) {
            if (f.isDirectory()) recCount++;
            else if (f.getName().endsWith(".jpg")) files.add(f);
        }
        files.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        TextView tv = new TextView(this);
        tv.setPadding(dp(20), dp(12), dp(20), dp(12));
        tv.setText("照片目录：" + photoDir().getAbsolutePath()
                + "\n\n照片 " + files.size() + " 张"
                + (files.isEmpty() ? "" : "\n最新：" + files.get(0).getName())
                + "\n录像目录 " + recCount + " 个");
        dlg("相册（用文件管理器查看）", tv);
    }

    private TextView label(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextColor(0xFF25C6F0);
        tv.setTextSize(14f);
        tv.setPadding(0, dp(8), 0, dp(4));
        return tv;
    }

    private void showLightPanel() {
        ScrollView box = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(10), dp(16), dp(10));
        box.addView(col);

        col.addView(label("顶部 LED"));
        final int[] mode = {1};
        final String[] modeNames = {"熄灭", "常亮", "闪烁", "呼吸"};
        final List<TextView> modeButtons = new ArrayList<>();
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView b = hudButton((i == mode[0] ? "[" : "") + modeNames[i] + (i == mode[0] ? "]" : ""), () -> {
                mode[0] = idx;
                for (int j = 0; j < modeButtons.size(); j++) {
                    TextView bb = modeButtons.get(j);
                    bb.setText((j == idx ? "[" : "") + modeNames[j] + (j == idx ? "]" : ""));
                }
            });
            modeButtons.add(b);
            modeRow.addView(b);
            modeRow.addView(space(dp(6)));
        }
        col.addView(modeRow);

        LinearLayout qc = new LinearLayout(this);
        qc.setOrientation(LinearLayout.HORIZONTAL);
        int[][] qcs = {{255,0,0},{0,255,0},{0,0,255},{255,255,0},{255,255,255},{200,0,255}};
        String[] cns = {"红","绿","蓝","黄","白","紫"};
        for (int i = 0; i < qcs.length; i++) {
            final int[] cc = qcs[i];
            qc.addView(hudButton(cns[i], () ->
                    tello.commandAsync("EXT led " + mode[0] + " " + cc[0] + " " + cc[1] + " " + cc[2])));
            qc.addView(space(dp(6)));
        }
        col.addView(qc);

        final int[] rgb = {0, 255, 136};
        String[] chNames = {"R", "G", "B"};
        for (int ch = 0; ch < 3; ch++) {
            final int channel = ch;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(this);
            name.setText(chNames[channel]); name.setTextColor(Color.WHITE); name.setTextSize(13f);
            name.setLayoutParams(new LinearLayout.LayoutParams(dp(24), ViewGroup.LayoutParams.WRAP_CONTENT));
            row.addView(name);
            final TextView value = new TextView(this);
            value.setTextColor(Color.LTGRAY); value.setTextSize(12f);
            value.setText("" + rgb[channel]);
            value.setLayoutParams(new LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT));
            row.addView(value);
            SeekBar sb = new SeekBar(this);
            sb.setMax(255); sb.setProgress(rgb[channel]);
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                    rgb[channel] = p; value.setText("" + p);
                }
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) {}
            });
            row.addView(sb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            col.addView(row);
        }
        col.addView(space(dp(4)));
        col.addView(hudButton("发送 EXT led", () ->
                tello.commandAsync("EXT led " + mode[0] + " " + rgb[0] + " " + rgb[1] + " " + rgb[2])));
        col.addView(space(dp(12)));

        col.addView(label("8×8 点阵屏"));
        MatrixPainterView painter = new MatrixPainterView(this);
        col.addView(painter, new LinearLayout.LayoutParams(dp(220), dp(220)));
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(hudButton("清屏 c", () -> {
            painter.clear();
            tello.commandAsync("EXT mled c");
        }));
        row2.addView(space(dp(6)));
        row2.addView(hudButton("下发绘制", () -> {
            tello.commandAsync("EXT mled c");
            new Thread(() -> {
                for (int y = 0; y < 8; y++)
                    for (int x = 0; x < 8; x++)
                        if (painter.grid[y][x])
                            tello.sendCommand("EXT mled g " + x + " " + y + " on", 800);
            }).start();
        }));
        col.addView(row2);
        col.addView(space(dp(8)));

        EditText input = new EditText(this);
        input.setHint("显示文字（≤20字）");
        col.addView(input);
        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        row3.addView(hudButton("滚动 s", () -> txtCmd("EXT mled s ", input)));
        row3.addView(space(dp(6)));
        row3.addView(hudButton("静态 sl", () -> txtCmd("EXT mled sl ", input)));
        row3.addView(space(dp(6)));
        row3.addView(hudButton("预设 p0-9", this::showPresetMenu));
        col.addView(row3);

        dlg("RMTT 灯光 / 点阵", box);
    }

    private void txtCmd(String prefix, EditText input) {
        String t = input.getText().toString().trim();
        if (!t.isEmpty()) tello.commandAsync(prefix + t.replace(" ", "_"));
    }

    private void showPresetMenu() {
        String[] names = new String[10];
        for (int i = 0; i < 10; i++) names[i] = "预设图案 " + i;
        new AlertDialog.Builder(this).setTitle("选择预设图案").setItems(names, (d, which) ->
                tello.commandAsync("EXT mled p " + which)).show();
    }

    private void showConsole() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(10), dp(16), dp(10));
        TextView log = new TextView(this);
        log.setTextSize(12f);
        log.setTextColor(0xFF9FE870);
        log.setTypeface(Typeface.MONOSPACE);
        ScrollView scroll = new ScrollView(this);
        scroll.setMinimumHeight(dp(220));
        scroll.addView(log);
        col.addView(scroll);
        EditText input = new EditText(this);
        input.setHint("输入指令 如 battery? / time?");
        col.addView(input);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(hudButton("发送", () -> {
            String c = input.getText().toString().trim();
            if (!c.isEmpty())
                tello.commandAsync(c, 4000, resp -> runOnUiThread(() ->
                        log.append("> " + c + "\n" + resp + "\n\n")));
        }));
        row.addView(space(dp(6)));
        row.addView(hudButton("解码诊断", () -> runOnUiThread(() ->
                log.append("[decoder] " + (decoder != null ? decoder.stats() : "未启动")
                        + "\n[state] pkts=" + tello.statePackets.get()
                        + " age=" + tello.stateAgeSec() + "s\n\n"))));
        col.addView(row);
        tello.onCommandLog = (cmd, resp) -> runOnUiThread(() ->
                log.append("> " + cmd + "\n" + resp + "\n\n"));
        dlg("控制台", col);
    }
}
