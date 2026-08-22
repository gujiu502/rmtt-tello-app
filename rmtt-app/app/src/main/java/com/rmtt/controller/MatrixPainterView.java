package com.rmtt.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** RMTT 8×8 点阵绘制器：点击切换、拖动点亮。 */
public class MatrixPainterView extends View {

    public final boolean[][] grid = new boolean[8][8];
    private final Paint onPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint offPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint();
    private float cell = 1f;

    public MatrixPainterView(Context ctx) {
        super(ctx);
        onPaint.setColor(0xFF25C6F0);
        offPaint.setColor(0xFF20272E);
        linePaint.setColor(0xFF39434D);
        linePaint.setStrokeWidth(2f);
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        cell = Math.min(w, h) / 8f;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        for (int y = 0; y < 8; y++)
            for (int x = 0; x < 8; x++)
                canvas.drawRect(x * cell + 1, y * cell + 1,
                        (x + 1) * cell - 1, (y + 1) * cell - 1,
                        grid[y][x] ? onPaint : offPaint);
        for (int i = 0; i <= 8; i++) {
            canvas.drawLine(i * cell, 0, i * cell, 8 * cell, linePaint);
            canvas.drawLine(0, i * cell, 8 * cell, i * cell, linePaint);
        }
    }

    private void paintAt(MotionEvent e, Boolean turnOn) {
        int x = Math.max(0, Math.min(7, (int) (e.getX() / cell)));
        int y = Math.max(0, Math.min(7, (int) (e.getY() / cell)));
        grid[y][x] = turnOn == null ? !grid[y][x] : turnOn;
        invalidate();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: paintAt(e, null); return true;
            case MotionEvent.ACTION_MOVE: paintAt(e, Boolean.TRUE); return true;
        }
        return false;
    }

    /** 调色盘选中后同步画板预览颜色 */
    public void setDrawColor(int c) {
        onPaint.setColor(c);
        invalidate();
    }

    public void clear() {
        for (boolean[] row : grid) java.util.Arrays.fill(row, false);
        invalidate();
    }
}
