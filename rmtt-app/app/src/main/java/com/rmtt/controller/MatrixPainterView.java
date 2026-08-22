package com.rmtt.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** RMTT 8×8 点阵绘制器：官方字符集 'r'(红) 'b'(蓝) 'p'(紫) '0'(灭)，每格独立。 */
public class MatrixPainterView extends View {

    /** 每格一个字符：'0'/'r'/'b'/'p' */
    public final char[][] cells = new char[8][8];
    private char curColor = 'r';
    private final Paint offPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint();
    private float cell = 1f;

    public MatrixPainterView(Context ctx) {
        super(ctx);
        offPaint.setColor(0xFF20272E);
        linePaint.setColor(0xFF39434D);
        linePaint.setStrokeWidth(2f);
        for (int y = 0; y < 8; y++)
            for (int x = 0; x < 8; x++) cells[y][x] = '0';
    }

    /** 画笔颜色：'r'/'b'/'p' */
    public void setDrawColor(char c) {
        curColor = c;
    }

    public static int colorOf(char ch) {
        if (ch == 'r') return 0xFFFF3030;
        if (ch == 'b') return 0xFF3060FF;
        if (ch == 'p') return 0xFFB040FF;
        return 0xFF20272E;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        cell = Math.min(w, h) / 8f;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Paint cp = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int y = 0; y < 8; y++)
            for (int x = 0; x < 8; x++) {
                cp.setColor(colorOf(cells[y][x]));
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
        if (turnOn == null) cells[y][x] = cells[y][x] != '0' ? '0' : curColor;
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
        for (char[] row : cells) java.util.Arrays.fill(row, '0');
        invalidate();
    }
}
