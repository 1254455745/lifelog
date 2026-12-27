package com.zhenan.lifelogphone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;

/**
 * 手机端常驻前台服务：
 *  - 启动 LocalServer（0.0.0.0:8787），接收手表上传、提供控制台页面；
 *  - 定时向 Mac 报到自己的局域网地址，Mac 再通过 /api/watch 的 peers 告诉手表。
 */
public class PhoneServerService extends Service {

    public static final String TAG = "LifeLogPhone";
    public static final int PORT = 8787;
    public static final String MAC = Updater.MAC;
    public static final String EXTRA_FG = "fg";
    public static final String ACTION_STOP = "com.zhenan.lifelogphone.STOP_BG";
    private static final String CHANNEL = "lifelog_phone";
    private static final String CHANNEL_BG = "lifelog_phone_bg";
    private static final int NOTIF_ID = 2001;
    private static final int NOTIF_BG_ID = 2002;

    private static volatile boolean running = false;
    public static volatile String lastIp = "";
    private LocalServer server;
    private static volatile BtReceiver btReceiver;
    private static volatile boolean foreground;
    public static boolean backgroundActive() { return foreground; }
    static boolean connectWatch(String address) {
        BtReceiver receiver = btReceiver;
        return receiver != null && receiver.connectWatch(address);
    }
    static void retryBluetooth() {
        BtReceiver receiver = btReceiver;
        if (receiver != null) receiver.retry();
    }
    private PhoneLoc phoneLoc;
    private Thread announcer;
    private volatile boolean announceRun = false;
    private volatile String lastAnnounce = "未连接 Mac";

    public static boolean isRunning() { return running; }

    @Override public void onCreate() {
        super.onCreate();
        running = true;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        boolean bg = pref("bg_receiver"), locAll = pref("loc_all");
        if (ACTION_STOP.equals(action)) {
            // 通知栏上的「关闭」：后台接收和全天位置记录一起停（两者共用这一条常驻通知）
            getSharedPreferences("lifelog", MODE_PRIVATE).edit()
                    .putBoolean("bg_receiver", false).putBoolean("loc_all", false).apply();
            bg = false; locAll = false;
        }
        if (intent == null && !bg && !locAll) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // 默认不显示通知；用户开启「后台接收」或「全天记录位置」才以前台服务常驻
        boolean wantFg = (intent != null && intent.getBooleanExtra(EXTRA_FG, false)) || locAll || (intent == null && bg);
        if (wantFg) startFg(); else stopFg();
        if (ACTION_STOP.equals(action) && !wantFg && !MainActivity.showing) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // 服务由前台 Activity 启动；开启后台接收/全天位置后锁屏或切到后台也会继续存活
        startServer();
        if (phoneLoc != null) { phoneLoc.setAllDay(locAll); phoneLoc.start(); }   // 权限刚授予/开关变化时补启动
        startAnnouncer();
        // 打开 App 时顺手从 Mac 补传缺失的录音（不在家/没开 Wi-Fi 时失败即忽略）
        new Thread(() -> {
            try {
                if (server != null) {
                    int n = server.backfillFromMac();
                    if (n > 0) Log.i(TAG, "backfill from mac: " + n + " segments");
                    server.pullInbox();
                    server.syncLocIfDirty();
                }
            } catch (Exception ignored) { }
        }, "lifelog-backfill").start();
        return foreground ? START_STICKY : START_NOT_STICKY;
    }

    private boolean pref(String key) {
        return getSharedPreferences("lifelog", MODE_PRIVATE).getBoolean(key, false);
    }

    private void startFg() {
        try {
            boolean bg = pref("bg_receiver"), locAll = pref("loc_all");
            String title = locAll ? (bg ? "行程记录 · 后台运行中" : "行程记录 · 正在记录位置")
                    : "行程记录 · 后台接收中";
            String text = locAll
                    ? (bg ? "锁屏时继续记录位置并接收手表数据，点开查看" : "全天记录位置（锁屏也继续），点开查看")
                    : "锁屏时继续通过蓝牙 / 热点接收手表数据，点开查看";
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_BG, "后台接收", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            Intent open = new Intent(this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Intent stop = new Intent(this, PhoneServerService.class).setAction(ACTION_STOP);
            PendingIntent spi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(this, CHANNEL_BG)
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .addAction(0, "关闭", spi)
                    .build();
            if (Build.VERSION.SDK_INT >= 34) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE | ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                if (locAll) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
                try {
                    startForeground(NOTIF_BG_ID, n, type);
                } catch (Exception e) {
                    Log.w(TAG, "connectedDevice FGS denied, fallback: " + e);
                    try {
                        int t2 = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                        if (locAll) t2 |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
                        startForeground(NOTIF_BG_ID, n, t2);
                    } catch (Exception e2) {
                        Log.w(TAG, "location FGS denied, fallback specialUse: " + e2);
                        startForeground(NOTIF_BG_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    }
                }
            } else {
                startForeground(NOTIF_BG_ID, n);
            }
            foreground = true;
        } catch (Exception e) {
            foreground = false;
            getSharedPreferences("lifelog", MODE_PRIVATE).edit().putBoolean("bg_receiver", false).apply();
            Log.w(TAG, "startForeground failed", e);
        }
    }

    private void stopFg() {
        foreground = false;
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Exception ignored) { }
    }

    private void startServer() {
        if (server != null) return;
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = getAssets().open("ui.html")) {
                byte[] buf = new byte[8192];
                int r;
                while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            }
            File dataDir = getExternalFilesDir(null);
            if (dataDir == null) dataDir = getFilesDir();
            File apk = new File(getApplicationInfo().sourceDir);
            LocalServer s = new LocalServer(dataDir, bo.toByteArray(), apk, PORT);
            s.setLog(msg -> Log.i(TAG, msg));
            final Updater updater = new Updater(this);
            s.setUpdateHandler(new LocalServer.UpdateHandler() {
                @Override public JSONObject checkUpdate() { return updater.check(); }
                @Override public JSONObject installUpdate() { return updater.install(); }
            });
            s.start();
            server = s;
            // 蓝牙接收与 HTTP 服务同时在线：手表贴身时走蓝牙，家里 Wi‑Fi 时仍走局域网
            btReceiver = new BtReceiver(this, s);
            btReceiver.start();
            phoneLoc = new PhoneLoc(this, s);
            phoneLoc.setAllDay(pref("loc_all"));
            phoneLoc.start();
            Log.i(TAG, "local server started on " + PORT + " dataDir=" + dataDir);
        } catch (Exception e) {
            Log.e(TAG, "local server start failed", e);
        }
    }

    private void startAnnouncer() {
        if (announceRun) return;
        announceRun = true;
        announcer = new Thread(() -> {
            while (announceRun) {
                boolean ok = false;
                try {
                    ok = announceOnce();
                    if (server != null) {
                        int n = server.pullInbox();     // 电脑网页上单独点「传到手机」的录音
                        if (n > 0) ok = announceOnce() || ok;
                        if (ok) server.syncLocIfDirty(); // 把手机补记/蓝牙收到的定位点传给 Mac
                        if (ok && server.needPushToMac) {   // 蓝牙收到的录音，连上 Mac 后自动补传
                            try {
                                server.pushToMac();
                                if (server.lastPushFailed == 0) server.needPushToMac = false;
                            } catch (Exception ignored) { }
                        }
                    }
                } catch (Exception e) { Log.w(TAG, "announce " + e); }
                long sleepMs = ok ? 5_000L : 4_000L;
                try { Thread.sleep(sleepMs); } catch (InterruptedException e) { break; }
            }
        }, "lifelog-announce");
        announcer.setDaemon(true);
        announcer.start();
    }

    private File dataDir() {
        File d = getExternalFilesDir(null);
        return d != null ? d : getFilesDir();
    }

    private boolean announceOnce() {
        String ip = wifiIp();
        if (ip == null || ip.isEmpty()) return false;
        lastIp = ip;
        HttpURLConnection c = null;
        try {
            URL u = new URL(MAC + "/api/phone/announce");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(1000);
            c.setReadTimeout(1500);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            JSONObject bodyObj = new JSONObject().put("ip", ip).put("port", PORT);
            // 把本机已有的录音名单一起报给 Mac，Mac 页面就能标注每段“电脑/手机是否都存过”
            try {
                File audioDir = new File(dataDir(), "audio");
                File[] fs = audioDir.listFiles();
                org.json.JSONArray names = new org.json.JSONArray();
                if (fs != null) {
                    java.util.Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
                    for (File f : fs) {
                        String nm = f.getName();
                        if (nm.endsWith(".m4a") && !nm.endsWith(".part") && names.length() < 2000) names.put(nm);
                    }
                }
                bodyObj.put("audio", names);
            } catch (Exception ignored) { }
            byte[] body = bodyObj.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) { os.write(body); }
            boolean ok = c.getResponseCode() == 200;
            String st = ok ? ("已报到 " + new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(new java.util.Date())) : "报到失败";
            if (!st.equals(lastAnnounce)) { lastAnnounce = st; Log.i(TAG, "announce " + ip + " -> " + st); }
            return ok;
        } catch (Exception e) {
            lastAnnounce = "未连接 Mac";
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 当前局域网 IPv4（优先 wlan；开热点时优先 ap 网卡）。 */
    public static String wifiIp() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String nm = ni.getName();
                for (Enumeration<InetAddress> ea = ni.getInetAddresses(); ea.hasMoreElements(); ) {
                    InetAddress a = ea.nextElement();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        String ip = a.getHostAddress();
                        if (nm != null && nm.startsWith("ap")) return ip;      // 热点模式优先
                        if (nm != null && (nm.startsWith("wlan") || nm.startsWith("swlan") || nm.startsWith("wifi"))) return ip;
                        if (fallback == null) fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    @Override public void onDestroy() {
        running = false;
        stopFg();
        announceRun = false;
        if (announcer != null) announcer.interrupt();
        if (btReceiver != null) { btReceiver.stop(); btReceiver = null; }
        if (phoneLoc != null) { phoneLoc.stop(); phoneLoc = null; }
        if (server != null) { server.stop(); server = null; }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
