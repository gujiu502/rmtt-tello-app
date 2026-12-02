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
        outline.setStrokeWidth(dp(1.4f));
        text.setColor(Color.WHITE);
        text.setTextSize(dp(13));
        text.setFakeBoldText(true);
        text.setTextAlign(Paint.Align.LEFT);
    }

    public void setBattery(int p) {
        if (p != pct) { pct = p; setContentDescription("电量 "+(p<0?"未知":Math.min(100,p)+"%")+"，查看实时遥测"); invalidate(); }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float scale=getResources().getDisplayMetrics().density;
        String value=pct<0 ? "--%" : Math.min(pct,100)+"%";
        float contentW=getWidth(), contentH=getHeight();
        float iconW=Math.min(dp(24),Math.max(0,contentW-dp(8)-text.measureText(value)));
        float h=Math.min(dp(15),contentH*.5f);
        float left=Math.max(dp(2),(contentW-iconW-dp(5)-text.measureText(value))/2);
        float top=(contentH-h)/2;
        float colorWidth=Math.max(0,iconW-dp(4));
        outline.setColor(pct<0 ? 0xfff3ba73 : 0xff5addcb);
        RectF body=new RectF(left,top,left+colorWidth,top+h);
        canvas.drawRoundRect(body,dp(2),dp(2),outline);
        canvas.drawLine(left+colorWidth+dp(2),top+dp(4),left+colorWidth+dp(2),top+h-dp(4),outline);
        if(pct>=0){
            float pad=dp(2);
            float w=Math.max(0,colorWidth-pad*2)*Math.min(100,pct)/100;
            fill.setColor(pct>50 ? 0xff5addcb : pct>20 ? 0xfff3ba73 : 0xffff8093);
            canvas.drawRect(left+pad,top+pad,left+pad+w,top+h-pad,fill);
        }
        text.setColor(pct<0 ? 0xfff3ba73 : 0xffdce8ee);
        canvas.drawText(value,left+iconW+dp(4),(contentH-text.ascent()-text.descent())/2,text);
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }
}
