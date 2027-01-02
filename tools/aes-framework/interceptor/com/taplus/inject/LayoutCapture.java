package com.taplus.inject;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.os.Build;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ImageView;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import dev.dragshare.catcher.Bridge;
import dev.dragshare.catcher.CaptureRules;
import dev.dragshare.catcher.DrawnContent;

/**
 * 传送门卡片或快捷手势请求当前窗口的控件树：
 * 将节点和屏幕坐标交给传送门；绘制和选中交互由传送门处理。
 */
final class LayoutCapture {
    private static final String TAG = "TaplusPickedMedia";
    private static final String PORTAL = "com.miui.contentextension";
    private static final String ACTION_LAYOUT = "com.taplus.enhance.LAYOUT_CAPTURED";
    private static final String ACTION_NODE_REQUEST = "com.taplus.enhance.LAYOUT_NODE";
    private static final String ACTION_BALL = "com.taplus.enhance.BALL_TOUCH";
    private static final String ACTION_REPLAY = "com.taplus.enhance.LAYOUT_REPLAY";
    private static final String ACTION_SHORTCUT = "com.taplus.enhance.LAYOUT_SHORTCUT";
    private static final String PORTAL_PERMISSION = "com.miui.contentextension.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION";
    private static final String PICK_KEY = "taplus_media_pick";
    private static final int MAX_NODES = 4096;
    private static final int MAX_DEPTH = 64;
    private static final java.util.concurrent.ScheduledExecutorService WORKER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private static final int MAX_CHARS = 160000;
    private static final char FIELD = '\u0001';
    private static final char LINE = '\n';
    private static final int FLAG_TEXT = 1;
    private static final int FLAG_IMAGE = 2;
    private static final int FLAG_ANIMATED = 4;
    private static final int FLAG_VIEWPORT = 8;

    // A system shortcut can arrive after the native press for the same gesture.
    // Keep each route's current pick and its node bindings together.
    private static final LayoutCapture PRESS = new LayoutCapture();
    private static final LayoutCapture SHORTCUT = new LayoutCapture();

    private WeakReference<View> lastRoot;
    private WeakReference<View> lastAnchor;
    private Uri lastAnchorImage;
    private WeakReference<Object> lastInterceptor;
    private volatile String lastPick;
    // Only the layout worker reads or replaces this snapshot.
    private Intent lastLayout;
    private WeakReference<Activity> lastActivity;
    private Map<String, WebImage> lastWebImages = java.util.Collections.emptyMap();
    private Map<String, Bridge.ComposeImage> lastComposeImages = java.util.Collections.emptyMap();
    private Map<String, DrawnContent.Part> lastDrawnImages = java.util.Collections.emptyMap();
    private static android.content.BroadcastReceiver receiver;
    private static boolean attached;
    private static final java.util.WeakHashMap<Activity, WeakReference<Object>> interceptors = new java.util.WeakHashMap<>();

    private LayoutCapture() {
    }

    private static LayoutCapture forPick(String pick) {
        if (pick == null) return null;
        if (pick.equals(PRESS.lastPick)) return PRESS;
        return pick.equals(SHORTCUT.lastPick) ? SHORTCUT : null;
    }

    /** 每个宿主进程注册一次：弹窗挑完控件后回传“把这个控件的图导出来”。 */
    static synchronized void attach(Activity activity, Object interceptor) {
        if (activity == null) return;
        if (interceptor != null) interceptors.put(activity, new WeakReference<>(interceptor));
        if (attached) return;
        final Context app = activity.getApplicationContext();
        if (app == null) return;
        try {
            receiver = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) {
                    String pick = intent.getStringExtra(PICK_KEY);
                    String path = intent.getStringExtra("path");
                    String request = intent.getStringExtra("request");
                    LayoutCapture capture = forPick(pick);
                    if (path == null || request == null || !request.matches("layout:[0-9a-f-]{36}")) return;
                    if (capture == null) {
                        Log.i(TAG, request + " layout expired");
                        return;
                    }
                    View root = capture.lastRoot.get();
                    Activity owner = capture.lastActivity.get();
                    if (!PickedMedia.allowed(owner) || !PickedMedia.isPressRoot(owner.getWindow().peekDecorView(), root)) return;
                    WebImage web = capture.lastWebImages.get(path);
                    if (web != null) {
                        if (!web.page.current(root)) return;
                        if (web.direct != null) {
                            PickedMedia.fromWebImage(app, request, web.direct);
                        } else {
                            CaptureDispatcher.submit(app, request, () -> {
                                try {
                                    Uri source = web.resolveGecko();
                                    if (source != null) root.post(() -> {
                                        if (pick.equals(capture.lastPick) && PickedMedia.allowed(owner) && web.page.current(root))
                                            PickedMedia.fromWebImage(app, request, source);
                                    });
                                    else Log.i(TAG, request + " no unique static web image");
                                } catch (Exception | LinkageError error) {
                                    Log.w(TAG, request + " web source unavailable: " + error.getClass().getSimpleName());
                                }
                            });
                        }
                        return;
                    }
                    DrawnContent.Part drawn = capture.lastDrawnImages.get(path);
                    if (drawn != null) {
                        View host = resolve(root, path.substring(0, path.lastIndexOf('.')));
                        if (host == null || CaptureRules.isComposeHost(host) || CaptureRules.flutterProvider(host) != null) return;
                        Log.i(TAG, request + " layout drawn image");
                        DrawnContent.Part current = drawn.frameIn(drawnParts(host));
                        if (current != null) {
                            PickedMedia.fromDrawnPart(app, request, host, current, current.bitmap(), drawn.sameImage(current));
                        } else {
                            CaptureDispatcher.finishCapturing(app, request);
                        }
                        return;
                    }
                    Bridge.ComposeImage snapshot = capture.lastComposeImages.get(path);
                    if (snapshot != null) {
                        if (snapshot.previewOnly()) {
                            Log.i(TAG, request + " layout Compose selection preview only");
                            return;
                        }
                        View host = resolveComposeImage(root, path, snapshot);
                        if (host == null) {
                            Log.i(TAG, request + " layout Compose image changed");
                        } else if (snapshot.source != null) {
                            Log.i(TAG, request + " layout Compose source=" + snapshot.source.getScheme());
                            PickedMedia.fromLayoutImage(app, owner, request, snapshot.source);
                        } else {
                            String xml = snapshot.vectorXml();
                            Bitmap bitmap = snapshot.bitmap();
                            if (xml == null) PickedMedia.fromDrawnImage(app, request, bitmap);
                            else PickedMedia.fromComposeVector(app, request, xml, bitmap != null ? bitmap : snapshot.drawPreview(host));
                        }
                        return;
                    }
                    View node = resolve(root, path);
                    if (node != null && node.isShown()) {
                        Uri image = capture.lastAnchor.get() == node ? capture.lastAnchorImage : null;
                        if (Bridge.isWebViewLike(node) && image == null) return;
                        Bundle stock = fetchStock(capture.lastInterceptor.get(), node, 2);
                        // 只要还能取到原图来源就交给捕获流程，不再要求宿主把它判成图片。
                        if (image == null && stock != null) image = PickedMedia.imageUri(stock);
                        Bitmap bitmap = stock == null ? null : stock.getParcelable("viewBitmap", Bitmap.class);
                        Log.i(TAG, request + " layout view=" + node.getClass().getName()
                                + " bitmap=" + (bitmap != null) + " source=" + (image != null));
                        if (image == null && stock == null
                                && !(node instanceof ImageView && ((ImageView) node).getDrawable() != null)) return;
                        PickedMedia.fromLayoutResult(app, owner, node, request, stock, image, bitmap);
                    }
                }
            };
            android.content.IntentFilter filter = new android.content.IntentFilter(ACTION_NODE_REQUEST);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
            attached = true;
            android.content.BroadcastReceiver shortcut = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) {
                    try {
                        if (ACTION_BALL.equals(intent.getAction())) captureBall(intent);
                        else if (ACTION_REPLAY.equals(intent.getAction())) {
                            String pick = intent.getStringExtra(PICK_KEY);
                            PickedMedia.replayAnimation(app, pick);
                            LayoutCapture capture = forPick(pick);
                            if (capture == null || !enabled(app)) return;
                            WORKER.execute(() -> {
                                if (capture.lastLayout != null && pick.equals(capture.lastPick)
                                        && pick.equals(capture.lastLayout.getStringExtra(PICK_KEY))) {
                                    app.sendBroadcast(capture.lastLayout);
                                }
                            });
                        } else captureShortcut(app, intent, null);
                    } catch (Throwable error) {
                        Log.w(TAG, "capture request failed", error);
                    }
                }
            };
            android.content.IntentFilter shortcutFilter = new android.content.IntentFilter(ACTION_SHORTCUT);
            shortcutFilter.addAction(ACTION_REPLAY);
            // Lazy frameworks receive BALL_TOUCH at the resumed proxy, before an interceptor exists.
            try {
                Class.forName("miui.contentcatcher.TaplusBallReceiver", false, Activity.class.getClassLoader());
            } catch (ClassNotFoundException eagerFramework) {
                shortcutFilter.addAction(ACTION_BALL);
            }
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(shortcut, shortcutFilter, PORTAL_PERMISSION, null, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(shortcut, shortcutFilter, PORTAL_PERMISSION, null);
            }
            Log.i(TAG, "layout node receiver ready for " + app.getPackageName());
        } catch (Throwable error) {
            Log.w(TAG, "layout receiver failed: " + error.getClass().getSimpleName());
        }
    }

    static void captureShortcut(Context context, Intent intent, Activity resumed) {
        String pick = intent.getStringExtra(PICK_KEY);
        String target = intent.getStringExtra("activity");
        long age = android.os.SystemClock.uptimeMillis() - intent.getLongExtra("at", 0);
        Log.i(TAG, "layout request target=" + target + " age=" + age + " ball="
                + intent.getBooleanExtra("taplus_enh_intent_ball", false));
        if (pick == null || target == null || age < 0 || age > 1000 || !enabled(context)) return;
        if (forPick(pick) != null || !context.getPackageName().equals(intent.getPackage())) return;
        Activity matched = resumed != null ? resumed : find(target);
        if (!PickedMedia.allowed(matched) || matched.isFinishing()) return;
        if (resumed != null) {
            String name = resumed.getComponentName().getClassName();
            if (!name.equals(target) && !target.startsWith(name + "-") && !name.startsWith(target + "-")) return;
        }
        View root = pressRoot(matched, intent);
        if (root == null) return;
        if (resumed == null && !matched.hasWindowFocus() && !root.hasWindowFocus()
                && !intent.getBooleanExtra("taplus_enh_intent_ball", false)) return;
        SHORTCUT.collectLayout(context, matched, root, pick, null, null, interceptorOf(matched), freeformTransform(matched));
    }

    static View pressRoot(Activity activity, Intent intent) {
        View decor = activity.getWindow().peekDecorView();
        View root = decor;
        if (intent.hasExtra("taplus_press_window")) {
            android.os.IBinder token = intent.getExtras().getBinder("taplus_press_window");
            if (token == null || decor == null) return null;
            if (decor.getWindowToken() != token) {
                root = null;
                for (View candidate : WindowInspector.getGlobalWindowViews()) {
                    if (candidate.getWindowToken() == token) {
                        root = candidate;
                        break;
                    }
                }
            }
        }
        return PickedMedia.isPressRoot(decor, root) ? root : null;
    }

    /** 旧版框架会主动创建客户端，沿用进程接收器，落点校验和长按入口与新框架共用。 */
    private static void captureBall(Intent intent) {
        String target = intent.getStringExtra("activity");
        if (target == null) return;
        Activity activity = find(target);
        if (activity == null) return;
        Object interceptor = interceptorOf(activity);
        new BallTouch().accept(() -> interceptor, intent);
    }

    /**
     * AES reports a short activity name while MIUI may append an instance suffix such as -New1.
     * Exact match first, then a prefix match, and finally the only live Activity.
     */
    private static synchronized Activity find(String target) {
        Activity loose = null;
        Activity focused = null;
        Activity only = null;
        int count = 0;
        StringBuilder names = new StringBuilder();
        for (Activity activity : new java.util.ArrayList<>(interceptors.keySet())) {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) continue;
            String name = activity.getComponentName().getClassName();
            if (target.equals(name)) return activity;
            if (loose == null && (name.startsWith(target) || target.startsWith(name))) loose = activity;
            if (focused == null && activity.hasWindowFocus()) focused = activity;
            only = activity;
            count++;
            names.append(names.length() == 0 ? "" : ",").append(name);
        }
        if (loose != null) return loose;
        if (focused != null) return focused;
        if (count == 1) return only;
        Log.w(TAG, "no activity match for " + target + " candidates=" + count + " names=" + names);
        return null;
    }

    private static synchronized Object interceptorOf(Activity activity) {
        WeakReference<Object> value = interceptors.get(activity);
        return value == null ? null : value.get();
    }

    private static final class Node {
        final String path;
        final String type;
        final int depth;
        final int left;
        final int top;
        final int right;
        final int bottom;
        final int flags;
        final String text;
        WebImage webImage;

        Node(String path, String type, int depth, int left, int top, int right, int bottom,
             int flags, String text) {
            this.path = path;
            this.type = type;
            this.depth = depth;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.flags = flags;
            this.text = text;
        }
    }

    // MIUI scales the task surface around its top-left, after View and DOM layout.
    static Matrix freeformTransform(Activity activity) {
        if (!activity.isInMultiWindowMode()) return null;
        try {
            Object info = Class.forName("miui.app.MiuiFreeFormManager")
                    .getMethod("getFreeFormStackInfoByActivity", Activity.class).invoke(null, activity);
            if (info == null) return null;
            float scale = info.getClass().getField("freeFormScale").getFloat(info);
            Rect bounds = (Rect) info.getClass().getField("bounds").get(info);
            if (!Float.isFinite(scale) || scale <= 0 || scale == 1 || bounds == null || bounds.isEmpty()) return null;
            Matrix transform = new Matrix();
            transform.setScale(scale, scale, bounds.left, bounds.top);
            return transform;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /** 抓树并发给传送门。 */
    static void publish(Context context, Activity activity, View anchor, String pick, Bundle result, Uri image, Object interceptor, Matrix transform) {
        if (anchor == null || !anchor.isAttachedToWindow() || !enabled(context)) return;
        // Return the hit immediately. View traversal must stay on the owning UI thread.
        View root = anchor.getRootView();
        root.post(() -> {
            if (forPick(pick) != null || !PickedMedia.allowed(activity)
                    || !PickedMedia.isPressRoot(activity.getWindow().peekDecorView(), root)) return;
            if (anchor.getRootView() == root) PRESS.collectLayout(context, activity, anchor, pick, result, image, interceptor, transform);
            else PRESS.collectLayout(context, activity, root, pick, null, null, interceptor, transform);
        });
    }

    private void collectLayout(Context context, Activity activity, View anchor, String pick, Bundle result, Uri image,
                               Object interceptor, Matrix transform) {
        if (context == null || anchor == null || pick == null || !PickedMedia.allowed(activity)) return;
        if (!enabled(context)) {
            Log.i(TAG, pick + " layout capture disabled by settings");
            return;
        }
        try {
            View root = anchor.getRootView();
            if (root == null) return;
            List<Node> nodes = new ArrayList<>();
            Map<String, Bridge.ComposeImage> composeImages = new HashMap<>();
            String path = pathTo(root, anchor);
            // Preserve the actual long-press hit even when it is beyond the walk budget.
            if (path != null && (result == null || !result.containsKey("taplus_drawn_rect"))) {
                Node selected = captureNode(anchor, path, (int) path.chars().filter(c -> c == '.').count(), result, visibleScreenRect(anchor));
                if (selected != null) nodes.add(selected);
            }
            List<CompletableFuture<List<Node>>> pages = new ArrayList<>();
            Map<String, DrawnContent.Part> drawnImages = new HashMap<>();
            collect(root, "0", 0, nodes, new int[] {MAX_NODES}, new Region(), anchor, composeImages, drawnImages, pages);
            Map<String, WebImage> webImages = new java.util.concurrent.ConcurrentHashMap<>();
            lastWebImages = webImages;
            lastDrawnImages = drawnImages;
            lastRoot = new WeakReference<>(root);
            lastAnchor = new WeakReference<>(anchor);
            lastAnchorImage = image;
            lastInterceptor = new WeakReference<>(interceptor);
            lastActivity = new WeakReference<>(activity);
            lastComposeImages = composeImages;
            lastPick = pick;
            if (!composeImages.isEmpty()) Log.i(TAG, pick + " Compose images=" + composeImages.size());
            // Do not occupy the only worker while the renderer is busy. The shortcut opens at 650 ms.
            CompletableFuture<Void> ready = CompletableFuture.allOf(pages.toArray(new CompletableFuture<?>[0]));
            if (!ready.isDone()) {
                ScheduledFuture<?> deadline = WORKER.schedule(() -> {
                    for (CompletableFuture<List<Node>> page : pages) page.complete(java.util.Collections.emptyList());
                }, result == null ? 550 : 1500, TimeUnit.MILLISECONDS);
                ready.thenRun(() -> deadline.cancel(false));
            }
            ready.thenRunAsync(() -> {
                if (!pick.equals(lastPick)) return;
                for (CompletableFuture<List<Node>> page : pages) {
                    List<Node> html = page.getNow(null);
                    for (Node node : html) {
                        if (node.webImage != null) webImages.put(node.path, node.webImage);
                        nodes.add(node);
                    }
                }
                sendLayout(context, pick, nodes, transform);
            }, WORKER);
        } catch (Throwable error) {
            Log.w(TAG, "layout capture failed: " + error.getClass().getSimpleName());
        }
    }

    private static String pathTo(View root, View view) {
        if (view == root) return "0";
        if (!(view.getParent() instanceof ViewGroup)) return null;
        ViewGroup parent = (ViewGroup) view.getParent();
        String path = pathTo(root, parent);
        int index = parent.indexOfChild(view);
        return path == null || index < 0 ? null : path + "." + index;
    }

    private static void collect(View view, String path, int depth, List<Node> out,
                                int[] budget, Region covered, View anchor, Map<String, Bridge.ComposeImage> composeImages,
                                Map<String, DrawnContent.Part> drawnImages, List<CompletableFuture<List<Node>>> pages) {
        if (view == null || budget[0] <= 0 || depth > MAX_DEPTH) return;
        if (view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0f) return;
        Rect boundsOnScreen = visibleScreenRect(view);
        // Non-clipping containers can have visible children outside their bounds.
        boolean clips = !(view instanceof ViewGroup) || ((ViewGroup) view).getClipChildren();
        boolean visible = boundsOnScreen != null && !covered.quickContains(boundsOnScreen);
        if (visible && covered.isComplex() && !covered.quickReject(boundsOnScreen)) {
            Region remaining = new Region(boundsOnScreen);
            visible = remaining.op(covered, Region.Op.DIFFERENCE);
        }
        if (clips && !visible) return;
        budget[0]--;
        int start = out.size();
        boolean webHost = visible && view instanceof ViewGroup && Bridge.isWebViewLike(view);
        if (webHost) {
            Region area = visibleArea(view);
            if (area != null) pages.add(captureHtml(view, path, depth, area));
        } else if (visible && view instanceof android.widget.FrameLayout && isGeckoView(view)) {
            Region area = visibleArea(view);
            if (area != null) pages.add(captureGecko(view, path, depth, area));
            return;
        }
        if (!(view instanceof ViewGroup) && view != anchor) {
            Node node = captureNode(view, path, depth, null, boundsOnScreen);
            if (node != null) out.add(node);
        }
        boolean semantic = false;
        List<DrawnContent.Part> parts = null;
        if (visible && view instanceof ViewGroup && CaptureRules.COMPOSE_DANMAKU.equals(view.getClass().getName())) {
            // Prefer live positions over duplicate Compose children, keeping semantics as a fallback.
            parts = drawnParts(view);
        } else if (visible && view instanceof ViewGroup && !webHost) {
            android.view.accessibility.AccessibilityNodeProvider flutter = CaptureRules.flutterProvider(view);
            semantic = flutter != null || CaptureRules.isComposeHost(view);
            if (semantic) {
                Region host = visibleArea(view);
                List<Bridge.ComposeText> texts;
                List<Bridge.ComposeImage> images;
                if (flutter != null) {
                    texts = Bridge.Flutter.texts(view, flutter);
                    images = java.util.Collections.emptyList();
                } else {
                    texts = new ArrayList<>();
                    images = new ArrayList<>();
                    Bridge.selectedComposeNodes(view, texts, images);
                }
                for (Bridge.ComposeText text : texts) {
                    Rect bounds = clipped(host, text.bounds);
                    if (bounds != null) out.add(new Node(path + "." + text.key, flutter != null ? "FlutterText" : "ComposeText", depth + 2,
                            bounds.left, bounds.top, bounds.right, bounds.bottom, FLAG_TEXT, text.text));
                }
                for (Bridge.ComposeImage image : images) {
                    Rect bounds = clipped(host, image.bounds);
                    if (bounds == null) continue;
                    String imagePath = path + "." + image.key;
                    composeImages.put(imagePath, image);
                    String type = PickedMedia.isXVideoHost(image.source) ? "ComposeVideo" : "ComposeImage";
                    out.add(new Node(imagePath, type, depth + 2, bounds.left, bounds.top,
                            bounds.right, bounds.bottom, FLAG_IMAGE, ""));
                }
            }
        }
        if (view instanceof ViewGroup && (parts == null || parts.isEmpty())) {
            ViewGroup group = (ViewGroup) view;
            int count = group.getChildCount();
            int[] order = drawingOrder(group, count);
            // Descendants of a translucent or transformed layer cannot hide earlier siblings.
            Region layer = canCover(view) ? covered : new Region(covered);
            for (int i = count - 1; i >= 0 && budget[0] > 0; i--) {
                int index = order == null ? i : order[i];
                collect(group.getChildAt(index), path + "." + index, depth + 1, out, budget, layer,
                        anchor, composeImages, drawnImages, pages);
            }
        }
        if (!visible) return;
        if (canCover(view) && view.isOpaque()) covered.op(boundsOnScreen, Region.Op.UNION);
        if (budget[0] <= 0 || semantic || (out.size() != start && !CaptureRules.isDanmaku(view))) return;
        if (parts == null) parts = drawnParts(view);
        for (int i = 0; i < parts.size() && budget[0] > 0; i++) {
            DrawnContent.Part part = parts.get(i);
            String key = path + ".d" + i;
            Rect r = part.bounds;
            boolean image = part.text == null;
            if (image) drawnImages.put(key, part);
            out.add(new Node(key, image ? "DrawnImage" : "DrawnText", depth + 1,
                    r.left, r.top, r.right, r.bottom, image ? FLAG_IMAGE : FLAG_TEXT, image ? "" : part.text));
            budget[0]--;
        }
    }

    static List<DrawnContent.Part> drawnParts(View view) {
        if (!CaptureRules.mayDraw(view) || !DrawnContent.supports(view)) return java.util.Collections.emptyList();
        Region area = visibleArea(view);
        return area == null ? java.util.Collections.emptyList() : DrawnContent.read(view, area);
    }

    static DrawnContent.Part drawnHit(View view, PointF point, Region area) {
        if (!CaptureRules.mayDraw(view) || !DrawnContent.supports(view)) return null;
        List<DrawnContent.Part> parts = DrawnContent.read(view, area);
        for (int i = parts.size() - 1; i >= 0; i--) {
            DrawnContent.Part part = parts.get(i);
            if (part.bounds.contains((int) point.x, (int) point.y)) return part;
        }
        return null;
    }

    private static boolean isGeckoView(View view) {
        for (Class<?> type = view.getClass(); type != View.class; type = type.getSuperclass()) {
            if (type.getName().equals("org.mozilla.geckoview.GeckoView")) return true;
        }
        return false;
    }

    private static CompletableFuture<List<Node>> captureGecko(View view, String path, int depth, Region area) {
        Rect r = area.getBounds();
        Node viewport = new Node(path, "GeckoViewport", depth, r.left, r.top, r.right, r.bottom, FLAG_VIEWPORT, "");
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                AccessibilityNodeInfo root = view.createAccessibilityNodeInfo();
                if (root != null) {
                    if (sensitive(root)) return CompletableFuture.completedFuture(java.util.Collections.emptyList());
                    if (root.getChildCount() > 0) {
                        root.setQueryFromAppProcessEnabled(view, true);
                        WebImage.Page page = WebImage.Page.snapshot(view);
                        // Query the virtual tree off the UI thread, within the shortcut's layout deadline.
                        return CompletableFuture.supplyAsync(() -> {
                            List<Node> nodes = new ArrayList<>();
                            try {
                                boolean restricted = collectGecko(root, path + ".gecko", depth, area, page, nodes, new int[]{MAX_NODES},
                                        android.os.SystemClock.uptimeMillis() + 450);
                                if (!restricted && nodes.isEmpty()) nodes.add(viewport);
                            } catch (RuntimeException | LinkageError unavailable) {
                                // Keep completed nodes, but don't OCR a partially validated page.
                            }
                            return nodes;
                        }, WORKER);
                    }
                }
            } catch (RuntimeException | LinkageError unavailable) {
                // A detached provider must not discard the browser toolbar.
            }
        }
        return CompletableFuture.completedFuture(java.util.Collections.singletonList(viewport));
    }

    private static boolean sensitive(AccessibilityNodeInfo node) {
        return node.isPassword() || node.isEditable() || node.isAccessibilityDataSensitive();
    }

    // Do not fall back to pixels for a page with protected fields.
    private static boolean collectGecko(AccessibilityNodeInfo parent, String path, int depth, Region area, WebImage.Page page,
                                     List<Node> out, int[] budget, long deadline) {
        if (depth >= MAX_DEPTH) return false;
        boolean restricted = false;
        for (int i = 0; i < parent.getChildCount(); i++) {
            if (budget[0]-- <= 0 || android.os.SystemClock.uptimeMillis() >= deadline) break;
            AccessibilityNodeInfo child = parent.getChild(i, 0);
            if (child == null) continue;
            if (sensitive(child)) {
                restricted = true;
                continue;
            }
            Rect rect = new Rect();
            child.getBoundsInScreen(rect);
            // Don't spend the snapshot budget on earlier, scrolled-away sections of a long document.
            if (!rect.isEmpty() && area.quickReject(rect)) continue;
            String key = path + "." + i;
            String type = String.valueOf(child.getClassName());
            boolean image = "android.widget.Image".equals(type)
                    || "android.widget.ImageView".equals(type) || "android.widget.ImageButton".equals(type);
            // Gecko may expose the image's alt label as a text child, not just as its description.
            if (!image && child.getChildCount() > 0) {
                int before = out.size();
                boolean hidden = collectGecko(child, key, depth + 1, area, page, out, budget, deadline);
                restricted |= hidden;
                if (hidden || out.size() != before || budget[0] <= 0 || android.os.SystemClock.uptimeMillis() >= deadline) continue;
            }
            if (!child.isVisibleToUser() || child.isShowingHintText() || "android.webkit.WebView".equals(type)) continue;
            Rect r = clipped(area, rect);
            if (r == null) continue;
            CharSequence value = child.getText();
            if (value == null || value.length() == 0) value = child.getContentDescription();
            String text = value == null ? "" : value.toString().trim();
            if (!image && text.isEmpty()) continue;
            Node node = new Node(key, image ? "HtmlImage" : "HtmlText", depth + 1, r.left, r.top, r.right, r.bottom,
                    image ? FLAG_IMAGE : FLAG_TEXT, image ? "" : text);
            if (image && page != null) {
                String id = child.getViewIdResourceName();
                if (!text.isEmpty() || (id != null && !id.isEmpty())) node.webImage = new WebImage(page, id, text, rect.width());
            }
            out.add(node);
        }
        return restricted;
    }

    // Text ranges avoid duplicating a paragraph's content at every ancestor. Keep image URLs local to this snapshot.
    private static final String HTML_NODES = "(function(){"
            + "const v=window.visualViewport,x=v?v.offsetLeft:0,y=v?v.offsetTop:0,"
            + "w=v?v.width:innerWidth,h=v?v.height:innerHeight,out=[w];"
            + "if(!document.body||!w||!h)return out;"
            + Bridge.WEB_IMAGE_SOURCE
            + "const walk=document.createTreeWalker(document.body,5),range=document.createRange();"
            + "let n,count=0,chars=0,urls=0;while((n=walk.nextNode())&&++count<=4096){"
            + "const img=n.nodeType===1,el=img?n:n.parentElement;"
            + "if(!el||el.tagName==='IMG'&&(!el.complete||!el.naturalWidth))continue;"
            + "const value=img?'':n.data.trim();if(!img&&(!value||chars>=60000))continue;"
            + "if(!img)range.selectNodeContents(n);"
            + "const r=(img?n:range).getBoundingClientRect(),l=Math.max(x,r.left),t=Math.max(y,r.top),"
            + "b=Math.min(y+h,r.bottom),a=Math.min(x+w,r.right);if(a<=l||b<=t)continue;"
            + "const src=img?imageSource(el):'';if(img&&!src)continue;"
            + "if(el.isContentEditable||el.closest('input,textarea,select,script,style,noscript,[hidden]'))continue;"
            + "let box=el;while(box&&getComputedStyle(box).display==='contents')box=box.parentElement;"
            + "if(!box||box.checkVisibility&&!box.checkVisibility({checkOpacity:true,checkVisibilityCSS:true}))continue;"
            + "const style=getComputedStyle(el);if(style.visibility!=='visible'||style.opacity==='0'||"
            + "(!img&&(style.webkitTextSecurity!=='none'&&style.webkitTextSecurity||style.color==='rgba(0, 0, 0, 0)')))continue;"
            + "const hit=(u,v)=>{const top=document.elementFromPoint(l+(a-l)*u,t+(b-t)*v);"
            + "return top===el||el.contains(top)||(box!==el||style.pointerEvents==='none')&&top&&top.contains(el);};"
            + "if(!hit(.5,.5)&&!hit(.2,.2)&&!hit(.8,.8)&&!hit(.2,.8)&&!hit(.8,.2))continue;"
            + "const text=value.slice(0,60000-chars);chars+=text.length;"
            + "const row=[l-x,t-y,a-x,b-y,text];"
            + "if((src.startsWith('https://')||src.startsWith('http://'))&&src.length<=8192&&urls+src.length<=60000){row.push(src);urls+=src.length;}"
            + "out.push(row);}return out;})()";

    private static CompletableFuture<List<Node>> captureHtml(View web, String path, int depth, Region area) {
        CompletableFuture<List<Node>> page = new CompletableFuture<>();
        Rect frame = screenBoundsOf(web);
        try {
            WebImage.Page host = WebImage.Page.snapshot(web);
            Bridge.evaluateWeb(web, HTML_NODES, value -> WORKER.execute(() -> {
                if (page.isDone()) return;
                List<Node> nodes = new ArrayList<>();
                try {
                    if (value == null || value.equals("null")) return;
                    JSONArray rows = new JSONArray(value);
                    double scale = frame.width() / rows.getDouble(0);
                    if (!Double.isFinite(scale) || scale <= 0) return;
                    for (int i = 1; i < rows.length() && i <= MAX_NODES; i++) {
                        JSONArray row = rows.getJSONArray(i);
                        Rect bounds = clipped(area, new Rect(
                                frame.left + (int) Math.round(row.getDouble(0) * scale),
                                frame.top + (int) Math.round(row.getDouble(1) * scale),
                                frame.left + (int) Math.round(row.getDouble(2) * scale),
                                frame.top + (int) Math.round(row.getDouble(3) * scale)));
                        if (bounds == null) continue;
                        String text = row.getString(4);
                        boolean image = text.isEmpty();
                        Node node = new Node(path + ".html" + i, image ? "HtmlImage" : "HtmlText", depth + 1,
                                bounds.left, bounds.top, bounds.right, bounds.bottom, image ? FLAG_IMAGE : FLAG_TEXT, text);
                        if (image && host != null && row.length() > 5) {
                            WebImage source = new WebImage(host, row.getString(5));
                            if (source.direct != null) node.webImage = source;
                        }
                        nodes.add(node);
                    }
                } catch (org.json.JSONException ignored) {
                } finally {
                    page.complete(nodes);
                }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            page.complete(java.util.Collections.emptyList());
        }
        return page;
    }

    private static boolean isDrawn(View view) {
        return view.isShown() && view.getWindowVisibility() == View.VISIBLE
                && view.getWidth() > 0 && view.getHeight() > 0 && view.getAlpha() > 0f;
    }

    private static Rect visibleScreenRect(View view) {
        Rect rect = new Rect();
        if (!view.getGlobalVisibleRect(rect)) return null;
        int[] origin = new int[2];
        view.getRootView().getLocationOnScreen(origin);
        rect.offset(origin[0], origin[1]);
        Rect clip = view.getClipBounds();
        if (clip != null) {
            view.getLocationOnScreen(origin);
            clip.offset(origin[0], origin[1]);
            if (!rect.intersect(clip)) return null;
        }
        return rect;
    }

    // Some pagers only initialize their custom order during drawing. Never mix a
    // partial order with child indices if the callback fails during capture.
    static int[] drawingOrder(ViewGroup parent, int count) {
        if (count < 2) return null;
        int[] order = new int[count];
        int filled = 0;
        try {
            boolean[] seen = new boolean[count];
            for (; filled < count; filled++) {
                int index = Build.VERSION.SDK_INT >= 29 ? parent.getChildDrawingOrder(filled) : filled;
                if (index < 0 || index >= count || seen[index]) break;
                seen[index] = true;
                order[filled] = index;
            }
        } catch (RuntimeException unavailable) {
            // Use the complete natural order below.
        }
        if (filled != count) for (int i = 0; i < count; i++) order[i] = i;
        // Android stably sorts the drawing order by elevation; paths still use child indices.
        for (int i = 1; i < count; i++) {
            int index = order[i], j = i;
            float z = parent.getChildAt(index).getZ();
            while (j > 0 && parent.getChildAt(order[j - 1]).getZ() > z) {
                order[j] = order[j - 1];
                j--;
            }
            order[j] = index;
        }
        return order;
    }

    private static boolean canCover(View view) {
        return view.getAlpha() >= 1f && !view.getClipToOutline() && view.getRotation() == 0f
                && view.getRotationX() == 0f && view.getRotationY() == 0f && view.getClipBounds() == null;
    }

    // Only opaque siblings drawn above this branch can safely remove pixels.
    static Region visibleArea(View view) {
        if (!isDrawn(view)) return null;
        Rect rect = visibleScreenRect(view);
        if (rect == null) return null;
        Region area = new Region(rect);
        for (View child = view; child != null;) {
            if (child.getAlpha() <= 0f) return null;
            if (child != view && child.getClipBounds() != null) {
                Rect clip = visibleScreenRect(child);
                if (clip == null || !area.op(clip, Region.Op.INTERSECT)) return null;
            }
            if (!(child.getParent() instanceof ViewGroup)) break;
            ViewGroup parent = (ViewGroup) child.getParent();
            int count = parent.getChildCount();
            int[] order = drawingOrder(parent, count);
            boolean later = false;
            for (int i = 0; i < count; i++) {
                View sibling = parent.getChildAt(order == null ? i : order[i]);
                if (sibling == null) continue;
                if (sibling == child) { later = true; continue; }
                if (!later || sibling.getVisibility() != View.VISIBLE || !canCover(sibling) || !sibling.isOpaque()) continue;
                Rect cover = visibleScreenRect(sibling);
                if (cover != null && !area.op(cover, Region.Op.DIFFERENCE)) return null;
            }
            child = parent;
        }
        return area;
    }

    private static Rect clipped(Region host, Rect bounds) {
        if (host == null) return null;
        if (host.quickContains(bounds)) return bounds;
        Region part = new Region(host);
        return part.op(bounds, Region.Op.INTERSECT) ? part.getBounds() : null;
    }

    private static Node captureNode(View view, String path, int depth, Bundle stock, Rect screenBounds) {
        // Only the selected container may contribute an explicit AES result.
        int stockType = stock == null ? 0 : stock.getInt("catchType", 0);
        boolean hasSource = PickedMedia.imageUri(stock) != null
                || (stock != null && stock.getParcelable("viewBitmap", Bitmap.class) != null);
        if (stockType != 2 && !hasSource) {
            if (view instanceof ViewGroup && stockText(stock).isEmpty()) return null;
            if (view instanceof TextView && ((TextView) view).length() == 0) return null;
        }
        if (screenBounds == null || !isDrawn(view)) return null;
        View root = view.getRootView();
        boolean windowSized = screenBounds.width() >= root.getWidth() * 0.95f
                && screenBounds.height() >= root.getHeight() * 0.95f;
        if (windowSized && !(view instanceof TextView)) {
            CharSequence description = view.getContentDescription();
            boolean playbackButton = description != null && (description.toString().contains("暂停视频")
                    || description.toString().contains("播放视频"));
            // Full-window gesture layers can expose a button label without drawing any content.
            if (playbackButton && PickedMedia.videoUri(view) == null) return null;
        }
        android.graphics.drawable.Drawable drawable = view instanceof ImageView ? ((ImageView) view).getDrawable() : null;
        boolean hasDrawable = drawable != null && drawable.getAlpha() > 0
                && !(drawable instanceof android.graphics.drawable.ColorDrawable);
        boolean image = hasDrawable || hasSource
                || (stockType == 2 && PickedMedia.videoUri(view) != null);
        // A window-sized container's AES text belongs to its children, not the whole window.
        if (windowSized && !image && !(view instanceof TextView)
                && (view instanceof ViewGroup || stockText(stock).isEmpty())) return null;
        String text = "";
        if (!image) {
            text = textOf(view);
            if (text == null) return null;
            if (text.isEmpty() && !(view instanceof TextView)) {
                text = stockText(stock);
            }
        }
        if (!image && text.isEmpty()) return null;
        int flags = image ? FLAG_IMAGE : FLAG_TEXT;
        if (image && PickedMedia.hasLayoutAnimation(view, drawable)) flags |= FLAG_ANIMATED;
        return new Node(path, view.getClass().getName(), depth, screenBounds.left, screenBounds.top,
                screenBounds.right, screenBounds.bottom, flags, text);
    }

    // Use the whole control, including transparent margins around the drawn content.
    static Rect screenBoundsOf(View view) {
        int[] position = new int[2];
        view.getLocationOnScreen(position);
        return new Rect(position[0], position[1], position[0] + view.getWidth(), position[1] + view.getHeight());
    }

    private static String stockText(Bundle stock) {
        if (stock == null || stock.getInt("catchType", 0) == 2) return "";
        CharSequence text = stock.getCharSequence("viewContent");
        return text == null || text.toString().trim().isEmpty() ? "" : text.toString();
    }

    private void sendLayout(Context context, String pick, List<Node> nodes, Matrix transform) {
        StringBuilder out = new StringBuilder(4096);
        Rect screen = new Rect();
        RectF mapped = new RectF();
        for (Node node : nodes) {
            screen.set(node.left, node.top, node.right, node.bottom);
            if (transform != null) {
                mapped.set(screen);
                transform.mapRect(mapped);
                mapped.round(screen);
            }
            out.append(node.path).append(FIELD).append(node.depth).append(FIELD)
                    .append(node.type).append(FIELD)
                    .append(screen.left).append(',').append(screen.top).append(',')
                    .append(screen.right).append(',').append(screen.bottom).append(FIELD)
                    .append(node.flags).append(FIELD)
                    .append(node.text.replace(FIELD, ' ').replace(LINE, ' '))
                    .append(LINE);
        }
        if (out.length() > MAX_CHARS) {
            Log.w(TAG, pick + " layout too large, truncated");
            out.setLength(MAX_CHARS);
        }
        Intent intent = new Intent(ACTION_LAYOUT).setPackage(PORTAL)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(PICK_KEY, pick)
                .putExtra("package", context.getPackageName())
                .putExtra("layout", out.toString());
        if (!pick.equals(lastPick)) return;
        lastLayout = intent;
        context.sendBroadcast(intent);
        Log.i(TAG, pick + " layout nodes=" + nodes.size() + " chars=" + out.length());
    }

    private static Bundle fetchStock(Object interceptor, View view, int catchType) {
        if (interceptor == null) return null;
        try {
            Object fetcher = null;
            // AES 5.2.1 moves this field to u; use its stable framework interface.
            for (java.lang.reflect.Field field : interceptor.getClass().getFields()) {
                if ("miui.contentcatcher.IViewContentFetcher".equals(field.getType().getName())) {
                    fetcher = field.get(interceptor);
                    break;
                }
            }
            if (fetcher == null) return null;
            // 和宿主长按抓取一样，第三位固定传 true 才会返回图片内容与原图地址。
            return (Bundle) fetcher.getClass().getMethod("fetchViewContent", View.class, int.class, boolean.class)
                    .invoke(fetcher, view, catchType, true);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "stock view fetch failed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static String textOf(View view) {
        if (view instanceof TextView) {
            if (((TextView) view).getTransformationMethod() instanceof android.text.method.PasswordTransformationMethod) return null;
            if ((((TextView) view).getCurrentTextColor() >>> 24) == 0) return "";
            CharSequence value = ((TextView) view).getText();
            return value == null || value.toString().trim().isEmpty() ? "" : value.toString();
        }
        if (view instanceof ViewGroup) return "";
        try {
            AccessibilityNodeInfo info = view.createAccessibilityNodeInfo();
            if (info != null) {
                try {
                    if (info.isPassword()) return null;
                    CharSequence value = info.getText();
                    if (value != null && !value.toString().trim().isEmpty()) return value.toString();
                } finally {
                    info.recycle();
                }
            }
        } catch (Throwable ignored) {
            // 读不到文字就当没有。
        }
        return "";
    }

    private static View resolveComposeImage(View root, String path, Bridge.ComposeImage snapshot) {
        View host = resolve(root, path.substring(0, path.length() - snapshot.key.length() - 1));
        if (host == null || !host.isShown()) return null;
        for (Bridge.ComposeImage current : Bridge.selectedComposeImages(host)) {
            if (snapshot.sameImage(current)) return host;
        }
        return null;
    }

    private static View resolve(View root, String path) {
        if (root == null || path == null) return null;
        View current = root;
        if (!path.equals("0") && !path.startsWith("0.")) return null;
        if (path.equals("0")) return current;
        for (String part : path.substring(2).split("\\.")) {
            if (part.isEmpty()) continue;
            int index;
            try {
                index = Integer.parseInt(part);
            } catch (NumberFormatException error) {
                return null;
            }
            if (!(current instanceof ViewGroup)) return null;
            ViewGroup group = (ViewGroup) current;
            if (index < 0 || index >= group.getChildCount()) return null;
            current = group.getChildAt(index);
            if (current == null) return null;
        }
        return current;
    }

    /** 设置页「附加模块 → 捕获布局」开关（默认开启）。 */
    private static boolean enabled(Context context) {
        try {
            String value = android.provider.Settings.Global.getString(
                    context.getContentResolver(), "taplus_enh_layout_capture");
            return !"false".equals(value);
        } catch (Throwable ignored) {
            return true;
        }
    }
}
