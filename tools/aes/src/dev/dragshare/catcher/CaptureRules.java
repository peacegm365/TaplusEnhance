package dev.dragshare.catcher;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.accessibility.AccessibilityNodeProvider;
import java.util.WeakHashMap;

/** Class traits are stable; a Flutter provider can appear after a view is attached. */
public final class CaptureRules {
    private CaptureRules() {}

    private static final WeakHashMap<Class<?>, Boolean> composeHosts = new WeakHashMap<>();

    public static boolean isComposeHost(View view) {
        if (!(view instanceof ViewGroup)) return false;
        Class<?> type = view.getClass();
        if (type.getClassLoader() == View.class.getClassLoader()) return false;
        Boolean cached = composeHosts.get(type);
        if (cached != null) return cached;
        boolean host = type.getName().contains("AndroidComposeView")
                || (view instanceof ViewTreeObserver.OnGlobalLayoutListener
                && view instanceof ViewTreeObserver.OnScrollChangedListener
                && view instanceof ViewTreeObserver.OnTouchModeChangeListener);
        if (!host) {
            for (Class<?> c = type; c != null && c.getClassLoader() != View.class.getClassLoader(); c = c.getSuperclass()) {
                try {
                    c.getDeclaredMethod("getSemanticsOwner");
                    host = true;
                    break;
                } catch (NoSuchMethodException ignored) {
                } catch (RuntimeException | LinkageError unavailable) {
                    break;
                }
            }
        }
        composeHosts.put(type, host);
        return host;
    }

    // FlutterView may be renamed by R8. Its virtual node provider still belongs to the engine.
    public static AccessibilityNodeProvider flutterProvider(View view) {
        if (!(view instanceof android.widget.FrameLayout)) return null;
        try {
            AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
            if (provider != null && provider.getClass().getName().startsWith("io.flutter.view.")) return provider;
        } catch (RuntimeException | LinkageError ignored) { }
        return null;
    }

    public static final String COMPOSE_DANMAKU = "com.bytedance.common.ultra.danmaku.ddanmaku.DDanmakuComposeView";

    public static boolean isDanmaku(View view) {
        switch (view.getClass().getName()) {
            case COMPOSE_DANMAKU:
            case "com.bytedance.common.ultra.danmaku.view.DanmakuView":
            case "com.bytedance.common.ultra.danmaku.view.DanmakuFunctorView":
            case "com.bytedance.common.ultra.danmaku.view.DanmakuAsyncRenderParent":
                return true;
            default: return false;
        }
    }

    public static boolean mayDraw(View view) {
        if (isDanmaku(view)) return true;
        return view.getClass().getClassLoader() != View.class.getClassLoader()
                && (!view.willNotDraw() || (view instanceof ViewGroup && ((ViewGroup) view).getChildCount() == 0))
                && !(view instanceof android.widget.TextView) && !(view instanceof android.widget.ImageView)
                && !(view instanceof android.webkit.WebView) && !(view instanceof android.view.SurfaceView)
                && !(view instanceof android.view.TextureView);
    }
}
