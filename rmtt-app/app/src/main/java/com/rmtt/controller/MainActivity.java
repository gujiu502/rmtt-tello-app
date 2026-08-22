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
    private TextView connPill, takeoffBtn, speedBtn, recordBtn, armBtn;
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

    private boolean camBusy = false;
    private boolean restarting = false;
    private boolean pendingRestart = false;
    private boolean startingVideo = false;
    private int videoAttempts = 0;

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
                tello.sendExt("EXT led 0 0 0 0");   // 断连自动关灯省电
                tello.sendExt("EXT mled c");
            } else {
                String unit = detectUnit();
                Logger.i("conn", "unit=" + unit);
                toast("已连接 " + unit);
                streaming = false;
                startingVideo = false;
                videoAttempts = 0;
                main.postDelayed(() -> { if (tello.connected) startVideo(); }, 1200);
                if (prefs.getBoolean("downvision", false))
                    tello.commandAsync("downvision 1", 2000, null);
            }
        });
        tello.onState = m -> runOnUiThread(() -> {
            try { updateTelemetry(m); } catch (Exception e) { Logger.i("ui", "telemetry: " + e); }
        });

        tello.startRcLoop();
        // 读WiFi SSID需要定位权限（安卓8+），静默请求一次
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, 100);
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
        tello.sendExt("EXT led 0 0 0 0");
        tello.sendExt("EXT mled c");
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

    // ---------------------------------------------------------- 主界面（自写绝对定位引擎）

    private interface HudPos { void place(View v, int W, int H); }
    private final List<Object[]> hudKids = new ArrayList<>();

    private void addHud(View v, int wPx, int hPx, HudPos pos) {
        hudKids.add(new Object[]{v, wPx, hPx, pos});
    }

    /** 手写绝对定位容器：不经过系统 gravity/measure，直接按像素钉位置 */
    private class HudLayout extends ViewGroup {
        private final List<Object[]> kids;

        HudLayout(android.content.Context c, List<Object[]> kids) {
            super(c);
            this.kids = kids;
        }

        private int fixW = -1, fixH = -1;

        /** 弹窗内使用：ScrollView里测量规格为UNSPECIFIED(尺寸0)，必须钉死画布大小 */
        void setFixedSize(int w, int h) { fixW = w; fixH = h; }

        @Override protected void onMeasure(int wm, int hm) {
            if (fixW > 0 && fixH > 0) {
                for (Object[] k : kids) {
                    int w = (Integer) k[1], h = (Integer) k[2];
                    if (w < 0) w = fixW;
                    if (h < 0) h = fixH;
                    ((View) k[0]).measure(
                            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
                }
                setMeasuredDimension(fixW, fixH);
                return;
            }
            int W = MeasureSpec.getSize(wm), H = MeasureSpec.getSize(hm);
            for (Object[] k : kids) {
                View v = (View) k[0];
                int w = (Integer) k[1], h = (Integer) k[2];
                if (w < 0) w = W;
                if (h < 0) h = H;
                v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
            }
            setMeasuredDimension(W, H);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int W = r - l, H = b - t;
            for (Object[] k : kids) {
                ((HudPos) k[3]).place((View) k[0], W, H);
            }
        }
    }

    /** 8×8图案缩略图：直观预览保存的点阵，点按直接点亮 */
    private class PatternThumbView extends View {
        private final int[] px;
        PatternThumbView(android.content.Context c, int[] pixels) {
            super(c);
            this.px = pixels;
        }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            pt.setStyle(android.graphics.Paint.Style.FILL);
            pt.setColor(0xFF0B0F14);
            cv.drawRect(0, 0, getWidth(), getHeight(), pt);
            pt.setColor(0xFF3A4A5A);
            cv.drawRect(0, 0, getWidth() - 1, getHeight() - 1, pt);
            float cw = getWidth() / 8f, ch = getHeight() / 8f;
            for (int i = 0; i < 64 && i < px.length; i++)
                if (px[i] != 0) {
                    pt.setColor(px[i]);
                    cv.drawRect((i % 8) * cw + 1, (i / 8) * ch + 1, ((i % 8) + 1) * cw - 1, ((i / 8) + 1) * ch - 1, pt);
                }
        }
    }

    /** 调色盘色块：填充色+选中白框 */
    private class SwatchView extends View {
        final int color;
        private boolean sel;
        SwatchView(android.content.Context c, int col) {
            super(c);
            this.color = col;
        }
        void setSel(boolean s) {
            sel = s;
            invalidate();
        }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            pt.setStyle(android.graphics.Paint.Style.FILL);
            pt.setColor(color);
            cv.drawRect(0, 0, getWidth(), getHeight(), pt);
            pt.setStyle(android.graphics.Paint.Style.STROKE);
            pt.setStrokeWidth(dp(sel ? 3 : 1));
            pt.setColor(sel ? 0xFFFFFFFF : 0xFF3A4A5A);
            float hw = pt.getStrokeWidth() / 2f;
            cv.drawRect(hw, hw, getWidth() - hw, getHeight() - hw, pt);
        }
    }

    private void buildUi() {
        hudKids.clear();
        HudLayout root = new HudLayout(this, hudKids);
        root.setBackgroundColor(0xFF101216);

        // 视频层铺满
        surface = new SurfaceView(this);
        root.addView(surface);
        addHud(surface, -1, -1, (v, W, H) -> v.layout(0, 0, W, H));

        // ===== 顶栏左侧按钮序列 =====
        String[] tlNames = {"说明", "翻转", "弹跳", "掌上降落", "更多"};
        int[] tlW = {dp(62), dp(62), dp(62), dp(98), dp(62)};
        Runnable[] tlAct = {this::showHelp, this::showFlipMenu,
                () -> { Logger.i("fly", "bounce"); tello.commandAsync("bounce"); },
                () -> doLand("palm land"), this::showMoreMenu};
        int cur = dp(8);
        for (int i = 0; i < tlNames.length; i++) {
            final int x = cur, w = tlW[i];
            TextView btn = hudButton(tlNames[i], tlAct[i]);
            root.addView(btn);
            addHud(btn, w, dp(38), (v, W, H) ->
                    v.layout(x, dp(8), x + w, dp(46)));
            cur += w + dp(6);
        }

        // ===== 顶栏右侧：版本徽标 / 连接 / 电池 =====
        TextView ver = new TextView(this);
        ver.setText("v" + Updater.VERSION_NAME);
        ver.setTextColor(0xFFFFD54A);
        ver.setTypeface(Typeface.DEFAULT_BOLD);
        ver.setTextSize(16f);
        ver.setGravity(Gravity.CENTER);
        root.addView(ver);
        addHud(ver, dp(58), dp(24), (v, W, H) -> {
            int x = W - dp(8) - dp(88) - dp(6) - dp(92) - dp(6) - dp(58);
            v.layout(Math.max(dp(300), x), dp(15), Math.max(dp(358), x + dp(58)), dp(39));
        });

        connPill = hudButton("未连接", 0xFF7A1F27, () -> { if (!tello.connected) tello.connect(); });
        root.addView(connPill);
        addHud(connPill, dp(92), dp(38), (v, W, H) -> {
            int x = W - dp(8) - dp(88) - dp(6) - dp(92);
            v.layout(Math.max(dp(364), x), dp(8), Math.max(dp(456), x + dp(92)), dp(46));
        });

        batteryView = new BatteryView(this);
        batteryView.setOnClickListener(v -> showTelemetry());
        root.addView(batteryView);
        addHud(batteryView, dp(88), dp(26), (v, W, H) -> {
            int x = W - dp(8) - dp(88);
            v.layout(x, dp(14), x + dp(88), dp(40));
        });

        // ===== 左功能栏：镜头 / 灯效（图传自动开启；控制台在更多菜单）=====
        camBtn = hudButton(camLabel(), this::toggleCam);
        root.addView(camBtn);
        addHud(camBtn, dp(80), dp(38), (v, W, H) ->
                v.layout(dp(6), dp(54), dp(86), dp(92)));

        TextView lightBtn = hudButton("灯效", this::showLightPanel);
        root.addView(lightBtn);
        addHud(lightBtn, dp(80), dp(38), (v, W, H) ->
                v.layout(dp(6), dp(100), dp(86), dp(138)));

        // ===== 右功能栏（姿态仪左侧，避开右下摇杆）=====
        speedBtn = hudButton(speedLabel(), this::showSpeedDialog);
        root.addView(speedBtn);
        addHud(speedBtn, dp(84), dp(38), (v, W, H) -> {
            int x = W - dp(216);
            v.layout(x, dp(54), x + dp(84), dp(92));
        });

        TextView photoBtn = hudButton("拍照", this::takePhoto);
        root.addView(photoBtn);
        addHud(photoBtn, dp(84), dp(38), (v, W, H) -> {
            int x = W - dp(216);
            v.layout(x, dp(100), x + dp(84), dp(138));
        });

        recordBtn = hudButton("录像", this::toggleRecord);
        root.addView(recordBtn);
        addHud(recordBtn, dp(84), dp(38), (v, W, H) -> {
            int x = W - dp(216);
            v.layout(x, dp(146), x + dp(84), dp(184));
        });

        // ===== 底部：双摇杆 + 中央飞行键 =====
        int S = dp(148);
        JoystickView leftStick = new JoystickView(this, "油门", "偏航",
                (x2, y2) -> applyStick(x2, y2, true));
        root.addView(leftStick);
        addHud(leftStick, S, S, (v, W, H) ->
                v.layout(dp(14), H - S - dp(8), dp(14) + S, H - dp(8)));

        JoystickView rightStick = new JoystickView(this, "", "前后左右",
                (x2, y2) -> applyStick(x2, y2, false));
        root.addView(rightStick);
        addHud(rightStick, S, S, (v, W, H) ->
                v.layout(W - dp(14) - S, H - S - dp(8), W - dp(14), H - dp(8)));

        takeoffBtn = hudButton("一键起飞", 0xFF157A55, this::toggleTakeoff);
        root.addView(takeoffBtn);
        addHud(takeoffBtn, dp(136), dp(42), (v, W, H) -> {
            int cx = W / 2 - dp(68);
            v.layout(cx, H - dp(194), cx + dp(136), H - dp(152));
        });

        TextView stopBtn = hudButton("Stop悬停", 0xFF454545, () -> {
            tello.zeroRc();
            Logger.i("fly", "stop");
            tello.commandAsync("stop");
        });
        root.addView(stopBtn);
        addHud(stopBtn, dp(136), dp(36), (v, W, H) -> {
            int cx = W / 2 - dp(68);
            v.layout(cx, H - dp(146), cx + dp(136), H - dp(110));
        });

        TextView emergencyBtn = hudButton("紧急停止", 0xFFC62828, () -> {
            Logger.i("fly", "EMERGENCY");
            tello.flying = false;
            if (takeoffBtn != null) takeoffBtn.setText("一键起飞");
            tello.commandAsync("emergency");
        });
        root.addView(emergencyBtn);
        addHud(emergencyBtn, dp(136), dp(44), (v, W, H) -> {
            int cx = W / 2 - dp(68);
            v.layout(cx, H - dp(104), cx + dp(136), H - dp(60));
        });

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
        root.addView(armBtn);
        addHud(armBtn, dp(136), dp(34), (v, W, H) -> {
            int cx = W / 2 - dp(68);
            v.layout(cx, H - dp(54), cx + dp(136), H - dp(20));
        });

        // ===== 悬浮信息层 =====
        attitude = new AttitudeIndicator(this);
        attitude.setVisibility(View.GONE);
        root.addView(attitude);
        addHud(attitude, dp(116), dp(116), (v, W, H) ->
                v.layout(W - dp(124), dp(52), W - dp(8), dp(168)));

        htText = new TextView(this);
        htText.setTextSize(12f);
        htText.setTextColor(0xFFFFFFFF);
        htText.setTypeface(Typeface.MONOSPACE);
        htText.setGravity(Gravity.RIGHT);
        root.addView(htText);
        addHud(htText, dp(160), dp(18), (v, W, H) ->
                v.layout(W - dp(170), dp(172), W - dp(10), dp(190)));

        debugTv = new TextView(this);
        debugTv.setTextSize(10f);
        debugTv.setTextColor(0xFF7CE87C);
        debugTv.setTypeface(Typeface.MONOSPACE);
        debugTv.setVisibility(prefs.getBoolean("debug_overlay", false) ? View.VISIBLE : View.GONE);
        root.addView(debugTv);
        addHud(debugTv, dp(220), dp(120), (v, W, H) ->
                v.layout(dp(96), dp(52), dp(316), dp(172)));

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
                toast("检测到已落地，日志将自动上传；灯光已关闭省电");
                queueUploadCurrent();
                tello.sendExt("EXT led 0 0 0 0");
                tello.sendExt("EXT mled c");
                Logger.i("fly", "auto-land detected, lights off");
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

    private final java.util.concurrent.atomic.AtomicBoolean logUploading =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void startLogUploader() {
        Thread t = new Thread(() -> {
            for (int i = 0; i < 60; i++) {
                final File f = pendingUpload;
                if (f != null && prefs.getBoolean("auto_upload", true) && netOk()) {
                    if (!logUploading.compareAndSet(false, true)) return;
                    try {
                        LogUploader.upload(f, prefs.getString("gh_token", ""), url -> {
                            if (url != null) {
                                copyClip(url);
                                toast("飞行日志已上传(链接已复制)：\n" + url);
                                Logger.i("log", "uploaded: " + url);
                                pendingUpload = null;
                            }
                        });
                    } finally {
                        logUploading.set(false);
                    }
                    return;
                }
                if (pendingUpload == null) return;
                try { Thread.sleep(15000); } catch (Exception e) { return; }
            }
        }, "log-watch");
        t.setDaemon(true);
        t.start();
    }

    /** 每次降落：排队上传本次日志（无网时挂起，一有网立即传） */
    private void queueUploadCurrent() {
        if (!prefs.getBoolean("auto_upload", true)) return;
        try {
            File f = Logger.current();
            if (f != null && f.exists()) {
                pendingUpload = f;
                Logger.i("log", "landed → queue upload " + f.getName());
                startLogUploader();
            }
        } catch (Exception ignored) {}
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
            tello.flying = true;   // 乐观置位：按下立即变“一键降落”
            runOnUiThread(() -> { if (takeoffBtn != null) takeoffBtn.setText("一键降落"); });
            tello.commandAsync("takeoff", 6000, resp -> {
                Logger.i("fly", "takeoff => " + resp);
                if (!resp.toLowerCase().startsWith("ok")) {
                    tello.flying = false;
                    runOnUiThread(() -> {
                        if (takeoffBtn != null) takeoffBtn.setText("一键起飞");
                        toast("起飞失败：" + resp);
                    });
                }
            });
        } else doLand("land");
    }

    private void doLand(String cmd) {
        Logger.i("fly", cmd);
        queueUploadCurrent();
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

    /** 单飞重启：重复请求排队而不是叠加，避免快速切镜头时互相踩踏 */
    private void restartStream() {
        if (restarting) { pendingRestart = true; return; }
        restarting = true;
        Logger.i("video", "restart stream");
        tello.commandAsync("streamoff");
        if (decoder != null) decoder.stop();
        decoder = null;
        main.postDelayed(() -> tello.commandAsync("streamon", 8000, resp -> {
            Logger.i("video", "re-streamon => " + resp);
            if (resp.toLowerCase().startsWith("ok")) {
                streamStartAt = System.currentTimeMillis();
                lastVideoPackets = -1;
                startDecoder();
            }
            restarting = false;
            if (pendingRestart) { pendingRestart = false; restartStream(); }
        }), 900);
    }

    /** 连接后自动开启图传（无需手动按钮），失败自动重试至多5次 */
    private void startVideo() {
        if (!tello.connected || streaming || startingVideo) return;
        if (videoAttempts >= 5) return;
        videoAttempts++;
        startingVideo = true;
        Logger.i("video", "auto streamon #" + videoAttempts);
        tello.commandAsync("streamon", 8000, resp -> {
            Logger.i("video", "auto streamon => " + resp);
            startingVideo = false;
            if (resp.toLowerCase().startsWith("ok")) {
                streaming = true;
                videoRetry = 0;
                lastVideoPackets = -1;
                streamStartAt = System.currentTimeMillis();
                runOnUiThread(() -> { if (debugTv != null) debugTv.setVisibility(View.VISIBLE); });
                startDecoder();
            } else {
                runOnUiThread(() -> toast("图传自动开启失败，稍后重试"));
                main.postDelayed(() -> startVideo(), 4000);
            }
        });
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
        if (!tello.connected) { toast("未连接无人机"); return; }
        if (camBusy || restarting) { toast("镜头切换中，请稍候…"); return; }
        final boolean target = !prefs.getBoolean("downvision", false);
        camBusy = true;
        Logger.i("cam", "downvision -> " + (target ? "1" : "0"));
        tello.commandAsync("downvision " + (target ? "1" : "0"), 3000, resp -> {
            Logger.i("cam", "downvision => " + resp);
            if (resp.toLowerCase().startsWith("ok")) {
                prefs.edit().putBoolean("downvision", target).apply();
                runOnUiThread(() -> {
                    if (camBtn != null) camBtn.setText(camLabel());
                    toast(target ? "已切到下视摄像头" : "已切到前视摄像头");
                });
                if (streaming) restartStream();
            } else runOnUiThread(() -> toast("切换失败：" + resp));
            main.postDelayed(() -> camBusy = false, 5000);   // 冷却，防连点卡死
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
        String[] items = {"切换速度…", "控制台", "设置…", "检查更新", "重启无人机(reboot)", "使用说明", "我的机器(RMTT-NOx)…", "WiFi连接帮助"};
        new AlertDialog.Builder(this).setTitle("更多").setItems(items, (d, which) -> {
            switch (which) {
                case 0: showSpeedDialog(); break;
                case 1: showConsole(); break;
                case 2: showSettings(); break;
                case 3: toast("正在检查更新…"); Updater.check(this, false, null); break;
                case 4: tello.commandAsync("reboot"); break;
                case 5: showHelp(); break;
                case 6: pickUnit(); break;
                case 7: wifiHelper(); break;
            }
        }).show();
    }

    /** 识别当前连接的无人机：优先读WiFi SSID，失败用手动设定 */
    private String detectUnit() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            String ssid = wm.getConnectionInfo().getSSID();
            if (ssid != null) {
                ssid = ssid.replace("\"", "").trim();
                if (ssid.toUpperCase().startsWith("RMTT")) {
                    prefs.edit().putString("unit_name", ssid).apply();
                    return ssid;
                }
            }
        } catch (Exception ignored) {}
        return prefs.getString("unit_name", "未知机器");
    }

    /** 手动指定当前使用的机器编号 */
    private void pickUnit() {
        final String[] opts = {"RMTT-NO1", "RMTT-NO2", "RMTT-NO3", "手动输入…"};
        new AlertDialog.Builder(this).setTitle("我当前用的是哪台？")
                .setItems(opts, (d, w) -> {
                    if (w < 3) {
                        prefs.edit().putString("unit_name", opts[w]).apply();
                        toast("已记录：" + opts[w] + "，日志会带上编号");
                    } else {
                        EditText in = new EditText(this);
                        in.setSingleLine(true);
                        in.setHint("如 RMTT-NO4");
                        in.setTextColor(Color.WHITE);
                        in.setHintTextColor(0xFF8A9AA8);
                        new AlertDialog.Builder(this).setTitle("输入机器名").setView(in)
                                .setPositiveButton("保存", (d2, w2) -> {
                                    String n = in.getText().toString().trim();
                                    if (!n.isEmpty()) {
                                        prefs.edit().putString("unit_name", n).apply();
                                        toast("已记录：" + n);
                                    }
                                }).setNegativeButton("取消", null).show();
                    }
                }).show();
    }

    /** WiFi连接帮助：预填通用密码，推送系统建议网络 */
    private void wifiHelper() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(0));
        TextView tip = new TextView(this);
        tip.setText("手机需连接到无人机的WiFi才能控制。\n通用密码已内置，点「推送给系统」后下拉通知栏确认自动连接。");
        tip.setTextColor(Color.WHITE); tip.setTextSize(13f);
        box.addView(tip);
        EditText sIn = new EditText(this); sIn.setSingleLine(true); sIn.setHint("WiFi名称");
        sIn.setText(prefs.getString("unit_ssid", "RMTT-NO3"));
        sIn.setTextColor(Color.WHITE); sIn.setHintTextColor(0xFF8A9AA8);
        box.addView(sIn);
        EditText pIn = new EditText(this); pIn.setSingleLine(true); pIn.setHint("密码");
        pIn.setText(prefs.getString("wifi_pass", "12345678900"));
        pIn.setTextColor(Color.WHITE); pIn.setHintTextColor(0xFF8A9AA8);
        box.addView(pIn);
        new AlertDialog.Builder(this).setTitle("WiFi连接帮助")
                .setView(box)
                .setPositiveButton("推送给系统", (d, w) -> {
                    String ssid = sIn.getText().toString().trim();
                    String pass = pIn.getText().toString().trim();
                    if (ssid.isEmpty()) { toast("名称不能为空"); return; }
                    prefs.edit().putString("unit_ssid", ssid).putString("wifi_pass", pass).apply();
                    pushWifiSuggestion(ssid, pass);
                })
                .setNegativeButton("关闭", null).show();
    }

    private void pushWifiSuggestion(String ssid, String pass) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
                java.util.ArrayList<android.net.wifi.WifiNetworkSuggestion> list = new java.util.ArrayList<>();
                list.add(new android.net.wifi.WifiNetworkSuggestion.Builder()
                        .setSsid(ssid)
                        .setWpa2Passphrase(pass)
                        .build());
                int r = wm.addNetworkSuggestions(list);
                toast(r == 0 ? "已推送 " + ssid + "，下拉通知栏确认连接" : "系统返回码:" + r);
            } else {
                toast("请到 系统设置-WiFi 手动连接 " + ssid);
            }
        } catch (Exception e) {
            toast("推送失败：" + e.getMessage());
        }
    }

    private void showSettings() {
        boolean swap = prefs.getBoolean("swap_sticks", false);
        boolean dbg = prefs.getBoolean("debug_overlay", false);
        boolean auto = prefs.getBoolean("auto_upload", true);
        String[] items = {
                "摇杆模式：" + (swap ? "右手油门（已互换）" : "左手油门（默认）"),
                "调试浮层：" + (dbg ? "开" : "关"),
                "自动上传日志：" + (auto ? "开" : "关"),
                "GitHub 日志令牌：" + (prefs.getString("gh_token", "").isEmpty()
                        ? "未配置（走公共粘贴源）" : "已配置（发GitHub Issues）"),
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
                case 3: editGithubToken(); break;
                case 4:
                    toast("RMTT操控 v" + Updater.VERSION_NAME + " (code " + Updater.VERSION_CODE + ")");
                    break;
            }
        }).show();
    }

    private void editGithubToken() {
        EditText et = new EditText(this);
        et.setHint("粘贴细粒度令牌（仅限日志仓库的 Issues 权限）");
        et.setText(prefs.getString("gh_token", ""));
        new AlertDialog.Builder(this).setTitle("GitHub 日志令牌")
                .setView(et)
                .setPositiveButton("保存", (dd, ww) -> {
                    String tk = et.getText().toString().trim();
                    prefs.edit().putString("gh_token", tk).apply();
                    toast(tk.isEmpty() ? "已清空：日志走公共粘贴源"
                            : "已保存：日志将发布到 " + LogUploader.LOG_REPO);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private TextView label(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextColor(0xFF25C6F0);
        tv.setTextSize(14f);
        tv.setPadding(0, dp(8), 0, dp(4));
        return tv;
    }

    // ---------------------------------------------------------- 灯光 / 点阵（调色盘版）

    private static final int[][] PALETTE = {{255,30,30},{255,130,0},{255,220,0},{0,225,80},{0,205,255},{0,90,255},{165,0,255},{255,60,150},{245,245,245},{125,132,140},{255,175,85},{20,20,24}};

    private List<org.json.JSONObject> loadPatterns() {
        List<org.json.JSONObject> out = new ArrayList<>();
        try {
            org.json.JSONArray arr = new org.json.JSONArray(prefs.getString("mled_patterns", "[]"));
            for (int i = 0; i < arr.length(); i++) out.add(arr.getJSONObject(i));
        } catch (Exception ignored) {}
        return out;
    }

    private void savePatterns(List<org.json.JSONObject> list) {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (org.json.JSONObject o : list) arr.put(o);
        prefs.edit().putString("mled_patterns", arr.toString()).apply();
    }

    /** 点亮点阵（多色）：按颜色分组，每组先 EXT mled gc 设色再逐点点亮 */
    private void sendPattern(final int[] cols) {
        if (!tello.connected) { toast("未连接无人机"); return; }
        if (cols == null || cols.length < 64) { toast("图案数据无效"); return; }
        boolean any = false;
        for (int c : cols) if (c != 0) { any = true; break; }
        if (!any) { toast("画板是空的"); return; }
        tello.sendExt("EXT mled c", 400);
        new Thread(() -> {
            java.util.List<int[]> groups = new ArrayList<>();   // 出现顺序的颜色组 {r,g,b}
            for (int v : cols) {
                int c = v & 0xFFFFFF;
                if (c == 0) continue;
                boolean has = false;
                for (int[] g : groups)
                    if (((g[0] << 16) | (g[1] << 8) | g[2]) == c) { has = true; break; }
                if (!has) groups.add(new int[]{(c >> 16) & 255, (c >> 8) & 255, c & 255});
            }
            int n = 0;
            for (int[] gc2 : groups) {
                tello.sendExt("EXT mled gc " + gc2[0] + " " + gc2[1] + " " + gc2[2], 400);
                for (int y = 0; y < 8; y++)
                    for (int x = 0; x < 8; x++) {
                        int c = cols[y * 8 + x] & 0xFFFFFF;
                        if (c == ((gc2[0] << 16) | (gc2[1] << 8) | gc2[2])) {
                            tello.sendExt("EXT mled g" + x + " " + y + " on", 150);
                            n++;
                            try { Thread.sleep(15); } catch (Exception ignored) {}
                        }
                    }
            }
            final int nn = n, gn = groups.size();
            Logger.i("ext", "mled draw " + nn + " cells / " + gn + " colors");
            runOnUiThread(() -> toast("已发送 " + nn + " 个点（" + gn + " 种颜色）"));
        }, "mled-draw").start();
    }

    private int[] painterColors(MatrixPainterView p) {
        int[] out = new int[64];
        for (int y = 0; y < 8; y++)
            for (int x = 0; x < 8; x++)
                out[y * 8 + x] = p.cells[y][x];
        return out;
    }

    private void showLightPanel() {
        final int CW = dp(340), CH = dp(716);
        final List<Object[]> kids = new ArrayList<>();
        final HudLayout canvas = new HudLayout(this, kids);
        canvas.setBackgroundColor(0xFF11161D);
        canvas.setFixedSize(CW, CH);

        class P {
            void btn(String txt, int x, int y, int w, int h, Runnable act) {
                TextView b = hudButton(txt, act);
                canvas.addView(b);
                kids.add(new Object[]{b, w, h, (HudPos) (v, W, H) -> v.layout(x, y, x + w, y + h)});
            }
            void lab(String s, int x, int y, int w) {
                TextView tv = new TextView(MainActivity.this);
                tv.setText(s); tv.setTextColor(0xFFFFFFFF); tv.setTextSize(13f); tv.setTypeface(Typeface.DEFAULT_BOLD);
                canvas.addView(tv);
                kids.add(new Object[]{tv, w, dp(18), (HudPos) (v, W, H) -> v.layout(x, y, x + w, y + dp(18))});
            }
            void line(int y) {
                View ln = new View(MainActivity.this);
                ln.setBackgroundColor(0xFF2E3C4A);
                canvas.addView(ln);
                kids.add(new Object[]{ln, dp(316), dp(2), (HudPos) (v, W, H) -> v.layout(dp(12), y, dp(328), y + dp(2))});
            }
        }
        final P p = new P();

        // ================= 顶部 LED =================
        p.lab("顶部 LED：选模式，再点下面的调色盘", dp(10), dp(6), dp(320));
        final int[] mode = {1};
        final String[] modeNames = {"熄灭", "常亮", "闪烁", "呼吸"};
        final List<TextView> modeBtns = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            final int xx = dp(10) + i * dp(82);
            TextView b = hudButton(modeNames[i], () -> {
                mode[0] = idx;
                for (int j = 0; j < modeBtns.size(); j++)
                    modeBtns.get(j).setText((j == idx ? "[" : "") + modeNames[j] + (j == idx ? "]" : ""));
            });
            b.setPadding(dp(8), dp(1), dp(8), dp(2));
            b.setTextSize(13f);
            modeBtns.add(b);
            canvas.addView(b);
            kids.add(new Object[]{b, dp(78), dp(30), (HudPos) (v, W, H) -> v.layout(xx, dp(26), xx + dp(78), dp(56))});
        }

        final List<SwatchView> ledSw = new ArrayList<>();
        for (int i = 0; i < PALETTE.length; i++) {
            final int idx = i;
            final int xx = dp(10) + (i % 6) * dp(55);
            final int yy = dp(62) + (i / 6) * dp(38);
            SwatchView sv = new SwatchView(this, Color.rgb(PALETTE[i][0], PALETTE[i][1], PALETTE[i][2]));
            sv.setOnClickListener(v -> {
                for (SwatchView s : ledSw) s.setSel(false);
                sv.setSel(true);
                if (!tello.connected) { toast("未连接"); return; }
                tello.sendExt("EXT led " + mode[0] + " " + PALETTE[idx][0] + " " + PALETTE[idx][1] + " " + PALETTE[idx][2], 1200);
            });
            ledSw.add(sv);
            canvas.addView(sv);
            kids.add(new Object[]{sv, dp(48), dp(32), (HudPos) (v, W, H) -> v.layout(xx, yy, xx + dp(48), yy + dp(32))});
        }
        p.btn("灯光自检", dp(10), dp(142), dp(150), dp(32), () -> {
            if (!tello.connected) { toast("未连接"); return; }
            toast("诊断扫描中，约15秒，盯着灯看");
            Logger.i("ext", "==== 诊断扫描开始 ====");
            // 第一步：纯静听，看有没有人主动往这个端口灌消息
            tello.listenExtOnly(3000);
            // 第二步：序列号确认型号
            tello.commandAsync("sn?", 3000, r -> Logger.i("probe", "sn? => " + r));
            // 第三步：对照指令
            tello.sendExt("EXT zzz 999", 700);          // 故意非法：看错误格式
            tello.sendExt("ext led 1 255 0 0", 700);    // 小写变体
            tello.sendExt("LED 1 255 0 0", 700);        // 无EXT前缀大写
            tello.sendExt("keepalive", 700);             // 我们自己发一次keepalive看回复
            tello.sendExt("EXT led 1 255 0 0", 900);     // 标准写法对照
            tello.sendExt("EXT mled c", 700);
            runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this).setTitle("诊断扫描")
                    .setMessage("正在执行：静听3秒→序列号→非法指令对照→大小写变体→keepalive测试。\n\n请盯着顶部灯和点阵屏，任何反应都告诉我。")
                    .setPositiveButton("知道了", null).show());
            runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this).setTitle("指令扫描")
                    .setMessage("正在逐条尝试13种指令变体（约10秒）\n\n请紧盯顶部灯和点阵屏，任何闪烁都告诉我。\n每条的真实回复已记录，飞完上传日志即可定位。")
                    .setPositiveButton("知道了", null).show());
        });

        // ================= 分界线 =================
        p.line(dp(184));

        // ================= 8×8 点阵 =================
        p.lab("8×8 点阵画板", dp(10), dp(194), dp(150));
        p.lab("点阵颜色（点亮前先选）", dp(168), dp(194), dp(165));

        final MatrixPainterView painter = new MatrixPainterView(this);
        canvas.addView(painter);
        kids.add(new Object[]{painter, dp(150), dp(150), (HudPos) (v, W, H) -> v.layout(dp(10), dp(216), dp(160), dp(366))});

        final int[] mxCol = {0, 205, 255};
        final List<SwatchView> mxSw = new ArrayList<>();
        for (int i = 0; i < PALETTE.length; i++) {
            final int idx = i;
            final int xx = dp(168) + (i % 3) * dp(53);
            final int yy = dp(216) + (i / 3) * dp(36);
            SwatchView sv = new SwatchView(this, Color.rgb(PALETTE[i][0], PALETTE[i][1], PALETTE[i][2]));
            if (i == 4) sv.setSel(true);
            sv.setOnClickListener(v -> {
                for (SwatchView s : mxSw) s.setSel(false);
                sv.setSel(true);
                mxCol[0] = PALETTE[idx][0]; mxCol[1] = PALETTE[idx][1]; mxCol[2] = PALETTE[idx][2];
                painter.setDrawColor(Color.rgb(mxCol[0], mxCol[1], mxCol[2]));   // 选色后画板立即换色
                if (!tello.connected) { toast("已选中：" + String.format("#%02X%02X%02X", mxCol[0], mxCol[1], mxCol[2]) + "（未连接）"); return; }
                tello.sendExt("EXT mled gc " + mxCol[0] + " " + mxCol[1] + " " + mxCol[2], 1000);
            });
            mxSw.add(sv);
            canvas.addView(sv);
            kids.add(new Object[]{sv, dp(46), dp(30), (HudPos) (v, W, H) -> v.layout(xx, yy, xx + dp(46), yy + dp(30))});
        }

        p.btn("清屏", dp(10), dp(374), dp(70), dp(30), () -> {
            painter.clear();
            if (tello.connected) tello.sendExt("EXT mled c", 800);
        });
        p.btn("发送绘制", dp(86), dp(374), dp(74), dp(30), () -> sendPattern(painterColors(painter)));
        p.btn("保存图案", dp(10), dp(410), dp(150), dp(32), () -> {
            EditText nameIn = new EditText(MainActivity.this);
            nameIn.setSingleLine(true);
            nameIn.setHint("图案名称");
            nameIn.setTextColor(Color.WHITE);
            nameIn.setHintTextColor(0xFF8A9AA8);
            new AlertDialog.Builder(MainActivity.this).setTitle("保存当前点阵")
                    .setView(nameIn)
                    .setPositiveButton("保存", (d, w) -> {
                        String n = nameIn.getText().toString().trim();
                        if (n.isEmpty()) n = "图案" + (loadPatterns().size() + 1);
                        try {
                            List<org.json.JSONObject> list = loadPatterns();
                            org.json.JSONObject o = new org.json.JSONObject();
                            o.put("n", n);
                            int[] cc = painterColors(painter);
                            StringBuilder shape = new StringBuilder();
                            org.json.JSONArray colsJ = new org.json.JSONArray();
                            for (int v : cc) {
                                shape.append(v != 0 ? '1' : '0');
                                colsJ.put(v & 0xFFFFFF);
                            }
                            o.put("c", shape.toString());
                            o.put("cols", colsJ);
                            list.add(o);
                            savePatterns(list);
                            toast("已保存：" + n + "，重开面板可见缩略图");
                        } catch (Exception ignored) {}
                    })
                    .setNegativeButton("取消", null).show();
        });

        // 右下：点阵滚动文字（方向下拉选择）
        p.lab("点阵滚动字", dp(168), dp(360), dp(160));
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("如 你好_RMTT");
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0xFF8A9AA8);
        input.setTextSize(13f);
        canvas.addView(input);
        kids.add(new Object[]{input, dp(158), dp(40), (HudPos) (v, W, H) -> v.layout(dp(168), dp(382), dp(326), dp(422))});

        final String[] dirCode = {"sr"};
        final String[] dirName = {"左到右"};
        final TextView[] dirBtn = new TextView[1];
        TextView dirBtn0 = hudButton("方向: 左到右", () -> {
            final String[] opts = {"左到右", "上到下"};
            final String[] codes = {"sr", "sd"};
            new AlertDialog.Builder(MainActivity.this).setTitle("选择滚动方向")
                    .setItems(opts, (d, w) -> {
                        dirCode[0] = codes[w];
                        dirName[0] = opts[w];
                        if (dirBtn[0] != null) dirBtn[0].setText("方向: " + dirName[0]);
                    }).show();
        });
        dirBtn0.setPadding(dp(8), dp(1), dp(8), dp(2));
        dirBtn0.setTextSize(12f);
        dirBtn[0] = dirBtn0;
        canvas.addView(dirBtn0);
        kids.add(new Object[]{dirBtn0, dp(96), dp(30), (HudPos) (v, W, H) -> v.layout(dp(168), dp(428), dp(264), dp(458))});

        p.btn("滚动", dp(272), dp(428), dp(54), dp(30), () -> {
            String tt = input.getText().toString().trim().replace(" ", "_");
            if (tt.isEmpty()) { toast("先输入文字"); return; }
            if (!tello.connected) { toast("未连接"); return; }
            tello.sendExt("EXT mled gc " + mxCol[0] + " " + mxCol[1] + " " + mxCol[2], 600);
            tello.sendExt("EXT mled " + dirCode[0] + " " + tt, 1500);
        });

                // ================= 分界线 =================
        p.line(dp(468));

        // ================= 我的图案（缩略图）=================
        p.lab("我的图案：点缩略图直接点亮 / 长按删除", dp(10), dp(476), dp(320));
        List<org.json.JSONObject> lib = loadPatterns();
        if (lib.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有保存图案。画好左上点阵 → 选颜色 → 保存图案，这里就会出现预览缩略图");
            empty.setTextColor(0xFFB8C4CE); empty.setTextSize(12f);
            canvas.addView(empty);
            kids.add(new Object[]{empty, dp(316), dp(40), (HudPos) (v, W, H) -> v.layout(dp(10), dp(500), dp(326), dp(540))});
        }
        for (int i = 0; i < lib.size() && i < 8; i++) {
            final String nm = lib.get(i).optString("n", "图案" + (i + 1));
            final int[] disp = new int[64];
            org.json.JSONArray cj = lib.get(i).optJSONArray("cols");
            if (cj != null) {
                for (int k = 0; k < 64 && k < cj.length(); k++)
                    disp[k] = cj.optInt(k, 0) == 0 ? 0 : 0xFF000000 | cj.optInt(k, 0);
            } else {
                String cs0 = lib.get(i).optString("c", "");
                int tint = Color.rgb(lib.get(i).optInt("r", 0), lib.get(i).optInt("g", 205), lib.get(i).optInt("b", 255));
                for (int k = 0; k < 64 && k < cs0.length(); k++)
                    if (cs0.charAt(k) == '1') disp[k] = tint;
            }
            final int[] px = disp;
            final int xx = dp(10) + (i % 4) * dp(82);
            final int yy = dp(500) + (i / 4) * dp(96);
            PatternThumbView thumb = new PatternThumbView(this, px);
            thumb.setOnClickListener(v -> sendPattern(px));
            thumb.setOnLongClickListener(v -> {
                new AlertDialog.Builder(MainActivity.this).setTitle("删除图案")
                        .setMessage("删除「" + nm + "」？")
                        .setPositiveButton("删除", (d, w) -> {
                            List<org.json.JSONObject> cur = loadPatterns();
                            for (int k = cur.size() - 1; k >= 0; k--)
                                if (nm.equals(cur.get(k).optString("n", ""))) cur.remove(k);
                            savePatterns(cur);
                            toast("已删除，重开面板刷新");
                        })
                        .setNegativeButton("取消", null).show();
                return true;
            });
            canvas.addView(thumb);
            kids.add(new Object[]{thumb, dp(62), dp(62), (HudPos) (v, W, H) -> v.layout(xx, yy, xx + dp(62), yy + dp(62))});
            TextView nm2 = new TextView(this);
            nm2.setText(nm); nm2.setTextColor(0xFFB8C4CE); nm2.setTextSize(10f);
            canvas.addView(nm2);
            kids.add(new Object[]{nm2, dp(78), dp(14), (HudPos) (v, W, H) -> v.layout(xx, yy + dp(64), xx + dp(78), yy + dp(78))});
        }

        ScrollView sv = new ScrollView(this);
        sv.addView(canvas, new ViewGroup.LayoutParams(CW, CH));
        AlertDialog d = new AlertDialog.Builder(this).setTitle("RMTT 灯光 / 点阵").setView(sv)
                .setPositiveButton("关闭", null).create();
        d.show();
        if (d.getWindow() != null)
            d.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void txtCmd(String prefix, EditText input) {
        String t = input.getText().toString().trim().replace(" ", "_");
        if (t.isEmpty()) return;
        if (!tello.connected) { toast("未连接无人机"); return; }
        tello.sendExt(prefix + t);
        Logger.i("ext", prefix + t);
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
            LogUploader.upload(f, prefs.getString("gh_token", ""), url -> {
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