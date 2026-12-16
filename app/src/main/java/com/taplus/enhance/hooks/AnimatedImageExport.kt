package com.taplus.enhance.hooks

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import com.taplus.inject.FrameEncoder
import com.taplus.inject.ImageFormat
import com.taplus.inject.MotionPhoto
import android.os.Build
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.provider.MediaStore
import com.taplus.enhance.popup.MediaCapture
import com.taplus.enhance.ui.ShareCache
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
            "data" -> uri.takeIf { raw.length <= LIMIT * 4 / 3 && raw.substringBefore(',').matches(Regex("data:image/(gif|webp|png|apng|jpeg|avif|heic|heif|jxl);base64", RegexOption.IGNORE_CASE)) }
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

    class Preview(val file: File, val format: String) {
        val media = MediaCapture(Uri.fromFile(file).toString(), "image/$format", "Taplus.$format", video = false, animated = true)
    }

    /** Keep standard formats intact, even when Android can only preview their first frame. */
    fun pickedMedia(ctx: Context, source: Uri): MediaCapture? = withSource(ctx, source) { file ->
        val motion = MotionPhoto.read(file)
        if (motion != null) {
            val primary = requireNotNull(ImageFormat.read(file))
            val primaryName = "Taplus_live_photo.${primary.extension}"
            val primaryUri = ShareCache.stageCapture(ctx, primary.extension, primaryName) { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            val primaryImage = MediaCapture(primaryUri.toString(),
                if (primary.extension == "jpg") "image/jpeg" else "image/${primary.extension}", primaryName, false, false)
            val name = "Taplus_live_photo.${motion.extension}"
            val uri = ShareCache.stageCapture(ctx, motion.extension, name) { motion.copy(file, it) }
            return@withSource MediaCapture(uri.toString(),
                if (motion.extension == "mov") "video/quicktime" else "video/mp4", name, video = true, animated = false,
                motionPhotoImage = primaryImage)
        }
        val format = ImageFormat.read(file)
        val ext = format?.extension ?: stillImageExtension(file) ?: if (isMp4Video(file)) "mp4" else return@withSource null
        val mime = when (ext) {
            "mp4" -> "video/mp4"
            "jpg", "jpeg" -> "image/jpeg"
            "wxgf" -> "application/octet-stream"
            else -> "image/$ext"
        }
        val uri = ShareCache.stageCapture(ctx, ext, "Taplus.$ext") { out -> file.inputStream().use { it.copyTo(out) } }
        MediaCapture(uri.toString(), mime, "Taplus.$ext", video = ext == "mp4", animated = format?.animated == true)
            .resolveJxlFrames(ctx)
    }

    fun preview(ctx: Context, frames: ViewGifCapture.Frames): Preview? = runCatching {
        val format = "gif"
        val file = File.createTempFile("taplus_preview_", ".$format", ctx.cacheDir)
        var keep = false
        try {
            file.outputStream().buffered().use { output ->
                val framesOut = FrameEncoder.create(format, output, frames.width, frames.height, frames.pixels.size)
                val bitmap = Bitmap.createBitmap(frames.width, frames.height, Bitmap.Config.ARGB_8888)
                try {
                    frames.pixels.forEachIndexed { index, pixels ->
                        bitmap.setPixels(pixels, 0, frames.width, 0, 0, frames.width, frames.height)
                        framesOut.add(bitmap, frames.delays[index])
                    }
                } finally { bitmap.recycle() }
            }
            Preview(file, format).also { keep = true }
        } finally {
            if (!keep) file.delete()
        }
    }.onFailure { L.w("AnimatedImage", "sampled animation unavailable: $it") }.getOrNull()

    // Export only the file chosen at tap time. A failed save must never publish the source instead.
    fun exportMotion(ctx: Context, file: MediaCapture?, guide: ViewGifCapture.GuideAnimation?,
                     sampled: Preview?, share: Boolean): Export? {
        if (file != null) return saveOriginal(ctx, file)
        if (sampled != null && guide == null) {
            return runCatching {
                val write: (java.io.OutputStream) -> Unit = { out -> sampled.file.inputStream().use { copy(it, out) } }
                if (share) ShareCache.stageCapture(ctx, sampled.format, sampled.media.name, write).let { Export(it, sampled.media.mime, true) }
                else publish(ctx, sampled.format, sampled.media.mime, true, write)
            }.onFailure { L.w("AnimatedImage", "sampled animation export failed: $it") }.getOrNull()
        }
        val asset = guide?.assetName ?: return null
        return runCatching {
            val original: (java.io.OutputStream) -> Unit = { output -> ctx.assets.open(asset).use { copy(it, output) } }
            if (share) ShareCache.stageCapture(ctx, "json", asset, original).let { Export(it, "application/json", true) }
            else publish(ctx, "json", "application/json", true, original)
        }.onFailure { L.w("AnimatedImage", "guide JSON export failed: $it") }.getOrNull()
    }

    fun saveOriginal(ctx: Context, media: MediaCapture): Export? = runCatching {
        val extension = if (media.vector) "json" else media.name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,12}")) }
            ?: android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(media.mime)
            ?: if (media.video) "mp4" else "bin"
        val uri = Uri.parse(media.uri)
        // The host keeps the original in its own private cache. Only outbound shares need a grant.
        if (uri.scheme != "content" && ShareCache.localFile(ctx, uri) == null) return@runCatching null
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            publish(ctx, extension, media.mime, media.animated) { output -> copy(input, output) }
        }
    }.onFailure { L.w("AnimatedImage", "media save failed: ${it.javaClass.simpleName}") }.getOrNull()

    private fun publish(ctx: Context, ext: String, mime: String, animated: Boolean,
                        write: (java.io.OutputStream) -> Unit): Export? {
        val resolver = ctx.contentResolver
        val (collection, directory) = when {
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies/Taplus"
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/Taplus"
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Download/Taplus"
        }
        // MediaProvider rejects image/apng on devices without an APNG mapping. PNG is the
        // container for the same animation bytes. Keep the APNG MIME for clipboard and sharing.
        val usePng = mime == "image/apng" && android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension("apng") != mime
        val suffix = if (usePng) "png" else ext
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Taplus_${System.currentTimeMillis()}.$suffix")
            put(MediaStore.MediaColumns.MIME_TYPE, if (usePng) "image/png" else mime)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            checkNotNull(resolver.openOutputStream(uri)).buffered().use(write)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) > 0)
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
        return android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(options.outMimeType)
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
            if (n < 0) {
                check(total > 0)
                return
            }
            total += n
            check(total <= LIMIT && SystemClock.elapsedRealtime() < deadline)
            output.write(buffer, 0, n)
        }
    }
}
