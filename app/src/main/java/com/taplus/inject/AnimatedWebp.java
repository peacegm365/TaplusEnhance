package com.taplus.inject;

import android.graphics.Bitmap;
import android.os.Build;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Wrap Android's compressed WebP image chunks in full-canvas animation frames. */
final class AnimatedWebp implements FrameEncoder {
    private final OutputStream output;
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private final ByteArrayOutputStream still = new ByteArrayOutputStream();
    private int remaining;

    AnimatedWebp(OutputStream output, int width, int height, int count) throws IOException {
        this.output = output;
        remaining = count;
        body.write("WEBPVP8X".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        little(body, 10, 4);
        little(body, 0x12, 4); // Animation and alpha.
        little(body, width - 1, 3);
        little(body, height - 1, 3);
        body.write("ANIM".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        little(body, 6, 4);
        little(body, 0, 4);
        little(body, 0, 2);
    }

    @Override public void add(Bitmap bitmap, int delayMs) throws IOException {
        still.reset();
        Bitmap.CompressFormat format = Build.VERSION.SDK_INT >= 30 ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
        if (!bitmap.compress(format, 92, still)) throw new IOException("WebP encode failed");
        byte[] bytes = still.toByteArray();
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int alpha = -1;
        for (int p = 12; p + 8 <= bytes.length; ) {
            int type = buf.getInt(p), size = buf.getInt(p + 4);
            if (size < 0 || size > bytes.length - p - 8) break;
            int end = p + 8 + size + (size & 1);
            if (end > bytes.length) break;
            if (type == 0x48504c41) alpha = p; // ALPH
            if (type == 0x20385056 || type == 0x4c385056) { // VP8 or VP8L
                int start = alpha < 0 ? p : alpha;
                if (body.size() + 32L + end - start > 32 * 1024 * 1024) throw new IOException("Animation too large");
                body.write("ANMF".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                little(body, 16 + end - start, 4);
                little(body, 0, 6);
                little(body, bitmap.getWidth() - 1, 3);
                little(body, bitmap.getHeight() - 1, 3);
                little(body, Math.max(1, Math.min(0xffffff, delayMs)), 3);
                body.write(2); // Replace the previous frame, including transparent pixels.
                body.write(bytes, start, end - start);
                if (--remaining == 0) {
                    output.write("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    little(output, body.size(), 4);
                    body.writeTo(output);
                }
                return;
            }
            p = end;
        }
        throw new IOException("Missing WebP frame data");
    }

    private static void little(OutputStream out, int value, int length) throws IOException {
        for (int i = 0; i < length; i++) {
            out.write(value);
            value >>>= 8;
        }
    }
}
