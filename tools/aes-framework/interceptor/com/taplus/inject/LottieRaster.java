package com.taplus.inject;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.RectF;
import android.util.Log;
import java.lang.reflect.Method;

/**
 * Renders a Lottie/bodymovin JSON with the player the host app already ships, so the frames are
 * evenly spaced and rendered at full resolution instead of being captured from the screen.
 */
final class LottieRaster {
    private static final String TAG = "TaplusPickedMedia";

    static final class Result {
        int[][] frames;
        long[] times;
        int width;
        int height;
    }

    private LottieRaster() {
    }

    static Result render(String json, ClassLoader loader, int frames, int maxSide) {
        if (json == null || json.length() < 32 || loader == null) return null;
        try {
            Class<?> factory = Class.forName("com.airbnb.lottie.LottieCompositionFactory", true, loader);
            Object composition = composition(factory, json);
            if (composition == null) return null;
            Class<?> compositionType = Class.forName("com.airbnb.lottie.LottieComposition", true, loader);
            Class<?> drawableType = Class.forName("com.airbnb.lottie.LottieDrawable", true, loader);
            Object drawable = drawableType.getConstructor().newInstance();
            drawableType.getMethod("setComposition", compositionType).invoke(drawable, composition);
            Method setProgress = drawableType.getMethod("setProgress", float.class);
            Class<?> drawableBase = Class.forName("android.graphics.drawable.Drawable", true, loader);
            Method setBounds = drawableBase.getMethod("setBounds", int.class, int.class, int.class, int.class);
            Method draw = drawableBase.getMethod("draw", Canvas.class);
            long duration = 1000L;
            try {
                Object value = compositionType.getMethod("getDuration").invoke(composition);
                if (value instanceof Number && ((Number) value).longValue() > 0) {
                    duration = ((Number) value).longValue();
                }
            } catch (Throwable ignored) {
                // Keep the default duration.
            }
            int sourceWidth = 512;
            int sourceHeight = 512;
            try {
                Object bounds = compositionType.getMethod("getBounds").invoke(composition);
                if (bounds instanceof RectF) {
                    RectF rect = (RectF) bounds;
                    if (rect.width() > 1 && rect.height() > 1) {
                        sourceWidth = Math.round(rect.width());
                        sourceHeight = Math.round(rect.height());
                    }
                }
            } catch (Throwable ignored) {
                // Square emoji animations are the common case.
            }
            float scale = Math.min(1f, maxSide / (float) Math.max(sourceWidth, sourceHeight));
            int width = Math.max(1, Math.round(sourceWidth * scale));
            int height = Math.max(1, Math.round(sourceHeight * scale));
            Result result = new Result();
            result.width = width;
            result.height = height;
            result.frames = new int[frames][];
            result.times = new long[frames];
            long step = Math.max(20, duration / frames);
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            for (int index = 0; index < frames; index++) {
                setBounds.invoke(drawable, 0, 0, width, height);
                setProgress.invoke(drawable, index / (float) frames);
                canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
                draw.invoke(drawable, canvas);
                int[] pixels = new int[width * height];
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
                result.frames[index] = pixels;
                result.times[index] = index * step;
            }
            bitmap.recycle();
            return result;
        } catch (Throwable error) {
            Log.w(TAG, "render lottie source failed: " + error.getClass().getSimpleName()
                    + (error.getCause() == null ? "" : "/" + error.getCause().getClass().getSimpleName()));
            return null;
        }
    }

    private static Object composition(Class<?> factory, String json) {
        try {
            Method sync = factory.getMethod("fromJsonStringSync", String.class, String.class);
            Object value = sync.invoke(null, json, "taplus");
            if (value != null) return value;
        } catch (Throwable ignored) {
            // Older players only expose the async factory.
        }
        try {
            Method async = factory.getMethod("fromJsonString", String.class, String.class);
            Object pending = async.invoke(null, json, "taplus");
            if (pending == null) return null;
            Method value = pending.getClass().getMethod("getValue");
            return value.invoke(pending);
        } catch (Throwable error) {
            return null;
        }
    }
}