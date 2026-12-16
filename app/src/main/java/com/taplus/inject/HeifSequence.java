package com.taplus.inject;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.SystemClock;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Decode HEIF sequence samples in order, preserving HEVC reference frames between pictures. */
public final class HeifSequence implements Closeable {
    private final MediaExtractor extractor = new MediaExtractor();
    private MediaCodec codec;
    private boolean inputEnded;
    private boolean outputEnded;
    public long presentationTimeUs;
    public long durationUs;

    public HeifSequence(Context context, Uri uri) throws IOException {
        try {
            extractor.setDataSource(context, uri, null);
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    format = candidate;
                    break;
                }
            }
            if (format == null) throw new IOException("HEIF sequence has no video track");
            if (format.containsKey(MediaFormat.KEY_DURATION)) durationUs = format.getLong(MediaFormat.KEY_DURATION);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();
        } catch (IOException | RuntimeException error) {
            close();
            throw error;
        }
    }

    public Bitmap next() throws IOException {
        if (outputEnded) return null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long deadline = SystemClock.elapsedRealtime() + 5000;
        while (!Thread.currentThread().isInterrupted() && SystemClock.elapsedRealtime() < deadline) {
            if (!inputEnded) {
                int index = codec.dequeueInputBuffer(10000);
                if (index >= 0) {
                    ByteBuffer input = codec.getInputBuffer(index);
                    if (input == null) throw new IOException("Missing HEIF input buffer");
                    int size = extractor.readSampleData(input, 0);
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputEnded = true;
                    } else {
                        codec.queueInputBuffer(index, 0, size, extractor.getSampleTime(), 0);
                        extractor.advance();
                    }
                }
            }
            int index = codec.dequeueOutputBuffer(info, 10000);
            if (index < 0) continue;
            try {
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEnded = true;
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || info.size <= 0) {
                    if (outputEnded) return null;
                    continue;
                }
                try (Image image = codec.getOutputImage(index)) {
                    if (image == null || image.getFormat() != ImageFormat.YUV_420_888)
                        throw new IOException("HEIF decoder has no YUV frame");
                    presentationTimeUs = info.presentationTimeUs;
                    return bitmap(image, codec.getOutputFormat());
                }
            } finally { codec.releaseOutputBuffer(index, false); }
        }
        throw new IOException("HEIF frame decode timed out");
    }

    public void rewind() {
        extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        codec.flush();
        inputEnded = false;
        outputEnded = false;
    }

    private static Bitmap bitmap(Image image, MediaFormat format) throws IOException {
        Rect crop = image.getCropRect();
        if (crop.isEmpty() || (long) crop.width() * crop.height() > 16_777_216L)
            throw new IOException("Invalid HEIF canvas");
        int sample = Math.max(1, (Math.max(crop.width(), crop.height()) + 1023) / 1024);
        int width = (crop.width() + sample - 1) / sample, height = (crop.height() + sample - 1) / sample;
        int[] pixels = new int[width * height];
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yPlane = planes[0].getBuffer(), uPlane = planes[1].getBuffer(), vPlane = planes[2].getBuffer();
        boolean full = format.containsKey(MediaFormat.KEY_COLOR_RANGE)
                && format.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL;
        boolean bt709 = format.containsKey(MediaFormat.KEY_COLOR_STANDARD)
                && format.getInteger(MediaFormat.KEY_COLOR_STANDARD) == MediaFormat.COLOR_STANDARD_BT709;
        for (int y = 0; y < height; y++) {
            int row = crop.top + y * sample;
            for (int x = 0; x < width; x++) {
                int col = crop.left + x * sample;
                int luma = yPlane.get(yPlane.position() + row * planes[0].getRowStride() + col * planes[0].getPixelStride()) & 255;
                int u = (uPlane.get(uPlane.position() + row / 2 * planes[1].getRowStride() + col / 2 * planes[1].getPixelStride()) & 255) - 128;
                int v = (vPlane.get(vPlane.position() + row / 2 * planes[2].getRowStride() + col / 2 * planes[2].getPixelStride()) & 255) - 128;
                int base = full ? 256 * luma : 298 * Math.max(0, luma - 16);
                int r = (base + (bt709 ? (full ? 403 : 459) : (full ? 359 : 409)) * v + 128) >> 8;
                int g = (base - (bt709 ? (full ? 48 : 55) : (full ? 88 : 100)) * u
                        - (bt709 ? (full ? 120 : 136) : (full ? 183 : 208)) * v + 128) >> 8;
                int b = (base + (bt709 ? (full ? 475 : 541) : (full ? 454 : 516)) * u + 128) >> 8;
                pixels[y * width + x] = 0xff000000 | clamp(r) << 16 | clamp(g) << 8 | clamp(b);
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    private static int clamp(int value) { return Math.max(0, Math.min(255, value)); }

    @Override public void close() {
        if (codec != null) { codec.release(); codec = null; }
        extractor.release();
    }
}
