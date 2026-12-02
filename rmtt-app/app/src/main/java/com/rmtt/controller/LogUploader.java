package com.rmtt.controller;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 日志上传：配置了 GitHub 令牌时直传 Issues（开发者可直接拉取），
 * 不回退至任何公共粘贴源。
 */
public class LogUploader {

    public static final String LOG_REPO = "gujiu502/rmtt-tello-logs";

    public interface Cb { void onResult(String urlOrNull); }

    public static void upload(final File file, final String ghToken, final Cb cb) {
        new Thread(() -> {
            String url = null;
            try {
                byte[] data = readFile(file);
                if (data.length > 512 * 1024) {           // 超大截断到尾部512KB
                    byte[] tail = new byte[512 * 1024];
                    System.arraycopy(data, data.length - tail.length, tail, 0, tail.length);
                    data = tail;
                }
                final String text = new String(data, "UTF-8");

                if (ghToken != null && !ghToken.trim().isEmpty()) {
                    url = githubIssue(ghToken.trim(), text);
                }
                final String u = (url == null || url.isEmpty()) ? null : url.trim();
                android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                h.post(() -> cb.onResult(u));
            } catch (Exception e) {
                android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                h.post(() -> cb.onResult(null));
            }
        }, "log-upload").start();
    }

    // ---- GitHub Issues：需要仅限日志仓库 Issues 权限的细粒度令牌 ----
    private static String githubIssue(String token, String text) {
        HttpURLConnection c = null;
        try {
            String stamp = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
                    .format(new java.util.Date());
            org.json.JSONObject json = new org.json.JSONObject();
            json.put("title", "RMTT飞行日志 " + stamp);
            json.put("body", text);
            byte[] out = json.toString().getBytes("UTF-8");

            c = (HttpURLConnection) new URL("https://api.github.com/repos/" + LOG_REPO + "/issues").openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(25000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Authorization", "token " + token);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("User-Agent", "RMTTApp");
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            os.write(out);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            if (code == 201) {
                String resp = readAll(c.getInputStream());
                int i = resp.indexOf("\"number\":");
                if (i > 0) {
                    String tail = resp.substring(i + 9).trim();
                    String num = tail.split("[^0-9]")[0];
                    return "https://github.com/" + LOG_REPO + "/issues/" + num;
                }
                return "https://github.com/" + LOG_REPO + "/issues";
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored2) {}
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
