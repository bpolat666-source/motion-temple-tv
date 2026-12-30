package com.motiontemple.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

public class CameraOverlayView extends View {
    public static final int GRID_W = 48;
    public static final int GRID_H = 36;

    private final Paint laneFillPaint = new Paint();
    private final Paint laneLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guideLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint motionPaint = new Paint();
    private final Paint dotFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Object lock = new Object();
    private final boolean[] mask = new boolean[GRID_W * GRID_H];
    private float trackX = 0.5f;
    private float trackY = 0.5f;
    private boolean trackActive = false;
    private int currentLane = 1;

    private String badgeText = "";
    private int badgeBgColor = Color.argb(230, 2, 132, 199);
    private long badgeUntilMs = 0L;

    public CameraOverlayView(Context context) {
        super(context);

        laneFillPaint.setColor(Color.argb(42, 56, 189, 248));
        laneFillPaint.setStyle(Paint.Style.FILL);

        laneLinePaint.setColor(Color.argb(145, 56, 189, 248));
        laneLinePaint.setStrokeWidth(2.5f);

        guideLinePaint.setColor(Color.argb(125, 250, 204, 21));
        guideLinePaint.setStrokeWidth(2.0f);
        guideLinePaint.setStyle(Paint.Style.STROKE);
        guideLinePaint.setPathEffect(new DashPathEffect(new float[]{8f, 6f}, 0f));

        motionPaint.setColor(Color.argb(180, 34, 197, 94));
        motionPaint.setStyle(Paint.Style.FILL);

        dotFillPaint.setColor(Color.rgb(250, 204, 21));
        dotFillPaint.setStyle(Paint.Style.FILL);

        dotStrokePaint.setColor(Color.BLACK);
        dotStrokePaint.setStyle(Paint.Style.STROKE);
        dotStrokePaint.setStrokeWidth(3.0f);

        badgeBgPaint.setStyle(Paint.Style.FILL);

        badgeTextPaint.setColor(Color.WHITE);
        badgeTextPaint.setTextSize(22f);
        badgeTextPaint.setFakeBoldText(true);
    }

    public void updateFrame(boolean[] srcMask, float x, float y, boolean active, int lane) {
        synchronized (lock) {
            if (srcMask != null && srcMask.length == mask.length) {
                System.arraycopy(srcMask, 0, mask, 0, mask.length);
            }
            this.trackX = x;
            this.trackY = y;
            this.trackActive = active;
            this.currentLane = Math.max(0, Math.min(2, lane));
        }
        postInvalidate();
    }

    public void setLane(int lane) {
        synchronized (lock) {
            this.currentLane = Math.max(0, Math.min(2, lane));
        }
        postInvalidate();
    }

    public void showBadge(String text, int color) {
        synchronized (lock) {
            this.badgeText = text;
            this.badgeBgColor = color;
            this.badgeUntilMs = SystemClock.uptimeMillis() + 450L;
        }
        postInvalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        float sx = w / GRID_W;
        float sy = h / GRID_H;
        float third = w / 3f;

        boolean active;
        float tx, ty;
        int lane;
        String bText;
        int bColor;
        long bUntil;

        synchronized (lock) {
            lane = currentLane;
            active = trackActive;
            tx = trackX;
            ty = trackY;
            bText = badgeText;
            bColor = badgeBgColor;
            bUntil = badgeUntilMs;

            // Active lane highlight
            canvas.drawRect(lane * third, 0, (lane + 1) * third, h, laneFillPaint);

            // Motion mask pixels
            for (int row = 0; row < GRID_H; row++) {
                int off = row * GRID_W;
                float top = row * sy;
                for (int col = 0; col < GRID_W; col++) {
                    if (mask[off + col]) {
                        float left = col * sx;
                        canvas.drawRect(left, top, left + sx + 0.5f, top + sy + 0.5f, motionPaint);
                    }
                }
            }
        }

        // Lane dividers
        canvas.drawLine(third, 0, third, h, laneLinePaint);
        canvas.drawLine(third * 2f, 0, third * 2f, h, laneLinePaint);

        // Jump & slide horizontal guides
        canvas.drawLine(0, 10f * sy, w, 10f * sy, guideLinePaint);
        canvas.drawLine(0, 26f * sy, w, 26f * sy, guideLinePaint);

        // Tracked body centroid
        if (active) {
            float cx = tx * w;
            float cy = ty * h;
            canvas.drawCircle(cx, cy, 9f, dotFillPaint);
            canvas.drawCircle(cx, cy, 9f, dotStrokePaint);
        }

        // Action badge (ZIPLA! / EĞİL!)
        if (bText != null && !bText.isEmpty() && SystemClock.uptimeMillis() < bUntil) {
            badgeBgPaint.setColor(bColor);
            float tw = badgeTextPaint.measureText(bText);
            float padX = 14f;
            float left = 10f;
            float bottom = h - 10f;
            float top = bottom - 34f;
            canvas.drawRoundRect(left, top, left + tw + padX * 2f, bottom, 8f, 8f, badgeBgPaint);
            canvas.drawText(bText, left + padX, bottom - 9f, badgeTextPaint);
        }
    }
}
