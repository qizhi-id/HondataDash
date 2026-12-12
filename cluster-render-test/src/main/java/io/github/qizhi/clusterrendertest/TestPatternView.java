package io.github.qizhi.clusterrendertest;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;
import java.util.Calendar;
import java.util.Locale;

/** Numbered test pattern for finding the visible crop. A draw only counts with a non-zero size. */
final class TestPatternView extends View {
    interface Events { void event(String name, Object... pairs); }

    static final int RED = Color.rgb(255, 0, 0), GREEN = Color.rgb(0, 255, 0);
    static final int BLUE = Color.rgb(0, 0, 255), YELLOW = Color.rgb(255, 255, 0);
    private static final long REDRAW_MS = 1000;

    // Written on the main thread only.
    volatile boolean attached;
    volatile long draws, firstDrawAt = -1, lastDrawAt = -1;
    volatile int drawnWidth, drawnHeight;
    volatile String caption = "";

    private final Events events;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Calendar calendar = Calendar.getInstance();
    private boolean stopped;
    private final Runnable again = new Runnable() {
        @Override
        public void run() {
            if (attached && !stopped) invalidate();
        }
    };

    TestPatternView(Context context, Events events) {
        super(context);
        this.events = events;
        setBackgroundColor(Color.BLACK);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        events.event("presentation_attach", "draws", draws);
    }

    @Override
    protected void onDetachedFromWindow() {
        stopDrawing();
        attached = false;
        events.event("presentation_detach", "draws", draws);
        super.onDetachedFromWindow();
    }

    void stopDrawing() {
        stopped = true;
        removeCallbacks(again);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        events.event("presentation_visibility", "visibility", visibility, "attached", attached);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (stopped) return;
        int width = getWidth(), height = getHeight();
        if (width <= 0 || height <= 0) return;
        long now = SystemClock.elapsedRealtime();
        draws++;
        lastDrawAt = now;
        drawnWidth = width;
        drawnHeight = height;
        if (firstDrawAt < 0) {
            firstDrawAt = now;
            events.event("presentation_first_draw", "size", width + "x" + height);
        }
        draw(canvas, width, height);
        // About one frame per second is enough for a parked test and keeps the cost low.
        if (attached && !stopped) {
            removeCallbacks(again);
            postDelayed(again, REDRAW_MS);
        }
    }

    private void draw(Canvas canvas, int w, int h) {
        float unit = Math.min(w / 800f, h / 480f);
        float side = 60 * unit;
        float cx = w / 2f, cy = h / 2f;
        canvas.drawColor(Color.BLACK);

        // 8 x 5 numbered grid.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, unit));
        paint.setColor(Color.rgb(64, 64, 64));
        for (int column = 1; column < 8; column++) {
            canvas.drawLine(w * column / 8f, 0, w * column / 8f, h, paint);
        }
        for (int row = 1; row < 5; row++) {
            canvas.drawLine(0, h * row / 5f, w, h * row / 5f, paint);
        }
        text(Color.rgb(144, 144, 144), 13 * unit);
        for (int row = 0; row < 5; row++) {
            for (int column = 0; column < 8; column++) {
                canvas.drawText((row + 1) + "" + (column + 1), w * (column + 0.5f) / 8f,
                        h * (row + 0.5f) / 5f - 16 * unit, paint);
            }
        }

        // Clock and frame counter.
        calendar.setTimeInMillis(System.currentTimeMillis());
        text(Color.WHITE, 56 * unit);
        canvas.drawText(String.format(Locale.US, "%02d:%02d:%02d", calendar.get(Calendar.HOUR_OF_DAY),
                calendar.get(Calendar.MINUTE), calendar.get(Calendar.SECOND)), cx, 74 * unit, paint);
        text(Color.WHITE, 24 * unit);
        canvas.drawText("R01  N=" + draws + "  T+" + (firstDrawAt < 0 ? 0 : (lastDrawAt - firstDrawAt) / 1000) + "s",
                cx, 112 * unit, paint);

        // Corner markers touch the edges, so any crop removes them.
        block(canvas, 0, 0, side, RED, "TL");
        block(canvas, w - side, 0, side, GREEN, "TR");
        block(canvas, 0, h - side, side, BLUE, "BL");
        block(canvas, w - side, h - side, side, YELLOW, "BR");

        // Centre marker.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(2f, 2 * unit));
        paint.setColor(Color.WHITE);
        canvas.drawLine(cx - side, cy, cx + side, cy, paint);
        canvas.drawLine(cx, cy - side, cx, cy + side, paint);
        canvas.drawCircle(cx, cy, side, paint);
        canvas.drawCircle(cx, cy, side * 0.25f, paint);
        text(Color.WHITE, 18 * unit);
        canvas.drawText("CENTER", cx, cy + 2.2f * side, paint);

        // Identity line between the bottom corner markers.
        text(Color.rgb(200, 200, 200), 16 * unit);
        canvas.drawText(caption, cx, h - 14 * unit, paint);
    }

    private void text(int color, float size) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(size);
    }

    private void block(Canvas canvas, float left, float top, float side, int color, String label) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        canvas.drawRect(left, top, left + side, top + side, paint);
        text(Color.BLACK, side * 0.4f);
        canvas.drawText(label, left + side / 2f, top + side * 0.68f, paint);
    }
}
