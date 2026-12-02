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
    public static final int VERSION_CODE = 36;
    public static final String VERSION_NAME = "1.35";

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
        final AlertDialog checking;
        if (silent) {
            checking=null;
        } else {
            android.widget.LinearLayout row=new android.widget.LinearLayout(act);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            float d=act.getResources().getDisplayMetrics().density;
            int pad=(int)(18*d);
            row.setPadding(pad,pad,pad,pad);
            android.widget.ProgressBar spinner=new android.widget.ProgressBar(act);
            row.addView(spinner,new android.widget.LinearLayout.LayoutParams(pad*2,pad*2));
            android.widget.TextView label=new android.widget.TextView(act);
            label.setText("正在读取版本资料…"); label.setPadding(pad,0,0,0);
            row.addView(label);
            checking=new AlertDialog.Builder(act).setTitle("检查更新").setView(row)
                .setNegativeButton("取消",null).create();
            showStatus(act,checking);
        }
        new Thread(() -> {
            String json=null;
            for(String base:new String[]{RAW_GITHUB,RELEASE_LATEST,RAW_CDN}) {
                json=httpGet(base+"update.json",5000);
                if(json!=null)break;
            }
            final String result=json;
            main.post(() -> {
                if(act.isFinishing() || act.isDestroyed() || (checking!=null && !checking.isShowing()))return;
                if(checking!=null)checking.dismiss();
                try {
                    if(result==null)throw new IllegalStateException("offline");
                    JSONObject meta=new JSONObject(result);
                    int code=meta.optInt("versionCode",0);
                    String name=meta.optString("versionName","?");
                    String notes=meta.optString("notes","").replace("\\n","\n");
                    if(code<=0)throw new IllegalStateException("invalid");
                    boolean newer=code>VERSION_CODE;
                    if(newer) {
                        final String filename=meta.optString("apk","RMTT-debug.apk");
                        if(!filename.matches("[A-Za-z0-9._-]+\\.apk"))throw new IllegalStateException("invalid asset");
                        showStatus(act,new AlertDialog.Builder(act).setTitle("发现新版本 v"+name)
                            .setMessage("当前 v"+VERSION_NAME+"  →  v"+name+"\n\n"+notes)
                            .setPositiveButton("下载更新",(d,w) -> downloadAndInstall(act,filename,true))
                            .setNegativeButton("取消",null).create());
                    } else if(!silent) {
                        showStatus(act,new AlertDialog.Builder(act).setTitle("已是最新版本")
                            .setMessage("当前版本 v"+VERSION_NAME).setPositiveButton("确定",null).create());
                    }
                    if(extra!=null)extra.on(newer,code,name,notes);
                } catch(Exception e) {
                    if(!silent)showStatus(act,new AlertDialog.Builder(act).setTitle("更新失败")
                        .setMessage("未能读取有效版本资料。现有版本不会被更改。")
                        .setNegativeButton("关闭",null)
                        .setPositiveButton("重试",(d,w) -> check(act,false,extra)).create());
                }
            });
        },"update-check").start();
    }

    private static void showStatus(Activity act, AlertDialog dialog) {
        if(act.isFinishing() || act.isDestroyed())return;
        dialog.show();
        if(dialog.getWindow()!=null) {
            android.graphics.drawable.GradientDrawable plate=new android.graphics.drawable.GradientDrawable();
            float dp=act.getResources().getDisplayMetrics().density;
            plate.setColor(0xff192733);plate.setCornerRadius(dp*9);plate.setStroke((int)dp,0xff3d5966);
            dialog.getWindow().setBackgroundDrawable(plate);
            dialog.getWindow().setLayout(Math.min((int)(500*dp),act.getResources().getDisplayMetrics().widthPixels-(int)(36*dp)),-2);
        }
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
                                final Uri file=dm.getUriForDownloadedFile(id);
                                if(file==null){toast(act,"找不到已下载的安装包");return;}
                                showStatus(act,new AlertDialog.Builder(act).setTitle("安装更新")
                                   .setMessage("下载完成。继续后由 Android 安装程序检查包名、签名和版本。")
                                   .setNegativeButton("取消",null)
                                   .setPositiveButton("继续安装",(dialog,which) -> install(act,file)).create());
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
