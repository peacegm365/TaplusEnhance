package com.taplus.enhance.hooks

import java.io.OutputStream

/** Bounded, indexed GIF encoder for the small frames sampled from a View. */
internal object GifFrames {
    fun indexed(pixels: IntArray): ByteArray = ByteArray(pixels.size) { i ->
        val color = pixels[i]
        fun level(shift: Int) = ((color ushr shift and 255) + 25) / 51
        (if (color ushr 24 < 128) 255 else level(16) * 36 + level(8) * 6 + level(0)).toByte()
    }

    fun write(out: OutputStream, width: Int, height: Int, frames: List<ByteArray>, delays: List<Int>) {
        fun byte(n: Int) = out.write(n)
        fun word(n: Int) { byte(n); byte(n shr 8) }
        fun text(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        text("GIF89a")
        word(width); word(height); byte(0xf7); byte(255); byte(0)
        for (i in 0..255) {
            byte((i / 36).coerceAtMost(5) * 51)
            byte(i / 6 % 6 * 51)
            byte(i % 6 * 51)
        }
        byte(0x21); byte(0xff); byte(11); text("NETSCAPE2.0")
        byte(3); byte(1); word(0); byte(0)
        frames.forEachIndexed { frame, pixels ->
            byte(0x21); byte(0xf9); byte(4); byte(9) // Restore background, transparent index.
            word(((delays[frame] + 5) / 10).coerceIn(1, 65535)); byte(255); byte(0)
            byte(0x2c); word(0); word(0); word(width); word(height); byte(0); byte(8)
            val block = ByteArray(255)
            var size = 0
            var bits = 0
            var accumulator = 0
            fun flush() { if (size != 0) { byte(size); out.write(block, 0, size); size = 0 } }
            fun push(value: Int) { block[size++] = value.toByte(); if (size == block.size) flush() }
            fun code(value: Int) {
                accumulator = accumulator or (value shl bits)
                bits += 9
                while (bits >= 8) { push(accumulator); accumulator = accumulator ushr 8; bits -= 8 }
            }
            // Periodic clears keep literal codes at nine bits without a growing dictionary.
            pixels.forEachIndexed { i, color ->
                if (i % 250 == 0) code(256)
                code(color.toInt() and 255)
            }
            code(257)
            if (bits != 0) push(accumulator)
            flush(); byte(0)
        }
        byte(0x3b)
    }
}
