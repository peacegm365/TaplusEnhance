package com.taplus.inject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

/** A video stored inside the selected JPEG/HEIF/AVIF, never a neighbouring cache file. */
public final class MotionPhoto {
    private static final String CAMERA = "http://ns.google.com/photos/1.0/camera/";
    private static final String ITEM = "http://ns.google.com/photos/1.0/container/item/";
    private static final Pattern XMP = Pattern.compile("<(?:[\\w]+:)?xmpmeta\\b[\\s\\S]*?</(?:[\\w]+:)?xmpmeta\\s*>");

    public final long offset;
    public final long length;
    public final String extension;

    private MotionPhoto(long offset, long length, String extension) {
        this.offset = offset;
        this.length = length;
        this.extension = extension;
    }

    public static MotionPhoto read(File file) throws IOException {
        ImageFormat image = ImageFormat.read(file);
        if (image == null || !("jpg".equals(image.extension) || "heic".equals(image.extension)
                || "heif".equals(image.extension) || "avif".equals(image.extension))) return null;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long size = in.length();
            if (!"jpg".equals(image.extension)) {
                // ISO/IEC 14496-12 motion-photo video data box, including extended-size boxes.
                for (long pos = 0; pos + 8 <= size;) {
                    in.seek(pos);
                    long bytes = in.readInt() & 0xffffffffL;
                    int type = in.readInt();
                    long header = 8;
                    if (bytes == 1) { if (size - pos < 16) break; bytes = in.readLong(); header = 16; }
                    else if (bytes == 0) bytes = size - pos;
                    if (bytes < header || bytes > size - pos) break;
                    if (type == 0x6d707664) {
                        MotionPhoto video = video(in, pos + header, bytes - header);
                        if (video != null) return video;
                    }
                    pos += bytes;
                }
            }
            // XMP is in the image metadata, before the appended movie. Bound metadata reads.
            in.seek(0);
            byte[] metadata = new byte[(int) Math.min(size, 1024 * 1024)];
            in.readFully(metadata);
            Matcher packets = XMP.matcher(new String(metadata, StandardCharsets.ISO_8859_1));
            while (packets.find()) {
                long length = videoLength(packets.group());
                if (length <= 0 || length >= size) continue;
                MotionPhoto video = video(in, size - length, length);
                if (video != null) return video;
            }
        }
        return null;
    }

    private static long videoLength(String xmp) {
        try {
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XmlPullParser parser = factory.newPullParser();
            parser.setInput(new StringReader(xmp));
            long legacy = 0, motion = 0, itemLength = 0;
            String semantic = null;
            for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                if (event != XmlPullParser.START_TAG) continue;
                if ("li".equals(parser.getName())) { semantic = null; itemLength = 0; }
                String offset = parser.getAttributeValue(CAMERA, "MicroVideoOffset");
                if (offset != null) legacy = Long.parseLong(offset);
                String foundSemantic = parser.getAttributeValue(ITEM, "Semantic");
                String foundLength = parser.getAttributeValue(ITEM, "Length");
                if (foundSemantic != null) semantic = foundSemantic;
                if (foundLength != null) itemLength = Long.parseLong(foundLength);
                if (CAMERA.equals(parser.getNamespace()) && "MicroVideoOffset".equals(parser.getName())) {
                    legacy = Long.parseLong(parser.nextText().trim());
                } else if (ITEM.equals(parser.getNamespace()) && "Semantic".equals(parser.getName())) {
                    semantic = parser.nextText().trim();
                } else if (ITEM.equals(parser.getNamespace()) && "Length".equals(parser.getName())) {
                    itemLength = Long.parseLong(parser.nextText().trim());
                }
                if ("MotionPhoto".equals(semantic) && itemLength > 0) motion = itemLength;
            }
            return motion > 0 ? motion : legacy;
        } catch (Exception ignored) { return 0; }
    }

    private static MotionPhoto video(RandomAccessFile in, long offset, long length) throws IOException {
        if (offset < 0 || length < 24 || length > in.length() - offset) return null;
        in.seek(offset + 4);
        if (in.readInt() != 0x66747970) return null;
        String ext = in.readInt() == 0x71742020 ? "mov" : "mp4";
        boolean movie = false, data = false;
        long end = offset + length;
        for (long pos = offset; pos + 8 <= end;) {
            in.seek(pos);
            long size = in.readInt() & 0xffffffffL;
            int type = in.readInt();
            long header = 8;
            if (size == 1) { if (end - pos < 16) return null; size = in.readLong(); header = 16; }
            else if (size == 0) size = end - pos;
            if (size < header || size > end - pos) return null;
            if (type == 0x6d6f6f76) movie = true;
            if (type == 0x6d646174 && size > header) data = true;
            pos += size;
            if (pos == end && movie && data) return new MotionPhoto(offset, length, ext);
        }
        return null;
    }

    public void copy(File source, OutputStream out) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(source, "r")) {
            in.seek(offset);
            byte[] buffer = new byte[8192];
            long remaining = length;
            while (remaining > 0) {
                int count = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (count < 0) throw new java.io.EOFException("Incomplete motion photo");
                out.write(buffer, 0, count);
                remaining -= count;
            }
        }
    }
}
