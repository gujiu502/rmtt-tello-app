package com.rmtt.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** 半透明虚拟摇杆：回调 x/y ∈ [-100,100]，松手回中。 */
public class JoystickView extends View {

    public interface Listener { void onChanged(int x, int y); }

    private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final String labelTop, labelBottom;
    private final Listener listener;

    private float knobX, knobY, centerX, centerY, maxR = 1f;

    public JoystickView(Context ctx, String labelTop, String labelBottom, Listener l) {
        super(ctx);
        this.labelTop = labelTop;
        this.labelBottom = labelBottom;
        this.listener = l;
        basePaint.setColor(0x5A2FA3D6); basePaint.setStyle(Paint.Style.FILL);
        ringPaint.setColor(0x88FFFFFF); ringPaint.setStyle(Paint.Style.STROKE); ringPaint.setStrokeWidth(3f);
        knobPaint.setColor(0xCCEAF6FF); knobPaint.setStyle(Paint.Style.FILL);
        labelPaint.setColor(0xCCFFFFFF); labelPaint.setTextSize(30f); labelPaint.setTextAlign(Paint.Align.CENTER);
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        centerX = w / 2f; centerY = h / 2f;
        knobX = centerX; knobY = centerY;
        maxR = Math.min(w, h) / 2f - 8f;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawCircle(centerX, centerY, maxR, basePaint);
        canvas.drawCircle(centerX, centerY, maxR, ringPaint);
        canvas.drawLine(centerX - maxR, centerY, centerX + maxR, centerY, ringPaint);
        canvas.drawLine(centerX, centerY - maxR, centerX, centerY + maxR, ringPaint);
        canvas.drawCircle(knobX, knobY, maxR * 0.38f, knobPaint);
        canvas.drawText(labelTop, centerX, centerY - maxR * 1.18f, labelPaint);
        canvas.drawText(labelBottom, centerX, centerY + maxR * 1.32f, labelPaint);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE: {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                float dx = e.getX() - centerX;
                float dy = e.getY() - centerY;
                float len = (float) Math.hypot(dx, dy);
                if (len > maxR) { dx *= maxR / len; dy *= maxR / len; }
                knobX = centerX + dx; knobY = centerY + dy;
                invalidate();
                listener.onChanged(Math.round(dx / maxR * 100), Math.round(-dy / maxR * 100));
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                knobX = centerX; knobY = centerY;
                invalidate();
                listener.onChanged(0, 0);
                return true;
        }
        return true;
    }
}
