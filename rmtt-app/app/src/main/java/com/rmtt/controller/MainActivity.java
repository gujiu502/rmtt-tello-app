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
                tello.sendExt("EXT led 0 0 0");   // 断连自动关灯省电
                tello.sendExt("EXT mled g " + zeros64());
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
        tello.sendExt("EXT led 0 0 0");
        tello.sendExt("EXT mled g " + zeros64());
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
        private final int[] pr, pb;
        PatternThumbView(android.content.Context c, int[] rv, int[] bv) {
            super(c);
            this.pr = rv;
            this.pb = bv;
        }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            pt.setStyle(android.graphics.Paint.Style.FILL);
            pt.setColor(0xFF0B0F14);
            cv.drawRect(0, 0, getWidth(), getHeight(), pt);
            pt.setColor(0xFF3A4A5A);
            cv.drawRect(0, 0, getWidth() - 1, getHeight() - 1, pt);
            float cw = getWidth() / 8f, ch = getHeight() / 8f;
            for (int i2 = 0; i2 < 64 && i2 < pr.length && i2 < pb.length; i2++)
                if (pr[i2] > 0 || pb[i2] > 0) {
                    pt.setColor(android.graphics.Color.rgb(pr[i2], 0, pb[i2]));
                    cv.drawRect((i2 % 8) * cw + 1, (i2 / 8) * ch + 1, ((i2 % 8) + 1) * cw - 1, ((i2 / 8) + 1) * ch - 1, pt);
                }
        }
    }

    /** Photoshop式取色器：上方饱和度/明度方格 + 下方色相条，松手回调 */
    private class ColorPickerView extends android.view.View {
        interface Pick { void done(int c); }
        private final android.graphics.RectF sv = new android.graphics.RectF();
        private final android.graphics.RectF hb = new android.graphics.RectF();
        float hue = 15f, sat = 0.92f, val = 0.96f;
        private final android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private Pick cb;
        private boolean inHue = false;
        void setPick(Pick p) { cb = p; }
        ColorPickerView(android.content.Context c) { super(c); }
        int color() { return Color.HSVToColor(new float[]{hue, sat, val}); }
        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            int bh = dp(20);
            sv.set(dp(2), dp(2), w - dp(2), h - bh - dp(8));
            hb.set(dp(2), h - bh, w - dp(2), h - dp(2));
        }
        @Override protected void onDraw(android.graphics.Canvas c) {
            pt.setStyle(android.graphics.Paint.Style.FILL); pt.setShader(null);
            pt.setColor(Color.HSVToColor(new float[]{hue, 1f, 1f}));
            c.drawRect(sv, pt);
            pt.setShader(new android.graphics.LinearGradient(sv.left, 0, sv.right, 0, 0xFFFFFFFF, 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(sv, pt);
            pt.setShader(new android.graphics.LinearGradient(0, sv.top, 0, sv.bottom, 0x00000000, 0xFF000000, android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(sv, pt);
            pt.setShader(null);
            int[] hc = {0xFFFF0000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF, 0xFFFF00FF, 0xFFFF0000};
            pt.setShader(new android.graphics.LinearGradient(hb.left, 0, hb.right, 0, hc, null, android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(hb, pt);
            pt.setShader(null);
            pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(dp(2));
            pt.setColor(color());
            c.drawCircle(sv.left + sat * sv.width(), sv.top + (1 - val) * sv.height(), dp(7), pt);
            pt.setColor(0xFFFFFFFF);
            c.drawCircle(hb.left + hue / 360f * hb.width(), hb.centerY(), dp(8), pt);
        }
        @Override public boolean onTouchEvent(android.view.MotionEvent e) {
            float x = e.getX(), y = e.getY();
            int act = e.getActionMasked();
            if (act == android.view.MotionEvent.ACTION_DOWN) inHue = hb.contains(x, y) || Math.abs(y - hb.centerY()) < dp(12);
            if (inHue) {
                hue = Math.max(0f, Math.min(359.9f, (x - hb.left) / hb.width() * 360f));
            } else {
                sat = Math.max(0f, Math.min(1f, (x - sv.left) / sv.width()));
                val = 1f - Math.max(0f, Math.min(1f, (y - sv.top) / sv.height()));
            }
            invalidate();
            if (act == android.view.MotionEvent.ACTION_UP && cb != null) cb.done(color());
            return true;
        }
    }

    /** 点阵混色方格：x=蓝量 y=红量，松手映射到官方四态 r/b/p/0 */
    private class MixPickView extends android.view.View {
        interface Pick { void done(int r, int b); }
        private android.graphics.Bitmap buf;
        private final android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private float px = 0.12f, py = 0.88f;
        private Pick cb;
        private Runnable live;
        void setLive(Runnable r) { live = r; }
        MixPickView(android.content.Context c) { super(c); }
        void setPick(Pick p) { cb = p; }
        char currentChar() {
            return py < 0.5f && px < 0.5f ? '0' : py >= 0.5f && px < 0.5f ? 'r' : py < 0.5f && px >= 0.5f ? 'b' : 'p';
        }
        void setAmounts(int red, int blue) {
            py = Math.max(0f, Math.min(1f, red / 255f));
            px = Math.max(0f, Math.min(1f, blue / 255f));
            invalidate();
                cb.done(Math.round(py * 255f), Math.round(px * 255f));
        }
        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            if (w <= 0 || h <= 0) return;
            buf = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.RGB_565);
            for (int cy = 0; cy < 48; cy++)
                for (int cx2 = 0; cx2 < 48; cx2++) {
                    float red = cy / 47f, blue = cx2 / 47f;
                    buf.setPixel(cx2, 47 - cy, android.graphics.Color.rgb(Math.round(236 * red), 0, Math.round(255 * blue)));
                }
        }
        @Override protected void onDraw(android.graphics.Canvas c) {
            pt.setStyle(android.graphics.Paint.Style.FILL); pt.setShader(null);
            if (buf != null) c.drawBitmap(buf, null, new android.graphics.RectF(0, 0, getWidth(), getHeight()), pt);
            pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(dp(2)); pt.setColor(0xFFFFFFFF);
            c.drawCircle(px * getWidth(), (1 - py) * getHeight(), dp(7), pt);
        }
        @Override public boolean onTouchEvent(android.view.MotionEvent e) {
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN && getParent() != null)
                getParent().requestDisallowInterceptTouchEvent(true);
            float x = e.getX(), y = e.getY();
            px = Math.max(0f, Math.min(1f, x / Math.max(1, getWidth())));
            py = Math.max(0f, Math.min(1f, 1f - y / Math.max(1, getHeight())));
            invalidate();
            if (live != null) live.run();
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_UP && cb != null)
                cb.done(Math.round(py * 255f), Math.round(px * 255f));
            return true;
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
        /* 速度横滑块（右摇杆上方） */
        final TextView spdTv = new TextView(this);
        spdTv.setText("速度:" + tello.speedCmS);
        spdTv.setTextColor(0xFFFFFFFF); spdTv.setTextSize(12f); spdTv.setTypeface(Typeface.MONOSPACE);
        spdTv.setGravity(Gravity.RIGHT);
        root.addView(spdTv);
        addHud(spdTv, dp(120), dp(20), (v, W, H) ->
                v.layout(W - dp(236), H - dp(214), W - dp(116), H - dp(194)));

        android.widget.SeekBar spdBar = new android.widget.SeekBar(this);
        spdBar.setMax(90);
        spdBar.setProgress(Math.max(0, Math.min(90, tello.speedCmS - 10)));
        spdBar.getProgressDrawable().setColorFilter(0xFFFFD54A, android.graphics.PorterDuff.Mode.SRC_IN);
        spdBar.getThumb().setColorFilter(0xFFFFD54A, android.graphics.PorterDuff.Mode.SRC_IN);
        spdBar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int pr, boolean fromUser) {
                spdTv.setText("速度:" + (pr + 10));
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) {
                int vs = s.getProgress() + 10;
                tello.speedCmS = vs;
                Logger.i("fly", "speed set " + vs);
                if (tello.connected) tello.commandAsync("speed " + vs);
            }
        });
        root.addView(spdBar);
        addHud(spdBar, dp(222), dp(30), (v, W, H) ->
                v.layout(W - dp(236), H - dp(192), W - dp(14), H - dp(162)));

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
        addHud(takeoffBtn, dp(112), dp(34), (v, W, H) ->
                v.layout(W / 2 - dp(56), H - dp(82), W / 2 + dp(56), H - dp(48)));


        TextView emergencyBtn = hudButton("紧急停止", 0xFFC62828, () -> {
            Logger.i("fly", "EMERGENCY");
            tello.flying = false;
            if (takeoffBtn != null) takeoffBtn.setText("一键起飞");
            tello.commandAsync("emergency");
        });
        root.addView(emergencyBtn);
        addHud(emergencyBtn, dp(112), dp(34), (v, W, H) ->
                v.layout(W / 2 - dp(56), H - dp(44), W / 2 + dp(56), H - dp(10)));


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
                tello.sendExt("EXT led 0 0 0");
                tello.sendExt("EXT mled g " + zeros64());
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
        } catch (Exception e) { Logger.i("app", "!! patterns load fail: " + e); }
        return out;
    }

    private void savePatterns(List<org.json.JSONObject> list) {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (org.json.JSONObject o : list) arr.put(o);
        prefs.edit().putString("mled_patterns", arr.toString()).apply();
        Logger.i("app", "patterns saved, count=" + list.size());
    }

    private static String ledCmd(int m, int r, int g, int b) {
        if (m == 0) return "EXT led 0 0 0";
        if (m == 1) return "EXT led " + r + " " + g + " " + b;
        if (m == 3) return "EXT led br 1.0 " + r + " " + g + " " + b;
        return "EXT led bl 2.0 " + r + " " + g + " " + b + " 0 0 0";
    }

    private static String zeros64() {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 64; k++) sb.append('0');
        return sb.toString();
    }

    /** 官方四态映射：暗→灭，双高→紫，否则红/蓝占优 */
    private static char brushChar(int r, int b) {
        if (Math.max(r, b) < 40) return '0';
        if (Math.min(r, b) >= 96) return 'p';
        return r >= b ? 'r' : 'b';
    }

    /** 官方语法：EXT mled g <64字符>（由每格R/B数值就近映射） */
    private void sendPattern(final int[] rv, final int[] bv) {
        if (!tello.connected) { toast("未连接无人机"); return; }
        if (rv == null || rv.length < 64 || bv == null || bv.length < 64) { toast("图案数据无效"); return; }
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < 64; k++) sb.append(brushChar(rv[k], bv[k]));
            tello.sendExt("EXT mled g " + sb, 900);
        }, "mled-send").start();
    }

    private int[] painterRV(MatrixPainterView p) {
        int[] out = new int[64];
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) out[y * 8 + x] = p.rVals[y][x];
        return out;
    }

    private int[] painterBV(MatrixPainterView p) {
        int[] out = new int[64];
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) out[y * 8 + x] = p.bVals[y][x];
        return out;
    }

    private void showLightPanel() {
        final int CW = dp(340), CH = dp(812);
        final List<Object[]> kids = new ArrayList<>();
        final HudLayout canvas = new HudLayout(this, kids);
        canvas.setBackgroundColor(0xFF11161D);
        canvas.setFixedSize(CW, CH);

        class P {
            void btn(String txt, int x, int y, int w, int h, Runnable act) {
                TextView b = hudButton(txt, act);
                b.setPadding(dp(8), dp(2), dp(8), dp(2));
                b.setTextSize(13f);
                b.setIncludeFontPadding(false);
                b.setMinimumHeight(0);
                b.setMinimumWidth(0);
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
        final int[] ledCur = {PALETTE[1][0], PALETTE[1][1], PALETTE[1][2]};   // 当前顶灯颜色，切模式立即复用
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
                if (tello.connected) tello.sendExt(ledCmd(idx, ledCur[0], ledCur[1], ledCur[2]), 1200);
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
                ledCur[0] = PALETTE[idx][0]; ledCur[1] = PALETTE[idx][1]; ledCur[2] = PALETTE[idx][2];
                if (!tello.connected) { toast("已选色，连接后按当前模式自动点亮"); return; }
                tello.sendExt(ledCmd(mode[0], ledCur[0], ledCur[1], ledCur[2]), 1200);
            });
            ledSw.add(sv);
            canvas.addView(sv);
            kids.add(new Object[]{sv, dp(48), dp(32), (HudPos) (v, W, H) -> v.layout(xx, yy, xx + dp(48), yy + dp(32))});
        }

        p.btn("灯光自检", dp(10), dp(142), dp(150), dp(34), () -> {
            if (!tello.connected) { toast("未连接"); return; }
            toast("官方语法测试中，约12秒");
            Logger.i("ext", "==== 官方语法测试开始 ====");
            tello.listenExtOnly(3000);
            tello.commandAsync("sn?", 3000, r -> Logger.i("probe", "sn? => " + r));
            tello.sendExt("EXT version?", 900);
            tello.sendExt("EXT led 255 0 0", 900);
            tello.sendExt("EXT led br 1.0 0 0 255", 1200);
            StringBuilder chk = new StringBuilder();
            for (int y = 0; y < 8; y++)
                for (int x = 0; x < 8; x++) chk.append((x + y) % 2 == 0 ? 'r' : 'b');
            tello.sendExt("EXT mled g " + chk, 1500);
            tello.sendExt("EXT mled s p heart", 1200);
            tello.sendExt("EXT mled r r 1.5 RMTT-OK", 1800);
            runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this).setTitle("官方语法测试")
                    .setMessage("按官方SDK文档测试：版本→顶灯常亮→呼吸→点阵棋盘→爱心→滚动文字。\n\n请盯着顶部灯和点阵屏！")
                    .setPositiveButton("知道了", null).show());
        });

        // ================= 分界线 =================
        p.line(dp(184));

        // ================= 8×8 点阵 =================
        p.lab("8×8 点阵画板", dp(10), dp(194), dp(150));

        final MatrixPainterView painter = new MatrixPainterView(this);
        canvas.addView(painter);
        kids.add(new Object[]{painter, dp(150), dp(150), (HudPos) (v, W, H) -> v.layout(dp(10), dp(216), dp(160), dp(366))});

        /* r×b 混色方格：横向加蓝、纵向加红，四角对应 灭/蓝/红/紫 */
        MixPickView mpv = new MixPickView(this);
        canvas.addView(mpv);
        kids.add(new Object[]{mpv, dp(150), dp(92), (HudPos) (v, W, H) -> v.layout(dp(168), dp(196), dp(318), dp(288))});

        /* R/B 数值：跟随方格实时刷新，也可直接输入定位 */
        TextView rl = new TextView(MainActivity.this);
        rl.setText("红");
        rl.setTextColor(0xFFFF8080); rl.setTextSize(11f);
        canvas.addView(rl);
        kids.add(new Object[]{rl, dp(16), dp(20), (HudPos) (v, W, H) -> v.layout(dp(168), dp(298), dp(184), dp(318))});
        final EditText etR = new EditText(MainActivity.this);
        etR.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        etR.setHint("0-255");
        etR.setTextColor(Color.WHITE); etR.setTextSize(11f);
        etR.setPadding(dp(6), 0, dp(6), 0);
        etR.setIncludeFontPadding(false);
        canvas.addView(etR);
        kids.add(new Object[]{etR, dp(50), dp(26), (HudPos) (v, W, H) -> v.layout(dp(184), dp(294), dp(234), dp(320))});
        TextView bl = new TextView(MainActivity.this);
        bl.setText("蓝");
        bl.setTextColor(0xFF80A0FF); bl.setTextSize(11f);
        canvas.addView(bl);
        kids.add(new Object[]{bl, dp(16), dp(20), (HudPos) (v, W, H) -> v.layout(dp(242), dp(298), dp(258), dp(318))});
        final EditText etB = new EditText(MainActivity.this);
        etB.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        etB.setHint("0-255");
        etB.setTextColor(Color.WHITE); etB.setTextSize(11f);
        etB.setPadding(dp(6), 0, dp(6), 0);
        etB.setIncludeFontPadding(false);
        canvas.addView(etB);
        kids.add(new Object[]{etB, dp(50), dp(26), (HudPos) (v, W, H) -> v.layout(dp(258), dp(294), dp(308), dp(320))});

        android.view.View.OnFocusChangeListener applyVals = (vv, hasF) -> {
            if (hasF) return;
            try {
                int rv = etR.getText().toString().isEmpty() ? -1 : Integer.parseInt(etR.getText().toString());
                int bv = etB.getText().toString().isEmpty() ? -1 : Integer.parseInt(etB.getText().toString());
                if (rv >= 0 || bv >= 0)
                    mpv.setAmounts(Math.max(0, Math.min(255, rv < 0 ? 0 : rv)), Math.max(0, Math.min(255, bv < 0 ? 0 : bv)));
            } catch (Exception ignored) {}
        };
        etR.setOnFocusChangeListener(applyVals);
        etB.setOnFocusChangeListener(applyVals);
        etR.setOnEditorActionListener((vv, act, ev) -> { etR.clearFocus(); return true; });
        etB.setOnEditorActionListener((vv, act, ev) -> { etB.clearFocus(); return true; });

        mpv.setLive(() -> {
            int rr = Math.round(mpv.py * 255f), bb = Math.round(mpv.px * 255f);
            if (!etR.hasFocus()) etR.setText(String.valueOf(rr));
            if (!etB.hasFocus()) etB.setText(String.valueOf(bb));
        });
        mpv.setPick((r2, b2) -> painter.setBrush(r2, b2));

        /* 点阵整体亮度（官方 sl 指令）＝不同深浅 */

        String[] brName = {"暗", "中", "亮"};
        int[] brVal = {64, 160, 255};
        for (int i = 0; i < 3; i++) {
            final int bv = brVal[i];
            p.btn(brName[i], dp(168) + i * dp(56), dp(324), dp(50), dp(28), () -> {
                if (!tello.connected) { toast("未连接"); return; }
                tello.sendExt("EXT mled sl " + bv, 900);
                toast("点阵亮度 " + bv + "/255");
            });
        }
        final TextView[] emptyHint = {null};   // 我的图案空提示，保存首个图案时移除

        p.btn("清屏", dp(10), dp(374), dp(70), dp(34), () -> {
            painter.clear();
            if (tello.connected) { int[] zz = new int[64]; sendPattern(zz, zz); }
        });
        p.btn("发送绘制", dp(86), dp(374), dp(74), dp(34), () -> sendPattern(painterRV(painter), painterBV(painter)));
        p.btn("保存图案", dp(10), dp(410), dp(150), dp(36), () -> {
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
                            int[] rv = painterRV(painter);
                            int[] bv = painterBV(painter);
                            org.json.JSONArray rj = new org.json.JSONArray();
                            org.json.JSONArray bj = new org.json.JSONArray();
                            for (int k = 0; k < 64; k++) { rj.put(rv[k]); bj.put(bv[k]); }
                            o.put("rv", rj); o.put("bv", bj);
                            list.add(o);
                            savePatterns(list);
                            Logger.i("app", "pattern saved: " + n);
                            if (emptyHint[0] != null) {
                                canvas.removeView(emptyHint[0]);
                                for (int k2 = kids.size() - 1; k2 >= 0; k2--)
                                    if (kids.get(k2)[0] == emptyHint[0]) kids.remove(k2);
                                emptyHint[0] = null;
                            }
                            int idxN = list.size() - 1;
                            if (idxN >= 0 && idxN < 8) {
                                final int[] pr2 = rv.clone();
                                final int[] pb2 = bv.clone();
                                final int txx = dp(10) + (idxN % 4) * dp(82);
                                final int tyy = dp(610) + (idxN / 4) * dp(96);
                                PatternThumbView th = new PatternThumbView(MainActivity.this, pr2, pb2);
                                th.setOnClickListener(v2 -> sendPattern(pr2, pb2));
                                th.setOnLongClickListener(v2 -> { toast("删除请长按重开面板后的缩略图"); return true; });
                                canvas.addView(th);
                                kids.add(new Object[]{th, dp(62), dp(62), (HudPos) (v2, W2, H2) -> v2.layout(txx, tyy, txx + dp(62), tyy + dp(62))});
                                TextView nlb = new TextView(MainActivity.this);
                                nlb.setText(n); nlb.setTextColor(0xFFB8C4CE); nlb.setTextSize(10f);
                                canvas.addView(nlb);
                                kids.add(new Object[]{nlb, dp(78), dp(14), (HudPos) (v2, W2, H2) -> v2.layout(txx, tyy + dp(64), txx + dp(78), tyy + dp(78))});
                            }
                            toast("已保存：" + n + "，下方立即显示");
                        } catch (Exception ignored) {}
                    })
                    .setNegativeButton("取消", null).show();
        });

        // 右下：点阵滚动文字（方向下拉选择）
        p.line(dp(452));

        p.lab("点阵滚动字（英文/数字）", dp(10), dp(462), dp(320));
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("英文/数字 如 HELLO_88");
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0xFF8A9AA8);
        input.setTextSize(13f);
        canvas.addView(input);
        kids.add(new Object[]{input, dp(306), dp(40), (HudPos) (v, W, H) -> v.layout(dp(10), dp(486), dp(316), dp(526))});

        final String[] dirCode = {"r"};
        final String[] dirName = {"左到右"};
        final TextView[] dirBtn = new TextView[1];
        TextView dirBtn0 = hudButton("方向: 左到右", () -> {
            final String[] opts = {"左到右", "右到左", "上到下", "下到上"};
            final String[] codes = {"r", "l", "d", "u"};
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
        kids.add(new Object[]{dirBtn0, dp(96), dp(34), (HudPos) (v, W, H) -> v.layout(dp(10), dp(532), dp(106), dp(566))});

        p.btn("滚动文字", dp(114), dp(532), dp(80), dp(34), () -> {
            String tt = input.getText().toString().trim().replace(" ", "_");
            if (tt.isEmpty()) { toast("先输入文字"); return; }
            boolean ascii = true;
            for (char ch : tt.toCharArray()) if (ch > 127) ascii = false;
            if (!ascii) { toast("点阵只支持英文/数字/符号（硬件限制，中文显示不了）"); return; }
            if (tt.length() > 70) tt = tt.substring(0, 70);
            if (!tello.connected) { toast("未连接"); return; }
            tello.sendExt("EXT mled " + dirCode[0] + " " + brushChar(painter.getR(), painter.getB()) + " 1.5 " + tt, 1800);
        });

                // ================= 分界线 =================
        p.line(dp(578));

        // ================= 我的图案（缩略图）=================
        p.lab("我的图案：点击直接点亮 / 长按删除", dp(10), dp(586), dp(320));
        List<org.json.JSONObject> lib = loadPatterns();
        if (lib.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有保存图案。画好左上点阵 → 选颜色 → 保存图案，这里就会出现预览缩略图");
            empty.setTextColor(0xFFB8C4CE); empty.setTextSize(12f);
            canvas.addView(empty);
            kids.add(new Object[]{empty, dp(316), dp(40), (HudPos) (v, W, H) -> v.layout(dp(10), dp(610), dp(326), dp(650))});
            emptyHint[0] = empty;
        }
        for (int i = 0; i < lib.size() && i < 8; i++) {
            final String nm = lib.get(i).optString("n", "图案" + (i + 1));
            final int[] pr; final int[] pb;
            org.json.JSONArray rj = lib.get(i).optJSONArray("rv");
            org.json.JSONArray bj = lib.get(i).optJSONArray("bv");
            if (rj != null && bj != null) {
                pr = new int[64]; pb = new int[64];
                for (int k = 0; k < 64; k++) { pr[k] = rj.optInt(k, 0); pb[k] = bj.optInt(k, 0); }
            } else {
                String cs = lib.get(i).optString("c", "");
                pr = new int[64]; pb = new int[64];
                for (int k = 0; k < cs.length() && k < 64; k++) {
                    char chch = cs.charAt(k);
                    if (chch == 'r') { pr[k] = 255; }
                    else if (chch == 'b') { pb[k] = 255; }
                    else if (chch == 'p' || chch == '1') { pr[k] = 200; pb[k] = 160; }
                }
            }
            final int xx = dp(10) + (i % 4) * dp(82);
            final int yy = dp(610) + (i / 4) * dp(96);
            PatternThumbView thumb = new PatternThumbView(this, pr, pb);
            thumb.setOnClickListener(v -> sendPattern(pr, pb));
            TextView nm2 = new TextView(this);
            nm2.setText(nm); nm2.setTextColor(0xFFB8C4CE); nm2.setTextSize(10f);
            canvas.addView(nm2);
            kids.add(new Object[]{nm2, dp(78), dp(14), (HudPos) (v, W, H) -> v.layout(xx, yy + dp(64), xx + dp(78), yy + dp(78))});
            thumb.setOnLongClickListener(v -> {
                new AlertDialog.Builder(MainActivity.this).setTitle("删除图案")
                        .setMessage("删除「" + nm + "」？")
                        .setPositiveButton("删除", (d, w) -> {
                            List<org.json.JSONObject> cur = loadPatterns();
                            for (int k = cur.size() - 1; k >= 0; k--)
                                if (nm.equals(cur.get(k).optString("n", ""))) cur.remove(k);
                            savePatterns(cur);
                            canvas.removeView(thumb);
                            canvas.removeView(nm2);
                            for (int k2 = kids.size() - 1; k2 >= 0; k2--)
                                if (kids.get(k2)[0] == thumb || kids.get(k2)[0] == nm2) kids.remove(k2);
                            toast("已删除");
                        })
                        .setNegativeButton("取消", null).show();
                return true;
            });
            canvas.addView(thumb);
            kids.add(new Object[]{thumb, dp(62), dp(62), (HudPos) (v, W, H) -> v.layout(xx, yy, xx + dp(62), yy + dp(62))});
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
        final String[] names = {"紫色爱心", "红色 R", "蓝色 T", "紫色 !"};
        final String[][] codes = {{"p", "heart"}, {"r", "R"}, {"b", "T"}, {"p", "!"}};
        new AlertDialog.Builder(this).setTitle("静态图案（官方 s 指令）").setItems(names, (d, which) -> {
            if (!tello.connected) { toast("未连接"); return; }
            tello.sendExt("EXT mled s " + codes[which][0] + " " + codes[which][1], 1200);
        }).show();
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