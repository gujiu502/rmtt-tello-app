package com.rmtt.controller;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RMTT/Tello UDP 驱动
 * 命令 8889（请求-应答）· RC 高频通道 · 状态 8890 · 视频 11111（H264Decoder 负责）
 */
public class TelloClient {

    public static final String DRONE_IP = "192.168.10.1";
    public static final int CMD_PORT = 8889;
    public static final int STATE_PORT = 8890;
    public static final int VIDEO_PORT = 11111;

    private DatagramSocket cmdSocket, rcSocket, stateSocket;
    private Thread stateThread;
    private final Object cmdLock = new Object();
    private InetAddress addr;

    public volatile boolean connected = false;
    public volatile boolean flying = false;
    public volatile boolean armed = true;      // 操控开关
    public volatile int speedCmS = 50;
    public volatile int lastBattery = -1;

    // 摇杆目标 -100..100
    public volatile int rcA = 0, rcB = 0, rcC = 0, rcD = 0;

    public interface StateListener { void onState(Map<String, Float> data); }
    public interface CmdLogListener { void onLog(String cmd, String resp); }
    public interface ConnListener { void onChange(boolean connected, String msg); }

    public StateListener onState;
    public CmdLogListener onCommandLog;
    public ConnListener onConnectionChanged;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread rcThread = new HandlerThread("rc");
    private Handler rcHandler;
    private final AtomicBoolean rcRunning = new AtomicBoolean(false);

    public TelloClient() {
        rcThread.start();
        rcHandler = new Handler(rcThread.getLooper());
    }

    private InetAddress addr() {
        try {
            if (addr == null) addr = InetAddress.getByName(DRONE_IP);
            return addr;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private DatagramSocket ensureCmdSocket() {
        if (cmdSocket == null) {
            try {
                cmdSocket = new DatagramSocket();
                cmdSocket.setReuseAddress(true);
            } catch (Exception e) { throw new RuntimeException(e); }
        }
        return cmdSocket;
    }

    private DatagramSocket ensureRcSocket() {
        if (rcSocket == null) {
            try {
                rcSocket = new DatagramSocket();
                rcSocket.setReuseAddress(true);
            } catch (Exception e) { throw new RuntimeException(e); }
        }
        return rcSocket;
    }

    /** 同步发送指令并等待回复——不要在主线程调用！ */
    public String sendCommand(String cmd, int timeoutMs) {
        DatagramSocket s = ensureCmdSocket();
        synchronized (cmdLock) {
            try {
                s.setSoTimeout(timeoutMs);
                byte[] data = cmd.getBytes("US-ASCII");
                s.send(new DatagramPacket(data, data.length, addr(), CMD_PORT));
                byte[] buf = new byte[2048];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                s.receive(resp);
                String text = new String(resp.getData(), 0, resp.getLength(), "UTF-8").trim();
                if (onCommandLog != null) onCommandLog.onLog(cmd, text);
                return text;
            } catch (Exception e) {
                String text = "<无回复 " + e.getClass().getSimpleName() + ">";
                if (onCommandLog != null) onCommandLog.onLog(cmd, text);
                return text;
            }
        }
    }

    public String sendCommand(String cmd) { return sendCommand(cmd, 4000); }

    /** 后台线程执行指令，回调切回主线程。 */
    public void commandAsync(final String cmd, int timeoutMs, final java.util.function.Consumer<String> done) {
        new Thread(() -> {
            final String r = sendCommand(cmd, timeoutMs);
            if (done != null) main.post(() -> done.accept(r));
        }, "cmd").start();
    }

    public void commandAsync(String cmd) { commandAsync(cmd, 4000, null); }

    // ---------------------------------------------------------------- 连接

    public void connect() { connect(null); }

    public void connect(final ConnListener done) {
        new Thread(() -> {
            ensureCmdSocket(); ensureRcSocket();
            String r = sendCommand("command", 3500);
            connected = r.toLowerCase().startsWith("ok");
            StringBuilder extra = new StringBuilder();
            if (connected) {
                String[] qs = {"sdk?", "battery?"};
                for (String q : qs) {
                    String v = sendCommand(q, 2000);
                    if (!v.contains("<")) extra.append("  ").append(q).append("=").append(v);
                    if (q.equals("battery?")) {
                        try { lastBattery = Integer.parseInt(v.trim()); } catch (Exception ignored) {}
                    }
                }
                startStateListener();
            }
            String msg = connected ? "已连接" + extra : "连接失败(" + r + ")";
            if (onConnectionChanged != null) onConnectionChanged.onChange(connected, msg);
            if (done != null) main.post(() -> done.onChange(connected, r));
        }, "connect").start();
    }

    public void disconnect(boolean emergencyIfFlying) {
        if (emergencyIfFlying && connected && flying) {
            try { sendCommand("emergency", 1500); } catch (Exception ignored) {}
        }
        stopRcLoop();
        connected = false;
        if (stateThread != null) stateThread.interrupt();
        DatagramSocket[] socks = {cmdSocket, rcSocket, stateSocket};
        for (DatagramSocket s : socks) { try { if (s != null) s.close(); } catch (Exception ignored) {} }
        cmdSocket = rcSocket = stateSocket = null;
    }

    // ---------------------------------------------------------------- 状态

    private void startStateListener() {
        if (stateThread != null && stateThread.isAlive()) return;
        stateThread = new Thread(() -> {
            try {
                DatagramSocket s = new DatagramSocket(null);
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(STATE_PORT));
                stateSocket = s;
                byte[] buf = new byte[4096];
                while (!Thread.interrupted() && connected) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        s.receive(p);
                        String raw = new String(p.getData(), 0, p.getLength(), "UTF-8");
                        Map<String, Float> map = new HashMap<>();
                        for (String seg : raw.split(";")) {
                            int i = seg.indexOf(':');
                            if (i > 0) {
                                String k = seg.substring(0, i).trim();
                                Float v = null;
                                try { v = Float.parseFloat(seg.substring(i + 1).trim()); } catch (Exception ignored) {}
                                if (v != null) map.put(k, v);
                            }
                        }
                        Float bat = map.get("bat");
                        if (bat != null) lastBattery = (int) (float) bat;
                        if (onState != null) onState.onState(map);
                    } catch (SocketTimeoutException ignored) {
                    } catch (Exception e) {
                        break;
                    }
                }
            } catch (Exception ignored) { }
        });
        stateThread.setDaemon(true);
        stateThread.start();
    }

    // ---------------------------------------------------------------- RC

    private final Runnable rcTick = new Runnable() {
        @Override public void run() {
            if (!rcRunning.get()) return;
            int a = rcA, b = rcB, c = rcC, d = rcD;
            if (connected && armed && (a != 0 || b != 0 || c != 0 || d != 0)) {
                try {
                    byte[] data = ("rc " + a + " " + b + " " + c + " " + d).getBytes("US-ASCII");
                    ensureRcSocket().send(new DatagramPacket(data, data.length, addr(), CMD_PORT));
                } catch (Exception ignored) {}
            }
            rcHandler.postDelayed(this, 50);
        }
    };

    public void startRcLoop() {
        if (rcRunning.compareAndSet(false, true)) rcHandler.postDelayed(rcTick, 50);
    }

    public void stopRcLoop() {
        rcRunning.set(false);
        rcHandler.removeCallbacks(rcTick);
    }

    public void zeroRc() { rcA = 0; rcB = 0; rcC = 0; rcD = 0; }
}
