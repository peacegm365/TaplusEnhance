package com.taplus.inject;

import android.app.Activity;
import android.content.Context;
import android.graphics.PointF;
import android.graphics.Region;
import android.os.Bundle;
import android.util.Log;
import android.util.Pair;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import dev.dragshare.catcher.CaptureRules;

/** Supplemental recognition for missing hits and video gesture overlays. */
public final class PressSelection {
    private PressSelection() {}
    private static final String TAG = "TaplusPickedMedia";

    private static int mode(Context context) {
        return context == null ? 1 : android.provider.Settings.System.getInt(
                context.getContentResolver(), "support_long_press_mode", 1);
    }

    static boolean enabled(Context context) {
        try { return mode(context) != 0; }
        catch (RuntimeException | LinkageError failure) {
            Log.w(TAG, "native hold setting unavailable", failure);
            return true; // Defer to the stock detector.
        }
    }

    private static boolean valid(PointF p) {
        return p != null && Float.isFinite(p.x) && Float.isFinite(p.y) && (p.x != 0f || p.y != 0f);
    }

    public static Pair<View, Bundle> fallback(Activity activity, View root, PointF point, PointF other) {
        try {
            if (!PickedMedia.allowed(activity) || root == null || !valid(point)) return null;
            Pair<View, Bundle> hit = find(activity, root, point,
                    valid(other) && mode(activity) == 2 ? other : null, new int[] {256}, 0, false);
            if (hit != null) {
                hit.second.putParcelable("view_rect", LayoutCapture.screenBoundsOf(hit.first));
                hit.second.putParcelableArray("touch_points", new PointF[] {point, other});
            }
            return hit;
        } catch (RuntimeException | LinkageError failure) {
            Log.w(TAG, "supplemental selection failed", failure);
            return null;
        }
    }

    static void selectDanmaku(Activity activity, View view, Bundle result, Bundle screenshot) {
        if (!view.getClass().getName().equals("com.ss.android.ugc.aweme.feed.ui.LongPressLayout")) return;
        CharSequence value = result.getCharSequence("viewContent");
        String label = value == null ? "" : value.toString().trim();
        if (!label.isEmpty() && !label.matches("(?:暂停视频|播放视频|暂停播放|继续播放)(?:[，,]\\s*按钮)?")) return;
        android.os.Parcelable[] points = result.getParcelableArray("touch_points");
        if (points == null && screenshot != null) points = screenshot.getParcelableArray("touch_points");
        if (points == null || points.length == 0 || !(points[0] instanceof PointF)) return;
        PointF point = (PointF) points[0];
        if (!valid(point)) return;
        Pair<View, Bundle> hit;
        try {
            hit = find(activity, view.getRootView(), point, null, new int[] {4096}, 0, true);
        } catch (RuntimeException | LinkageError unavailable) {
            return; // Keep the OEM result when the renderer is unavailable.
        }
        if (hit == null) return;
        result.remove("viewBitmap");
        result.putAll(hit.second);
        if (screenshot != null) {
            screenshot.remove("viewBitmap");
            screenshot.putAll(hit.second);
        }
    }

    private static Pair<View, Bundle> find(Activity activity, View view, PointF point, PointF other,
                                            int[] budget, int depth, boolean danmakuOnly) {
        if (view == null || budget[0]-- <= 0 || depth > 64 || view instanceof EditText
                || view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0f
                || !LayoutCapture.screenBoundsOf(view).contains((int) point.x, (int) point.y)) return null;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            int count = group.getChildCount();
            int[] order = LayoutCapture.drawingOrder(group, count);
            for (int i = count - 1; i >= 0 && budget[0] > 0; i--) {
                View child = group.getChildAt(order == null ? i : order[i]);
                Pair<View, Bundle> hit = find(activity, child, point, other, budget, depth + 1, danmakuOnly);
                if (hit != null) return hit;
            }
        }
        if (danmakuOnly && !CaptureRules.isDanmaku(view)) return null;
        Region area = LayoutCapture.visibleArea(view);
        if (area == null || !area.contains((int) point.x, (int) point.y)) return null;
        if (other != null && !area.contains((int) other.x, (int) other.y)) other = null;
        Bundle result = PickedMedia.attachmentResult(activity, view, point, other, area);
        if (result == null || result.isEmpty() || (danmakuOnly && !result.containsKey("viewContent"))) return null;
        return Pair.create(view, result);
    }
}
