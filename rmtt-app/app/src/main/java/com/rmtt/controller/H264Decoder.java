package com.rmtt.controller;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * H.264 裸流硬解 v2：统计计数（供调试浮层）、低延迟模式、参数集带内重喂。
 */
public class H264Decoder {

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Surface surface;
    private Thread thread;
    private volatile MediaCodec codec;
    private long ptsUs = 0;

    // 统计
    public final AtomicLong packets = new AtomicLong();
    public final AtomicLong nalCount = new AtomicLong();
    public final AtomicLong framesIn = new AtomicLong();
    public final AtomicLong framesOut = new AtomicLong();
    public volatile boolean configured = false;
    public volatile String lastError = "";

    private byte[] sps, pps;
    private boolean started = false;

    public H264Decoder(Surface surface) { this.surface = surface; }

    public String stats() {
        return "pkt:" + packets.get() + " nal:" + nalCount.get()
                + " in:" + framesIn.get() + " out:" + framesOut.get()
                + " cfg:" + configured
                + (lastError.isEmpty() ? "" : " err:" + lastError);
    }

    public void start() {
        if (running.compareAndSet(false, true)) {
            thread = new Thread(this::loop, "h264");
            thread.setDaemon(true);
            thread.start();
        }
    }

    public void stop() {
        running.set(false);
        Thread t = thread;
        thread = null;
        try { if (codec != null) codec.stop(); } catch (Exception ignored) {}
        try { if (codec != null) codec.release(); } catch (Exception ignored) {}
        codec = null;
        if (t != null) {
            try { t.join(800); } catch (Exception ignored) {}   // 等 socket 关闭再返回，防双绑定抢包
        }
    }

    private static int findSc(byte[] d, int limit, int from) {
        int i = Math.max(from, 0);
        while (i <= limit - 3) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return i;
            i++;
        }
        return -1;
    }

    private synchronized void trySetup() {
        if (sps == null || pps == null || started) return;
        // 方案A：csd-0=SPS、csd-1=PPS 分立（多数机型兼容性最好）+ 低延迟
        if (setupWith(false, true)) return;
        // 方案B：csd-0=SPS+PPS 合并、无低延迟
        if (setupWith(true, false)) return;
        lastError = "configure:all-failed";
    }

    private boolean setupWith(boolean mergedCsd, boolean lowLatency) {
        try {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 960, 720);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144);
            if (mergedCsd) {
                byte[] csd = new byte[sps.length + pps.length];
                System.arraycopy(sps, 0, csd, 0, sps.length);
                System.arraycopy(pps, 0, csd, sps.length, pps.length);
                f.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
            } else {
                f.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                f.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
            }
            if (lowLatency && Build.VERSION.SDK_INT >= 30) {
                try { f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Exception ignored) {}
            }
            MediaCodec c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            c.configure(f, surface, null, 0);
            c.start();
            codec = c;
            started = true;
            configured = true;
            lastError = "";
            return true;
        } catch (Exception e) {
            lastError = "cfg(" + (mergedCsd ? "merged" : "split") + "):" + e.getClass().getSimpleName();
            return false;
        }
    }

    private void drain() {
        MediaCodec c = codec;
        if (c == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running.get()) {
            int out;
            try { out = c.dequeueOutputBuffer(info, 0); } catch (Exception e) { break; }
            if (out >= 0) {
                try { c.releaseOutputBuffer(out, true); framesOut.incrementAndGet(); }
                catch (Exception e) { break; }
            } else break;
        }
    }

    private void feed(byte[] chunk) {
        MediaCodec c = codec;
        if (c == null) return;
        try {
            int idx = c.dequeueInputBuffer(10_000);
            if (idx >= 0) {
                ByteBuffer ib = c.getInputBuffer(idx);
                ptsUs += 2000;
                if (ib != null && chunk.length <= ib.capacity()) {
                    ib.clear();
                    ib.put(chunk);
                    c.queueInputBuffer(idx, 0, chunk.length, ptsUs, 0);
                    framesIn.incrementAndGet();
                } else {
                    c.queueInputBuffer(idx, 0, 0, ptsUs, 0);
                }
            }
            drain();
        } catch (Exception e) {
            lastError = "feed:" + e.getClass().getSimpleName();
        }
    }

    private void handle(byte[] chunk) {
        nalCount.incrementAndGet();
        int i = 0;
        while (i < chunk.length && chunk[i] == 0) i++;
        if (i + 1 >= chunk.length) return;
        int type = chunk[i + 1] & 0x1F;
        if (type == 7) {
            sps = chunk;
            trySetup();
            if (started) feed(chunk);       // 带内参数集也喂给解码器
        } else if (type == 8) {
            pps = chunk;
            trySetup();
            if (started) feed(chunk);
        } else if (started) {
            feed(chunk);
        }
    }

    private void loop() {
        byte[] acc = new byte[1 << 18];
        int accLen = 0;
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(TelloClient.VIDEO_PORT));
            sock.setReceiveBufferSize(1 << 21);
            sock.setSoTimeout(3000);

            DatagramPacket pkt = new DatagramPacket(new byte[65536], 65536);
            while (running.get()) {
                try { sock.receive(pkt); } catch (SocketTimeoutException e) { continue; }
                int n = pkt.getLength();
                if (n <= 0) continue;
                packets.incrementAndGet();
                if (accLen + n > acc.length) accLen = 0;
                System.arraycopy(pkt.getData(), pkt.getOffset(), acc, accLen, n);
                accLen += n;

                int searchFrom = 0, consumedTo = 0;
                while (true) {
                    int s1 = findSc(acc, accLen, searchFrom);
                    if (s1 < 0 || s1 >= accLen) break;
                    int s2 = findSc(acc, accLen, s1 + 3);
                    if (s2 < 0 || s2 > accLen) break;
                    byte[] chunk = new byte[s2 - s1];
                    System.arraycopy(acc, s1, chunk, 0, s2 - s1);
                    handle(chunk);
                    searchFrom = s2;
                    consumedTo = s2;
                }
                if (consumedTo > 0) {
                    System.arraycopy(acc, consumedTo, acc, 0, accLen - consumedTo);
                    accLen -= consumedTo;
                }
            }
        } catch (Exception e) {
            lastError = "loop:" + e.getClass().getSimpleName();
        } finally {
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
            try { if (codec != null) codec.stop(); } catch (Exception ignored) {}
            try { if (codec != null) codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
    }
}
