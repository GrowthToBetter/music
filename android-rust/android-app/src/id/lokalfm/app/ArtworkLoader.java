package id.lokalfm.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Memory-bounded async album artwork loader (6 MB LruCache, RGB_565, center-crop square).
 * Safe for low-spec 2 GB RAM Android phones and immune to ListView view-recycling flicker.
 */
public final class ArtworkLoader {
    private static final int CACHE_BYTES = 6 * 1024 * 1024; // Hard 6 MB cap
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(CACHE_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private static final ExecutorService POOL = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ColorDrawable PLACEHOLDER = new ColorDrawable(Color.parseColor("#282828"));

    public static void applyRoundedOutline(View v, final float radiusPx) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        v.setClipToOutline(true);
    }

    public static void load(ImageView target, String url, int targetPx) {
        if (target == null) return;
        if (url == null || url.trim().isEmpty()) {
            target.setTag(null);
            target.setImageDrawable(PLACEHOLDER);
            return;
        }
        final String key = url + "#" + targetPx;
        target.setTag(key);

        Bitmap cached = CACHE.get(key);
        if (cached != null && !cached.isRecycled()) {
            target.setImageBitmap(cached);
            return;
        }
        target.setImageDrawable(PLACEHOLDER);

        POOL.execute(() -> {
            Bitmap bmp = fetchAndCrop(url, targetPx);
            if (bmp != null) {
                CACHE.put(key, bmp);
                MAIN.post(() -> {
                    if (key.equals(target.getTag())) {
                        target.setImageBitmap(bmp);
                    }
                });
            }
        });
    }

    private static Bitmap fetchAndCrop(String urlStr, int reqPx) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("User-Agent", StandaloneClient.YTM_WEB_UA);
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 2 * 1024 * 1024) return null; // Guard against huge images
                out.write(buf, 0, n);
            }
            byte[] bytes = out.toByteArray();

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            int sample = 1;
            int minDim = Math.min(bounds.outWidth, bounds.outHeight);
            while (minDim / (sample * 2) >= reqPx) sample *= 2;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            if (raw == null) return null;

            // Center-crop square (removes top/bottom black bars on YouTube 4:3 hqdefault thumbnails!)
            int w = raw.getWidth();
            int h = raw.getHeight();
            int side = Math.min(w, h);
            if (w != h) {
                // On 4:3 YouTube thumbnails (e.g. 480x360), trim 12% vertical letterbox bars too
                int cropSide = (w * 3 == h * 4) ? Math.max(1, (int) (h * 0.75f)) : side;
                int x = Math.max(0, (w - cropSide) / 2);
                int y = Math.max(0, (h - cropSide) / 2);
                Bitmap sq = Bitmap.createBitmap(raw, x, y, Math.min(cropSide, w - x), Math.min(cropSide, h - y));
                if (sq != raw) raw.recycle();
                raw = sq;
            }
            if (raw.getWidth() > reqPx * 2) {
                Bitmap scaled = Bitmap.createScaledBitmap(raw, reqPx, reqPx, true);
                if (scaled != raw) raw.recycle();
                raw = scaled;
            }
            return raw;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
            if (conn != null) conn.disconnect();
        }
    }
}
