package com.zhenan.lifelog;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.MediaRecorder;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.RouteInfo;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 行程记录服务：
 *  - 前台服务，状态机：待命(IDLE) / 录音中(RECORDING)
 *  - 录音：15 分钟一段 AAC，后台持续
 *  - 定位：GPS + 网络/融合定位，移动/定时打点
 *  - 同步：局域网 PUT 到 Mac / 手机；连上 Wi-Fi 时立刻检查一次，平时每 3 小时兜底检查
 *  - 远程控制：每 2~2.5 秒向接收端轮询手机下发的指令（start / stop / sync）
 */
public class RecService extends Service {

    public static final String TAG = "LifeLog";
    public static final String ACTION_START = "com.zhenan.lifelog.START";        // 开始记录（服务没起来会顺手起来）
    public static final String ACTION_STOP_REC = "com.zhenan.lifelog.STOP_REC";  // 停止录音，进入待命
    public static final String ACTION_SHUTDOWN = "com.zhenan.lifelog.SHUTDOWN";  // 退出待命，彻底停止服务
    public static final String ACTION_SYNC = "com.zhenan.lifelog.SYNC";
    public static final String ACTION_BOOT = "com.zhenan.lifelog.BOOT";            // 开机自动回到待命
    public static final String ACTION_PROMOTE = "com.zhenan.lifelog.PROMOTE";       // 打开 App 时把降级待命升级为完整前台服务
    public static final String SERVER = BuildTarget.MAC;              // Mac 端（固定兜底）
    public static final String PREFS = "lifelog";
    public static final long SEGMENT_MS = 15 * 60 * 1000L;              // 15 分钟一段
    public static final long SEGMENT_BYTES = 3_600_000L;              // 15 分钟 @ 32kbps ≈ 3.6MB（无缝切段阈值）

    public static final int STATE_OFF = 0;
    public static final int STATE_IDLE = 1;
    public static final int STATE_REC = 2;

    public static volatile int state = STATE_OFF;
    public static volatile long recStartedAt = 0;
    public static volatile int segments = 0;
    public static volatile int points = 0;
    public static volatile String lastSync = "尚未同步";
    public static volatile String lastError = "";
    public static volatile long lastPointAt = 0;
    public static volatile double lastLat = 0, lastLon = 0, lastAcc = 0;
    public static volatile boolean reachable = false;
    public static volatile int todaySegs = 0;        // 今天已保存到接收端的段数（待命时显示）
    public static volatile String locStatus = "";    // 定位不可用时的原因（位置页显示）
    private static volatile String recorderIssue = "";
    private volatile int receivedToday;
    private volatile String countDay = "";
    private final Runnable recount = this::refreshFileCounts;
    private void reportRecordingIssue(String message) {
        recorderIssue = message;
        lastError = message;
    }
    // 传输结果不能掩盖麦克风或保存失败的提示。
    private void reportSyncIssue(String message) {
        lastError = recorderIssue.isEmpty() ? message : recorderIssue;
    }
    private static String syncTime() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL = "lifelog";
    private static final long POLL_REC_MS = 2500L;
    private static final long POLL_IDLE_MS = 2000L;
    private static final long SYNC_INTERVAL_MS = 3 * 3600 * 1000L;   // 定时兜底同步：3 小时一次；连上 Wi-Fi 时另会立刻检查一次

    private HandlerThread ht;
    private Handler worker;
    private Handler main;
    private MediaRecorder recorder;
    private volatile File currentFile;
    private File audioDir, locDir, locFile, remoteLocFile;
    private long lastRemotePull = 0;
    private boolean remotePulling = false;
    private PowerManager.WakeLock wakeLock;
    private LocationManager lm;
    private String lastLatLon = "";
    private long lastFixAt = 0;
    private int battery = -1;
    private final Object syncLock = new Object();
    private boolean syncBusy = false, syncPending = false, syncPendingManual = false;
    private ExecutorService syncExec;
    private ScheduledExecutorService pollExec;
    private long lastPollAt = 0;
    private boolean fgLite = false;      // true = 仅以 specialUse 类型待命（开机后台拉起时）
    private boolean seamless = false;    // true = setNextOutputFile 无缝切段
    private long segBaseTime = 0;
    private long rotatedAt = 0;
    private volatile File pendingNextFile = null;
    private volatile boolean macOk = false;        // 家里 Mac 是否可达（决定何时清理手表本地音频）
    private volatile boolean lastWifiOn = false;   // 上一次轮询时是否在 Wi-Fi 上（用于“刚连上 Wi-Fi 就检查一次”）
    private volatile String discoverTarget = null; // 当前网络里自动发现的接收端（热点网关上的手机）
    private long lastGwProbe = 0, lastGwOk = 0;
    private final List<String> targets = new ArrayList<>();          // 接收端列表：Mac + 手机
    private final Map<String, Long> cmdIds = new HashMap<>();        // 每个接收端各自的指令游标
    private final Map<String, Long> downUntil = new HashMap<>();     // 连不上的接收端冷却到何时，避免每次白等超时

    private static final String BT_TAG = "bt";
    private volatile boolean btConnected = false;
    private volatile boolean networkConnected = false;
    private volatile WatchBluetooth bluetooth;
    private final java.util.LinkedHashSet<String> handledPhoneCommands = new java.util.LinkedHashSet<>();

    private final LocationListener locListener = new LocationListener() {
        @Override public void onLocationChanged(Location l) { logLocation(l, l.getProvider()); }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
    };

    private final Runnable rotateTask = new Runnable() {
        @Override public void run() {
            if (state != STATE_REC) return;
            worker.post(() -> {
                if (state == STATE_REC) {
                    stopRecorder();
                    startRecorder();
                    doSync(false);
                }
            });
        }
    };

    private final Runnable syncTask = new Runnable() {
        @Override public void run() {
            if (state == STATE_OFF) return;
            main.postDelayed(this, SYNC_INTERVAL_MS);
            doSync(false);       // 交给独立同步线程，录音/停止/切段永远不排队
        }
    };

    private final Runnable hbTask = new Runnable() {
        @Override public void run() {
            if (state == STATE_OFF) return;
            main.postDelayed(this, 5 * 60 * 1000L);
            worker.post(() -> {
                if (state == STATE_REC) heartbeat();
                if (!dayPrefix().equals(countDay)) refreshFileCounts();
            });
        }
    };

    /** 网络轮询独立线程：上一次轮询结束才排下一次，避免慢请求堆积把控制指令堵死。 */
    private void startPollLoop(long delayMs) {
        if (pollExec == null || pollExec.isShutdown()) return;
        try {
            pollExec.schedule(this::pollLoopOnce, delayMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) { }
    }

    private void pollLoopOnce() {
        if (state == STATE_OFF) return;
        try { pollOnce(); } catch (Throwable t) { Log.w(TAG, "poll " + t); }
        if (state == STATE_OFF) return;
        startPollLoop(state == STATE_REC ? POLL_REC_MS : POLL_IDLE_MS);
    }

    /** 立即插一次状态上报（不阻塞调用线程）。 */
    private void pollNow() {
        WatchBluetooth link = bluetooth;
        if (link != null && btConnected) link.request(false);
        if (pollExec == null || pollExec.isShutdown()) return;
        try {
            pollExec.execute(() -> {
                if (state == STATE_OFF) return;
                try { pollOnce(); } catch (Throwable t) { Log.w(TAG, "pollNow " + t); }
            });
        } catch (Exception ignored) { }
    }

    private final Runnable cleanupTask = new Runnable() {
        @Override public void run() {
            if (state == STATE_OFF) return;
            main.postDelayed(this, 30 * 60 * 1000L);
            worker.post(() -> cleanupAudio());
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        main = new Handler(Looper.getMainLooper());
        ht = new HandlerThread("lifelog");
        ht.start();
        worker = new Handler(ht.getLooper());
        syncExec = Executors.newSingleThreadExecutor();
        pollExec = Executors.newSingleThreadScheduledExecutor();
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        File base = getExternalFilesDir(null);
        audioDir = new File(base, "audio");
        locDir = new File(base, "loc");
        audioDir.mkdirs();
        locDir.mkdirs();
        locFile = new File(locDir, "loc.jsonl");
        remoteLocFile = new File(locDir, "remote.json");     // 从 Mac 拉回的合并定位点（含手机补充）
        addTarget(SERVER);
        loadPeers();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_SHUTDOWN.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // 任何动作（含开机 ACTION_BOOT）在未启动时都先进入待命
        if (state == STATE_OFF) {
            enterIdle();
            cmdIds.clear();
            main.postDelayed(syncTask, 15 * 1000L);
            main.postDelayed(hbTask, 5 * 60 * 1000L);
            startPollLoop(500L);
            main.postDelayed(cleanupTask, 2 * 60 * 1000L);
        }
        if (ACTION_START.equals(action)) {
            worker.post(() -> { if (state == STATE_IDLE) startRecording(); });
        } else if (ACTION_STOP_REC.equals(action)) {
            worker.post(() -> { if (state == STATE_REC) stopRecording(); });
        } else if (ACTION_SYNC.equals(action)) {
            worker.post(() -> doSync(true));
        } else if (ACTION_BOOT.equals(action) || ACTION_PROMOTE.equals(action)) {
            if (bluetooth != null) bluetooth.request(false);
            main.post(this::ensureMicForeground);   // 应用在前台时把 specialUse 待命升级为 mic|loc
            if (!dayPrefix().equals(countDay)) worker.post(recount);
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        state = STATE_OFF;
        reachable = false;
        WatchBluetooth old = bluetooth;
        bluetooth = null;
        if (old != null) old.stop();
        btConnected = networkConnected = false;
        try { if (syncExec != null) syncExec.shutdownNow(); } catch (Exception ignored) { }
        try { if (pollExec != null) pollExec.shutdownNow(); } catch (Exception ignored) { }
        main.removeCallbacksAndMessages(null);
        try { stopLocation(); } catch (Exception ignored) { }
        if (worker != null) {
            worker.post(() -> {
                stopRecorder();
                writeEvent("shutdown");
                releaseLock();
                stopForeground(true);
                if (ht != null) ht.quitSafely();
            });
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ---------- 状态切换 ----------

    private void enterIdle() {
        state = STATE_IDLE;
        recStartedAt = 0;
        segments = 0;
        points = todaySegs = 0;
        lastSync = "尚未同步";
        recorderIssue = "";
        lastError = "";
        writeEvent("idle");
        startForegroundNow();
        releaseLock();
        updateNotification();
        if (!fgLite) worker.post(this::startLocation);   // 待命时也低频记录位置（全天轨迹）
        startBtLoop();                                   // 手机在蓝牙范围内时走蓝牙直连，不依赖 Wi‑Fi
        worker.post(recount);
    }

    private void startRecording() {
        if (state == STATE_REC) return;
        if (state == STATE_OFF) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            reportRecordingIssue("请在手表上允许麦克风权限");
            updateNotification();
            pollNow();
            return;
        }
        if (!ensureMicForeground()) {
            reportRecordingIssue("请打开手表应用并检查定位权限");
            updateNotification();
            pollNow();
            return;
        }
        acquireLock();
        if (!startRecorder()) return;
        startLocation();
        writeEvent("rec_start");
        updateNotification();
        pollNow();     // 立刻上报状态，让手机/电脑页面马上看到“录音中”
    }

    private void stopRecording() {
        if (state != STATE_REC) return;
        main.removeCallbacks(rotateTask);
        stopRecorder();
        writeEvent("rec_stop");
        state = STATE_IDLE;
        recStartedAt = 0;
        points = countTodayPoints();
        releaseLock();
        updateNotification();
        startLocation();             // 停止录音后切回待命低频定位，不再关闭定位
        pollNow();     // 先立刻上报“待命”，页面不必等同步结束
        doSync(false);
    }

    private void acquireLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lifelog:rec");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception e) { Log.w(TAG, "wakelock " + e); }
    }

    private void releaseLock() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
    }

    private void startForegroundNow() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "行程记录", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                fgLite = false;
            } catch (Exception e) {
                // 后台（开机广播）拉起时系统不允许带麦克风/定位类型：先以 specialUse 类型待命，等能录音时再升级
                Log.w(TAG, "startForeground mic|loc denied: " + e);
                try {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    fgLite = true;
                    Log.i(TAG, "startForeground specialUse (standby-lite) ok");
                } catch (Exception e2) {
                    Log.e(TAG, "startForeground specialUse failed", e2);
                    stopSelf();
                }
            }
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    /** 从 specialUse 待命升级为可录音/定位的前台服务；后台被拒时返回 false。 */
    private boolean ensureMicForeground() {
        if (!fgLite) return true;
        try {
            startForeground(NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            fgLite = false;
            Log.i(TAG, "promoted to mic|loc foreground");
            worker.post(this::startLocation);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "promote mic|loc denied: " + e);
            return false;
        }
    }

    private Notification buildNotification() {
        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String title = state == STATE_REC ? "行程记录中" : "行程记录 · 待机中";
        String text = state == STATE_REC
                ? "已录 " + (segments + 1) + " 段 · 位置 " + points + " 点"
                : "点开应用开始，或用手机远程开启";
        PendingIntent stopPi = PendingIntent.getService(this, 1,
                new Intent(this, RecService.class).setAction(ACTION_SHUTDOWN), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi)
                .addAction(0, "查看详情", pi)
                .addAction(0, "关闭服务", stopPi)
                .build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Exception ignored) { }
    }

    // ---------- 录音 ----------

    private File newSegFile(long t) {
        SimpleDateFormat nf = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        File f = new File(audioDir, "rec_" + nf.format(new Date(t)) + ".m4a");
        int guard = 0;
        while (f.exists() && guard++ < 120) { t += 1000L; f = new File(audioDir, "rec_" + nf.format(new Date(t)) + ".m4a"); }
        if (f.exists()) throw new IllegalStateException("没有可用的录音文件名");
        return f;
    }

    private boolean startRecorder() {
        if (state == STATE_OFF) return false;
        MediaRecorder candidate = null;
        try {
            segBaseTime = System.currentTimeMillis();
            rotatedAt = 0;
            File first = newSegFile(segBaseTime);
            currentFile = first;
            MediaRecorder r = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            candidate = r;
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioSamplingRate(16000);
            r.setAudioChannels(1);
            r.setAudioEncodingBitRate(32000);
            r.setOutputFile(first.getAbsolutePath());
            boolean seam = Build.VERSION.SDK_INT >= 26;
            if (seam) {
                try { r.setMaxFileSize(SEGMENT_BYTES); }
                catch (Exception e) { Log.w(TAG, "setMaxFileSize failed: " + e); seam = false; }
            }
            seamless = false;
            r.setOnInfoListener((mr, what, extra) -> {
                if (mr != recorder || state != STATE_REC) return;
                try {
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED) {
                        long nextStart = System.currentTimeMillis();
                        // 上一段此时已封装完成，下一段仍由 Android 持有，绝不移动打开的文件。
                        finalizeSegmentName();
                        segments++;
                        currentFile = pendingNextFile;
                        rotatedAt = nextStart;
                        worker.post(recount);
                        Log.i(TAG, "seamless rotated -> " + (currentFile == null ? "?" : currentFile.getName()) + " segs=" + segments);
                        try {
                            // 按实际切段时刻估算下一个分片名（文件名即该段开始时间）
                            pendingNextFile = newSegFile(nextStart + SEGMENT_MS);
                            mr.setNextOutputFile(pendingNextFile);
                        } catch (Exception e) {
                            Log.w(TAG, "setNextOutputFile next " + e);
                            pendingNextFile = null;
                        }
                        updateNotification();
                        doSync(false);
                    } else if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                        Log.w(TAG, "max filesize reached but no next file, restarting recorder");
                        worker.post(() -> { if (state == STATE_REC && mr == recorder) { stopRecorder(); startRecorder(); } });
                    }
                } catch (Exception e) { Log.w(TAG, "onInfo " + e); }
            });
            r.setOnErrorListener((mr, what, extra) -> worker.post(() -> {
                if (state == STATE_REC && mr == recorder) {
                    stopRecorder();
                    recordingFailed("录音中断，请检查麦克风和存储空间");
                }
            }));
            r.prepare();
            r.start();
            recorder = r;
            if (state == STATE_OFF) { stopRecorder(); releaseLock(); return false; }
            if (state != STATE_REC) {
                recStartedAt = System.currentTimeMillis();
                points = segments = 0;
                state = STATE_REC;
            }
            recorderIssue = "";
            lastError = "";
            if (seam) {
                // 这台设备：setMaxFileSize 要在 start() 前设，setNextOutputFile 要在 start() 后设（底层 writer 那时才创建）
                try {
                    pendingNextFile = newSegFile(segBaseTime + SEGMENT_MS);
                    r.setNextOutputFile(pendingNextFile);
                    seamless = true;
                } catch (Exception e) {
                    Log.w(TAG, "seamless rotate unavailable: " + e, e);
                    pendingNextFile = null;
                    seamless = false;
                }
            }
            Log.i(TAG, "recorder started " + first.getName() + " seamless=" + seamless);
            if (!seamless) main.postDelayed(rotateTask, SEGMENT_MS);   // 兜底：不支持则定时 stop/start
        } catch (Exception e) {
            if (candidate != null) try { candidate.release(); } catch (Exception ignored) { }
            recorder = null;
            seamless = false;
            pendingNextFile = null;
            if (currentFile != null && currentFile.length() == 0) currentFile.delete();
            currentFile = null;
            Log.e(TAG, "startRecorder fail", e);
            writeEvent("rec_err:" + e.getClass().getSimpleName());
            recordingFailed("启动失败，请检查麦克风和存储空间");
            return false;
        }
        updateNotification();
        return true;
    }

    private void recordingFailed(String message) {
        main.removeCallbacks(rotateTask);
        releaseLock();
        if (state == STATE_OFF) return;
        state = STATE_IDLE;
        reportRecordingIssue(message);
        recStartedAt = 0;
        points = countTodayPoints();
        updateNotification();
        startLocation();
        pollNow();
    }

    private void stopRecorder() {
        if (recorder != null) {
            boolean stopped = false;
            try { recorder.stop(); stopped = true; }
            catch (Exception e) { Log.w(TAG, "stop " + e); }
            try { recorder.release(); } catch (Exception ignored) { }
            recorder = null;
            // 部分系统在正常封装 M4A 后仍返回停止错误，核对文件的音频时长再提示。
            boolean saved = currentFile != null && currentFile.length() >= 1024 && (stopped || playable(currentFile));
            if (saved) {
                finalizeSegmentName();
                segments++;
            }
            else reportRecordingIssue("最后一段未成功保存，请检查录音");
            Log.i(TAG, "recorder stopped, segments=" + segments);
        }
        // 预建的“下一分片”若还没轮到就被停止，会留下 0 字节空壳，顺手删掉
        if (pendingNextFile != null && pendingNextFile.exists() && pendingNextFile.length() == 0) pendingNextFile.delete();
        pendingNextFile = null;
        seamless = false;
        currentFile = null;
        main.removeCallbacks(rotateTask);
        if (state != STATE_OFF) worker.post(recount);
        updateNotification();
    }

    /**
     * setNextOutputFile 需提前指定路径，但按字节分段的实际边界不等于 15 分钟。
     * 只在本次新分片完成后，按 NEXT_OUTPUT_FILE_STARTED 的实际时刻确定最终文件名。
     * 仍用 rec_yyyyMMdd_HHmmss.m4a。不同名时只原地移动，冲突或失败保留原文件。
     */
    private void finalizeSegmentName() {
        File closed = currentFile;
        long started = rotatedAt;
        rotatedAt = 0;
        if (started <= 0 || closed == null || !closed.isFile() || closed.length() < 1024) return;
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(started));
        File dest = new File(audioDir, "rec_" + stamp + ".m4a");
        if (closed.equals(dest) || dest.exists() || isConfirmed(dest)) return;
        try {
            java.nio.file.Files.move(closed.toPath(), dest.toPath());
        } catch (Exception ex) {
            Log.w(TAG, "保留分片原文件名 " + ex.getClass().getSimpleName());
        }
    }

    private boolean playable(File file) {
        android.media.MediaMetadataRetriever reader = new android.media.MediaMetadataRetriever();
        try {
            reader.setDataSource(file.getAbsolutePath());
            return Long.parseLong(reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)) > 0
                    && "yes".equals(reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
        } catch (Exception e) { return false; }
        finally { try { reader.release(); } catch (Exception ignored) {} }
    }

    private static String dayPrefix() {
        return "rec_" + new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date()) + "_";
    }

    private void refreshFileCounts() {
        File[] files = audioDir.listFiles();
        if (files == null) return;
        String today = dayPrefix();
        int count = 0;
        for (File f : files) {
            if (!f.getName().endsWith(".m4a") || isWriting(f) || f.length() < 1024) continue;
            if (f.getName().startsWith(today)) count++;
        }
        // 离线也显示手表实际保存的分段，已同步的文件不重复累计。
        if (!today.equals(countDay)) {
            countDay = today;
            receivedToday = 0;
            if (state == STATE_IDLE) points = countTodayPoints();
        }
        todaySegs = Math.max(count, receivedToday);
    }

    // ---------- 定位 ----------

    private void startLocation() {
        try {
            if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                locStatus = "未授予定位权限：请在手表设置里允许「行程记录」使用位置";
                return;
            }
            try { lm.removeUpdates(locListener); } catch (Exception ignored) { }
            boolean rec = state == STATE_REC;
            int found = 0;
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                found++;
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, rec ? 30000L : 120000L, rec ? 20f : 50f, locListener, worker.getLooper());
            }
            try {
                if (lm.isProviderEnabled("fused")) {
                    found++;
                    lm.requestLocationUpdates("fused", rec ? 60000L : 120000L, rec ? 30f : 60f, locListener, worker.getLooper());
                }
            } catch (Exception ignored) { }
            try {
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    found++;
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, rec ? 60000L : 120000L, rec ? 30f : 60f, locListener, worker.getLooper());
                }
            } catch (Exception ignored) { }
            if (found == 0) {
                locStatus = "手表的定位服务未开启：请在手表设置里打开位置信息";
                return;
            }
            locStatus = "";
            Location last = null;
            for (String p : new String[]{LocationManager.GPS_PROVIDER, "fused", LocationManager.NETWORK_PROVIDER}) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l != null && (last == null || l.getTime() > last.getTime())) last = l;
                } catch (Exception ignored) { }
            }
            if (last != null && System.currentTimeMillis() - last.getTime() < 30 * 60 * 1000L) {
                logLocation(last, last.getProvider() + "-last");
            }
        } catch (Exception e) {
            if (recorderIssue.isEmpty()) lastError = "定位启动失败，请检查定位设置";
            locStatus = "定位启动失败：" + e.getClass().getSimpleName();
            Log.e(TAG, "startLocation fail", e);
        }
    }

    private int countTodayPoints() {
        try {
            if (locFile == null || !locFile.exists()) return 0;
            Calendar c = Calendar.getInstance();
            c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
            long dayStart = c.getTimeInMillis();
            int n = 0;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(locFile), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.length() < 20) continue;
                    try {
                        JSONObject o = new JSONObject(line);
                        String src = o.optString("src");
                        if ("hb".equals(src) || "ev".equals(src)) continue;
                        if (o.optLong("t") >= dayStart) n++;
                    } catch (Exception ignored) { }
                }
            }
            return n;
        } catch (Exception e) { return 0; }
    }

    private void stopLocation() {
        try { lm.removeUpdates(locListener); } catch (Exception ignored) { }
    }

    private void logLocation(Location l, String src) {
        try {
            JSONObject o = new JSONObject();
            long now = System.currentTimeMillis();
            if (now - lastPointAt < 15000 && l.getTime() == lastFixAt) return;
            o.put("t", now);
            o.put("fix_t", l.getTime());
            o.put("lat", Math.round(l.getLatitude() * 1e6) / 1e6);
            o.put("lon", Math.round(l.getLongitude() * 1e6) / 1e6);
            o.put("acc", Math.round(l.getAccuracy() * 10) / 10.0);
            o.put("prov", l.getProvider());
            o.put("src", src);
            if (l.hasSpeed()) o.put("spd", Math.round(l.getSpeed() * 10) / 10.0);
            o.put("bat", batteryLevel());
            appendLine(locFile, o.toString());
            points++;
            locStatus = "";
            lastLat = l.getLatitude(); lastLon = l.getLongitude(); lastAcc = l.getAccuracy();
            lastLatLon = o.optString("lat") + "," + o.optString("lon");
            lastFixAt = l.getTime();
            lastPointAt = now;
            updateNotification();
        } catch (Exception e) { Log.w(TAG, "logLocation " + e); }
    }

    private void heartbeat() {
        try {
            JSONObject o = new JSONObject();
            o.put("t", System.currentTimeMillis());
            o.put("src", "hb");
            o.put("bat", batteryLevel());
            o.put("last", lastLatLon);
            o.put("last_fix", lastFixAt);
            o.put("segments", segments);
            o.put("points", points);
            appendLine(locFile, o.toString());
        } catch (Exception ignored) { }
    }

    private void writeEvent(String ev) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", System.currentTimeMillis());
            o.put("src", "ev");
            o.put("ev", ev);
            o.put("bat", batteryLevel());
            appendLine(locFile, o.toString());
        } catch (Exception ignored) { }
    }

    private int batteryLevel() {
        try {
            Intent i = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) battery = i.getIntExtra(BatteryManager.EXTRA_LEVEL, battery);
        } catch (Exception ignored) { }
        return battery;
    }

    private void appendLine(File f, String line) {
        try (FileOutputStream fos = new FileOutputStream(f, true)) {
            fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try { fos.getFD().sync(); } catch (Exception ignored) { }
        } catch (Exception e) { Log.w(TAG, "append " + e); }
    }

    // ---------- 网络 / 同步（多接收端：Mac + 手机） ----------

    private boolean onWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception e) { return false; }
    }

    private List<String> targetSnapshot() {
        List<String> out;
        synchronized (targets) { out = new ArrayList<>(targets); }
        String d = discoverTarget;
        if (d != null) {                 // 连着手机热点时，优先走热点里的手机，别先等家里地址超时
            out.remove(d);
            out.add(0, d);
        }
        return out;
    }

    /** 当前 Wi-Fi 的默认网关 IPv4（热点时网关就是开热点的手机）。 */
    private String defaultGateway() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            if (n == null) return null;
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) return null;
            for (RouteInfo r : lp.getRoutes()) {
                if (!r.isDefaultRoute()) continue;
                InetAddress gw = r.getGateway();
                if (gw != null && gw instanceof java.net.Inet4Address) return gw.getHostAddress();
            }
        } catch (Exception ignored) { }
        return null;
    }

    private boolean probeReceiver(String base) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/status").openConnection();
            c.setConnectTimeout(700);
            c.setReadTimeout(900);
            if (c.getResponseCode() != 200) return false;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line; while ((line = br.readLine()) != null) sb.append(line);
            }
            return "lifelog".equals(new JSONObject(sb.toString()).optString("app"));
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 发现当前网络里的接收端：探测网关的 8787 端口（手机热点时网关即手机）。 */
    private void probeGateway(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastGwProbe < 1_500L) return;
        lastGwProbe = now;
        String gw = defaultGateway();
        if (gw == null) return;
        String url = "http://" + gw + ":8787";
        boolean ok = probeReceiver(url);
        if (ok) {
            lastGwOk = now;
            if (!url.equals(discoverTarget)) {
                discoverTarget = url;
                cmdIds.clear();     // 新接收端从头对齐指令
                Log.i(TAG, "discovered receiver at " + url);
                doSync(false);   // 发现热点上的手机后立刻传一次
            }
        } else if (url.equals(discoverTarget)) {
            discoverTarget = null;
            Log.i(TAG, "receiver lost at " + url);
        }
    }

    private void addTarget(String base) {
        if (base == null) return;
        base = base.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.startsWith("http://") || base.length() > 80) return;
        synchronized (targets) {
            if (!targets.contains(base)) targets.add(base);
        }
    }

    /** 用 Mac 下发的 peers 列表刷新接收端：永远是 Mac 打底，其余是手机端。 */
    private void applyPeers(JSONArray peers) {
        List<String> fresh = new ArrayList<>();
        fresh.add(SERVER);
        if (peers != null) {
            for (int i = 0; i < peers.length(); i++) {
                String u = peers.optString(i, "");
                while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
                if (u.startsWith("http://") && u.length() <= 80 && !fresh.contains(u)) fresh.add(u);
            }
        }
        boolean changed;
        synchronized (targets) {
            changed = !targets.equals(fresh);
            if (changed) { targets.clear(); targets.addAll(fresh); }
        }
        if (changed) {
            StringBuilder sb = new StringBuilder();
            synchronized (targets) {
                for (String t : targets) { if (sb.length() > 0) sb.append(','); sb.append(t); }
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("peers", sb.toString()).apply();
            Log.i(TAG, "targets => " + sb);
        }
    }

    private void loadPeers() {
        String saved = getSharedPreferences(PREFS, MODE_PRIVATE).getString("peers", "");
        if (saved == null || saved.isEmpty()) return;
        for (String s : saved.split(",")) addTarget(s);
    }

    private long lastCmdId(String base) {
        synchronized (cmdIds) {
            Long v = cmdIds.get(base);
            return v == null ? -1 : v;
        }
    }

    private void setLastCmdId(String base, long id) {
        synchronized (cmdIds) { cmdIds.put(base, id); }
    }

    private boolean targetDown(String base) {
        synchronized (downUntil) {
            Long t = downUntil.get(base);
            return t != null && System.currentTimeMillis() < t;
        }
    }
    private void markDown(String base) {
        // 短暂冷却只为了避免同一轮里反复白等超时；连上就立刻恢复（手机端 1.5 秒，Mac 8 秒）
        long ms = SERVER.equals(base) ? 8_000L : 1_500L;
        synchronized (downUntil) { downUntil.put(base, System.currentTimeMillis() + ms); }
    }
    private void markUp(String base) {
        synchronized (downUntil) { downUntil.remove(base); }
    }

    // ---------- 送达记录 / 保留策略 ----------

    private String tagOf(String base) { return SERVER.equals(base) ? "mac" : base; }

    private boolean alreadySent(File f, String base) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String tag = tagOf(base);
        String v = sp.getString("dlv_" + f.getName(), "");
        if (!("," + v + ",").contains("," + tag + ",")) return false;
        String szKey = "dlvsz_" + f.getName() + "_" + tag;
        long saved = sp.getLong(szKey, -1);
        if (saved < 0) {
            // 旧版本没有记录大小：按当前完整文件补记，避免升级后全量重传；之后文件再变化会重新传
            sp.edit().putLong(szKey, f.length()).apply();
            return f.length() > 0;
        }
        return saved == f.length();
    }

    private synchronized void markSent(File f, String base) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String k = "dlv_" + f.getName();
        String v = sp.getString(k, "");
        String tag = tagOf(base);
        SharedPreferences.Editor ed = sp.edit();
        if (!("," + v + ",").contains("," + tag + ",")) {
            v = v.isEmpty() ? tag : v + "," + tag;
            ed.putString(k, v);
        }
        ed.putLong("dlvsz_" + f.getName() + "_" + tag, f.length());
        ed.apply();
    }

    private boolean isWriting(File f) {
        // 切段时同步线程可能已经拿到了旧目录快照，需同时排除预建分片和录制中的文件。
        return f.equals(pendingNextFile) || f.equals(currentFile);
    }

    private boolean isConfirmed(File f) {
        return !getSharedPreferences(PREFS, MODE_PRIVATE).getString("dlv_" + f.getName(), "").isEmpty();
    }

    private long segStartTime(String name) {
        try {
            String s = name.substring(4, name.length() - 4);   // yyyyMMdd_HHmmss
            return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(s).getTime();
        } catch (Exception e) { return 0; }
    }

    /**
     * 清理策略：音频上传后先留在手表上，等回家确认后再删。
     * 只有同时满足：① 已确认至少送达一个接收端；② 录完已超过 24 小时；
     * ③ 当前在家里 Wi-Fi 且 Mac 可达 —— 才删。
     * 另外手表本地音频总量超过 1GB 时，提前删最旧的已确认音频，防止撑满存储。
     */
    private void cleanupAudio() {
        try {
            if (state == STATE_OFF || !onWifi() || !macOk) return;
            File[] fs = audioDir.listFiles();
            if (fs == null) return;
            // 清理历史遗留的 0 字节空壳（预建但未轮到的分片）
            for (File f : fs) {
                if (!f.getName().endsWith(".m4a") || f.length() > 0) continue;
                if (isWriting(f)) continue;
                f.delete();
            }
            fs = audioDir.listFiles();
            if (fs == null) return;
            Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
            long now = System.currentTimeMillis();
            long keepMs = 24 * 3600 * 1000L;
            long cap = 1000L * 1024 * 1024;
            long total = 0;
            for (File f : fs) if (f.getName().endsWith(".m4a")) total += f.length();
            int deleted = 0;
            for (File f : fs) {
                if (!f.getName().endsWith(".m4a")) continue;
                if (isWriting(f)) continue;
                if (!isConfirmed(f)) continue;
                long ts = segStartTime(f.getName());
                boolean oldEnough = ts > 0 && now - ts > keepMs;
                boolean overflow = total > cap;
                if (oldEnough || overflow) {
                    long len = f.length();
                    if (f.delete()) {
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove("dlv_" + f.getName()).apply();
                        total -= len;
                        deleted++;
                    }
                }
            }
            if (deleted > 0) Log.i(TAG, "cleanup removed " + deleted + " confirmed segments, left " + total + " bytes");
        } catch (Exception e) { Log.w(TAG, "cleanup " + e); }
    }

    /**
     * 提交一次同步（立即返回）。真正上传在独立线程里做，录音、停止录音、状态轮询都不受大文件上传影响。
     * 同步进行中又收到请求时，会合并成“做完再跑一轮”，不会叠一堆任务。
     */
    private void doSync(boolean manual) {
        WatchBluetooth link = bluetooth;
        if (link != null && (manual || btConnected)) link.request(manual);
        if (!onWifi()) return;
        synchronized (syncLock) {
            if (manual) syncPendingManual = true;
            if (syncBusy) { syncPending = true; return; }
            syncBusy = true;
            if (manual) syncPendingManual = false;
        }
        if (syncExec == null) {
            synchronized (syncLock) { syncBusy = false; }
            return;
        }
        final boolean firstManual = manual;
        try {
            syncExec.execute(() -> {
                boolean man = firstManual;
                while (true) {
                    try {
                        doSyncOnce(man);
                    } catch (Throwable t) {
                        Log.w(TAG, "sync " + t);
                    }
                    synchronized (syncLock) {
                        if (!syncPending) { syncBusy = false; break; }
                        syncPending = false;
                        man = syncPendingManual;
                        syncPendingManual = false;
                    }
                }
            });
        } catch (Exception e) {
            synchronized (syncLock) { syncBusy = false; }
            Log.w(TAG, "sync submit " + e);
        }
    }

    private void doSyncOnce(boolean manual) {
        if (!manual && !onWifi()) return;
        if (onWifi() && !macOk && discoverTarget == null) probeGateway(true);   // 热点场景：先发现网关上的手机
        try {
            List<String> tg = targetSnapshot();
            Set<String> down = new HashSet<>();
            int ok = 0, fail = 0, skipped = 0;
            File[] files = audioDir.listFiles();
            if (files != null) {
                Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
                for (File f : files) {
                    if (!f.getName().endsWith(".m4a") || f.length() < 1024) continue;
                    if (isWriting(f)) continue;   // 正在录制的分片不上传，等 stop 定稿后再传
                    for (String base : tg) {
                        if (alreadySent(f, base)) continue;
                        if (down.contains(base) || targetDown(base)) { skipped++; continue; }
                        if (upload(base, f, f.getName())) { ok++; markSent(f, base); markUp(base); }
                        else { fail++; down.add(base); markDown(base); }
                    }
                    // 不在这里删除：音频先留在手表，等回家/夜间由 cleanupAudio 确认后再清
                }
            }
            if (locFile.exists() && locFile.length() > 0 && locFile.length() < 5 * 1024 * 1024) {
                for (String base : tg) {
                    if (down.contains(base) || targetDown(base)) { skipped++; continue; }
                    if (upload(base, locFile, "loc.jsonl")) { ok++; markUp(base); }
                    else { fail++; down.add(base); markDown(base); }
                }
            }
            String hms = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            if (fail == 0 && skipped == 0 && ok > 0) {
                reachable = true;
                reportSyncIssue("");
                lastSync = hms + " 成功";
            } else if ((fail > 0 || skipped > 0) && !(btConnected && ok == 0)) {
                reachable = ok > 0 || btConnected;
                reportSyncIssue(ok > 0 ? "部分设备未同步，稍后自动重试" : "等待接收端连接");
                lastSync = hms + (ok > 0 ? " 部分" : " 失败");
            } else if (manual && ok == 0 && fail == 0 && skipped == 0) {
                lastSync = "暂无待传文件";
            }
            Log.i(TAG, "sync done ok=" + ok + " fail=" + fail + " targets=" + tg);
        } catch (Exception e) {
            Log.w(TAG, "sync once " + e);
        }
    }

    /** 从 Mac 拉取当天合并后的定位点（手表自己的 + 手机补充的），写入 remote.json 供位置页显示。 */
    private void pullMergedPoints() {
        if (remotePulling) return;
        long now = System.currentTimeMillis();
        if (now - lastRemotePull < 30_000L) return;
        lastRemotePull = now;
        remotePulling = true;
        HttpURLConnection c = null;
        try {
            String ymd = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
            c = (HttpURLConnection) new URL(SERVER + "/api/watch/loc?date=" + ymd).openConnection();
            c.setConnectTimeout(1200);
            c.setReadTimeout(2200);
            if (c.getResponseCode() != 200) return;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[4096]; int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            }
            String txt = new String(bo.toByteArray(), StandardCharsets.UTF_8);
            if (!new JSONObject(txt).optBoolean("ok", false)) return;
            File tmp = new File(locDir, "remote.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(txt.getBytes(StandardCharsets.UTF_8));
            }
            if (remoteLocFile.exists()) remoteLocFile.delete();
            if (!tmp.renameTo(remoteLocFile)) tmp.delete();
        } catch (Exception e) {
            Log.w(TAG, "pullMergedPoints " + e);
        } finally {
            remotePulling = false;
            if (c != null) c.disconnect();
        }
    }

    private boolean upload(String base, File f, String name) {
        HttpURLConnection c = null;
        try {
            URL u = new URL(base + "/upload");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("PUT");
            c.setConnectTimeout(4000);
            c.setReadTimeout(30000);
            c.setDoOutput(true);
            c.setRequestProperty("X-Filename", name);
            c.setFixedLengthStreamingMode((int) f.length());
            try (InputStream in = new FileInputStream(f); OutputStream out = c.getOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            int code = c.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            Log.w(TAG, "upload " + name + " -> " + base + " " + e);
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---------- 蓝牙直连 ----------
    private void startBtLoop() {
        if (bluetooth != null) return;
        bluetooth = new WatchBluetooth(this, new WatchBluetooth.Source() {
            @Override public JSONObject status() throws Exception { return buildStatus(2300).put("btInbound", true); }
            @Override public void commands(JSONObject response) {
                JSONArray list = response.optJSONArray("cmds");
                if (list == null) return;
                long now = response.optLong("now", System.currentTimeMillis());
                for (int i = 0; i < list.length(); i++) {
                    JSONObject cmd = list.optJSONObject(i);
                    if (cmd != null) executeOnce(cmd, now);
                }
            }
            @Override public void connected(boolean value) {
                btConnected = value;
                reachable = state != STATE_OFF && (networkConnected || value);
                if (value) reportSyncIssue("");
            }
            @Override public File location() { return locFile; }
            @Override public File nextAudio(boolean manual, Set<String> skip) {
                if (!manual && macOk && onWifi()) return null;
                File[] files = audioDir == null ? null : audioDir.listFiles();
                if (files == null) return null;
                Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
                for (File f : files) {
                    if (!f.getName().matches("rec_[0-9]{8}_[0-9]{6}[.]m4a") || f.length() < 1024
                            || isWriting(f) || skip.contains(f.getName()) || alreadySent(f, BT_TAG)) continue;
                    return f;
                }
                return null;
            }
            @Override public void saved(File f, boolean audio) {
                if (audio && f.isFile() && !isWriting(f)) markSent(f, BT_TAG);
                lastSync = syncTime() + (audio ? " 录音" : " 定位");
                reportSyncIssue("");
            }
            @Override public void syncMessage(String message, boolean failure) {
                if (failure && !networkConnected) reportSyncIssue(message);
                else if (!failure) lastSync = message;
            }
        });
        bluetooth.start();
    }

    // 同一条手机指令可能同时从热点和蓝牙抵达。以手机发出的唯一编号去重，断线后丢弃已过期操作。
    private void executeOnce(JSONObject command, long now) {
        String token = command.optString("token", "");
        long time = command.optLong("t", 0);
        if (time > 0 && (now - time > 30000 || time - now > 30000)) return;
        if (!token.isEmpty()) synchronized (handledPhoneCommands) {
            if (!handledPhoneCommands.add(token)) return;
            while (handledPhoneCommands.size() > 60) {
                handledPhoneCommands.remove(handledPhoneCommands.iterator().next());
            }
        }
        executeRemote(command.optString("cmd", ""));
    }

    // ---------- 远程指令轮询（每个接收端各一条游标） ----------

    private void pollOnce() {
        boolean wifi = onWifi();
        if (wifi && !lastWifiOn) {
            // 刚连上 Wi-Fi（回家 / 连上手机热点）：立刻检查并补传一次未同步的录音与定位
            lastWifiOn = true;
            lastGwProbe = 0;
            doSync(false);
        } else if (!wifi) {
            lastWifiOn = false;
        }
        if (!wifi) {
            macOk = false;
            networkConnected = false;
            reachable = btConnected;
            return;
        }
        boolean any = false, mac = false;
        for (String base : targetSnapshot()) {
            if (targetDown(base)) continue;
            boolean ok = pollServer(base);
            if (ok) { any = true; markUp(base); }
            else markDown(base);
            if (ok && SERVER.equals(base)) mac = true;
        }
        macOk = mac;
        if (mac) pullMergedPoints();        // 把 Mac 上合并的今日轨迹（含手机点）拉给手表位置页
        if (!mac) { probeGateway(false); }     // 不在家：看看网关是不是跑着接收器的手机热点
        networkConnected = any;
        reachable = any || btConnected;
        if (any) {
            lastPollAt = System.currentTimeMillis();
            uploadLocIfDue();               // 在线时最多每分钟把定位日志同步一次
        }
    }

    private volatile long lastLocUp = 0;

    private void uploadLocIfDue() {
        if (state == STATE_OFF) return;
        long now = System.currentTimeMillis();
        if (now - lastLocUp < 60_000L) return;
        if (locFile == null || !locFile.exists() || locFile.length() == 0 || locFile.length() > 5 * 1024 * 1024) return;
        lastLocUp = now;
        for (String base : targetSnapshot()) {
            if (targetDown(base)) continue;
            if (upload(base, locFile, "loc.jsonl")) markUp(base);
        }
    }

    private JSONObject buildStatus(long pollGap) throws Exception {
        JSONObject st = new JSONObject();
        st.put("state", state == STATE_REC ? "recording" : "idle");
        st.put("startedAt", recStartedAt);
        st.put("segments", state == STATE_REC ? segments + 1 : segments);
        st.put("points", points);
        st.put("bat", batteryLevel());
        st.put("lastSync", lastSync);
        st.put("lastError", recorderIssue.isEmpty() ? lastError : recorderIssue);
        st.put("lat", lastLat);
        st.put("lon", lastLon);
        st.put("acc", lastAcc);
        st.put("lastPointAt", lastPointAt);
        st.put("pollGap", pollGap);
        WatchBluetooth link = bluetooth;
        if (link != null && !btConnected) st.put("btHint", link.hint());
        return st;
    }

    private boolean pollServer(String base) {
        HttpURLConnection c = null;
        try {
            JSONObject st = buildStatus(lastPollAt == 0 ? POLL_REC_MS
                    : Math.max(POLL_REC_MS, System.currentTimeMillis() - lastPollAt));
            byte[] body = st.toString().getBytes(StandardCharsets.UTF_8);
            long last = lastCmdId(base);
            URL u = new URL(base + "/api/watch?after=" + last);
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(700);
            c.setReadTimeout(1800);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = c.getOutputStream()) { out.write(body); }
            int code = c.getResponseCode();
            if (code != 200) return false;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONObject res = new JSONObject(sb.toString());
            if (SERVER.equals(base)) {
                applyPeers(res.optJSONArray("peers"));
                if (res.has("todaySegs")) {
                    int received = res.optInt("todaySegs", receivedToday);
                    if (received != receivedToday) {
                        receivedToday = received;
                        worker.post(recount);
                    }
                }
            }
            if (last < 0) {
                // 首次只对齐基准，不补执行旧指令；但 30 秒内刚下的指令（比如刚装完就点开始）要执行
                setLastCmdId(base, res.optLong("max", 0));
                JSONArray fresh = res.optJSONArray("cmds");
                long nowMs = System.currentTimeMillis();
                if (fresh != null) {
                    for (int i = 0; i < fresh.length(); i++) {
                        JSONObject cm = fresh.getJSONObject(i);
                        long t = cm.optLong("t", 0);
                        if (t > 0 && nowMs - t <= 30000) {
                            String cmd = cm.optString("cmd");
                            Log.i(TAG, "fresh cmd " + cmd + " from " + base);
                            if (cm.has("token")) executeOnce(cm, res.optLong("now", System.currentTimeMillis()));
                            else executeRemote(cmd);
                        }
                    }
                }
                return true;
            }
            JSONArray cmds = res.optJSONArray("cmds");
            if (cmds != null && cmds.length() > 0) {
                for (int i = 0; i < cmds.length(); i++) {
                    JSONObject cm = cmds.getJSONObject(i);
                    long id = cm.optLong("id");
                    if (id <= lastCmdId(base)) continue;
                    setLastCmdId(base, id);
                    String cmd = cm.optString("cmd");
                    Log.i(TAG, "remote cmd " + cmd + " id=" + id + " from " + base);
                    if (cm.has("token")) executeOnce(cm, res.optLong("now", System.currentTimeMillis()));
                    else executeRemote(cmd);
                }
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "poll " + base + " " + e);
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void executeRemote(String cmd) {
        if ("start".equals(cmd)) {
            worker.post(this::startRecording);
        } else if ("stop".equals(cmd)) {
            worker.post(this::stopRecording);
        } else if ("sync".equals(cmd)) {
            worker.post(() -> doSync(true));
        }
    }
}
