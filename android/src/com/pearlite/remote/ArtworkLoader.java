package com.pearlite.remote;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Loads https artwork off the UI thread, following redirects (Google image CDN
 * URLs often 302) and caching decoded bitmaps in memory. Never throws: a failed
 * load simply reports a null bitmap and the caller keeps its placeholder.
 */
final class ArtworkLoader {
    interface Callback {
        /** Always invoked on the main thread; {@code bitmap} may be null. */
        void onArtwork(String url, Bitmap bitmap);
    }

    private static final int MAX_REDIRECTS = 6;
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor;
    private final LruCache<String, Bitmap> cache;
    private volatile boolean shutDown;

    ArtworkLoader() {
        executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "pearlite-artwork");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            }
        });
        cache = new LruCache<String, Bitmap>(12 * 1024 * 1024) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount();
            }
        };
    }

    /** Must be called on the main thread. */
    void load(final String url, final int targetPx, final Callback callback) {
        if (shutDown || url == null || url.trim().isEmpty()) {
            return;
        }
        Bitmap cached = cache.get(url);
        if (cached != null && !cached.isRecycled()) {
            callback.onArtwork(url, cached);
            return;
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bitmap = null;
                try {
                    bitmap = fetch(url, targetPx);
                } catch (Throwable ignored) {
                    bitmap = null;
                }
                if (bitmap != null && !shutDown) {
                    cache.put(url, bitmap);
                }
                final Bitmap result = bitmap;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!shutDown) {
                            callback.onArtwork(url, result);
                        }
                    }
                });
            }
        });
    }

    void shutdown() {
        shutDown = true;
        executor.shutdownNow();
        cache.evictAll();
    }

    private static Bitmap fetch(String url, int targetPx) throws Exception {
        String current = url;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            String lower = current.toLowerCase(Locale.US);
            if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
                return null;
            }
            HttpURLConnection connection = (HttpURLConnection) new URL(current).openConnection();
            try {
                connection.setConnectTimeout(6000);
                connection.setReadTimeout(8000);
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setRequestProperty("User-Agent", "PearLiteRemote/1.0 (Android)");
                connection.setRequestProperty("Accept", "image/*");
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        return null;
                    }
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                if (status != 200) {
                    return null;
                }
                String contentType = connection.getContentType();
                if (contentType != null
                        && !contentType.toLowerCase(Locale.US).startsWith("image/")) {
                    return null;
                }
                byte[] data = readAll(connection.getInputStream());
                if (data == null || data.length == 0) {
                    return null;
                }
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                int largest = Math.max(bounds.outWidth, bounds.outHeight);
                int sampleSize = 1;
                int limit = Math.max(targetPx, 128) * 2;
                while (largest / sampleSize > limit && sampleSize < 8) {
                    sampleSize *= 2;
                }
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = sampleSize;
                options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                return bitmap;
            } finally {
                try {
                    connection.disconnect();
                } catch (Exception ignored) {
                    // nothing to clean up
                }
            }
        }
        return null;
    }

    private static byte[] readAll(InputStream input) {
        if (input == null) {
            return null;
        }
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(16 * 1024);
            byte[] chunk = new byte[16 * 1024];
            int total = 0;
            int read;
            while ((read = input.read(chunk)) > 0) {
                total += read;
                if (total > MAX_IMAGE_BYTES) {
                    return null;
                }
                buffer.write(chunk, 0, read);
            }
            return buffer.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            try {
                input.close();
            } catch (Exception ignored) {
                // nothing to clean up
            }
        }
    }
}
