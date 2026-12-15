package com.taplus.inject;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.View;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Samples only the selected view without changing the live animation's progress. */
final class AnimatedViewRecorder {
    private static final String TAG = "TaplusPickedMedia";
    private static final int MAX_FRAMES = 100;
    private static final long MAX_MS = 4000;
    private static final long FRAME_INTERVAL_MS = 40;
    private static final int MAX_PIXELS = 256 * 1024;
    private AnimatedViewRecorder() {
    }

    static byte[] record(View view, String format) {
        if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) return null;
        int width = view.getWidth(), height = view.getHeight();
        float scale = Math.min(1f, (float) Math.sqrt(MAX_PIXELS / ((double) width * height)));
        return recordByVsync(view, format, scale, Math.max(1, Math.round(width * scale)),
                Math.max(1, Math.round(height * scale)));
    }

    private static byte[] recordByVsync(View view, String format, float scale, int width, int height) {
        int[][] frames = new int[MAX_FRAMES][];
        long[] times = new long[MAX_FRAMES];
        int[] count = {0};
        CountDownLatch done = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
                @Override public void doFrame(long frameTimeNanos) {
                    long now = frameTimeNanos / 1000000L;
                    int index = count[0];
                    if (!view.isAttachedToWindow() || index >= MAX_FRAMES ||
                            (index > 0 && now - times[0] >= MAX_MS)) {
                        done.countDown();
                        return;
                    }
                    if (index == 0 || now - times[index - 1] >= FRAME_INTERVAL_MS - 4) {
                        int[] pixels = draw(view, scale, width, height);
                        if (pixels == null) {
                            done.countDown();
                            return;
                        }
                        frames[index] = pixels;
                        times[index] = now;
                        count[0]++;
                    }
                    Choreographer.getInstance().postFrameCallback(this);
                }
            });
        });
        try {
            if (!done.await(MAX_MS + 1000, TimeUnit.MILLISECONDS)) return null;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return null;
        }
        return encode(frames, times, count[0], width, height, format);
    }

    private static int[] draw(View view, float scale, int width, int height) {
        try {
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.scale(scale, scale);
            view.draw(canvas);
            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            bitmap.recycle();
            return pixels;
        } catch (Throwable error) {
            Log.w(TAG, "record animation frame failed: " + error.getClass().getSimpleName());
            return null;
        }
    }

    static byte[] encodeFrames(int[][] frames, long[] times, int width, int height) {
        return encode(frames, times, frames.length, width, height, "apng");
    }

    private static byte[] encode(int[][] frames, long[] times, int count, int width, int height, String format) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            // Deduplicate first, then derive each delay from the next frame that is actually
            // written. Timing a frame against its dropped neighbour made playback run fast.
            int[] kept = new int[count];
            int keptCount = 0;
            int[] previous = null;
            for (int index = 0; index < count; index++) {
                int[] frame = frames[index];
                if (frame == null) continue;
                if (previous != null && Arrays.equals(previous, frame)) continue;
                previous = frame;
                kept[keptCount++] = index;
            }
            if (keptCount < 2) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            FrameEncoder encoder = FrameEncoder.create(format, out, width, height, keptCount);
            long sampleStep = Math.max(20, (times[count - 1] - times[0]) / (count - 1));
            Log.i(TAG, "animation distinct frames=" + keptCount + " sampled=" + count);
            for (int position = 0; position < keptCount; position++) {
                int index = kept[position];
                int[] frame = frames[index];
                long next = position + 1 < keptCount ? times[kept[position + 1]] : times[count - 1] + sampleStep;
                bitmap.setPixels(frame, 0, width, 0, 0, width, height);
                encoder.add(bitmap, (int) (next - times[index]));
            }
            return out.toByteArray();
        } catch (Exception e) {
            Log.w(TAG, format + " encoding failed", e);
            return null;
        } finally {
            bitmap.recycle();
        }
    }

}
