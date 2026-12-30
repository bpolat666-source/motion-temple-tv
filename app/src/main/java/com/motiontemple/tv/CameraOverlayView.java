package com.motiontemple.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.os.SystemClock;
import android.view.View;

public class CameraOverlayView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private PointF left, right;
    private float joy;
    private int lane = 1;
    private String message = "", badge = "";
    private int badgeColor;
    private long badgeUntil;

    public CameraOverlayView(Context context) {
        super(context);
        paint.setFakeBoldText(true);
    }

    public synchronized void update(PointF l, PointF r, float joyValue, int laneValue, String msg) {
        left = l;
        right = r;
        joy = joyValue;
        lane = laneValue;
        message = msg;
        postInvalidate();
    }

    public synchronized void showBadge(String text, int color) {
        badge = text;
        badgeColor = color;
        badgeUntil = SystemClock.uptimeMillis() + 500;
        postInvalidate();
    }

    @Override
    protected synchronized void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();

        // Aktif serit
        paint.setColor(Color.argb(45, 56, 189, 248));
        canvas.drawRect(lane * w / 3, 0, (lane + 1) * w / 3, h, paint);

        // Omuzlar
        if (left != null && right != null) {
            paint.setColor(Color.rgb(250, 204, 21));
            paint.setStrokeWidth(5f);
            canvas.drawLine(left.x * w, left.y * h, right.x * w, right.y * h, paint);
            canvas.drawCircle(left.x * w, left.y * h, 8f, paint);
            canvas.drawCircle(right.x * w, right.y * h, 8f, paint);
        }

        // Joystick cubugu
        paint.setColor(Color.argb(170, 0, 0, 0));
        canvas.drawRect(0, h - 18, w, h, paint);
        paint.setColor(Color.rgb(34, 197, 94));
        canvas.drawCircle(w / 2 + joy * (w / 2 - 10), h - 9, 8f, paint);

        paint.setColor(Color.WHITE);
        paint.setTextSize(h * 0.09f);
        canvas.drawText(message, 10, h * 0.12f, paint);

        if (SystemClock.uptimeMillis() < badgeUntil) {
            paint.setColor(badgeColor);
            paint.setTextSize(h * 0.18f);
            canvas.drawText(badge, 10, h * 0.32f, paint);
            postInvalidateDelayed(100);
        }
    }
}
