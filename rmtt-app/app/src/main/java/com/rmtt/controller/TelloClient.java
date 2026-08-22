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
import java.util.concurrent.atomic.AtomicLong;

/**
 * RMTT/Tello UDP 驱动 v2
 *  - RC 固定 20Hz 持续发送（含零值）→ 松杆自动回正悬停
 *  - 状态流统计 + 查询轮询器（battery/speed/time/height/wifi）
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
    public volatile boolean armed = true;
    /** 正在执行自动降落：期间锁上推油门、中央键只重复降落 */
    public volatile boolean landing = false;
    public volatile int speedCmS = 50;
    public volatile int lastBattery = -1;

    public volatile int rcA = 0, rcB = 0, rcC = 0, rcD = 0;

    // 统计
    public final AtomicLong statePackets = new AtomicLong();
    public final AtomicLong cmdSent = new AtomicLong();
    public volatile String lastCmdError = "";

    // 最近一次状态快照（供姿态仪等 UI 读取）
    private volatile Map<String, Float> lastState = new HashMap<>();
    // 查询轮询结果
    private volatile Map<String, String> queryCache = new HashMap<>();

    public interface StateListener { void onState(Map<String, Float> data); }
    public interface CmdLogListener { void onLog(String cmd, String resp); }
    public interface ConnListener { void onChange(boolean connected, String msg); }

    public StateListener onState;
    public CmdLogListener onCommandLog;
    public ConnListener onConnectionChanged;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread rcThread = new HandlerThread("rc");
    private Handler rcHandler, pollHandler;
    private final AtomicBoolean rcRunning = new AtomicBoolean(false);
    private final AtomicBoolean pollRunning = new AtomicBoolean(false);

    public TelloClient() {
        rcThread.start();
        rcHandler = new Handler(rcThread.getLooper());
        pollHandler = new Handler(rcThread.getLooper());
    }

    public Map<String, Float> snapshotState() { return lastState; }
    public Map<String, String> queryValues() { return queryCache; }
    public float stateAgeSec() {
        Long t = stateLastMs;
        return t == null ? -1 : (System.currentTimeMillis() - t) / 1000f;
    }
    private volatile Long stateLastMs = null;

    private InetAddress addr() {
        try {
            if (addr == null) addr = InetAddress.getByName(DRONE_IP);
            return addr;
        } catch (Exception e) { throw new RuntimeException(e); }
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

    /** 该数据包是否是本条指令的回复：控制指令只认ok/error，查询指令接受短值；其余为ESP32转发的异步包，丢弃 */
    private static boolean isReplyFor(String cmd, String t) {
        String low = t.toLowerCase();
        if (low.startsWith("ok") || low.startsWith("error")) return true;
        if (cmd.trim().endsWith("?")) return t.length() <= 32 && !t.contains(";");
        return false;
    }

    public String sendCommand(String cmd, int timeoutMs) {
        DatagramSocket s = ensureCmdSocket();
        synchronized (cmdLock) {
            try {
                byte[] data = cmd.getBytes("US-ASCII");
                s.send(new DatagramPacket(data, data.length, addr(), CMD_PORT));
                cmdSent.incrementAndGet();
                long deadline = System.currentTimeMillis() + timeoutMs;
                byte[] buf = new byte[2048];
                String text = null;
                while (text == null) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) throw new java.net.SocketTimeoutException("no valid reply");
                    s.setSoTimeout((int) Math.min(remain, 500));
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    try {
                        s.receive(resp);
                    } catch (java.net.SocketTimeoutException st) {
                        continue;
                    }
                    String t = new String(resp.getData(), 0, resp.getLength(), "UTF-8").trim();
                    if (!isReplyFor(cmd, t)) {
                        if (onCommandLog != null) onCommandLog.onLog(cmd + " (忽略串扰包)", t);
                        continue;
                    }
                    text = t;
                }
                lastCmdError = "";
                if (onCommandLog != null) onCommandLog.onLog(cmd, text);
                return text;
            } catch (Exception e) {
                String text = "<无回复 " + e.getClass().getSimpleName() + ">";
                lastCmdError = cmd + ": " + text;
                if (onCommandLog != null) onCommandLog.onLog(cmd, text);
                return text;
            }
        }
    }

    public String sendCommand(String cmd) { return sendCommand(cmd, 4000); }

    public void commandAsync(final String cmd, int timeoutMs, final java.util.function.Consumer<String> done) {
        new Thread(() -> {
            final String r = sendCommand(cmd, timeoutMs);
            if (done != null) main.post(() -> done.accept(r));
        }, "cmd").start();
    }

    public void commandAsync(String cmd) { commandAsync(cmd, 4000, null); }

    /** EXT灯效专用通道：独立socket串行收发，回复完整记录进日志，不污染指令FIFO */
    private DatagramSocket extSocket;
    private final java.util.concurrent.ExecutorService extEx =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "ext");
                t.setDaemon(true);
                return t;
            });

    public void sendExt(String cmd) { sendExt(cmd, 600); }

    /** 纯监听：不发任何指令，收一段时间内到达ext端口的所有数据包 */
    public void listenExtOnly(final int ms) {
        extEx.execute(() -> {
            try {
                if (extSocket == null || extSocket.isClosed()) {
                    extSocket = new DatagramSocket();
                    extSocket.setReuseAddress(true);
                }
                Logger.i("ext", "<静听" + ms + "ms开始>");
                long end = System.currentTimeMillis() + ms;
                int got = 0;
                extSocket.setSoTimeout(400);
                while (System.currentTimeMillis() < end) {
                    byte[] buf = new byte[128];
                    DatagramPacket pk = new DatagramPacket(buf, buf.length);
                    try {
                        extSocket.receive(pk);
                        String r = new String(pk.getData(), 0, pk.getLength()).trim();
                        Logger.i("ext", "<被动收到> \"" + r + "\" 来自 " + pk.getAddress().getHostAddress() + ":" + pk.getPort());
                        got++;
                    } catch (Exception te) {
                        // 超时继续等
                    }
                }
                Logger.i("ext", "<静听结束> 共收到 " + got + " 条");
            } catch (Exception e) {
                Logger.i("ext", "listen !! " + e);
            }
        });
    }

    public void sendExt(final String cmd, final int timeoutMs) {
        extEx.execute(() -> {
            try {
                if (extSocket == null || extSocket.isClosed()) {
                    extSocket = new DatagramSocket();
                    extSocket.setReuseAddress(true);
                }
                byte[] data = cmd.getBytes("US-ASCII");
                extSocket.send(new DatagramPacket(data, data.length, addr(), CMD_PORT));
                cmdSent.incrementAndGet();
                Logger.i("ext", cmd);
                byte[] buf = new byte[64];
                DatagramPacket pk = new DatagramPacket(buf, buf.length);
                extSocket.setSoTimeout(timeoutMs);
                try {
                    extSocket.receive(pk);
                    String r = new String(pk.getData(), 0, pk.getLength()).trim();
                    Logger.i("ext", cmd + " => " + r);
                } catch (Exception timeout) {
                    Logger.i("ext", cmd + " => <无回复>");
                }
            } catch (Exception e) {
                Logger.i("ext", cmd + " !! " + e);
            }
        });
    }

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
                    queryCache.put(q, v);
                    if (!v.contains("<")) extra.append("  ").append(q).append("=").append(v);
                    if (q.equals("battery?")) {
                        try { lastBattery = Integer.parseInt(v.trim()); } catch (Exception ignored) {}
                    }
                }
                startStateListener();
                startQueryPoller();
            } else {
                stopQueryPoller();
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
        stopQueryPoller();
        connected = false;
        if (stateThread != null) stateThread.interrupt();
        DatagramSocket[] socks = {cmdSocket, rcSocket, stateSocket, extSocket};
        for (DatagramSocket s : socks) { try { if (s != null) s.close(); } catch (Exception ignored) {} }
        cmdSocket = rcSocket = stateSocket = extSocket = null;
    }

    // ---------------------------------------------------------------- 状态流

    private void startStateListener() {
        if (stateThread != null && stateThread.isAlive()) return;
        if (stateSocket != null && !stateSocket.isClosed()) return;   // 已在监听
        stateThread = new Thread(() -> {
            DatagramSocket s = null;
            try {
                s = new DatagramSocket(null);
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
                        statePackets.incrementAndGet();
                        stateLastMs = System.currentTimeMillis();
                        lastState = map;
                        Float bat = map.get("bat");
                        if (bat != null) lastBattery = (int) (float) bat;
                        if (onState != null) onState.onState(map);
                    } catch (SocketTimeoutException ignored) {
                    } catch (Exception e) {
                        break;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) {}
                if (stateSocket == s) stateSocket = null;
            }
        });
        stateThread.setDaemon(true);
        stateThread.start();
    }

    // ---------------------------------------------------------------- 查询轮询（每4s一条，避免刷爆命令通道）

    private static final String[] POLLS = {"battery?", "speed?", "time?", "height?", "wifi?"};
    private int pollIdx = 0;

    private final Runnable pollTick = new Runnable() {
        @Override public void run() {
            if (!pollRunning.get() || !connected) return;
            String q = POLLS[pollIdx % POLLS.length];
            pollIdx++;
            String v = sendCommand(q, 2500);
            if (!v.contains("<")) {
                queryCache.put(q, v);
                if (q.equals("battery?")) {
                    try { lastBattery = Integer.parseInt(v.trim()); } catch (Exception ignored) {}
                }
            }
            pollHandler.postDelayed(this, 4000);
        }
    };

    private void startQueryPoller() {
        if (pollRunning.compareAndSet(false, true)) pollHandler.postDelayed(pollTick, 2000);
    }

    private void stopQueryPoller() {
        pollRunning.set(false);
        pollHandler.removeCallbacks(pollTick);
    }

    // ---------------------------------------------------------------- RC：固定20Hz持续发送（含零值）→ 松杆自动回正

    private final Runnable rcTick = new Runnable() {
        private int zeroBurst = 0;
        @Override public void run() {
            if (!rcRunning.get()) return;
            boolean active = rcA != 0 || rcB != 0 || rcC != 0 || rcD != 0;
            if (connected && armed) {
                try {
                    if (active) {
                        byte[] data = ("rc " + rcA + " " + rcB + " " + rcC + " " + rcD).getBytes("US-ASCII");
                        ensureRcSocket().send(new DatagramPacket(data, data.length, addr(), CMD_PORT));
                        zeroBurst = 20;                       // 松杆后补发20帧零值（约1秒）
                    } else if (zeroBurst > 0) {
                        byte[] data = "rc 0 0 0 0".getBytes("US-ASCII");
                        ensureRcSocket().send(new DatagramPacket(data, data.length, addr(), CMD_PORT));
                        zeroBurst--;
                    }
                    // 补发结束后停止刷 rc，避免持续零值包干扰无人机自身定高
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
