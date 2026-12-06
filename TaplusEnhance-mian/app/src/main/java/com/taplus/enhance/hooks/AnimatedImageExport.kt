package com.taplus.enhance.hooks

import android.content.ContentValues
import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.provider.MediaStore
import com.taplus.enhance.util.L
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/** Export the encoded image or video, not the Bitmap the host uses for preview. */
internal object AnimatedImageExport {
    data class Export(val uri: Uri, val mime: String, val animated: Boolean)
    private const val LIMIT = 32L * 1024 * 1024

    fun source(raw: String): Uri? {
        val uri = Uri.parse(if (raw.startsWith("//")) "https:$raw" else raw)
        return when (uri.scheme) {
            "data" -> uri.takeIf { raw.length <= LIMIT * 4 / 3 && raw.substringBefore(',').matches(Regex("data:image/(gif|webp|png|apng|jpeg);base64", RegexOption.IGNORE_CASE)) }
            "content" -> uri.takeIf { !it.authority.isNullOrEmpty() }
            "https", "http" -> uri.takeIf { !it.host.isNullOrEmpty() && it.userInfo == null }
            else -> null
        }
    }

    private fun <T> withSource(ctx: Context, source: Uri, read: (File) -> T?): T? = runCatching {
        val file = File.createTempFile("taplus_anim_", ".tmp", ctx.cacheDir)
        try {
            if (source.scheme == "data") {
                val encoded = source.toString().substringAfter(',', "")
                android.util.Base64InputStream(encoded.byteInputStream(), android.util.Base64.DEFAULT).use { input ->
                    file.outputStream().use { copy(input, it) }
                }
            } else if (source.scheme == "content") {
                (ctx.contentResolver.openInputStream(source) ?: return null).use { input ->
                    file.outputStream().use { copy(input, it) }
                }
            } else {
                val connection = URL(source.toString()).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = 3500
                    connection.readTimeout = 3500
                    if (connection.responseCode !in 200..299 || connection.contentLengthLong > LIMIT) return null
                    connection.inputStream.use { input -> file.outputStream().use { copy(input, it) } }
                } finally {
                    connection.disconnect()
                }
            }
            read(file)
        } finally {
            file.delete()
        }
    }.onFailure { L.w("AnimatedImage", "original unavailable: ${it.javaClass.simpleName}") }.getOrNull()

    fun export(ctx: Context, source: Uri): Export? = withSource(ctx, source) { file ->
        val animation = animationExtension(file)
        val ext = animation ?: stillImageExtension(file) ?: if (isMp4Video(file)) "mp4" else return@withSource null
        save(ctx, ext, animation != null) { out -> file.inputStream().use { it.copyTo(out) } }
    }

    class Preview(val file: File, val extension: String, val drawable: AnimatedImageDrawable, val sampled: Boolean = false)

    fun preview(ctx: Context, frames: ViewGifCapture.Frames): Preview? = samplePreview(ctx) { file ->
        file.outputStream().buffered().use { GifFrames.write(it, frames.width, frames.height, frames.pixels, frames.delays) }
    }

    private fun samplePreview(ctx: Context, write: (File) -> Unit): Preview? = runCatching {
        val file = File.createTempFile("taplus_preview_", ".gif", ctx.cacheDir)
        var keep = false
        try {
            write(file)
            val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { _, info, _ ->
                require(info.size.width in 1..240 && info.size.height in 1..240)
            } as? AnimatedImageDrawable
                ?: return@runCatching null
            Preview(file, "gif", drawable, sampled = true).also { keep = true }
        } finally {
            if (!keep) file.delete()
        }
    }.onFailure { L.w("AnimatedImage", "sampled GIF unavailable: $it") }.getOrNull()

    fun preview(ctx: Context, source: Uri): Preview? {
        if (Build.VERSION.SDK_INT < 28) return null
        return withSource(ctx, source) { file ->
            val ext = animationExtension(file) ?: return@withSource null
            val copy = File.createTempFile("taplus_preview_", ".tmp", ctx.cacheDir)
            var keep = false
            try {
                file.copyTo(copy, overwrite = true)
                val image = ImageDecoder.decodeDrawable(ImageDecoder.createSource(copy)) { decoder, info, _ ->
                    val sample = (maxOf(info.size.width, info.size.height) - 1) / 1024 + 1
                    if (sample > 1) decoder.setTargetSampleSize(sample)
                } as? AnimatedImageDrawable ?: return@withSource null
                Preview(copy, ext, image).also { keep = true }
            } finally {
                if (!keep) copy.delete()
            }
        }
    }

    fun export(ctx: Context, preview: Preview): Export? = runCatching {
        preview.file.inputStream().use { input -> save(ctx, preview.extension, true) { input.copyTo(it) } }
    }.onFailure { L.w("AnimatedImage", "preview export failed: ${it.javaClass.simpleName}") }.getOrNull()

    private fun save(ctx: Context, ext: String, animated: Boolean, write: (java.io.OutputStream) -> Unit): Export? {
        val video = ext == "mp4"
        val mime = when (ext) {
            "mp4" -> "video/mp4"
            "apng" -> "image/png"
            "jpg" -> "image/jpeg"
            else -> "image/$ext"
        }
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Taplus_${System.currentTimeMillis()}.$ext")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, if (video) "Movies/Taplus" else "Pictures/Taplus")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            checkNotNull(resolver.openOutputStream(uri)).buffered().use(write)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            }
            Export(uri, mime, animated)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun stillImageExtension(file: File): String? {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        return when (options.outMimeType) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> null
        }
    }

    private fun isMp4Video(file: File): Boolean {
        val mp4 = RandomAccessFile(file, "r").use {
            if (it.length() < 16) false else {
                val size = it.readInt()
                it.readInt() == 0x66747970 && size >= 16 && size <= it.length() &&
                    it.readInt() != 0x71742020 // QuickTime is not MP4.
            }
        }
        if (!mp4) return false
        val probe = MediaMetadataRetriever()
        return try {
            probe.setDataSource(file.absolutePath)
            probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" &&
                probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) == "video/mp4"
        } finally {
            probe.release()
        }
    }

    private fun copy(input: java.io.InputStream, output: java.io.OutputStream) {
        val deadline = SystemClock.elapsedRealtime() + 8000
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            total += n
            check(total <= LIMIT && SystemClock.elapsedRealtime() < deadline)
            output.write(buffer, 0, n)
        }
    }

    internal fun animationExtension(file: File): String? = RandomAccessFile(file, "r").use { input ->
        if (input.length() < 13) return null
        val header = ByteArray(12).also(input::readFully)
        val signature = String(header, Charsets.US_ASCII)
        if (signature.startsWith("GIF87a") || signature.startsWith("GIF89a")) return "gif"
        if (signature.startsWith("RIFF") && signature.endsWith("WEBP") && input.length() >= 30) {
            return if (input.readInt() == 0x56503858 && input.readInt() == 0x0a000000 &&
                input.readUnsignedByte() and 2 != 0) "webp" else null
        }
        input.seek(0)
        if (input.readLong() != 0x89504e470d0a1a0aUL.toLong()) return null
        while (input.length() - input.filePointer >= 12) {
            val length = input.readInt().toLong() and 0xffffffffL
            val type = input.readInt()
            val next = input.filePointer + length + 4 // includes CRC
            if (next > input.length() || type == 0x49444154) return null // Valid APNG declares acTL before IDAT.
            if (type == 0x6163544c && length == 8L) return if (input.readInt() > 0) "apng" else null
            input.seek(next)
        }
        null
    }
}