package id.lokalfm.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * Purposeful 3-bar audio equalizer indicator:
 * - Animates smoothly ONLY while audio is actively playing (zero decorative idle loops)
 * - Freezes calmly when paused and halts callbacks cleanly on detach
 */
public final class EqualizerView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bar = new RectF();
    private boolean animating = false;
    private float phase = 0f;

    private final Runnable frameTick = new Runnable() {
        @Override
        public void run() {
            if (!animating || !isAttachedToWindow()) return;
            phase += 0.24f;
            invalidate();
            postDelayed(this, 60);
        }
    };

    public EqualizerView(Context ctx) {
        super(ctx);
        paint.setColor(Color.parseColor("#1DB954"));
        paint.setStyle(Paint.Style.FILL);
    }

    public void setBarColor(int color) {
        paint.setColor(color);
        invalidate();
    }

    public void setPlaying(boolean playing) {
        if (this.animating == playing) return;
        this.animating = playing;
        removeCallbacks(frameTick);
        if (playing && isAttachedToWindow()) {
            post(frameTick);
        }
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (animating) post(frameTick);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(frameTick);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        float gap = w * 0.16f;
        float barW = (w - gap * 2f) / 3f;
        float r = barW * 0.45f;

        float[] heights = animating
            ? new float[]{
                0.35f + 0.60f * (0.5f + 0.5f * (float) Math.sin(phase)),
                0.35f + 0.60f * (0.5f + 0.5f * (float) Math.sin(phase * 1.35f + 1.8f)),
                0.35f + 0.60f * (0.5f + 0.5f * (float) Math.sin(phase * 0.9f + 3.4f))
            }
            : new float[]{0.32f, 0.55f, 0.28f};

        for (int i = 0; i < 3; i++) {
            float left = i * (barW + gap);
            float barH = Math.max(barW, h * heights[i]);
            bar.set(left, h - barH, left + barW, h);
            canvas.drawRoundRect(bar, r, r, paint);
        }
    }
}
