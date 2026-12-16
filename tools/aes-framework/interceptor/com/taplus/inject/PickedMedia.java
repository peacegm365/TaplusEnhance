package com.taplus.inject;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.VectorDrawable;
import android.widget.ImageView;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.VideoView;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import dev.dragshare.catcher.Bridge;

/** Works only on the media source supplied by the native selection. */
public final class PickedMedia {
    private static final String PORTAL = "com.miui.contentextension";
    private static final long LIMIT = 32L * 1024 * 1024;
    private static final String TAG = "TaplusPickedMedia";
    private static final String PICK_ID = "taplus_media_pick";
    static final String EXTRA_PICK_ID = PICK_ID;
    private static final String PICK_BOUNDS = "taplus_media_bounds";
    private static final String WECHAT_VIDEO_VIEW = "com.tencent.mm.plugin.thumbplayer.view.ThumbPlayerVideoView";
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), (task, executor) -> {
                if (executor.getQueue().poll() != null) Log.w(TAG, "queue full: older selection dropped");
                if (!executor.getQueue().offer(task)) Log.w(TAG, "queue full: selection dropped");
            });
    /** Selected view for the capture currently running on the single worker thread. */

    /** Most recent native touch-down and AES long-press, used only for semantic fallback. */
    private static volatile float sTouchDownRawX = Float.NaN;
    private static volatile float sTouchDownRawY = Float.NaN;
    private static volatile long sTouchDownAt;
    private static volatile long sLongPressAt;

    public static void touch(android.view.MotionEvent event) {
        if (event == null) return;
        if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
            sTouchDownRawX = event.getRawX();
            sTouchDownRawY = event.getRawY();
            sTouchDownAt = android.os.SystemClock.uptimeMillis();
            sLongPressAt = 0;
        } else if (event.getActionMasked() == android.view.MotionEvent.ACTION_POINTER_DOWN) {
            Log.i(TAG, "AES pointer down count=" + event.getPointerCount());
        }
    }

    public static void attachLayout(Object interceptor, Activity activity) {
        LayoutCapture.attach(activity, interceptor);
    }

    public static void longPress() {
        sLongPressAt = android.os.SystemClock.uptimeMillis();
        Log.i(TAG, "AES long-press selection entered");
    }

    public static void fromView(Activity activity, View view, Bundle result) {
        fromView(activity, view, result, null, null);
    }

    public static void fromView(Activity activity, View view, Bundle result, Object interceptor) {
        fromView(activity, view, result, null, interceptor);
    }

    public static void fromView(Activity activity, View view, Bundle result, Bundle screenshot) {
        fromView(activity, view, result, screenshot, null);
    }

    public static void fromView(Activity activity, View view, Bundle result, Bundle screenshot, Object interceptor) {
        try {
            if (view == null || !allowed(activity)) {
                Log.i(TAG, "selection skipped: missing view or unavailable/secure activity");
                return;
            }
            if (result == null || result.containsKey(PICK_ID)) return;
            // The interceptor dispatches this screenshot before the original result for the same view.
            String pick = mark(result);
            if (screenshot != null) screenshot.putString(PICK_ID, pick);
            // Snapshot the hit before the async export or a recycled list item can move it.
            Rect bounds = LayoutCapture.screenBoundsOf(view);
            if (!bounds.isEmpty()) {
                result.putParcelable(PICK_BOUNDS, bounds);
                if (screenshot != null) screenshot.putParcelable(PICK_BOUNDS, bounds);
            }
            Context ctx = activity.getApplicationContext();
            Bitmap stockBitmap = result.getParcelable("viewBitmap", Bitmap.class);
            boolean bitmap = stockBitmap != null || result.getInt("catchType", 0) == 2;
            boolean animated = isAnimatedView(view) || isAnimatedDrawable(view);
            if (animated) notifyCapturing(ctx, pick);
            Uri image = parseUri(result.getString("imgUrl"));
            LayoutCapture.attach(activity, interceptor);
            Drawable vector = vectorDrawable(view);
            Bitmap vectorPreview = vector == null ? null : renderDrawable(view, vector, true);
            int vectorRes = vectorPreview == null ? 0 : vectorResourceId(view);
            java.util.List<String> chatSources = snapshotChatSources(ctx, view);
            WORKER.execute(() -> {
                if (vectorPreview == null || !publishVector(ctx, view.getResources(), pick, vectorRes, vectorPreview)) {
                    Uri video = selectedVideo(view, bitmap);
                    Uri bound = bitmap ? Bridge.selectedImageRequestUri(view) : null;
                    Uri request = bound != null ? bound : (bitmap ? nearbyImageRequest(view, new int[] {64}, 0) : null);
                    captureView(ctx, view, pick, video, image, request, bitmap, animated, stockBitmap, chatSources);
                } else {
                    finishCapturing(ctx, pick);
                }
            });
            LayoutCapture.publish(ctx, activity, view, pick, result, image, interceptor);
        } catch (Exception | LinkageError e) {
            logFailure("selected view", e);
        }
    }

    static void fromLayoutNode(Context ctx, Activity activity, View view, String pick, Uri image, Bitmap stockBitmap) {
        fromLayoutResult(ctx, activity, view, pick, null, image, stockBitmap);
    }

    /** 与长按抓取完全同一套逻辑，只换成控件树给出的 pick 和视图。 */
    static void fromLayoutResult(Context ctx, Activity activity, View view, String pick, Bundle result,
                                 Uri image, Bitmap stockBitmap) {
        if (!allowed(activity) || view == null) return;
        try {
            Bitmap hostBitmap = stockBitmap != null ? stockBitmap
                    : (result == null ? null : result.getParcelable("viewBitmap", Bitmap.class));
            int catchType = result == null ? 0 : result.getInt("catchType", 0);
            boolean bitmap = hostBitmap != null || catchType == 2 || image != null
                    || view instanceof android.widget.ImageView;
            boolean animated = isAnimatedView(view) || isAnimatedDrawable(view);
            if (animated) notifyCapturing(ctx, pick);
            Uri source = image != null ? image : (result == null ? null : parseUri(result.getString("imgUrl")));
            Drawable vector = vectorDrawable(view);
            Bitmap vectorPreview = vector == null ? null : renderDrawable(view, vector, true);
            int vectorRes = vectorPreview == null ? 0 : vectorResourceId(view);
            Bitmap fallback = vector == null ? layoutDrawableBitmap(view, animated, hostBitmap) : hostBitmap;
            String guide = GuideAsset.find(view);
            java.util.List<String> chatSources = snapshotChatSources(ctx, view);
            WORKER.execute(() -> {
                if (guide != null) {
                    try {
                        if (capture(ctx, view.getResources().getAssets().open(guide), pick, guide, null, false)) return;
                    } catch (java.io.IOException e) {
                        logFailure(pick + " open guide animation", e);
                    }
                }
                if (vectorPreview != null && publishVector(ctx, view.getResources(), pick, vectorRes, vectorPreview)) {
                    finishCapturing(ctx, pick);
                    return;
                }
                Uri video = selectedVideo(view, bitmap);
                Uri bound = bitmap ? Bridge.selectedImageRequestUri(view) : null;
                Uri request = bound != null ? bound : (bitmap ? nearbyImageRequest(view, new int[] {64}, 0) : null);
                captureView(ctx, view, pick, video, source, request, bitmap, animated, fallback, chatSources);
            });
        } catch (Exception | LinkageError e) {
            logFailure("layout original source", e);
        }
    }

    public static Bundle attachmentResult(Activity activity, View view, Bundle stock) {
        if (stock != null && !stock.isEmpty()) return stock;
        try {
            if (view == null || !allowed(activity)) return stock;
            Bundle semanticText = semanticTextAtTouch(activity, view);
            if (semanticText != null) return semanticText;
            boolean video = videoUri(view) != null;
            if (!video && view instanceof android.view.TextureView && isWeChatPlayer(view)) {
                android.view.TextureView texture = (android.view.TextureView) view;
                int width = texture.getWidth();
                int height = texture.getHeight();
                if (texture.isAvailable() && width > 0 && height > 0) {
                    float scale = Math.min(1f, 1080f / Math.max(width, height));
                    android.graphics.Bitmap frame = texture.getBitmap(Math.max(1, Math.round(width * scale)),
                            Math.max(1, Math.round(height * scale)));
                    if (frame != null) {
                        Bundle result = new Bundle();
                        result.putInt("catchType", 2);
                        result.putParcelable("viewBitmap", frame);
                        return result;
                    }
                }
            }
            if (!video && !Bridge.isSelectedWeChatAttachment(view)) {
                if ("com.tencent.mm".equals(activity.getPackageName())) {
                    Log.i(TAG, "WeChat view has no stock result: " + view.getClass().getName());
                }
                return stock;
            }
            Log.i(TAG, "recognized " + (video ? "selected video" : "WeChat attachment") + " with no stock result");
            Bundle result = new Bundle();
            result.putInt("catchType", video ? 2 : 1);
            if (!video) result.putString("viewContent", "文件");
            return result;
        } catch (Exception | LinkageError e) {
            logFailure("recognize attachment", e);
            return stock;
        }
    }

    private static Bundle semanticTextAtTouch(Activity activity, View view) {
        long downAt = sTouchDownAt;
        long longPressAt = sLongPressAt;
        long now = android.os.SystemClock.uptimeMillis();
        float rawX = sTouchDownRawX;
        float rawY = sTouchDownRawY;
        if (downAt <= 0 || longPressAt < downAt || now - longPressAt < 0 || now - longPressAt > 1500
                || now - downAt > 10000 || Float.isNaN(rawX) || Float.isNaN(rawY)) {
            return null;
        }
        return Bridge.extractSemanticTextAtPoint(activity, view, rawX, rawY);
    }

    private static boolean isWeChatPlayer(View view) {
        if (!"com.tencent.mm".equals(view.getContext().getPackageName())) return false;
        for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
            if (WECHAT_VIDEO_VIEW.equals(type.getName())) return true;
        }
        return false;
    }

    private static Uri selectedVideo(View selected, boolean bitmap) {
        Uri direct = videoUri(selected);
        if (direct != null || !bitmap) return direct;
        Rect selection = new Rect();
        if (!selected.getGlobalVisibleRect(selection)) selection.setEmpty();
        int[] budget = {64};
        View area = selected;
        for (int level = 0; level < 6; level++) {
            if (level > 0 && !(area.getParent() instanceof ViewGroup)) break;
            View skip = level == 0 ? null : area;
            if (skip != null) area = (ViewGroup) area.getParent();
            Uri found = nearbyVideo(area, skip, selection, budget);
            if (found != null) return found;
        }
        return null;
    }

    /** Bound image request of a nearby Drawee view; the selected leaf often only holds a drawable. */
    private static Uri nearbyImageRequest(View view, int[] budget, int depth) {
        if (view == null || budget[0] <= 0 || depth > 5) return null;
        budget[0]--;
        try {
            Uri uri = Bridge.selectedImageRequestUri(view);
            if (uri != null) return uri;
        } catch (Exception | LinkageError ignored) {
            // A view outside the image pipeline simply has no request.
        }
        if (view.getParent() instanceof ViewGroup) {
            Uri parent = nearbyImageRequest((View) view.getParent(), budget, depth + 1);
            if (parent != null) return parent;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount() && budget[0] > 0; i++) {
                Uri child = nearbyImageRequest(group.getChildAt(i), budget, depth + 1);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static Uri nearbyVideo(View view, View skip, Rect selection, int[] budget) {
        if (view == skip || budget[0] <= 0) return null;
        budget[0]--;
        Rect bounds = new Rect();
        if (!view.getGlobalVisibleRect(bounds)) return null;
        boolean overlapped = selection.isEmpty() || Rect.intersects(bounds, selection);
        if (!overlapped) return null;
        Uri uri = videoUri(view);
        if (uri != null) return uri;
        if (!(view instanceof ViewGroup)) return null;
        ViewGroup group = (ViewGroup) view;
        for (int i = group.getChildCount() - 1; i >= 0 && budget[0] > 0; i--) {
            Uri child = nearbyVideo(group.getChildAt(i), skip, selection, budget);
            if (child != null) return child;
        }
        return null;
    }

    static Uri videoUri(View view) {
        try {
            if (view instanceof VideoView) {
                java.lang.reflect.Field field = VideoView.class.getDeclaredField("mUri");
                field.setAccessible(true);
                return (Uri) field.get(view);
            }
            for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
                String name = type.getName();
                if (WECHAT_VIDEO_VIEW.equals(name) && "com.tencent.mm".equals(view.getContext().getPackageName())) {
                    String path = (String) type.getMethod("getVideoPath").invoke(view);
                    Log.i("TaplusPickedMedia", "WeChat player path=" + describe(path));
                    if (path == null || path.isEmpty()) path = playerFieldPath(view, type);
                    if (path == null) return null;
                    if (path.startsWith("/")) {
                        File file = new File(path);
                        if (file.isFile() && file.canRead()) return Uri.fromFile(file);
                        return null;
                    }
                    Uri uri = path.startsWith("file://") ? Uri.parse(path) : parseUri(path);
                    if (uri != null && !"content".equals(uri.getScheme()) && isLoopback(uri.getHost())) return null;
                    return uri;
                }
                if ("androidx.media3.ui.PlayerView".equals(name) || "com.google.android.exoplayer2.ui.PlayerView".equals(name)) {
                    Object player = type.getMethod("getPlayer").invoke(view);
                    if (player == null) return null;
                    Object item = player.getClass().getMethod("getCurrentMediaItem").invoke(player);
                    if (item == null) return null;
                    Object source = item.getClass().getField("localConfiguration").get(item);
                    return source == null ? null : (Uri) source.getClass().getField("uri").get(source);
                }
            }
        } catch (Exception | LinkageError e) {
            logFailure("read selected player source", e);
        }
        return null;
    }

    private static String describe(String path) {
        if (path == null) return "null";
        return path.length() <= 110 ? path : path.substring(0, 110) + "…";
    }

    /** Fallback for players whose accessor returns nothing: read their own String fields. */
    private static String playerFieldPath(View view, Class<?> type) {
        for (Class<?> owner = type; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
            for (java.lang.reflect.Field field : owner.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) continue;
                try {
                    field.setAccessible(true);
                    String value = (String) field.get(view);
                    if (value == null || value.isEmpty()) continue;
                    if (value.startsWith("/") || value.startsWith("file://") || value.startsWith("http")) {
                        Log.i(TAG, "WeChat player field " + field.getName() + "=" + describe(value));
                        return value;
                    }
                } catch (Exception | LinkageError ignored) {
                    // Fields the runtime hides are simply not candidates.
                }
            }
        }
        return null;
    }

    private static boolean isLoopback(String host) {
        return "localhost".equalsIgnoreCase(host) || "::1".equals(host) || "[::1]".equals(host)
                || (host != null && host.startsWith("127."));
    }

    private static void captureView(Context ctx, View view, String pick, Uri video, Uri image,
                                    Uri request, boolean bitmap, boolean animated, Bitmap stockBitmap,
                                    java.util.List<String> chatSources) {
        boolean found = captureViewSources(ctx, view, pick, video, image, request, bitmap, animated, stockBitmap, chatSources);
        if (!found && animated && isChatStickerView(ctx, view)
                && "true".equals(android.provider.Settings.Global.getString(ctx.getContentResolver(),
                    "taplus_enh_aes_sticker_frame_capture"))) {
            found = publishAnimation(ctx, view, pick);
        }
        if (!found && stockBitmap != null && !stockBitmap.isRecycled()) {
            found = publishStockBitmap(ctx, pick, stockBitmap);
        }
        if (!found) finishCapturing(ctx, pick);
    }

    private static void finishCapturing(Context ctx, String pick) {
        try {
            ctx.sendBroadcast(new Intent("com.taplus.enhance.MEDIA_CAPTURE_FINISHED").setPackage(PORTAL)
                    .putExtra(PICK_ID, pick));
        } catch (RuntimeException ignored) { }
    }

    private static void notifyCapturing(Context ctx, String pick) {
        try {
            Intent intent = new Intent("com.taplus.enhance.MEDIA_CAPTURING").setPackage(PORTAL)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(PICK_ID, pick);
            ctx.sendBroadcast(intent);
        } catch (Throwable ignored) {
            // The popup simply keeps its normal tabs when the hint cannot be delivered.
        }
    }

    private static boolean captureViewSources(Context ctx, View view, String pick, Uri video,
                                              Uri image, Uri request, boolean bitmap, boolean animated, Bitmap stockBitmap,
                                              java.util.List<String> chatSources) {
        try {
            for (String paired : Bridge.selectedMotionPhotoVideos(view)) {
                if (captureMotionPhotoPair(ctx, view, pick, Uri.parse(paired), image, request, stockBitmap)) return true;
            }
            if (video != null && captureSource(ctx, video, pick)) return true;
            if ((isChatStickerView(ctx, view) || isDouyinFrescoView(ctx, view))
                    && captureChatStickerOriginal(ctx, view, pick, chatSources)) return true;
            Bundle source = Bridge.resolveSelectedFile(view);
            Log.i(TAG, pick + " file source=" + (source != null) + " attachment="
                    + (source != null && source.getBoolean("selectedAttachment")));
            if (source != null) {
                ParcelFileDescriptor pfd = source.getParcelable("filePfd", ParcelFileDescriptor.class);
                if (pfd != null && capture(ctx, new ParcelFileDescriptor.AutoCloseInputStream(pfd),
                        pick, source.getString("fileName"), source.getString("mimeType"),
                        source.getBoolean("selectedAttachment"), view.getClass().getClassLoader(), bitmap && !animated)) return true;
            }
            InputStream animation = Bridge.openSelectedAnimation(view);
            Log.i(TAG, pick + " animation source=" + (animation != null));
            if (capture(ctx, animation, pick, null, null, false, view.getClass().getClassLoader())) return true;
            if (bitmap) {
                for (File file : Bridge.selectedVideoFiles(view)) {
                    if (captureSource(ctx, Uri.fromFile(file), pick)) return true;
                }
            }
            Uri drawable = bitmap || animated ? drawableSource(view) : null;
            if (captureSource(ctx, drawableEmbeddedSource(ctx, view, pick), pick)) return true;
            if (captureSource(ctx, image, pick, bitmap && !animated)) return true;
            if (!java.util.Objects.equals(drawable, image) && captureSource(ctx, drawable, pick, bitmap && !animated)) return true;
            if (request != null && !request.equals(image) && !request.equals(drawable)
                    && captureSource(ctx, request, pick, bitmap && !animated)) return true;
            Uri fallback = source == null ? null : parseUri(source.getString("imageUrl"));
            if (fallback != null && !fallback.equals(image) && !fallback.equals(request)
                    && captureSource(ctx, fallback, pick, bitmap && !animated)) return true;
            for (String candidate : Bridge.selectedMediaCandidates(view)) {
                if (captureSource(ctx, parseUri(candidate), pick)) return true;
            }
            Log.i(TAG, pick + " source report view=" + view.getClass().getName() + " video=" + video
                    + " image=" + image + " request=" + request + " candidates="
                    + Bridge.selectedMediaCandidates(view).size() + " animated=" + animated);
            Log.w(TAG, pick + " no usable original");
        } catch (Exception | LinkageError e) {
            logFailure(pick + " resolve selected source", e);
        }
        return false;
    }

    static Drawable vectorDrawable(View view) {
        if (!(view instanceof ImageView)) return null;
        Drawable drawable = ((ImageView) view).getDrawable();
        Drawable current = drawable;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current instanceof VectorDrawable || "androidx.vectordrawable.graphics.drawable.VectorDrawableCompat"
                    .equals(current.getClass().getName())) return drawable;
            Drawable child = current instanceof android.graphics.drawable.DrawableWrapper
                    ? ((android.graphics.drawable.DrawableWrapper) current).getDrawable() : current.getCurrent();
            if (child == current) break;
            current = child;
        }
        return null;
    }

    /** Prefer the selected ImageView's pixels to a stock crop when no file is available. */
    private static Bitmap layoutDrawableBitmap(View view, boolean animated, Bitmap stockBitmap) {
        if (animated || !(view instanceof ImageView)) return stockBitmap;
        Drawable drawable = ((ImageView) view).getDrawable();
        if (drawable == null || drawable.getAlpha() == 0 || drawable instanceof ColorDrawable) return stockBitmap;
        // The backing bitmap can be a white mask: draw through the Drawable to keep its tint.
        Bitmap rendered = renderDrawable(view, drawable, false);
        return rendered != null ? rendered : stockBitmap;
    }

    private static int vectorResourceId(View view) {
        try {
            // ImageView clears mResource when its drawable is replaced directly.
            java.lang.reflect.Field field = ImageView.class.getDeclaredField("mResource");
            field.setAccessible(true);
            return field.getInt(view);
        } catch (Exception | LinkageError ignored) {
            return 0;
        }
    }

    /** Render the selected drawable, not its window or background. */
    private static Bitmap renderDrawable(View view, Drawable drawable, boolean vector) {
        if (Looper.myLooper() != Looper.getMainLooper()) return null;
        Rect bounds = new Rect(drawable.getBounds());
        int width = drawable.getIntrinsicWidth() > 0 ? drawable.getIntrinsicWidth() : view.getWidth();
        int height = drawable.getIntrinsicHeight() > 0 ? drawable.getIntrinsicHeight() : view.getHeight();
        if (drawable instanceof android.graphics.drawable.BitmapDrawable) {
            Bitmap source = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (source != null && !source.isRecycled()) {
                width = source.getWidth();
                height = source.getHeight();
            }
        }
        if (width <= 0 || height <= 0) return null;
        float scale = 2048f / Math.max(width, height);
        if (!vector) scale = Math.min(1f, scale);
        Bitmap bitmap = null;
        try {
            int targetWidth = Math.max(1, Math.round(width * scale));
            int targetHeight = Math.max(1, Math.round(height * scale));
            drawable.setBounds(0, 0, targetWidth, targetHeight);
            if (vector) {
                Bitmap rendered = renderVectorPreview(drawable, targetWidth, targetHeight);
                if (rendered != null) return rendered;
            }
            bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888);
            drawable.draw(new Canvas(bitmap));
            return bitmap;
        } catch (Exception | LinkageError e) {
            if (bitmap != null) bitmap.recycle();
            logFailure("render selected vector", e);
            return null;
        } finally {
            drawable.setBounds(bounds);
        }
    }

    private static Bitmap renderVectorPreview(Drawable drawable, int width, int height) {
        try {
            java.lang.reflect.Method render = android.graphics.HardwareRenderer.class.getDeclaredMethod(
                    "createHardwareBitmap", android.graphics.RenderNode.class, int.class, int.class);
            android.graphics.RenderNode node = new android.graphics.RenderNode("Taplus vector preview");
            node.setPosition(0, 0, width, height);
            Canvas canvas = node.beginRecording();
            try {
                // Keep the live wrapper, including tint, theme and state already applied by the app.
                drawable.draw(canvas);
            } finally { node.endRecording(); }
            Bitmap hardware = (Bitmap) render.invoke(null, node, width, height);
            if (hardware == null) return null;
            try { return hardware.copy(Bitmap.Config.ARGB_8888, false); }
            finally { hardware.recycle(); }
        } catch (Exception | LinkageError ignored) {
            return null; // The drawable can still be rendered into a software bitmap at full size.
        }
    }

    /** Keep the resource bytes and the high-resolution preview in separate transfer slots. */
    private static boolean publishVector(Context ctx, android.content.res.Resources resources, String pick,
                                         int resourceId, Bitmap bitmap) {
        File png = null;
        File xml = null;
        try {
            png = File.createTempFile("taplus_vector_", ".png", ctx.getCacheDir());
            try (OutputStream out = new java.io.FileOutputStream(png)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return false;
            }
            if (resourceId != 0) {
                try (android.content.res.XmlResourceParser parser = resources.getXml(resourceId)) {
                    int event;
                    do { event = parser.next(); } while (event != org.xmlpull.v1.XmlPullParser.START_TAG
                            && event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT);
                    if (event == org.xmlpull.v1.XmlPullParser.START_TAG && "vector".equals(parser.getName())) {
                        xml = File.createTempFile("taplus_vector_", ".xml", ctx.getCacheDir());
                        try (InputStream in = resources.openRawResource(resourceId);
                             OutputStream out = new java.io.FileOutputStream(xml)) {
                            copy(in, out);
                        }
                        String name = resources.getResourceEntryName(resourceId) + ".xml";
                        if (publish(ctx, xml, pick, name, null, "application/vnd.android.vector+xml", null, png)) return true;
                    }
                } catch (Exception | LinkageError e) {
                    logFailure(pick + " read vector resource", e);
                }
            }
            return publish(ctx, png, pick, "Taplus_vector_preview.png", null,
                    "application/vnd.taplus.vector-preview", null);
        } catch (Exception e) {
            logFailure(pick + " publish vector preview", e);
            return false;
        } finally {
            bitmap.recycle();
            if (png != null) png.delete();
            if (xml != null) xml.delete();
        }
    }

    /** A rendered vector or the host's decoded image, not a screen crop. */
    private static boolean publishStockBitmap(Context ctx, String pick, Bitmap bitmap) {
        File file = null;
        try {
            file = File.createTempFile("taplus_bitmap_", ".png", ctx.getCacheDir());
            try (OutputStream out = new java.io.FileOutputStream(file)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return false;
            }
            return publish(ctx, file, pick, null, null, "image/png", null);
        } catch (Exception e) {
            logFailure(pick + " publish host bitmap", e);
            return false;
        } finally {
            if (file != null) file.delete();
        }
    }

    /** Publishes the captured Lottie JSON unchanged: the portal side renders it with its own player. */
    private static boolean publishVectorAnimation(Context ctx, File file, String pick) {
        try {
            String name = file.getName();
            if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".json")) name = "Taplus_animation.json";
            Log.i(TAG, pick + " vector source published as json bytes=" + file.length());
            return publish(ctx, file, pick, name, "json", null, null);
        } catch (Exception | LinkageError e) {
            logFailure(pick + " publish vector source", e);
            return false;
        }
    }

    private static void collectKeyedTagValues(View view, java.util.Set<Object> out) {
        for (Class<?> owner = view.getClass(); owner != null; owner = owner.getSuperclass()) {
            try {
                java.lang.reflect.Field field = owner.getDeclaredField("mKeyedTags");
                field.setAccessible(true);
                Object tags = field.get(view);
                if (tags instanceof android.util.SparseArray) {
                    android.util.SparseArray<?> values = (android.util.SparseArray<?>) tags;
                    for (int i = 0; i < values.size(); i++) {
                        Object value = values.valueAt(i);
                        if (value != null && value.getClass().getName().startsWith("com.tencent.")) out.add(value);
                    }
                }
                return;
            } catch (NoSuchFieldException ignored) {
                // Continue into View's superclass on framework builds that move the field.
            } catch (Exception | LinkageError e) {
                Log.w(TAG, "QQ keyed-tag scan unavailable: " + e.getClass().getSimpleName());
                return;
            }
        }
    }

    private static String qqLibraLocalPath(Object request) {
        if (request == null) return null;
        Object option = invokeNoArg(request, "getOption");
        if (option == null) option = readOptionField(request);
        String path = invokeStringNoArg(option, "getLocalPath");
        if (path == null) path = readPathField(option);
        if (path == null) path = invokeStringNoArg(request, "getLocalPath");
        return path;
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null) return null;
        for (Class<?> owner = target.getClass(); owner != null; owner = owner.getSuperclass()) {
            try {
                java.lang.reflect.Method method = owner.getDeclaredMethod(name);
                method.setAccessible(true);
                return method.invoke(target);
            } catch (NoSuchMethodException ignored) {
                // Keep walking superclasses.
            } catch (Exception | LinkageError ignored) {
                return null;
            }
        }
        return null;
    }

    private static String invokeStringNoArg(Object target, String name) {
        Object value = invokeNoArg(target, name);
        return value instanceof String ? (String) value : null;
    }

    private static Object readOptionField(Object request) {
        for (Class<?> owner = request.getClass(); owner != null; owner = owner.getSuperclass()) {
            for (java.lang.reflect.Field field : owner.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) ||
                        !field.getName().toLowerCase(java.util.Locale.ROOT).contains("option")) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(request);
                    if (value != null) return value;
                } catch (Exception | LinkageError ignored) { }
            }
        }
        return null;
    }

    private static String readPathField(Object option) {
        if (option == null) return null;
        for (Class<?> owner = option.getClass(); owner != null; owner = owner.getSuperclass()) {
            for (java.lang.reflect.Field field : owner.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) continue;
                String name = field.getName().toLowerCase(java.util.Locale.ROOT);
                if (!name.contains("path") && !name.contains("file")) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(option);
                    if (value instanceof String && ((String) value).startsWith("/")) return (String) value;
                } catch (Exception | LinkageError ignored) { }
            }
        }
        return null;
    }

    private static java.util.List<String> snapshotChatSources(Context ctx, View view) {
        if (!"com.ss.android.ugc.aweme".equals(ctx.getPackageName()) || !isChatStickerView(ctx, view))
            return java.util.Collections.emptyList();
        return douyinChatSources(view);
    }

    /** Read only this row's GifCellUI, while its binding still belongs to the selected view. */
    static java.util.List<String> douyinChatSources(View selected) {
        java.util.List<String> out = new java.util.ArrayList<>();
        View current = selected;
        for (int depth = 0; current != null && depth < 12; depth++) {
            Object holder = boundField(current.getLayoutParams(), "mViewHolder");
            if (holder != null) {
                // CellComposeViewHolder.n is its cell UI list (Douyin 41.5.0).
                Object cells = boundField(holder, "n");
                if (!(cells instanceof Iterable)) return out;
                int count = 0;
                for (Object cell : (Iterable<?>) cells) {
                    if (count++ >= 64) break;
                    if (cell == null || !"com.ss.android.ugc.aweme.im.business.chat.msgcell.common.content.root.gif.GifCellUI"
                            .equals(cell.getClass().getName()) || boundField(cell, "q") != selected) continue;
                    Object content = boundField(cell, "r");
                    appendChatUrls(boundField(boundField(content, "animateUrl"), "urlModel"), out);
                    appendChatUrls(boundField(content, "url"), out);
                    return out;
                }
                return out; // Never walk past this row into an outer list or another message.
            }
            android.view.ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
        }
        return out;
    }

    private static Object boundField(Object node, String name) {
        for (Class<?> owner = node == null ? null : node.getClass(); owner != null; owner = owner.getSuperclass()) {
            try {
                java.lang.reflect.Field field = owner.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(node);
            } catch (NoSuchFieldException ignored) {
                // The holder's fields can be declared on its base class.
            } catch (Exception | LinkageError ignored) {
                return null;
            }
        }
        return null;
    }

    private static void appendChatUrls(Object model, java.util.List<String> out) {
        Object urls = boundField(model, "urlList");
        if (urls instanceof Iterable) {
            int count = 0;
            for (Object url : (Iterable<?>) urls) {
                if (count++ >= 8) break;
                appendChatUrl(url, out);
            }
        }
        appendChatUrl(boundField(model, "uri"), out);
    }

    private static void appendChatUrl(Object value, java.util.List<String> out) {
        if (!(value instanceof String) || out.size() >= 8) return;
        String url = (String) value;
        if (url.length() > 8192 || out.contains(url)) return;
        String scheme = Uri.parse(url).getScheme();
        if ("https".equals(scheme) || "http".equals(scheme) || "file".equals(scheme) || "content".equals(scheme))
            out.add(url);
    }

    private static boolean captureChatStickerOriginal(Context ctx, View view, String pick,
                                                       java.util.List<String> chatSources) {
        try {
            if ("com.tencent.mobileqq".equals(ctx.getPackageName())) {
                // QQ versions may rename the keyed-tag resource; the bound Libra request is the
                // source of truth, so try the known tag and then inspect View's keyed tags.
                java.util.LinkedHashSet<Object> requests = new java.util.LinkedHashSet<>();
                int tag = view.getResources().getIdentifier("vby", "id", ctx.getPackageName());
                Object tagged = tag == 0 ? null : view.getTag(tag);
                if (tagged != null) requests.add(tagged);
                collectKeyedTagValues(view, requests);
                for (Object request : requests) {
                    String path = qqLibraLocalPath(request);
                    if (path != null && path.startsWith("/") && captureSource(ctx, Uri.fromFile(new File(path)), pick)) {
                        Log.i(TAG, pick + " QQ bound request original captured type=" + request.getClass().getName());
                        return true;
                    }
                }
                Drawable drawable = view instanceof ImageView ? ((ImageView) view).getDrawable() : null;
                for (Class<?> type = drawable == null ? null : drawable.getClass(); type != null; type = type.getSuperclass()) {
                    if (!"com.tencent.image.URLDrawable".equals(type.getName())) continue;
                    File local = (File) type.getMethod("getFileInLocal").invoke(drawable);
                    if (local != null && local.isFile() && captureSource(ctx, Uri.fromFile(local), pick)) return true;
                    java.net.URL url = (java.net.URL) type.getMethod("getURL").invoke(drawable);
                    return url != null && captureUri(ctx, parseUri(url.toString()), pick, false);
                }
                Log.i(TAG, pick + " QQ bound request candidates=" + requests.size() + " tagId=" + tag);
                return false;
            }
            ClassLoader loader = view.getClass().getClassLoader();
            Class<?> requestType = Class.forName("com.facebook.imagepipeline.request.ImageRequest", false, loader);
            java.util.LinkedHashSet<Object> requests = new java.util.LinkedHashSet<>();
            Object controller = null;
            try {
                Class<?> drawee = Class.forName("com.facebook.drawee.view.DraweeView", false, loader);
                controller = drawee.getMethod("getController").invoke(view);
                collectDouyinControllerRequests(controller, requestType, requests);
            } catch (Exception | LinkageError e) {
                logFailure(pick + " sticker controller", e);
            }
            // The controller can be detached while a sent message scrolls; walk the view graph too.
            if (requests.isEmpty()) {
                scanForImageRequests(controller == null ? view : controller, requestType, requests);
            }
            if (requests.isEmpty()) scanForImageRequests(view, requestType, requests);
            Log.i(TAG, pick + " Douyin requests=" + requests.size() + " boundChatSources=" + chatSources.size()
                    + " controller=" + (controller == null ? "null" : controller.getClass().getName()));
            for (Object bound : requests) {
                if (captureDouyinRequest(ctx, pick, loader, requestType, bound)) return true;
            }
            for (String url : chatSources) {
                Object bound;
                try {
                    bound = requestType.getMethod("fromUri", String.class).invoke(null, url);
                } catch (Exception | LinkageError ignored) {
                    if (captureSource(ctx, Uri.parse(url), pick)) return true;
                    continue;
                }
                if (bound != null && captureDouyinRequest(ctx, pick, loader, requestType, bound)) {
                    Log.i(TAG, pick + " Douyin selected chat model original captured");
                    return true;
                }
            }
            return false;
        } catch (Exception | LinkageError e) {
            logFailure(pick + " bound sticker original", e);
            return false;
        }
    }

    private static void collectDouyinControllerRequests(Object controller, Class<?> requestType,
                                                       java.util.Set<Object> requests)
            throws ReflectiveOperationException {
        String requestField = null;
        String supplierField = null;
        for (Class<?> type = controller == null ? null : controller.getClass(); type != null; type = type.getSuperclass()) {
            switch (type.getName()) {
                case "com.im.infra.async_fresco.originfresco.IMPipelineDraweeController":
                    // IM's async controller is a separate hierarchy, not a Fresco PipelineDraweeController.
                    supplierField = "I";
                    break;
                case "com.im.infra.async_fresco.originfresco.IMAbstractDraweeController":
                    requestField = "v";
                    break;
                case "com.facebook.drawee.backends.pipeline.PipelineDraweeController":
                    supplierField = "N";
                    break;
                case "com.facebook.drawee.controller.AbstractDraweeController":
                    requestField = "y";
                    break;
            }
            if (requestField != null) {
                java.lang.reflect.Field field = type.getDeclaredField(requestField);
                field.setAccessible(true);
                Object request = field.get(controller);
                if (requestType.isInstance(request)) requests.add(request);
                break;
            }
        }
        if (supplierField != null) {
            collectDouyinRequests(controller.getClass().getField(supplierField).get(controller), requestType, requests, 0);
        }
    }

    /** Last resort: any ImageRequest reachable from the sticker's view or controller graph. */
    private static void scanForImageRequests(Object root, Class<?> requestType, java.util.Set<Object> requests) {
        try {
            scanImageRequests(root, requestType, requests, 0,
                    new java.util.IdentityHashMap<>(), new int[] {300});
        } catch (Exception | LinkageError ignored) {
            // A partial walk is still useful.
        }
    }

    private static void scanImageRequests(Object node, Class<?> requestType, java.util.Set<Object> requests,
                                          int depth, java.util.IdentityHashMap<Object, Boolean> seen, int[] budget) {
        if (node == null || depth > 5 || budget[0] <= 0 || requests.size() >= 12) return;
        if (requestType.isInstance(node)) {
            requests.add(node);
            return;
        }
        if (node instanceof Context || node instanceof android.graphics.Bitmap || node instanceof android.graphics.Paint
                || node instanceof android.graphics.Rect || node instanceof Runnable
                || node instanceof java.util.concurrent.Executor || node instanceof android.os.IBinder) return;
        if (seen.put(node, Boolean.TRUE) != null) return;
        budget[0]--;
        for (Class<?> owner = node.getClass(); owner != null; owner = owner.getSuperclass()) {
            if (!"X.17HA".equals(owner.getName())) continue;
            // The supplier builds its request lazily, so the request never sits in a plain field.
            try {
                Object request = owner.getMethod("LIZIZ").invoke(node);
                if (requestType.isInstance(request)) requests.add(request);
            } catch (Throwable ignored) {
                // A supplier that refuses to build is simply skipped.
            }
            return;
        }
        if (node instanceof Iterable) {
            for (Object item : (Iterable<?>) node) scanImageRequests(item, requestType, requests, depth + 1, seen, budget);
            return;
        }
        Object[] values = new Object[24];
        int count = 0;
        try {
            for (Class<?> owner = node.getClass(); owner != null && owner != Object.class && count < values.length;
                 owner = owner.getSuperclass()) {
                for (java.lang.reflect.Field field : owner.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                    String name = field.getName();
                    // Parents walk back into the whole window; contexts and attach info are huge.
                    if ("mParent".equals(name) || "mContext".equals(name) || "mAttachInfo".equals(name)) continue;
                    try {
                        field.setAccessible(true);
                        Object value = field.get(node);
                        if (value != null && count < values.length) values[count++] = value;
                    } catch (Throwable ignored) {
                        // Inaccessible fields are skipped.
                    }
                }
            }
        } catch (Throwable ignored) {
            // A partial walk is still useful.
        }
        for (int index = 0; index < count; index++) {
            scanImageRequests(values[index], requestType, requests, depth + 1, seen, budget);
        }
    }

    private static void collectDouyinRequests(Object supplier, Class<?> requestType,
                                              java.util.Set<Object> requests, int depth)
            throws ReflectiveOperationException {
        if (supplier == null || depth > 2) return;
        Class<?> type = supplier.getClass();
        for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
            if (!"X.17HA".equals(owner.getName())) continue;
            Object request = owner.getMethod("LIZIZ").invoke(supplier);
            if (requestType.isInstance(request)) requests.add(request);
            return;
        }
        switch (type.getName()) {
            case "com.facebook.datasource.FirstAvailableDataSourceSupplier":
            case "com.facebook.datasource.IncreasingQualityDataSourceSupplier":
                java.util.List<?> children = (java.util.List<?>) type.getField("LIZ").get(supplier);
                for (int i = 0; i < Math.min(12, children.size()); i++) {
                    collectDouyinRequests(children.get(i), requestType, requests, depth + 1);
                }
                break;
        }
    }

    private static boolean captureDouyinRequest(Context ctx, String pick, ClassLoader loader,
                                                Class<?> requestType, Object request)
            throws ReflectiveOperationException {
        Uri uri = (Uri) requestType.getMethod("getSourceUri").invoke(request);
        try {
            Class<?> factoryType = Class.forName("com.facebook.imagepipeline.core.ImagePipelineFactory", false, loader);
            Object factory = factoryType.getMethod("getInstance").invoke(null);
            Object pipeline = factoryType.getMethod("getImagePipeline").invoke(factory);
            Object keys = pipeline.getClass().getMethod("getCacheKeyFactory").invoke(pipeline);
            Object key = pipeline.getClass().getMethod("getCacheKeyFactory").getReturnType()
                    .getMethod("getEncodedCacheKey", requestType, Object.class).invoke(keys, request, null);
            Class<?> cacheType = Class.forName("com.facebook.cache.disk.FileCache", false, loader);
            Class<?> keyType = Class.forName("com.facebook.cache.common.CacheKey", false, loader);
            Object cache;
            // Match Fresco's cache choice for this request; IM can use a named cache.
            Enum<?> choice = (Enum<?>) requestType.getField("LIZ").get(request);
            switch (choice.name()) {
                case "SMALL":
                    cache = factoryType.getMethod("LJIJJLI").invoke(factory);
                    break;
                case "CUSTOM":
                    java.util.Map<?, ?> caches = (java.util.Map<?, ?>) factoryType.getMethod("LJIIJ").invoke(factory);
                    cache = caches.get(requestType.getField("LJIL").get(request));
                    break;
                default:
                    cache = factoryType.getMethod("getMainFileCache").invoke(factory);
                    break;
            }
            Object resource = cache == null ? null : cacheType.getMethod("getResource", keyType).invoke(cache, key);
            if (resource != null) {
                Class<?> binary = Class.forName("com.facebook.binaryresource.BinaryResource", false, loader);
                InputStream bytes = (InputStream) binary.getMethod("LIZ").invoke(resource);
                if (capture(ctx, bytes, pick, null, null, false)) {
                    Log.i(TAG, pick + " Douyin Fresco original captured");
                    return true;
                }
            }
        } catch (Exception | LinkageError e) {
            logFailure(pick + " sticker disk cache", e);
        }
        return captureSource(ctx, uri, pick);
    }

    private static boolean isDouyinFrescoView(Context ctx, View view) {
        if (!"com.ss.android.ugc.aweme".equals(ctx.getPackageName())) return false;
        for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
            if ("com.facebook.drawee.view.DraweeView".equals(type.getName())) return true;
        }
        return false;
    }

    private static boolean isChatStickerView(Context ctx, View view) {
        String pkg = ctx.getPackageName();
        String name = view.getClass().getName();
        return ("com.tencent.mobileqq".equals(pkg) && "com.tencent.mobileqq.qqui.widget.RoundBubbleImageView".equals(name))
                || ("com.ss.android.ugc.aweme".equals(pkg)
                    && "com.ss.android.ugc.aweme.im.business.chat.msgcell.vh.gif.ReverseRemoteImageView".equals(name));
    }

    /** Records only the selected sticker, not the overlaid portal window. */
    private static boolean publishAnimation(Context ctx, View view, String pick) {
        if (view == null) return false;
        File tmp = null;
        try {
            String format = "gif";
            byte[] animation = AnimatedViewRecorder.record(view, format);
            if (animation == null || animation.length < 64) return false;
            tmp = File.createTempFile("taplus_anim_", "." + format, ctx.getCacheDir());
            try (OutputStream out = new java.io.FileOutputStream(tmp)) { out.write(animation); }
            Log.i(TAG, pick + " recorded " + format + " animation bytes=" + animation.length);
            return publish(ctx, tmp, pick, "Taplus_animation", format, null, null);
        } catch (Exception | LinkageError e) {
            logFailure(pick + " publish view animation", e);
            return false;
        } finally {
            if (tmp != null) tmp.delete();
        }
    }

    private static boolean isAnimatedView(View view) {
        for (Class<?> type = view.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            String name = type.getName().toLowerCase(java.util.Locale.ROOT);
            if (name.contains("gif") || name.contains("animated") || name.contains("lottie")
                    || name.contains("emoji") || name.contains("sticker")) return true;
        }
        return false;
    }

    /** Lottie/bodymovin JSON: the animation source QQ ships instead of an image file. */
    private static boolean looksLikeVectorAnimation(File file) {
        if (file.length() < 32 || file.length() > LIMIT) return false;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            int first;
            do { first = in.read(); } while (first >= 0 && first <= 32);
            if (first != '{') return false;
            return looksLikeVectorAnimation(new java.io.FileInputStream(file));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean looksLikeVectorAnimation(InputStream input) {
        try (android.util.JsonReader reader = new android.util.JsonReader(new java.io.InputStreamReader(
                input, java.nio.charset.StandardCharsets.UTF_8))) {
            reader.beginObject();
            boolean layers = false, rate = false;
            while (reader.hasNext()) {
                String key = reader.nextName();
                if ("layers".equals(key) && reader.peek() == android.util.JsonToken.BEGIN_ARRAY) layers = true;
                if ("fr".equals(key) && reader.peek() == android.util.JsonToken.NUMBER) rate = true;
                if (layers && rate) return true;
                reader.skipValue();
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * QQ decodes the sticker itself and keeps the downloaded bytes on the drawable graph instead of a
     * file path, so walk that graph and publish the original GIF bytes when they are still there.
     */
    private static Uri drawableEmbeddedSource(Context ctx, View view, String pick) {
        if (view == null) return null;
        try {
            java.util.IdentityHashMap<Object, Boolean> seen = new java.util.IdentityHashMap<>();
            int[] budget = new int[] {200};
            Uri uri = scanViewForAnimation(ctx, view, 0, seen, budget);
            if (uri != null) Log.i(TAG, pick + " embedded animation source=" + uri.getLastPathSegment()
                    + " bytes=" + new java.io.File(uri.getPath()).length());
            return uri;
        } catch (Exception | LinkageError e) {
            logFailure("read embedded animation", e);
            return null;
        }
    }

    /**
     * 控件树已经拿到，动图可能挂在子控件、背景或 tag 上：只要其中还有原始 GIF/WebP 字节就直接发布，
     * 不再录屏。
     */
    private static Uri scanViewForAnimation(Context ctx, View view, int depth,
                                            java.util.IdentityHashMap<Object, Boolean> seen, int[] budget) {
        if (view == null || depth > 3 || budget[0] <= 0 || !view.isShown()) return null;
        budget[0]--;
        if (view instanceof android.widget.ImageView) {
            Uri uri = scanForAnimationSource(ctx, ((android.widget.ImageView) view).getDrawable(), 0, seen, budget);
            if (uri != null) return uri;
        }
        Uri uri = scanForAnimationSource(ctx, view.getBackground(), 0, seen, budget);
        if (uri != null) return uri;
        uri = scanForAnimationSource(ctx, view.getTag(), 0, seen, budget);
        if (uri != null) return uri;
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                Uri child = scanViewForAnimation(ctx, group.getChildAt(index), depth + 1, seen, budget);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static Uri scanForAnimationSource(Context ctx, Object node, int depth,
                                              java.util.IdentityHashMap<Object, Boolean> seen, int[] budget) {
        if (node == null || depth > 4 || budget[0] <= 0) return null;
        if (node instanceof byte[]) {
            return tempAnimationFile(ctx, (byte[]) node);
        }
        if (node instanceof File) {
            File file = (File) node;
            if (file.isFile() && isAnimationName(file.getName())) return Uri.fromFile(file);
            return null;
        }
        if (node instanceof CharSequence) {
            String path = node.toString();
            if (path.length() < 8 || path.length() > 512 || !isAnimationName(path)) return null;
            File file = new File(path.startsWith("/") ? path : path.replaceFirst("^file://", ""));
            return file.isFile() ? Uri.fromFile(file) : null;
        }
        if (node instanceof java.nio.ByteBuffer) {
            java.nio.ByteBuffer buffer = ((java.nio.ByteBuffer) node).duplicate();
            if (buffer.remaining() <= 0 || buffer.remaining() > 32 * 1024 * 1024) return null;
            byte[] data = new byte[buffer.remaining()];
            buffer.duplicate().get(data);
            return tempAnimationFile(ctx, data);
        }
        if (node instanceof android.graphics.Bitmap || node instanceof android.graphics.Paint
                || node instanceof android.graphics.Rect || node instanceof android.content.Context
                || node instanceof android.view.View || node instanceof java.lang.Runnable
                || node instanceof java.util.concurrent.Executor) return null;
        if (seen.put(node, Boolean.TRUE) != null) return null;
        budget[0]--;
        if (node instanceof Iterable) {
            int limit = 8;
            for (Object item : (Iterable<?>) node) {
                if (limit-- <= 0) break;
                Uri uri = scanForAnimationSource(ctx, item, depth + 1, seen, budget);
                if (uri != null) return uri;
            }
            return null;
        }
        Object[] values = new Object[24];
        int count = 0;
        try {
            for (Class<?> owner = node.getClass(); owner != null && owner != Object.class && count < values.length;
                 owner = owner.getSuperclass()) {
                for (java.lang.reflect.Field field : owner.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                    Class<?> type = field.getType();
                    if (type.isPrimitive()) continue;
                    try {
                        field.setAccessible(true);
                        Object value = field.get(node);
                        if (value != null && count < values.length) values[count++] = value;
                    } catch (Throwable ignored) {
                        // Inaccessible fields are skipped.
                    }
                }
            }
        } catch (Throwable ignored) {
            // A partial walk is still useful.
        }
        for (int index = 0; index < count; index++) {
            Uri uri = scanForAnimationSource(ctx, values[index], depth + 1, seen, budget);
            if (uri != null) return uri;
        }
        return null;
    }

    private static boolean isAnimationName(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".apng")
                || lower.endsWith(".avif") || lower.endsWith(".heic") || lower.endsWith(".heif")
                || lower.endsWith(".jxl") || lower.endsWith(".wxgf") || lower.endsWith(".json");
    }

    /** Only stage recognized animation sources from the drawable, never unrelated byte arrays. */
    private static Uri tempAnimationFile(Context ctx, byte[] data) {
        if (data.length < 12 || data.length > LIMIT) return null;
        try {
            ImageFormat format = ImageFormat.read(data);
            String ext;
            if (format != null) {
                if (!format.animated && !"jxl".equals(format.extension)) return null;
                ext = format.extension;
            } else {
                int first = 0;
                while (first < data.length && (data[first] & 255) <= 32) first++;
                if (first == data.length || data[first] != '{' ||
                        !looksLikeVectorAnimation(new java.io.ByteArrayInputStream(data))) return null;
                ext = "json";
            }
            File out = File.createTempFile("taplus_source_", "." + ext, ctx.getCacheDir());
            out.deleteOnExit();
            try (OutputStream stream = new java.io.FileOutputStream(out)) {
                stream.write(data);
            }
            return Uri.fromFile(out);
        } catch (Exception e) {
            logFailure("write embedded animation", e);
            return null;
        }
    }

    /** QQ and other players keep the original file on the drawable they attach to the view. */
    private static Uri drawableSource(View view) {
        try {
            java.util.List<Object> drawables = new java.util.ArrayList<>();
            if (view instanceof android.widget.ImageView) {
                drawables.add(((android.widget.ImageView) view).getDrawable());
            }
            String fromTag = drawableSourcePath(view.getTag(), 0);
            if (fromTag != null) return toFileUri(fromTag);
            // QQ keeps the animated sticker in its mask delegate, not in the ImageView image.
            collectDrawables(view, drawables, 0);
            for (Object drawable : drawables) {
                String path = drawableSourcePath(drawable, 0);
                if (path != null) {
                    Log.i(TAG, "drawable path " + path);
                    return toFileUri(path);
                }
            }
            return null;
        } catch (Exception | LinkageError e) {
            logFailure("read selected drawable", e);
            return null;
        }
    }

    private static void collectDrawables(Object node, java.util.List<Object> out, int depth) {
        if (node == null || depth > 2 || out.size() > 12) return;
        Class<?> type = node.getClass();
        String typeName = type.getName();
        if (typeName.startsWith("java.") || typeName.startsWith("android.content.res")) return;
        for (Class<?> owner = type; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
            if (owner.getName().startsWith("android.view") || owner.getName().startsWith("android.widget")
                    || owner.getName().startsWith("androidx.")) continue;
            for (java.lang.reflect.Field field : owner.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                Class<?> fieldType = field.getType();
                String fieldName = fieldType.getName();
                boolean drawableLike = android.graphics.drawable.Drawable.class.isAssignableFrom(fieldType)
                        || fieldName.contains("Drawable") || fieldName.contains("Gif");
                boolean container = !fieldType.isPrimitive() && !fieldName.startsWith("java.")
                        && !fieldName.startsWith("android.");
                if (!drawableLike && !container) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(node);
                    if (value == null) continue;
                    if (value instanceof android.graphics.drawable.Drawable) out.add(value);
                    else if (container) collectDrawables(value, out, depth + 1);
                } catch (Throwable ignored) {
                    // Hidden fields simply hold no drawable.
                }
            }
        }
    }

    private static String drawableSourcePath(Object node, int depth) {
        if (node == null || depth > 4) return null;
        Class<?> type = node.getClass();
        String typeName = type.getName();
        if (typeName.startsWith("java.") || typeName.startsWith("android.content")
                || typeName.startsWith("android.graphics.Bitmap")) return null;
        for (Class<?> owner = type; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
            if (owner.getName().startsWith("android.graphics.drawable.Bitmap")
                    || owner.getName().startsWith("android.graphics.drawable.Color")) break;
            for (java.lang.reflect.Field field : owner.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(node);
                    if (value instanceof String && isMediaPath((String) value)) return (String) value;
                    if (value != null && !(value instanceof android.graphics.Bitmap)
                            && !(value instanceof android.content.Context)
                            && !(value instanceof CharSequence)) {
                        String nested = drawableSourcePath(value, depth + 1);
                        if (nested != null) return nested;
                    }
                } catch (Throwable ignored) {
                    // Hidden fields simply hold no path.
                }
            }
            for (java.lang.reflect.Method method : owner.getDeclaredMethods()) {
                if (method.getParameterCount() != 0) continue;
                String name = method.getName().toLowerCase(java.util.Locale.ROOT);
                if (!(name.startsWith("geturl") || name.contains("imagepath") || name.contains("filepath"))) continue;
                try {
                    method.setAccessible(true);
                    Object value = method.invoke(node);
                    String text = value instanceof java.net.URL ? value.toString() : value instanceof String ? (String) value : null;
                    if (text != null && isMediaPath(text)) return text;
                } catch (Throwable ignored) {
                    // Accessors that need state are skipped.
                }
            }
        }
        return null;
    }

    private static boolean isMediaPath(String value) {
        if (value == null || value.length() < 8 || value.length() > 8192) return false;
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("<") || lower.contains(" ")) return false;
        boolean file = lower.startsWith("/") || lower.startsWith("file://");
        if (!file) return false;
        return isAnimationName(lower) || lower.contains(".png")
                || lower.contains(".jpg") || lower.contains(".mp4");
    }

    private static Uri toFileUri(String value) {
        String path = value.startsWith("file://") ? value.substring("file://".length()) : value;
        if (path.startsWith("/")) {
            File file = new File(path);
            return file.isFile() && file.canRead() ? Uri.fromFile(file) : null;
        }
        return null;
    }

    /** Layout snapshots only advertise animation from a bound drawable, never a view name. */
    static boolean hasLayoutAnimation(View view, Drawable drawable) {
        if (drawable instanceof android.graphics.drawable.AnimationDrawable) {
            return ((android.graphics.drawable.AnimationDrawable) drawable).getNumberOfFrames() > 1;
        }
        if (drawable instanceof android.graphics.drawable.Animatable) return true;
        Drawable current = drawable == null ? null : drawable.getCurrent();
        if (current != drawable && current instanceof android.graphics.drawable.Animatable) {
            return !(current instanceof android.graphics.drawable.AnimationDrawable)
                    || ((android.graphics.drawable.AnimationDrawable) current).getNumberOfFrames() > 1;
        }
        for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
            if (!"com.facebook.drawee.view.DraweeView".equals(type.getName())) continue;
            try {
                java.lang.reflect.Method getter = type.getMethod("getController");
                Object controller = getter.invoke(view);
                if (controller == null) return false;
                Class<?> contract = getter.getReturnType();
                // Obfuscated names change between Douyin releases. In 41.5 LIZJ() releases
                // the image; call only a no-argument accessor whose return type is Animatable.
                for (java.lang.reflect.Method method : contract.getMethods()) {
                    if (method.getParameterCount() == 0
                            && !java.lang.reflect.Modifier.isStatic(method.getModifiers())
                            && android.graphics.drawable.Animatable.class.isAssignableFrom(method.getReturnType())) {
                        return method.invoke(controller) instanceof android.graphics.drawable.Animatable;
                    }
                }
                return false;
            } catch (Exception | LinkageError ignored) {
                return false;
            }
        }
        return false;
    }

    private static boolean isAnimatedDrawable(View view) {
        if (!(view instanceof android.widget.ImageView)) return false;
        try {
            android.graphics.drawable.Drawable drawable = ((android.widget.ImageView) view).getDrawable();
            if (hasLayoutAnimation(view, drawable)) return true;
            if (drawable == null) return false;
            for (Class<?> type = drawable.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                String name = type.getName().toLowerCase(java.util.Locale.ROOT);
                if (name.contains("gif") || name.contains("animated") || name.contains("lottie")
                        || name.contains("sticker") || name.contains("emoji")) return true;
            }
        } catch (Exception | LinkageError ignored) {
            // A drawable that cannot be read is simply not animated.
        }
        return false;
    }

    private static boolean allowed(Activity activity) {
        return activity != null && !activity.isDestroyed() && activity.getWindow() != null
                && (activity.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) == 0;
    }

    private static String mark(Bundle result) {
        String pick = UUID.randomUUID().toString();
        if (result != null) result.putString(PICK_ID, pick);
        return pick;
    }

    public static void fromSource(Activity activity, String value, Bundle result) {
        try {
            Uri uri = parseUri(value);
            if (!allowed(activity) || uri == null) {
                Log.i(TAG, "web source skipped: unsupported URI or unavailable/secure activity");
                return;
            }
            String pick = mark(result);
            Context context = activity.getApplicationContext();
            Log.i(TAG, pick + " selected web scheme=" + uri.getScheme());
            WORKER.execute(() -> {
                if (!captureUri(context, uri, pick, true)) Log.w(TAG, pick + " no usable web original");
            });
        } catch (Exception | LinkageError e) {
            logFailure("selected URL", e);
        }
    }

    static Uri parseUri(String value) {
        if (value == null || value.length() > 8192) return null;
        Uri uri = Uri.parse(value.startsWith("//") ? "https:" + value : value);
        String scheme = uri.getScheme();
        if (!"content".equals(scheme) && !"http".equals(scheme) && !"https".equals(scheme)) return null;
        return uri.getHost() == null || uri.getUserInfo() != null ? null : uri;
    }

    private static File stageSource(Context ctx, Uri source) throws Exception {
        if (source == null) return null;
        File file = File.createTempFile("taplus_pair_", ".tmp", ctx.getCacheDir());
        HttpURLConnection connection = null;
        boolean keep = false;
        try {
            InputStream input;
            String scheme = source.getScheme();
            if ("file".equals(scheme) || "content".equals(scheme)) {
                input = ctx.getContentResolver().openInputStream(source);
            } else {
                Uri uri = parseUri(source.toString());
                if (uri == null) return null;
                connection = (HttpURLConnection) new URL(uri.toString()).openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(2500);
                connection.setReadTimeout(2500);
                if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > LIMIT) return null;
                input = connection.getInputStream();
            }
            if (input == null) return null;
            try (InputStream in = input; OutputStream out = new java.io.FileOutputStream(file)) { copy(in, out); }
            keep = file.length() > 0;
            return keep ? file : null;
        } finally {
            if (connection != null) connection.disconnect();
            if (!keep) file.delete();
        }
    }

    private static boolean captureMotionPhotoPair(Context ctx, View view, String pick, Uri movie,
                                                  Uri image, Uri request, Bitmap bitmap) {
        File video = null, photo = null;
        try {
            video = stageSource(ctx, movie);
            if (video == null) return false;
            String extension = videoExtension(video);
            if (extension == null) return false;
            for (Uri uri : new Uri[] {image, request}) {
                if (uri == null) continue;
                try {
                    photo = stageSource(ctx, uri);
                    ImageFormat format = photo == null ? null : ImageFormat.read(photo);
                    if (format != null && !format.animated) break;
                } catch (Exception | LinkageError ignored) { }
                if (photo != null) { photo.delete(); photo = null; }
            }
            if (photo == null) {
                Bundle source = Bridge.resolveSelectedFile(view);
                ParcelFileDescriptor fd = source == null ? null : source.getParcelable("filePfd", ParcelFileDescriptor.class);
                if (fd != null) {
                    photo = File.createTempFile("taplus_primary_", ".tmp", ctx.getCacheDir());
                    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd);
                         OutputStream out = new java.io.FileOutputStream(photo)) { copy(in, out); }
                    ImageFormat format = ImageFormat.read(photo);
                    if (format == null || format.animated) { photo.delete(); photo = null; }
                }
            }
            if (photo == null && bitmap != null && !bitmap.isRecycled()) {
                photo = File.createTempFile("taplus_primary_", ".png", ctx.getCacheDir());
                try (OutputStream out = new java.io.FileOutputStream(photo)) {
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { photo.delete(); photo = null; }
                }
            }
            ImageFormat primary = photo == null ? null : ImageFormat.read(photo);
            String mime = primary == null ? null : "jpg".equals(primary.extension) ? "image/jpeg" : "image/" + primary.extension;
            Log.i(TAG, pick + " selected Live Photo paired video captured; primary=" + (mime != null));
            return publish(ctx, video, pick, "Taplus_live_photo", extension, null, null, photo, mime);
        } catch (Exception | LinkageError e) {
            logFailure(pick + " paired Live Photo", e);
            return false;
        } finally {
            if (video != null) video.delete();
            if (photo != null) photo.delete();
        }
    }

    private static boolean captureSource(Context ctx, Uri source, String pick) {
        return captureSource(ctx, source, pick, false);
    }

    private static boolean captureSource(Context ctx, Uri source, String pick, boolean allowStatic) {
        if (source == null) return false;
        if (!"file".equals(source.getScheme())) return captureUri(ctx, parseUri(source.toString()), pick, allowStatic);
        try {
            return capture(ctx, ctx.getContentResolver().openInputStream(source), pick, source.getLastPathSegment(), null, false, null, allowStatic);
        } catch (Exception e) {
            logFailure(pick + " read selected file", e);
            return false;
        }
    }

    private static boolean captureUri(Context ctx, Uri source, String pick, boolean allowStatic) {
        if (source == null) return false;
        HttpURLConnection connection = null;
        try {
            if ("content".equals(source.getScheme())) {
                return capture(ctx, ctx.getContentResolver().openInputStream(source), pick, null, null, false, null, allowStatic);
            }
            connection = (HttpURLConnection) new URL(source.toString()).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(2500);
            int code = connection.getResponseCode();
            if (code != 200 || connection.getContentLengthLong() > LIMIT) {
                Log.w(TAG, pick + " HTTP source rejected: status=" + code + " length=" + connection.getContentLengthLong());
                return false;
            }
            return capture(ctx, connection.getInputStream(), pick, null, null, false, null, allowStatic);
        } catch (Exception | LinkageError e) {
            logFailure(pick + " read selected URI", e);
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static boolean capture(Context ctx, InputStream input, String pick, String name, String declaredMime,
                                   boolean attachment) {
        return capture(ctx, input, pick, name, declaredMime, attachment, null);
    }

    private static boolean capture(Context ctx, InputStream input, String pick, String name, String declaredMime,
                                   boolean attachment, ClassLoader loader) {
        return capture(ctx, input, pick, name, declaredMime, attachment, loader, false);
    }

    private static boolean capture(Context ctx, InputStream input, String pick, String name, String declaredMime,
                                   boolean attachment, ClassLoader loader, boolean allowStatic) {
        if (input == null) return false;
        File tmp = null;
        try {
            // A view can reference bundled fonts as well as media. Only export a font
            // if it was explicitly selected as an attachment.
            try (InputStream in = input) {
                if (!attachment) {
                    String mime = declaredMime == null ? "" : declaredMime.trim().toLowerCase(java.util.Locale.ROOT);
                    if (mime.startsWith("font/")) {
                        Log.i(TAG, pick + " skipped non-attachment font source");
                        return false;
                    }
                }
                tmp = File.createTempFile("taplus_pick_", ".tmp", ctx.getCacheDir());
                try (OutputStream out = new java.io.FileOutputStream(tmp)) { copy(in, out); }
            }
            if (tmp.length() == 0) {
                Log.w(TAG, pick + " empty original");
                return false;
            }
            repairGifHeader(tmp);
            MotionPhoto motion = MotionPhoto.read(tmp);
            if (motion != null) {
                File movie = File.createTempFile("taplus_motion_", "." + motion.extension, ctx.getCacheDir());
                try {
                    try (OutputStream out = new java.io.FileOutputStream(movie)) { motion.copy(tmp, out); }
                    if (videoExtension(movie) != null) {
                        Log.i(TAG, pick + " embedded motion photo captured bytes=" + motion.length);
                        ImageFormat primary = ImageFormat.read(tmp);
                        String primaryMime = "jpg".equals(primary.extension) ? "image/jpeg" : "image/" + primary.extension;
                        return publish(ctx, movie, pick, "Taplus_live_photo", motion.extension, null, null, tmp, primaryMime);
                    }
                } finally { movie.delete(); }
            }
            ImageFormat format = ImageFormat.read(tmp);
            if (format != null && format.animated) {
                byte[] preview = "wxgf".equals(format.extension) && "com.tencent.mm".equals(ctx.getPackageName())
                        ? wxgfPreview(tmp, loader != null ? loader : ctx.getClassLoader(), pick) : null;
                return publish(ctx, tmp, pick, name, format.extension, null, preview);
            }
            if (format != null && !format.animated && !allowStatic && !attachment
                    && !"jxl".equals(format.extension)) {
                Log.i(TAG, pick + " skipped still source while resolving animation");
                return false;
            }
            if (format != null && (allowStatic || attachment || declaredMime != null || "jxl".equals(format.extension))) {
                String ext = format.extension;
                String mime = "jpg".equals(ext) ? "image/jpeg" : "image/" + ext;
                String fileName = name == null ? "Taplus_" + System.currentTimeMillis() : name;
                String lower = fileName.toLowerCase(java.util.Locale.ROOT);
                if (!lower.endsWith("." + ext) && !("jpg".equals(ext) && lower.endsWith(".jpeg"))) {
                    fileName += "." + ext;
                }
                return publish(ctx, tmp, pick, fileName, null, mime, null);
            }
            String videoExt = format == null ? videoExtension(tmp) : null;
            if (videoExt != null) return publish(ctx, tmp, pick, name, videoExt, null, null);
            if (looksLikeVectorAnimation(tmp) && publishVectorAnimation(ctx, tmp, pick)) return true;
            if (allowStatic) {
                android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFile(tmp.getAbsolutePath(), opts);
                String mime = opts.outMimeType;
                if (opts.outWidth > 0 && opts.outHeight > 0 && mime != null && mime.startsWith("image/")) {
                    String extension = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                    String fileName = name;
                    if (fileName == null || !fileName.contains(".")) {
                        fileName = "Taplus_" + System.currentTimeMillis() + (extension == null ? "" : "." + extension);
                    }
                    return publish(ctx, tmp, pick, fileName, null, mime, null);
                }
            }
            if (declaredMime == null || (!attachment && declaredMime.startsWith("image/"))) {
                Log.i(TAG, pick + " source format is static or unsupported, bytes=" + tmp.length());
            }
            if (declaredMime == null) return false;
            if ("application/octet-stream".equals(declaredMime) && (name == null || !name.contains("."))) return false;
            return publish(ctx, tmp, pick, name, null, declaredMime, null);
        } catch (Exception | LinkageError e) {
            logFailure(pick + " stage original", e);
            return false;
        } finally {
            if (tmp != null) tmp.delete();
        }
    }

    private static void logFailure(String phase, Throwable error) {
        StackTraceElement[] stack = error.getStackTrace();
        Log.w(TAG, phase + ": " + error.getClass().getSimpleName() + (stack.length == 0 ? "" : " at " + stack[0]));
    }

    private static void repairGifHeader(File file) throws Exception {
        if (file.length() < 12) return;
        try (RandomAccessFile in = new RandomAccessFile(file, "rw")) {
            byte[] head = new byte[12];
            in.readFully(head);
            if (Bridge.repairSelectedGifHeader(head)) {
                in.seek(0);
                in.write(head);
            }
        }
    }

    private static String videoExtension(File file) throws Exception {
        boolean quickTime;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            if (in.length() < 16) return null;
            in.seek(4);
            if (in.readInt() != 0x66747970) return null;
            quickTime = in.readInt() == 0x71742020;
        }
        android.media.MediaMetadataRetriever probe = new android.media.MediaMetadataRetriever();
        try {
            probe.setDataSource(file.getAbsolutePath());
            if (!"yes".equals(probe.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))) return null;
            String mime = probe.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
            return quickTime || "video/quicktime".equals(mime) ? "mov" : "video/mp4".equals(mime) ? "mp4" : null;
        } catch (RuntimeException e) {
            return null;
        } finally { probe.release(); }
    }

    private static byte[] wxgfPreview(File original, ClassLoader loader, String pick) {
        if (loader == null || original.length() > 8L * 1024 * 1024) return null;
        try {
            byte[] wxgf = java.nio.file.Files.readAllBytes(original.toPath());
            Class<?> decoder = Class.forName("com.tencent.mm.plugin.gif.MMWXGFJNI", true, loader);
            byte[] gif = (byte[]) decoder.getMethod("nativeWxamToGif", byte[].class).invoke(null, wxgf);
            if (gif == null || gif.length < 16 || gif.length > 8 * 1024 * 1024
                    || gif[0] != 'G' || gif[1] != 'I' || gif[2] != 'F') {
                Log.w(TAG, pick + " WXGF decoder returned no usable GIF");
                return null;
            }
            Log.i(TAG, pick + " WXGF preview encoded bytes=" + gif.length);
            return gif;
        } catch (Exception | LinkageError e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null
                    ? e.getCause() : e;
            logFailure(pick + " decode WXGF preview", cause);
            return null;
        }
    }

    private static boolean publish(Context ctx, File file, String pick, String name, String ext,
                                   String declaredMime, byte[] preview) throws Exception {
        return publish(ctx, file, pick, name, ext, declaredMime, preview, null);
    }

    private static boolean publish(Context ctx, File file, String pick, String name, String ext,
                                   String declaredMime, byte[] preview, File vectorPreview) throws Exception {
        return publish(ctx, file, pick, name, ext, declaredMime, preview, vectorPreview, null);
    }

    private static boolean publish(Context ctx, File file, String pick, String name, String ext,
                                   String declaredMime, byte[] preview, File vectorPreview, String primaryMime) throws Exception {
        boolean wxgf = "wxgf".equals(ext);
        String mime = wxgf ? "application/octet-stream" : ext == null ? declaredMime
                : "json".equals(ext) ? "application/json"
                : "mp4".equals(ext) ? "video/mp4" : "mov".equals(ext) ? "video/quicktime" : "image/" + ext;
        boolean video = mime.startsWith("video/");
        boolean animation = ext != null && !video;
        if (name != null) name = new File(name).getName().replace('\\', '_');
        if (name == null || name.isEmpty()) name = "Taplus_" + System.currentTimeMillis();
        String suffix = ext == null ? android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) : ext;
        if (suffix != null && !name.contains(".")) name += "." + suffix;
        else if (ext != null && !name.toLowerCase(java.util.Locale.ROOT).endsWith("." + ext)) name += "." + ext;
        if (file.length() <= 0 || file.length() > LIMIT) return false;
        int portalUid = ctx.getPackageManager().getPackageUid(PORTAL, 0);
        ParcelFileDescriptor original = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        ParcelFileDescriptor previewFd = null;
        try {
            if (vectorPreview != null) {
                previewFd = ParcelFileDescriptor.open(vectorPreview, ParcelFileDescriptor.MODE_READ_ONLY);
            } else if (preview != null) {
                File temp = File.createTempFile("taplus_preview_", ".gif", ctx.getCacheDir());
                try {
                    try (OutputStream out = new java.io.FileOutputStream(temp)) { out.write(preview); }
                    previewFd = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY);
                } finally { temp.delete(); }
            }
            CaptureTransfer transfer = new CaptureTransfer(portalUid, original, previewFd);
            Bundle payload = new Bundle();
            payload.putBinder("transfer", transfer);
            Intent intent = new Intent("com.taplus.enhance.MEDIA_CAPTURED").setPackage(PORTAL)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtras(payload)
                    .putExtra(PICK_ID, pick).putExtra("mime", mime).putExtra("fileName", name)
                    .putExtra("isVideo", video).putExtra("isAnimated", animation).putExtra("primaryMime", primaryMime);
            ctx.sendBroadcast(intent);
            new Handler(Looper.getMainLooper()).postDelayed(transfer::close, 30000L);
            return true;
        } catch (Exception error) {
            closeFd(original);
            closeFd(previewFd);
            throw error;
        }
    }

    // Intents cannot carry file descriptors. A single-use Binder passes read-only handles
    // to the portal UID without publishing a file or granting access to an app directory.
    private static final class CaptureTransfer extends Binder {
        private final int portalUid;
        private ParcelFileDescriptor original;
        private ParcelFileDescriptor preview;

        CaptureTransfer(int portalUid, ParcelFileDescriptor original, ParcelFileDescriptor preview) {
            this.portalUid = portalUid;
            this.original = original;
            this.preview = preview;
        }

        @Override protected synchronized boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws android.os.RemoteException {
            if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
            if (Binder.getCallingUid() != portalUid) throw new SecurityException("Portal UID required");
            data.enforceInterface("com.taplus.enhance.CaptureTransfer");
            if (original == null || reply == null) return false;
            try {
                reply.writeNoException();
                original.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                reply.writeInt(preview == null ? 0 : 1);
                if (preview != null) preview.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                return true;
            } finally { close(); }
        }

        synchronized void close() {
            closeFd(original);
            closeFd(preview);
            original = null;
            preview = null;
        }
    }

    private static void closeFd(ParcelFileDescriptor fd) {
        if (fd != null) try { fd.close(); } catch (java.io.IOException ignored) { }
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        long deadline = android.os.SystemClock.elapsedRealtime() + 8000;
        byte[] bytes = new byte[8192];
        long total = 0;
        for (int n; (n = in.read(bytes)) != -1;) {
            total += n;
            if (total > LIMIT || android.os.SystemClock.elapsedRealtime() >= deadline) throw new java.io.IOException("media limit");
            out.write(bytes, 0, n);
        }
    }
}
