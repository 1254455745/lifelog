package com.zhenan.lifelogphone;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 手机定位记录：
 *  - 日常模式（默认）：只在手表正在录音时，把手机位置作为补充点记下来
 *    （手机 GPS/网络定位通常比手表准，用于补齐/细化轨迹）。
 *  - 全天模式（用户在 App 里开启「全天记录位置」）：一直低频记点；
 *    楼里、地下没有 GPS 时靠系统的网络定位（Wi-Fi + 基站）给出大致位置。
 * 只在 App 界面停留期间运行的旧限制仅适用于日常模式；全天模式由前台服务保活。
 */
public class PhoneLoc {
    private static final long WINDOW_MS = 60_000L;     // 择优窗口：取最近 1 分钟内最准的一次定位
    private static final long IDLE_MS = 5 * 60_000L;   // 原地不动时保底 5 分钟记一个点
    private static final float MOVE_M = 40f;           // 移动超过 40 米就记一个点
    private static final float MAX_ACC = 1500f;        // 误差超过 1.5 公里的纯基站点不记（录音中仍会补记）

    private final Context ctx;
    private final LocalServer server;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LocationManager lm;
    private boolean started = false;
    private volatile boolean allDay = false;

    private static final class Fix {
        final Location l;
        final long at;
        Fix(Location l, long at) { this.l = l; this.at = at; }
    }
    private final List<Fix> recent = new ArrayList<>();
    private long lastLogAt = 0;
    private long lastFixT = 0;
    private double lastLat = Double.NaN, lastLon = Double.NaN;
    private float lastAcc = -1f;

    private final LocationListener listener = new LocationListener() {
        @Override public void onLocationChanged(Location l) { onFix(l); }
        @Override public void onStatusChanged(String p, int s, Bundle b) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!started) return;
            maybeLog();
            handler.postDelayed(this, 3000);
        }
    };

    public PhoneLoc(Context c, LocalServer s) { ctx = c; server = s; }

    public boolean isAllDay() { return allDay; }

    /** 切换「全天记录位置」。开启后立即按全天模式开始定位。 */
    public synchronized void setAllDay(boolean on) {
        if (allDay == on) {
            if (on) start();
            return;
        }
        allDay = on;
        lastLogAt = 0;
        lastFixT = 0;
        lastLat = Double.NaN; lastLon = Double.NaN; lastAcc = -1f;
        recent.clear();
        if (on) start();
    }

    public synchronized void start() {
        if (started) return;
        boolean fine = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) return;
        try {
            lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            String[] provs = {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};
            for (String p : provs) {
                if (LocationManager.GPS_PROVIDER.equals(p) && !fine) continue;
                try {
                    if (!lm.isProviderEnabled(p)) continue;
                    // NETWORK：系统网络定位（Wi-Fi + 基站），室内、地铁站台也能给出大致位置
                    // PASSIVE：搭系统/其它应用已有定位的便车，几乎不额外耗电
                    long interval = LocationManager.GPS_PROVIDER.equals(p) ? 15_000L
                            : LocationManager.PASSIVE_PROVIDER.equals(p) ? 0L : 30_000L;
                    float dist = LocationManager.GPS_PROVIDER.equals(p) ? 10f : 0f;
                    lm.requestLocationUpdates(p, interval, dist, listener, Looper.getMainLooper());
                } catch (Exception ignored) { }
            }
            // 先用最近 5 分钟内的缓存定位，打开 App 立刻就能补一个点
            for (String p : fine ? new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}
                                 : new String[]{LocationManager.NETWORK_PROVIDER}) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l != null && System.currentTimeMillis() - l.getTime() <= 5 * 60 * 1000L) onFix(l);
                } catch (Exception ignored) { }
            }
            started = true;
            handler.post(tick);
        } catch (Exception e) {
            started = false;
        }
    }

    public synchronized void stop() {
        started = false;
        lastLogAt = 0;
        lastFixT = 0;
        lastLat = Double.NaN; lastLon = Double.NaN; lastAcc = -1f;
        recent.clear();
        handler.removeCallbacks(tick);
        if (lm != null) {
            try { lm.removeUpdates(listener); } catch (Exception ignored) { }
        }
        lm = null;
    }

    private void onFix(Location l) {
        if (l == null) return;
        if (l.getAccuracy() > 5000f) return;                 // 明显离谱的点直接丢
        long now = System.currentTimeMillis();
        if (!allDay) {
            recent.clear();
            recent.add(new Fix(l, now));
        } else {
            Iterator<Fix> it = recent.iterator();
            while (it.hasNext()) { if (now - it.next().at > WINDOW_MS) it.remove(); }
            recent.add(new Fix(l, now));
        }
        maybeLog();
    }

    /** 在最近的点里挑最准的一次（全天模式下网络点、GPS 点混在一起时不被差的覆盖）。 */
    private Fix bestFix() {
        Fix pick = null;
        for (Fix f : recent) if (pick == null || f.l.getAccuracy() < pick.l.getAccuracy()) pick = f;
        return pick;
    }

    private synchronized void maybeLog() {
        if (!started || recent.isEmpty()) return;
        long now = System.currentTimeMillis();
        Fix pick = bestFix();
        if (pick == null) return;
        if (now - pick.at > (allDay ? 15 * 60_000L : 120_000L)) return;   // 定位太旧就不传
        if (server == null) return;
        boolean watchRec = server.isWatchRecordingNow();
        if (!allDay && !watchRec) return;
        Location l = pick.l;
        double lat = l.getLatitude(), lon = l.getLongitude();
        float acc = l.getAccuracy();

        if (allDay) {
            if (now - lastLogAt < 10_000L) return;
            if (acc > MAX_ACC && !watchRec) return;
            float dist = Float.MAX_VALUE;
            if (!Double.isNaN(lastLat)) {
                float[] d = new float[1];
                Location.distanceBetween(lastLat, lastLon, lat, lon, d);
                dist = d[0];
            }
            boolean newFix = l.getTime() != lastFixT;
            boolean moved = dist >= MOVE_M;
            boolean sharper = lastAcc > 0 && acc > 0 && acc < lastAcc * 0.55f && dist < 300f;
            boolean idleDue = now - lastLogAt >= IDLE_MS;
            if (!newFix) { if (!idleDue) return; }
            else if (!moved && !sharper && !idleDue) return;
            lastFixT = l.getTime();
            lastLogAt = now; lastLat = lat; lastLon = lon; lastAcc = acc;
            server.recordPhoneLocation(lat, lon, acc, l.getProvider(), l.getTime());
            return;
        }

        // 日常模式：手表录音期间顺手补点（最多约 8 秒一个点，原地不动 10 分钟留一个）
        if (now - lastLogAt < 8_000L) return;
        if (!Double.isNaN(lastLat)) {
            float[] d = new float[1];
            Location.distanceBetween(lastLat, lastLon, lat, lon, d);
            if (d[0] < 12f && now - lastLogAt < 10 * 60_000L) return;
        }
        lastLogAt = now; lastLat = lat; lastLon = lon; lastAcc = acc;
        server.recordPhoneLocation(lat, lon, acc, l.getProvider(), l.getTime());
    }
}
