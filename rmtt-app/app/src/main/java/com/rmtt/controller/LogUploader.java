package com.rmtt.controller;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * 日志上传：依次尝试 dpaste.org → paste.rs → catbox.moe，
 * 任一成功即返回可公开访问的 URL。
 */
public class LogUploader {

    public interface Cb { void onResult(String urlOrNull); }

    public static void upload(final File file, final Cb cb) {
        new Thread(() -> {
            String url = null;
            try {
                byte[] data = readFile(file);
                if (data.length > 512 * 1024) {           // 超大截断到尾部512KB
                    byte[] tail = new byte[512 * 1024];
                    System.arraycopy(data, data.length - tail.length, tail, 0, tail.length);
                    data = tail;
                }
                String text = new String(data, "UTF-8");

                if (url == null) url = dpaste(text);
                if (url == null) url = pasteRs(data);
                if (url == null) url = catbox(file);

                final String u = (url == null || url.isEmpty()) ? null : url.trim();
                android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                h.post(() -> cb.onResult(u));
            } catch (Exception e) {
                android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                h.post(() -> cb.onResult(null));
            }
        }, "log-upload").start();
    }

    // ---- dpaste.org: 表单 content，返回 JSON 字符串带引号 ----
    private static String dpaste(String text) {
        try {
            String body = "format=url&expiry_days=7&content=" + URLEncoder.encode(text, "UTF-8");
            String resp = httpPostBody("https://dpaste.org/api/",
                    body.getBytes("UTF-8"), "application/x-www-form-urlencoded");
            if (resp != null) {
                resp = resp.replace("\"", "").trim();
                if (resp.startsWith("http")) return resp;
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ---- paste.rs: 原文 POST，返回纯文本 URL ----
    private static String pasteRs(byte[] data) {
        try {
            String resp = httpPostBody("https://paste.rs/", data, "text/plain");
            if (resp != null && resp.startsWith("http")) return resp.trim();
        } catch (Exception ignored) {}
        return null;
    }

    // ---- catbox.moe: multipart 文件上传，返回直链 ----
    private static String catbox(File f) {
        HttpURLConnection c = null;
        try {
            String boundary = "----RMTT" + System.currentTimeMillis();
            c = (HttpURLConnection) new URL("https://catbox.moe/user/api.php").openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            OutputStream os = c.getOutputStream();
            os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"reqtype\"\r\n\r\nfileupload\r\n").getBytes("UTF-8"));
            os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"fileToUpload\"; filename=\"rmtt-log.txt\"\r\nContent-Type: text/plain\r\n\r\n").getBytes("UTF-8"));
            os.write(readFile(f));
            os.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
            os.flush();
            os.close();
            int code = c.getResponseCode();
            if (code / 100 == 2) {
                String resp = readAll(c.getInputStream());
                if (resp != null && resp.startsWith("http")) return resp.trim();
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
        return null;
    }

    private static String httpPostBody(String urlStr, byte[] body, String contentType) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", contentType);
            c.setRequestProperty("User-Agent", "RMTTApp-log");
            OutputStream os = c.getOutputStream();
            os.write(body);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            if (code / 100 == 2) return readAll(c.getInputStream());
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
        return null;
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8").trim();
    }

    private static byte[] readFile(File f) throws Exception {
        FileInputStream fi = new FileInputStream(f);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = fi.read(buf)) > 0) out.write(buf, 0, n);
        fi.close();
        return out.toByteArray();
    }
}
