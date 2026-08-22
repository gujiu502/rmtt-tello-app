package com.rmtt.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** RMTT 8×8 点阵绘制器：每格独立记录 红量/蓝量(各0-255)，显示为混合色；发送时映射官方四态。 */
public class MatrixPainterView extends View {

    public final int[][] rVals = new int[8][8];   // 0-255
    public final int[][] bVals = new int[8][8];   // 0-255
    private int curR = 255, curB = 0;
    private final Paint linePaint = new Paint();
    private float cell = 1f;

    public MatrixPainterView(Context ctx) {
        super(ctx);
        linePaint.setColor(0xFF39434D);
        linePaint.setStrokeWidth(2f);
    }

    /** 画笔 = 一对红/蓝数值 */
    public void setBrush(int r, int b) {
        curR = Math.max(0, Math.min(255, r));
        curB = Math.max(0, Math.min(255, b));
    }

    public int getR() { return curR; }
    public int getB() { return curB; }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        cell = Math.min(w, h) / 8f;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Paint cp = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int y = 0; y < 8; y++)
            for (int x = 0; x < 8; x++) {
                int r = rVals[y][x], b = bVals[y][x];
                cp.setColor((r > 0 || b > 0) ? android.graphics.Color.rgb(r, 0, b) : 0xFF20272E);
                canvas.drawRect(x * cell + 1, y * cell + 1, (x + 1) * cell - 1, (y + 1) * cell - 1, cp);
            }
        for (int i = 0; i <= 8; i++) {
            canvas.drawLine(i * cell, 0, i * cell, 8 * cell, linePaint);
            canvas.drawLine(0, i * cell, 8 * cell, i * cell, linePaint);
        }
    }

    private void paintAt(MotionEvent e, Boolean turnOn) {
        int x = Math.max(0, Math.min(7, (int) (e.getX() / cell)));
        int y = Math.max(0, Math.min(7, (int) (e.getY() / cell)));
        boolean lit = rVals[y][x] > 0 || bVals[y][x] > 0;
        if (turnOn == null) {
            if (lit) { rVals[y][x] = 0; bVals[y][x] = 0; }
            else { rVals[y][x] = curR; bVals[y][x] = curB; }
        } else if (turnOn) {
            rVals[y][x] = curR;
            bVals[y][x] = curB;
        }
        invalidate();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: paintAt(e, null); return true;
            case MotionEvent.ACTION_MOVE: paintAt(e, Boolean.TRUE); return true;
        }
        return false;
    }

    public void clear() {
        for (int[] row : rVals) java.util.Arrays.fill(row, 0);
        for (int[] row : bVals) java.util.Arrays.fill(row, 0);
        invalidate();
    }
}
