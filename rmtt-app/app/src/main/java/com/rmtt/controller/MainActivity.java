package com.rmtt.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.PixelCopy;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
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
 * 全屏图传 + 悬浮控制层（复刻官方操控页布局）
 */
public class MainActivity extends Activity {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final TelloClient tello = new TelloClient();
    private H264Decoder decoder;

    private SurfaceView surface;
    private TextView connPill, batPill, takeoffBtn, speedBtn, recordBtn, armBtn, streamBtn;

    private boolean streaming = false, recording = false;
    private File recordDir;
    private final int[] speedPresets = {20, 40, 60, 80, 100};
    private int speedIdx = 2;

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

    private WifiManager.WifiLock wifiLock;

    // ---------------------------------------------------------------- 生命周期

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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
        });
        tello.onState = m -> runOnUiThread(() -> updateTelemetry(m));

        tello.startRcLoop();
        main.postDelayed(connectRunnable, 600);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacks(connectRunnable);
        main.removeCallbacks(recordTick);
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
        tv.setTextSize(13f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(16));
        tv.setBackground(gd);
        tv.setOnClickListener(v -> action.run());
        return tv;
    }

    private TextView hudButton(String text, Runnable action) {
        return hudButton(text, 0xB31A222B, Color.WHITE, action);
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
        batPill = hudButton("--%", 0xB31A222B, Color.WHITE, () -> {});
        top.addView(batPill);
        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // 左功能栏
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        streamBtn = hudButton("图传开", this::toggleStream);
        left.addView(streamBtn); left.addView(space(dp(10)));
        left.addView(hudButton("相册", this::showAlbum)); left.addView(space(dp(10)));
        left.addView(hudButton("灯效", this::showLightPanel)); left.addView(space(dp(10)));
        left.addView(hudButton("控制台", this::showConsole));
        root.addView(left, frameParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, dp(6), 0, 0, 0));

        // 右功能栏
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.RIGHT);
        speedBtn = hudButton(speedLabel(), this::cycleSpeed);
        right.addView(speedBtn); right.addView(space(dp(10)));
        right.addView(hudButton("拍照", this::takePhoto)); right.addView(space(dp(10)));
        recordBtn = hudButton("录像", this::toggleRecord);
        right.addView(recordBtn);
        root.addView(right, frameParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, dp(6), 0));

        // 底部摇杆与飞行键
        int stickSize = dp(140);

        JoystickView leftStick = new JoystickView(this, "油门", "偏航", (x, y) -> {
            tello.rcC = y;   // 升降
            tello.rcD = x;   // 偏航
        });
        root.addView(leftStick, frameParams(stickSize, stickSize,
                Gravity.BOTTOM | Gravity.LEFT, dp(24), 0, 0, dp(28)));

        JoystickView rightStick = new JoystickView(this, "", "前后/左右", (x, y) -> {
            tello.rcB = y;   // 前后
            tello.rcA = x;   // 左右
        });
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

    // ---------------------------------------------------------------- 遥测

    private void updateTelemetry(Map<String, Float> m) {
        Float batF = m.get("bat"), hF = m.get("h"), tF = m.get("time");
        StringBuilder sb = new StringBuilder();
        sb.append(batF != null ? "电量:" + batF.intValue() + "%" : "电量:--%");
        if (hF != null) sb.append(" 高度:").append(hF.intValue()).append("dm");
        if (tF != null && tF > 0) sb.append(" 时长:").append(tF.intValue()).append("s");
        batPill.setText(sb.toString());
        if (batF != null && batF < 15) toast("⚠ 电量低，请立即降落！");
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private String speedLabel() { return "速度:" + speedPresets[speedIdx]; }

    private void cycleSpeed() {
        speedIdx = (speedIdx + 1) % speedPresets.length;
        int v = speedPresets[speedIdx];
        speedBtn.setText(speedLabel());
        tello.speedCmS = v;
        tello.commandAsync("speed " + v);
    }

    private void toggleTakeoff() {
        if (!tello.connected) { toast("未连接无人机"); return; }
        if (!tello.flying) {
            tello.commandAsync("takeoff", 6000, resp -> {
                if (resp.toLowerCase().startsWith("ok")) {
                    tello.flying = true;
                    runOnUiThread(() -> takeoffBtn.setText("一键降落"));
                } else runOnUiThread(() -> toast("起飞失败：" + resp));
            });
        } else doLand("land");
    }

    private void doLand(String cmd) {
        tello.commandAsync(cmd, 8000, resp -> {
            if (resp.toLowerCase().startsWith("ok")) {
                tello.flying = false;
                runOnUiThread(() -> takeoffBtn.setText("一键起飞"));
            }
        });
    }

    private void toggleStream() {
        if (!streaming) {
            tello.commandAsync("streamon", 8000, resp -> {
                if (resp.toLowerCase().startsWith("ok")) {
                    streaming = true;
                    runOnUiThread(() -> streamBtn.setText("图传关"));
                    startDecoder();
                } else runOnUiThread(() -> toast("图传开启失败：" + resp));
            });
        } else {
            tello.commandAsync("streamoff");
            streaming = false;
            if (decoder != null) decoder.stop();
            decoder = null;
            streamBtn.setText("图传开");
        }
    }

    private void startDecoder() {
       android.view.Surface surf = surface.getHolder().getSurface();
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
            PixelCopy.request(surface, bmp, result ->
                            done.on(result == PixelCopy.SUCCESS ? bmp : null), main);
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
            gd.setColor(0xB31A222B); gd.setCornerRadius(dp(16));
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
        tv.setText("① 手机WiFi连接无人机热点 RMTT-xxxxxx（开放网络）\n"
                + "② 打开本App自动握手（命令端口UDP 8889）\n"
                + "③ 点「图传开」看实时画面（UDP 11111 硬解）\n"
                + "④ 「一键起飞」后用左右摇杆飞行：\n"
                + "     左摇杆＝油门(升降)+偏航(转向)\n"
                + "     右摇杆＝前后+左右平移\n"
                + "⑤ 随时「紧急停止」会直接停桨（仅紧急用！）\n"
                + "⑥ 电量<20% 请立即降落\n\n"
                + "提示：「操控开关」可临时锁定摇杆防止误触。");
        dlg("RMTT 操控 · 使用说明", tv);
    }

    private void showFlipMenu() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setPadding(dp(16), dp(10), dp(16), dp(10));
        String[][] flips = {{"前翻", "flip f"}, {"后翻", "flip b"}, {"左翻", "flip l"}, {"右翻", "flip r"}};
        for (String[] pair : flips) {
            l.addView(hudButton(pair[0], () -> tello.commandAsync(pair[1])));
            l.addView(space(dp(8)));
        }
        dlg("翻滚特技（需飞行中）", l);
    }

    private void showMoreMenu() {
        String[] items = {"切换速度", "查询电量", "重启无人机(reboot)", "关于"};
        new AlertDialog.Builder(this).setTitle("更多").setItems(items, (dlg, which) -> {
            switch (which) {
                case 0: cycleSpeed(); break;
                case 1: tello.commandAsync("battery?", 3000, resp ->
                        runOnUiThread(() -> toast("电量 " + resp))); break;
                case 2: tello.commandAsync("reboot"); break;
                case 3: showHelp(); break;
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

    /** RMTT 灯光 + 点阵面板 */
    private void showLightPanel() {
        ScrollView box = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(10), dp(16), dp(10));
        box.addView(col);

        col.addView(label("顶部 LED"));
        final int[] mode = {1};
        final String[] modeNames = {"熄灭", "常亮", "闪烁", "呼吸"};
        List<TextView> modeButtons = new ArrayList<>();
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

        final int[] rgb = {0, 255, 136};
        String[] names = {"R", "G", "B"};
        for (int ch = 0; ch < 3; ch++) {
            final int channel = ch;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(this);
            name.setText(names[channel]); name.setTextColor(Color.WHITE); name.setTextSize(13f);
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
        input.setHint("输入指令 如 battery? / EXT led 3 255 0 0");
        col.addView(input);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(hudButton("发送", () -> {
            String c = input.getText().toString().trim();
            if (!c.isEmpty())
                tello.commandAsync(c, 4000, resp -> runOnUiThread(() ->
                        log.append("> " + c + "\n" + resp + "\n\n")));
        }));
        col.addView(row);
        tello.onCommandLog = (cmd, resp) -> runOnUiThread(() ->
                log.append("> " + cmd + "\n" + resp + "\n\n"));
        dlg("控制台", col);
    }
}
