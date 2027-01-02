package com.taplus.inject;

import android.app.Activity;
import android.content.Context;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Bundle;
import android.util.Log;
import android.util.Pair;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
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
        if (!ClientHealth.gestureAllowed(context)) return false;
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
                    valid(other) && mode(activity) == 2 ? other : null, new int[] {256}, 0, false, null);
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

    // A native wallpaper hit is not an empty result, so the ordinary fallback never runs.
    static View foreground(Activity activity, View selected, Bundle result, Bundle screenshot) {
        View root = selected.getRootView();
        if (selected.getWidth() < root.getWidth() * 0.9f || selected.getHeight() < root.getHeight() * 0.5f
                || (result.getInt("catchType") != 2 && !result.containsKey("viewBitmap") && PickedMedia.imageUri(result) == null)
                || result.containsKey("taplus_drawn_rect")
                || result.containsKey("taplus_compose_rect") || result.containsKey("taplus_flutter_rect")
                || selected instanceof SurfaceView || selected instanceof TextureView || selected instanceof android.webkit.WebView)
            return selected;
        android.os.Parcelable[] points = result.getParcelableArray("touch_points");
        if (points == null && screenshot != null) points = screenshot.getParcelableArray("touch_points");
        if (points == null || points.length == 0 || !(points[0] instanceof PointF)) return selected;
        PointF point = (PointF) points[0];
        if (!valid(point)) return selected;
        try {
            Pair<View, Bundle> hit = find(activity, root, point, null, new int[] {256}, 0, false, selected);
            if (hit == null) return selected;
            hit.second.putParcelableArray("touch_points", points);
            hit.second.putParcelable("view_rect", LayoutCapture.screenBoundsOf(hit.first));
            result.clear();
            result.putAll(hit.second);
            if (screenshot != null) {
                screenshot.clear();
                screenshot.putAll(result);
            }
            return hit.first;
        } catch (RuntimeException | LinkageError unavailable) {
            return selected;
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
            hit = find(activity, view.getRootView(), point, null, new int[] {4096}, 0, true, null);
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
                                            int[] budget, int depth, boolean danmakuOnly, View stop) {
        // The traversal is front-to-back. Never inspect anything behind the native hit.
        if (stop != null && view == stop) {
            budget[0] = 0;
            return null;
        }
        if (view == null || budget[0]-- <= 0 || depth > 64 || view instanceof EditText
                || view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0f
                || !LayoutCapture.screenBoundsOf(view).contains((int) point.x, (int) point.y)) return null;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            int count = group.getChildCount();
            int[] order = LayoutCapture.drawingOrder(group, count);
            for (int i = count - 1; i >= 0 && budget[0] > 0; i--) {
                View child = group.getChildAt(order == null ? i : order[i]);
                Pair<View, Bundle> hit = find(activity, child, point, other, budget, depth + 1, danmakuOnly, stop);
                if (hit != null) return hit;
            }
        }
        if (stop != null && budget[0] <= 0) return null;
        if (danmakuOnly && !CaptureRules.isDanmaku(view)) return null;
        Region area = LayoutCapture.visibleArea(view);
        if (area == null || !area.contains((int) point.x, (int) point.y)) return null;
        if (other != null && !area.contains((int) other.x, (int) other.y)) other = null;
        Bundle result = PickedMedia.attachmentResult(activity, view, point, other, area);
        if (stop != null) {
            Rect bounds = result == null ? null : result.getParcelable("taplus_drawn_rect", Rect.class);
            if (bounds == null && result != null) bounds = result.getParcelable("taplus_compose_rect", Rect.class);
            if (bounds == null) bounds = LayoutCapture.screenBoundsOf(view);
            if (bounds.width() >= stop.getWidth() && bounds.height() >= stop.getHeight()) return null;
            if (result == null) {
                if (view instanceof ImageView && PickedMedia.vectorDrawable(view) == null) {
                    android.graphics.Bitmap preview = PickedMedia.layoutDrawableBitmap(view, false, null);
                    if (preview == null) return null;
                    result = new Bundle();
                    result.putParcelable("viewBitmap", preview);
                } else if ((view instanceof TextureView && ((TextureView) view).isAvailable())
                        || (view instanceof SurfaceView && ((SurfaceView) view).getHolder().getSurface().isValid())) {
                    // The portal crops its screenshot to view_rect when a player has no readable source.
                    result = new Bundle();
                } else return null;
                result.putInt("catchType", 2);
            } else if (result.getInt("catchType") != 2) return null;
        }
        if (result == null || result.isEmpty() || (danmakuOnly && !result.containsKey("viewContent"))) return null;
        return Pair.create(view, result);
    }
}
