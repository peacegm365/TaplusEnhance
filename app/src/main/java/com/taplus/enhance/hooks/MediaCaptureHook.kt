package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.taplus.enhance.model.MediaCapture
import com.taplus.enhance.media.MediaSource
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import java.io.DataInputStream
import com.taplus.enhance.storage.ShareCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Receives real files captured by the re-packed AES bridge (which runs inside the
 * target app and can read its private files), exposes them to the media tab and as
 * a shareable file bubble, and shares them through the system sheet.
 */
object MediaCaptureHook {
    private const val ACTION = "com.taplus.enhance.MEDIA_CAPTURED"
    /** 客户端开始抓取动图时先发这个，弹窗才能立刻显示“动图”页和加载中。 */
    private const val ACTION_CAPTURING = "com.taplus.enhance.MEDIA_CAPTURING"
    private const val ACTION_FINISHED = "com.taplus.enhance.MEDIA_CAPTURE_FINISHED"
    /** 唤醒传送门时抓到的控件树，以及弹窗挑完控件后回传的图片。 */
    private const val ACTION_LAYOUT = "com.taplus.enhance.LAYOUT_CAPTURED"
    internal const val PICK_ID = "taplus_media_pick"
    internal const val PICK_BOUNDS = "taplus_media_bounds"
    internal const val WEB_PREVIEW = "taplus_web_preview"
    internal const val X_MEDIA = "taplus_x_media"
    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        cl.cls("com.miui.contentextension.App")?.method("onCreate")?.let { method ->
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                (chain.getThisObject() as? Context)?.let { if (!com.taplus.enhance.runtime.Runtime.retired) register(it) }
                result
            }
        }
        installed = true
        L.i("Media", "capture hook installed (receiver via app context)")
    }

    /** Register the receiver on the real app context. Called early from ModuleEntry. */
    @Synchronized
    fun register(ctx: Context, strict: Boolean = false) {
        if (registration != null) return
        val app = ctx.applicationContext ?: ctx
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val pick = intent.getStringExtra(PICK_ID) ?: return
                    if (intent.action == ACTION_CAPTURING) {
                        markCapturing(pick)
                        PopupHook.onCaptureStarted(pick)
                        return
                    }
                    if (intent.action == ACTION_FINISHED) {
                        if (synchronized(pending) { pending.remove(pick) } != null) PopupHook.onCaptureStarted(pick)
                        return
                    }
                    if (intent.action == ACTION_LAYOUT) {
                        val raw = intent.getStringExtra("layout").orEmpty()
                        val pkg = intent.getStringExtra("package")
                        android.util.Log.i("TaplusMediaRoute", "$pick layout received chars=${raw.length}")
                        rememberLayout(pick, pkg, raw)
                        if (PortalIntentBall.isVisible()) PortalIntentBall.updateLayout(pick, PopupHook.layoutNodes(raw))
                        if (shortcutLayout?.let { it.pick == pick && it.packageName == pkg } == true) finishShortcutLayout(pick)
                        PopupHook.onLayout(pick, pkg, raw)
                        return
                    }

                    val transfer = intent.extras?.getBinder("transfer") ?: return
                    val mime = intent.getStringExtra("mime") ?: return
                    val name = intent.getStringExtra("fileName") ?: return
                    val video = mime.startsWith("video/")
                    val animated = !video && (intent.getBooleanExtra("isAnimated", isAnimated(mime)) ||
                        (mime == "application/json" && name == "Taplus_animation.json"))
                    val broadcast = goAsync()
                    CoroutineScope(Dispatchers.Main).launch {
                        try {
                            val media = withContext(Dispatchers.IO) {
                                receiveCapture(context, transfer, mime, name, video, animated, intent.getStringExtra("primaryMime"))
                            }
                            if (media != null) accept(pick, media)
                            else if (synchronized(pending) { pending.remove(pick) } != null) PopupHook.onCaptureStarted(pick)
                        } finally {
                            broadcast.finish()
                        }
                    }
                }
            }
            val filter = IntentFilter(ACTION).apply {
                addAction(ACTION_CAPTURING); addAction(ACTION_FINISHED); addAction(ACTION_LAYOUT)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(receiver, filter)
            }
            registration = app to receiver
            L.i("Media", "receiver registered for $ACTION")
        } catch (t: Throwable) {
            if (strict) throw t
            L.w("Media", "register failed: ${t.javaClass.simpleName}")
        }
    }

    private fun receiveCapture(
        context: Context, transfer: IBinder, mime: String, name: String, video: Boolean, animated: Boolean, primaryMime: String?,
    ): MediaCapture? = runCatching {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            request.writeInterfaceToken("com.taplus.enhance.CaptureTransfer")
            if (!transfer.transact(IBinder.FIRST_CALL_TRANSACTION, request, reply, 0)) return null
            reply.readException()
            ParcelFileDescriptor.CREATOR.createFromParcel(reply).use { original ->
                val preview = if (reply.readInt() != 0) ParcelFileDescriptor.CREATOR.createFromParcel(reply) else null
                preview.use {
                    val size = original.statSize
                    if (size !in 1..(32L * 1024 * 1024)) return null
                    val suffix = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,12}")) }
                        ?: android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
                    val uri = ShareCache.stageCapture(context, suffix, name) { out ->
                        ParcelFileDescriptor.AutoCloseInputStream(original.dup()).use { input ->
                            val buffer = ByteArray(8192)
                            var remaining = size
                            while (remaining > 0) {
                                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                if (count < 0) throw java.io.EOFException("Incomplete media capture")
                                out.write(buffer, 0, count)
                                remaining -= count
                            }
                        }
                    }
                    var capturedUri = uri.toString()
                    var capturedMime = mime
                    var capturedName = name
                    var capturedVideo = video
                    var capturedAnimated = animated
                    var primaryImage: MediaCapture? = null
                    if (video && primaryMime?.startsWith("image/") == true && preview != null &&
                        preview.statSize in 1..(32L * 1024 * 1024)) {
                        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(primaryMime) ?: "jpg"
                        val primaryName = "Taplus_live_photo.$ext"
                        val primaryUri = ShareCache.stageCapture(context, ext, primaryName) { out ->
                            ParcelFileDescriptor.AutoCloseInputStream(preview.dup()).use { it.copyTo(out) }
                        }
                        primaryImage = MediaCapture(primaryUri.toString(), primaryMime, primaryName, false, false)
                    }
                    if (!video) {
                        val sourceFile = ShareCache.localFile(context, uri)
                        val motion = runCatching { sourceFile?.let(com.taplus.inject.MotionPhoto::read) }.getOrNull()
                        if (sourceFile != null && motion != null) {
                            capturedName = "Taplus_live_photo.${motion.extension}"
                            capturedMime = if (motion.extension == "mov") "video/quicktime" else "video/mp4"
                            capturedUri = ShareCache.stageCapture(context, motion.extension, capturedName) { out ->
                                motion.copy(sourceFile, out)
                            }.toString()
                            capturedVideo = true
                            capturedAnimated = false
                            primaryImage = MediaCapture(uri.toString(), mime, name, false, false)
                            L.i("Media", "embedded motion photo extracted as ${motion.extension} bytes=${motion.length}")
                        }
                    }
                    val vectorPreview = mime == "application/vnd.android.vector+xml"
                    val vectorPreviewUri = if (vectorPreview && preview != null &&
                        preview.statSize in 1..(32L * 1024 * 1024)) runCatching {
                        ShareCache.stageCapture(context, "png", "Taplus_vector_preview.png") { out ->
                            ParcelFileDescriptor.AutoCloseInputStream(preview.dup()).use { it.copyTo(out) }
                        }.toString()
                    }.getOrNull() else null
                    val gif = runCatching {
                        val length = preview?.statSize ?: 0L
                        if (vectorPreview || primaryMime != null || preview == null || length !in 16L..(8L * 1024 * 1024)) null
                        else DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(preview.dup())).use { stream ->
                            ByteArray(length.toInt()).also(stream::readFully)
                        }
                    }.getOrNull()
                    val wxgf = mime == "application/octet-stream" && name.endsWith(".wxgf", true)
                    MediaCapture(capturedUri, capturedMime, capturedName, capturedVideo,
                        capturedAnimated || (wxgf && !capturedVideo), gif, vectorPreviewUri, primaryImage)
                        .resolveImageFrames(context)
                }
            }
        } finally {
            reply.recycle()
            request.recycle()
        }
    }.onFailure { L.w("Media", "private cache handoff failed: ${it.javaClass.simpleName}") }.getOrNull()

    private fun accept(pick: String, media: MediaCapture) {
        android.util.Log.i("TaplusMediaRoute", "$pick received selected original mime=${media.mime}" +
            (if (media.wxgf) " previewBytes=${media.previewGif?.size ?: 0}" else ""))
        if (pick.startsWith("layout:")) {
            synchronized(pending) { pending.remove(pick) }
            PopupHook.onLayoutOriginal(pick, media)
            return
        }
        synchronized(captures) { captures[pick] = android.os.SystemClock.uptimeMillis() to media }
        synchronized(pending) { pending.remove(pick) }
        PopupHook.onSelectedMedia(pick, media)
    }

    private data class ShortcutLayout(val pick: String, val packageName: String, val ready: () -> Unit)
    private var shortcutLayout: ShortcutLayout? = null

    internal fun awaitShortcutLayout(pick: String, packageName: String, ready: () -> Unit) {
        shortcutLayout = ShortcutLayout(pick, packageName, ready)
    }

    // Called only on the drag capture worker. Register and recheck on the layout receiver's looper.
    internal fun awaitDragLayout(pick: String, pkg: String): Pair<String?, String>? {
        val ready = java.util.concurrent.CountDownLatch(1)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        main.post {
            if (layoutFor(pick) != null || shortcutLayout != null) ready.countDown()
            else awaitShortcutLayout(pick, pkg) { ready.countDown() }
        }
        if (!ready.await(650L, java.util.concurrent.TimeUnit.MILLISECONDS)) main.post { finishShortcutLayout(pick) }
        return layoutFor(pick)
    }

    internal fun finishShortcutLayout(pick: String) {
        val request = shortcutLayout?.takeIf { it.pick == pick } ?: return
        shortcutLayout = null
        request.ready()
    }

    /** 控件树通常比弹窗创建更早到，先按 pick 存着，present() 时再取。 */
    private val layouts = object : LinkedHashMap<String, Triple<Long, String?, String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Triple<Long, String?, String>>?): Boolean =
            size > 8
    }

    internal fun rememberLayout(pick: String, pkg: String?, raw: String) {
        synchronized(layouts) { layouts[pick] = Triple(android.os.SystemClock.uptimeMillis(), pkg, raw) }
    }

    internal fun layoutFor(pick: String): Pair<String?, String>? = synchronized(layouts) {
        val entry = layouts[pick] ?: return@synchronized null
        if (android.os.SystemClock.uptimeMillis() - entry.first > 60_000L) return@synchronized null
        entry.second to entry.third
    }

    private var registration: Pair<Context, BroadcastReceiver>? = null
    private val captures = object : LinkedHashMap<String, Pair<Long, MediaCapture>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, MediaCapture>>?): Boolean = size > 8
    }

    internal fun forPick(pick: String): MediaCapture? = synchronized(captures) {
        val (time, media) = captures[pick] ?: return@synchronized null
        media.takeIf { android.os.SystemClock.uptimeMillis() - time <= 15_000L }
    }

    private val pending = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 8
    }

    /** 客户端已开始抓取这个 pick 的动图；提示可能先于弹窗创建到。 */
    internal fun markCapturing(pick: String) {
        synchronized(pending) { pending[pick] = android.os.SystemClock.uptimeMillis() }
    }

    internal fun pendingFor(pick: String): Boolean = synchronized(pending) {
        val time = pending[pick] ?: return@synchronized false
        android.os.SystemClock.uptimeMillis() - time <= 30_000L
    }

    @Synchronized
    internal fun unregister() {
        registration?.let { (app, receiver) -> app.unregisterReceiver(receiver) }
        registration = null
    }

    fun isAnimated(mime: String): Boolean =
        mime.startsWith("video/") || mime == "image/gif" || mime == "image/webp" ||
            mime == "image/apng" || mime == "image/x-targa-gif"

    /** Read metadata only for an original URI supplied by the host's pick result. */
    internal fun fromHostSource(context: Context, uri: Uri): MediaCapture? =
        MediaSource.read(context, uri)

    /** Share the original content URI through the system chooser. */
    fun share(context: Context, media: MediaCapture) {
        runCatching {
            val uri = ShareCache.external(context, Uri.parse(media.uri))
            val chooser = MediaSource.chooser(media.copy(uri = uri.toString())) ?: return
            context.startActivity(chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { L.w("Media", "share failed: ${it.javaClass.simpleName}") }
    }
}