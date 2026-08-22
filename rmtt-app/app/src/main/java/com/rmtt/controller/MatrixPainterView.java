package com.rmtt.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** RMTT 8×8 多色点阵绘制器：点击切换、拖动涂色，每一格独立记住颜色。 */
public class MatrixPainterView extends View {

    /** 0=熄灭，否则该格颜色(ARGB) */
    public final int[][] cells = new int[8][8];
    private int curColor = 0xFF25C6F0;
    private final Paint offPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint();
    private float cell = 1f;

    public MatrixPainterView(Context ctx) {
        super(ctx);
        offPaint.setColor(0xFF20272E);
        linePaint.setColor(0xFF39434D);
        linePaint.setStrokeWidth(2f);
    }

    /** 调色盘选中后切换"画笔"颜色，已画的格子保留原色 */
    public void setDrawColor(int c) {
        curColor = c;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        cell = Math.min(w, h) / 8f;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Paint cp = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int y = 0; y < 8; y++)
            for (int x = 0; x < 8; x++) {
                cp.setColor(cells[y][x] != 0 ? cells[y][x] : 0xFF20272E);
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
        if (turnOn == null) cells[y][x] = cells[y][x] != 0 ? 0 : curColor;
        else if (turnOn) cells[y][x] = curColor;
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
        for (int[] row : cells) java.util.Arrays.fill(row, 0);
        invalidate();
    }
}
