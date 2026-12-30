package com.taplus.enhance.model

import android.content.Context
import android.net.Uri
import java.io.DataInputStream

/** 长按抓到的原文件（视频/动图/文档），由重打包的 AES Bridge 导出后回传。 */
data class MediaCapture(
    val uri: String,
    val mime: String,
    val name: String,
    val video: Boolean,
    val animated: Boolean,
    val previewGif: ByteArray? = null,
    val vectorPreviewUri: String? = null,
    val motionPhotoImage: MediaCapture? = null,
) {
    val vectorPreviewOnly: Boolean get() = mime == "application/vnd.taplus.vector-preview"
    val stillImage: Boolean get() = !animated && !video &&
        (mime.startsWith("image/") || vectorPreviewUri != null || vectorPreviewOnly)
    val wxgf: Boolean get() = name.endsWith(".wxgf", ignoreCase = true)
    /** Lottie/bodymovin JSON is rendered by the portal's player. */
    val vector: Boolean get() = animated && mime.equals("application/json", ignoreCase = true)

    internal fun resolveImageFrames(context: Context): MediaCapture {
        if (mime != "image/gif" && mime != "image/x-targa-gif" && mime != "image/jxl") return this
        val motion = runCatching {
            context.contentResolver.openInputStream(Uri.parse(uri))?.use { input ->
                if (mime == "image/jxl") {
                    com.awxkee.jxlcoder.JxlAnimatedImage(input.readBytes()).use { it.numberOfFrames > 1 }
                } else {
                    hasMultipleGifFrames(DataInputStream(input.buffered()))
                }
            }
        }.getOrNull() ?: return this
        return if (motion == animated) this else copy(animated = motion)
    }
}

// Skip color tables and sub-blocks: a comma inside compressed data is not a frame.
private fun hasMultipleGifFrames(input: DataInputStream): Boolean {
    val header = ByteArray(6).also(input::readFully).toString(Charsets.US_ASCII)
    if (header != "GIF87a" && header != "GIF89a") return false
    fun skip(size: Int) = input.skipBytes(size) == size
    fun skipPalette(flags: Int) = flags and 0x80 == 0 || skip(6 shl (flags and 7))
    if (!skip(4)) return false
    val flags = input.readUnsignedByte()
    if (!skip(2) || !skipPalette(flags)) return false
    var frames = 0
    while (true) {
        val block = input.read()
        when (block) {
            0x21 -> if (!skip(1)) return false // Extension label
            0x2c -> if (!skip(8) || !skipPalette(input.readUnsignedByte()) || !skip(1)) return false
            else -> return false
        }
        var size = input.read()
        if (block == 0x2c && size == 0) return false
        while (size > 0) {
            if (!skip(size)) return false
            size = input.read()
        }
        if (size < 0) return false
        if (block == 0x2c && ++frames == 2) return true
    }
}
