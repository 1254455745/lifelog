package com.zhenan.lifelog;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 行程记录 · watchOS SwiftUI 风格。
 * 结构：状态胶囊 → 大号等宽计时（rounded / semibold）→ 说明 → InsetGrouped 指标卡 → 同步脚注
 *       → borderedProminent 主按钮（胶囊）→ bordered 次按钮（胶囊）。
 * 圆屏安全区：全部水平居中；宽元素只放在屏幕中段，顶部/底部只放窄元素。
 */
public class MainActivity extends Activity {

    private View dot;
    private TextView pillText, timer, caption, syncLine;
    private TextView segVal, posVal, batVal;
    private TextView btnPrimary, btnSecondary;
    private LinearLayout pill, colPos;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private static final int REQ = 11;
    private static final int REQ_BT = 12;
    private int dynState = -1;
    private int tick = 0;
    private int battery = -1;
    private long syncMsgUntil = 0;
    private long permMsgUntil = 0;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 200);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawableResource(android.R.color.black);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
    }

    @Override protected void onResume() {
        super.onResume();
        // 打开应用即进入/维持待命；如果之前是开机后台降级待命，此时应用在前台，顺手升级成可录音的完整前台服务
        sendAction(RecService.state == RecService.STATE_IDLE ? RecService.ACTION_PROMOTE : RecService.ACTION_BOOT);
        dynState = -1;
        handler.post(ticker);
        // 蓝牙直连：Android 12+ 需要授予「附近的设备 / 蓝牙连接」权限；拒绝不影响录音和 Wi‑Fi 同步
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT); } catch (Exception ignored) { }
        }
    }

    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(ticker); }

    private int dp(float v) { return Sw.dp(this, v); }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(0, 0, 0, 0);
        root.setBackgroundColor(Sw.BG);

        // —— 状态胶囊（.capsule + 语义 tint）——
        pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(7), dp(3), dp(10), dp(3));
        pill.setBackground(Sw.capsule(this, Sw.CARD2));
        dot = Sw.dot(this, 5.5f, Sw.GRAY);
        pill.addView(dot, new LinearLayout.LayoutParams(dp(5.5f), dp(5.5f)));
        pillText = Sw.text(this, "未启动", 10.5f, Sw.LABEL2, 600);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
        plp.leftMargin = dp(4);
        pill.addView(pillText, plp);
        root.addView(pill, new LinearLayout.LayoutParams(-2, -2));

        // —— 大号计时（.system(size: 34, weight: .semibold, design: .rounded).monospacedDigit）——
        timer = Sw.digits(this, "00:00:00", 31, Sw.LABEL3, 600);
        timer.setLetterSpacing(0.015f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(1);
        root.addView(timer, lp);

        // —— 脚注说明（.footnote .secondary）——
        caption = Sw.text(this, "点下方按钮开始记录", 11, Sw.LABEL2, 400);
        caption.setSingleLine(true);
        lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(2);
        root.addView(caption, lp);

        // —— InsetGrouped 指标卡：一张圆角卡 + 发丝分隔线 ——
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setBackground(Sw.fill(this, Sw.CARD, 12));

        segVal = Sw.digits(this, "0", 14, Sw.LABEL, 600);
        LinearLayout colSeg = column(segVal, Sw.text(this, "分段", 8.5f, Sw.LABEL2, 400));
        Sw.tappable(colSeg);
        colSeg.setOnClickListener(v -> showSegsInfo());
        card.addView(colSeg, new LinearLayout.LayoutParams(0, -1, 1f));
        card.addView(divider(), dividerLp());

        posVal = Sw.digits(this, "0 ›", 14, Sw.BLUE, 600);
        colPos = column(posVal, Sw.text(this, "位置", 8.5f, Sw.LABEL2, 400));
        Sw.tappable(colPos);
        colPos.setOnClickListener(v -> startActivity(new Intent(this, LocationActivity.class)));
        card.addView(colPos, new LinearLayout.LayoutParams(0, -1, 1f));
        card.addView(divider(), dividerLp());

        batVal = Sw.digits(this, "--", 14, Sw.LABEL, 600);
        card.addView(column(batVal, Sw.text(this, "电量", 8.5f, Sw.LABEL2, 400)), new LinearLayout.LayoutParams(0, -1, 1f));

        lp = new LinearLayout.LayoutParams(dp(168), dp(38));
        lp.topMargin = dp(4);
        root.addView(card, lp);

        // —— 同步脚注（.caption2 .tertiary）——
        syncLine = Sw.text(this, "同步 · 尚未同步", 9.5f, Sw.LABEL3, 400);
        syncLine.setSingleLine(true);
        lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(3);
        root.addView(syncLine, lp);

        // —— 主按钮：.buttonStyle(.borderedProminent) + Capsule ——
        btnPrimary = Sw.text(this, "开始记录", 16.5f, Sw.LABEL, 600);
        btnPrimary.setBackground(Sw.capsule(this, Sw.GREEN));
        Sw.tappable(btnPrimary);
        btnPrimary.setOnClickListener(v -> onPrimary());
        lp = new LinearLayout.LayoutParams(dp(156), dp(38));
        lp.topMargin = dp(6);
        root.addView(btnPrimary, lp);

        // —— 次按钮：.buttonStyle(.bordered) + Capsule（.quaternarySystemFill 底）——
        btnSecondary = Sw.text(this, "立即同步", 11.5f, Sw.LABEL2, 500);
        btnSecondary.setBackground(Sw.capsule(this, Sw.FILL));
        Sw.tappable(btnSecondary);
        btnSecondary.setOnClickListener(v -> onSecondary());
        lp = new LinearLayout.LayoutParams(dp(122), dp(24));
        lp.topMargin = dp(3);
        root.addView(btnSecondary, lp);

        setContentView(root);
    }

    private void showSegsInfo() {
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Sw.CARD);
        box.setPadding(dp(38), dp(18), dp(38), dp(18));

        TextView title = Sw.text(this, "今日分段", 15.5f, Sw.LABEL, 600);
        box.addView(title);

        String msg = "录音每 15 分钟自动切成一段，今天共 " + RecService.todaySegs + " 段。\n\n"
                + "在手机或电脑的「录音」页点开任意一段，可播放、下载或总结。";
        TextView body = Sw.text(this, msg, 10.8f, Sw.LABEL2, 400);
        body.setLineSpacing(dp(1.6f), 1f);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = dp(7);
        box.addView(body, blp);

        // 圆屏底部安全区里的胶囊按钮：明显可点、文字居中
        final TextView ok = Sw.text(this, "知道了", 13.5f, Sw.LABEL, 600);
        ok.setBackground(Sw.capsule(this, Sw.BLUE));
        Sw.tappable(ok);
        ok.setOnClickListener(v -> dlg.dismiss());
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(dp(112), dp(33));
        olp.topMargin = dp(12);
        box.addView(ok, olp);

        dlg.setContentView(box);
        dlg.show();
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Sw.CARD));
            w.setDimAmount(0f);
        }
    }

    /** 指标列：VStack(spacing: 1) { value; label }，整列可点区域填满卡片高度。 */
    private LinearLayout column(TextView val, TextView lab) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER);
        c.addView(val);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(0.5f);
        c.addView(lab, lp);
        return c;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(Sw.SEP);
        return v;
    }

    private LinearLayout.LayoutParams dividerLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(0.5f), dp(16));
        lp.gravity = Gravity.CENTER_VERTICAL;
        return lp;
    }

    private boolean hasPerms() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPerms() {
        List<String> list = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) list.add(Manifest.permission.RECORD_AUDIO);
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) list.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) list.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) list.add(Manifest.permission.POST_NOTIFICATIONS);
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) list.add(Manifest.permission.BLUETOOTH_CONNECT);
        requestPermissions(list.toArray(new String[0]), REQ);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ) {
            if (hasPerms()) sendAction(RecService.ACTION_START);
            else permMsgUntil = System.currentTimeMillis() + 4000;
        }
    }

    private void sendAction(String action) {
        Intent i = new Intent(this, RecService.class).setAction(action);
        startForegroundService(i);
    }

    private void onPrimary() {
        int st = RecService.state;
        if (st == RecService.STATE_REC) {
            sendAction(RecService.ACTION_STOP_REC);
        } else {
            if (!hasPerms()) { requestPerms(); return; }
            sendAction(RecService.ACTION_START);
        }
        handler.postDelayed(this::refresh, 200);
    }

    private void onSecondary() {
        if (RecService.state == RecService.STATE_OFF) return;
        sendAction(RecService.ACTION_SYNC);
        syncMsgUntil = System.currentTimeMillis() + 2500;
    }

    private String hms(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }

    private void refresh() {
        tick++;
        if (tick % 5 == 0) readBattery();
        int st = RecService.state;
        dynState = st;
        long now = System.currentTimeMillis();

        // 状态胶囊：.tint 语义色 + 12% 填充
        if (st == RecService.STATE_REC) {
            pill.setBackground(Sw.capsule(this, 0x2630D158));
            Sw.recolorDot(dot, Sw.GREEN);
            pillText.setTextColor(Sw.GREEN);
            pillText.setText("录音中");
            float a = 0.35f + 0.65f * Math.abs(((now / 450) % 2) - 1f);
            dot.setAlpha(a);
        } else if (st == RecService.STATE_IDLE) {
            pill.setBackground(Sw.capsule(this, 0x26FFD60A));
            Sw.recolorDot(dot, Sw.YELLOW);
            dot.setAlpha(1f);
            pillText.setTextColor(Sw.YELLOW);
            pillText.setText("待机中");
        } else {
            pill.setBackground(Sw.capsule(this, Sw.CARD2));
            Sw.recolorDot(dot, Sw.GRAY);
            dot.setAlpha(1f);
            pillText.setTextColor(Sw.LABEL2);
            pillText.setText("未启动");
        }

        // 计时器
        if (st == RecService.STATE_REC) {
            timer.setTextColor(Sw.LABEL);
            timer.setText(hms(now - RecService.recStartedAt));
        } else {
            timer.setTextColor(Sw.LABEL3);
            timer.setText("00:00:00");
        }

        // 说明行：权限提示 > 正在同步 > 错误 > 普通说明
        String cap;
        int capColor = Sw.LABEL2;
        if (now < permMsgUntil) {
            cap = "需要麦克风和定位权限";
            capColor = Sw.YELLOW;
        } else if (now < syncMsgUntil) {
            cap = "正在同步…";
            capColor = Sw.YELLOW;
        } else if (st != RecService.STATE_OFF && RecService.lastError != null && !RecService.lastError.isEmpty()) {
            cap = RecService.lastError;
            capColor = Sw.ORANGE;
        } else if (st == RecService.STATE_REC) {
            cap = "录音时长 · 息屏也会继续";
        } else if (st == RecService.STATE_IDLE) {
            cap = "待机中 · 手机可远程开启";
        } else {
            cap = "点下方按钮开始记录";
        }
        caption.setText(cap);
        caption.setTextColor(capColor);

        // 指标卡
        int seg = st == RecService.STATE_REC ? RecService.segments + 1
                : (st == RecService.STATE_IDLE ? RecService.todaySegs : 0);
        segVal.setText(String.valueOf(seg));
        posVal.setText(RecService.points + " ›");
        String bat = (st != RecService.STATE_OFF && battery >= 0) ? battery + "%" : "--";
        batVal.setText(bat);

        // 同步脚注
        syncLine.setText("同步 · " + RecService.lastSync);

        // 按钮（borderedProminent：tint 实心 + primary 文字；bordered：tint 文字 + 淡填充）
        if (st == RecService.STATE_REC) {
            btnPrimary.setText("停止录音");
            btnPrimary.setBackground(Sw.capsule(this, Sw.RED));
            btnPrimary.setTextColor(Sw.LABEL);
            btnSecondary.setText("立即同步");
            btnSecondary.setBackground(Sw.capsule(this, 0x260A84FF));
            btnSecondary.setTextColor(Sw.BLUE);
        } else if (st == RecService.STATE_IDLE) {
            btnPrimary.setText("开始记录");
            btnPrimary.setBackground(Sw.capsule(this, Sw.GREEN));
            btnPrimary.setTextColor(Sw.LABEL);
            btnSecondary.setText("立即同步");
            btnSecondary.setBackground(Sw.capsule(this, 0x260A84FF));
            btnSecondary.setTextColor(Sw.BLUE);
        } else {
            btnPrimary.setText("开始记录");
            btnPrimary.setBackground(Sw.capsule(this, Sw.GREEN));
            btnPrimary.setTextColor(Sw.LABEL);
            btnSecondary.setText("立即同步");
            btnSecondary.setBackground(Sw.capsule(this, 0x1F787880));
            btnSecondary.setTextColor(Sw.LABEL3);
        }
    }

    private void readBattery() {
        try {
            Intent i = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) battery = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, battery);
        } catch (Exception ignored) { }
    }
}
