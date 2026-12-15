package com.taplus.inject;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * 长按唤醒传送门时把当前窗口的控件树抓下来：
 * 将节点和屏幕坐标交给传送门；绘制和选中交互由传送门处理。
 */
final class LayoutCapture {
    private static final String TAG = "TaplusPickedMedia";
    private static final String PORTAL = "com.miui.contentextension";
    private static final String ACTION_LAYOUT = "com.taplus.enhance.LAYOUT_CAPTURED";
    private static final String ACTION_NODE_REQUEST = "com.taplus.enhance.LAYOUT_NODE";
    private static final String ACTION_BALL = "com.taplus.enhance.BALL_TOUCH";
    private static final String ACTION_SHORTCUT = "com.taplus.enhance.LAYOUT_SHORTCUT";
    private static final String PORTAL_PERMISSION = "com.miui.contentextension.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION";
    private static final String PICK_KEY = "taplus_media_pick";
    private static final int MAX_NODES = 100000;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_STOCK_FETCHES = 600;
    private static final java.util.concurrent.ExecutorService WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final int MAX_CHARS = 160000;
    private static final char FIELD = '\u0001';
    private static final char LINE = '\n';
    private static final int FLAG_TEXT = 1;
    private static final int FLAG_IMAGE = 2;
    private static final int FLAG_ANIMATED = 4;

    private static WeakReference<View> lastRoot;
    private static WeakReference<View> lastAnchor;
    private static Uri lastAnchorImage;
    private static WeakReference<Object> lastInterceptor;
    private static String lastPick;
    private static WeakReference<Activity> lastActivity;
    private static android.content.BroadcastReceiver receiver;
    private static boolean attached;
    private static final java.util.WeakHashMap<Activity, WeakReference<Object>> interceptors = new java.util.WeakHashMap<>();

    private LayoutCapture() {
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
                    if (pick == null || !pick.equals(lastPick) || path == null || request == null
                            || !request.matches("layout:[0-9a-f-]{36}")) return;
                    View node = resolve(lastRoot == null ? null : lastRoot.get(), path);
                    if (node != null && node.isShown()) {
                        Uri image = lastAnchor != null && lastAnchor.get() == node ? lastAnchorImage : null;
                        Bundle stock = fetchStock(lastInterceptor == null ? null : lastInterceptor.get(), node, 2);
                        // 只要还能取到原图来源就交给捕获流程，不再要求宿主把它判成图片。
                        if (image == null && stock != null) image = PickedMedia.parseUri(stock.getString("imgUrl"));
                        Bitmap bitmap = stock == null ? null : stock.getParcelable("viewBitmap", Bitmap.class);
                        Log.i(TAG, "layout node request path=" + path + " view=" + node.getClass().getName()
                                + " stock=" + (stock == null ? "null" : "type=" + stock.getInt("catchType", 0)
                                + " imgUrl=" + (stock.getString("imgUrl") == null ? "null" : stock.getString("imgUrl")))
                                + " bitmap=" + (bitmap == null ? "null" : bitmap.getWidth() + "x" + bitmap.getHeight())
                                + " resolvedImage=" + image);
                        if (image == null && stock == null
                                && !(node instanceof ImageView && ((ImageView) node).getDrawable() != null)) return;
                        PickedMedia.fromLayoutResult(app, activity(), node, request, stock, image, bitmap);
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
                        else captureShortcut(app, intent);
                    } catch (Throwable error) {
                        Log.w(TAG, "capture request failed", error);
                    }
                }
            };
            android.content.IntentFilter shortcutFilter = new android.content.IntentFilter(ACTION_SHORTCUT);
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

    private static synchronized void captureShortcut(Context context, Intent intent) {
        String pick = intent.getStringExtra(PICK_KEY);
        String target = intent.getStringExtra("activity");
        long age = android.os.SystemClock.uptimeMillis() - intent.getLongExtra("at", 0);
        Log.i(TAG, "layout request target=" + target + " age=" + age + " ball="
                + intent.getBooleanExtra("taplus_enh_intent_ball", false));
        if (pick == null || target == null || age < 0 || age > 1000 || !enabled(context)) return;
        Activity matched = find(target);
        if (matched == null) return;
        if (!matched.hasWindowFocus() && !intent.getBooleanExtra("taplus_enh_intent_ball", false)) return;
        android.view.Window window = matched.getWindow();
        if (window == null || (window.getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0) return;
        publish(context, matched, window.peekDecorView(), pick, null, null, interceptorOf(matched));
    }

    /** 旧版框架会主动创建客户端，沿用进程接收器，落点校验和长按入口与新框架共用。 */
    private static void captureBall(Intent intent) {
        String target = intent.getStringExtra("activity");
        if (target == null) return;
        Object interceptor;
        synchronized (LayoutCapture.class) {
            Activity activity = find(target);
            if (activity == null) return;
            interceptor = interceptorOf(activity);
        }
        new BallTouch().accept(() -> interceptor, intent);
    }

    /**
     * AES reports a short activity name while MIUI may append an instance suffix such as -New1.
     * Exact match first, then a prefix match, and finally the only live Activity.
     */
    private static Activity find(String target) {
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

    private static Object interceptorOf(Activity activity) {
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
        int flags;
        String text;
        /** 只用来在后台补读文字，不参与传值。 */
        final WeakReference<View> source;

        Node(String path, String type, int depth, int left, int top, int right, int bottom,
             int flags, String text, WeakReference<View> source) {
            this.path = path;
            this.type = type;
            this.depth = depth;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.flags = flags;
            this.text = text;
            this.source = source;
        }
    }

    /** 抓树并发给传送门。 */
    static void publish(Context context, Activity activity, View anchor, String pick, Bundle result, Uri image, Object interceptor) {
        if (context == null || anchor == null || pick == null) return;
        if (!enabled(context)) {
            Log.i(TAG, pick + " layout capture disabled by settings");
            return;
        }
        try {
            View root = anchor.getRootView();
            if (root == null) return;
            List<Node> nodes = new ArrayList<>();
            String path = pathTo(root, anchor);
            // Preserve the actual long-press hit even when it is beyond the walk budget.
            if (path != null) {
                Node selected = captureNode(anchor, path, (int) path.chars().filter(c -> c == '.').count(), result, null);
                if (selected != null) nodes.add(selected);
            }
            collect(root, "0", 0, nodes, new int[] {MAX_NODES}, anchor, interceptor);
            if (nodes.isEmpty()) return;
            // The selected node's parent chain must remain navigable even if the walk hit its limit.
            if (path != null) {
                for (int end = path.lastIndexOf('.'); end >= 0; end = path.lastIndexOf('.', end - 1)) {
                    String parentPath = path.substring(0, end);
                    if (nodes.stream().noneMatch(node -> node.path.equals(parentPath))) {
                        View parent = resolve(root, parentPath);
                        if (parent != null) {
                            Node node = captureNode(parent, parentPath,
                                    (int) parentPath.chars().filter(c -> c == '.').count(), null, null);
                            if (node != null) nodes.add(1, node);
                        }
                    }
                }
            }
            lastRoot = new WeakReference<>(root);
            lastAnchor = new WeakReference<>(anchor);
            lastAnchorImage = image;
            lastInterceptor = new WeakReference<>(interceptor);
            lastPick = pick;
            lastActivity = new WeakReference<>(activity);
            // 文字补读要走宿主的 binder，放到后台线程，主线程只做一次轻量遍历。
            final List<Node> captured = nodes;
            final Context app = context;
            WORKER.execute(() -> refine(app, pick, captured, interceptor));
        } catch (Throwable error) {
            Log.w(TAG, "layout capture failed: " + error.getClass().getSimpleName());
        }
    }

    /** 控件树先全部收集，再逐个补文字，尽量让每个能抓的控件都有内容。 */
    private static void refine(Context context, String pick, List<Node> nodes, Object interceptor) {
        int fetched = 0;
        for (Node node : nodes) {
            if (node.flags != 0) continue;
            View view = node.source == null ? null : node.source.get();
            if (view == null) continue;
            String text = textOf(view);
            if (text == null) continue; // 密码控件
            if (text.isEmpty() && !(view instanceof TextView) && !(view instanceof ViewGroup)
                    && fetched < MAX_STOCK_FETCHES) {
                fetched++;
                text = stockText(fetchStock(interceptor, view, 1));
            }
            if (!text.isEmpty()) {
                node.text = text;
                node.flags = FLAG_TEXT;
            }
        }
        sendLayout(context, pick, nodes);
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
                                int[] budget, View anchor, Object interceptor) {
        if (view == null || budget[0] <= 0 || depth > MAX_DEPTH) return;
        budget[0]--;
        if (view.getVisibility() != View.VISIBLE || view.getWidth() <= 0 || view.getHeight() <= 0) return;
        if (!view.isShown()) return;
        if (view != anchor) {
            Node node = captureNode(view, path, depth, null, interceptor);
            if (node != null) out.add(node);
        }
        if (!(view instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) view;
        for (int index = 0; index < group.getChildCount() && budget[0] > 0; index++) {
            collect(group.getChildAt(index), path + "." + index, depth + 1, out, budget, anchor, interceptor);
        }
    }

    private static final android.graphics.Rect visibleRect = new android.graphics.Rect();

    /** 只剔除确定没画出来的控件：未显示、全透明、或被完全裁掉。 */
    private static boolean isDrawn(View view) {
        if (!view.isShown() || view.getWidth() <= 1 || view.getHeight() <= 1) return false;
        for (View parent = view; parent != null;
                parent = parent.getParent() instanceof View ? (View) parent.getParent() : null) {
            if (parent.getAlpha() <= 0.01f) return false;
        }
        return view.getGlobalVisibleRect(visibleRect)
                && visibleRect.width() > 1 && visibleRect.height() > 1;
    }

    private static Node captureNode(View view, String path, int depth, Bundle stock, Object interceptor) {
        if (!isDrawn(view)) return null;
        android.graphics.Rect screenBounds = visibleRect;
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
        int stockType = stock == null ? 0 : stock.getInt("catchType", 0);
        boolean image = hasDrawable || (stockType == 2 && (PickedMedia.parseUri(stock.getString("imgUrl")) != null
                || PickedMedia.videoUri(view) != null));
        if (windowSized && !image && !(view instanceof TextView)) return null;
        String text = "";
        if (!image) {
            text = textOf(view);
            if (text == null) text = ""; // Password field: keep geometry only.
            else if (text.isEmpty() && !(view instanceof TextView) && !(view instanceof ViewGroup)) {
                text = stockText(stock);
            }
        }
        Rect bounds = screenBoundsOf(view);
        if (bounds.isEmpty()) return null;
        int flags = image ? FLAG_IMAGE : text.isEmpty() ? 0 : FLAG_TEXT;
        if (image && PickedMedia.hasLayoutAnimation(view, drawable)) flags |= FLAG_ANIMATED;
        return new Node(path, view.getClass().getName(), depth, bounds.left, bounds.top,
                bounds.right, bounds.bottom, flags, text, new WeakReference<>(view));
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

    private static void sendLayout(Context context, String pick, List<Node> nodes) {
        StringBuilder out = new StringBuilder(4096);
        for (Node node : nodes) {
            if (node.flags == 0) continue;
            out.append(node.path).append(FIELD).append(node.depth).append(FIELD)
                    .append(node.type).append(FIELD)
                    .append(node.left).append(',').append(node.top).append(',')
                    .append(node.right).append(',').append(node.bottom).append(FIELD)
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
        context.sendBroadcast(intent);
        Log.i(TAG, pick + " layout nodes=" + nodes.size() + " chars=" + out.length());
    }

    /** 抓帧需要窗口：记录最近一次被选中的应用 Activity。 */
    static Activity activity() {
        return lastActivity == null ? null : lastActivity.get();
    }

    private static Bundle fetchStock(Object interceptor, View view, int catchType) {
        if (interceptor == null) return null;
        try {
            Class<?> type = interceptor.getClass();
            Class<?> slot = type.getField("q").getType();
            boolean aurora = slot == java.util.LinkedList.class;
            boolean rodin = slot == View.class;
            Object fetcher = type.getField(slot == boolean.class ? "v" : aurora ? "t" : rodin ? "s" : "r").get(interceptor);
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
