package com.taplus.inject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Identify the original bytes before asking Android for a preview or probing for video. */
public final class ImageFormat {
    public final String extension;
    public final boolean animated;

    private ImageFormat(String extension, boolean animated) {
        this.extension = extension;
        this.animated = animated;
    }

    public static ImageFormat read(File file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            return read(in, file.length());
        }
    }

    public static ImageFormat read(byte[] bytes) throws IOException {
        return read(new DataInputStream(new ByteArrayInputStream(bytes)), bytes.length);
    }

    private static ImageFormat read(DataInputStream in, long length) throws IOException {
        if (length < 12) return null;
        byte[] head = new byte[8];
        in.readFully(head);
        String header = new String(head, StandardCharsets.ISO_8859_1);
        if (header.startsWith("GIF87a") || header.startsWith("GIF89a")) return new ImageFormat("gif", true);
        if (header.startsWith("wxgf")) return new ImageFormat("wxgf", true);
        if (header.startsWith("\u00ff\u00d8\u00ff")) return new ImageFormat("jpg", false);
        if (header.startsWith("RIFF") && in.readInt() == 0x57454250) {
            boolean animated = length >= 30 && in.readInt() == 0x56503858 &&
                    in.readInt() == 0x0a000000 && (in.readUnsignedByte() & 2) != 0;
            return new ImageFormat("webp", animated);
        }
        if (header.equals("\u0089PNG\r\n\u001a\n")) {
            long remaining = length - 8;
            while (remaining >= 12) {
                long size = in.readInt() & 0xffffffffL;
                int type = in.readInt();
                if (size + 12 > remaining || type == 0x49444154) break;
                if (type == 0x6163544c && size == 8) {
                    if (in.readInt() > 0) return new ImageFormat("apng", true);
                    break;
                }
                if (size > Integer.MAX_VALUE - 4 || in.skipBytes((int) size + 4) != size + 4) break;
                remaining -= size + 12;
            }
            return new ImageFormat("png", false);
        }
        if (header.startsWith("\u00ff\n") || (header.equals("\0\0\0\fJXL ") && in.readInt() == 0x0d0a870a)) {
            return new ImageFormat("jxl", false);
        }
        if (!header.startsWith("ftyp", 4)) return null;
        long size = java.nio.ByteBuffer.wrap(head).getInt() & 0xffffffffL;
        if (size < 16 || size > length) return null;
        String ext = null;
        boolean sequence = false;
        // The minor version at offset 12 and the data after ftyp are not brands.
        for (long pos = 8; pos + 4 <= Math.min(size, 4096); pos += 4) {
            int brand = in.readInt();
            if (pos == 12) continue;
            switch (brand) {
                case 0x61766973: sequence = true; // avis
                case 0x61766966: ext = "avif"; break;
                case 0x68657663: case 0x68657678: case 0x6865766d: case 0x68657673: // HEVC sequence
                    sequence = true;
                case 0x68656963: case 0x68656978: case 0x6865696d: case 0x68656973:
                    if (!"avif".equals(ext)) ext = "heic";
                    break;
                case 0x6d736631: sequence = true; // msf1
                case 0x6d696631: if (ext == null) ext = "heif"; break;
            }
        }
        return ext == null ? null : new ImageFormat(ext, sequence);
    }
}
