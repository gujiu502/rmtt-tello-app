package com.rmtt.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * 姿态仪表盘（人工地平仪）：外圈刻度 + 天地分色 + 俯仰/横滚/偏航数字。
 */
public class AttitudeIndicator extends View {

    private float pitch = 0, roll = 0, yaw = 0;
    private float stateAge = -1;

    private final Paint skyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gndPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint numPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();

    public AttitudeIndicator(Context ctx) {
        super(ctx);
        skyPaint.setColor(0xB32E86C8);
        gndPaint.setColor(0xB38A5A2B);
        linePaint.setColor(Color.WHITE);
        linePaint.setStrokeWidth(2.5f);
        ringPaint.setColor(0xAAFFFFFF);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2f);
        textPaint.setColor(0xCCFFFFFF);
        textPaint.setTextSize(22f);
        textPaint.setTextAlign(Paint.Align.CENTER);
        numPaint.setColor(Color.WHITE);
        numPaint.setTextSize(20f);
        numPaint.setTextAlign(Paint.Align.CENTER);
        numPaint.setTypeface(android.graphics.Typeface.MONOSPACE);
    }

    public void update(float pitchDeg, float rollDeg, float yawDeg, float age) {
        this.pitch = pitchDeg;
        this.roll = rollDeg;
        this.yaw = yawDeg;
        this.stateAge = age;
        postInvalidateDelayed(100);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float r = Math.min(cx, cy) - 4f;
        if (r <= 0) return;

        clipPath.reset();
        clipPath.addCircle(cx, cy, r, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clipPath);

        canvas.save();
        canvas.rotate(-roll, cx, cy);
        float py = cy + pitch * (r / 30f);          // ±30° 满量程
        canvas.drawRect(cx - r * 2, py - r * 3, cx + r * 2, py, skyPaint);
        canvas.drawRect(cx - r * 2, py, cx + r * 2, py + r * 3, gndPaint);
        canvas.drawLine(cx - r * 2, py, cx + r * 2, py, linePaint);
        // 俯仰刻度线
        for (int a = -20; a <= 20; a += 10) {
            if (a == 0) continue;
            float yy = py - a * (r / 30f);
            canvas.drawLine(cx - r * 0.25f, yy, cx + r * 0.25f, yy, linePaint);
        }
        canvas.restore();

        // 固定飞机符号
        canvas.drawLine(cx - r * 0.5f, cy, cx - r * 0.18f, cy, linePaint);
        canvas.drawLine(cx + r * 0.18f, cy, cx + r * 0.5f, cy, linePaint);
        canvas.drawCircle(cx, cy, dp(2.5f), linePaint);
        canvas.restore();

        canvas.drawCircle(cx, cy, r, ringPaint);
        canvas.drawText("姿态仪", cx, cy - r * 0.62f, textPaint);
        canvas.drawText(String.format("P%+.0f R%+.0f", pitch, roll), cx, cy + r * 0.55f, numPaint);
        canvas.drawText(String.format("Y%+.0f %s", yaw, stateAge < 0 ? "--" : (stateAge < 1.5f ? "LIVE" : String.format("%.0fs", stateAge))),
                cx, cy + r * 0.82f, numPaint);
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }
}
