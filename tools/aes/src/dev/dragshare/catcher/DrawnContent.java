package dev.dragshare.catcher;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Record the host's own commands without replaying native children. */
public final class DrawnContent extends Canvas {
    public static final class Part {
        public final Rect bounds;
        public final String text;
        private final WeakReference<Object> source;
        private final int generation;
        private final RectF imageRect;
        private WeakReference<View> host;
        private int index, rowKey;

        public int index() { return index; }

        // A frame can replace the bitmap, but not the host, row or drawing slot.
        public Part frameIn(List<Part> parts) {
            if (host == null || index >= parts.size()) return null;
            Part current = parts.get(index);
            return current.host != null && host.get() != null && host.get() == current.host.get()
                    && rowKey == current.rowKey && bounds.equals(current.bounds)
                    && Objects.equals(imageRect, current.imageRect) ? current : null;
        }

        private Part(Rect bounds, String text, Object image, RectF imageRect) {
            this.bounds = bounds;
            this.text = text;
            this.source = image == null ? null : new WeakReference<>(image);
            this.generation = image instanceof Bitmap ? ((Bitmap) image).getGenerationId() : 0;
            this.imageRect = imageRect;
        }

        public boolean sameImage(Part other) {
            return source != null && other.source != null && bounds.equals(other.bounds)
                    && Objects.equals(imageRect, other.imageRect) && generation == other.generation
                    && source.get() != null && source.get() == other.source.get();
        }

        // Decoders refill mutable bitmap and shader slots even when their identity is unchanged.
        public boolean reusableSnapshot(Part current) {
            Object image = source == null ? null : source.get();
            return image instanceof Bitmap && !((Bitmap) image).isMutable() && sameImage(current);
        }

        // Match the exact Canvas input, not the first animation or file in a message row.
        public Drawable animationDrawable() {
            View view = host == null ? null : host.get();
            Object frame = source == null ? null : source.get();
            if (view == null || frame == null) return null;
            try {
                List<Drawable> animations = new ArrayList<>();
                collectAnimations(view, animations);
                Drawable selected = null;
                for (Drawable drawable : animations) {
                    if (!ownsFrame(drawable, frame)) continue;
                    if (selected != null && selected != drawable) return null;
                    selected = drawable;
                }
                return selected;
            } catch (IllegalAccessException | RuntimeException | LinkageError unavailable) { return null; }
        }

        public static File animationFile(Drawable drawable) {
            File direct = null, finished = null;
            try {
                for (Class<?> c = drawable.getClass(); appClass(c); c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers())) continue;
                        if (field.getType() == File.class) {
                            field.setAccessible(true);
                            File file = (File) field.get(drawable);
                            if (file == null || !file.isAbsolute()) continue;
                            if (direct != null && !direct.equals(file)) return null;
                            direct = file;
                        } else if (holder(field.getType())) {
                            // A streaming decoder can retain its initial .temp path after the file moves.
                            Field path;
                            try { path = field.getType().getDeclaredField("finishedFilePath"); }
                            catch (NoSuchFieldException absent) { continue; }
                            if (path.getType() != String.class || Modifier.isStatic(path.getModifiers())) continue;
                            field.setAccessible(true);
                            Object stream = field.get(drawable);
                            if (stream == null) continue;
                            path.setAccessible(true);
                            String value = (String) path.get(stream);
                            if (value == null || !value.startsWith("/")) continue;
                            File file = new File(value);
                            if (finished != null && !finished.equals(file)) return null;
                            finished = file;
                        }
                    }
                }
                if (direct == null || direct.getName().endsWith(".temp") || !direct.isFile()) return finished;
                return finished == null || direct.equals(finished) ? direct : null;
            } catch (IllegalAccessException | RuntimeException | LinkageError unavailable) { return null; }
        }

        private static boolean appClass(Class<?> c) {
            return c != null && c.getClassLoader() != View.class.getClassLoader();
        }

        private static boolean holder(Class<?> type) {
            return !type.isPrimitive() && !type.isArray() && appClass(type)
                    && !View.class.isAssignableFrom(type) && !Drawable.class.isAssignableFrom(type);
        }

        // Inspect direct drawable fields and one receiver level, never other views or message lists.
        private static void collectAnimations(Object owner, List<Drawable> out) throws IllegalAccessException {
            for (Class<?> c = owner.getClass(); appClass(c); c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> type = f.getType();
                    boolean drawable = Drawable.class.isAssignableFrom(type);
                    if (!drawable && (!(owner instanceof View) || !holder(type))) continue;
                    f.setAccessible(true);
                    Object value = f.get(owner);
                    if (value instanceof Drawable && value instanceof Animatable) out.add((Drawable) value);
                    else if (!drawable && value != null && !(value instanceof View)) collectAnimations(value, out);
                }
            }
        }

        private static boolean ownsFrame(Object owner, Object frame) throws IllegalAccessException {
            for (Class<?> c = owner.getClass(); appClass(c); c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> type = f.getType();
                    boolean buffer = owner instanceof Drawable && holder(type);
                    if (!buffer && type != Bitmap.class && type != BitmapShader.class && type != BitmapShader[].class) continue;
                    f.setAccessible(true);
                    Object value = f.get(owner);
                    if (value == null) continue;
                    if (value == frame) return true;
                    if (value instanceof BitmapShader[]) for (BitmapShader shader : (BitmapShader[]) value) {
                        if (shader == frame) return true;
                    }
                    if (buffer && !(value instanceof Drawable) && !(value instanceof View) && ownsFrame(value, frame)) return true;
                }
            }
            return false;
        }

        public Bitmap bitmap() {
            Object image = source == null ? null : source.get();
            if (image == null) return null;
            try {
                if (image instanceof Bitmap) {
                    Bitmap b = (Bitmap) image;
                    if (b.isRecycled() || b.getGenerationId() != generation) return null;
                    if ((long) b.getWidth() * b.getHeight() > 8388608L) return null;
                    if (imageRect == null) return b.copy(Bitmap.Config.ARGB_8888, false);
                    return Bitmap.createBitmap(b, (int) imageRect.left, (int) imageRect.top,
                            (int) imageRect.width(), (int) imageRect.height());
                }
                // Rounded avatars often use a BitmapShader instead of drawBitmap.
                Bitmap b = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(b);
                canvas.scale(b.getWidth() / imageRect.width(), b.getHeight() / imageRect.height());
                canvas.translate(-imageRect.left, -imageRect.top);
                Paint paint = new Paint();
                paint.setShader((BitmapShader) image);
                canvas.drawRect(imageRect, paint);
                return b;
            } catch (RuntimeException unavailable) { return null; }
        }
    }

    // Only the clip and transform are used; no full-size screenshot is needed.
    private static final int SCALE = 8;
    private static final int MAX_PARTS = 64;
    private final List<Part> parts = new ArrayList<>();
    private final int[] origin = new int[2];
    private final Region visible;

    private DrawnContent(View view, Bitmap target, Region visible) {
        super(target);
        this.visible = visible;
        view.getLocationOnScreen(origin);
        scale(1f / SCALE, 1f / SCALE);
        clipRect(0, 0, view.getWidth(), view.getHeight());
        translate(-view.getScrollX(), -view.getScrollY());
    }

    private static final Map<Class<?>, Method> methods = new HashMap<>();
    private static final Map<Class<?>, Method> dispatchers = new HashMap<>();

    private static Method drawingMethod(Class<?> owner, String name, Map<Class<?>, Method> cache) {
        if (cache.containsKey(owner)) return cache.get(owner);
        Method draw = null;
        try {
            for (Class<?> type = owner; type != null && type.getClassLoader() != View.class.getClassLoader();
                    type = type.getSuperclass()) {
                try { draw = type.getDeclaredMethod(name, Canvas.class); }
                catch (NoSuchMethodException inherited) { continue; }
                draw.setAccessible(true);
                break;
            }
        } catch (RuntimeException | LinkageError ignored) { draw = null; }
        cache.put(owner, draw);
        return draw;
    }

    // A virtual row can draw all of its content in dispatchDraw, even when onDraw is empty.
    private static boolean virtualRow(View view) {
        return view instanceof ViewGroup && ((ViewGroup) view).getChildCount() == 0;
    }

    public static boolean supports(View view) {
        if (view == null || android.os.Looper.myLooper() != android.os.Looper.getMainLooper()
                || view.getWidth() <= 0 || view.getHeight() <= 0
                || (long) view.getWidth() * view.getHeight() > 4194304L) return false;
        ViewGroup.LayoutParams params = view.getRootView().getLayoutParams();
        if (params instanceof WindowManager.LayoutParams && (((WindowManager.LayoutParams) params).flags
                & WindowManager.LayoutParams.FLAG_SECURE) != 0) return false;
        Class<?> owner = view.getClass();
        return CaptureRules.isDanmaku(view)
                || (!view.willNotDraw() && drawingMethod(owner, "onDraw", methods) != null)
                || (virtualRow(view) && drawingMethod(owner, "dispatchDraw", dispatchers) != null);
    }

    // Async and Skity renderers do not replay their text on a software Canvas.
    // Read only the current draw list, with the highlighted item painted last.
    private static List<Part> danmaku(View view, Region visible) throws ReflectiveOperationException {
        Class<?> type = view.getClass();
        if (CaptureRules.COMPOSE_DANMAKU.equals(type.getName())) return composeDanmaku(view, visible);
        Object callback = type.getField(type.getName().endsWith(".DanmakuView") ? "a" : "b").get(view);
        if (callback == null) return Collections.emptyList();
        Object engine = callback.getClass().getField("LIZ").get(callback);
        Object player = engine.getClass().getField("LJIIJ").get(engine);
        Object renderer = player.getClass().getField("LIZLLL").get(player);
        List<?> items = (List<?>) renderer.getClass().getField("LJII").get(renderer);
        Object selected = renderer.getClass().getField("LJIIIIZZ").get(renderer);
        int[] origin = new int[2];
        view.getLocationOnScreen(origin);
        List<Part> result = new ArrayList<>();
        int count = Math.min(items.size(), MAX_PARTS);
        for (int i = 0; i <= count; i++) {
            Object item = i == count ? selected : items.get(i);
            if (item == null || (item == selected && i != count)) continue;
            Class<?> model = item.getClass();
            Object adapter = model.getField("LJJI").get(item);
            if (adapter == null) continue;
            Object value = adapter.getClass().getField("LIZIZ").get(adapter);
            if (!(value instanceof CharSequence)) continue;
            String text = value.toString();
            if (text.trim().isEmpty()) continue;
            RectF local = new RectF();
            model.getMethod("LIZJ", RectF.class, int.class).invoke(item, local, 2);
            if (local.isEmpty() || !local.intersect(0, 0, view.getWidth(), view.getHeight())) continue;
            Rect bounds = new Rect();
            local.roundOut(bounds);
            addDanmaku(result, text, bounds, origin, visible);
        }
        return result;
    }

    // Compose moves attached layers independently of the accessibility tree.
    private static List<Part> composeDanmaku(View view, Region visible) throws ReflectiveOperationException {
        Object engine = view.getClass().getField("d").get(view);
        if (engine == null) return Collections.emptyList();
        Object renderer = engine.getClass().getField("LJI").get(engine);
        if (renderer == null) return Collections.emptyList();
        List<?> layers = (List<?>) renderer.getClass().getField("LIZJ").get(renderer);
        Class<?> boxType = renderer.getClass().getClassLoader().loadClass("X.1G6g");
        int[] origin = new int[2];
        view.getLocationOnScreen(origin);
        List<Part> result = new ArrayList<>();
        for (Object layer : layers) {
            if (result.size() >= MAX_PARTS) break;
            Object entry = layer.getClass().getField("a").get(layer);
            Class<?> type = entry.getClass();
            if (type.getField("LIZLLL").getBoolean(entry) || type.getField("LJ").getFloat(entry) <= 0f) continue;
            Object item = type.getField("LIZ").get(entry);
            Class<?> model = item.getClass();
            if (model.getField("LJII").getBoolean(item)) continue;
            Object data = model.getField("LIZ").get(item);
            String text = (String) data.getClass().getField("LIZIZ").get(data);
            if (text == null || text.trim().isEmpty()) continue;
            // Use the same local hit box as DDanmakuRenderOperator.findDanmaku.
            Object box = boxType.getConstructor().newInstance();
            model.getMethod("LIZ", boxType, int.class).invoke(item, box, 0);
            Rect bounds = Bridge.toRectFromFourBox(boxType.getField("LIZ").get(box));
            if (bounds != null && !bounds.isEmpty()) addDanmaku(result, text, bounds, origin, visible);
        }
        return result;
    }

    private static void addDanmaku(List<Part> result, String text, Rect bounds, int[] origin, Region visible) {
        bounds.offset(origin[0], origin[1]);
        Region clip = new Region(visible);
        if (clip.op(bounds, Region.Op.INTERSECT)) result.add(new Part(clip.getBounds(), text, null, null));
    }

    public static List<Part> read(View view, Region visible) {
        Bitmap target = null;
        try {
            if (view.onCheckIsTextEditor())
                return Collections.emptyList();
            AccessibilityNodeInfo info = view.createAccessibilityNodeInfo();
            if (info != null) {
                try {
                    if (info.isPassword() || info.isEditable() || (Build.VERSION.SDK_INT >= 34 && info.isAccessibilityDataSensitive()))
                        return Collections.emptyList();
                } finally { info.recycle(); }
            }
            if (CaptureRules.isDanmaku(view)) {
                try {
                    return danmaku(view, visible);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                    if (view.willNotDraw() || drawingMethod(view.getClass(), "onDraw", methods) == null)
                        return Collections.emptyList();
                }
            }
            // A real clip is required for Layout.draw() to visit visible lines.
            target = Bitmap.createBitmap((view.getWidth() + SCALE - 1) / SCALE,
                    (view.getHeight() + SCALE - 1) / SCALE, Bitmap.Config.ALPHA_8);
            DrawnContent canvas = new DrawnContent(view, target, visible);
            try {
                Method draw = methods.get(view.getClass());
                if (draw != null && !view.willNotDraw()) draw.invoke(view, canvas);
                if (canvas.parts.isEmpty() && virtualRow(view)) {
                    Method dispatch = drawingMethod(view.getClass(), "dispatchDraw", dispatchers);
                    if (dispatch != null) dispatch.invoke(view, canvas);
                }
            } finally { canvas.setBitmap(null); }
            int rowKey = 1;
            for (Part part : canvas.parts) {
                rowKey = 31 * rowKey + part.bounds.hashCode();
                rowKey = 31 * rowKey + Objects.hashCode(part.text);
            }
            WeakReference<View> host = new WeakReference<>(view);
            for (int i = 0; i < canvas.parts.size(); i++) {
                Part part = canvas.parts.get(i);
                if (part.source == null) continue;
                part.host = host;
                part.index = i;
                part.rowKey = rowKey;
            }
            return canvas.parts;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            // A hardware-only renderer must not suppress the native capture path.
        } finally { if (target != null) target.recycle(); }
        return Collections.emptyList();
    }

    private Rect screen(RectF local) {
        RectF mapped = new RectF(local);
        if (!mapped.intersect(new RectF(getClipBounds()))) return null;
        Matrix matrix = getMatrix();
        matrix.postScale(SCALE, SCALE);
        matrix.mapRect(mapped);
        Rect r = new Rect();
        mapped.roundOut(r);
        r.offset(origin[0], origin[1]);
        if (visible.quickContains(r)) return r;
        Region region = new Region(visible);
        return region.op(r, Region.Op.INTERSECT) ? region.getBounds() : null;
    }

    private void text(String value, float x, float y, Paint paint) {
        if (parts.size() >= MAX_PARTS || paint.getAlpha() == 0 || value.trim().isEmpty()) return;
        float width = paint.measureText(value);
        if (paint.getTextAlign() == Paint.Align.CENTER) x -= width / 2;
        else if (paint.getTextAlign() == Paint.Align.RIGHT) x -= width;
        Rect r = screen(new RectF(x, y + paint.ascent(), x + width, y + paint.descent()));
        if (r == null) return;
        if (!parts.isEmpty()) {
            Part last = parts.get(parts.size() - 1);
            if (last.text != null && last.bounds.equals(r) && last.text.equals(value)) return;
            // Spans in one line arrive as separate drawTextRun calls.
            if (last.text != null && Math.abs(last.bounds.centerY() - r.centerY()) <= 2
                    && Math.abs(last.bounds.right - r.left) <= 2) {
                last.bounds.union(r);
                parts.set(parts.size() - 1, new Part(last.bounds, last.text + value, null, null));
                return;
            }
        }
        parts.add(new Part(r, value, null, null));
    }

    @Override public void drawText(String s, float x, float y, Paint p) { text(s, x, y, p); }
    @Override public void drawText(String s, int start, int end, float x, float y, Paint p) {
        text(s.substring(start, end), x, y, p);
    }
    @Override public void drawText(CharSequence s, int start, int end, float x, float y, Paint p) {
        text(s.subSequence(start, end).toString(), x, y, p);
    }
    @Override public void drawText(char[] s, int start, int count, float x, float y, Paint p) {
        text(new String(s, start, count), x, y, p);
    }
    @Override public void drawTextRun(CharSequence s, int start, int end, int from, int to, float x, float y, boolean rtl, Paint p) {
        drawText(s, start, end, x, y, p);
    }
    @Override public void drawTextRun(char[] s, int start, int count, int from, int length, float x, float y, boolean rtl, Paint p) {
        drawText(s, start, count, x, y, p);
    }

    private void image(Bitmap bitmap, Rect src, RectF area, Paint paint) {
        if (parts.size() >= MAX_PARTS || (paint != null && paint.getAlpha() == 0)) return;
        Object source = bitmap != null ? bitmap : paint.getShader();
        if (bitmap == null && !(source instanceof BitmapShader)) return;
        Rect r = screen(area);
        if (r == null || r.width() < 24 || r.height() < 24) return;
        RectF crop = bitmap == null ? new RectF(area) : src == null ? null : new RectF(src);
        if (bitmap != null && src != null && src.left == 0 && src.top == 0
                && src.right == bitmap.getWidth() && src.bottom == bitmap.getHeight()) crop = null;
        parts.add(new Part(r, null, source, crop));
    }

    @Override public void drawBitmap(Bitmap b, float x, float y, Paint p) {
        image(b, null, new RectF(x, y, x + b.getWidth(), y + b.getHeight()), p);
    }
    @Override public void drawBitmap(Bitmap b, Rect src, Rect dst, Paint p) { image(b, src, new RectF(dst), p); }
    @Override public void drawBitmap(Bitmap b, Rect src, RectF dst, Paint p) { image(b, src, dst, p); }
    @Override public void drawBitmap(Bitmap b, Matrix matrix, Paint p) {
        RectF r = new RectF(0, 0, b.getWidth(), b.getHeight());
        matrix.mapRect(r);
        image(b, null, r, p);
    }
    @Override public void drawRect(RectF r, Paint p) { image(null, null, r, p); }
    @Override public void drawRect(Rect r, Paint p) { image(null, null, new RectF(r), p); }
    @Override public void drawRect(float l, float t, float r, float b, Paint p) {
        image(null, null, new RectF(l, t, r, b), p);
    }
    @Override public void drawRoundRect(RectF r, float rx, float ry, Paint p) { image(null, null, r, p); }
    @Override public void drawRoundRect(float l, float t, float r, float b, float rx, float ry, Paint p) {
        image(null, null, new RectF(l, t, r, b), p);
    }
    @Override public void drawOval(RectF r, Paint p) { image(null, null, r, p); }
    @Override public void drawOval(float l, float t, float r, float b, Paint p) {
        image(null, null, new RectF(l, t, r, b), p);
    }
    @Override public void drawCircle(float x, float y, float radius, Paint p) {
        image(null, null, new RectF(x - radius, y - radius, x + radius, y + radius), p);
    }
    @Override public void drawPath(Path path, Paint p) {
        if (!(p.getShader() instanceof BitmapShader)) return;
        RectF r = new RectF();
        path.computeBounds(r, true);
        image(null, null, r, p);
    }
}
