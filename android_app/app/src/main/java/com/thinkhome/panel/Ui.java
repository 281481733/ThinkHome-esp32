package com.thinkhome.panel;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/** 统一的配色、圆角卡片/胶囊按钮/水波纹与布局小工具 */
final class Ui {
    static final int BG = 0xFFF4F6FA, CARD = 0xFFFFFFFF, LINE = 0xFFE5E9F0, TEXT = 0xFF1F2329, SUB = 0xFF5F6672, MUTED = 0xFF9AA1AB;
    static final int PRIMARY = 0xFF1E5AA8, PRIMARY_D = 0xFF143F7A, ACCENT = 0xFF2E8BFF, BLUE_LINE = 0xFFB9D2FF;
    static final int ON = 0xFF1B7F3B, ONBG = 0xFFE8F5E9, ONLINE = 0xFF8ED3A0;
    static final int OFF = 0xFF6F7783, OFFBG = 0xFFF2F4F7;
    static final int DANGER = 0xFFC0392B, DANGERBG = 0xFFFDECEA, WARN = 0xFFB26B00, WARNBG = 0xFFFFF4E0;
    static final int SOFT = 0xFFEAF2FE, CHIPBG = 0xFFF0F3F7;
    static final int RIP = 0x332E8BFF, RIP_W = 0x55FFFFFF;

    private Ui() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable gd(Context c, int fill, float radiusDp, float strokeDp, int strokeCol) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        if (strokeDp > 0) g.setStroke(Math.max(1, dp(c, strokeDp)), strokeCol);
        return g;
    }

    static Drawable rip(Context c, Drawable content, int color) {
        return new RippleDrawable(ColorStateList.valueOf(color), content, null);
    }

    static TextView tv(Context c, CharSequence s, float sizeSp, int col, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sizeSp);
        t.setTextColor(col);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setIncludeFontPadding(false);
        return t;
    }

    /** 可点击的圆角按钮（TextView + 水波纹） */
    static TextView btn(Context c, CharSequence s, float sizeSp, int fill, int fg, float radiusDp,
                        float strokeDp, int strokeCol, int padH, int padV, boolean bold, int ripCol) {
        TextView t = tv(c, s, sizeSp, fg, bold);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, padH), dp(c, padV), dp(c, padH), dp(c, padV));
        t.setBackground(rip(c, gd(c, fill, radiusDp, strokeDp, strokeCol), ripCol));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    static void restyle(Context c, TextView t, int fill, int fg, float radiusDp, float strokeDp, int strokeCol, int ripCol) {
        t.setTextColor(fg);
        t.setBackground(rip(c, gd(c, fill, radiusDp, strokeDp, strokeCol), ripCol));
    }

    static LinearLayout.LayoutParams full(Context c, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, topDp);
        return lp;
    }

    /** 横向等分：weight 权重，leftMargin 起点间距 */
    static LinearLayout.LayoutParams weight(float w, Context c, int startDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.setMarginStart(dp(c, startDp));
        return lp;
    }

    static void rowChild(LinearLayout parent, View child, int startDp, int endDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(parent.getContext(), startDp));
        lp.setMarginEnd(dp(parent.getContext(), endDp));
        parent.addView(child, lp);
    }

    static SeekBar seek(Context c, int max, int progress) {
        SeekBar s = new SeekBar(c);
        s.setMax(Math.max(1, max));
        s.setProgress(Math.max(0, Math.min(max, progress)));
        s.setProgressTintList(ColorStateList.valueOf(ACCENT));
        s.setThumbTintList(ColorStateList.valueOf(ACCENT));
        s.setProgressBackgroundTintList(ColorStateList.valueOf(0xFFD5DBE4));
        return s;
    }

    abstract static class SeekL implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar s) {}
        @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {}
        @Override public void onStopTrackingTouch(SeekBar s) {}
    }
}
