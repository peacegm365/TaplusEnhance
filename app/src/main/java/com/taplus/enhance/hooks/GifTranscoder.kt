package com.taplus.enhance.hooks

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Movie
import com.taplus.inject.FrameEncoder
import java.io.OutputStream

/** WXGF is decoded in WeChat by MMWXGFJNI. The bridge supplies the full GIF, including frame delays. */
@Suppress("DEPRECATION")
internal object GifTranscoder {
    fun write(bytes: ByteArray, output: OutputStream, format: String) {
        val delays = delays(bytes)
        if (format == "gif") {
            output.write(bytes)
            return
        }
        val movie = requireNotNull(Movie.decodeByteArray(bytes, 0, bytes.size))
        val w = movie.width()
        val h = movie.height()
        require(w > 0 && h > 0 && w.toLong() * h <= 4_194_304L)
        val encoder = FrameEncoder.create(format, output, w, h, delays.size)
        val frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(frame)
            var time = 0
            for (delay in delays) {
                frame.eraseColor(0)
                movie.setTime(time + delay / 2)
                movie.draw(canvas, 0f, 0f)
                encoder.add(frame, delay)
                time += delay
            }
        } finally {
            frame.recycle()
        }
    }

    // Walk length-delimited GIF blocks, so bytes in an LZW stream cannot look like frame markers.
    private fun delays(data: ByteArray): List<Int> {
        require(data.size >= 13 && String(data, 0, 3, Charsets.US_ASCII) == "GIF")
        var pos = 13
        fun byte() = data[pos++].toInt() and 255
        fun palette(flags: Int) { if (flags and 128 != 0) pos += 6 shl (flags and 7) }
        fun skipBlocks() {
            while (true) {
                val size = byte()
                if (size == 0) break
                pos += size
            }
        }
        palette(data[10].toInt())
        val result = mutableListOf<Int>()
        var delay = 100
        while (pos < data.size) {
            when (byte()) {
                0x21 -> if (byte() == 0xf9) {
                    require(byte() == 4)
                    pos++
                    delay = ((byte() or (byte() shl 8)) * 10).takeIf { it >= 20 } ?: 100
                    pos += 2
                } else skipBlocks()
                0x2c -> {
                    pos += 8
                    palette(byte())
                    pos++
                    skipBlocks()
                    result += delay
                    delay = 100
                }
                0x3b -> break
                else -> error("Invalid GIF block")
            }
        }
        require(result.isNotEmpty())
        return result
    }
}
