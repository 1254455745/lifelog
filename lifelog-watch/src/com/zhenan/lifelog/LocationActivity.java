package com.zhenan.lifelog;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 位置页 · watchOS SwiftUI 风格：标题 → 圆形轨迹卡（Map 圆形容器）→ 最近位置 → 脚注 → 返回胶囊按钮。
 * 点首页「位置」指标进入。
 */
public class LocationActivity extends Activity {

    private TextView tvTitle, tvMain, tvSub, btnBack;
    private TrackView track;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<float[]> pts = new ArrayList<>();   // lat, lon, t, acc
    private long lastRefresh = 0;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            loadPoints();
            handler.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawableResource(android.R.color.black);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int dp = Sw.dp(this, 1);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(0, 11 * dp, 0, 6 * dp);
        root.setBackgroundColor(Sw.BG);

        // 导航标题（.headline）
        tvTitle = Sw.text(this, "今日位置", 14, Sw.LABEL, 600);
        root.addView(tvTitle);

        // 圆形地图卡（clipShape(Circle())）
        track = new TrackView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(92 * dp, 92 * dp);
        lp.topMargin = 5 * dp;
        root.addView(track, lp);

        // 最近位置（.subheadline .semibold）
        tvMain = Sw.text(this, "还没有定位点", 13.5f, Sw.LABEL, 600);
        tvMain.setSingleLine(true);
        lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = 6 * dp;
        root.addView(tvMain, lp);

        // 说明（.footnote .secondary，两行居中）
        tvSub = Sw.text(this, "", 10, Sw.LABEL2, 400);
        tvSub.setMaxLines(2);
        tvSub.setLineSpacing(1.5f * dp, 1f);
        lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = 3 * dp;
        root.addView(tvSub, lp);

        // 返回：.buttonStyle(.bordered) + Capsule
        btnBack = Sw.text(this, "返回", 13, Sw.LABEL, 500);
        btnBack.setBackground(Sw.capsule(this, Sw.FILL));
        Sw.tappable(btnBack);
        btnBack.setOnClickListener(v -> finish());
        lp = new LinearLayout.LayoutParams(100 * dp, 30 * dp);
        lp.topMargin = 7 * dp;
        root.addView(btnBack, lp);

        setContentView(root);
        loadPoints();
    }

    @Override protected void onResume() { super.onResume(); handler.post(ticker); }
    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(ticker); }

    private void loadPoints() {
        long now = System.currentTimeMillis();
        if (now - lastRefresh < 900) return;
        lastRefresh = now;
        pts.clear();
        Set<Long> seenT = new HashSet<>();
        try {
            File base = getExternalFilesDir(null);
            File locDir = new File(base, "loc");
            File f = new File(locDir, "loc.jsonl");
            if (f.exists()) {
                Calendar c = Calendar.getInstance();
                c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
                long dayStart = c.getTimeInMillis();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        try {
                            JSONObject o = new JSONObject(line);
                            String src = o.optString("src");
                            if ("hb".equals(src) || "ev".equals(src)) continue;
                            long t = o.optLong("t");
                            if (t < dayStart) continue;
                            double lat = o.optDouble("lat", 0), lon = o.optDouble("lon", 0);
                            if (lat == 0 && lon == 0) continue;
                            if (!seenT.add(t)) continue;
                            pts.add(new float[]{(float) lat, (float) lon, (float) t, (float) o.optDouble("acc", 0), 0});
                        } catch (Exception ignored) { }
                    }
                }
                // 从 Mac 拉回的合并轨迹（含手机补充的点；手表自己没定位时也能看到）
                File rf = new File(locDir, "remote.json");
                if (rf.exists()) {
                    try {
                        StringBuilder sb = new StringBuilder();
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(rf), StandardCharsets.UTF_8))) {
                            String line; while ((line = br.readLine()) != null) sb.append(line);
                        }
                        JSONArray arr = new JSONObject(sb.toString()).optJSONArray("points");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONArray p = arr.optJSONArray(i);
                                if (p == null || p.length() < 3) continue;
                                long t = p.optLong(0);
                                if (t < dayStart) continue;
                                double lat = p.optDouble(1), lon = p.optDouble(2);
                                if (lat == 0 && lon == 0) continue;
                                if (seenT.contains(t)) continue;
                                seenT.add(t);
                                pts.add(new float[]{(float) lat, (float) lon, (float) t, (float) p.optDouble(3, 0), p.optLong(4) > 0 ? 1 : 0});
                            }
                        }
                    } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) { }
        pts.sort((a, b) -> Float.compare(a[2], b[2]));
        int phoneN = 0;
        for (float[] p : pts) if (p.length > 4 && p[4] > 0) phoneN++;

        if (pts.isEmpty()) {
            tvMain.setText("还没有定位点");
            String ls = RecService.locStatus;
            if (ls != null && !ls.isEmpty()) {
                tvSub.setText(ls);
                tvSub.setTextColor(Sw.YELLOW);
            } else {
                tvSub.setText("手表室内卫星信号弱，手机打开 App 时会补充定位\n到窗边或户外会自动记下位置");
                tvSub.setTextColor(Sw.LABEL2);
            }
        } else {
            float[] last = pts.get(pts.size() - 1);
            tvMain.setText("最近 " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date((long) last[2])) + " · " + String.format(Locale.US, "%.4f, %.4f", last[0], last[1]));
            String acc = last[3] > 0 ? " · 精度 ±" + Math.round(last[3]) + " 米" : "";
            tvSub.setText("今日 " + pts.size() + " 个位置点" + (phoneN > 0 ? "（手机 " + phoneN + "）" : "") + acc);
            tvSub.setTextColor(Sw.LABEL2);
        }
        track.update(pts);
        track.pulse = (int) ((System.currentTimeMillis() / 450) % 2);
    }

    /** 圆形轨迹卡：SwiftUI 语义色 — 卡片底 #1C1C1E、同心环 separator、轨迹 systemGreen、最新点白色 + 绿色光环。 */
    static class TrackView extends View {
        private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pRing = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pHair = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pLine = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pDot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pPhone = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pLast = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
        private List<float[]> data = new ArrayList<>();
        int pulse = 0;

        TrackView(Context c) {
            super(c);
            pBg.setColor(0xFF1C1C1E);                 // secondarySystemGroupedBackground
            pRing.setColor(0xFF38383A);               // separator
            pRing.setStyle(Paint.Style.STROKE);
            pRing.setStrokeWidth(dp(1f));
            pHair.setColor(0x1FFFFFFF);
            pHair.setStyle(Paint.Style.STROKE);
            pHair.setStrokeWidth(dp(0.5f));
            pLine.setColor(0xFF30D158);               // systemGreen
            pLine.setStyle(Paint.Style.STROKE);
            pLine.setStrokeWidth(dp(2f));
            pLine.setStrokeCap(Paint.Cap.ROUND);
            pLine.setStrokeJoin(Paint.Join.ROUND);
            pDot.setColor(0xFF30D158);
            pPhone.setColor(0xFF0A84FF);                  // 手机补充的点用蓝色
            pLast.setColor(0xFFFFFFFF);
            pHalo.setColor(0xFF30D158);
            pText.setColor(0x4DEBEBF5);               // tertiaryLabel
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setTextSize(dp(10f));
            pText.setTypeface(Sw.tf(500));
        }

        private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

        void update(List<float[]> pts) {
            data = new ArrayList<>(pts);
            invalidate();
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f;
            cv.drawCircle(cx, cy, r - dp(1f), pBg);
            cv.drawCircle(cx, cy, r - dp(1f), pRing);
            cv.drawCircle(cx, cy, r * 0.66f, pHair);
            cv.drawCircle(cx, cy, r * 0.33f, pHair);
            cv.drawLine(cx - r + dp(4f), cy, cx + r - dp(4f), cy, pHair);
            cv.drawLine(cx, cy - r + dp(4f), cx, cy + r - dp(4f), pHair);

            if (data.isEmpty()) {
                cv.drawText("暂无轨迹", cx, cy + dp(3.5f), pText);
                return;
            }
            float minLat = data.get(0)[0], maxLat = minLat, minLon = data.get(0)[1], maxLon = minLon;
            for (float[] p : data) {
                minLat = Math.min(minLat, p[0]); maxLat = Math.max(maxLat, p[0]);
                minLon = Math.min(minLon, p[1]); maxLon = Math.max(maxLon, p[1]);
            }
            double cosLat = Math.cos(Math.toRadians((minLat + maxLat) / 2.0));
            float spanX = (float) ((maxLon - minLon) * cosLat);
            float spanY = maxLat - minLat;
            float span = Math.max(spanX, spanY);
            float scale = span < 1e-6f ? 0f : (r * 0.60f) / (span / 2f);
            float midLat = (minLat + maxLat) / 2f, midLon = (minLon + maxLon) / 2f;
            float[] sx = new float[data.size()], sy = new float[data.size()];
            for (int i = 0; i < data.size(); i++) {
                float[] p = data.get(i);
                sx[i] = cx + (float) ((p[1] - midLon) * cosLat) * scale;
                sy[i] = cy - (p[0] - midLat) * scale;
            }
            if (data.size() > 1) {
                for (int i = 1; i < data.size(); i++) cv.drawLine(sx[i - 1], sy[i - 1], sx[i], sy[i], pLine);
            }
            for (int i = 0; i < data.size(); i++) {
                float[] p = data.get(i);
                cv.drawCircle(sx[i], sy[i], dp(1.6f), (p.length > 4 && p[4] > 0) ? pPhone : pDot);
            }
            int n = data.size() - 1;
            float[] lp = data.get(n);
            boolean lastPhone = lp.length > 4 && lp[4] > 0;
            if (pulse == 1) {
                pHalo.setColor(lastPhone ? 0xFF0A84FF : 0xFF30D158);
                pHalo.setAlpha(0x44);
                cv.drawCircle(sx[n], sy[n], dp(5.2f), pHalo);
            }
            cv.drawCircle(sx[n], sy[n], dp(3.2f), pLast);
            cv.drawCircle(sx[n], sy[n], dp(1.6f), lastPhone ? pPhone : pDot);
        }
    }
}
