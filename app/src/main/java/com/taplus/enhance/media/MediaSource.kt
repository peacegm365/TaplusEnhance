package com.taplus.enhance.media

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.taplus.enhance.model.MediaCapture

internal object MediaSource {
    fun read(context: Context, uri: Uri, fallbackMime: String? = null): MediaCapture? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty()) return null
        return runCatching {
            val resolver = context.contentResolver
            val mime = (resolver.getType(uri) ?: fallbackMime)?.substringBefore(';')?.trim()?.lowercase()
                ?.takeUnless { it.isBlank() || '*' in it } ?: "application/octet-stream"
            val descriptor = resolver.openAssetFileDescriptor(uri, "r") ?: return null
            descriptor.use { if (it.length == 0L) return null }
            val name = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()
            MediaCapture(uri.toString(), mime, name?.takeIf(String::isNotBlank) ?: "原文件",
                video = mime.startsWith("video/"), animated = mime == "image/gif" || mime == "image/x-targa-gif")
                .resolveImageFrames(context)
        }.getOrNull()
    }

    fun chooser(media: MediaCapture): Intent? {
        val uri = Uri.parse(media.uri)
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty()) return null
        val send = Intent(Intent.ACTION_SEND).apply {
            type = media.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(media.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, if (media.video) "分享视频" else "分享文件")
    }
}
