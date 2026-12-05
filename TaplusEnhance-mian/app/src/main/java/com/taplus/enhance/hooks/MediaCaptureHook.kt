package com.taplus.enhance.hooks

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import com.taplus.enhance.popup.MediaCapture
import com.taplus.enhance.popup.MediaSource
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
    @Synchronized
    fun register(ctx: Context) {
        if (registered) return
        val app = ctx.applicationContext ?: ctx
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val uri = intent.getStringExtra("uri") ?: return
                    val mime = intent.getStringExtra("mime") ?: "application/octet-stream"
                    val name = intent.getStringExtra("fileName") ?: "文件"
                    val video = intent.getBooleanExtra("isVideo", false)
                    L.i("Media", "captured file: $name ($mime) video=$video")
                    val media = MediaCapture(uri, mime, name, video, isAnimated(mime))
                    SheetBus.model.media = media
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, IntentFilter(ACTION), Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(receiver, IntentFilter(ACTION))
            }
            registered = true
            L.i("Media", "receiver registered for $ACTION")
        } catch (t: Throwable) {
            L.w("Media", "register failed: ${t.javaClass.simpleName}")
        }
    }

    @Volatile private var registered = false

    fun isAnimated(mime: String): Boolean =
        mime.startsWith("video/") || mime == "image/gif" || mime == "image/webp" ||
            mime == "image/apng" || mime == "image/x-targa-gif"

    /** Read metadata only for an original URI supplied by the host's pick result. */
    internal fun fromHostSource(context: Context, uri: Uri): MediaCapture? =
        MediaSource.read(context, uri)?.takeUnless { it.mime.startsWith("image/") && !it.animated }

    /** Share the original content URI through the system chooser. */
    fun share(context: Context, media: MediaCapture) {
        val chooser = MediaSource.chooser(media) ?: return
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
            .onFailure { L.w("Media", "share failed: ${it.javaClass.simpleName}") }
    }
}