package com.taplus.inject;

import android.app.Activity;
import android.os.Process;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import java.util.WeakHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Called by the live AES client to prove the helper is defined by its loader. */
public final class ClientHealth {
    private ClientHealth() {}

    public static String version() {
        return "0.4.113";
    }

    private static final WeakHashMap<Activity, Hold> HOLDS = new WeakHashMap<>();

    private static final class Hold {
        final long downTime;
        final boolean strict;
        final float firstX;
        final float firstY;
        final float secondX;
        final float secondY;
        final float slopSquared;
        boolean resumed;

        Hold(long downTime, boolean strict, MotionEvent event, float slop) {
            this.downTime = downTime;
            this.strict = strict;
            firstX = event.getX(0);
            firstY = event.getY(0);
            secondX = event.getX(1);
            secondY = event.getY(1);
            slopSquared = slop * slop;
        }

        boolean movedBeyondSlop(MotionEvent event) {
            if (event.getPointerCount() != 2) return false;
            float firstDx = event.getX(0) - firstX;
            float firstDy = event.getY(0) - firstY;
            float secondDx = event.getX(1) - secondX;
            float secondDy = event.getY(1) - secondY;
            return firstDx * firstDx + firstDy * firstDy > slopSquared
                    || secondDx * secondDx + secondDy * secondDy > slopSquared;
        }
    }

    /** Either suppression switch can use the early client-side cancellation when AES is loaded. */
    public static boolean suppressAppHold(Activity activity) {
        if (activity == null) return false;
        android.content.Context context = activity;
        android.content.ContentResolver resolver = context.getContentResolver();
        try {
            if (!"true".equals(Settings.Global.getString(resolver, "taplus_enh_aes_suppress_app_hold"))
                    && !"true".equals(Settings.Global.getString(resolver, "taplus_enh_suppress_app_hold"))) return false;
            if (Settings.System.getInt(resolver, "content_catcher_network_enabled_content_extension", 0) != 1
                    || Settings.System.getInt(resolver, "support_long_press_mode", 1) != 2) return false;
            String pkg = activity.getPackageName();
            if ("com.miui.personalassistant".equals(pkg) || "com.android.systemui".equals(pkg)
                    || "com.miui.home".equals(pkg)) return false;
            return gestureAllowed(context);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static boolean gestureAllowed(android.content.Context context) {
        if (context == null) return false;
        try {
            String pkg = context.getPackageName();
            String raw = Settings.Global.getString(context.getContentResolver(), "taplus_blacklist");
            if (raw == null || raw.trim().isEmpty()) return true;
            JSONArray blocked = new JSONObject(raw).getJSONArray("taplus_blacklist");
            for (int i = 0; i < blocked.length(); i++) {
                if (pkg.equals(blocked.optString(i))) return false;
            }
            return true;
        } catch (JSONException | RuntimeException unavailable) {
            // Leave the app's gesture intact if capture eligibility cannot be determined.
            return false;
        }
    }

    public static int stationaryHoldDelay(Activity activity, int stockDelay) {
        if (activity == null) return stockDelay;
        try {
            int delay = Settings.Global.getInt(((android.content.Context) activity).getContentResolver(),
                    "taplus_enh_native_hold_delay", stockDelay);
            return delay >= 200 && delay <= 2000 && delay % 50 == 0 ? delay : stockDelay;
        } catch (RuntimeException unavailable) {
            return stockDelay;
        }
    }

    public static void acceptAppHold(Activity activity) {
        // The callback marks the OEM hold as accepted; pointer movement may still resume the app.
    }

    /** The OEM detector has already seen an untouched copy of this event. */
    public static boolean gateAppHold(Activity activity, MotionEvent event, View view, boolean pending) {
        if (activity == null || activity.getWindow() == null || view != activity.getWindow().peekDecorView()) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) HOLDS.remove(activity);
        Hold hold = HOLDS.get(activity);
        if (action == MotionEvent.ACTION_POINTER_DOWN && event.getPointerCount() == 2 && pending
                && hold == null && suppressAppHold(activity)) {
            boolean strict = "true".equals(Settings.Global.getString(
                    ((android.content.Context) activity).getContentResolver(), "taplus_enh_suppress_app_hold"));
            hold = new Hold(event.getDownTime(), strict, event,
                    ViewConfiguration.get(activity).getScaledTouchSlop());
            HOLDS.put(activity, hold);
        }
        if (hold == null || hold.downTime != event.getDownTime()) return false;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) HOLDS.remove(activity);
        if (hold.resumed) return false;
        if (!hold.strict && action == MotionEvent.ACTION_MOVE && !pending && event.getPointerCount() == 2
                && hold.movedBeyondSlop(event)) {
            if (resumeAppGesture(activity, hold, event)) {
                hold.resumed = true;
                return false;
            }
        }
        event.setAction(MotionEvent.ACTION_CANCEL);
        return true;
    }

    private static boolean resumeAppGesture(Activity activity, Hold hold, MotionEvent move) {
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
        for (int index = 0; index < 2; index++) {
            properties[index] = new MotionEvent.PointerProperties();
            coords[index] = new MotionEvent.PointerCoords();
            move.getPointerProperties(index, properties[index]);
            move.getPointerCoords(index, coords[index]);
        }
        coords[0].x = hold.firstX;
        coords[0].y = hold.firstY;
        coords[1].x = hold.secondX;
        coords[1].y = hold.secondY;
        try {
            for (int count = 1; count <= 2; count++) {
                int action = count == 1 ? MotionEvent.ACTION_DOWN
                        : MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                MotionEvent start = MotionEvent.obtain(move.getDownTime(), move.getEventTime(), action, count,
                        properties, coords, move.getMetaState(), move.getButtonState(), move.getXPrecision(),
                        move.getYPrecision(), move.getDeviceId(), move.getEdgeFlags(), move.getSource(), move.getFlags());
                try {
                    activity.getWindow().superDispatchTouchEvent(start);
                } finally {
                    start.recycle();
                }
            }
            return true;
        } catch (RuntimeException error) {
            android.util.Log.w("TaplusPickedMedia", "app gesture resume failed", error);
            return false;
        }
    }

    public static long ping(Object interceptor, long challenge) {
        if (ClientHealth.class.getClassLoader() != interceptor.getClass().getClassLoader()) {
            throw new IllegalStateException("AES client and helper have different class loaders");
        }
        android.util.Log.i("TaplusPickedMedia", "AES client health handshake succeeded");
        return challenge ^ Process.myPid();
    }
}