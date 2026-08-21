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
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * v1.5：UI 整体重做。
 * - 所有按钮完全不透明底色 + 黄色描边，任何背景下都可见
 * - 顶栏常驻黄色版本号，用于确认设备上实际运行的构建
 * - 锚定式布局：摇杆左下/右下、飞行键底部中央、功能栏屏幕两侧
 * - buildUi 异常时自动降级为安全模式基础界面
 */
public class MainActivity extends Activity {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final TelloClient tello = new TelloClient();
    private H264Decoder decoder;
    private android.content.SharedPreferences prefs;

    private SurfaceView surface;
    private TextView connPill, takeoffBtn, speedBtn, recordBtn, armBtn, streamBtn;
    private TextView camBtn, htText, debugTv;
    private BatteryView batteryView;
    private AttitudeIndicator attitude;

    private boolean streaming = false, recording = false;
    private File recordDir;
    private long streamStartAt = 0, lastVideoPackets = -1;
    private int videoRetry = 0;
    private int lowHeightCount = 0;
    private long lastStateLog = 0;

    private File pendingUpload;

    // ---------------------------------------------------------- 定时任务

    private final Runnable connectRunnable = new Runnable() {
        @Override public void run() {
            if (!tello.connected) {
                Logger.i("conn", "try connect...");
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

    private final Runnable videoWatchdog = new Runnable() {
        @Override public void run() {
            try {
                refreshDebugOverlay();
                if (streaming) {
                    String st = decoder != null ? decoder.stats() : "off";
                    Logger.i("video", st);
                }
                if (streaming && decoder != null) {
                    long p = decoder.packets.get();
                    long aliveMs = System.currentTimeMillis() - streamStartAt;
                    if (p == lastVideoPackets && aliveMs > 12000) {
                        videoRetry++;
                        if (videoRetry <= 1) {
                            toast("图传无数据，自动重试 1/1");
                            restartStream();
                        } else if (videoRetry == 2) {
                            toast("仍无视频数据：确认WiFi连的是无人机");
                        }
                    } else if (p != lastVideoPackets) {
                        videoRetry = 0;
                    }
                    lastVideoPackets = p;
                }
            } catch (Exception ignored) {}
            main.postDelayed(this, 3000);
        }
    };

    // ---------------------------------------------------------- 生命周期

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("rmtt", MODE_PRIVATE);

        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        WifiManager.WifiLock wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "rmtt");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();

        Logger.init(this);
        Logger.i("app", "launch v" + Updater.VERSION_NAME);
        tello.onCommandLog = (cmd, resp) -> Logger.i("cmd", cmd + " => " + resp);

        buildUiSafe();

        tello.onConnectionChanged = (ok, msg) -> runOnUiThread(() -> {
            if (connPill != null) connPill.setText(ok ? "●已连接" : "●未连接");
            toast(msg);
            Logger.i("conn", (ok ? "OK " : "FAIL ") + msg);
            if (!ok) {
                if (attitude != null) attitude.setVisibility(View.GONE);
            } else if (prefs.getBoolean("downvision", false)) {
                tello.commandAsync("downvision 1", 2000, null);
            }
        });
        tello.onState = m -> runOnUiThread(() -> {
            try { updateTelemetry(m); } catch (Exception e) { Logger.i("ui", "telemetry: " + e); }
        });

        tello.startRcLoop();
        main.postDelayed(connectRunnable, 600);
        main.postDelayed(videoWatchdog, 6000);

        maybeUploadPreviousLog();
        startLogUploader();

        Updater.check(this, true, null);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacks(connectRunnable);
        main.removeCallbacks(recordTick);
        main.removeCallbacks(videoWatchdog);
        if (decoder != null) decoder.stop();
        tello.disconnect(tello.flying);
    }

    // ---------------------------------------------------------- 控件工厂

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    /** 高可见度按钮：不透明底色 + 黄色描边 + 加粗白字 */
    private TextView hudButton(String text, int bgColor, Runnable action) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(15f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor | 0xFF000000);          // 强制不透明
        gd.setCornerRadius(dp(14));
        gd.setStroke(dp(2), 0xFFFFD54A);            // 黄描边
        tv.setBackground(gd);
        tv.setOnClickListener(v -> action.run());
        return tv;
    }

    private TextView hudButton(String text, Runnable action) {
        return hudButton(text, 0xFF2B3947, action);
    }

    private View space(int px) {
        View v = new View(this);
        v.setMinimumWidth(px);
        return v;
    }

    private FrameLayout.LayoutParams fp(int w, int h, int gravity, int l, int t, int r, int b) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h, gravity);
        p.setMargins(l, t, r, b);
        return p;
    }

    // ---------------------------------------------------------- 安全模式

    private void buildUiSafe() {
        try {
            buildUi();
        } catch (Exception uiEx) {
            Logger.i("ui", "buildUi FAILED: " + uiEx);
            try {
                LinearLayout fb = new LinearLayout(this);
                fb.setOrientation(LinearLayout.VERTICAL);
                fb.setBackgroundColor(Color.BLACK);
                fb.setPadding(dp(16), dp(24), dp(16), dp(16));
                TextView err = new TextView(this);
                err.setTextColor(0xFFFF7086);
                err.setTextSize(13f);
                err.setText("完整界面加载异常，已进入安全模式\n" + uiEx + "\n");
                fb.addView(err);
                fb.addView(hudButton("连接无人机", () -> tello.connect()));
                fb.addView(space(dp(8)));
                fb.addView(hudButton("一键起飞", this::toggleTakeoff));
                fb.addView(space(dp(8)));
                fb.addView(hudButton("降落", () -> doLand("land")));
                setContentView(fb);
                toast("UI异常已进入安全模式");
            } catch (Exception ignored) {}
        }
    }

    // ---------------------------------------------------------- 主界面

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF101216);

        // 视频层
        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ===== 底部操作区 =====
        FrameLayout bottomBar = new FrameLayout(this);
        int stick = dp(150);

        JoystickView leftStick = new JoystickView(this, "油门", "偏航",
                (x, y) -> applyStick(x, y, true));
        bottomBar.addView(leftStick,
                fp(stick, stick, Gravity.BOTTOM | Gravity.LEFT, dp(14), 0, 0, dp(10)));

        JoystickView rightStick = new JoystickView(this, "", "前后左右",
                (x, y) -> applyStick(x, y, false));
        bottomBar.addView(rightStick,
                fp(stick, stick, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, dp(14), dp(10)));

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        takeoffBtn = hudButton("一键起飞", 0xFF157A55, this::toggleTakeoff);
        center.addView(takeoffBtn, new LinearLayout.LayoutParams(dp(128), dp(42)));
        center.addView(space(dp(6)));
        center.addView(hudButton("Stop悬停", 0xFF454545, () -> {
            tello.zeroRc();
            Logger.i("fly", "stop");
            tello.commandAsync("stop");
        }), new LinearLayout.LayoutParams(dp(128), dp(36)));
        center.addView(space(dp(6)));
        center.addView(hudButton("紧急停止", 0xFFC62828, () -> {
            Logger.i("fly", "EMERGENCY");
            tello.flying = false;
            if (takeoffBtn != null) takeoffBtn.setText("一键起飞");
            tello.commandAsync("emergency");
        }), new LinearLayout.LayoutParams(dp(128), dp(44)));
        center.addView(space(dp(6)));
        armBtn = hudButton("操控:开", 0xFF157A55, () -> {
            tello.armed = !tello.armed;
            armBtn.setText(tello.armed ? "操控:开" : "操控:关");
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(tello.armed ? 0xFF157A55 : 0xFF6B5310);
            gd.setCornerRadius(dp(14));
            gd.setStroke(dp(2), 0xFFFFD54A);
            armBtn.setBackground(gd);
            if (!tello.armed) tello.zeroRc();
        });
        center.addView(armBtn, new LinearLayout.LayoutParams(dp(128), dp(34)));
        bottomBar.addView(center,
                fp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM, 0, 0, 0, dp(4)));

        root.addView(bottomBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(196), Gravity.BOTTOM));

        // ===== 顶栏（含版本徽标）=====
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setBackgroundColor(0xF2000000);
        top.setPadding(dp(8), dp(4), dp(8), dp(4));
        top.addView(hudButton("说明", this::showHelp));
        top.addView(space(dp(6)));
        top.addView(hudButton("翻转", this::showFlipMenu));
        top.addView(space(dp(6)));
        top.addView(hudButton("弹跳", () -> { Logger.i("fly", "bounce"); tello.commandAsync("bounce"); }));
        top.addView(space(dp(6)));
        top.addView(hudButton("掌上降落", () -> doLand("palm land")));
        top.addView(space(dp(6)));
        top.addView(hudButton("更多", this::showMoreMenu));
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        TextView ver = new TextView(this);
        ver.setText("v" + Updater.VERSION_NAME);
        ver.setTextColor(0xFFFFD54A);
        ver.setTypeface(Typeface.DEFAULT_BOLD);
        ver.setTextSize(15f);
        top.addView(ver);
        top.addView(space(dp(8)));

        connPill = hudButton("未连接", 0xFF7A1F27, () -> { if (!tello.connected) tello.connect(); });
        top.addView(connPill);
        top.addView(space(dp(6)));
        batteryView = new BatteryView(this);
        batteryView.setOnClickListener(v -> showTelemetry());
        top.addView(batteryView, new LinearLayout.LayoutParams(dp(88), dp(26)));
        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // ===== 左功能栏 =====
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        streamBtn = hudButton("图传开", this::toggleStream);
        left.addView(streamBtn);
        left.addView(space(dp(8)));
        camBtn = hudButton(camLabel(), this::toggleCam);
        left.addView(camBtn);
        left.addView(space(dp(8)));
        left.addView(hudButton("相册", this::showAlbum));
        left.addView(space(dp(8)));
        left.addView(hudButton("灯效", this::showLightPanel));
        left.addView(space(dp(8)));
        left.addView(hudButton("控制台", this::showConsole));
        root.addView(left, fp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.LEFT | Gravity.CENTER_VERTICAL, dp(6), 0, 0, 0));

        // ===== 右功能栏 =====
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        speedBtn = hudButton(speedLabel(), this::showSpeedDialog);
        right.addView(speedBtn);
        right.addView(space(dp(8)));
        right.addView(hudButton("拍照", this::takePhoto));
        right.addView(space(dp(8)));
        recordBtn = hudButton("录像", this::toggleRecord);
        right.addView(recordBtn);
        root.addView(right, fp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, dp(6), dp(80)));

        // ===== 悬浮信息层 =====
        attitude = new AttitudeIndicator(this);
        attitude.setVisibility(View.GONE);
        root.addView(attitude, fp(dp(118), dp(118), Gravity.TOP | Gravity.RIGHT, 0, dp(52), dp(8), 0));

        htText = new TextView(this);
        htText.setTextSize(12f);
        htText.setTextColor(0xFFFFFFFF);
        htText.setTypeface(Typeface.MONOSPACE);
        root.addView(htText, fp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.RIGHT, 0, dp(174), dp(12), 0));

        debugTv = new TextView(this);
        debugTv.setTextSize(10f);
        debugTv.setTextColor(0xFF7CE87C);
        debugTv.setTypeface(Typeface.MONOSPACE);
        debugTv.setVisibility(prefs.getBoolean("debug_overlay", false) ? View.VISIBLE : View.GONE);
        root.addView(debugTv, fp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.LEFT, dp(10), dp(56), 0, 0));

        setContentView(root);
    }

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

    // ---------------------------------------------------------- 遥测

    private void updateTelemetry(Map<String, Float> m) {
        Float batF = m.get("bat"), hF = m.get("h"), tF = m.get("time");
        if (batteryView != null)
            batteryView.setBattery(batF == null ? -1 : batF.intValue());
        if (htText != null)
            htText.setText("h:" + (hF != null ? Math.round(hF) : "--") + "dm  t:"
                    + (tF != null && tF > 0 ? Math.round(tF) : 0) + "s");

        if (tello.connected && attitude != null) {
            attitude.setVisibility(View.VISIBLE);
            attitude.update(nvl(m.get("pitch")), nvl(m.get("roll")), nvl(m.get("yaw")), tello.stateAgeSec());
        }
        if (batF != null && batF < 15) toast("⚠ 电量低，请立即降落！");

        if (tello.flying) {
            if (hF != null && hF <= 2) lowHeightCount++; else lowHeightCount = 0;
            if (lowHeightCount >= 25) {
                tello.flying = false;
                lowHeightCount = 0;
                if (takeoffBtn != null) takeoffBtn.setText("一键起飞");
                toast("检测到已落地，按钮已复位");
                Logger.i("fly", "auto-land detected");
            }
        } else lowHeightCount = 0;

        long now = System.currentTimeMillis();
        if (now - lastStateLog > 5000) {
            lastStateLog = now;
            Logger.i("state", "bat=" + (batF != null ? batF.intValue() : -1)
                    + " h=" + (hF != null ? hF.intValue() : -1)
                    + " pkt=" + tello.statePackets.get()
                    + " age=" + String.format(Locale.US, "%.1fs", tello.stateAgeSec()));
        }
        refreshDebugOverlay();
    }

    private float nvl(Float f) { return f == null ? 0f : f; }

    private Float pf(String s) {
        try { return s == null ? null : Float.parseFloat(s); } catch (Exception e) { return null; }
    }

    private void refreshDebugOverlay() {
        if (debugTv == null || debugTv.getVisibility() != View.VISIBLE) return;
        StringBuilder sb = new StringBuilder();
        sb.append("RC ").append(tello.rcA).append(",").append(tello.rcB).append(",")
          .append(tello.rcC).append(",").append(tello.rcD);
        sb.append("\n状态包:").append(tello.statePackets.get())
          .append(" age:").append(String.format(Locale.US, "%.1fs", tello.stateAgeSec()));
        sb.append("\n解码: ").append(decoder != null ? decoder.stats() : "未启动");
        debugTv.setText(sb.toString());
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------- 日志上传

    private void copyClip(String s) {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("log", s));
        } catch (Exception ignored) {}
    }

    private void maybeUploadPreviousLog() {
        if (!prefs.getBoolean("auto_upload", true)) return;
        try {
            File dir = new File(getExternalFilesDir(null), "logs");
            File[] fs = dir.listFiles();
            if (fs == null || fs.length < 2) return;
            Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            pendingUpload = fs[1];   // startLogUploader 线程自动拾取
        } catch (Exception ignored) {}
    }

    private void startLogUploader() {
        Thread t = new Thread(() -> {
            for (int i = 0; i < 20; i++) {
                final File f = pendingUpload;
                if (f != null && prefs.getBoolean("auto_upload", true) && netOk()) {
                    LogUploader.upload(f, url -> {
                        if (url != null) {
                            copyClip(url);
                            toast("上次日志已上传(链接已复制)：\n" + url);
                            Logger.i("log", "uploaded: " + url);
                            pendingUpload = null;
                        }
                    });
                    return;
                }
                try { Thread.sleep(30000); } catch (Exception e) { return; }
            }
        }, "log-watch");
        t.setDaemon(true);
        t.start();
    }

    private boolean netOk() {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL("https://dpaste.org/api/").openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(3000);
            c.setRequestMethod("HEAD");
            int code = c.getResponseCode();
            return code > 0 && code < 500;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------- 飞行操作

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
        sb.setMax(90);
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
                    if (speedBtn != null) speedBtn.setText(speedLabel());
                    Logger.i("cfg", "speed=" + v);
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
            Logger.i("fly", "takeoff...");
            tello.commandAsync("takeoff", 6000, resp -> {
                Logger.i("fly", "takeoff => " + resp);
                if (resp.toLowerCase().startsWith("ok")) {
                    tello.flying = true;
                    runOnUiThread(() -> { if (takeoffBtn != null) takeoffBtn.setText("一键降落"); });
                } else runOnUiThread(() -> toast("起飞失败：" + resp));
            });
        } else doLand("land");
    }

    private void doLand(String cmd) {
        Logger.i("fly", cmd);
        tello.flying = false;
        if (takeoffBtn != null) takeoffBtn.setText("一键起飞");
        tello.zeroRc();
        tello.commandAsync(cmd, 8000, resp -> {
            Logger.i("fly", cmd + " => " + resp);
            if (!resp.toLowerCase().startsWith("ok"))
                runOnUiThread(() -> toast(cmd + " 回复：" + resp));
        });
    }

    // ---------------------------------------------------------- 图传

    private void toggleStream() {
        if (!streaming) {
            Logger.i("video", "streamon...");
            tello.commandAsync("streamon", 8000, resp -> {
                Logger.i("video", "streamon => " + resp);
                if (resp.toLowerCase().startsWith("ok")) {
                    streaming = true;
                    videoRetry = 0;
                    lastVideoPackets = -1;
                    streamStartAt = System.currentTimeMillis();
                    runOnUiThread(() -> {
                        if (streamBtn != null) streamBtn.setText("图传关");
                        if (debugTv != null) debugTv.setVisibility(View.VISIBLE);
                    });
                    startDecoder();
                } else runOnUiThread(() -> toast("图传开启失败：" + resp));
            });
        } else {
            Logger.i("video", "streamoff");
            tello.commandAsync("streamoff");
            streaming = false;
            if (decoder != null) decoder.stop();
            decoder = null;
            runOnUiThread(() -> {
                if (streamBtn != null) streamBtn.setText("图传开");
                if (debugTv != null)
                    debugTv.setVisibility(prefs.getBoolean("debug_overlay", false) ? View.VISIBLE : View.GONE);
            });
        }
    }

    private void restartStream() {
        Logger.i("video", "restart stream");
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
        if (surface == null) return;
        Surface surf = surface.getHolder().getSurface();
        if (surf == null || !surf.isValid()) return;
        if (decoder != null) decoder.stop();
        decoder = new H264Decoder(surf);
        decoder.start();
        Logger.i("video", "decoder started");
    }

    // ---------------------------------------------------------- 双摄

    private String camLabel() {
        return prefs.getBoolean("downvision", false) ? "镜头:下视" : "镜头:前视";
    }

    private void toggleCam() {
        final boolean target = !prefs.getBoolean("downvision", false);
        Logger.i("cam", "downvision -> " + (target ? "1" : "0"));
        tello.commandAsync("downvision " + (target ? "1" : "0"), 3000, resp -> {
            Logger.i("cam", "downvision => " + resp);
            if (resp.toLowerCase().startsWith("ok")) {
                prefs.edit().putBoolean("downvision", target).apply();
                runOnUiThread(() -> {
                    if (camBtn != null) camBtn.setText(camLabel());
                    toast(target ? "已切到下视摄像头" : "已切到前视摄像头");
                });
                if (streaming) runOnUiThread(this::restartStream);
            } else runOnUiThread(() -> toast("切换失败：" + resp));
        });
    }

    // ---------------------------------------------------------- 拍照/录像

    private interface BmpCb { void on(Bitmap b); }

    private void pixelCopyTo(final BmpCb done) {
        try {
            if (surface == null || surface.getWidth() == 0) { done.on(null); return; }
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

    private void setRecordStyle(boolean recordingNow) {
        if (recordBtn == null) return;
        recordBtn.setText(recordingNow ? "■停录" : "录像");
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(recordingNow ? 0xFFC62828 : 0xFF2B3947);
        gd.setStroke(dp(2), 0xFFFFD54A);
        gd.setCornerRadius(dp(14));
        recordBtn.setBackground(gd);
    }

    private void toggleRecord() {
        if (!recording) {
            if (!streaming) { toast("请先开启图传"); return; }
            recordDir = new File(photoDir(), "REC_" + ts());
            recordDir.mkdirs();
            recording = true;
            setRecordStyle(true);
            main.postDelayed(recordTick, 200);
            toast("开始录像（连拍序列帧）");
        } else {
            recording = false;
            main.removeCallbacks(recordTick);
            setRecordStyle(false);
            toast("已保存到：" + (recordDir != null ? recordDir.getAbsolutePath() : ""));
        }
    }

    // ---------------------------------------------------------- 对话框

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
                + "② 打开App自动握手\n"
                + "③ 「图传开」看实时画面；左上角有实时统计\n"
                + "④ 一键起飞后：左摇杆＝油门+偏航 右摇杆＝前后+左右\n"
                + "     松手自动回正悬停\n"
                + "⑤ 点电量图标打开实时遥测面板\n"
                + "⑥ 「紧急停止」直接停桨坠落——仅紧急使用！\n"
                + "⑦ 电量<20%立即降落\n"
                + "⑧ 「灯效」控制顶部LED与8×8点阵\n"
                + "⑨ 「镜头」切换前视/下视双摄\n"
                + "⑩ 日志自动记录，回到有网环境自动上传");
        dlg("RMTT 操控 v" + Updater.VERSION_NAME, tv);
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
        boolean auto = prefs.getBoolean("auto_upload", true);
        String[] items = {
                "摇杆模式：" + (swap ? "右手油门（已互换）" : "左手油门（默认）"),
                "调试浮层：" + (dbg ? "开" : "关"),
                "自动上传日志：" + (auto ? "开" : "关"),
                "关于 / 版本"
        };
        new AlertDialog.Builder(this).setTitle("设置").setItems(items, (d, which) -> {
            switch (which) {
                case 0:
                    prefs.edit().putBoolean("swap_sticks", !swap).apply();
                    toast("已切换为" + (!swap ? "右手油门" : "左手油门"));
                    break;
                case 1:
                    prefs.edit().putBoolean("debug_overlay", !dbg).apply();
                    if (debugTv != null) debugTv.setVisibility(!dbg ? View.VISIBLE : View.GONE);
                    refreshDebugOverlay();
                    break;
                case 2:
                    prefs.edit().putBoolean("auto_upload", !auto).apply();
                    toast(!auto ? "已开启自动上传日志" : "已关闭自动上传");
                    break;
                case 3:
                    toast("RMTT操控 v" + Updater.VERSION_NAME + " (code " + Updater.VERSION_CODE + ")");
                    break;
            }
        }).show();
    }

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
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(hudButton("上传本次日志", () -> {
            File f = Logger.current();
            if (f == null) { toast("日志未初始化"); return; }
            toast("上传中…");
            LogUploader.upload(f, url -> {
                if (url != null) { copyClip(url); toast("链接已复制：\n" + url); }
                else toast("上传失败（无网络或源不可达）");
            });
        }));
        col.addView(row2);
        dlg("控制台", col);
    }

    // ---------------------------------------------------------- 实时遥测

    private void showTelemetry() {
        ScrollView sc = new ScrollView(this);
        final TextView tv = new TextView(this);
        tv.setTextSize(13f);
        tv.setTextColor(Color.WHITE);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setPadding(dp(16), dp(10), dp(16), dp(10));
        sc.addView(tv);
        AlertDialog d = new AlertDialog.Builder(this).setTitle("实时遥测").setView(sc)
                .setPositiveButton("关闭", null).create();
        d.show();
        final Runnable upd = new Runnable() {
            @Override public void run() {
                if (!d.isShowing()) return;
                Map<String, String> q = tello.queryValues();
                StringBuilder sb = new StringBuilder();
                sb.append("连接：").append(tello.connected ? "已连接" : "未连接")
                  .append(tello.flying ? "（飞行中）" : "").append("\n");
                sb.append("操控开关：").append(tello.armed ? "开" : "关").append("\n");
                sb.append("电量：").append(tello.lastBattery >= 0 ? tello.lastBattery + "%" : "--").append("\n");
                sb.append("速度设定：").append(tello.speedCmS).append(" cm/s\n");
                Float h = pf(q.get("h")), tt = pf(q.get("time")), wf = pf(q.get("wifi"));
                sb.append("高度：").append(h != null ? Math.round(h) + " dm" : "--").append("\n");
                sb.append("飞行时长：").append(tt != null && tt > 0 ? Math.round(tt) + " s" : "--").append("\n");
                if (wf != null && wf > 0) sb.append("WiFi干扰值：").append(Math.round(wf)).append("\n");
                sb.append("状态包：").append(tello.statePackets.get())
                  .append("　延迟：").append(String.format(Locale.US, "%.1fs", tello.stateAgeSec())).append("\n");
                sb.append("指令发送：").append(tello.cmdSent.get()).append("\n");
                sb.append("解码：").append(decoder != null ? decoder.stats() : "未启动").append("\n");
                tv.setText(sb.toString());
                main.postDelayed(this, 500);
            }
        };
        main.post(upd);
    }
}
