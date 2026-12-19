package com.locallens.translate;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 程序化 UI 小工具：尺寸换算、配色、圆角背景、常用控件工厂（无 Compose/Gradle）。 */
final class Ui {
    static final int COLOR_BG = Color.WHITE;
    static final int COLOR_TEXT = Color.rgb(0x1F, 0x1F, 0x1F);
    static final int COLOR_MUTED = Color.rgb(0x75, 0x75, 0x75);
    static final int COLOR_ACCENT = Color.rgb(0x1A, 0x73, 0xE8); // 主蓝
    static final int COLOR_PANEL = Color.rgb(0xF1, 0xF3, 0xF4);
    static final int COLOR_DIVIDER = Color.rgb(0xE0, 0xE0, 0xE0);

    private Ui() {}

    static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable rounded(int fillColor, float radiusDp, Context ctx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(ctx, radiusDp));
        return d;
    }

    static GradientDrawable oval(int fillColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fillColor);
        return d;
    }

    static TextView text(Context ctx, String s, float sizeSp, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        return tv;
    }

    /** 扁平文字按钮（粘贴/清空/复制等次要操作）。 */
    static Button textButton(Context ctx, String s) {
        Button b = new Button(ctx);
        b.setText(s);
        b.setTextSize(14);
        b.setTextColor(COLOR_ACCENT);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setAllCaps(false);
        b.setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6));
        return b;
    }

    /** 胶囊小按钮（切换类操作），selected 时蓝底白字。 */
    static Button chip(Context ctx, String s, boolean selected) {
        Button b = new Button(ctx);
        b.setText(s);
        b.setTextSize(13);
        b.setAllCaps(false);
        styleChip(ctx, b, selected);
        b.setPadding(dp(ctx, 14), dp(ctx, 4), dp(ctx, 14), dp(ctx, 4));
        return b;
    }

    static void styleChip(Context ctx, Button b, boolean selected) {
        if (selected) {
            b.setBackground(rounded(COLOR_ACCENT, 16, ctx));
            b.setTextColor(Color.WHITE);
        } else {
            b.setBackground(rounded(COLOR_PANEL, 16, ctx));
            b.setTextColor(COLOR_TEXT);
        }
    }

    static LinearLayout row(Context ctx) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.HORIZONTAL);
        ll.setGravity(Gravity.CENTER_VERTICAL);
        return ll;
    }

    static LinearLayout column(Context ctx) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.VERTICAL);
        return ll;
    }

    static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, w);
    }
}
