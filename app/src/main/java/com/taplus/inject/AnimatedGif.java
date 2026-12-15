package com.taplus.inject;

import android.graphics.Bitmap;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/** Full-canvas GIF89a with a local palette per frame and transparent background. */
final class AnimatedGif implements FrameEncoder {
    private final DataOutputStream out;
    private final int width, height;
    private int remaining, remainderMs;
    private final int[] pixels;
    private final int[] red = new int[256], green = new int[256], blue = new int[256], counts = new int[256];
    private final int[] keys = new int[8192], codes = new int[8192];
    private final byte[] block = new byte[255];
    private int size, bits, bitCount;

    AnimatedGif(OutputStream stream, int width, int height, int count) throws IOException {
        this.width = width;
        this.height = height;
        remaining = count;
        pixels = new int[width * height];
        out = new DataOutputStream(stream);
        out.writeBytes("GIF89a");
        word(width);
        word(height);
        out.write(0x70);
        word(0);
        out.writeBytes("\u0021\u00ff\013NETSCAPE2.0\003\001\000\000\000");
    }

    @Override public void add(Bitmap frame, int delayMs) throws IOException {
        frame.getPixels(pixels, 0, width, 0, 0, width, height);
        Arrays.fill(counts, 0);
        Arrays.fill(red, 0);
        Arrays.fill(green, 0);
        Arrays.fill(blue, 0);
        // Reserve index zero for transparency. Average the actual colours in each 6x7x6 bin.
        for (int i = 0; i < pixels.length; i++) {
            int c = pixels[i];
            if ((c >>> 24) < 128) { pixels[i] = 0; continue; }
            int r = (c >>> 16) & 255, g = (c >>> 8) & 255, b = c & 255;
            int index = 1 + ((r * 6 >> 8) * 7 + (g * 7 >> 8)) * 6 + (b * 6 >> 8);
            pixels[i] = index;
            counts[index]++;
            red[index] += r;
            green[index] += g;
            blue[index] += b;
        }
        out.writeBytes("!\371\004\011"); // Restore background, transparent index 0.
        int ms = Math.max(10, delayMs + remainderMs);
        int ticks = Math.min(65535, (ms + 5) / 10);
        remainderMs = ms - ticks * 10;
        word(ticks);
        word(0);
        out.write(',');
        out.writeInt(0);
        word(width);
        word(height);
        out.write(0x87);
        for (int i = 0; i < 256; i++) {
            int n = Math.max(1, counts[i]);
            out.write(red[i] / n);
            out.write(green[i] / n);
            out.write(blue[i] / n);
        }
        writeIndices();
        if (--remaining == 0) out.write(';');
        if (out.size() > 32 * 1024 * 1024) throw new IOException("Animation too large");
    }

    private void word(int value) throws IOException {
        out.write(value);
        out.write(value >>> 8);
    }

    // GIF LZW codes are packed least significant bit first into 255-byte sub-blocks.
    private void writeIndices() throws IOException {
        out.write(8);
        int next = 258, width = 9, prefix = pixels[0];
        Arrays.fill(keys, -1);
        code(256, width);
        for (int i = 1; i < pixels.length; i++) {
            int key = (prefix << 8) | pixels[i];
            int slot = (key * 0x9e3779b9) >>> 19;
            while (keys[slot] != -1 && keys[slot] != key) slot = (slot + 1) & 8191;
            if (keys[slot] == key) {
                prefix = codes[slot];
                continue;
            }
            code(prefix, width);
            if (next == (1 << width) && width < 12) width++;
            if (next < 4096) {
                keys[slot] = key;
                codes[slot] = next++;
            } else {
                code(256, width);
                Arrays.fill(keys, -1);
                next = 258;
                width = 9;
            }
            prefix = pixels[i];
        }
        code(prefix, width);
        if (next == (1 << width) && width < 12) width++;
        code(257, width);
        if (bitCount > 0) code(0, 8 - bitCount);
        if (size > 0) flushBlock();
        out.write(0);
    }

    private void code(int value, int length) throws IOException {
        bits |= value << bitCount;
        bitCount += length;
        while (bitCount >= 8) {
            block[size++] = (byte) bits;
            if (size == block.length) flushBlock();
            bits >>>= 8;
            bitCount -= 8;
        }
    }

    private void flushBlock() throws IOException {
        out.write(size);
        out.write(block, 0, size);
        size = 0;
    }
}
