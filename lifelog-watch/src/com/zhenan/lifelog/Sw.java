package com.zhenan.lifelog;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.TextView;

/**
 * SwiftUI 风格的基础样式工具：语义色（Dark）、SF 风格字重、圆角/胶囊、按压反馈。
 * 名字与数值尽量对齐 SwiftUI 的 Color / Font / ShapeStyle。
 */
final class Sw {
    private Sw() {}

    // —— SwiftUI 语义色（Dark）——
    static final int BG = 0xFF000000;        // systemGroupedBackground
    static final int CARD = 0xFF1C1C1E;      // secondarySystemGroupedBackground
    static final int CARD2 = 0xFF2C2C2E;     // tertiarySystemGroupedBackground
    static final int SEP = 0xFF38383A;       // separator
    static final int LABEL = 0xFFFFFFFF;     // primary label
    static final int LABEL2 = 0x99EBEBF5;    // secondaryLabel (60%)
    static final int LABEL3 = 0x4DEBEBF5;    // tertiaryLabel (30%)
    static final int FILL = 0x33787880;      // quaternarySystemFill (bordered button 底)
    static final int GREEN = 0xFF30D158;     // systemGreen
    static final int RED = 0xFFFF453A;       // systemRed
    static final int BLUE = 0xFF0A84FF;      // systemBlue
    static final int YELLOW = 0xFFFFD60A;    // systemYellow
    static final int ORANGE = 0xFFFF9F0A;    // systemOrange
    static final int GRAY = 0xFF8E8E93;      // systemGray

    static int dp(Context c, float v) {
        return Math.round(c.getResources().getDisplayMetrics().density * v);
    }

    static GradientDrawable fill(Context c, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    /** Capsule() */
    static GradientDrawable capsule(Context c, int color) {
        return fill(c, color, 999);
    }

    /** .ultraThinMaterial 感的半透明容器：淡填充 + 1px 高光描边 */
    static GradientDrawable material(Context c, int fillColor, float radiusDp) {
        GradientDrawable g = fill(c, fillColor, radiusDp);
        g.setStroke(Math.max(1, dp(c, 0.5f)), 0x1FFFFFFF);
        return g;
    }

    static View dot(Context c, float sizeDp, int color) {
        View v = new View(c);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        v.setBackground(g);
        return v;
    }

    static void recolorDot(View v, int color) {
        if (v.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) v.getBackground()).setColor(color);
        }
    }

    /** SF 风格字重：400 Regular / 500 Medium / 600 Semibold / 700 Bold */
    static Typeface tf(int weight) {
        return Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), weight, false);
    }

    /** SF 风格文字：weight 400/500/600/700 */
    static TextView text(Context c, String s, float sp, int color, int weight) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(tf(weight));
        return t;
    }

    /** 等宽数字（.monospacedDigit()） */
    static TextView digits(Context c, String s, float sp, int color, int weight) {
        TextView t = text(c, s, sp, color, weight);
        t.setFontFeatureSettings("tnum");
        return t;
    }

    /** SwiftUI 按钮的按压缩放反馈（不拦截点击，OnClickListener 仍会触发）。 */
    static void tappable(View v) {
        v.setClickable(true);
        v.setFocusable(true);
        v.setOnTouchListener((view, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                view.animate().cancel();
                view.animate().scaleX(0.955f).scaleY(0.955f).setDuration(90).start();
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                view.animate().cancel();
                view.animate().scaleX(1f).scaleY(1f).setDuration(200).start();
            }
            return false;
        });
    }
}
