package com.taplus.inject;

import android.app.Activity;
import android.content.Intent;
import android.graphics.PointF;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** Call the AES single-finger long-press handler directly, without its gesture settings or delay. */
public final class BallTouch implements BiConsumer<Supplier<?>, Intent> {
    private static final String TAG = "TaplusPickedMedia";

    /** A resumed proxy supplies its own interceptor until that specific registration is revoked. */
    @Override public void accept(Supplier<?> source, Intent intent) {
        Object interceptor = source.get();
        Activity activity = activityOf(interceptor);
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            try {
                if (source.get() != interceptor) return;
                if (intent.getBooleanExtra("taplus_card_layout", false)) {
                    LayoutCapture.captureShortcut(activity.getApplicationContext(), intent, activity);
                } else capture(activity, interceptor, intent);
            } catch (Throwable error) {
                Log.w(TAG, "ball request failed", error);
            }
        });
    }

    private static void capture(Activity activity, Object interceptor, Intent intent) throws Exception {
        long age = SystemClock.uptimeMillis() - intent.getLongExtra("at", 0);
        String target = intent.getStringExtra("activity");
        String pick = intent.getStringExtra(PickedMedia.EXTRA_PICK_ID);
        float x = intent.getFloatExtra("x", Float.NaN), y = intent.getFloatExtra("y", Float.NaN);
        if (age < 0 || age > 1500 || target == null || pick == null || !Float.isFinite(x) || !Float.isFinite(y)
                || x < 0 || y < 0 || activity.isFinishing() || activity.isDestroyed()
                || !activity.getPackageName().equals(intent.getPackage())) return;
        String name = activity.getComponentName().getClassName();
        if (!name.equals(target) && !target.startsWith(name + "-") && !name.startsWith(target + "-")) return;
        Window window = activity.getWindow();
        if (window == null || (window.getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) return;
        View decor = window.peekDecorView();
        if (decor == null || !decor.isAttachedToWindow() || !decor.isShown()
                || decor.getWindowVisibility() != View.VISIBLE) return;
        boolean accepted = press(interceptor, decor, x, y);
        Log.i(TAG, "ball single-finger press package=" + activity.getPackageName() + " activity=" + name
                + " accepted=" + accepted + " point=" + (int) x + "," + (int) y + " pick=" + pick);
    }

    /** The Activity AES itself holds; its decor is the only View its long-press entry accepts. */
    private static Activity activityOf(Object interceptor) {
        if (interceptor == null) return null;
        for (Class<?> type = interceptor.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField("a");
                field.setAccessible(true);
                Object value = field.get(interceptor);
                if (value instanceof Activity) return (Activity) value;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean press(Object interceptor, View decor, float x, float y) throws Exception {
        // HyperOS 2 (rubens) names the same single-finger entry n, newer clients name it l.
        for (String entry : new String[]{"l", "n"}) {
            try {
                Method press = interceptor.getClass().getMethod(entry, PointF.class, PointF.class, View.class);
                // A single-finger detector leaves its second touch at its initial (0, 0).
                return Boolean.TRUE.equals(press.invoke(interceptor, new PointF(x, y), new PointF(0, 0), decor));
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException("AES single-finger press");
    }
}
