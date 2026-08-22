package com.rmtt.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 自动更新：启动/手动检查 update.json（GitHub raw + jsdelivr 双源），
 * 有新版本则从 GitHub Releases 下载 APK（jsdelivr 兜底）并引导安装。
 */
public class Updater {

    /** 发版时同步递增：AndroidManifest versionCode/versionName + 仓库根 update.json */
    public static final int VERSION_CODE = 35;
    public static final String VERSION_NAME = "1.34";

    private static final String RAW_GITHUB = "https://raw.githubusercontent.com/gujiu502/rmtt-tello-app/main/";
    private static final String RAW_CDN = "https://cdn.jsdelivr.net/gh/gujiu502/rmtt-tello-app@main/";
    private static final String RELEASE_LATEST = "https://github.com/gujiu502/rmtt-tello-app/releases/latest/download/";

    private static final Handler main = new Handler(Looper.getMainLooper());

    public interface CheckCb { void on(boolean available, int newCode, String newName, String notes); }

    // ---------------------------------------------------------------- 检查

    private static String httpGet(String urlStr, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            URL u = new URL(urlStr);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("User-Agent", "RMTTApp/" + VERSION_NAME);
            if (c.getResponseCode() != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toString("UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    /** silent=true 时静默检查（失败不提示）。 */
    public static void check(final Activity act, final boolean silent, final CheckCb extra) {
        new Thread(() -> {
            String json = null;
            String[] bases = {RAW_GITHUB, RELEASE_LATEST, RAW_CDN};
            for (String base : bases) {
                json = httpGet(base + "update.json", 5000);
                if (json != null) break;
            }
            final String j = json;
            main.post(() -> {
                if (j == null) {
                    if (!silent) toast(act, "检查更新失败（网络不可达或源被墙）");
                    return;
                }
                try {
                    JSONObject jo = new JSONObject(j);
                    int remoteCode = jo.optInt("versionCode", 0);
                    String remoteName = jo.optString("versionName", "?");
                    String notes = jo.optString("notes", "").replace("\\n", "\n");
                    boolean avail = remoteCode > VERSION_CODE;
                    if (avail) {
                        new AlertDialog.Builder(act)
                                .setTitle("发现新版本 v" + remoteName)
                                .setMessage(notes + "\n\n当前 v" + VERSION_NAME + " → 最新 v" + remoteName)
                                .setPositiveButton("立即更新", (d, w) ->
                                        downloadAndInstall(act, jo.optString("apk", "RMTT-debug.apk"), true))
                                .setNegativeButton("以后再说", null)
                                .show();
                    } else if (!silent) {
                        toast(act, "已是最新版本 v" + VERSION_NAME);
                    }
                    if (extra != null) extra.on(avail, remoteCode, remoteName, notes);
                } catch (Exception e) {
                    if (!silent) toast(act, "解析更新信息失败");
                }
            });
        }, "update-check").start();
    }

    // ---------------------------------------------------------------- 下载 + 安装

    public static void downloadAndInstall(final Activity act, final String apkName, final boolean primarySource) {
        if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
            try {
                act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + act.getPackageName())));
            } catch (Exception ignored) {}
            toast(act, "请先允许「安装未知应用」，再重新点更新");
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) act.getSystemService(Context.DOWNLOAD_SERVICE);
            String url = primarySource ? RELEASE_LATEST + apkName : RAW_CDN + apkName;
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setTitle("RMTT 操控 更新包");
            req.setDescription(primarySource ? "来源：GitHub Releases" : "来源：jsdelivr 镜像");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, apkName);
            final long id = dm.enqueue(req);
            toast(act, "开始下载更新包…");

            final Handler h = new Handler(Looper.getMainLooper());
            h.postDelayed(new Runnable() {
                @Override public void run() {
                    DownloadManager.Query q = new DownloadManager.Query().setFilterById(id);
                    Cursor c = null;
                    try { c = dm.query(q); } catch (Exception ignored) {}
                    if (c != null) {
                        if (c.moveToFirst()) {
                            int status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                                c.close();
                                install(act, dm.getUriForDownloadedFile(id));
                                return;
                            }
                            if (status == DownloadManager.STATUS_FAILED) {
                                c.close();
                                if (primarySource) {
                                    toast(act, "Releases 下载失败，改用镜像重试…");
                                    downloadAndInstall(act, apkName, false);
                                } else {
                                    toast(act, "下载失败，请检查网络后重试");
                                }
                                return;
                            }
                        }
                        c.close();
                    }
                    h.postDelayed(this, 1000);
                }
            }, 1200);
        } catch (Exception e) {
            if (primarySource) downloadAndInstall(act, apkName, false);
            else toast(act, "无法启动下载：" + e.getClass().getSimpleName());
        }
    }

    private static void install(Activity act, Uri apkUri) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(apkUri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Exception e) {
            toast(act, "请到「下载」目录手动安装 RMTT-debug.apk");
        }
    }

    private static void toast(Activity act, String s) {
        Toast.makeText(act, s, Toast.LENGTH_LONG).show();
    }
}
