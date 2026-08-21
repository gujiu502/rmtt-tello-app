package com.rmtt.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/** 电池符号 + 百分比（颜色分级：>50绿 21-50橙 <=20红） */
public class BatteryView extends View {

    private int pct = -1;
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    public BatteryView(Context ctx) {
        super(ctx);
        outline.setColor(0xE6FFFFFF);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(2.5f);
        text.setColor(Color.WHITE);
        text.setTextSize(30f);
        text.setFakeBoldText(true);
        text.setTextAlign(Paint.Align.LEFT);
    }

    public void setBattery(int p) {
        if (p != pct) { pct = p; invalidate(); }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float h = getHeight();
        float iconW = h * 1.9f;
        float bodyL = 0, bodyT = h * 0.18f, bodyB = h * 0.82f, bodyR = iconW - h * 0.22f;

        RectF body = new RectF(bodyL, bodyT, bodyR, bodyB);
        canvas.drawRoundRect(body, h * 0.12f, h * 0.12f, outline);
        // 正极凸头
        RectF nub = new RectF(bodyR + 1, h * 0.36f, iconW, h * 0.64f);
        canvas.drawRoundRect(nub, h * 0.06f, h * 0.06f, outline);

        if (pct >= 0) {
            float pad = h * 0.10f;
            float w = (bodyR - bodyL - pad * 2) * Math.max(0, Math.min(100, pct)) / 100f;
            fill.setColor(pct > 50 ? 0xFF3DDC84 : pct > 20 ? 0xFFFFB020 : 0xFFFF4560);
            RectF fr = new RectF(bodyL + pad, bodyT + pad, bodyL + pad + w, bodyB - pad);
            canvas.drawRoundRect(fr, h * 0.06f, h * 0.06f, fill);
            canvas.drawText((pct > 100 ? 100 : pct) + "%", iconW + dp(5), h * 0.78f, text);
        } else {
            canvas.drawText("--%", iconW + dp(5), h * 0.78f, text);
        }
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }
}
