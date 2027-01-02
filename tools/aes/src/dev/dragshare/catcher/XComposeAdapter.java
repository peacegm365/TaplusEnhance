package dev.dragshare.catcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.graphics.Rect;
import android.net.Uri;
import android.view.View;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Resolves Coil requests on the selected modifier chain and existing X player bindings. */
final class XComposeAdapter {
    private static XComposeAdapter instance;
    private final SharedPreferences saved;
    private final ClassLoader loader;
    private final Map<String, Field[]> plans = new LinkedHashMap<>();
    private final Map<Class<?>, List<Field>> painters = new IdentityHashMap<>();
    private final Map<Class<?>, List<Field>> members = new IdentityHashMap<>();
    private final Map<String, Method> playerGetters = new LinkedHashMap<>();

    static synchronized XComposeAdapter get(Context context) {
        if (instance == null || instance.loader != context.getClassLoader()) instance = new XComposeAdapter(context);
        return instance;
    }

    XComposeAdapter(Context context) {
        loader = context.getClassLoader();
        // Generic discovery caches field paths in memory, never writes into unrelated apps.
        if (!"com.twitter.android".equals(context.getPackageName())) {
            saved = null;
            return;
        }
        saved = context.getSharedPreferences("taplus_x_compose_paths", Context.MODE_PRIVATE);
        ApplicationInfo info = context.getApplicationInfo();
        StringBuilder fingerprint = new StringBuilder("1");
        appendApk(fingerprint, info.sourceDir);
        if (info.splitSourceDirs != null) for (String split : info.splitSourceDirs) appendApk(fingerprint, split);
        if (!fingerprint.toString().equals(saved.getString("apk", "")))
            saved.edit().clear().putString("apk", fingerprint.toString()).apply();
    }

    private static void appendApk(StringBuilder out, String path) {
        File file = path == null ? null : new File(path);
        out.append('|').append(path).append(':').append(file == null ? 0 : file.length())
                .append(':').append(file == null ? 0 : file.lastModified());
    }

    private List<Field> fields(Class<?> type) {
        List<Field> cached = members.get(type);
        if (cached != null) return cached;
        List<Field> out = new ArrayList<>();
        for (Class<?> owner = type; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
            for (Field field : owner.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                try { field.setAccessible(true); out.add(field); } catch (RuntimeException ignored) { }
            }
        }
        members.put(type, out);
        return out;
    }

    private Field[] plan(Class<?> type, String role) {
        String key = type.getName() + ':' + role;
        if (plans.containsKey(key)) return plans.get(key);
        if (saved == null) return null;
        String encoded = saved.getString(key, "");
        if (encoded.isEmpty()) return null;
        try {
            String[] parts = encoded.split(";");
            Field[] result = new Field[parts.length];
            for (int i = 0; i < parts.length; i++) {
                String[] member = parts[i].split("#");
                Field field = Class.forName(member[0], false, loader).getDeclaredField(member[1]);
                if (Modifier.isStatic(field.getModifiers()) || !field.getType().getName().equals(member[2]))
                    throw new NoSuchFieldException(encoded);
                field.setAccessible(true);
                result[i] = field;
            }
            plans.put(key, result);
            return result;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError stale) {
            saved.edit().remove(key).apply();
            return null;
        }
    }

    private Field[] remember(Class<?> type, String role, Field... path) {
        String key = type.getName() + ':' + role;
        plans.put(key, path);
        if (saved == null) return path;
        StringBuilder encoded = new StringBuilder();
        for (Field field : path) {
            if (encoded.length() > 0) encoded.append(';');
            encoded.append(field.getDeclaringClass().getName()).append('#').append(field.getName())
                    .append('#').append(field.getType().getName());
        }
        saved.edit().putString(key, encoded.toString()).apply();
        return path;
    }

    private static Object read(Object value, Field... path) {
        if (path == null) return null;
        try {
            for (Field field : path) {
                if (value == null) return null;
                value = field.get(value);
            }
            return value;
        } catch (ReflectiveOperationException | RuntimeException ignored) { return null; }
    }

    /** Text modifiers also hold baseline maps; only a semantics entry container is the config. */
    synchronized Object config(Object semantics) {
        Field[] path = plan(semantics.getClass(), "config");
        if (path == null) {
            Field selected = null;
            for (Field field : fields(semantics.getClass())) {
                Object value = read(semantics, field);
                if (!(value instanceof Iterable || value instanceof Map)
                        || !value.getClass().getName().startsWith("androidx.compose.ui.semantics.")) continue;
                if (selected != null) return null;
                selected = field;
            }
            if (selected != null) path = remember(semantics.getClass(), "config", selected);
        }
        return read(semantics, path);
    }

    synchronized Integer nodeId(Object semantics) {
        Field[] path = plan(semantics.getClass(), "id");
        if (path == null) {
            Field id = null;
            for (Field field : fields(semantics.getClass())) if (field.getType() == int.class) {
                if (id != null) return null;
                id = field;
            }
            if (id != null) path = remember(semantics.getClass(), "id", id);
        }
        Object value = read(semantics, path);
        return value instanceof Integer ? (Integer) value : null;
    }

    private Class<?> modifierType(Object semantics) {
        // LayoutNode also has self-links and integer fields. It is not a modifier.
        for (Field field : fields(semantics.getClass())) {
            if (field.getType().getName().equals("androidx.compose.ui.Modifier$Node")) return field.getType();
        }
        for (Field field : fields(semantics.getClass())) {
            Class<?> type = field.getType();
            if (type.isPrimitive() || type == semantics.getClass()
                    || type.getName().equals("androidx.compose.ui.node.LayoutNode")) continue;
            int links = 0, ints = 0;
            for (Field member : fields(type)) {
                if (member.getType() == type) links++;
                if (member.getType() == int.class) ints++;
            }
            if (links >= 2 && ints >= 2) return type;
        }
        return null;
    }

    private Object modifierHead(Object semantics, Class<?> modifier) {
        Object cached = read(semantics, plan(semantics.getClass(), "modifiers"));
        if (cached != null && modifier.isInstance(cached)) return cached;
        Field[] found = null;
        for (Field layoutField : fields(semantics.getClass())) {
            if (layoutField.getType().isPrimitive() || layoutField.getType() == modifier || layoutField.getType() == semantics.getClass()) continue;
            Object layout = read(semantics, layoutField);
            if (layout == null) continue;
            for (Field chainField : fields(layout.getClass())) {
                Class<?> chainType = chainField.getType();
                if (chainType.isPrimitive() || chainType.isInterface() || chainType.getClassLoader() != modifier.getClassLoader()) continue;
                // R8 can merge NodeChain with other classes and erase the owner and head types.
                boolean erased = chainType.getName().equals("androidx.compose.ui.node.NodeChain")
                        && !hasField(chainType, modifier);
                if (!erased && (!hasField(chainType, modifier) || !hasField(chainType, layout.getClass()))) continue;
                Object chain = read(layout, chainField);
                if (chain == null) continue;
                boolean ownsLayout = false;
                for (Field owner : fields(chain.getClass())) {
                    if (read(chain, owner) == layout) ownsLayout = true;
                }
                if (!ownsLayout) continue;
                // Only fall back to the semantics modifier for a verified, type-erased NodeChain.
                if (erased) {
                    for (Field field : fields(chainType)) {
                        if (field.getName().equals("head") && modifier.isInstance(read(chain, field))) {
                            return read(semantics, remember(semantics.getClass(), "modifiers", layoutField, chainField, field));
                        }
                    }
                    for (Field member : fields(semantics.getClass())) {
                        if (member.getType() == modifier) return read(semantics, member);
                    }
                }
                for (Field head : fields(chain.getClass())) {
                    if (head.getType() != modifier || read(chain, head) == null) continue;
                    if (found != null) return null; // Ambiguous structure must not pick another item.
                    found = new Field[] {layoutField, chainField, head};
                }
            }
        }
        if (found == null) return null;
        return read(semantics, remember(semantics.getClass(), "modifiers", found));
    }

    private boolean hasField(Class<?> owner, Class<?> type) {
        for (Field f : fields(owner)) if (f.getType() == type) return true;
        return false;
    }

    // R8 can remove every Compose/Coil name. Match Painter -> Input -> ImageRequest
    // by the declared field shapes, never by scanning arbitrary model URLs.
    private boolean painter(Class<?> type) {
        if (type.isPrimitive() || type.isInterface() || type.getClassLoader() != loader) return false;
        for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
            if (owner.getName().startsWith("androidx.compose.ui.graphics.painter.")) return true;
            if (Modifier.isAbstract(owner.getModifiers()) && hasField(owner, float.class)
                    && hasField(owner, boolean.class)) return true;
        }
        return false;
    }

    private List<Field> painterFields(Class<?> type) {
        List<Field> matches = painters.get(type);
        if (matches == null) {
            matches = new ArrayList<>();
            for (Field field : fields(type)) if (painter(field.getType())) matches.add(field);
            painters.put(type, matches);
        }
        return matches;
    }

    private boolean requestType(Class<?> type) {
        return type.getName().startsWith("coil3.request.") || (type.getClassLoader() == loader
                && hasField(type, Context.class) && hasField(type, Object.class) && hasField(type, Map.class));
    }

    private boolean transparent(Object modifier) {
        Field only = null;
        for (Field field : fields(modifier.getClass())) if (field.getType() == float.class) {
            if (only != null) return false;
            only = field;
        }
        Object alpha = only == null ? null : read(modifier, only);
        return alpha instanceof Float && (Float) alpha <= 0.01f;
    }

    static final class PainterHit {
        boolean painter;
        Object vector;
        android.graphics.Bitmap bitmap;
    }

    synchronized Uri imageSource(Object semantics, View host, PainterHit hit) {
        Class<?> modifier = modifierType(semantics);
        if (modifier == null) return null;
        Object head = modifierHead(semantics, modifier);
        if (head == null) return null;
        return painterSource(head, modifier, host, hit);
    }

    private LayoutTree tree;

    // Cache only members, never a host or a live layout. R8 can rename every node in the tree.
    private final class LayoutTree {
        final Class<?> type, modifier;
        final Field[] path;
        final Method config, placed;
        final List<Method> lists = new ArrayList<>();
        Method children, box;
        Field coordinator, semanticsConfig;

        LayoutTree(Object semantics, Object layout, Field[] path) {
            this.path = path;
            type = layout.getClass();
            modifier = modifierType(semantics);
            children = Bridge.findMethod(type, "getChildren$androidx_compose_ui_ui");
            if (children == null) children = Bridge.findMethod(type, "getChildrenInfo");
            config = Bridge.findMethod(type, "getSemanticsConfiguration");
            placed = Bridge.findMethod(type, "isPlaced");
            if (config == null) for (Field f : fields(type)) {
                if (Iterable.class.isAssignableFrom(f.getType()) && hasField(semantics.getClass(), f.getType()))
                    semanticsConfig = f;
            }
            if (children == null) for (Method m : type.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0
                        && List.class.isAssignableFrom(m.getReturnType())) lists.add(m);
            }
            // NodeChain.outerCoordinator shares its type with Modifier.Node.coordinator.
            // LayoutCoordinates.localBoundingBoxOf(other, clipBounds) accounts for nested transforms.
            for (Field f : fields(path[1].getType())) {
                Class<?> c = f.getType();
                if (!f.getName().equals("outerCoordinator") && (c.getClassLoader() != loader
                        || !hasField(modifier, c) || !hasField(c, type))) continue;
                for (Method m : c.getMethods()) {
                    if (m.getParameterCount() != 2 || m.getReturnType().isPrimitive() || Modifier.isStatic(m.getModifiers())) continue;
                    Class<?>[] args = m.getParameterTypes();
                    if (args[0].isInterface() && args[0].isAssignableFrom(c) && args[1] == boolean.class) {
                        coordinator = f;
                        box = m;
                        return;
                    }
                }
            }
        }

        List<?> children(Object layout) throws ReflectiveOperationException {
            if (children != null) return (List<?>) children.invoke(layout);
            // LayoutNode also returns lists of measurables. Require a child with a link back to this parent.
            for (Method m : lists) {
                List<?> items;
                try { items = (List<?>) m.invoke(layout); } catch (ReflectiveOperationException ignored) { continue; }
                if (items == null || items.isEmpty() || !type.isInstance(items.get(0))) continue;
                for (Field f : fields(type)) if (f.getType() == type && read(items.get(0), f) == layout) {
                    children = m;
                    return items;
                }
            }
            return Collections.emptyList();
        }
    }

    // Stay within this control: labels and other semantic children are visited separately by Bridge.
    synchronized void childImages(Object semantics, View host, int[] origin, Rect bounds, String key, List<Bridge.ComposeImage> out) {
        Field[] path = plan(semantics.getClass(), "modifiers");
        if (path == null || path.length != 3) return;
        Object layout = read(semantics, path[0]);
        if (layout == null) return;
        if (tree == null || tree.path != path) tree = new LayoutTree(semantics, layout, path);
        if (tree.box == null || (tree.config == null && tree.semanticsConfig == null)) return;
        try {
            Method getter = Bridge.findMethod(host.getClass(), "getRoot");
            Object root = getter == null ? null : getter.invoke(host);
            if (root == null) for (Field f : fields(host.getClass())) {
                if (f.getType() == tree.type) { root = read(host, f); break; }
            }
            Object coords = read(root, path[1], tree.coordinator);
            if (coords != null) childImages(layout, coords, host, origin, bounds, key, out, 0, new int[]{64});
        } catch (ReflectiveOperationException ignored) { }
    }

    private void childImages(Object layout, Object root, View host, int[] origin, Rect bounds, String key,
                             List<Bridge.ComposeImage> out, int depth, int[] budget) throws ReflectiveOperationException {
        if (depth >= 8) return;
        int index = 0;
        for (Object child : tree.children(layout)) {
            if (--budget[0] < 0) return;
            String id = key + "." + index++;
            if (!tree.type.isInstance(child)) continue;
            if ((tree.config != null ? tree.config.invoke(child) : read(child, tree.semanticsConfig)) != null) continue;
            if (tree.placed != null && Boolean.FALSE.equals(tree.placed.invoke(child))) continue;
            Object chain = read(child, tree.path[1]);
            Object head = read(chain, tree.path[2]);
            if (!tree.modifier.isInstance(head)) continue;
            PainterHit hit = new PainterHit();
            Uri source = painterSource(head, tree.modifier, host, hit);
            if (source == null && !hit.painter) {
                childImages(child, root, host, origin, bounds, id, out, depth + 1, budget);
                continue;
            }
            Object coords = read(chain, tree.coordinator);
            if (coords == null) continue;
            Method transparent = Bridge.findMethod(coords.getClass(), "isTransparent");
            if (transparent != null && Boolean.TRUE.equals(transparent.invoke(coords))) continue;
            Rect rect;
            try { rect = Bridge.toRectFromFourBox(tree.box.invoke(root, coords, true)); }
            catch (ReflectiveOperationException detached) { continue; }
            if (rect == null || rect.isEmpty()) continue;
            rect.offset(origin[0], origin[1]);
            if (rect.intersect(bounds)) out.add(new Bridge.ComposeImage(id, rect, source, hit.bitmap, hit.vector));
        }
    }

    private Uri painterSource(Object head, Class<?> modifier, View host, PainterHit hit) {
        Field[] links = plan(modifier, "links");
        if (links == null) {
            List<Field> found = new ArrayList<>();
            for (Field field : fields(modifier)) if (field.getType() == modifier) found.add(field);
            links = remember(modifier, "links", found.toArray(new Field[0]));
        }
        List<Object> pending = new ArrayList<>();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        pending.add(head);
        for (int i = 0; i < pending.size() && seen.size() < 64; i++) {
            Object current = pending.get(i);
            if (seen.put(current, Boolean.TRUE) != null) continue;
            List<Field> images = painterFields(current.getClass());
            if (!images.isEmpty() && !transparent(current)) {
                Uri source = url(read(current, plan(current.getClass(), "source")));
                if (source != null) return source;
                for (Field image : images) {
                    Object boundPainter = read(current, image);
                    if (boundPainter == null) continue;
                    String name = boundPainter.getClass().getName();
                    if (name.equals("androidx.compose.ui.graphics.painter.BitmapPainter")) {
                        hit.painter = true;
                        hit.bitmap = imageBitmap(boundPainter);
                        continue;
                    }
                    boolean named = name.equals("androidx.compose.ui.graphics.vector.VectorPainter");
                    Uri vector = vectorSource(host, boundPainter, named, hit);
                    if (vector != null) return vector;
                    if (hit.vector != null) return null;
                    if (named) continue;
                    for (Field input : fields(boundPainter.getClass())) {
                        Class<?> inputType = input.getType();
                        if (inputType.getClassLoader() != loader || inputType.isInterface()
                                || (!inputType.getName().startsWith("coil3.compose.") && fields(inputType).size() != 3)) continue;
                        Object boundInput = read(boundPainter, input);
                        if (boundInput == null) continue;
                        for (Field request : fields(boundInput.getClass())) {
                            if (!requestType(request.getType())) continue;
                            Object boundRequest = read(boundInput, request);
                            if (boundRequest == null) continue;
                            for (Field model : fields(boundRequest.getClass())) {
                                if (model.getType() != Object.class) continue;
                                Object data = read(boundRequest, model);
                                Uri local = cachedImage(host, data);
                                if (local != null) return local;
                                List<Field> path = new ArrayList<>();
                                Collections.addAll(path, image, input, request, model);
                                if (!modelSource(data, path, 0)) continue;
                                Field[] discovered = path.toArray(new Field[0]);
                                source = url(read(current, discovered));
                                if (source != null) {
                                    remember(current.getClass(), "source", discovered);
                                    return source;
                                }
                            }
                        }
                    }
                }
            }
            for (Field link : links) {
                Object next = read(current, link);
                if (next != null && !seen.containsKey(next)) pending.add(next);
            }
        }
        return null;
    }

    private static Uri cachedImage(View host, Object data) {
        if (!(data instanceof File || data instanceof Uri || data instanceof String)) return null;
        String path = data.toString();
        if (path.startsWith("file:///")) path = Uri.parse(path).getPath();
        if (path == null || !path.startsWith("/")) return null;
        try {
            File file = new File(path).getCanonicalFile();
            File cache = host.getContext().getCacheDir().getCanonicalFile();
            if (file.getPath().startsWith(cache.getPath() + "/") && file.isFile()) return Uri.fromFile(file);
        } catch (java.io.IOException ignored) { }
        return null;
    }

    // VectorPainter -> VectorComponent -> drawCacheProvider -> ImageVector. Match by
    // identity in this ComposeView's cache, not by icon name, dimensions or colour.
    private Uri vectorSource(View host, Object painter, boolean named, PainterHit hit) {
        if (named) hit.painter = true;
        for (Field component : fields(painter.getClass())) {
            Class<?> type = component.getType();
            if (type.getClassLoader() != loader || !hasField(type, String.class) || !hasField(type, long.class)) continue;
            boolean matched = named;
            for (Field provider : fields(type)) {
                Class<?> providerType = provider.getType();
                if (providerType.getClassLoader() != loader || fields(providerType).size() != 3) continue;
                for (Field vector : fields(providerType)) {
                    Class<?> v = vector.getType();
                    if (v.getClassLoader() != loader || !hasField(v, String.class) || !hasField(v, float.class)
                            || !hasField(v, long.class) || !hasField(v, int.class)) continue;
                    boolean supported = ComposeVector.matches(v);
                    if (!named && !supported) continue;
                    matched = true;
                    hit.painter = true;
                    Object image = read(painter, component, provider, vector);
                    if (image == null) continue;
                    Uri source = vectorResource(host, image);
                    if (source != null) return source;
                    if (supported) hit.vector = image;
                }
            }
            if (!matched) continue;
            // A programmatic vector may only retain its DrawCache, not a resource ID.
            for (Field cache : fields(type)) {
                Class<?> c = cache.getType();
                if (c.getClassLoader() != loader || !hasField(c, long.class) || !hasField(c, boolean.class)) continue;
                android.graphics.Bitmap bitmap = imageBitmap(read(painter, component, cache));
                if (bitmap != null) hit.bitmap = bitmap;
            }
        }
        return null;
    }

    private android.graphics.Bitmap imageBitmap(Object owner) {
        if (owner == null) return null;
        for (Field wrapper : fields(owner.getClass())) {
            if (wrapper.getType().getClassLoader() != loader) continue;
            for (Field pixels : fields(wrapper.getType())) {
                if (pixels.getType() != android.graphics.Bitmap.class) continue;
                Object value = read(owner, wrapper, pixels);
                if (value instanceof android.graphics.Bitmap && !((android.graphics.Bitmap) value).isRecycled())
                    return (android.graphics.Bitmap) value;
            }
        }
        return null;
    }

    private Uri vectorResource(View host, Object image) {
        for (Field context : fields(host.getClass())) {
            Class<?> type = context.getType();
            if (type.getClassLoader() != loader || !hasField(type, android.content.res.Configuration.class)
                    || !hasField(type, android.os.Handler.class)) continue;
            for (Field cache : fields(type)) {
                Class<?> cacheType = cache.getType();
                if (cacheType.getClassLoader() != loader || fields(cacheType).size() != 1) continue;
                Field map = fields(cacheType).get(0);
                if (!Map.class.isAssignableFrom(map.getType())) continue;
                Object entries = read(host, context, cache, map);
                if (!(entries instanceof Map)) continue;
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) entries).entrySet()) {
                    if (!(entry.getValue() instanceof java.lang.ref.WeakReference)) continue;
                    Object value = ((java.lang.ref.WeakReference<?>) entry.getValue()).get();
                    Object key = entry.getKey();
                    if (value == null || key == null || !hasField(key.getClass(), android.content.res.Resources.Theme.class)) continue;
                    for (Field item : fields(value.getClass())) {
                        if (read(value, item) != image) continue;
                        for (Field field : fields(key.getClass())) if (field.getType() == int.class) {
                            Object id = read(key, field);
                            if (id instanceof Integer && (Integer) id != 0)
                                return Uri.parse("android.resource://" + host.getContext().getPackageName() + "/" + id);
                        }
                    }
                }
            }
        }
        return null;
    }

    /** Only unwrap single-field request models; never walk the post, list or neighbouring layouts. */
    private boolean modelSource(Object model, List<Field> path, int depth) {
        if (model == null || depth > 3) return false;
        if (url(model) != null) return true;
        Field[] cached = plan(model.getClass(), "url");
        if (cached != null && url(read(model, cached)) != null) {
            Collections.addAll(path, cached);
            return true;
        }
        int start = path.size();
        Field source = null;
        for (Field field : fields(model.getClass())) {
            if (field.getType() != String.class && field.getType() != Uri.class) continue;
            if (url(read(model, field)) == null) continue;
            if (source != null) return false;
            source = field;
        }
        if (source != null) {
            path.add(source);
            remember(model.getClass(), "url", source);
            return true;
        }
        List<Field> fields = fields(model.getClass());
        if (fields.size() != 1 || fields.get(0).getType().isPrimitive()) return false;
        Field wrapped = fields.get(0);
        path.add(wrapped);
        if (modelSource(read(model, wrapped), path, depth + 1)) {
            remember(model.getClass(), "url", path.subList(start, path.size()).toArray(new Field[0]));
            return true;
        }
        path.remove(path.size() - 1);
        return false;
    }

    /** Read only the media item currently bound to this native Compose interop view. */
    synchronized Uri playerSource(View view) {
        try {
            Class<?> owner = view.getClass();
            while (owner != null && !"androidx.media3.ui.PlayerView".equals(owner.getName()))
                owner = owner.getSuperclass();
            if (owner == null) return null;
            Method getPlayer = owner.getMethod("getPlayer");
            Object player = getPlayer.invoke(view);
            if (player == null) return null;
            Class<?> playerType = getPlayer.getReturnType();
            Method current = playerGetter(playerType);
            if (current == null) return null;
            Object item = current.invoke(player);
            if (item == null) return null;
            Field[] path = mediaSourcePath(current.getReturnType());
            Uri source = url(read(item, path));
            if (source == null) return null;
            if (plan(current.getReturnType(), "mediaSource") == null)
                remember(current.getReturnType(), "mediaSource", path);
            String key = playerType.getName() + ":currentMediaItem";
            if (!playerGetters.containsKey(key)) {
                playerGetters.put(key, current);
                saved.edit().putString(key, current.getDeclaringClass().getName() + "#" + current.getName()
                        + "#" + current.getReturnType().getName()).apply();
            }
            return source;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return null; }
    }

    private Method playerGetter(Class<?> playerType) throws ReflectiveOperationException {
        String key = playerType.getName() + ":currentMediaItem";
        Method cached = playerGetters.get(key);
        if (cached != null) return cached;
        String encoded = saved.getString(key, "");
        if (!encoded.isEmpty()) {
            try {
                String[] member = encoded.split("#");
                Method method = Class.forName(member[0], false, loader).getDeclaredMethod(member[1]);
                if (Modifier.isStatic(method.getModifiers()) || !method.getReturnType().getName().equals(member[2])
                        || !method.getDeclaringClass().isAssignableFrom(playerType))
                    throw new NoSuchMethodException(encoded);
                playerGetters.put(key, method);
                return method;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError stale) {
                saved.edit().remove(key).apply();
            }
        }
        Method selected = null;
        for (Method method : playerType.getMethods()) {
            if (Modifier.isStatic(method.getModifiers()) || method.getParameterTypes().length != 0
                    || !method.getReturnType().getName().startsWith("androidx.media3.common.")) continue;
            if (mediaSourcePath(method.getReturnType()) == null) continue;
            if (selected != null) return null;
            selected = method;
        }
        return selected;
    }

    /** MediaItem has a Uri factory; its local config owns a Uri, lists and an Object tag. */
    private Field[] mediaSourcePath(Class<?> itemType) {
        Field[] cached = plan(itemType, "mediaSource");
        if (cached != null) return cached;
        boolean uriFactory = false;
        for (Method method : itemType.getDeclaredMethods()) {
            Class<?>[] args = method.getParameterTypes();
            if (Modifier.isStatic(method.getModifiers()) && method.getReturnType() == itemType
                    && args.length == 1 && args[0] == Uri.class) uriFactory = true;
        }
        if (!uriFactory) return null;
        Field[] selected = null;
        for (Field config : fields(itemType)) {
            if (!config.getType().getName().startsWith("androidx.media3.common.")) continue;
            Field uri = null;
            boolean list = false, tag = false, ambiguous = false;
            for (Field field : fields(config.getType())) {
                if (field.getType() == Uri.class) {
                    if (uri != null) ambiguous = true;
                    uri = field;
                }
                if (List.class.isAssignableFrom(field.getType())) list = true;
                if (field.getType() == Object.class) tag = true;
            }
            if (uri == null || !list || !tag || ambiguous) continue;
            if (selected != null) return null;
            selected = new Field[] {config, uri};
        }
        return selected;
    }

    private static Uri url(Object value) {
        if (!(value instanceof String) && !(value instanceof Uri)) return null;
        String raw = value.toString();
        if (raw.length() > 8192) return null;
        Uri uri = Uri.parse(raw);
        if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()) || "content".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null) return null;
        if (!"pbs.twimg.com".equals(uri.getHost()) || uri.getPath() == null || !uri.getPath().startsWith("/media/")) return uri;
        Uri.Builder original = uri.buildUpon().clearQuery();
        for (String key : uri.getQueryParameterNames()) if (!"name".equals(key))
            for (String part : uri.getQueryParameters(key)) original.appendQueryParameter(key, part);
        return original.appendQueryParameter("name", "orig").build();
    }
}
