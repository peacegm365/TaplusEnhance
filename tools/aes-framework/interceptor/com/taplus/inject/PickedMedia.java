package com.taplus.inject;

import android.app.Activity;
import static com.taplus.inject.CaptureDispatcher.finishCapturing;
import static com.taplus.inject.CaptureDispatcher.notifyCapturing;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PointF;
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
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import dev.dragshare.catcher.Bridge;
import dev.dragshare.catcher.CaptureRules;
import dev.dragshare.catcher.DrawnContent;
import dev.dragshare.catcher.MediaCache;

/** Works only on the media source supplied by the native selection. */
public final class PickedMedia {
    static final String PORTAL = "com.miui.contentextension";
    private static final long LIMIT = 32L * 1024 * 1024;
    private static final String TAG = "TaplusPickedMedia";
    private static final String PICK_ID = "taplus_media_pick";
    static final String EXTRA_PICK_ID = PICK_ID;
    private static final String PICK_BOUNDS = "taplus_media_bounds";
    private static final String WECHAT_VIDEO_VIEW = "com.tencent.mm.plugin.thumbplayer.view.ThumbPlayerVideoView";
    private static final ThreadPoolExecutor MOTION_IO = new ThreadPoolExecutor(2, 2, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), task -> {
                Thread thread = new Thread(task, "TaplusMotionDownload");
                thread.setDaemon(true);
                return thread;
            });
    static { MOTION_IO.allowCoreThreadTimeOut(true); }
    /** Keep one successful selection across foreground/background changes, keyed by its exact requests. */
    private static MotionPair lastMotionPair;

    private static final class MotionPair {
        final Uri movie, image, request;
        final File video, photo;
        final String extension, mime;
        MotionPair(Uri movie, Uri image, Uri request, File video, File photo, String extension, String mime) {
            this.movie = movie; this.image = image; this.request = request;
            this.video = video; this.photo = photo; this.extension = extension; this.mime = mime;
        }
        boolean matches(Uri movie, Uri image, Uri request) {
            return this.movie.equals(movie) && java.util.Objects.equals(this.image, image)
                    && java.util.Objects.equals(this.request, request) && video.length() > 0 && photo.length() > 0;
        }
        void delete() { video.delete(); photo.delete(); }
    }

    // Stable signatures used by the installed AES client.
    public static void attachLayout(Object interceptor, Activity activity) {
        LayoutCapture.attach(activity, interceptor);
    }

    public static boolean nativeHoldEnabled(Context context) {
        return PressSelection.enabled(context);
    }

    // The gesture listener and the delayed pick must agree on the dispatched window.
    public static boolean isPressRoot(View decor, View root) {
        if (decor == null || root == null || !decor.isAttachedToWindow() || !root.isAttachedToWindow()
                || !root.isShown() || root.getWindowVisibility() != View.VISIBLE
                || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return false;
        WindowManager.LayoutParams params = (WindowManager.LayoutParams) root.getLayoutParams();
        if ((params.flags & (WindowManager.LayoutParams.FLAG_SECURE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)) != 0)
            return false;
        if (root == decor) return true;
        if (!(decor.getLayoutParams() instanceof WindowManager.LayoutParams) || params.token == null) return false;
        WindowManager.LayoutParams main = (WindowManager.LayoutParams) decor.getLayoutParams();
        return (main.flags & WindowManager.LayoutParams.FLAG_SECURE) == 0
                && (params.token == main.token || params.token == decor.getWindowToken());
    }

    public static void longPress() {
        Log.i(TAG, "AES long-press selection entered");
    }

    // fetchWebViewBitmap supplies a page preview, not a selected image or layout anchor hit.
    public static void fromWebPreview(Activity activity, View view, Bundle result, Object interceptor) {
        try {
            if (!allowed(activity)) return;
            result.putBoolean("taplus_web_preview", true);
            LayoutCapture.attach(activity, interceptor);
            LayoutCapture.publish(activity.getApplicationContext(), activity, view, mark(result), null, null,
                    interceptor, LayoutCapture.freeformTransform(activity));
        } catch (Exception | LinkageError e) {
            logFailure("web preview", e);
        }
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

    public static void fromView(Activity activity, View selected, Bundle result, Bundle screenshot, Object interceptor) {
        try {
            if (selected == null || !allowed(activity)) {
                Log.i(TAG, "selection skipped: missing view or unavailable/secure activity");
                return;
            }
            if (result == null || result.containsKey(PICK_ID)) return;
            View view = PressSelection.foreground(activity, selected, result, screenshot);
            PressSelection.selectDanmaku(activity, view, result, screenshot);
            // The interceptor dispatches this screenshot before the original result for the same view.
            String pick = mark(result);
            if (screenshot != null) screenshot.putString(PICK_ID, pick);
            // Snapshot the hit before the async export or a recycled list item can move it.
            Rect bounds = result.getParcelable("taplus_compose_rect", Rect.class);
            if (bounds == null) bounds = result.getParcelable("taplus_flutter_rect", Rect.class);
            if (bounds == null) bounds = result.getParcelable("taplus_drawn_rect", Rect.class);
            boolean virtual = bounds != null && !bounds.isEmpty();
            if (!virtual) bounds = LayoutCapture.screenBoundsOf(view);
            android.graphics.Matrix transform = LayoutCapture.freeformTransform(activity);
            Rect screen = bounds;
            if (transform != null) {
                android.graphics.RectF mapped = new android.graphics.RectF(bounds);
                transform.mapRect(mapped);
                screen = new Rect();
                mapped.round(screen);
            }
            if (!screen.isEmpty()) {
                if (virtual || transform != null) {
                    result.putParcelable("view_rect", new Rect(screen));
                    if (screenshot != null) screenshot.putParcelable("view_rect", new Rect(screen));
                }
                result.putParcelable(PICK_BOUNDS, screen);
                if (screenshot != null) screenshot.putParcelable(PICK_BOUNDS, screen);
            }
            Context ctx = activity.getApplicationContext();
            Bitmap stockBitmap = result.getParcelable("viewBitmap", Bitmap.class);
            Uri local = result.getParcelable("taplus_compose_source", Uri.class);
            result.remove("taplus_compose_source");
            String vectorXml = result.getString("taplus_compose_vector");
            result.remove("taplus_compose_vector");
            Uri image = imageUri(result);
            boolean bitmap = stockBitmap != null || result.getInt("catchType", 0) == 2 || image != null
                    || view instanceof ImageView;
            boolean animated = isAnimatedView(view) || isAnimatedDrawable(view);
            LayoutCapture.attach(activity, interceptor);
            LayoutCapture.publish(ctx, activity, view, pick, result, image, interceptor, transform);
            if (bitmap && "com.twitter.android".equals(ctx.getPackageName())) {
                // Snapshot the bound player on its UI thread. Never feed an MP4 to the host's synchronous image loader.
                Uri source = local != null ? local : image;
                if (source == null && !result.containsKey("taplus_compose_rect") && !result.containsKey("taplus_drawn_rect")) {
                    source = selectedVideo(view, true);
                }
                boolean video = isXVideoHost(source);
                if (video || stockBitmap != null || image != null || local != null) {
                    String kind = video ? "video" : "image";
                    result.putString("taplus_x_media", kind);
                    if (screenshot != null) screenshot.putString("taplus_x_media", kind);
                }
                if (video) {
                    // The host checks key presence and clears its previous bitmap even for a null preview.
                    result.remove("imgUrl");
                    result.putParcelable("viewBitmap", stockBitmap);
                    if (screenshot != null) screenshot.remove("imgUrl");
                    fromLayoutImage(ctx, activity, pick, source);
                    return;
                }
            }
            if (result.containsKey("taplus_drawn_rect")) {
                if (stockBitmap != null) {
                    int index = result.getInt("taplus_drawn_index", -1);
                    java.util.List<DrawnContent.Part> parts = LayoutCapture.drawnParts(view);
                    DrawnContent.Part part = index >= 0 && index < parts.size() ? parts.get(index) : null;
                    if (part != null && part.text == null && bounds.equals(part.bounds)) {
                        fromDrawnPart(ctx, pick, view, part, stockBitmap, true);
                    } else fromDrawnImage(ctx, pick, stockBitmap);
                }
                return;
            }
            if (result.containsKey("taplus_compose_rect") && (local != null || image != null || stockBitmap != null)) {
                if (local != null || image != null) fromLayoutImage(ctx, activity, pick, local != null ? local : image);
                else if (vectorXml != null) fromComposeVector(ctx, pick, vectorXml, stockBitmap);
                else if (!result.getBoolean("taplus_compose_preview")) fromDrawnImage(ctx, pick, stockBitmap);
                return;
            }
            if (!bitmap && (result.containsKey("taplus_flutter_rect") || result.containsKey("taplus_compose_rect"))) return;
            Drawable vector = vectorDrawable(view);
            Bitmap vectorPreview = vector == null ? null : renderDrawable(view, vector, true);
            int vectorRes = vectorPreview == null ? 0 : vectorResourceId((ImageView) view, vector);
            Uri request = !bitmap ? null : vector != null || view != selected ? Bridge.selectedImageRequestUri(view)
                    : nearbyImageRequest(view, new int[] {64}, 0);
            java.util.List<String> motionSources = bitmap ? Bridge.selectedMotionPhotoVideos(view)
                    : java.util.Collections.emptyList();
            java.util.List<String> chatSources = motionSources.isEmpty()
                    ? snapshotChatSources(view) : java.util.Collections.emptyList();
            if (animated) notifyCapturing(ctx, pick);
            CaptureDispatcher.submit(ctx, pick, () -> {
                if (vectorPreview == null || !publishVector(ctx, view.getResources(), pick, vectorRes, vectorPreview, image, request, null)) {
                    Uri video = motionSources.isEmpty() ? selectedVideo(view, bitmap) : null;
                    captureView(ctx, view, pick, video, image, request, bitmap, animated, stockBitmap, chatSources, motionSources);
                } else {
                    finishCapturing(ctx, pick);
                }
            });
        } catch (Exception | LinkageError e) {
            logFailure("selected view", e);
        }
    }

    /** A Compose layout item already has its own bound request; don't search the host's neighbours. */
    static void fromLayoutImage(Context ctx, Activity activity, String pick, Uri image) {
        if (!allowed(activity) || image == null) return;
        if ("android.resource".equals(image.getScheme())) {
            if (!ctx.getPackageName().equals(image.getAuthority())) return;
            try {
                int id = Integer.parseInt(image.getLastPathSegment());
                Drawable drawable = activity.getDrawable(id);
                if (!(drawable instanceof VectorDrawable)) return;
                Bitmap preview = renderDrawable(activity.getWindow().getDecorView(), drawable, true);
                if (preview == null) return;
                CaptureDispatcher.submit(ctx, pick, () -> {
                    if (!publishVector(ctx, activity.getResources(), pick, id, preview, null, null, null)) finishCapturing(ctx, pick);
                });
            } catch (RuntimeException e) { logFailure(pick + " Compose vector", e); }
            return;
        }
        notifyCapturing(ctx, pick);
        CaptureDispatcher.submit(ctx, pick, () -> {
            if (!captureSource(ctx, image, pick, true)) {
                finishCapturing(ctx, pick);
                Log.w(TAG, pick + " no usable Compose image original");
            }
        });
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
            Uri source = image != null ? image : imageUri(result);
            boolean bitmap = hostBitmap != null || catchType == 2 || source != null || view instanceof ImageView;
            boolean animated = isAnimatedView(view) || isAnimatedDrawable(view);
            Drawable vector = vectorDrawable(view);
            Bitmap vectorPreview = vector == null ? null : renderDrawable(view, vector, true);
            int vectorRes = vectorPreview == null ? 0 : vectorResourceId((ImageView) view, vector);
            Bitmap fallback = vector == null ? layoutDrawableBitmap(view, animated, hostBitmap) : hostBitmap;
            String guide = GuideAsset.find(view);
            Uri request = !bitmap ? null : vector != null ? Bridge.selectedImageRequestUri(view)
                    : nearbyImageRequest(view, new int[] {64}, 0);
            java.util.List<String> motionSources = bitmap ? Bridge.selectedMotionPhotoVideos(view)
                    : java.util.Collections.emptyList();
            java.util.List<String> chatSources = motionSources.isEmpty()
                    ? snapshotChatSources(view) : java.util.Collections.emptyList();
            if (animated) notifyCapturing(ctx, pick);
            CaptureDispatcher.submit(ctx, pick, () -> {
                if (guide != null) {
                    try {
                        if (capture(ctx, view.getResources().getAssets().open(guide), pick, guide, null, false)) return;
                    } catch (java.io.IOException e) {
                        logFailure(pick + " open guide animation", e);
                    }
                }
                if (vectorPreview != null && publishVector(ctx, view.getResources(), pick, vectorRes, vectorPreview, source, request, null)) {
                    finishCapturing(ctx, pick);
                    return;
                }
                Uri video = motionSources.isEmpty() ? selectedVideo(view, bitmap) : null;
                captureView(ctx, view, pick, video, source, request, bitmap, animated, fallback, chatSources, motionSources);
            });
        } catch (Exception | LinkageError e) {
            logFailure("layout original source", e);
        }
    }

    static void fromComposeVector(Context ctx, String pick, String xml, Bitmap preview) {
        if (preview == null) return;
        CaptureDispatcher.submit(ctx, pick, () -> {
            if (!publishVector(ctx, ctx.getResources(), pick, 0, preview, null, null, xml)) finishCapturing(ctx, pick);
        });
    }

    static void fromDrawnImage(Context ctx, String pick, Bitmap bitmap) {
        if (bitmap == null) return;
        CaptureDispatcher.submit(ctx, pick, () -> {
            if (!publishStockBitmap(ctx, pick, bitmap)) finishCapturing(ctx, pick);
        });
    }

    static void fromDrawnPart(Context ctx, String pick, View host, DrawnContent.Part part,
                              Bitmap bitmap, boolean sameImage) {
        java.util.List<String> sources = new java.util.ArrayList<>();
        Drawable animation = part.animationDrawable();
        boolean virtualImages = drawnSources(host, part.bounds, sources);
        if (animation != null || !sources.isEmpty()) notifyCapturing(ctx, pick);
        CaptureDispatcher.submit(ctx, pick, () -> {
            File original = animation == null ? null : DrawnContent.Part.animationFile(animation);
            if (captureDrawnAnimation(ctx, pick, original)) return;
            if (!sources.isEmpty() && captureBoundImage(ctx, host, pick, sources, false)) {
                Log.i(TAG, pick + " drawn original captured");
                return;
            }
            // Never substitute a recording for an original from a virtual image receiver.
            if (!virtualImages && bitmap != null && frameCaptureEnabled(ctx)
                    && recordDrawn(ctx, pick, host, part, bitmap, original == null ? animation : null)) return;
            if (!sameImage || bitmap == null || !publishStockBitmap(ctx, pick, bitmap)) finishCapturing(ctx, pick);
        });
    }

    // A virtual row may subclass the rendering host without declaring any renderer fields itself.
    private static boolean drawnSources(View host, Rect bounds, java.util.List<String> urls) {
        if (!(host instanceof ViewGroup) || ((ViewGroup) host).getChildCount() != 0) return false;
        boolean rendererFound = false;
        try {
            ClassLoader loader = host.getClass().getClassLoader();
            Class<?> animation = Class.forName("com.facebook.fresco.animation.drawable.AnimatedDrawable2", false, loader);
            int[] origin = new int[2];
            host.getLocationOnScreen(origin);
            Rect local = new Rect(bounds);
            local.offset(host.getScrollX() - origin[0], host.getScrollY() - origin[1]);
            Object selected = null;
            for (Class<?> owner = host.getClass(); owner != null && owner.getClassLoader() != View.class.getClassLoader();
                    owner = owner.getSuperclass()) {
                for (Field field : owner.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().getClassLoader() != owner.getClassLoader()) continue;
                    java.util.Map<?, ?> nodes = drawingNodes(host, field);
                    if (nodes == null || nodes.size() > 128) continue;
                    rendererFound = true;
                    for (Object node : nodes.values()) {
                        if (!(node instanceof Drawable.Callback) || node instanceof View) continue;
                        Object delegate = boundField(node, "delegate");
                        if (delegate == null || !matchesDrawnBounds(node, local)) continue;
                        Object receiver = animationReceiver(delegate, animation);
                        if (receiver == null) continue;
                        if (selected != null && selected != receiver) return true;
                        selected = receiver;
                    }
                }
            }
            if (selected != null) {
                for (Field field : selected.getClass().getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) continue;
                    field.setAccessible(true);
                    String value = (String) field.get(selected);
                    if (value == null || value.length() > 32768) continue;
                    for (String url : value.split("[|]", 4)) {
                        if (urls.size() == 2) break;
                        if (url.startsWith("https://") || url.startsWith("http://")) appendChatUrl(url, urls);
                    }
                }
            }
            Log.i(TAG, "drawn host=" + host.getClass().getName() + " renderer=" + rendererFound
                    + " receiver=" + (selected != null) + " sources=" + urls.size());
        } catch (ClassNotFoundException absent) {
            return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            urls.clear();
            logFailure("drawn image binding", error);
        }
        return rendererFound;
    }

    private static java.util.Map<?, ?> drawingNodes(View host, Field field) throws IllegalAccessException {
        Field map = null;
        boolean matrix = false;
        for (Field member : field.getType().getDeclaredFields()) {
            if (Modifier.isStatic(member.getModifiers())) continue;
            if (java.util.Map.class.isAssignableFrom(member.getType())) map = member;
            if (member.getType() == android.graphics.Matrix.class) matrix = true;
        }
        if (map == null || !matrix) return null;
        field.setAccessible(true);
        Object renderer = field.get(host);
        map.setAccessible(true);
        return renderer == null ? null : (java.util.Map<?, ?>) map.get(renderer);
    }

    private static Object animationReceiver(Object delegate, Class<?> animation) throws IllegalAccessException {
        for (Field link : delegate.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(link.getModifiers()) || link.getType().getClassLoader() != delegate.getClass().getClassLoader()) continue;
            for (Field image : link.getType().getDeclaredFields()) {
                if (Modifier.isStatic(image.getModifiers()) || !animation.isAssignableFrom(image.getType())) continue;
                link.setAccessible(true);
                Object receiver = link.get(delegate);
                image.setAccessible(true);
                if (receiver != null && image.get(receiver) != null) return receiver;
            }
        }
        return null;
    }

    private static boolean matchesDrawnBounds(Object node, Rect target) throws IllegalAccessException {
        android.graphics.Matrix transform = null;
        Rect bounds = null;
        for (Field field : node.getClass().getFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            if (field.getType() == android.graphics.Matrix.class && Modifier.isFinal(field.getModifiers())) {
                transform = (android.graphics.Matrix) field.get(node);
            } else if (field.getType() == Rect.class) {
                Rect rect = (Rect) field.get(node);
                if (rect != null && !rect.isEmpty()) {
                    if (bounds != null && !bounds.equals(rect)) return false;
                    bounds = rect;
                }
            }
        }
        if (bounds == null) return false;
        android.graphics.RectF mapped = new android.graphics.RectF(bounds);
        if (transform != null) transform.mapRect(mapped);
        // Fit-center can leave padding on one axis. Require both centers and one full dimension.
        return Math.abs(mapped.centerX() - target.exactCenterX()) <= 2
                && Math.abs(mapped.centerY() - target.exactCenterY()) <= 2
                && target.width() <= mapped.width() + 4 && target.height() <= mapped.height() + 4
                && (Math.abs(mapped.width() - target.width()) <= 4 || Math.abs(mapped.height() - target.height()) <= 4);
    }

    private static boolean frameCaptureEnabled(Context ctx) {
        return "true".equals(android.provider.Settings.Global.getString(ctx.getContentResolver(),
                "taplus_enh_aes_sticker_frame_capture"));
    }

    private static boolean captureDrawnAnimation(Context ctx, String pick, File file) {
        if (file == null || !file.isFile() || file.length() > LIMIT || !captureSource(ctx, Uri.fromFile(file), pick)) return false;
        Log.i(TAG, pick + " drawn animation original captured bytes=" + file.length());
        return true;
    }

    private static boolean recordDrawn(Context ctx, String pick, View host, DrawnContent.Part part,
                                       Bitmap first, Drawable pending) {
        Handler handler = host.getHandler();
        if (handler == null) return false;
        Bitmap previous = first;
        File tmp = null;
        long start = android.os.SystemClock.uptimeMillis(), lastChange = start, now = start;
        int changes = 0;
        boolean full = false;
        try {
            tmp = File.createTempFile("taplus_anim_", ".gif", ctx.getCacheDir());
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp))) {
                int width = first.getWidth(), height = first.getHeight();
                FrameEncoder encoder = FrameEncoder.create(out, width, height);
                // Reserve a full frame (12-bit LZW codes, palette and block headers) plus trailer.
                long frameBudget = 2L * width * height + 1024;
                for (int sample = 1; sample < 100 && now - start < 4000; sample++) {
                    FutureTask<Bitmap> next = new FutureTask<>(() -> {
                        if (!host.isAttachedToWindow()) return null;
                        DrawnContent.Part current = part.frameIn(LayoutCapture.drawnParts(host));
                        if (current == null) return null;
                        return part.reusableSnapshot(current) ? first : current.bitmap();
                    });
                    if (!handler.postAtTime(next, now + 40)) return false;
                    Bitmap frame = next.get(500, TimeUnit.MILLISECONDS);
                    if (frame == null || frame.getWidth() != width || frame.getHeight() != height) return false;
                    now = android.os.SystemClock.uptimeMillis();
                    if (previous.sameAs(frame)) {
                        if (frame != first) frame.recycle();
                        if (changes == 0 && now - start >= 360) return false;
                        continue;
                    }
                    if (changes == 0) notifyCapturing(ctx, pick);
                    encoder.add(previous, (int) (now - lastChange));
                    if (previous != first) previous.recycle();
                    previous = frame;
                    changes++;
                    lastChange = now;
                    out.flush();
                    if (tmp.length() + frameBudget > LIMIT) {
                        full = true;
                        break;
                    }
                }
                // The file may have completed while its frames were being sampled.
                if (pending != null && captureDrawnAnimation(ctx, pick, DrawnContent.Part.animationFile(pending))) return true;
                if (changes < 2) return false;
                long hold = now - lastChange;
                if (!full) encoder.add(previous, hold > 500 ? 40 : (int) hold + 40);
                encoder.finish();
            }
            Log.i(TAG, pick + " recorded gif animation " + first.getWidth() + "x" + first.getHeight()
                    + " host=" + host.getClass().getName() + " decoder="
                    + (pending == null ? "none" : pending.getClass().getName()) + " full=" + full + " bytes=" + tmp.length());
            return publish(ctx, tmp, pick, "Taplus_animation", "gif", null, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception | LinkageError error) {
            logFailure(pick + " record drawn image", error);
        } finally {
            if (previous != first) previous.recycle();
            if (tmp != null) tmp.delete();
        }
        return false;
    }

    static Bundle attachmentResult(Activity activity, View view, PointF point, PointF other, android.graphics.Region area) {
        try {
            android.view.accessibility.AccessibilityNodeProvider flutter = CaptureRules.flutterProvider(view);
            if (flutter != null || CaptureRules.isComposeHost(view)) {
                return Bridge.extractSemanticContentAtPoint(activity, view, point.x, point.y, other, flutter);
            }
            DrawnContent.Part part = LayoutCapture.drawnHit(view, point, area);
            if (part != null) {
                Bundle hit = new Bundle();
                if (part.text != null) {
                    hit.putString("viewContent", part.text);
                    hit.putInt("catchType", 1);
                } else {
                    Bitmap bitmap = part.bitmap();
                    if (bitmap == null) return null;
                    hit.putInt("taplus_drawn_index", part.index());
                    hit.putParcelable("viewBitmap", bitmap);
                    hit.putInt("catchType", 2);
                }
                hit.putParcelable("taplus_drawn_rect", part.bounds);
                hit.putString("coordinate", (int) point.x + "-" + (int) point.y);
                return hit;
            }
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
            if (!video && !Bridge.isSelectedWeChatAttachment(view)) return null;
            Log.i(TAG, "recognized " + (video ? "selected video" : "WeChat attachment") + " with no stock result");
            Bundle result = new Bundle();
            result.putInt("catchType", video ? 2 : 1);
            if (!video) result.putString("viewContent", "文件");
            return result;
        } catch (Exception | LinkageError e) {
            logFailure("recognize attachment", e);
            return null;
        }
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
            if (uri != null || (depth == 0 && isFrescoView(view))) return uri;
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
                if ("com.twitter.android".equals(view.getContext().getPackageName())
                        && "androidx.media3.ui.PlayerView".equals(name)) {
                    return Bridge.selectedXPlayerSource(view);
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
                                    java.util.List<String> chatSources, java.util.List<String> motionSources) {
        boolean found = captureViewSources(ctx, view, pick, video, image, request, bitmap, animated, stockBitmap, chatSources, motionSources);
        if (!found && animated && (isQqSticker(view) || (isFrescoView(view) && isAnimatedView(view)))
                && frameCaptureEnabled(ctx)) {
            found = publishAnimation(ctx, pick, view);
        }
        if (!found && stockBitmap != null && !stockBitmap.isRecycled()) {
            found = publishStockBitmap(ctx, pick, stockBitmap);
        }
        if (!found) finishCapturing(ctx, pick);
    }

    // Reflected player getters can post a fatal thread violation to the main looper.
    private static java.util.List<String> mediaCandidatesOnUi(View view) {
        Handler handler = view.getHandler();
        if (handler == null) return java.util.Collections.emptyList();
        java.util.concurrent.FutureTask<java.util.List<String>> probe =
                new java.util.concurrent.FutureTask<>(() -> view.isAttachedToWindow()
                        ? Bridge.selectedMediaCandidates(view) : java.util.Collections.emptyList());
        if (Looper.myLooper() == handler.getLooper()) probe.run();
        else if (!handler.post(probe)) return java.util.Collections.emptyList();
        try {
            return probe.get(250, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ignored) {
            // Optional fallback: never wait indefinitely for a busy host.
        } finally {
            probe.cancel(false);
        }
        return java.util.Collections.emptyList();
    }

    private static boolean captureViewSources(Context ctx, View view, String pick, Uri video,
                                              Uri image, Uri request, boolean bitmap, boolean animated, Bitmap stockBitmap,
                                              java.util.List<String> chatSources, java.util.List<String> motionSources) {
        try {
            long motionDeadline = android.os.SystemClock.elapsedRealtime() + 8000;
            MotionPair cached = lastMotionPair;
            if (cached != null && motionSources.contains(cached.movie.toString())
                    && cached.matches(cached.movie, image, request)
                    && captureMotionPhotoPair(ctx, view, pick, cached.movie, image, request, stockBitmap, motionDeadline)) return true;
            for (String paired : motionSources) {
                if (android.os.SystemClock.elapsedRealtime() >= motionDeadline) break;
                if (captureMotionPhotoPair(ctx, view, pick, Uri.parse(paired), image, request, stockBitmap, motionDeadline)) return true;
            }
            // The bound model already identified this Live Photo. Generic probing after
            // a network failure can issue many more requests and block every later pick.
            if (!motionSources.isEmpty()) {
                Log.w(TAG, pick + " paired Live Photo unavailable within capture budget");
                return false;
            }
            if (video != null && captureSource(ctx, video, pick)) return true;
            if ((isQqSticker(view) || isFrescoView(view))
                    && captureBoundImage(ctx, view, pick, chatSources, bitmap && !animated)) return true;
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
            Uri fallback = imageUri(source);
            if (fallback != null && !fallback.equals(image) && !fallback.equals(request)
                    && captureSource(ctx, fallback, pick, bitmap && !animated)) return true;
            java.util.List<String> candidates = mediaCandidatesOnUi(view);
            for (String candidate : candidates) {
                if (captureSource(ctx, parseUri(candidate), pick)) return true;
            }
            Log.i(TAG, pick + " source report view=" + view.getClass().getName() + " video=" + (video != null)
                    + " image=" + (image != null) + " request=" + (request != null) + " candidates="
                    + candidates.size() + " animated=" + animated);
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
    static Bitmap layoutDrawableBitmap(View view, boolean animated, Bitmap stockBitmap) {
        if (animated || !(view instanceof ImageView)) return stockBitmap;
        Drawable drawable = ((ImageView) view).getDrawable();
        if (drawable == null || drawable.getAlpha() == 0 || drawable instanceof ColorDrawable) return stockBitmap;
        // The backing bitmap can be a white mask: draw through the Drawable to keep its tint.
        Bitmap rendered = renderDrawable(view, drawable, false);
        return rendered != null ? rendered : stockBitmap;
    }

    private static int vectorResourceId(ImageView view, Drawable vector) {
        try {
            java.lang.reflect.Field field = ImageView.class.getDeclaredField("mResource");
            field.setAccessible(true);
            int id = field.getInt(view);
            if (id != 0) return id;
        } catch (Exception | LinkageError ignored) { }
        // srcCompat can set the drawable directly. Never export a stale layout placeholder.
        if (view.getId() == View.NO_ID || android.os.Build.VERSION.SDK_INT < 29) return 0;
        int layout = view.getSourceLayoutResId();
        Drawable.ConstantState state = vector.getConstantState();
        if (layout == 0 || state == null) return 0;
        try (android.content.res.XmlResourceParser xml = view.getResources().getLayout(layout)) {
            while (xml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (xml.getEventType() != org.xmlpull.v1.XmlPullParser.START_TAG
                        || xml.getIdAttributeResourceValue(0) != view.getId()) continue;
                for (int i = 0; i < xml.getAttributeCount(); i++) {
                    String name = xml.getAttributeName(i);
                    if (!"src".equals(name) && !"srcCompat".equals(name)) continue;
                    int id = xml.getAttributeResourceValue(i, 0);
                    if (id != 0 && view.getContext().getDrawable(id).getConstantState() == state) return id;
                }
            }
        } catch (Exception | LinkageError ignored) { }
        return 0;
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
                                         int resourceId, Bitmap bitmap, Uri image, Uri bound, String generated) {
        File png = null;
        File xml = null;
        try {
            if (captureSource(ctx, image, pick, true) || (bound != null && !bound.equals(image)
                    && captureSource(ctx, bound, pick, true))) return true;
            png = File.createTempFile("taplus_vector_", ".png", ctx.getCacheDir());
            try (OutputStream out = new java.io.FileOutputStream(png)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return false;
            }
            if (generated != null) {
                xml = File.createTempFile("taplus_vector_", ".xml", ctx.getCacheDir());
                try (OutputStream out = new java.io.FileOutputStream(xml)) {
                    out.write(generated.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                return publish(ctx, xml, pick, "Taplus_compose_vector.xml", null, "application/vnd.android.vector+xml", null, png);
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
            if (generated == null) bitmap.recycle();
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

    private static java.util.List<String> snapshotChatSources(View selected) {
        if (!isFrescoView(selected) || !isAnimatedView(selected)) return java.util.Collections.emptyList();
        java.util.List<String> out = new java.util.ArrayList<>();
        View current = selected;
        for (int depth = 0; current != null && depth < 12; depth++) {
            Object holder = boundField(current.getLayoutParams(), "mViewHolder");
            if (holder != null) {
                // Only inspect cells bound to this exact view in the nearest RecyclerView row.
                try {
                    for (Class<?> type = holder.getClass(); type != null; type = type.getSuperclass()) {
                        for (Field field : type.getDeclaredFields()) {
                            if (Modifier.isStatic(field.getModifiers()) || !java.util.List.class.isAssignableFrom(field.getType())) continue;
                            field.setAccessible(true);
                            java.util.List<?> cells = (java.util.List<?>) field.get(holder);
                            if (cells == null) continue;
                            for (int i = 0; i < Math.min(64, cells.size()); i++) {
                                Object cell = cells.get(i);
                                if (cell == null || cell instanceof View) continue;
                                readBoundCell(cell, selected, out);
                                if (!out.isEmpty()) return out;
                            }
                        }
                    }
                } catch (Exception | LinkageError ignored) {
                    // A missing model does not prevent capture through the image controller.
                }
                break;
            }
            android.view.ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
        }
        return out;
    }

    private static void readBoundCell(Object cell, View selected, java.util.List<String> out) throws IllegalAccessException {
        Field[] fields = cell.getClass().getDeclaredFields();
        for (Field field : fields) {
            if (Modifier.isStatic(field.getModifiers()) || !View.class.isAssignableFrom(field.getType())) continue;
            field.setAccessible(true);
            if (field.get(cell) != selected) continue;
            for (Field model : fields) {
                if (Modifier.isStatic(model.getModifiers()) || model.getType().isPrimitive()
                        || View.class.isAssignableFrom(model.getType())) continue;
                model.setAccessible(true);
                Object content = model.get(cell);
                Object animation = boundField(content, "animateUrl");
                if (animation != null) appendChatUrls(boundField(animation, "urlModel"), out);
                appendChatUrls(boundField(content, "url"), out);
                if (!out.isEmpty()) return;
            }
            return;
        }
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

    private static boolean captureBoundImage(Context ctx, View view, String pick,
                                             java.util.List<String> chatSources, boolean allowStatic) {
        try {
            if (isQqSticker(view)) {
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
            Object controller = isFrescoView(view) ? invokeNoArg(view, "getController") : null;
            if (controller != null) {
                try {
                    Class<?> supplierType = Class.forName("com.facebook.common.internal.Supplier", false, loader);
                    collectFrescoRequests(controller, requestType, supplierType, requests, 0, new int[] {32});
                } catch (ClassNotFoundException | LinkageError ignored) {
                    // The selected row can still provide a bound URL without the supplier API.
                }
            }
            Log.i(TAG, pick + " Fresco requests=" + requests.size() + " boundChatSources=" + chatSources.size());
            for (Object bound : requests) {
                if (captureFrescoRequest(ctx, pick, loader, requestType, bound, allowStatic)) return true;
            }
            for (String url : chatSources) {
                Object bound;
                try {
                    bound = requestType.getMethod("fromUri", String.class).invoke(null, url);
                } catch (Exception | LinkageError ignored) {
                    if (captureSource(ctx, Uri.parse(url), pick)) return true;
                    continue;
                }
                if (bound != null && captureFrescoRequest(ctx, pick, loader, requestType, bound, false)) {
                    Log.i(TAG, pick + " bound chat image captured");
                    return true;
                }
            }
            return false;
        } catch (Exception | LinkageError e) {
            logFailure(pick + " bound image original", e);
            return false;
        }
    }

    // Follow only the selected controller's request and supplier edges. Never invoke Supplier.get():
    // it can start a fetch. Captured requests may be stored as Object after type erasure.
    private static void collectFrescoRequests(Object node, Class<?> requestType, Class<?> supplierType,
                                               java.util.Set<Object> requests, int depth, int[] budget) {
        if (node == null || depth > 4 || budget[0]-- <= 0 || requests.size() >= 12) return;
        for (Class<?> owner = node.getClass(); owner != null && owner != Object.class; owner = owner.getSuperclass()) {
            for (Field field : owner.getDeclaredFields()) {
                Class<?> type = field.getType();
                if (Modifier.isStatic(field.getModifiers()) || type.isPrimitive()) continue;
                if (type != Object.class && !requestType.isAssignableFrom(type) && !supplierType.isAssignableFrom(type)
                        && !(depth > 0 && java.util.List.class.isAssignableFrom(type))) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(node);
                    if (requestType.isInstance(value)) requests.add(value);
                    else if (supplierType.isInstance(value)) {
                        collectFrescoRequests(value, requestType, supplierType, requests, depth + 1, budget);
                    } else if (depth > 0 && value instanceof java.util.List) {
                        java.util.List<?> children = (java.util.List<?>) value;
                        for (int i = 0; i < Math.min(12, children.size()) && budget[0] > 0; i++) {
                            Object child = children.get(i);
                            if (supplierType.isInstance(child)) {
                                collectFrescoRequests(child, requestType, supplierType, requests, depth + 1, budget);
                            }
                        }
                    }
                } catch (Exception | LinkageError ignored) {
                    // An inaccessible field does not invalidate other request sources.
                }
                if (requests.size() >= 12) return;
            }
        }
    }

    private static boolean captureFrescoRequest(Context ctx, String pick, ClassLoader loader,
                                                Class<?> requestType, Object request, boolean allowStatic)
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
            Object choice = invokeNoArg(request, "getCacheChoice");
            if (choice == null) {
                for (Field field : requestType.getFields()) {
                    if (!Modifier.isStatic(field.getModifiers()) && field.getType().isEnum()
                            && field.getType().getSimpleName().equals("CacheChoice")) {
                        choice = field.get(request);
                        break;
                    }
                }
            }
            switch (choice instanceof Enum ? ((Enum<?>) choice).name() : "DEFAULT") {
                case "SMALL":
                    cache = invokeNoArg(factory, "getSmallImageFileCache");
                    if (cache == null) cache = uniqueAccessor(factoryType, factory, cacheType, "getMainFileCache");
                    break;
                case "CUSTOM":
                    cache = namedFileCache(factory, request, cacheType);
                    break;
                default:
                    cache = factoryType.getMethod("getMainFileCache").invoke(factory);
                    break;
            }
            Object resource = cache == null ? null : cacheType.getMethod("getResource", keyType).invoke(cache, key);
            if (resource != null) {
                Class<?> binary = Class.forName("com.facebook.binaryresource.BinaryResource", false, loader);
                InputStream bytes = (InputStream) uniqueAccessor(binary, resource, InputStream.class, null);
                if (capture(ctx, bytes, pick, null, null, false, loader, allowStatic)) {
                    Log.i(TAG, pick + " Fresco original captured");
                    return true;
                }
            }
        } catch (Exception | LinkageError e) {
            logFailure(pick + " Fresco disk cache", e);
        }
        return captureSource(ctx, uri, pick, allowStatic);
    }

    private static Object uniqueAccessor(Class<?> owner, Object target, Class<?> result, String exclude)
            throws ReflectiveOperationException {
        Method match = null;
        for (Method method : owner.getMethods()) {
            if (Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 0
                    || method.getReturnType() != result || method.getName().equals(exclude)) continue;
            if (match != null) return null;
            match = method;
        }
        return match == null ? null : match.invoke(target);
    }

    // Use only a live cache keyed by this request; never choose an arbitrary named cache.
    private static Object namedFileCache(Object factory, Object request, Class<?> cacheType) throws IllegalAccessException {
        Object match = null;
        for (Field field : factory.getClass().getFields()) {
            if (Modifier.isStatic(field.getModifiers()) || !java.util.Map.class.isAssignableFrom(field.getType())) continue;
            java.util.Map<?, ?> caches = (java.util.Map<?, ?>) field.get(factory);
            if (caches == null || caches.isEmpty()) continue;
            for (Field key : request.getClass().getFields()) {
                if (Modifier.isStatic(key.getModifiers()) || key.getType() != String.class) continue;
                Object name = key.get(request);
                if (name == null) continue;
                Object value = caches.get(name);
                if (!cacheType.isInstance(value)) continue;
                if (match != null && match != value) return null;
                match = value;
            }
        }
        return match;
    }

    private static boolean isFrescoView(View view) {
        for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
            if ("com.facebook.drawee.view.DraweeView".equals(type.getName())) return true;
        }
        return false;
    }

    private static boolean isQqSticker(View view) {
        return "com.tencent.mobileqq.qqui.widget.RoundBubbleImageView".equals(view.getClass().getName());
    }

    /** Records only the selected sticker, not the overlaid portal window. */
    private static boolean publishAnimation(Context ctx, String pick, View view) {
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

    private static boolean isSvg(File file) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            // Parse only the root tag, never load external resources or render the document.
            byte[] prefix = new byte[(int) Math.min(file.length(), 8192)];
            new java.io.DataInputStream(in).readFully(prefix);
            org.xmlpull.v1.XmlPullParser xml = android.util.Xml.newPullParser();
            xml.setInput(new java.io.ByteArrayInputStream(prefix), null);
            return xml.nextTag() == org.xmlpull.v1.XmlPullParser.START_TAG && "svg".equals(xml.getName())
                    && (xml.getNamespace().isEmpty() || "http://www.w3.org/2000/svg".equals(xml.getNamespace()));
        } catch (Exception ignored) {
            return false;
        }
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
                // Only call an Animatable accessor; other controller methods can release the image.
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

    static boolean allowed(Activity activity) {
        return activity != null && !activity.isDestroyed() && activity.getWindow() != null
                && (activity.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) == 0;
    }

    static final ThreadLocal<String> tapPick = new ThreadLocal<>();

    private static String mark(Bundle result) {
        String pick = tapPick.get();
        if (pick == null) pick = UUID.randomUUID().toString();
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
            LayoutCapture.attach(activity, null);
            LayoutCapture.publish(context, activity, activity.getWindow().peekDecorView(), pick, null, null,
                    null, LayoutCapture.freeformTransform(activity));
            fromWebImage(context, pick, uri);
        } catch (Exception | LinkageError e) {
            logFailure("selected URL", e);
        }
    }

    static void fromWebImage(Context context, String pick, Uri uri) {
        notifyCapturing(context, pick);
        CaptureDispatcher.submit(context, pick, () -> {
            if (!captureUri(context, uri, pick, true)) finishCapturing(context, pick);
        });
    }

    static Uri imageUri(Bundle result) {
        if (result == null) return null;
        Uri uri = parseUri(result.getString("imgUrl"));
        return uri != null ? uri : parseUri(result.getString("imageUrl"));
    }

    static Uri parseUri(String value) {
        if (value == null || value.length() > 8192) return null;
        Uri uri = Uri.parse(value.startsWith("//") ? "https:" + value : value);
        String scheme = uri.getScheme();
        if (!"content".equals(scheme) && !"http".equals(scheme) && !"https".equals(scheme)) return null;
        return uri.getHost() == null || uri.getUserInfo() != null ? null : uri;
    }

    /** Start a bounded download so the paired photograph and movie can arrive together. */
    private static final class SourceDownload implements AutoCloseable {
        final File file;
        final java.util.concurrent.FutureTask<File> task;
        volatile boolean cancelled;
        boolean keep;

        SourceDownload(Context ctx, Uri source, long deadline) throws Exception {
            if (android.os.SystemClock.elapsedRealtime() >= deadline) throw new java.net.SocketTimeoutException("Live Photo deadline");
            file = File.createTempFile("taplus_pair_", ".tmp", ctx.getCacheDir());
            task = new java.util.concurrent.FutureTask<>(() -> {
                HttpURLConnection connection = null;
                boolean complete = false;
                try {
                    InputStream input;
                    String scheme = source.getScheme();
                    if ("file".equals(scheme) || "content".equals(scheme)) {
                        input = ctx.getContentResolver().openInputStream(source);
                    } else {
                        Uri uri = parseUri(source.toString());
                        if (uri == null) return null;
                        int timeout = (int) Math.max(1, Math.min(2500, deadline - android.os.SystemClock.elapsedRealtime()));
                        connection = (HttpURLConnection) new URL(uri.toString()).openConnection();
                        connection.setInstanceFollowRedirects(false);
                        connection.setConnectTimeout(timeout);
                        connection.setReadTimeout(timeout);
                        if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > LIMIT) return null;
                        input = connection.getInputStream();
                    }
                    if (input == null) return null;
                    try (InputStream in = input; OutputStream out = new java.io.FileOutputStream(file)) { copy(in, out, deadline); }
                    complete = file.length() > 0;
                    return complete ? file : null;
                } finally {
                    if (connection != null) connection.disconnect();
                    if (!complete || cancelled || Thread.currentThread().isInterrupted()
                            || android.os.SystemClock.elapsedRealtime() >= deadline) file.delete();
                }
            });
            try {
                MOTION_IO.execute(task);
            } catch (RuntimeException e) {
                file.delete();
                throw e;
            }
        }

        File await(long deadline) throws Exception {
            try {
                File result = task.get(Math.max(1, deadline - android.os.SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
                keep = result != null && result.length() > 0;
                return keep ? result : null;
            } catch (java.util.concurrent.TimeoutException e) {
                throw new java.net.SocketTimeoutException("Live Photo deadline");
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception) throw (Exception) cause;
                if (cause instanceof LinkageError) throw (LinkageError) cause;
                throw new java.io.IOException("Live Photo download failed", cause);
            }
        }

        @Override public void close() {
            if (!keep) {
                cancelled = true;
                task.cancel(true);
                MOTION_IO.remove(task);
                file.delete();
            }
        }
    }

    /** Bound the caller's wait even if an app provider or socket ignores interruption. */
    private static File stageSource(Context ctx, Uri source, long deadline) throws Exception {
        if (source == null) return null;
        try (SourceDownload download = new SourceDownload(ctx, source, deadline)) {
            return download.await(deadline);
        }
    }

    private static boolean captureMotionPhotoPair(Context ctx, View view, String pick, Uri movie,
                                                  Uri image, Uri request, Bitmap bitmap, long deadline) {
        File video = null, photo = null;
        SourceDownload videoDownload = null, photoDownload = null;
        try {
            MotionPair cached = lastMotionPair;
            if (cached != null && cached.matches(movie, image, request)) {
                Log.i(TAG, pick + " selected Live Photo pair reused");
                return publish(ctx, cached.video, pick, "Taplus_live_photo", cached.extension, null, null, cached.photo, cached.mime);
            }
            Uri firstPhoto = image != null ? image : request;
            videoDownload = new SourceDownload(ctx, movie, deadline);
            if (firstPhoto != null) photoDownload = new SourceDownload(ctx, firstPhoto, deadline);
            video = videoDownload.await(deadline);
            if (video == null) return false;
            String extension = videoExtension(video);
            if (extension == null) return false;
            Uri previous = null;
            for (Uri uri : new Uri[] {image, request}) {
                if (uri == null || uri.equals(previous) || android.os.SystemClock.elapsedRealtime() >= deadline) continue;
                previous = uri;
                try {
                    photo = uri.equals(firstPhoto) ? photoDownload.await(deadline) : stageSource(ctx, uri, deadline);
                    ImageFormat format = photo == null ? null : ImageFormat.read(photo);
                    if (format != null && !format.animated) break;
                } catch (Exception | LinkageError ignored) { }
                if (photo != null) { photo.delete(); photo = null; }
            }
            if (photo == null && android.os.SystemClock.elapsedRealtime() < deadline) {
                Bundle source = Bridge.resolveSelectedFile(view);
                ParcelFileDescriptor fd = source == null ? null : source.getParcelable("filePfd", ParcelFileDescriptor.class);
                if (fd != null) {
                    photo = File.createTempFile("taplus_primary_", ".tmp", ctx.getCacheDir());
                    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd);
                         OutputStream out = new java.io.FileOutputStream(photo)) { copy(in, out, deadline); }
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
            boolean published = publish(ctx, video, pick, "Taplus_live_photo", extension, null, null, photo, mime);
            if (published && mime != null) {
                lastMotionPair = new MotionPair(movie, image, request, video, photo, extension, mime);
                if (cached != null) cached.delete();
                video = null;
                photo = null;
            }
            return published;
        } catch (Exception | LinkageError e) {
            logFailure(pick + " paired Live Photo", e);
            return false;
        } finally {
            if (videoDownload != null) videoDownload.close();
            if (photoDownload != null) photoDownload.close();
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
        if (isXTimelinePlaylist(ctx, source)) return captureXTimelinePlaylist(ctx, source, pick);
        HttpURLConnection connection = null;
        try {
            if ("content".equals(source.getScheme())) {
                return capture(ctx, ctx.getContentResolver().openInputStream(source), pick, null, null, false, null, allowStatic);
            }
            InputStream cached = MediaCache.open(ctx, source, LIMIT);
            if (cached != null && capture(ctx, cached, pick, null, null, false, null, allowStatic)) {
                Log.i(TAG, pick + " selected original from local cache");
                return true;
            }
            URL url = new URL(source.toString());
            int code;
            for (int redirects = 0; ; redirects++) {
                connection = (HttpURLConnection) url.openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(2500);
                connection.setReadTimeout(2500);
                code = connection.getResponseCode();
                if (code == 200 || redirects == 3) break;
                URL next = imageRedirect(url, code, connection.getHeaderField("Location"));
                if (next == null) break;
                connection.disconnect();
                url = next;
            }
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

    private static URL imageRedirect(URL from, int code, String location) throws java.net.MalformedURLException {
        if (location == null || location.trim().isEmpty() || location.length() > 8192
                || (code != 301 && code != 302 && code != 303 && code != 307 && code != 308)) return null;
        URL to = new URL(from, location);
        if (to.getHost().isEmpty() || to.getUserInfo() != null || to.toString().length() > 8192) return null;
        if ("https".equals(to.getProtocol())) return to;
        return "http".equals(from.getProtocol()) && "http".equals(to.getProtocol())
                && from.getHost().equalsIgnoreCase(to.getHost()) && from.getPort() == to.getPort() ? to : null;
    }

    private static boolean isXTimelinePlaylist(Context ctx, Uri source) {
        String path = source.getPath();
        return "com.twitter.android".equals(ctx.getPackageName())
                && isXVideoHost(source) && path != null && path.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8");
    }

    private static final class XHlsPart {
        final Uri uri;
        final long offset, length;

        XHlsPart(Uri uri, String range, long implicitOffset) throws java.io.IOException {
            this.uri = uri;
            if (range == null) {
                offset = 0;
                length = -1;
                return;
            }
            if (!range.matches("[0-9]+(@[0-9]+)?")) throw new java.io.IOException("invalid X HLS byte range");
            int at = range.indexOf('@');
            length = Long.parseLong(at < 0 ? range : range.substring(0, at));
            offset = at < 0 ? implicitOffset : Long.parseLong(range.substring(at + 1));
            if (length <= 0 || length > LIMIT || offset < 0 || offset > Long.MAX_VALUE - length)
                throw new java.io.IOException("invalid X HLS offset or length");
        }
    }

    /** X publishes VOD GIFs as HLS master playlists with fragmented MP4 segments. */
    private static boolean captureXTimelinePlaylist(Context ctx, Uri source, String pick) {
        long deadline = android.os.SystemClock.elapsedRealtime() + 12000;
        File assembled = null;
        try {
            Uri mediaPlaylist = source;
            String playlist = null;
            for (int depth = 0; depth < 4; depth++) {
                playlist = readXPlaylist(ctx, mediaPlaylist, deadline);
                Uri variant = xPlaylistVariant(playlist, mediaPlaylist);
                if (variant == null) break;
                mediaPlaylist = variant;
            }
            if (playlist == null || !playlist.contains("#EXT-X-ENDLIST")) return false;
            XHlsPart initialization = xPlaylistMap(playlist, mediaPlaylist);
            if (initialization == null) {
                Log.w(TAG, pick + " X HLS has no fragmented MP4 initialization segment");
                return false;
            }
            java.util.List<XHlsPart> segments = xPlaylistSegments(playlist, mediaPlaylist);
            if (segments.isEmpty()) return false;
            assembled = File.createTempFile("taplus_x_hls_", ".mp4", ctx.getCacheDir());
            try (OutputStream out = new java.io.FileOutputStream(assembled)) {
                downloadXHlsPart(ctx, initialization, out, assembled, deadline);
                for (XHlsPart segment : segments) downloadXHlsPart(ctx, segment, out, assembled, deadline);
            }
            if (!isIsoBmff(assembled)) {
                Log.w(TAG, pick + " X HLS assembled data is not an MP4 container");
                return false;
            }
            Log.i(TAG, pick + " X HLS original assembled segments=" + segments.size()
                    + " bytes=" + assembled.length());
            return publish(ctx, assembled, pick, null, "mp4", null, null);
        } catch (Exception | LinkageError e) {
            logFailure(pick + " read X HLS original", e);
            return false;
        } finally {
            if (assembled != null) assembled.delete();
        }
    }

    private static String readXPlaylist(Context ctx, Uri source, long deadline) throws Exception {
        HttpURLConnection connection = null;
        try {
            if (!isXVideoHost(source)) throw new java.io.IOException("untrusted X playlist host");
            InputStream input = MediaCache.open(ctx, source, 1024 * 1024);
            if (input == null) {
                int timeout = (int) Math.max(1, Math.min(2500, deadline - android.os.SystemClock.elapsedRealtime()));
                connection = (HttpURLConnection) new URL(source.toString()).openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(timeout);
                connection.setReadTimeout(timeout);
                if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > 1024 * 1024)
                    throw new java.io.IOException("X playlist HTTP response rejected");
                input = connection.getInputStream();
            }
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            try (InputStream in = input) { copy(in, bytes, deadline, 1024 * 1024); }
            String playlist = bytes.toString("UTF-8");
            if (!playlist.trim().startsWith("#EXTM3U")) throw new java.io.IOException("invalid X playlist");
            return playlist;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static Uri xPlaylistVariant(String playlist, Uri base) throws Exception {
        String selected = null;
        long highestBandwidth = -1;
        String[] lines = playlist.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF:")) continue;
            long bandwidth = 0;
            int at = line.indexOf("BANDWIDTH=");
            if (at >= 0) {
                int end = line.indexOf(',', at);
                try { bandwidth = Long.parseLong(line.substring(at + 10, end < 0 ? line.length() : end)); }
                catch (NumberFormatException ignored) { }
            }
            for (int next = i + 1; next < lines.length; next++) {
                String reference = lines[next].trim();
                if (reference.isEmpty() || reference.startsWith("#")) continue;
                if (selected == null || bandwidth > highestBandwidth) {
                    selected = reference;
                    highestBandwidth = bandwidth;
                }
                break;
            }
        }
        return selected == null ? null : resolveXPlaylistUri(base, selected);
    }

    private static XHlsPart xPlaylistMap(String playlist, Uri base) throws Exception {
        for (String raw : playlist.split("\\r?\\n")) {
            String line = raw.trim();
            if (!line.startsWith("#EXT-X-MAP:")) continue;
            String reference = xHlsAttribute(line, "URI");
            if (reference == null) return null;
            Uri uri = resolveXPlaylistUri(base, reference);
            return uri == null ? null : new XHlsPart(uri, xHlsAttribute(line, "BYTERANGE"), 0);
        }
        return null;
    }

    private static String xHlsAttribute(String line, String name) throws java.io.IOException {
        int start = line.indexOf(name + "=");
        if (start < 0) return null;
        start += name.length() + 1;
        int end = line.indexOf('"', start + 1);
        if (end <= start + 1 || line.charAt(start) != '"') throw new java.io.IOException("invalid X HLS attribute");
        return line.substring(start + 1, end);
    }

    private static java.util.List<XHlsPart> xPlaylistSegments(String playlist, Uri base) throws Exception {
        java.util.List<XHlsPart> segments = new java.util.ArrayList<>();
        String range = null;
        XHlsPart previous = null;
        for (String raw : playlist.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-KEY:") && !line.equals("#EXT-X-KEY:METHOD=NONE"))
                throw new java.io.IOException("encrypted X HLS playlist");
            if (line.startsWith("#EXT-X-BYTERANGE:")) {
                if (range != null) throw new java.io.IOException("duplicate X HLS byte range");
                range = line.substring(line.indexOf(':') + 1).trim();
            }
            if (line.isEmpty() || line.startsWith("#")) continue;
            Uri uri = resolveXPlaylistUri(base, line);
            if (uri == null || segments.size() == 128) return java.util.Collections.emptyList();
            long next = previous != null && previous.length > 0 && uri.equals(previous.uri)
                    ? previous.offset + previous.length : -1;
            previous = new XHlsPart(uri, range, next);
            segments.add(previous);
            range = null;
        }
        return range == null ? segments : java.util.Collections.emptyList();
    }

    private static Uri resolveXPlaylistUri(Uri base, String reference) throws Exception {
        URL resolved = new URL(new URL(base.toString()), reference);
        if (!"https".equalsIgnoreCase(resolved.getProtocol()) || resolved.getUserInfo() != null
                || !"video.twimg.com".equalsIgnoreCase(resolved.getHost())) return null;
        return Uri.parse(resolved.toString());
    }

    static boolean isXVideoHost(Uri source) {
        return source != null && "https".equals(source.getScheme())
                && "video.twimg.com".equalsIgnoreCase(source.getHost()) && source.getUserInfo() == null;
    }

    private static void downloadXHlsPart(Context ctx, XHlsPart part, OutputStream out, File assembled, long deadline) throws Exception {
        if (!isXVideoHost(part.uri)) throw new java.io.IOException("untrusted X media segment host");
        long remaining = LIMIT - assembled.length();
        if (remaining <= 0 || part.length > remaining) throw new java.io.IOException("X HLS size limit");
        if (part.length < 0) {
            try (InputStream cached = MediaCache.open(ctx, part.uri, remaining)) {
                if (cached != null) {
                    copy(cached, out, deadline, remaining);
                    return;
                }
            }
        }
        int timeout = (int) Math.max(1, Math.min(2500, deadline - android.os.SystemClock.elapsedRealtime()));
        HttpURLConnection connection = (HttpURLConnection) new URL(part.uri.toString()).openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            String range = part.offset + "-" + (part.offset + part.length - 1);
            if (part.length > 0) connection.setRequestProperty("Range", "bytes=" + range);
            int status = connection.getResponseCode();
            long size = connection.getContentLengthLong();
            if (status != (part.length > 0 ? 206 : 200) || size > remaining)
                throw new java.io.IOException("X media segment HTTP response rejected: " + status);
            if (part.length > 0) {
                String actual = connection.getHeaderField("Content-Range");
                if (actual == null || !actual.startsWith("bytes " + range + "/") || (size >= 0 && size != part.length))
                    throw new java.io.IOException("X HLS range mismatch");
            }
            try (InputStream in = connection.getInputStream()) {
                long copied = copy(in, out, deadline, part.length > 0 ? part.length : remaining);
                if (copied == 0 || (part.length > 0 && copied != part.length))
                    throw new java.io.IOException("incomplete X media segment");
            }
        } finally {
            connection.disconnect();
        }
    }

    // X writes a reserved flag in some MP4 composition-time tables. Android rejects
    // the whole track. Normalize only the staged copy, never the player's cache.
    private static void normalizeXVideoTiming(File file) throws java.io.IOException {
        try (RandomAccessFile mp4 = new RandomAccessFile(file, "rw")) {
            long end = mp4.length();
            for (String box : new String[] {"moov", "trak", "mdia", "minf", "stbl", "ctts"}) {
                while (true) {
                    long start = mp4.getFilePointer();
                    if (end - start < 8) return;
                    long size = mp4.readInt() & 0xffffffffL;
                    if (size < 8 || size > end - start) return;
                    byte[] type = new byte[4];
                    mp4.readFully(type);
                    if (box.equals(new String(type, java.nio.charset.StandardCharsets.US_ASCII))) {
                        end = start + size;
                        break;
                    }
                    mp4.seek(start + size);
                }
            }
            long flags = mp4.getFilePointer();
            if (end - flags < 16 || mp4.readInt() != 1 || mp4.readInt() * 8L != end - flags - 8) return;
            mp4.seek(flags + 3);
            mp4.writeByte(0);
        }
    }

    private static boolean isIsoBmff(File file) throws Exception {
        if (file.length() < 16) return false;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            in.seek(4);
            return in.readInt() == 0x66747970;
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
            // X serves animated timeline media as MP4. Verify that signature before a
            // still-image classifier can reject the bytes or export only a poster.
            if ("com.twitter.android".equals(ctx.getPackageName()) && isIsoBmff(tmp)) {
                normalizeXVideoTiming(tmp);
                return publish(ctx, tmp, pick, name, "mp4", null, null);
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
                if (isSvg(tmp)) {
                    String svgName = name != null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".svg")
                            ? name : "Taplus_" + System.currentTimeMillis() + ".svg";
                    return publish(ctx, tmp, pick, svgName, null, "image/svg+xml", null);
                }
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
            if ((animation || video) && !pick.startsWith("layout:")) {
                transfer.delivery = intent;
                pendingAnimation = transfer;
            }
            ctx.sendBroadcast(intent);
            new Handler(Looper.getMainLooper()).postDelayed(transfer::close, 30000L);
            return true;
        } catch (Exception error) {
            closeFd(original);
            closeFd(previewFd);
            throw error;
        }
    }

    // The first broadcast may predate the portal receiver. Reuse only this pick's unclaimed Binder.
    private static volatile CaptureTransfer pendingAnimation;

    static void replayAnimation(Context context, String pick) {
        CaptureTransfer transfer = pendingAnimation;
        if (transfer == null || pick == null) return;
        synchronized (transfer) {
            Intent intent = transfer.delivery;
            if (intent != null && pick.equals(intent.getStringExtra(PICK_ID))) {
                transfer.delivery = null;
                context.sendBroadcast(intent);
            }
        }
    }

    // Intents cannot carry file descriptors. A single-use Binder passes read-only handles
    // to the portal UID without publishing a file or granting access to an app directory.
    private static final class CaptureTransfer extends Binder {
        private final int portalUid;
        private Intent delivery;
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
            delivery = null;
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
        copy(in, out, android.os.SystemClock.elapsedRealtime() + 8000);
    }

    private static void copy(InputStream in, OutputStream out, long deadline) throws Exception {
        copy(in, out, deadline, LIMIT);
    }

    static long copy(InputStream in, OutputStream out, long deadline, long limit) throws Exception {
        byte[] bytes = new byte[8192];
        long total = 0;
        for (;;) {
            if (Thread.currentThread().isInterrupted() || android.os.SystemClock.elapsedRealtime() >= deadline)
                throw new java.net.SocketTimeoutException("media deadline");
            int n = in.read(bytes);
            if (Thread.currentThread().isInterrupted() || android.os.SystemClock.elapsedRealtime() >= deadline)
                throw new java.net.SocketTimeoutException("media deadline");
            if (n == -1) return total;
            total += n;
            if (total > limit) throw new java.io.IOException("media limit");
            out.write(bytes, 0, n);
        }
    }
}
