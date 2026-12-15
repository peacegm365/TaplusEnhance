package com.taplus.inject;

import android.graphics.Bitmap;
import java.io.IOException;
import java.io.OutputStream;

/** All frames cover the full canvas. The last frame completes the stream. */
public interface FrameEncoder {
    void add(Bitmap bitmap, int delayMs) throws IOException;

    static FrameEncoder create(String format, OutputStream out, int width, int height, int count) throws IOException {
        switch (format) {
            case "apng": return new AnimatedPng(out, width, height, count);
            case "gif": return new AnimatedGif(out, width, height, count);
            case "webp": return new AnimatedWebp(out, width, height, count);
            default: throw new IllegalArgumentException("Unknown animation format");
        }
    }
}
