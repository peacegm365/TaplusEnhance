package dev.dragshare.catcher;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Export the selected ImageVector's actual path commands, never trace its bitmap. */
final class ComposeVector {
    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    // R8 may rename the entire vector tree. Accept only the complete, ordered field
    // shape of each immutable Compose value, never an arbitrary painter or bitmap.
    private static List<Field> ordered(Class<?> type, Class<?>... shape) {
        List<Field> fields = new ArrayList<>();
        for (Field f : type.getDeclaredFields()) if (!Modifier.isStatic(f.getModifiers())) fields.add(f);
        if (fields.size() != shape.length) return null;
        fields.sort(Comparator.comparing(Field::getName));
        for (int i = 0; i < shape.length; i++) {
            Field f = fields.get(i);
            if (!Modifier.isFinal(f.getModifiers()) || !shape[i].isAssignableFrom(f.getType())) return null;
        }
        return fields;
    }

    private static List<Field> imageFields(Class<?> type) {
        return ordered(type, String.class, float.class, float.class, float.class, float.class,
                Iterable.class, long.class, int.class, boolean.class, int.class);
    }

    static boolean matches(Class<?> type) {
        return type.getName().equals("androidx.compose.ui.graphics.vector.ImageVector") || imageFields(type) != null;
    }

    private static Object read(Object owner, List<Field> fields, int index, String name) throws ReflectiveOperationException {
        if (fields == null) return field(owner, name);
        Field f = fields.get(index);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static String color(Object brush) throws ReflectiveOperationException {
        boolean named = brush.getClass().getName().equals("androidx.compose.ui.graphics.SolidColor");
        List<Field> fields = named ? null : ordered(brush.getClass(), long.class);
        if (!named && (fields == null || !brush.toString().startsWith("SolidColor(value="))) return null;
        long value = (Long) read(brush, fields, 0, "value");
        // Only sRGB stores ARGB directly in the high word of a Compose Color.
        return (value & 63) == 0 ? String.format(Locale.ROOT, "#%08X", value >>> 32) : null;
    }

    static String xml(Object image) {
        if (image == null) return null;
        try {
            List<Field> vector = imageFields(image.getClass());
            Object root = read(image, vector, 5, "root");
            List<Field> group = vector == null ? null : ordered(root.getClass(), String.class, float.class,
                    float.class, float.class, float.class, float.class, float.class, float.class, List.class, List.class);
            List<?> paths = (List<?>) read(root, group, 9, "children");
            if (paths.isEmpty() || !((List<?>) read(root, group, 8, "clipPathData")).isEmpty()) return null;
            StringBuilder xml = new StringBuilder("<vector xmlns:android=\"http://schemas.android.com/apk/res/android\"");
            xml.append(" android:width=\"").append(read(image, vector, 1, "defaultWidth")).append("dp\"")
                    .append(" android:height=\"").append(read(image, vector, 2, "defaultHeight")).append("dp\"")
                    .append(" android:viewportWidth=\"").append(read(image, vector, 3, "viewportWidth")).append('"')
                    .append(" android:viewportHeight=\"").append(read(image, vector, 4, "viewportHeight")).append("\">");
            for (Object path : paths) {
                List<Field> shape = vector == null ? null : ordered(path.getClass(), String.class, List.class,
                        boolean.class, Object.class, float.class, Object.class, float.class, float.class,
                        int.class, int.class, float.class, float.class, float.class, float.class);
                Object fill = read(path, shape, 3, "fill"), stroke = read(path, shape, 5, "stroke");
                if ((fill == null && stroke == null) || (Float) read(path, shape, 11, "trimPathStart") != 0f
                        || (Float) read(path, shape, 12, "trimPathEnd") != 1f) return null;
                xml.append("<path");
                if (fill != null) {
                    String argb = color(fill);
                    if (argb == null) return null;
                    Object fillType = read(path, shape, 2, "pathFillType");
                    xml.append(" android:fillColor=\"").append(argb)
                            .append("\" android:fillAlpha=\"").append(read(path, shape, 4, "fillAlpha"))
                            .append("\" android:fillType=\"").append((Boolean.TRUE.equals(fillType) || Integer.valueOf(1).equals(fillType)) ? "evenOdd" : "nonZero").append('"');
                }
                if (stroke != null) {
                    String argb = color(stroke);
                    if (argb == null) return null;
                    String[] caps = {"butt", "round", "square"}, joins = {"miter", "round", "bevel"};
                    xml.append(" android:strokeColor=\"").append(argb)
                            .append("\" android:strokeAlpha=\"").append(read(path, shape, 6, "strokeAlpha"))
                            .append("\" android:strokeWidth=\"").append(read(path, shape, 7, "strokeLineWidth"))
                            .append("\" android:strokeLineCap=\"").append(caps[(Integer) read(path, shape, 8, "strokeLineCap")])
                            .append("\" android:strokeLineJoin=\"").append(joins[(Integer) read(path, shape, 9, "strokeLineJoin")])
                            .append("\" android:strokeMiterLimit=\"").append(read(path, shape, 10, "strokeLineMiter")).append('"');
                }
                xml.append(" android:pathData=\"");
                List<?> nodes = (List<?>) read(path, shape, 1, "pathData");
                if (nodes.isEmpty()) return null;
                for (Object node : nodes) {
                    String name = node.getClass().getName();
                    String type = name.substring(name.lastIndexOf('$') + 1);
                    // Kotlin data-class labels survive shrinking even when the class and field names do not.
                    String[] args = null;
                    if (shape != null) {
                        String data = node.toString();
                        int open = data.indexOf('(');
                        if (open > 0 && data.endsWith(")")) {
                            type = data.substring(0, open);
                            args = data.substring(open + 1, data.length() - 1).split(", ");
                        } else if (ordered(node.getClass()) != null) type = "Close";
                        else return null;
                    }
                    boolean relative = type.startsWith("Relative");
                    char command;
                    int pairs;
                    switch (relative ? type.substring(8) : type) {
                        case "MoveTo": command = 'M'; pairs = 1; break;
                        case "LineTo": command = 'L'; pairs = 1; break;
                        case "QuadTo": command = 'Q'; pairs = 2; break;
                        case "CurveTo": command = 'C'; pairs = 3; break;
                        case "ReflectiveCurveTo": command = 'S'; pairs = 2; break;
                        case "ReflectiveQuadTo": command = 'T'; pairs = 1; break;
                        case "HorizontalTo": command = 'H'; pairs = 1; break;
                        case "VerticalTo": command = 'V'; pairs = 1; break;
                        case "Close": command = 'Z'; pairs = 0; break;
                        default: return null;
                    }
                    xml.append(relative ? Character.toLowerCase(command) : command);
                    if (args != null) {
                        if (args.length != (command == 'V' || command == 'H' ? 1 : pairs * 2)) return null;
                        for (String arg : args) {
                            float value = Float.parseFloat(arg.substring(arg.indexOf('=') + 1));
                            if (!Float.isFinite(value)) return null;
                            xml.append(' ').append(value);
                        }
                    } else for (int i = 1; i <= pairs; i++) {
                        String suffix = pairs == 1 ? "" : Integer.toString(i);
                        if (command != 'V') xml.append(' ').append(field(node, (relative ? "dx" : "x") + suffix));
                        if (command != 'H') xml.append(' ').append(field(node, (relative ? "dy" : "y") + suffix));
                    }
                    if (xml.length() > 65536) return null;
                }
                xml.append("\"/>");
            }
            return xml.append("</vector>").toString();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            return null;
        }
    }
}
