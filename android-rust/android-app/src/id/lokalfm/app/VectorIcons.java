package id.lokalfm.app;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * Custom Canvas/Path vector icon engine (zero emojis, zero Unicode chrome, zero external icon libs).
 * Uses a disciplined 24x24 viewBox with consistent geometric stroke weight scaled to device density.
 */
public final class VectorIcons {
    public enum Kind {
        HOME, SEARCH, LIBRARY, QUEUE,
        FILTER, SETTINGS, MOON,
        PLAY, PAUSE, NEXT, PREV, SHUFFLE, REPEAT, REPEAT_ONE,
        HEART_OUTLINE, HEART_FILLED,
        MORE_VERT, DRAG_HANDLE,
        CHEVRON_DOWN, CHEVRON_UP, CHEVRON_RIGHT, ARROW_BACK, PLUS,
        QUEUE_ADD, PLAY_NEXT, TRASH, LYRICS, MUSIC_NOTE, CLOSE,
        USER, LOGOUT, LOCK, CHECK,
        SPARKLE, DOWNLOAD, OFFLINE_DONE, DISC
    }

    public static Drawable make(Kind kind, int color, int sizePx) {
        return new IconDrawable(kind, color, sizePx);
    }

    public static final class IconDrawable extends Drawable {
        private final Kind kind;
        private int color;
        private final int sizePx;
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rf = new RectF();

        public IconDrawable(Kind kind, int color, int sizePx) {
            this.kind = kind;
            this.color = color;
            this.sizePx = sizePx;
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            fillPaint.setStyle(Paint.Style.FILL);
            applyColor();
        }

        public void setIconColor(int c) {
            this.color = c;
            applyColor();
            invalidateSelf();
        }

        private void applyColor() {
            strokePaint.setColor(color);
            fillPaint.setColor(color);
        }

        @Override public int getIntrinsicWidth() { return sizePx; }
        @Override public int getIntrinsicHeight() { return sizePx; }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width() > 0 ? b.width() : sizePx;
            float h = b.height() > 0 ? b.height() : sizePx;
            float s = Math.min(w, h) / 24f;
            float ox = b.left + (w - 24f * s) * 0.5f;
            float oy = b.top + (h - 24f * s) * 0.5f;

            canvas.save();
            canvas.translate(ox, oy);
            canvas.scale(s, s);
            strokePaint.setStrokeWidth(2.0f);
            path.reset();

            switch (kind) {
                case HOME:
                    path.moveTo(3.5f, 10.5f);
                    path.lineTo(12f, 3.5f);
                    path.lineTo(20.5f, 10.5f);
                    path.moveTo(6f, 9.5f);
                    path.lineTo(6f, 20f);
                    path.lineTo(18f, 20f);
                    path.lineTo(18f, 9.5f);
                    canvas.drawPath(path, strokePaint);
                    canvas.drawLine(10f, 20f, 10f, 14f, strokePaint);
                    canvas.drawLine(14f, 20f, 14f, 14f, strokePaint);
                    canvas.drawLine(10f, 14f, 14f, 14f, strokePaint);
                    break;

                case SEARCH:
                    canvas.drawCircle(10.5f, 10.5f, 6.5f, strokePaint);
                    canvas.drawLine(15.3f, 15.3f, 20.5f, 20.5f, strokePaint);
                    break;

                case LIBRARY:
                    canvas.drawLine(4.5f, 4.5f, 4.5f, 19.5f, strokePaint);
                    canvas.drawLine(9.5f, 4.5f, 9.5f, 19.5f, strokePaint);
                    canvas.drawLine(14.5f, 5f, 19.5f, 19.5f, strokePaint);
                    break;

                case QUEUE:
                    canvas.drawLine(3.5f, 6.5f, 15f, 6.5f, strokePaint);
                    canvas.drawLine(3.5f, 12f, 15f, 12f, strokePaint);
                    canvas.drawLine(3.5f, 17.5f, 11f, 17.5f, strokePaint);
                    path.moveTo(15.5f, 14.2f);
                    path.lineTo(21f, 17.4f);
                    path.lineTo(15.5f, 20.6f);
                    path.close();
                    canvas.drawPath(path, fillPaint);
                    break;

                case FILTER:
                    canvas.drawLine(4f, 6.5f, 20f, 6.5f, strokePaint);
                    canvas.drawLine(4f, 12f, 20f, 12f, strokePaint);
                    canvas.drawLine(4f, 17.5f, 20f, 17.5f, strokePaint);
                    canvas.drawCircle(9f, 6.5f, 2.2f, fillPaint);
                    canvas.drawCircle(15.5f, 12f, 2.2f, fillPaint);
                    canvas.drawCircle(10.5f, 17.5f, 2.2f, fillPaint);
                    break;

                case SETTINGS:
                    canvas.drawCircle(12f, 12f, 3.2f, strokePaint);
                    for (int i = 0; i < 6; i++) {
                        double ang = Math.toRadians(i * 60.0);
                        float x1 = 12f + (float) Math.cos(ang) * 6.2f;
                        float y1 = 12f + (float) Math.sin(ang) * 6.2f;
                        float x2 = 12f + (float) Math.cos(ang) * 8.6f;
                        float y2 = 12f + (float) Math.sin(ang) * 8.6f;
                        canvas.drawLine(x1, y1, x2, y2, strokePaint);
                    }
                    canvas.drawCircle(12f, 12f, 6.2f, strokePaint);
                    break;

                case MOON:
                    path.moveTo(19.5f, 14.5f);
                    path.cubicTo(18.2f, 18.2f, 14.3f, 20.4f, 10.3f, 19.6f);
                    path.cubicTo(6.2f, 18.8f, 3.6f, 14.9f, 4.4f, 10.8f);
                    path.cubicTo(5.0f, 7.6f, 7.4f, 5.1f, 10.5f, 4.4f);
                    path.cubicTo(9.2f, 7.8f, 10.5f, 11.7f, 13.7f, 13.5f);
                    path.cubicTo(15.6f, 14.6f, 17.7f, 14.9f, 19.5f, 14.5f);
                    path.close();
                    canvas.drawPath(path, strokePaint);
                    break;

                case PLAY:
                    path.moveTo(7f, 4.8f);
                    path.lineTo(19.5f, 12f);
                    path.lineTo(7f, 19.2f);
                    path.close();
                    canvas.drawPath(path, fillPaint);
                    break;

                case PAUSE:
                    rf.set(6.2f, 5f, 10.2f, 19f);
                    canvas.drawRoundRect(rf, 1.2f, 1.2f, fillPaint);
                    rf.set(13.8f, 5f, 17.8f, 19f);
                    canvas.drawRoundRect(rf, 1.2f, 1.2f, fillPaint);
                    break;

                case NEXT:
                    path.moveTo(5.5f, 6f);
                    path.lineTo(14.5f, 12f);
                    path.lineTo(5.5f, 18f);
                    path.close();
                    canvas.drawPath(path, fillPaint);
                    rf.set(16.5f, 6f, 19f, 18f);
                    canvas.drawRoundRect(rf, 1f, 1f, fillPaint);
                    break;

                case PREV:
                    rf.set(5f, 6f, 7.5f, 18f);
                    canvas.drawRoundRect(rf, 1f, 1f, fillPaint);
                    path.moveTo(18.5f, 6f);
                    path.lineTo(9.5f, 12f);
                    path.lineTo(18.5f, 18f);
                    path.close();
                    canvas.drawPath(path, fillPaint);
                    break;

                case SHUFFLE:
                    canvas.drawLine(4f, 7f, 9f, 7f, strokePaint);
                    canvas.drawLine(9f, 7f, 15f, 17f, strokePaint);
                    canvas.drawLine(15f, 17f, 20f, 17f, strokePaint);
                    canvas.drawLine(4f, 17f, 9f, 17f, strokePaint);
                    canvas.drawLine(9f, 17f, 15f, 7f, strokePaint);
                    canvas.drawLine(15f, 7f, 20f, 7f, strokePaint);
                    canvas.drawLine(17.5f, 4.8f, 20f, 7f, strokePaint);
                    canvas.drawLine(17.5f, 9.2f, 20f, 7f, strokePaint);
                    canvas.drawLine(17.5f, 14.8f, 20f, 17f, strokePaint);
                    canvas.drawLine(17.5f, 19.2f, 20f, 17f, strokePaint);
                    break;

                case REPEAT:
                case REPEAT_ONE:
                    path.moveTo(17f, 4.5f);
                    path.lineTo(20f, 7.5f);
                    path.lineTo(17f, 10.5f);
                    canvas.drawPath(path, strokePaint);
                    path.reset();
                    path.moveTo(4.5f, 11.5f);
                    path.lineTo(4.5f, 9.5f);
                    path.quadTo(4.5f, 7.5f, 7f, 7.5f);
                    path.lineTo(19.5f, 7.5f);
                    canvas.drawPath(path, strokePaint);
                    path.reset();
                    path.moveTo(7f, 19.5f);
                    path.lineTo(4f, 16.5f);
                    path.lineTo(7f, 13.5f);
                    canvas.drawPath(path, strokePaint);
                    path.reset();
                    path.moveTo(19.5f, 12.5f);
                    path.lineTo(19.5f, 14.5f);
                    path.quadTo(19.5f, 16.5f, 17f, 16.5f);
                    path.lineTo(4.5f, 16.5f);
                    canvas.drawPath(path, strokePaint);
                    if (kind == Kind.REPEAT_ONE) {
                        canvas.drawCircle(12f, 12f, 1.8f, fillPaint);
                    }
                    break;

                case HEART_OUTLINE:
                case HEART_FILLED:
                    path.moveTo(12f, 20f);
                    path.cubicTo(12f, 20f, 4f, 14.8f, 4f, 9.2f);
                    path.cubicTo(4f, 6.2f, 6.3f, 4.2f, 8.9f, 4.2f);
                    path.cubicTo(10.5f, 4.2f, 11.4f, 5.1f, 12f, 6.2f);
                    path.cubicTo(12.6f, 5.1f, 13.5f, 4.2f, 15.1f, 4.2f);
                    path.cubicTo(17.7f, 4.2f, 20f, 6.2f, 20f, 9.2f);
                    path.cubicTo(20f, 14.8f, 12f, 20f, 12f, 20f);
                    path.close();
                    canvas.drawPath(path, kind == Kind.HEART_FILLED ? fillPaint : strokePaint);
                    break;

                case MORE_VERT:
                    canvas.drawCircle(12f, 6f, 1.6f, fillPaint);
                    canvas.drawCircle(12f, 12f, 1.6f, fillPaint);
                    canvas.drawCircle(12f, 18f, 1.6f, fillPaint);
                    break;

                case DRAG_HANDLE:
                    canvas.drawLine(5.5f, 9.5f, 18.5f, 9.5f, strokePaint);
                    canvas.drawLine(5.5f, 14.5f, 18.5f, 14.5f, strokePaint);
                    break;

                case CHEVRON_DOWN:
                    path.moveTo(6f, 9f);
                    path.lineTo(12f, 15f);
                    path.lineTo(18f, 9f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case CHEVRON_UP:
                    path.moveTo(6f, 15f);
                    path.lineTo(12f, 9f);
                    path.lineTo(18f, 15f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case CHEVRON_RIGHT:
                    path.moveTo(9.5f, 6.5f);
                    path.lineTo(15f, 12f);
                    path.lineTo(9.5f, 17.5f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case ARROW_BACK:
                    canvas.drawLine(19f, 12f, 5.5f, 12f, strokePaint);
                    path.moveTo(11f, 6.5f);
                    path.lineTo(5.5f, 12f);
                    path.lineTo(11f, 17.5f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case PLUS:
                    canvas.drawLine(12f, 5.5f, 12f, 18.5f, strokePaint);
                    canvas.drawLine(5.5f, 12f, 18.5f, 12f, strokePaint);
                    break;

                case QUEUE_ADD:
                    canvas.drawLine(3.5f, 6.5f, 15.5f, 6.5f, strokePaint);
                    canvas.drawLine(3.5f, 11.5f, 13.5f, 11.5f, strokePaint);
                    canvas.drawLine(3.5f, 16.5f, 10f, 16.5f, strokePaint);
                    canvas.drawLine(17f, 13f, 17f, 20f, strokePaint);
                    canvas.drawLine(13.5f, 16.5f, 20.5f, 16.5f, strokePaint);
                    break;

                case PLAY_NEXT:
                    path.moveTo(4f, 5f);
                    path.lineTo(9.5f, 8.2f);
                    path.lineTo(4f, 11.4f);
                    path.close();
                    canvas.drawPath(path, fillPaint);
                    canvas.drawLine(12.5f, 8.2f, 20f, 8.2f, strokePaint);
                    canvas.drawLine(4f, 14.5f, 20f, 14.5f, strokePaint);
                    canvas.drawLine(4f, 19f, 16f, 19f, strokePaint);
                    break;

                case TRASH:
                    canvas.drawLine(4.5f, 7f, 19.5f, 7f, strokePaint);
                    canvas.drawLine(9.5f, 4.5f, 14.5f, 4.5f, strokePaint);
                    path.moveTo(6.5f, 7f);
                    path.lineTo(7.5f, 19.5f);
                    path.lineTo(16.5f, 19.5f);
                    path.lineTo(17.5f, 7f);
                    canvas.drawPath(path, strokePaint);
                    canvas.drawLine(10.2f, 10.5f, 10.2f, 16f, strokePaint);
                    canvas.drawLine(13.8f, 10.5f, 13.8f, 16f, strokePaint);
                    break;

                case LYRICS:
                    canvas.drawLine(4.5f, 7f, 19.5f, 7f, strokePaint);
                    canvas.drawLine(4.5f, 12f, 16.5f, 12f, strokePaint);
                    canvas.drawLine(4.5f, 17f, 12.5f, 17f, strokePaint);
                    break;

                case MUSIC_NOTE:
                    canvas.drawLine(10f, 16.5f, 10f, 6f, strokePaint);
                    canvas.drawLine(10f, 6f, 18.5f, 4.5f, strokePaint);
                    canvas.drawLine(18.5f, 4.5f, 18.5f, 14.5f, strokePaint);
                    canvas.drawCircle(7.8f, 17.2f, 2.5f, fillPaint);
                    canvas.drawCircle(16.3f, 15.2f, 2.5f, fillPaint);
                    break;

                case CLOSE:
                    canvas.drawLine(6f, 6f, 18f, 18f, strokePaint);
                    canvas.drawLine(18f, 6f, 6f, 18f, strokePaint);
                    break;

                case USER:
                    canvas.drawCircle(12f, 8.2f, 3.6f, strokePaint);
                    path.moveTo(5.2f, 19.5f);
                    path.quadTo(5.2f, 14.5f, 12f, 14.5f);
                    path.quadTo(18.8f, 14.5f, 18.8f, 19.5f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case LOGOUT:
                    path.moveTo(10f, 5f);
                    path.lineTo(5.5f, 5f);
                    path.lineTo(5.5f, 19f);
                    path.lineTo(10f, 19f);
                    canvas.drawPath(path, strokePaint);
                    canvas.drawLine(10.5f, 12f, 19.5f, 12f, strokePaint);
                    path.reset();
                    path.moveTo(16f, 8.5f);
                    path.lineTo(19.5f, 12f);
                    path.lineTo(16f, 15.5f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case LOCK:
                    rf.set(5.5f, 11f, 18.5f, 19.5f);
                    canvas.drawRoundRect(rf, 2f, 2f, strokePaint);
                    path.moveTo(8.5f, 11f);
                    path.lineTo(8.5f, 8.2f);
                    path.quadTo(8.5f, 4.8f, 12f, 4.8f);
                    path.quadTo(15.5f, 4.8f, 15.5f, 8.2f);
                    path.lineTo(15.5f, 11f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case CHECK:
                    path.moveTo(5.5f, 12.5f);
                    path.lineTo(10f, 17f);
                    path.lineTo(18.8f, 7.2f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case SPARKLE:
                    // Four-point crisp star for Smart Shuffle AI
                    path.moveTo(12f, 3.2f);
                    path.quadTo(12f, 11.2f, 20.5f, 12f);
                    path.quadTo(12f, 12.8f, 12f, 20.8f);
                    path.quadTo(12f, 12.8f, 3.5f, 12f);
                    path.quadTo(12f, 11.2f, 12f, 3.2f);
                    path.close();
                    canvas.drawPath(path, fillPaint);
                    break;

                case DOWNLOAD:
                    canvas.drawLine(12f, 4.5f, 12f, 15f, strokePaint);
                    path.moveTo(7.5f, 11f);
                    path.lineTo(12f, 15.5f);
                    path.lineTo(16.5f, 11f);
                    canvas.drawPath(path, strokePaint);
                    canvas.drawLine(5.5f, 19f, 18.5f, 19f, strokePaint);
                    break;

                case OFFLINE_DONE:
                    canvas.drawCircle(12f, 12f, 8.2f, strokePaint);
                    path.moveTo(8.2f, 12.2f);
                    path.lineTo(10.8f, 14.8f);
                    path.lineTo(16.2f, 9.2f);
                    canvas.drawPath(path, strokePaint);
                    break;

                case DISC:
                    canvas.drawCircle(12f, 12f, 8.2f, strokePaint);
                    canvas.drawCircle(12f, 12f, 2.4f, strokePaint);
                    break;
            }
            canvas.restore();
        }

        @Override public void setAlpha(int alpha) { strokePaint.setAlpha(alpha); fillPaint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { strokePaint.setColorFilter(cf); fillPaint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
