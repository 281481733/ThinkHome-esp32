package com.thinkhome.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** 轻量矢量图标：用 Canvas 直接画线/面，不依赖 drawable 资源 */
final class Icons extends View {
    static final int HOME = 1, ROOMS = 2, SCENES = 3, SETTINGS = 4;
    static final int ENV = 11, LIGHT = 12, HVAC = 13, CURTAIN = 14, DEVICE = 15;
    static final int HEART = 16, AC = 17, METER = 18, MUSIC = 19, POWER = 20, LOCK = 21, PANEL = 22, OFFLINE = 23;

    private final int type;
    private int color;
    private boolean filled;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    Icons(Context c, int type, int color) {
        super(c);
        this.type = type;
        this.color = color;
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
    }

    void setColor(int col) {
        if (color != col) {
            color = col;
            invalidate();
        }
    }

    void setFilled(boolean f) {
        if (filled != f) {
            filled = f;
            invalidate();
        }
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec), h = MeasureSpec.getSize(hSpec);
        int s = Math.min(w, h);
        if (s <= 0) s = Ui.dp(getContext(), 24);
        setMeasuredDimension(s, s);
    }

    @Override protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        float s = Math.min(w, h);
        float ox = (w - s) / 2f, oy = (h - s) / 2f;
        cv.save();
        cv.translate(ox, oy);
        cv.scale(s, s);
        p.setColor(color);
        p.setStrokeWidth(0.075f);

        switch (type) {
            case HOME: {
                p.setStyle(Paint.Style.STROKE);
                Path r = new Path();
                r.moveTo(0.14f, 0.46f);
                r.lineTo(0.5f, 0.14f);
                r.lineTo(0.86f, 0.46f);
                cv.drawPath(r, p);
                Path b = new Path();
                b.moveTo(0.24f, 0.44f);
                b.lineTo(0.24f, 0.84f);
                b.lineTo(0.76f, 0.84f);
                b.lineTo(0.76f, 0.44f);
                cv.drawPath(b, p);
                p.setStyle(Paint.Style.FILL);
                RectF door = new RectF(0.42f, 0.58f, 0.58f, 0.84f);
                cv.drawRoundRect(door, 0.03f, 0.03f, p);
                break;
            }
            case ROOMS: {
                p.setStyle(Paint.Style.STROKE);
                float[] xs = {0.15f, 0.55f}, ys = {0.15f, 0.55f};
                for (float x : xs) for (float y : ys) {
                    RectF rf = new RectF(x, y, x + 0.3f, y + 0.3f);
                    cv.drawRoundRect(rf, 0.07f, 0.07f, p);
                }
                break;
            }
            case SCENES: {
                p.setStyle(Paint.Style.STROKE);
                cv.drawRoundRect(new RectF(0.14f, 0.14f, 0.86f, 0.86f), 0.18f, 0.18f, p);
                p.setStyle(Paint.Style.FILL);
                Path t = new Path();
                t.moveTo(0.41f, 0.33f);
                t.lineTo(0.70f, 0.50f);
                t.lineTo(0.41f, 0.67f);
                t.close();
                cv.drawPath(t, p);
                break;
            }
            case SETTINGS: {
                p.setStyle(Paint.Style.STROKE);
                float[] ys = {0.28f, 0.50f, 0.72f};
                float[] kx = {0.68f, 0.36f, 0.60f};
                for (int i = 0; i < 3; i++) {
                    cv.drawLine(0.14f, ys[i], 0.86f, ys[i], p);
                    p.setStyle(Paint.Style.FILL);
                    cv.drawCircle(kx[i], ys[i], 0.085f, p);
                    p.setStyle(Paint.Style.STROKE);
                }
                break;
            }
            case ENV: { // 温度计
                p.setStyle(Paint.Style.STROKE);
                cv.drawLine(0.5f, 0.16f, 0.5f, 0.60f, p);
                cv.drawRoundRect(new RectF(0.37f, 0.10f, 0.63f, 0.64f), 0.13f, 0.13f, p);
                p.setStyle(Paint.Style.FILL);
                cv.drawCircle(0.5f, 0.74f, 0.17f, p);
                break;
            }
            case LIGHT: { // 灯泡
                p.setStyle(filled ? Paint.Style.FILL : Paint.Style.STROKE);
                cv.drawCircle(0.5f, 0.40f, 0.27f, p);
                p.setStyle(Paint.Style.FILL);
                cv.drawRoundRect(new RectF(0.39f, 0.66f, 0.61f, 0.74f), 0.03f, 0.03f, p);
                cv.drawRoundRect(new RectF(0.43f, 0.78f, 0.57f, 0.86f), 0.03f, 0.03f, p);
                break;
            }
            case HVAC: { // 雪花
                p.setStyle(Paint.Style.STROKE);
                for (int i = 0; i < 3; i++) {
                    double a = Math.PI / 3 * i;
                    float dx = (float) Math.cos(a) * 0.36f, dy = (float) Math.sin(a) * 0.36f;
                    cv.drawLine(0.5f - dx, 0.5f - dy, 0.5f + dx, 0.5f + dy, p);
                }
                for (int i = 0; i < 6; i++) {
                    double a = Math.PI / 3 * i + Math.PI / 6;
                    float px = 0.5f + (float) Math.cos(a) * 0.14f, py = 0.5f + (float) Math.sin(a) * 0.14f;
                    float qx = 0.5f + (float) Math.cos(a) * 0.26f, qy = 0.5f + (float) Math.sin(a) * 0.26f;
                    cv.drawLine(px, py, qx, qy, p);
                }
                break;
            }
            case CURTAIN: {
                p.setStyle(Paint.Style.STROKE);
                cv.drawLine(0.12f, 0.16f, 0.88f, 0.16f, p);
                p.setStyle(filled ? Paint.Style.FILL : Paint.Style.STROKE);
                cv.drawRoundRect(new RectF(0.18f, 0.24f, 0.45f, 0.86f), 0.06f, 0.06f, p);
                cv.drawRoundRect(new RectF(0.55f, 0.24f, 0.82f, 0.86f), 0.06f, 0.06f, p);
                break;
            }
            case DEVICE: {
                p.setStyle(Paint.Style.STROKE);
                cv.drawRoundRect(new RectF(0.18f, 0.14f, 0.82f, 0.86f), 0.12f, 0.12f, p);
                p.setStyle(Paint.Style.FILL);
                cv.drawRoundRect(new RectF(0.32f, 0.30f, 0.68f, 0.42f), 0.04f, 0.04f, p);
                cv.drawCircle(0.36f, 0.64f, 0.055f, p);
                cv.drawCircle(0.52f, 0.64f, 0.055f, p);
                break;
            }
            case HEART: {
                Path hp = new Path();
                hp.moveTo(0.5f, 0.84f);
                hp.cubicTo(0.08f, 0.56f, 0.12f, 0.18f, 0.36f, 0.18f);
                hp.cubicTo(0.45f, 0.18f, 0.50f, 0.26f, 0.50f, 0.32f);
                hp.cubicTo(0.50f, 0.26f, 0.55f, 0.18f, 0.64f, 0.18f);
                hp.cubicTo(0.88f, 0.18f, 0.92f, 0.56f, 0.50f, 0.84f);
                hp.close();
                if (filled) {
                    p.setStyle(Paint.Style.FILL);
                    cv.drawPath(hp, p);
                } else {
                    p.setStyle(Paint.Style.STROKE);
                    cv.drawPath(hp, p);
                }
                break;
            }
            case AC: {
                p.setStyle(Paint.Style.STROKE);
                cv.drawRoundRect(new RectF(0.12f, 0.24f, 0.88f, 0.62f), 0.11f, 0.11f, p);
                p.setStyle(Paint.Style.FILL);
                cv.drawRoundRect(new RectF(0.24f, 0.50f, 0.76f, 0.54f), 0.02f, 0.02f, p);
                p.setStyle(Paint.Style.STROKE);
                cv.drawLine(0.30f, 0.76f, 0.36f, 0.70f, p);
                cv.drawLine(0.50f, 0.78f, 0.50f, 0.70f, p);
                cv.drawLine(0.70f, 0.76f, 0.64f, 0.70f, p);
                break;
            }
            case METER: {
                p.setStyle(Paint.Style.FILL);
                Path b = new Path();
                b.moveTo(0.56f, 0.10f);
                b.lineTo(0.24f, 0.54f);
                b.lineTo(0.46f, 0.54f);
                b.lineTo(0.40f, 0.90f);
                b.lineTo(0.76f, 0.44f);
                b.lineTo(0.53f, 0.44f);
                b.close();
                cv.drawPath(b, p);
                break;
            }
            case MUSIC: {
                p.setStyle(Paint.Style.STROKE);
                cv.drawLine(0.40f, 0.28f, 0.76f, 0.22f, p);
                cv.drawLine(0.40f, 0.28f, 0.40f, 0.68f, p);
                cv.drawLine(0.76f, 0.22f, 0.76f, 0.62f, p);
                p.setStyle(Paint.Style.FILL);
                cv.drawOval(new RectF(0.24f, 0.60f, 0.44f, 0.78f), p);
                cv.drawOval(new RectF(0.60f, 0.54f, 0.80f, 0.72f), p);
                break;
            }
            case POWER: {
                p.setStyle(Paint.Style.STROKE);
                cv.drawArc(new RectF(0.16f, 0.20f, 0.84f, 0.88f), -55, 290, false, p);
                cv.drawLine(0.5f, 0.12f, 0.5f, 0.48f, p);
                break;
            }
            case LOCK: {
                p.setStyle(Paint.Style.STROKE);
                cv.drawArc(new RectF(0.30f, 0.12f, 0.70f, 0.58f), 180, 180, false, p);
                p.setStyle(Paint.Style.FILL);
                cv.drawRoundRect(new RectF(0.20f, 0.44f, 0.80f, 0.86f), 0.08f, 0.08f, p);
                break;
            }
            case OFFLINE: { // 离线：感叹号圆环
                p.setStyle(Paint.Style.STROKE);
                cv.drawCircle(0.5f, 0.5f, 0.36f, p);
                cv.drawLine(0.5f, 0.28f, 0.5f, 0.56f, p);
                p.setStyle(Paint.Style.FILL);
                cv.drawCircle(0.5f, 0.72f, 0.055f, p);
                break;
            }
            case PANEL:
            default: {
                p.setStyle(Paint.Style.STROKE);
                cv.drawRoundRect(new RectF(0.24f, 0.10f, 0.76f, 0.90f), 0.12f, 0.12f, p);
                p.setStyle(Paint.Style.FILL);
                float[] xs = {0.38f, 0.62f}, ys = {0.32f, 0.50f, 0.68f};
                for (float x : xs) for (float y : ys) cv.drawCircle(x, y, 0.05f, p);
                break;
            }
        }
        cv.restore();
    }
}
