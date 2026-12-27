package com.zhenan.lifelogphone;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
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
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 手机可以等表连接，也可主动连接选中的已配对手表。仅有效的手表状态帧表示在线。 */
public final class BtReceiver {
    private static final String TAG = "LifeLogPhone";
    private static final UUID WATCH_SERVICE = UUID.fromString("41f9316d-d6ab-40b4-9221-b8945a422daf");
    private final Context ctx;
    private final LocalServer server;
    private final SharedPreferences prefs;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(2);
    private final Set<BluetoothSocket> peers = ConcurrentHashMap.newKeySet();

    private volatile boolean running;
    private volatile BluetoothServerSocket listener;
    private volatile BluetoothSocket control, outbound;
    private volatile boolean dialing;
    private volatile long autoAfter;
    private volatile String chosen = "";
    private Thread thread;

    public BtReceiver(Context context, LocalServer server) {
        ctx = context.getApplicationContext();
        prefs = ctx.getSharedPreferences("lifelog", Context.MODE_PRIVATE);
        this.server = server;
        timer.setRemoveOnCancelPolicy(true);
    }
    public void start() {
        if (running) return;
        running = true;
        autoAfter = clock() + 8000;
        thread = new Thread(this::loop, "lifelog-bt");
        thread.setDaemon(true);
        thread.start();
        timer.scheduleWithFixedDelay(this::checkAdapter, 2, 3, TimeUnit.SECONDS);
    }
    public void stop() {
        running = false;
        close(listener);
        closePeers();
        if (thread != null) thread.interrupt();
        pool.shutdownNow();
        timer.shutdownNow();
        server.dialing(false);
        server.noteBtState(false, "stopped", "手机接收已停止");
    }
    private static void close(Closeable device) {
        if (device != null) try { device.close(); } catch (IOException ignored) { }
    }
    private void closePeers() {
        close(outbound);
        for (BluetoothSocket socket : peers) close(socket);
    }
    private static long clock() { return SystemClock.elapsedRealtime(); }
    private boolean permitted() {
        return Build.VERSION.SDK_INT < 31 ||
                ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }
    private BluetoothAdapter adapter() {
        if (!permitted()) {
            server.noteBtState(false, "permission", "请允许手机上的「行程记录」访问附近的设备。");
            return null;
        }
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        if (a == null) {
            server.noteBtState(false, "unsupported", "手机未提供蓝牙功能，可改用热点。");
            return null;
        }
        if (!a.isEnabled()) {
            server.noteBtState(false, "off", "手机蓝牙已关闭，请先打开蓝牙。");
            return null;
        }
        return a;
    }
    private void ready(BluetoothAdapter adapter) {
        if (!running) return;
        Set<BluetoothDevice> paired = adapter.getBondedDevices();
        if (paired == null || paired.isEmpty()) {
            server.noteBtState(true, "unpaired", "系统没有已配对设备。请先在手机蓝牙设置中确认手表配对。");
            return;
        }
        for (BluetoothDevice d : paired) {
            if (d.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
                server.noteBtState(true, "waiting", "手机已就绪。请打开手表上的「行程记录」，或在手机上选择手表。");
                return;
            }
        }
        server.noteBtState(true, "le", "系统只列出了低功耗设备。请检查手表的经典蓝牙配对，或使用热点。");
    }
    private void checkAdapter() {
        if (!running) return;
        try {
            BluetoothAdapter adapter = adapter();
            if (adapter == null) {
                close(listener);
                closePeers();
                return;
            }
            if (control != null || dialing || clock() < autoAfter) return;
            // 仅回连已完成双向握手、支持手机主动连接的设备，不扫描、不尝试其他耳机或手表。
            String saved = prefs.getString("bt_watch", "");
            if (saved.isEmpty() || !prefs.getBoolean("bt_reverse", false)) return;
            autoAfter = clock() + 35000;
            connectWatch(saved);
        } catch (Exception ignored) { /* 等待系统蓝牙服务恢复 */ }
    }
    void retry() {
        if (!running || control != null) return;
        autoAfter = clock() + 7000;
        close(listener);
        if (thread != null) thread.interrupt();
    }
    private void loop() {
        while (running) {
            try {
                BluetoothAdapter adapter = adapter();
                if (adapter != null) {
                    try (BluetoothServerSocket srv = adapter.listenUsingRfcommWithServiceRecord("LifeLogPhone", BtWire.UUID_SPP)) {
                        listener = srv;
                        if (!running) break;
                        ready(adapter);
                        while (running) {
                            BluetoothSocket socket = srv.accept();
                            if (!running || peers.size() >= 3) { close(socket); continue; }
                            peers.add(socket);
                            try { pool.execute(() -> handle(socket, true)); }
                            catch (RuntimeException e) { peers.remove(socket); close(socket); }
                        }
                    } finally { listener = null; }
                }
            } catch (Exception e) {
                if (running) server.noteBtState(false, "listen", "手机蓝牙接收中断，正在重试。也可以主动连接手表。");
            }
            if (running) try { Thread.sleep(1800); } catch (InterruptedException ignored) { }
        }
    }

    synchronized boolean connectWatch(String address) {
        if (!running || !BluetoothAdapter.checkBluetoothAddress(address)) return false;
        if (control != null && !server.isCurrent(control)) {
            BluetoothSocket stale = control;
            control = null;
            server.releaseBluetooth(stale);
            close(stale);
        }
        if (control != null || dialing) return true;
        chosen = address;
        dialing = true;
        server.dialing(true);
        try { pool.execute(() -> dial(address)); }
        catch (RuntimeException e) { resetDial(); return false; }
        return true;
    }
    private synchronized void resetDial() {
        dialing = false;
        chosen = "";
        server.dialing(false);
    }
    private void dial(String address) {
        BluetoothSocket socket = null;
        boolean started = false;
        try {
            BluetoothAdapter a = adapter();
            if (!running || a == null || control != null) return;
            BluetoothDevice watch = a.getRemoteDevice(address);
            if (watch.getBondState() != BluetoothDevice.BOND_BONDED) {
                server.noteBtState(listener != null, "unpaired", "没有找到已配对的手表，请在系统蓝牙中确认配对。");
                return;
            }
            if (watch.getType() == BluetoothDevice.DEVICE_TYPE_LE) {
                server.noteBtState(listener != null, "le", "此设备仅支持低功耗蓝牙。请选择手表的经典蓝牙连接或使用热点。");
                return;
            }
            outbound = socket = watch.createRfcommSocketToServiceRecord(WATCH_SERVICE);
            if (!running || control != null) return;
            ScheduledFuture<?> timeout = guard(socket, 12);
            try {
                socket.connect();
                BtWire.writeFrame(socket.getOutputStream(), new JSONObject().put("t", "lifelog-phone"), null);
            } finally { timeout.cancel(false); }
            peers.add(socket);
            started = true;
            handle(socket, false);
        } catch (Exception e) {
            if (running && control == null) {
                server.noteBtState(listener != null, "timeout", "请确认手表应用已更新到 4.15 或更高版本，并允许「附近的设备」，再在手表上点「立即同步」。");
            }
        } finally {
            close(socket);
            if (outbound == socket) outbound = null;
            if (!started) {
                resetDial();
                autoAfter = clock() + 30000;
            }
        }
    }
    private ScheduledFuture<?> guard(BluetoothSocket socket, long seconds) {
        return timer.schedule(() -> close(socket), seconds, TimeUnit.SECONDS);
    }
    private boolean allowed(BluetoothDevice device) {
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) return false;
        String chosenNow = chosen;
        if (!chosenNow.isEmpty()) return device.getAddress().equalsIgnoreCase(chosenNow);
        String saved = prefs.getString("bt_watch", "");
        if (saved.isEmpty() || device.getAddress().equalsIgnoreCase(saved)) return true;
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        return a != null && a.getRemoteDevice(saved).getBondState() != BluetoothDevice.BOND_BONDED;
    }
    private synchronized boolean claim(BluetoothSocket socket, boolean incoming, boolean reverse) {
        if (!running || (control != null && control != socket)) return false;
        if (control == socket) return true;
        control = socket;
        if (incoming) close(outbound);
        prefs.edit().putString("bt_watch", socket.getRemoteDevice().getAddress())
                .putBoolean("bt_reverse", reverse).apply();
        resetDial();
        Log.i(TAG, incoming ? "bt ready (watch initiated)" : "bt ready (phone initiated)");
        return true;
    }
    private synchronized void release(BluetoothSocket socket, boolean incoming, BtTransfer transfer) {
        if (socket == control) {
            transfer.stop();
            server.releaseBluetooth(socket);
            control = null;
            autoAfter = clock() + 8000;
            if (running) server.noteBtState(listener != null, "retry", "蓝牙连接已断开，正在重连。也可以手动选择手表。");
        } else if (!incoming && control == null) {
            resetDial();
            if (running) server.noteBtState(listener != null, "handshake", "已建立蓝牙通道，但未收到手表状态。请打开表端应用后重试。");
        }
    }
    private void handle(BluetoothSocket socket, boolean incoming) {
        BtTransfer transfer = new BtTransfer(ctx.getCacheDir(), server);
        try (BluetoothSocket s = socket) {
            if (!running || !allowed(s.getRemoteDevice())) return;
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            while (running) {
                ScheduledFuture<?> expiry = guard(s, control == s ? 28 : 12);
                try {
                    JSONObject h = BtWire.readFrame(in);
                    if (h == null || !running) break;
                    String kind = h.optString("t", "");
                    JSONObject result = new JSONObject().put("t", "res");
                    if ("ping".equals(kind)) {
                        result.put("ok", true);
                    } else if ("poll".equals(kind)) {
                        JSONObject st = h.optJSONObject("st");
                        if (st == null || !("recording".equals(st.optString("state")) ||
                                "idle".equals(st.optString("state")))) break;
                        if (!claim(s, incoming, st.optBoolean("btInbound"))) break;
                        result = server.acceptBtWatch(st, h.optLong("after", -1), s, incoming);
                        result.put("t", "res").put("chunk", BtTransfer.CHUNK);
                    } else if ("begin".equals(kind) && s == control) {
                        result = transfer.begin(h);
                    } else if ("chunk".equals(kind) && s == control) {
                        result = transfer.chunk(h, in);
                    } else if ("put".equals(kind)) {
                        // 兼容原版表端的文件通道。传输文件不能单独使手表显示在线。
                        String name = h.optString("name", "");
                        long size = h.optLong("size", -1);
                        if (size <= 0 || size > BtTransfer.LIMIT || !server.btNameAllowed(name)) break;
                        expiry.cancel(false);
                        expiry = guard(s, 240);
                        byte[] data = new byte[(int)size];
                        new DataInputStream(in).readFully(data);
                        result.put("ok", running && server.ingestBtFile(name, data));
                    } else {
                        break;
                    }
                    BtWire.writeFrame(out, result, null);
                } finally { expiry.cancel(false); }
            }
        } catch (Exception e) {
            if (running) Log.i(TAG, "bt session ended (" + e.getClass().getSimpleName() + ")");
        } finally {
            peers.remove(socket);
            release(socket, incoming, transfer);
        }
    }
}
