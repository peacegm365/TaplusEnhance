package com.taplus.inject;

import android.graphics.Bitmap;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/** Stream full-canvas APNG frames to the portal or AES client, buffering only one PNG. */
public final class AnimatedPng implements FrameEncoder {
    private final DataOutputStream out;
    private final int width, height, count;
    private final ByteArrayOutputStream still = new ByteArrayOutputStream();
    private final CRC32 crc = new CRC32();
    private int frameIndex, sequence;

    public AnimatedPng(OutputStream output, int width, int height, int count) throws IOException {
        if (width < 1 || height < 1 || count < 1) throw new IllegalArgumentException();
        this.width = width;
        this.height = height;
        this.count = count;
        out = new DataOutputStream(output);
        out.writeLong(0x89504e470d0a1a0aL);
        chunk("IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte) 8).put((byte) 6).array());
        chunk("acTL", ByteBuffer.allocate(8).putInt(count).putInt(0).array()); // Loop indefinitely.
    }

    public void add(Bitmap frame, int delayMs) throws IOException {
        if (frameIndex >= count || frame.getWidth() != width || frame.getHeight() != height)
            throw new IllegalArgumentException();
        still.reset();
        if (!frame.compress(Bitmap.CompressFormat.PNG, 100, still)) throw new IOException("PNG encode failed");
        byte[] png = still.toByteArray();
        // Reuse the platform encoder's filtered, compressed RGBA scanlines.
        if (png.length < 33 || png[24] != 8 || png[25] != 6 || png[28] != 0)
            throw new IOException("Expected a non-interlaced RGBA PNG");
        int unit = delayMs > 65535 ? 10 : 1;
        int ticks = Math.max(1, Math.min(65535, delayMs / unit));
        // Zero offsets, DISPOSE_NONE and BLEND_SOURCE replace even transparent pixels.
        chunk("fcTL", ByteBuffer.allocate(26).putInt(sequence++).putInt(width).putInt(height)
                .putLong(0).putShort((short) ticks).putShort((short) (1000 / unit)).putShort((short) 0).array());
        ByteBuffer input = ByteBuffer.wrap(png);
        input.position(33);
        boolean found = false;
        while (input.remaining() >= 12) {
            int length = input.getInt(), type = input.getInt();
            if (length < 0 || length > input.remaining() - 4) throw new IOException("Invalid PNG chunk");
            if (type == 0x49444154) { // IDAT
                int start = input.position();
                if (frameIndex == 0) {
                    out.write(png, start - 8, length + 12);
                } else {
                    // Reuse the old IDAT type field for the fdAT sequence number.
                    input.putInt(start - 4, sequence++);
                    chunk("fdAT", png, start - 4, length + 4);
                }
                found = true;
            }
            input.position(input.position() + length + 4);
        }
        if (!found) throw new IOException("Missing PNG image data");
        if (++frameIndex == count) chunk("IEND", new byte[0]);
        if (out.size() > 32 * 1024 * 1024) throw new IOException("Animation too large");
    }

    private void chunk(String type, byte[] data) throws IOException {
        chunk(type, data, 0, data.length);
    }

    private void chunk(String type, byte[] data, int start, int length) throws IOException {
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        out.writeInt(length);
        out.write(name);
        out.write(data, start, length);
        crc.reset();
        crc.update(name);
        crc.update(data, start, length);
        out.writeInt((int) crc.getValue());
    }
}
