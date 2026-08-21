package com.rmtt.controller;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * UDP 11111 接收 Tello/RMTT H.264 裸流 → 提取 NAL（SPS/PPS 作 csd）→ MediaCodec 硬解渲染。
 */
public class H264Decoder {

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Surface surface;
    private Thread thread;
    private MediaCodec codec;
    private long ptsUs = 0;

    // 解析状态（仅解码线程访问）
    private byte[] sps, pps;
    private boolean started = false;

    public H264Decoder(Surface surface) { this.surface = surface; }

    public void start() {
        if (running.compareAndSet(false, true)) {
            thread = new Thread(this::loop, "h264");
            thread.setDaemon(true);
            thread.start();
        }
    }

    public void stop() {
        running.set(false);
        try { if (codec != null) codec.stop(); } catch (Exception ignored) {}
        try { if (codec != null) codec.release(); } catch (Exception ignored) {}
        codec = null;
    }

    private static int findSc(byte[] d, int limit, int from) {
        int i = Math.max(from, 0);
        while (i <= limit - 3) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return i;
            i++;
        }
        return -1;
    }

    private void trySetup() {
        if (sps == null || pps == null || started) return;
        try {
            byte[] csd = new byte[sps.length + pps.length];
            System.arraycopy(sps, 0, csd, 0, sps.length);
            System.arraycopy(pps, 0, csd, sps.length, pps.length);
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 960, 720);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144);
            f.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
            MediaCodec c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            c.configure(f, surface, null, 0);
            c.start();
            codec = c;
            started = true;
        } catch (Exception ignored) { }
    }

    private void drain() {
        MediaCodec c = codec;
        if (c == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running.get()) {
            int out;
            try { out = c.dequeueOutputBuffer(info, 0); } catch (Exception e) { break; }
            if (out >= 0) {
                try { c.releaseOutputBuffer(out, true); } catch (Exception e) { break; }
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
                } else {
                    c.queueInputBuffer(idx, 0, 0, ptsUs, 0);
                }
            }
            drain();
        } catch (Exception ignored) { }
    }

    private void handle(byte[] chunk) {
        int i = 0;
        while (i < chunk.length && chunk[i] == 0) i++;
        if (i + 1 >= chunk.length) return;
        int type = chunk[i + 1] & 0x1F;
        if (type == 7) { sps = chunk; trySetup(); }
        else if (type == 8) { pps = chunk; trySetup(); }
        else if (started) feed(chunk);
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
                if (accLen + n > acc.length) accLen = 0;   // 保护：积压过大丢弃重来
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
        } catch (Exception ignored) {
        } finally {
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
            try { if (codec != null) codec.stop(); } catch (Exception ignored) {}
            try { if (codec != null) codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
    }
}
