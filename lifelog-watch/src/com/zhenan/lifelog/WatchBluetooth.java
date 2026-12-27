package com.zhenan.lifelog;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 只有通信线程能读写正式会话。状态、控制、定位、音频共用一条安全 RFCOMM 连接。
 * 双向均可建连，但上报仍由表发起。旧手机继续使用 poll/put。
 */
final class WatchBluetooth {
    static final UUID WATCH_SERVICE = UUID.fromString("41f9316d-d6ab-40b4-9221-b8945a422daf");
    static final int CHUNK = 48 * 1024;
    private static final long POLL = 2300L, MAX_LOCATION = 5L << 20, MAX_AUDIO = 24L << 20;
    interface Source {
        JSONObject status() throws Exception;
        void commands(JSONObject response);
        void connected(boolean value);
        File location();
        File nextAudio(boolean manual, Set<String> skip);
        void saved(File file, boolean audio);
        void syncMessage(String message, boolean failure);
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final Source source;
    private final Object lock = new Object();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private volatile boolean running;
    private volatile BluetoothServerSocket listener;
    private BluetoothSocket active, connecting, pending;
    private boolean wake, manual;
    private volatile boolean statusChanged;
    private long nextPoll, nextFile, lastLocation, lastLength = -1;
    private int chunkSize;
    private final java.util.Map<String, Long> deferred = new java.util.HashMap<>();
    private long after = -1;
    private String peer = "";
    private volatile String problem = "";

    WatchBluetooth(Context context, Source source) {
        this.context = context.getApplicationContext();
        this.source = source;
        prefs = context.getSharedPreferences(RecService.PREFS, Context.MODE_PRIVATE);
        timer.setRemoveOnCancelPolicy(true);
    }

    void start() {
        running = true;
        launch(this::listen, "lifelog-bt-in");
        launch(this::run, "lifelog-bt");
    }
    private static void launch(Runnable job, String name) {
        Thread t = new Thread(job, name);
        t.setDaemon(true);
        t.start();
    }
    void stop() {
        running = false;
        synchronized (lock) {
            close(connecting); close(pending); close(active);
            lock.notifyAll();
        }
        close(listener);
        timer.shutdownNow();
    }
    void request(boolean now) {
        synchronized (lock) {
            wake = true;
            statusChanged = true;
            manual |= now;
            lock.notifyAll();
        }
    }
    String hint() { return problem; }
    private static void close(Closeable socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }
    private static long clock() { return SystemClock.elapsedRealtime(); }
    private void pause(long delay) {
        synchronized (lock) {
            if (running && !wake && pending == null && delay > 0) {
                try { lock.wait(delay); } catch (InterruptedException ignored) { }
            }
            wake = false;
        }
    }
    private ScheduledFuture<?> guard(BluetoothSocket socket, long seconds) {
        return timer.schedule(() -> close(socket), seconds, TimeUnit.SECONDS);
    }
    private BluetoothAdapter adapter() {
        if (Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return null;
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        return a != null && a.isEnabled() ? a : null;
    }
    private static boolean phone(BluetoothDevice device) {
        BluetoothClass cls = device.getBluetoothClass();
        return cls != null && cls.getMajorDeviceClass() == BluetoothClass.Device.Major.PHONE;
    }
    private static boolean classic(BluetoothDevice d) {
        return d.getBondState() == BluetoothDevice.BOND_BONDED && d.getType() != BluetoothDevice.DEVICE_TYPE_LE;
    }
    // 曾经完成过应用握手的手机仍然配对时，只接受该手机。首次反连只认唯一已配对的手机。
    private boolean trustedIncoming(BluetoothDevice remote, BluetoothAdapter a) {
        if (!classic(remote)) return false;
        String saved = prefs.getString("bt_addr", "");
        int phones = 0;
        for (BluetoothDevice d : a.getBondedDevices()) {
            if (saved.equalsIgnoreCase(d.getAddress())) return remote.equals(d);
            if (classic(d) && phone(d)) phones++;
        }
        return phones == 1 && phone(remote);
    }

    private void listen() {
        while (running) {
            boolean failed = false;
            try {
                BluetoothAdapter a = adapter();
                if (a != null) {
                    try (BluetoothServerSocket service = a.listenUsingRfcommWithServiceRecord("LifeLogWatch", WATCH_SERVICE)) {
                        listener = service;
                        fails = 0;
                        while (running) {
                            BluetoothSocket s = service.accept();
                            try {
                                if (!trustedIncoming(s.getRemoteDevice(), a)) continue;
                                synchronized (lock) {
                                    if (!running || active != null || pending != null) continue;
                                }
                                ScheduledFuture<?> timeout = guard(s, 5);
                                try {
                                    JSONObject hello = BtWire.readFrame(s.getInputStream());
                                    if (hello == null || !"lifelog-phone".equals(hello.optString("t"))) continue;
                                } finally { timeout.cancel(false); }
                                synchronized (lock) {
                                    if (!running || active != null || pending != null) continue;
                                    pending = s;
                                    s = null;
                                    close(connecting);
                                    lock.notifyAll();
                                }
                            } catch (Exception ignored) {
                                // 尚未进入会话，不影响正常出站连接。
                            } finally { close(s); }
                        }
                    } finally { listener = null; }
                }
            } catch (Exception ignored) { /* 蓝牙切换、权限变化后重新注册 */ failed = true; }
            // 有些手表蓝牙栈在监听失败后不会立刻释放槽位，频繁重试反而会让所有槽位一直占满。
            if (running) {
                if (failed) fails = Math.min(fails + 1, 6);
                long delay = failed ? Math.min(30000L, 3000L << Math.min(4, fails)) : 3000L;
                try { Thread.sleep(delay); } catch (InterruptedException ignored) { }
            }
        }
    }
    private int fails = 0;

    private BluetoothSocket open() throws Exception {
        BluetoothAdapter a = adapter();
        if (a == null) {
            problem = Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED ? "permission" : "off";
            return null;
        }
        Set<BluetoothDevice> paired = a.getBondedDevices();
        String saved = prefs.getString("bt_addr", "");
        List<BluetoothDevice> devices = new ArrayList<>();
        for (BluetoothDevice d : paired) {
            if (!classic(d)) continue;
            if (saved.equalsIgnoreCase(d.getAddress())) {
                devices.clear(); devices.add(d); break;
            }
            if (phone(d)) devices.add(d);
        }
        // 个别系统不给手机标设备类别。只有一台经典蓝牙设备时仍可走原有的 UUID 握手。
        if (devices.isEmpty() && paired.size() == 1) {
            BluetoothDevice only = paired.iterator().next();
            if (classic(only)) devices.add(only);
        }
        problem = devices.isEmpty() ? "pair" : "waiting";
        for (BluetoothDevice d : devices) {
            BluetoothSocket s = null;
            try {
                synchronized (lock) {
                    if (!running || pending != null) return null;
                    connecting = s = d.createRfcommSocketToServiceRecord(BtWire.UUID_SPP);
                }
                ScheduledFuture<?> timeout = guard(s, 10);
                try {
                    s.connect();
                    JSONObject pong = BtWire.request(s.getInputStream(), s.getOutputStream(),
                            new JSONObject().put("t", "ping"), null);
                    if (pong == null || !"res".equals(pong.optString("t")) || !pong.optBoolean("ok")) continue;
                } finally { timeout.cancel(false); }
                BluetoothSocket ready = s; s = null; return ready;
            } catch (Exception ignored) {
                // 不在日志里输出蓝牙地址或设备名。
            } finally {
                synchronized (lock) { connecting = null; }
                close(s);
            }
        }
        return null;
    }

    private void run() {
        int misses = 0;
        while (running) {
            BluetoothSocket s = null;
            boolean wasOnline = false;
            try {
                boolean incoming;
                synchronized (lock) { incoming = pending != null; }
                if (!incoming) s = open();
                synchronized (lock) {
                    if (pending != null) { close(s); s = pending; pending = null; incoming = true; }
                    if (!running) break;
                    active = s;
                }
                if (s != null) {
                    String address = s.getRemoteDevice().getAddress();
                    if (!address.equals(peer)) {
                        after = -1; peer = address; lastLength = -1; lastLocation = 0;
                    }
                    poll(s);
                    if (!running) break;
                    prefs.edit().putString("bt_addr", address).apply();
                    misses = 0;
                    problem = "";
                    wasOnline = true;
                    source.connected(true);
                    Log.i(RecService.TAG, incoming ? "bt ready (phone initiated)" : "bt ready (watch initiated)");
                    nextFile = 0;
                    while (running) {
                        if (statusChanged || clock() >= nextPoll) poll(s);
                        boolean sync;
                        synchronized (lock) { sync = manual; manual = false; }
                        if (sync || clock() >= nextFile) {
                            transfer(s, sync);
                            nextFile = clock() + 4100;
                        }
                        pause(Math.max(1, Math.min(nextPoll, nextFile) - clock()));
                    }
                }
            } catch (Exception e) {
                if (running) {
                    problem = "waiting";
                    Log.i(RecService.TAG, "bt retry (" + e.getClass().getSimpleName() + ")");
                }
            } finally {
                close(s);
                synchronized (lock) { active = null; }
                if (wasOnline) source.connected(false);
            }
            if (!running) break;
            synchronized (lock) {
                if (manual && !wasOnline && pending == null) {
                    String reason = "permission".equals(problem) ? "请允许附近设备" :
                            "off".equals(problem) ? "请打开手表蓝牙" :
                            "pair".equals(problem) ? "请检查蓝牙配对" : "等待手机连接";
                    source.syncMessage(reason, true);
                    manual = false;
                }
            }
            // 短暂掉线先快速恢复。对端长时间不在或连接栈繁忙时指数退避（失败一次也会消耗手表的 RFCOMM 槽位），
            // 手机端 2.19 会每 30 秒主动回连；打开应用或点击同步仍会立即唤醒。
            long delay;
            if (wasOnline) {
                misses = 0;
                delay = 850L;
            } else {
                // 手表蓝牙栈在出站连接失败时会残留占用的 RFCOMM 槽位，失败几次后不再主动出站：
                // 保持监听等手机 2.19 回连（或用户点「立即同步」时再试一次）。
                delay = misses >= 3 ? Long.MAX_VALUE
                        : Math.min(90000L, 5000L << Math.min(4, misses / 2));
                misses = Math.min(misses + 1, 16);
            }
            pause(delay);
        }
    }

    private JSONObject exchange(BluetoothSocket s, JSONObject header, byte[] payload, long timeout) throws Exception {
        if (!running) throw new IOException("stopped");
        ScheduledFuture<?> expiry = guard(s, timeout);
        try {
            JSONObject result = BtWire.request(s.getInputStream(), s.getOutputStream(), header, payload);
            if (result == null || !"res".equals(result.optString("t"))) throw new IOException("missing response");
            return result;
        } finally { expiry.cancel(false); }
    }
    private void poll(BluetoothSocket s) throws Exception {
        statusChanged = false;
        JSONObject request = new JSONObject().put("t", "poll").put("after", after).put("st", source.status());
        JSONObject result = exchange(s, request, null, 12);
        if (!result.optBoolean("ok") || !result.has("max")) throw new IOException("poll");
        chunkSize = Math.min(CHUNK, result.optInt("chunk", 0));
        source.commands(result);
        after = result.optLong("max", 0);
        nextPoll = clock() + POLL;
    }

    private void transfer(BluetoothSocket s, boolean sync) throws Exception {
        File loc = source.location();
        long length = loc != null ? loc.length() : 0;
        boolean locationDue = length > 0 && length < MAX_LOCATION &&
                (sync || length != lastLength || clock() - lastLocation > 60000);
        boolean sent = false;
        // 手动同步直接尝试蓝牙，不必等待定时任务、路由器或 Mac。
        long now = clock();
        deferred.values().removeIf(until -> until <= now);
        File audio = source.nextAudio(sync, deferred.keySet());
        if (audio != null) {
            long size = audio.length();
            if (size > 0 && size <= MAX_AUDIO && put(s, audio, size) && size == audio.length()) {
                source.saved(audio, true);
                sent = true;
            } else {
                // 单个文件无法保存时暂缓重试，不阻塞后续录音和位置。
                deferred.put(audio.getName(), clock() + 120000);
                source.syncMessage("录音未传完，稍后重试", true);
            }
        }
        if (locationDue && put(s, loc, length)) {
            lastLength = length;
            lastLocation = clock();
            if (!sent && audio == null && deferred.isEmpty()) source.saved(loc, false);
        } else if (locationDue) {
            source.syncMessage("位置未传完，稍后重试", true);
        } else if (sync && !sent && deferred.isEmpty()) {
            source.syncMessage("暂无待传文件", false);
        }
        if (sync || sent || locationDue) nextPoll = 0;
    }

    private boolean put(BluetoothSocket socket, File file, long length) throws Exception {
        String name = file.getName();
        try (FileInputStream input = new FileInputStream(file); DataInputStream data = new DataInputStream(input)) {
            if (chunkSize < 1024) {
                // 旧版手机已经支持同一连接上的多帧。只发声明过的长度，避免定位文件追加时错帧。
                ScheduledFuture<?> timeout = guard(socket, 240);
                try {
                    OutputStream out = socket.getOutputStream();
                    BtWire.writeHeader(out, new JSONObject().put("t", "put").put("name", name).put("size", length));
                    byte[] buf = new byte[16384];
                    for (long left = length; left > 0;) {
                        int n = (int)Math.min(left, buf.length);
                        data.readFully(buf, 0, n); out.write(buf, 0, n); left -= n;
                    }
                    out.flush();
                    JSONObject ack = BtWire.readFrame(socket.getInputStream());
                    if (ack == null) throw new IOException("no ack");
                    return ack.optBoolean("ok");
                } finally { timeout.cancel(false); }
            }
            String sha = fingerprint(file, length);
            JSONObject begin = new JSONObject().put("t", "begin").put("name", name).put("total", length).put("sha", sha);
            JSONObject ack = exchange(socket, begin, null, 15);
            long offset = ack.optLong("next", -1);
            if (!ack.optBoolean("ok") || offset < 0 || offset > length) return false;
            input.getChannel().position(offset);
            while (offset < length) {
                if (statusChanged || clock() >= nextPoll) poll(socket);
                int n = (int)Math.min(chunkSize, length - offset);
                if (n <= 0) throw new IOException("invalid chunk size");
                byte[] part = new byte[n];
                data.readFully(part);
                JSONObject header = new JSONObject().put("t", "chunk").put("size", n).put("offset", offset);
                ack = exchange(socket, header, part, 25);
                if (!ack.optBoolean("ok") || ack.optLong("next", -1) != offset + n) return false;
                offset += n;
            }
            return ack.optBoolean("saved");
        }
    }
    private static String fingerprint(File f, long length) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[32768];
        try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
            while (length > 0) {
                int n = (int)Math.min(buf.length, length);
                in.readFully(buf, 0, n);
                digest.update(buf, 0, n); length -= n;
            }
        }
        StringBuilder result = new StringBuilder();
        for (byte b : digest.digest()) result.append(Integer.toHexString((b & 255) | 256).substring(1));
        return result.toString();
    }
}
