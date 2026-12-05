package com.taplus.enhance.hooks

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import com.taplus.enhance.popup.MediaCapture
import com.taplus.enhance.popup.SheetBus
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/**
 * Receives real files captured by the re-packed AES bridge (which runs inside the
 * target app and can read its private files), exposes them to the media tab and as
 * a shareable file bubble, and shares them through the system sheet.
 */
object MediaCaptureHook {
    private const val ACTION = "com.taplus.enhance.MEDIA_CAPTURED"
    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true
        L.i("Media", "capture hook installed (receiver via app context)")
    }

    /** Register the receiver on the real app context. Called early from ModuleEntry. */
    fun register(ctx: Context) {
        if (registered) return
        registered = true
        val app = ctx.applicationContext ?: ctx
        try {
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val uri = intent.getStringExtra("uri") ?: return
                    val mime = intent.getStringExtra("mime") ?: "application/octet-stream"
                    val name = intent.getStringExtra("fileName") ?: "文件"
                    val video = intent.getBooleanExtra("isVideo", false)
                    L.i("Media", "captured file: $name ($mime) video=$video")
                    val media = MediaCapture(uri, mime, name, video, isAnimated(mime))
                    SheetBus.model.media = media
                }
            }, IntentFilter(ACTION))
            L.i("Media", "receiver registered for $ACTION")
        } catch (t: Throwable) {
            L.w("Media", "register failed: ${t.javaClass.simpleName}")
        }
    }

    @Volatile private var registered = false

    fun isAnimated(mime: String): Boolean =
        mime.startsWith("video/") || mime == "image/gif" || mime == "image/webp" ||
            mime == "image/apng" || mime == "image/x-targa-gif"

    /** Share the captured media through the systemchooser. */
    fun share(context: Context, media: MediaCapture) {
        val uri = runCatching { Uri.parse(media.uri) }.getOrNull() ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = media.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, if (media.video) "分享视频" else "分享文件")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
            .onFailure { L.w("Media", "share failed: ${it.javaClass.simpleName}") }
    }
}