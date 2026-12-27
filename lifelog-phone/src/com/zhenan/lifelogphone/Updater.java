package com.zhenan.lifelogphone;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 手机端自更新：从家里的 Mac（server.py）检查版本并下载新 APK，再交给系统安装器确认安装。
 *  - check():   GET Mac /api/phone/version 比较版本，有新版本就自动下载到缓存
 *  - install(): 用 PackageInstaller 发起安装（系统会弹一次确认框，点「安装」即可）
 */
public class Updater {

    public static final String MAC = "http://192.168.31.161:8787";
    public static final String ACTION_INSTALL_RESULT = "com.zhenan.lifelogphone.INSTALL_RESULT";
    private static final String PREFS = "lifelog_updater";

    private final Context ctx;

    public Updater(Context c) { this.ctx = c.getApplicationContext(); }

    private int currentCode() {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) { return 0; }
    }

    private String currentName() {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Exception e) { return ""; }
    }

    private File apkFile() {
        File dir = new File(ctx.getCacheDir(), "update");
        dir.mkdirs();
        return new File(dir, "LifelogPhone.apk");
    }

    /** 是否已允许本应用安装更新（Android 8+ 的「安装未知应用」开关）。 */
    public boolean canInstall() {
        try {
            return Build.VERSION.SDK_INT < 26 || ctx.getPackageManager().canRequestPackageInstalls();
        } catch (Exception e) { return false; }
    }

    private static String getText(String url, int connectMs, int readMs, int[] codeOut) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            int code = c.getResponseCode();
            if (codeOut != null) codeOut[0] = code;
            if (code != 200) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192]; int r;
                while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            }
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 检查更新；有新版本会自动下载好，返回 {ok,current,currentName,latest,latestName,ready,size}。 */
    public JSONObject check() {
        JSONObject res = new JSONObject();
        int cur = currentCode();
        try {
            res.put("ok", true);
            res.put("current", cur);
            res.put("currentName", currentName());
            res.put("canInstall", canInstall());
        } catch (Exception ignored) { }
        String txt;
        try {
            txt = getText(MAC + "/api/phone/version", 2500, 4000, null);
        } catch (Exception e) {
            try { res.put("ok", false); res.put("err", "不在家（连不上 Mac），无法检查更新"); } catch (Exception ignored) { }
            return res;
        }
        try {
            if (txt == null) { res.put("ok", false); res.put("err", "Mac 返回异常"); return res; }
            JSONObject v = new JSONObject(txt);
            int latest = v.optInt("versionCode", 0);
            String latestName = v.optString("versionName", "");
            int size = v.optInt("size", 0);
            res.put("latest", latest);
            res.put("latestName", latestName);
            res.put("size", size);
            if (latest <= cur) { res.put("ready", false); return res; }

            File apk = apkFile();
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean cached = apk.isFile() && apk.length() > 1024 && apk.length() == size
                    && sp.getInt("code", 0) == latest;
            if (!cached) {
                File tmp = new File(apk.getParentFile(), "dl.tmp");
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(MAC + "/phone.apk").openConnection();
                    c.setConnectTimeout(3000);
                    c.setReadTimeout(20000);
                    if (c.getResponseCode() != 200) throw new Exception("下载失败");
                    try (InputStream in = c.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[16384]; int r;
                        while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
                        fos.flush();
                        try { fos.getFD().sync(); } catch (Exception ignored) { }
                    }
                } finally {
                    if (c != null) c.disconnect();
                }
                if (tmp.length() <= 1024) { tmp.delete(); throw new Exception("下载的更新包不完整"); }
                if (apk.exists()) apk.delete();
                if (!tmp.renameTo(apk)) { tmp.delete(); throw new Exception("保存更新包失败"); }
                sp.edit().putInt("code", latest).putInt("size", (int) apk.length()).apply();
            }
            res.put("ready", true);
            return res;
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("err", "检查更新失败：" + e.getMessage());
                res.put("ready", false);
            } catch (Exception ignored) { }
            return res;
        }
    }

    /** 发起安装：首次会跳到「允许安装未知应用」设置页；之后由系统弹窗确认安装。 */
    public JSONObject install() {
        JSONObject res = new JSONObject();
        try {
            File apk = apkFile();
            if (!apk.isFile() || apk.length() < 1024) {
                res.put("ok", false); res.put("err", "更新包还没下载好，请稍后再试");
                return res;
            }
            if (Build.VERSION.SDK_INT >= 26 && !canInstall()) {
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                res.put("ok", false);
                res.put("needPermission", true);
                res.put("err", "请打开「允许来自此来源的应用」，返回行程记录后再点一次「更新」");
                return res;
            }
            // 首选：通过本应用的 ContentProvider 把安装包交给系统安装器（兼容性最好）
            try {
                Uri uri = new Uri.Builder().scheme("content").authority("com.zhenan.lifelogphone.apk").appendPath("update.apk").build();
                Intent view = new Intent(Intent.ACTION_VIEW);
                view.setDataAndType(uri, "application/vnd.android.package-archive");
                view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                ctx.startActivity(view);
                res.put("ok", true);
                res.put("started", true);
                return res;
            } catch (Exception first) {
                // 继续尝试 PackageInstaller
            }
            PackageInstaller pi = ctx.getSystemService(PackageInstaller.class);
            if (pi == null) {
                try { pi = (PackageInstaller) ctx.getSystemService("package_installer"); } catch (Exception ignored) { }
            }
            if (pi == null) { res.put("ok", false); res.put("err", "系统不支持应用内安装，请用浏览器打开 Mac 页面下载安装"); return res; }
            PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            p.setSize(apk.length());
            try {
                p.setAppPackageName(ctx.getPackageName());
                p.setAppLabel("行程记录");
            } catch (Exception ignored) { }
            int id = pi.createSession(p);
            try (PackageInstaller.Session s = pi.openSession(id)) {
                long size = apk.length();
                OutputStream out = s.openWrite("base.apk", 0, size);
                try (InputStream in = new FileInputStream(apk)) {
                    byte[] buf = new byte[16384]; int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                    out.flush();
                }
                s.fsync(out);
                out.close();
                s.close();
                Intent cb = new Intent(ACTION_INSTALL_RESULT).setPackage(ctx.getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent pend = PendingIntent.getBroadcast(ctx, id, cb, flags);
                s.commit(pend.getIntentSender());
            }
            res.put("ok", true);
            res.put("started", true);
            return res;
        } catch (Exception e) {
            try { res.put("ok", false); res.put("err", "启动安装失败：" + e.getMessage()); } catch (Exception ignored) { }
            return res;
        }
    }
}
