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
    private TelloClient tello;
    private boolean preview;
    private WifiManager.WifiLock wifiLock;
    private TextView feedTitle, feedDetail, recordBadge, emergencyBtn, palmBtn, photoBtn;
    private LinearLayout feedState;
    private static final int BASE=0xff101820, PANEL=0xff192733, BUTTON=0xff253949,
            STROKE=0xff3d5966, INK=0xffdce8ee, MUTED=0xffa9bac2,
            TEAL=0xff5addcb, AMBER=0xfff3ba73, DANGER=0xffad3044;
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
        preview = getPackageName().endsWith(".preview");
        tello = preview ? new PreviewTelloClient() : new TelloClient();

        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (!preview) {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "rmtt");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        }

        Logger.init(this);
        Logger.i("app", "launch v" + Updater.VERSION_NAME);
        tello.onCommandLog = (cmd, resp) -> Logger.i("cmd", cmd + " => " + resp);

        buildUiSafe();

        tello.onConnectionChanged = (ok, msg) -> runOnUiThread(() -> {
            refreshHud();
            toast(msg);
            Logger.i("conn", (ok ? "OK " : "FAIL ") + msg);
            if (!ok) {
                streaming=false; recording=false;
                main.removeCallbacks(recordTick);
                setRecordStyle(false);
                if (attitude != null) attitude.setVisibility(View.GONE);
                if (htText != null) htText.setVisibility(View.GONE);
                tello.sendExt("EXT led 0 0 0");   // 断连自动关灯省电
                tello.sendExt("EXT mled g " + zeros64());
            } else {
                String unit = detectUnit();
                Logger.i("conn", "unit=" + unit);
                toast("已连接 " + unit);
                streaming = false;
                startingVideo = false;
                videoAttempts = 0;
                if (!preview) main.postDelayed(() -> { if (tello.connected) startVideo(); }, 1200);
                refreshHud();
                if (prefs.getBoolean("downvision", false))
                    tello.commandAsync("downvision 1", 2000, null);
            }
        });
        tello.onState = m -> runOnUiThread(() -> {
            try { updateTelemetry(m); } catch (Exception e) { Logger.i("ui", "telemetry: " + e); }
        });

        if (!preview) {
            tello.startRcLoop();
            main.postDelayed(connectRunnable, 600);
            main.postDelayed(videoWatchdog, 6000);
            if (prefs.getBoolean("auto_upload_1_35", false)) maybeUploadPreviousLog();
            startLogUploader();
        }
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
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    }

    // ---------------------------------------------------------- 控件工厂

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    /** 高可见度按钮：不透明底色 + 黄色描边 + 加粗白字 */
    private GradientDrawable plate(int fill, int border) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill); shape.setCornerRadius(dp(9));
        if (border != 0) shape.setStroke(dp(1), border);
        return shape;
    }

    private void buttonStyle(TextView v, int fill) {
        int fg = fill == TEAL || fill == INK || fill == AMBER ? BASE : INK;
        v.setTextColor(new android.content.res.ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},new int[]{MUTED,fg}));
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{-android.R.attr.state_enabled}, plate(PANEL, STROKE));
        bg.addState(new int[]{android.R.attr.state_focused}, plate(fill, TEAL));
        bg.addState(new int[]{}, plate(fill, fill == BUTTON ? STROKE : 0));
        v.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x40ffffff), bg, null));
    }

    private TextView hudButton(String text, int bgColor, Runnable action) {
        android.widget.Button b = new android.widget.Button(this, null, 0);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(0); b.setMinimumWidth(0); b.setMinHeight(dp(48)); b.setMinimumHeight(dp(48));
        b.setPadding(dp(8), 0, dp(8), 0);
        buttonStyle(b,bgColor);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private void icon(TextView v, int id, int color, boolean stacked) {
        android.graphics.drawable.Drawable d = getDrawable(id);
        if (d == null) return;
        d = d.mutate(); d.setTint(color);
        int size=dp(stacked ? 21 : 16);
        d.setBounds(0,0,size,size);
        v.setCompoundDrawablePadding(dp(stacked ? 3 : 5));
        if(stacked) v.setCompoundDrawables(null,d,null,null);
        else v.setCompoundDrawablesRelative(d,null,null,null);
    }

    private TextView tinyLabel(String text, int color, int size) {
        TextView v=new TextView(this);
        v.setText(text); v.setTextColor(color); v.setTextSize(size);
        v.setGravity(Gravity.CENTER); return v;
    }

    private LinearLayout row(boolean vertical) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        return l;
    }

    private void spaced(LinearLayout p, View child, int w, int h, int end, int bottom) {
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(w < 0 ? w : dp(w), h < 0 ? h : dp(h));
        lp.setMarginEnd(dp(end)); lp.bottomMargin=dp(bottom);
        p.addView(child, lp);
    }

    private void place(FrameLayout p, View child, int w, int h, int gravity, int x, int top, int end, int bottom) {
        p.addView(child,fp(w < 0 ? w : dp(w),h < 0 ? h : dp(h),gravity,dp(x),dp(top),dp(end),dp(bottom)));
    }

    private void refreshHud() {
        boolean linked=tello.connected;
        boolean capture=linked && (streaming || preview);
        if (connPill!=null) {
            connPill.setText(linked ? (preview ? "模拟连接" : "已连接") : "未连接");
            connPill.setContentDescription(linked ? "连接状态，查看实时遥测" : "未连接，点击重新连接");
            buttonStyle(connPill, linked ? TEAL : AMBER);
        }
        if (feedState!=null) {
            feedState.setVisibility(capture && !preview ? View.GONE : View.VISIBLE);
            feedTitle.setText(linked ? (preview ? "离线预览" : "等待图传") : "无信号");
            feedDetail.setText(linked ? (preview ? "本地演示 · 不发送任何指令" : "图传未就绪，暂不能拍照或录制帧") : "未连接到飞行器");
        }
        if (photoBtn!=null) photoBtn.setEnabled(capture);
        if (recordBtn!=null) recordBtn.setEnabled(capture || recording);
        if (camBtn!=null) camBtn.setEnabled(linked && !camBusy && !restarting);
        if (takeoffBtn!=null) takeoffBtn.setEnabled(linked);
        if (emergencyBtn!=null) emergencyBtn.setEnabled(linked);
        if (palmBtn!=null) palmBtn.setEnabled(linked && tello.flying);
    }

    private TextView hudButton(String text, Runnable action) {
        return hudButton(text, BUTTON, action);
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
        try { buildUi(); }
        catch (RuntimeException err) {
            Logger.i("ui", "buildUi FAILED: " + err.getClass().getSimpleName());
            LinearLayout safe = row(true);
            safe.setGravity(Gravity.CENTER);
            safe.setPadding(dp(18),dp(18),dp(18),dp(18));
            safe.setBackgroundColor(BASE);
            spaced(safe,tinyLabel("安全回退",AMBER,22),-1,38,0,8);
            spaced(safe,tinyLabel("完整界面未能加载；仅保留必要操作。",MUTED,14),-1,36,0,12);
            LinearLayout controls=row(false); controls.setGravity(Gravity.CENTER);
            spaced(controls,hudButton("重新连接",TEAL,() -> tello.connect()),128,48,10,0);
            palmBtn=hudButton("降落",INK,() -> doLand("land"));
            spaced(controls,palmBtn,112,48,0,0);
            safe.addView(controls);
            setContentView(safe);
            refreshHud();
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
        FrameLayout root=new FrameLayout(this);
        root.setBackgroundColor(BASE);
        FrameLayout deck=new FrameLayout(this);
        root.addView(deck,new FrameLayout.LayoutParams(-1,-1));
        surface=new SurfaceView(this);
        place(deck,surface,-1,-1,Gravity.TOP,0,48,0,0);
        surface.setVisibility(preview ? View.GONE : View.VISIBLE);
        feedState=row(true); feedState.setGravity(Gravity.CENTER);
        TextView cameraOff=tinyLabel("",MUTED,20);
        android.graphics.drawable.Drawable idle=getDrawable(R.drawable.ic_video_off);
        if (idle!=null) {
            idle=idle.mutate(); idle.setTint(MUTED); idle.setBounds(0,0,dp(36),dp(36));
            cameraOff.setCompoundDrawables(null,idle,null,null);
        }
        spaced(feedState,cameraOff,-2,38,0,8);
        feedTitle=tinyLabel("无信号",INK,19); feedTitle.setTypeface(Typeface.DEFAULT_BOLD);
        feedDetail=tinyLabel("未连接到飞行器",MUTED,13);
        spentLabel(feedState,feedTitle); spentLabel(feedState,feedDetail);
        place(deck,feedState,-2,-2,Gravity.CENTER,0,0,0,48);
        recordBadge=tinyLabel("●  录制中",Color.WHITE,13);
        recordBadge.setBackground(plate(DANGER,0));
        recordBadge.setVisibility(View.GONE);
        place(deck,recordBadge,92,30,Gravity.TOP | Gravity.CENTER_HORIZONTAL,0,54,0,0);

        LinearLayout top=row(false); top.setGravity(Gravity.CENTER_VERTICAL);
        top.setBackgroundColor(0xff12232c); top.setPadding(dp(8),0,dp(8),0);
        boolean compact=getResources().getConfiguration().screenWidthDp < 650;
        TextView title=tinyLabel(compact ? "RMTT" : "RMTT 卓控",TEAL,compact ? 15 : 17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        spaced(top,title,compact ? 52 : 92,48,6,0);
        connPill=hudButton("未连接",AMBER,() -> { if (!tello.connected) tello.connect(); else showTelemetry(); });
        spaced(top,connPill,compact ? 65 : 86,48,4,0);
        top.addView(new View(this),new LinearLayout.LayoutParams(0,1,1f));
        TextView help=hudButton("说明",this::showHelp);
        if(!compact) icon(help,android.R.drawable.ic_menu_help,INK,false);
        spaced(top,help,compact ? 48 : 68,48,4,0);
        TextView flip=hudButton("翻转",this::showFlipMenu);
        if(!compact) icon(flip,android.R.drawable.ic_popup_sync,INK,false);
        spaced(top,flip,compact ? 48 : 68,48,4,0);
        palmBtn=hudButton("掌上降落",() -> doLand("land"));
        if(!compact) icon(palmBtn,android.R.drawable.arrow_down_float,INK,false);
        spaced(top,palmBtn,compact ? 64 : 90,48,4,0);
        TextView more=hudButton("更多",this::showMoreMenu);
        if(!compact) icon(more,R.drawable.ic_more_vert,INK,false);
        spaced(top,more,compact ? 48 : 68,48,4,0);
        batteryView=new BatteryView(this);
        batteryView.setContentDescription("电量，查看实时遥测");
        batteryView.setOnClickListener(v -> showTelemetry());
        batteryView.setFocusable(true);
        spaced(top,batteryView,compact ? 45 : 65,44,0,0);
        place(deck,top,-1,48,Gravity.TOP,0,0,0,0);

        LinearLayout left=row(true), right=row(true);
        camBtn=hudButton(camLabel(),this::toggleCam); camBtn.setSingleLine(true); camBtn.setTextSize(12);
        icon(camBtn,R.drawable.ic_camera_view,INK,true);
        TextView light=hudButton("灯效",this::showLightPanel);
        icon(light,R.drawable.ic_bulb,INK,true);
        photoBtn=hudButton("拍照",this::takePhoto);
        icon(photoBtn,R.drawable.ic_camera_view,INK,true);
        recordBtn=hudButton("帧录制",this::toggleRecord);
        icon(recordBtn,R.drawable.ic_record_ring,INK,true);
        for (TextView b : new TextView[]{camBtn,light}) spaced(left,b,64,56,0,6);
        for (TextView b : new TextView[]{photoBtn,recordBtn}) spaced(right,b,64,56,0,6);
        place(deck,left,64,-2,Gravity.TOP | Gravity.LEFT,10,56,0,0);
        place(deck,right,64,-2,Gravity.TOP | Gravity.RIGHT,0,56,10,0);

        int stickSize=getResources().getConfiguration().screenHeightDp<360 ? 106 : 138;
        JoystickView l=new JoystickView(this,"油门","偏航",(x,y) -> applyStick(x,y,true));
        JoystickView r=new JoystickView(this,"","前后左右",(x,y) -> applyStick(x,y,false));
        l.setContentDescription("左摇杆"); r.setContentDescription("右摇杆");
        place(deck,l,stickSize,stickSize,Gravity.BOTTOM|Gravity.LEFT,12,0,0,10);
        place(deck,r,stickSize,stickSize,Gravity.BOTTOM|Gravity.RIGHT,0,0,12,10);

        LinearLayout flight=row(true); flight.setGravity(Gravity.CENTER_HORIZONTAL);
        speedBtn=hudButton(speedLabel(),this::showSpeedDialog);
        speedBtn.setContentDescription("打开速度设置，" + speedLabel());
        takeoffBtn=hudButton("一键起飞",INK,this::toggleTakeoff);
        icon(takeoffBtn,android.R.drawable.arrow_up_float,BASE,false);
        emergencyBtn=hudButton("紧急停止",DANGER,() -> {
            if (!tello.connected) return;
            Logger.i("fly", "EMERGENCY");
            tello.flying=false; tello.landing=false;
            if(takeoffBtn!=null) takeoffBtn.setText("一键起飞");
            tello.commandAsync("emergency");
            refreshHud();
        });
        icon(emergencyBtn,android.R.drawable.ic_dialog_alert,INK,false);
        spaced(flight,speedBtn,116,40,0,5);
        spaced(flight,takeoffBtn,116,48,0,5);
        spaced(flight,emergencyBtn,116,48,0,0);
        place(deck,flight,116,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL,0,0,0,10);

        attitude=new AttitudeIndicator(this);
        attitude.setVisibility(View.GONE);
        attitude.setContentDescription("姿态仪");
        place(deck,attitude,102,90,Gravity.TOP|Gravity.LEFT,86,57,0,0);
        htText=tinyLabel("",INK,12);
        htText.setBackground(plate(PANEL,STROKE));
        htText.setVisibility(View.GONE);
        place(deck,htText,102,30,Gravity.TOP|Gravity.RIGHT,0,57,85,0);
        debugTv=tinyLabel("",TEAL,11); debugTv.setTypeface(Typeface.MONOSPACE);
        debugTv.setVisibility(prefs.getBoolean("debug_overlay",false) ? View.VISIBLE : View.GONE);
        place(deck,debugTv,180,76,Gravity.TOP|Gravity.LEFT,85,155,0,0);
        setContentView(root);
        refreshHud();
    }

    private void spentLabel(LinearLayout parent,TextView label) {
        spaced(parent,label,-2,-2,0,4);
    }

    private void applyStick(int x, int y, boolean left) {
        if (!tello.connected) { tello.zeroRc(); return; }
        int thr = y;
        if (tello.landing && thr > 0) thr = 0;   // 降落保护：禁止上推打断自动降落
        boolean swap = prefs.getBoolean("swap_sticks", false);
        if (!swap) {
            if (left) { tello.rcC = thr; tello.rcD = x; }
            else      { tello.rcB = thr; tello.rcA = x; }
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
        if (htText != null) {
            htText.setVisibility(View.VISIBLE);
            htText.setText("高 " + (hF != null ? Math.round(hF) : "--") + " dm · "
                    + (tF != null && tF > 0 ? Math.round(tF) : 0) + "s");
        }

        if (tello.connected && attitude != null) {
            attitude.setVisibility(View.VISIBLE);
            attitude.update(nvl(m.get("pitch")), nvl(m.get("roll")), nvl(m.get("yaw")), tello.stateAgeSec());
        }
        if (batF != null && batF < 15) toast("⚠ 电量低，请立即降落！");

        if (tello.flying) {
            if (hF != null && hF <= 2) lowHeightCount++; else lowHeightCount = 0;
            if (lowHeightCount >= 25) {
                tello.flying = false;
                    tello.landing = false;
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
        if (!prefs.getBoolean("auto_upload_1_35", false) || prefs.getString("gh_token","").isEmpty()) return;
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
                if (f != null && prefs.getBoolean("auto_upload_1_35", false) && !prefs.getString("gh_token", "").isEmpty() && netOk()) {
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
        if (!prefs.getBoolean("auto_upload_1_35", false) || prefs.getString("gh_token","").isEmpty()) return;
        try {
            if (preview) {
                skin(new AlertDialog.Builder(this).setTitle("上传本次日志")
                    .setMessage("离线预览：不会读取或上传日志。")
                    .setNegativeButton("取消",null)
                    .setPositiveButton("关闭",null).create(),500);
                return;
            }
            if (prefs.getString("gh_token","").isEmpty()) { toast("请先配置日志令牌"); return; }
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
                    if (speedBtn != null) {
                        speedBtn.setText(speedLabel());
                        speedBtn.setContentDescription("打开速度设置，" + speedLabel());
                    }
                    Logger.i("cfg", "speed=" + v);
                    if (tello.connected) tello.commandAsync("speed " + v);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toggleTakeoff() {
        if (!tello.connected) { toast("未连接无人机"); return; }
        if (tello.lastBattery >= 0 && tello.lastBattery < 10) {
            toast("电量过低（" + tello.lastBattery + "%），禁止起飞"); return;
        }
        if (tello.flying || tello.landing) {   // 空中/降落中：永远只发降落
            doLand("land");
            return;
        }
        Logger.i("fly", "takeoff...");
        tello.flying = true;
        refreshHud();   // 点了立刻切，不等回复
        if (takeoffBtn != null) takeoffBtn.setText("一键降落");
        tello.commandAsync("takeoff", 6000, resp -> Logger.i("fly", "takeoff => " + resp));
    }

    private void doLand(String cmd) {
        Logger.i("fly", cmd);
        queueUploadCurrent();
        tello.zeroRc();
        tello.landing = true;   // 8秒内锁上推油门，摇杆打不断降落
        if (takeoffBtn != null) takeoffBtn.setText("一键起飞");   // 点了立刻切回，不等回复
        tello.commandAsync(cmd, 8000, resp -> Logger.i("fly", cmd + " => " + resp));
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(() -> tello.landing = false, 8000);
    }
    // ---------------------------------------------------------- 图传

    /** 单飞重启：重复请求排队而不是叠加，避免快速切镜头时互相踩踏 */
    private void restartStream() {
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
            runOnUiThread(this::refreshHud);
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
        if (preview) {
            boolean down=!prefs.getBoolean("downvision",false);
            prefs.edit().putBoolean("downvision",down).apply();
            camBtn.setText(camLabel());
            return;
        }
        if (!tello.connected) { toast("未连接无人机"); return; }
        if (camBusy || restarting) { toast("镜头切换中，请稍候…"); return; }
        final boolean target = !prefs.getBoolean("downvision", false);
        camBusy = true;
        refreshHud();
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
            main.postDelayed(() -> { camBusy=false; refreshHud(); }, 5000);   // 冷却，防连点卡死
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
        if (preview) { toast("本地预览：模拟拍照，不写入相册"); return; }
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
        recordBtn.setText(recordingNow ? "停止" : "帧录制");
        buttonStyle(recordBtn,recordingNow ? DANGER : BUTTON);
        icon(recordBtn,recordingNow ? R.drawable.ic_square_stop : R.drawable.ic_record_ring,INK,true);
        if (recordBadge!=null) recordBadge.setVisibility(recordingNow ? View.VISIBLE : View.GONE);
        refreshHud();
    }

    private void toggleRecord() {
        if (preview) {
            recording=!recording;
            setRecordStyle(recording);
            toast(recording ? "本地预览：模拟录制" : "本地预览：模拟录制已停止");
            return;
        }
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

    private LinearLayout sheet() {
        LinearLayout p=row(true);
        p.setPadding(dp(20),dp(12),dp(20),dp(12));
        return p;
    }

    private ScrollView scroll(View contents) {
        ScrollView sv=new ScrollView(this);
        sv.setFillViewport(false);
        sv.setClipToPadding(false);
        sv.addView(contents);
        return sv;
    }

    private void skin(AlertDialog d,int width) {
        d.show();
        if(d.getWindow()!=null) {
            d.getWindow().setBackgroundDrawable(plate(PANEL,STROKE));
            d.getWindow().setLayout(Math.min(dp(width),getResources().getDisplayMetrics().widthPixels-dp(36)), -2);
            d.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        TextView pos=d.getButton(AlertDialog.BUTTON_POSITIVE);
        if(pos!=null) {pos.setTextColor(TEAL);pos.setMinHeight(dp(48));}
        TextView neg=d.getButton(AlertDialog.BUTTON_NEGATIVE);
        if(neg!=null) {neg.setTextColor(MUTED);neg.setMinHeight(dp(48));}
    }

    private void dlg(String title, View view) {
        skin(new AlertDialog.Builder(this).setTitle(title).setView(scroll(view))
                .setPositiveButton("关闭",null).create(), 560);
    }

    private void entries(String title, String[] names, int[] icons, java.util.function.IntConsumer selected) {
        LinearLayout panel=sheet();
        AlertDialog d=new AlertDialog.Builder(this).setTitle(title).setView(scroll(panel))
                .setNegativeButton("关闭",null).create();
        for(int i=0;i<names.length;i++) {
            final int idx=i;
            TextView b=hudButton(names[i],() -> { d.dismiss(); selected.accept(idx); });
            b.setGravity(Gravity.CENTER_VERTICAL|Gravity.START); b.setPadding(dp(12),0,dp(12),0);
            if(icons[i]!=0) icon(b,icons[i],INK,false);
            spaced(panel,b,-1,48,0,5);
        }
        skin(d,530);
    }

    private EditText field(String hint, boolean mask) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setTextSize(15);
        e.setMinimumHeight(dp(48));
        e.setTextColor(INK); e.setHintTextColor(MUTED);
        e.setPadding(dp(12),0,dp(12),0);
        e.setBackground(plate(BASE,STROKE));
        if(mask) e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return e;
    }

    private TextView body(String text) {
        TextView v=tinyLabel(text,INK,14);
        v.setGravity(Gravity.START); v.setLineSpacing(dp(4),1);
        return v;
    }

    private void showHelp() {
        LinearLayout p=sheet();
        spaced(p,label("连接"),-1,-2,0,4);
        spaced(p,body("在 Android 的 Wi-Fi 设置连接飞行器热点，再回到本应用点击连接状态。图传就绪后才能拍照或录制帧。"),-1,-2,0,8);
        spaced(p,label("操控"),-1,-2,0,4);
        spaced(p,body("默认左摇杆管高度和偏航，右摇杆管移动。松开回中。紧急停止会停桨，非正常降落，仅在紧急时使用。"),-1,-2,0,8);
        spaced(p,label("工具与隐私"),-1,-2,0,4);
        spaced(p,body("电池图标打开遥测。灯效包含顶部灯和点阵。飞行日志在本机记录，外传默认关闭。"),-1,-2,0,0);
        dlg("帮助说明",p);
    }

    private void showFlipMenu() {
        LinearLayout p=sheet();
        TextView note=body("仅可在已连接并飞行时使用。");
        note.setTextColor(AMBER); spaced(p,note,-1,-2,0,10);
        String[][] choices={{"前翻","flip f"},{"后翻","flip b"},{"左翻","flip l"},{"右翻","flip r"}};
        for(int i=0;i<4;i+=2) {
            LinearLayout rw=row(false);
            for(int x=i;x<i+2;x++) {
                String[] choice=choices[x];
                TextView b=hudButton(choice[0],INK,() -> {
                    if(!tello.connected || !tello.flying) return;
                    tello.commandAsync(choice[1]);
                });
                b.setEnabled(tello.connected && tello.flying);
                icon(b,android.R.drawable.ic_popup_sync,BASE,false);
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(48),1);
                lp.setMarginEnd(dp(6)); rw.addView(b,lp);
            }
            spaced(p,rw,-1,48,0,6);
        }
        dlg("翻转动作",p);
    }

    private void showMoreMenu() {
        String[] labels={"速度设定","控制台","设置","检查更新","重启无人机","使用说明","我的机器","Wi-Fi 连接帮助"};
        int[] icons={android.R.drawable.ic_menu_sort_by_size,android.R.drawable.ic_menu_edit,
                android.R.drawable.ic_menu_preferences,android.R.drawable.ic_popup_sync,
                android.R.drawable.ic_lock_power_off,android.R.drawable.ic_menu_help,
                android.R.drawable.ic_menu_myplaces,android.R.drawable.ic_menu_search};
        entries("更多",labels,icons,idx -> {
            switch(idx) {
                case 0: showSpeedDialog(); break;
                case 1: showConsole(); break;
                case 2: showSettings(); break;
                case 3: showUpdate(); break;
                case 4:
                    if(!tello.connected) {toast("未连接");break;}
                    if(tello.flying) {toast("请先降落");break;}
                    skin(new AlertDialog.Builder(this).setTitle("重启无人机")
                        .setMessage("重启会结束当前连接。")
                        .setNegativeButton("取消",null).setPositiveButton("重启",(d,w) -> {
                            if(tello.connected && !tello.flying) tello.commandAsync("reboot");
                        }).create(),450);
                    break;
                case 5: showHelp(); break;
                case 6: pickUnit(); break;
                case 7: wifiHelper(); break;
            }
        });
    }

    private void showUpdate() {
        if(preview) {
            entries("检查更新 · 离线预览",new String[]{"已是最新版本","更新失败","发现新版本","安装更新"},
                    new int[]{0,0,0,0}, i -> {
                        String[] titles={"已是最新版本","更新失败","发现新版本","安装更新"};
                        String[] messages={"当前离线预览 v"+Updater.VERSION_NAME,"预览只使用本地模拟，不访问网络。",
                            "示例版本，不下载任何文件。","预览不会打开 Android 安装程序。"};
                        skin(new AlertDialog.Builder(this).setTitle(titles[i]).setMessage(messages[i])
                            .setPositiveButton("知道了",null).create(),470);
                    });
            return;
        }
        Updater.check(this,false,null);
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
        String current=prefs.getString("unit_name","");
        final String[] opts={"RMTT-NO1","RMTT-NO2","RMTT-NO3","手动输入…"};
        int checked=Arrays.asList(opts).indexOf(current);
        skin(new AlertDialog.Builder(this).setTitle("我的机器")
            .setSingleChoiceItems(opts,checked,(d,index) -> {
                d.dismiss();
                if(index<3) {
                    prefs.edit().putString("unit_name",opts[index]).apply();
                    toast("已选择："+opts[index]);
                } else {
                    LinearLayout box=sheet();
                    spaced(box,label("机器名"),-1,-2,0,4);
                    EditText name=field("例如 RMTT-NO4",false);
                    spaced(box,name,-1,48,0,0);
                    AlertDialog custom=new AlertDialog.Builder(this).setTitle("自定义机器名").setView(box)
                        .setNegativeButton("取消",null).setPositiveButton("保存",null).create();
                    skin(custom,480);
                    custom.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                        String value=name.getText().toString().trim();
                        if(value.isEmpty()) {name.setError("请输入机器名");return;}
                        prefs.edit().putString("unit_name",value).apply();
                        toast("已保存机器名"); custom.dismiss();
                    });
                }
            }).setNegativeButton("关闭",null).create(),480);
    }

    /** WiFi连接帮助：预填通用密码，推送系统建议网络 */
    private void wifiHelper() {
        LinearLayout p=sheet();
        spaced(p,body("在 Android 的 Wi-Fi 设置连接飞行器。若使用网络建议，系统仍会请你确认。"),-1,-2,0,8);
        EditText ssid=field("例如 RMTT-NO3",false);
        ssid.setText(prefs.getString("unit_ssid",""));
        EditText pw=field("输入设备的 Wi-Fi 密码",true);
        spaced(p,label("Wi-Fi 名称"),-1,-2,0,3); spaced(p,ssid,-1,48,0,4);
        spaced(p,label("密码（不写入应用设置）"),-1,-2,0,3); spaced(p,pw,-1,48,0,8);
        TextView settings=hudButton("打开 Android Wi-Fi 设置",() -> {
            if(preview){toast("本地预览：不会打开系统设置");return;}
            startActivity(new android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS));
        });
        spaced(p,settings,-1,48,0,0);
        AlertDialog d=new AlertDialog.Builder(this).setTitle("Wi-Fi 连接帮助").setView(scroll(p))
            .setNegativeButton("关闭",null).setPositiveButton("推送给系统",null).create();
        skin(d,520);
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name=ssid.getText().toString().trim(), pass=pw.getText().toString();
            if(name.isEmpty()){ssid.setError("名称不能为空");return;}
            if(pass.length()<8 || pass.length()>63){pw.setError("WPA2 密码须为 8–63 个字符");return;}
            if(preview){toast("本地预览：不会改变系统 Wi-Fi");d.dismiss();return;}
            prefs.edit().putString("unit_ssid",name).remove("wifi_pass").apply();
            pushWifiSuggestion(name,pass); d.dismiss();
        });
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
        LinearLayout p=sheet();
        TextView mode=hudButton("",() -> {
            boolean swap=!prefs.getBoolean("swap_sticks",false);
            prefs.edit().putBoolean("swap_sticks",swap).apply();
            ((TextView)p.findViewWithTag("mode-status")).setText(swap ? "摇杆模式 · 右手油门" : "摇杆模式 · 左手油门");
            toast(swap ? "已切换为右手油门" : "已切换为左手油门");
        });
        mode.setTag("mode-status");
        mode.setText(prefs.getBoolean("swap_sticks",false) ? "摇杆模式 · 右手油门" : "摇杆模式 · 左手油门");
        icon(mode,android.R.drawable.ic_menu_compass,INK,false); spaced(p,mode,-1,48,0,7);
        android.widget.Switch debug=new android.widget.Switch(this);
        debug.setText("调试浮层"); debug.setTextColor(INK);
        debug.setChecked(prefs.getBoolean("debug_overlay",false));
        debug.setOnCheckedChangeListener((b,v) -> {
            prefs.edit().putBoolean("debug_overlay",v).apply();
            if(debugTv!=null) debugTv.setVisibility(v ? View.VISIBLE : View.GONE);
            refreshDebugOverlay();
        });
        spaced(p,debug,-1,48,0,5);
        android.widget.Switch upload=new android.widget.Switch(this);
        upload.setText("自动上传日志（需配置令牌）"); upload.setTextColor(INK);
        upload.setChecked(prefs.getBoolean("auto_upload_1_35",false));
        upload.setOnCheckedChangeListener((b,v) -> {
            if(v && prefs.getString("gh_token","").isEmpty()) {
                b.setChecked(false); toast("请先配置日志令牌"); return;
            }
            prefs.edit().putBoolean("auto_upload_1_35",v).apply();
        });
        spaced(p,upload,-1,48,0,5);
        TextView token=hudButton("GitHub 日志令牌",this::editGithubToken);
        icon(token,android.R.drawable.ic_lock_lock,INK,false); spaced(p,token,-1,48,0,6);
        TextView about=hudButton("关于 / 版本",() -> skin(new AlertDialog.Builder(this)
            .setTitle("RMTT 卓控").setMessage("版本 "+Updater.VERSION_NAME+"\n"+(preview ? "离线预览 · 无网络" : "本地控制应用"))
            .setPositiveButton("关闭",null).create(),480));
        icon(about,android.R.drawable.ic_menu_info_details,INK,false); spaced(p,about,-1,48,0,0);
        dlg("设置",p);
    }

    private void editGithubToken() {
        LinearLayout p=sheet();
        spaced(p,body("日志默认留在本机。填入用于日志库的令牌后，才能使用上传功能。不会显示已保存的令牌。"),-1,-2,0,9);
        EditText et=field("输入新令牌",true);
        spaced(p,et,-1,48,0,0);
        AlertDialog d=new AlertDialog.Builder(this).setTitle("GitHub 日志令牌")
            .setView(p).setPositiveButton("保存",null).setNegativeButton("取消",null)
            .setNeutralButton("清除",(dd,ww) -> {
                prefs.edit().remove("gh_token").putBoolean("auto_upload_1_35",false).apply();
                toast("已清除并关闭自动上传");
            }).create();
        skin(d,560);
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String tk=et.getText().toString().trim();
            if(tk.isEmpty()) {et.setError("请输入新令牌");return;}
            if(preview) {toast("本地预览：不会保存令牌");d.dismiss();return;}
            prefs.edit().putString("gh_token",tk).apply();d.dismiss();toast("令牌已更新");
        });
    }

    private TextView label(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextColor(TEAL);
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


    private LinearLayout buttonRow() {
        LinearLayout bar=row(false);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        return bar;
    }

    private void weighted(LinearLayout bar, View child) {
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(48),1f);
        lp.setMarginEnd(dp(6)); bar.addView(child,lp);
    }

    private void showLightPanel() {
        LinearLayout panel=sheet();
        spaced(panel,label("顶部灯 · 模式与颜色"),-1,-2,0,4);
        final int[] selectedMode={1}, selectedColor={1};
        String[] modes={"熄灭","常亮","闪烁","呼吸"};
        LinearLayout modeRow=buttonRow();
        TextView[] modeButtons=new TextView[4];
        Runnable applyLed=() -> {
            int[] rgb=PALETTE[selectedColor[0]];
            if(tello.connected) tello.sendExt(ledCmd(selectedMode[0],rgb[0],rgb[1],rgb[2]),1200);
            else toast("仅本地预览，未向飞行器发送");
        };
        for(int i=0;i<modes.length;i++) {
            int n=i;
            TextView view=hudButton(modes[i],i==1 ? TEAL : BUTTON,() -> {
                selectedMode[0]=n;
                for(int x=0;x<4;x++) {
                    buttonStyle(modeButtons[x],x==n ? TEAL : BUTTON);
                    modeButtons[x].setSelected(x==n);
                }
                applyLed.run();
            });
            view.setSelected(i==1); modeButtons[i]=view; weighted(modeRow,view);
        }
        spaced(panel,modeRow,-1,48,0,7);
        String[] colorNames={"红","橙","黄","绿","青","蓝","紫","粉","白","灰","浅橙","黑"};
        SwatchView[] colors=new SwatchView[PALETTE.length];
        for(int i=0;i<PALETTE.length;i+=6) {
            LinearLayout bar=buttonRow();
            for(int n=i;n<i+6;n++) {
                int index=n;
                int[] rgb=PALETTE[n];
                SwatchView sw=new SwatchView(this,Color.rgb(rgb[0],rgb[1],rgb[2]));
                sw.setContentDescription("顶部灯颜色："+colorNames[n]); sw.setFocusable(true);
                sw.setOnClickListener(v -> {
                    selectedColor[0]=index;
                    for(int x=0;x<colors.length;x++) {colors[x].setSel(x==index);colors[x].setSelected(x==index);}
                    applyLed.run();
                });
                sw.setSel(n==1); sw.setSelected(n==1); colors[n]=sw; weighted(bar,sw);
            }
            spaced(panel,bar,-1,48,0,5);
        }
        TextView self=hudButton("灯光自检",this::showLightCheck);
        icon(self,android.R.drawable.ic_menu_info_details,INK,false);
        spaced(panel,self,-1,48,0,7);

        spaced(panel,label("8 × 8 点阵画板"),-1,-2,0,4);
        MatrixPainterView painter=new MatrixPainterView(this);
        painter.setContentDescription("8 行 8 列点阵画板");
        FrameLayout board=new FrameLayout(this);
        place(board,painter,152,152,Gravity.CENTER,0,0,0,0);
        spaced(panel,board,-1,156,0,7);

        String[] brushNames={"红色","蓝色","混合","橡皮"};
        int[][] brushColors={{255,0},{0,255},{200,160},{0,0}};
        TextView[] brushButtons=new TextView[4];
        LinearLayout brushRow=buttonRow();
        for(int i=0;i<4;i++) {
            int n=i;
            brushButtons[i]=hudButton(brushNames[i],i==0 ? TEAL : BUTTON,() -> {
                painter.setBrush(brushColors[n][0],brushColors[n][1]);
                for(int x=0;x<4;x++) {
                    buttonStyle(brushButtons[x],x==n ? TEAL : BUTTON);
                    brushButtons[x].setSelected(x==n);
                }
            });
            brushButtons[i].setSelected(i==0);
            weighted(brushRow,brushButtons[i]);
        }
        painter.setBrush(255,0);
        spaced(panel,brushRow,-1,48,0,5);
        LinearLayout brightRow=buttonRow();
        spaced(brightRow,label("亮度"),52,-2,6,0);
        String[] brightness={"暗","中","亮"}; int[] values={64,160,255};
        for(int i=0;i<3;i++) {
            int n=i;
            weighted(brightRow,hudButton(brightness[i],() -> {
                if(!tello.connected){toast("未连接，未修改硬件");return;}
                tello.sendExt("EXT mled sl "+values[n],900);
                toast("点阵亮度 "+values[n]+"/255");
            }));
        }
        spaced(panel,brightRow,-1,48,0,5);

        LinearLayout saved=row(true);
        LinearLayout tools=buttonRow();
        weighted(tools,hudButton("清空",() -> { painter.clear(); if(tello.connected) sendPattern(new int[64],new int[64]); }));
        weighted(tools,hudButton("保存图案",() -> saveMatrix(painter,saved)));
        weighted(tools,hudButton("静态图案",this::showPresetMenu));
        weighted(tools,hudButton("应用",TEAL,() -> sendPattern(painterRV(painter),painterBV(painter))));
        spaced(panel,tools,-1,48,0,8);

        spaced(panel,label("滚动文字（英文、数字与符号）"),-1,-2,0,5);
        EditText input=field("例如 HELLO_88",false);
        spaced(panel,input,-1,48,0,6);
        String[] dirs={"左到右","右到左","上到下","下到上"};
        String[] codes={"r","l","d","u"};
        int[] selected={0};
        LinearLayout actions=buttonRow();
        TextView direction=hudButton("方向：左到右",() -> {});
        direction.setOnClickListener(v -> skin(new AlertDialog.Builder(this).setTitle("选择滚动方向")
            .setSingleChoiceItems(dirs,selected[0],(d,n) -> {selected[0]=n;direction.setText("方向："+dirs[n]);d.dismiss();})
            .setNegativeButton("取消",null).create(),470));
        weighted(actions,direction);
        weighted(actions,hudButton("发送文字",TEAL,() -> {
            String text=input.getText().toString().trim().replace(" ","_");
            if(text.isEmpty()){input.setError("先输入文字");return;}
            if(!text.matches("[!-~]{1,70}")){input.setError("请输入 1–70 个英文字母、数字或符号");return;}
            if(!tello.connected){toast("未连接，未发送");return;}
            tello.sendExt("EXT mled "+codes[selected[0]]+" "+brushChar(painter.getR(),painter.getB())+" 1.5 "+text,1800);
            if(preview) toast("本地预览：模拟滚动文字");
        }));
        spaced(panel,actions,-1,48,0,9);
        spaced(panel,label("我的图案"),-1,-2,0,4);
        spaced(panel,saved,-1,-2,0,0);
        renderSavedMatrix(saved);
        dlg("RMTT 灯光 / 点阵",panel);
    }

    private void showLightCheck() {
        if(!tello.connected) {toast("未连接，未运行自检");return;}
        if(!preview) {
            Logger.i("ext","official syntax check requested");
            tello.listenExtOnly(3000);
            tello.commandAsync("sn?",3000,r -> Logger.i("probe","sn? => "+r));
            tello.sendExt("EXT version?",900);
            tello.sendExt("EXT led 255 0 0",900);
            tello.sendExt("EXT led br 1.0 0 0 255",1200);
            StringBuilder chk=new StringBuilder();
            for(int y=0;y<8;y++) for(int x=0;x<8;x++) chk.append((x+y)%2==0?'r':'b');
            tello.sendExt("EXT mled g "+chk,1500);
            tello.sendExt("EXT mled s p heart",1200);
            tello.sendExt("EXT mled r r 1.5 RMTT-OK",1800);
        }
        LinearLayout panel=sheet();
        TextView status=body(preview ?
            "本地预览\n未发送任何硬件指令。以下仅展示检查项目。\n\n版本 · 顶灯 · 呼吸 · 棋盘 · 爱心 · 滚动文字" :
            "检查已发起；请观察顶部灯与点阵。\n\n版本 · 顶灯 · 呼吸 · 棋盘 · 爱心 · 滚动文字");
        status.setTypeface(Typeface.MONOSPACE); status.setBackground(plate(BASE,STROKE));
        status.setPadding(dp(12),dp(10),dp(12),dp(10));
        spaced(panel,status,-1,-2,0,0);
        dlg("官方语法测试",panel);
    }

    private void saveMatrix(MatrixPainterView painter,LinearLayout list) {
        LinearLayout box=sheet();
        EditText name=field("图案名称",false);
        spaced(box,label("名称"),-1,-2,0,4); spaced(box,name,-1,48,0,0);
        skin(new AlertDialog.Builder(this).setTitle("保存当前点阵").setView(box)
           .setNegativeButton("取消",null).setPositiveButton("保存",(d,w) -> {
                List<org.json.JSONObject> library=loadPatterns();
                String text=name.getText().toString().trim();
                if(text.isEmpty()) text="图案 "+(library.size()+1);
                try {
                    org.json.JSONObject item=new org.json.JSONObject();
                    item.put("n",text);
                    int[] red=painterRV(painter), blue=painterBV(painter);
                    org.json.JSONArray r=new org.json.JSONArray(), b=new org.json.JSONArray();
                    for(int i=0;i<64;i++){r.put(red[i]);b.put(blue[i]);}
                    item.put("rv",r); item.put("bv",b);
                    library.add(item); savePatterns(library);
                    renderSavedMatrix(list); toast("已保存："+text);
                } catch(org.json.JSONException e){toast("保存失败");}
           }).create(),500);
    }

    private void renderSavedMatrix(LinearLayout target) {
        target.removeAllViews();
        List<org.json.JSONObject> items=loadPatterns();
        if(items.isEmpty()){
            spaced(target,body("还没有图案。在画板绘制后，点「保存图案」。"),-1,-2,0,0);
            return;
        }
        for(int index=0;index<items.size();index++) {
            final int itemIndex=index;
            org.json.JSONObject item=items.get(index);
            String name=item.optString("n","图案 "+(index+1));
            final int[] red=new int[64], blue=new int[64];
            org.json.JSONArray r=item.optJSONArray("rv"), b=item.optJSONArray("bv");
            if(r!=null && b!=null) {
                for(int i=0;i<64;i++){red[i]=r.optInt(i,0);blue[i]=b.optInt(i,0);}
            } else {
                String old=item.optString("c","");
                for(int i=0;i<old.length()&&i<64;i++){
                    char c=old.charAt(i);
                    if(c=='r') red[i]=255;
                    else if(c=='b') blue[i]=255;
                    else if(c=='p'||c=='1'){red[i]=200;blue[i]=160;}
                }
            }
            LinearLayout itemRow=buttonRow();
            PatternThumbView thumb=new PatternThumbView(this,red,blue);
            thumb.setContentDescription(name+"的预览");
            spaced(itemRow,thumb,48,48,8,0);
            TextView caption=body(name); caption.setSingleLine(true);
            caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
            itemRow.addView(caption,new LinearLayout.LayoutParams(0,-2,1));
            TextView apply=hudButton("应用",() -> sendPattern(red,blue));
            apply.setContentDescription("应用图案："+name); spaced(itemRow,apply,60,48,7,0);
            TextView remove=hudButton("删除",DANGER,() -> {
                AlertDialog confirm=new AlertDialog.Builder(this).setTitle("删除图案")
                    .setMessage("只会删除此条保存的图案：「"+name+"」。")
                    .setNegativeButton("取消",null).setPositiveButton("删除",(d,w) -> {
                        List<org.json.JSONObject> latest=loadPatterns();
                        if(itemIndex<latest.size()) latest.remove(itemIndex);
                        savePatterns(latest);renderSavedMatrix(target);toast("已删除图案");
                    }).create();
                skin(confirm,490);
                confirm.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xffff8793);
            });
            remove.setContentDescription("删除图案："+name); spaced(itemRow,remove,60,48,0,0);
            spaced(target,itemRow,-1,48,0,5);
        }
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
        skin(new AlertDialog.Builder(this).setTitle("静态图案").setItems(names, (d, which) -> {
            if (!tello.connected) { toast("未连接"); return; }
            tello.sendExt("EXT mled s " + codes[which][0] + " " + codes[which][1], 1200);
        }).setNegativeButton("关闭",null).create(),490);
    }

    private void showConsole() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(10), dp(16), dp(10));
        TextView log = new TextView(this);
        log.setTextSize(12f);
        log.setTextColor(0xFF9FE870);
        log.setTypeface(Typeface.MONOSPACE);
        ScrollView consoleScroll=new ScrollView(this);
        consoleScroll.setBackground(plate(BASE,STROKE));
        log.setPadding(dp(10),dp(8),dp(10),dp(8));
        log.setText("本地诊断输出\n");
        consoleScroll.addView(log);
        spaced(col,consoleScroll,-1,96,0,8);
        EditText input=field("输入指令，如 battery? / time?",false);
        spaced(col,input,-1,48,0,6);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        weighted(row,hudButton("发送", () -> {
            String c = input.getText().toString().trim();
            if(c.isEmpty()) {input.setError("请输入指令");return;}
            if(!tello.connected) {log.append("未连接，未发送\n");return;}
            tello.commandAsync(c,4000,resp -> runOnUiThread(() -> {
                log.append("> " + c + "\n" + resp + "\n\n");
                consoleScroll.post(() -> consoleScroll.fullScroll(View.FOCUS_DOWN));
            }));
        }));
        weighted(row,hudButton("解码诊断", () -> runOnUiThread(() ->
                log.append("[decoder] " + (decoder != null ? decoder.stats() : "未启动")
                        + "\n[state] pkts=" + tello.statePackets.get()
                        + " age=" + tello.stateAgeSec() + "s\n\n"))));
        spaced(col,row,-1,48,0,6);
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        weighted(row2,hudButton("上传本次日志", () -> {
            if (preview) {
                skin(new AlertDialog.Builder(this).setTitle("上传本次日志")
                    .setMessage("离线预览：不会读取或上传日志。")
                    .setNegativeButton("取消",null)
                    .setPositiveButton("关闭",null).create(),500);
                return;
            }
            if (prefs.getString("gh_token","").isEmpty()) { toast("请先配置日志令牌"); return; }
            File f = Logger.current();
            if (f == null) { toast("日志未初始化"); return; }
            skin(new AlertDialog.Builder(this).setTitle("上传本次日志")
                .setMessage("日志将写入 GitHub Issues："+LogUploader.LOG_REPO+"。请自行确认目标库的可见性及日志内容。")
                .setNegativeButton("取消",null).setPositiveButton("上传",(d,w) -> {
                    toast("上传中…");
                    LogUploader.upload(f,prefs.getString("gh_token",""),url -> {
                        if(url!=null){copyClip(url);toast("链接已复制");}
                        else toast("上传失败；日志仍保留在本机");
                    });
                }).create(),520);
        }));
        spaced(col,row2,-1,48,0,0);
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
        skin(d,520);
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