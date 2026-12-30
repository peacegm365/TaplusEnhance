package dev.dragshare.catcher;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Locale;

/** Export the selected ImageVector's actual path commands, never trace its bitmap. */
final class ComposeVector {
    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static String color(Object brush) throws ReflectiveOperationException {
        if (!brush.getClass().getName().equals("androidx.compose.ui.graphics.SolidColor")) return null;
        long value = (Long) field(brush, "value");
        // Only sRGB stores ARGB directly in the high word of a Compose Color.
        return (value & 63) == 0 ? String.format(Locale.ROOT, "#%08X", value >>> 32) : null;
    }

    static String xml(Object image) {
        if (image == null) return null;
        try {
            Object root = field(image, "root");
            List<?> paths = (List<?>) field(root, "children");
            if (paths.isEmpty() || !((List<?>) field(root, "clipPathData")).isEmpty()) return null;
            StringBuilder xml = new StringBuilder("<vector xmlns:android=\"http://schemas.android.com/apk/res/android\"");
            xml.append(" android:width=\"").append(field(image, "defaultWidth")).append("dp\"")
                    .append(" android:height=\"").append(field(image, "defaultHeight")).append("dp\"")
                    .append(" android:viewportWidth=\"").append(field(image, "viewportWidth")).append('"')
                    .append(" android:viewportHeight=\"").append(field(image, "viewportHeight")).append("\">");
            for (Object path : paths) {
                Object fill = field(path, "fill"), stroke = field(path, "stroke");
                if ((fill == null && stroke == null) || (Float) field(path, "trimPathStart") != 0f
                        || (Float) field(path, "trimPathEnd") != 1f) return null;
                xml.append("<path");
                if (fill != null) {
                    String argb = color(fill);
                    if (argb == null) return null;
                    xml.append(" android:fillColor=\"").append(argb)
                            .append("\" android:fillAlpha=\"").append(field(path, "fillAlpha"))
                            .append("\" android:fillType=\"").append((Integer) field(path, "pathFillType") == 1 ? "evenOdd" : "nonZero").append('"');
                }
                if (stroke != null) {
                    String argb = color(stroke);
                    if (argb == null) return null;
                    String[] caps = {"butt", "round", "square"}, joins = {"miter", "round", "bevel"};
                    xml.append(" android:strokeColor=\"").append(argb)
                            .append("\" android:strokeAlpha=\"").append(field(path, "strokeAlpha"))
                            .append("\" android:strokeWidth=\"").append(field(path, "strokeLineWidth"))
                            .append("\" android:strokeLineCap=\"").append(caps[(Integer) field(path, "strokeLineCap")])
                            .append("\" android:strokeLineJoin=\"").append(joins[(Integer) field(path, "strokeLineJoin")])
                            .append("\" android:strokeMiterLimit=\"").append(field(path, "strokeLineMiter")).append('"');
                }
                xml.append(" android:pathData=\"");
                List<?> nodes = (List<?>) field(path, "pathData");
                if (nodes.isEmpty()) return null;
                for (Object node : nodes) {
                    String name = node.getClass().getName();
                    String type = name.substring(name.lastIndexOf('$') + 1);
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
                    for (int i = 1; i <= pairs; i++) {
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
