package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import com.taplus.enhance.halo.HaloDock
import com.taplus.enhance.halo.HaloRoutes
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.Toast
import com.taplus.enhance.accessibility.CaptureRequest
import com.taplus.enhance.config.Config
import com.taplus.enhance.storage.ShareCache
import com.taplus.enhance.util.L
import com.taplus.enhance.runtime.HostWorkers
import com.taplus.enhance.runtime.Runtime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The host owns the content. Only coordinates travel on the per-gesture system channel. */
internal object LongPressDrag {
    private val main = Handler(Looper.getMainLooper())
    private val captureWorker = HostWorkers.Worker()
    private val worker = HostWorkers.Worker()
    private var current: Session? = null

    fun begin(ctx: Context, cl: ClassLoader, source: ComponentName, point: PointF, pointer: ResultReceiver,
              native: CompletableFuture<Bundle?>?, fallbackLayout: () -> String?, valid: () -> Boolean,
              open: (String?, Bitmap?, Rect, Bitmap, String?) -> Unit) {
        current?.close()
        val session = Session(ctx, cl, source, point, native, valid, open)
        current = session
        main.postDelayed(session.expire, 30000L)
        session.start(fallbackLayout)
        pointer.send(0, Bundle().apply { putParcelable(DragPointer.EXTRA, DragPointer.endpoint(session.events)) })
    }

    private data class Content(val text: String?, val image: Bitmap?, val bounds: Rect, val screen: Bitmap, val pick: String?) {
        val mime get() = if (image == null) "text/plain" else "image/png"
    }

    private class Session(val ctx: Context, val cl: ClassLoader, val source: ComponentName, val point: PointF,
                          val native: CompletableFuture<Bundle?>?, val valid: () -> Boolean,
                          val open: (String?, Bitmap?, Rect, Bitmap, String?) -> Unit) {
        private var overlay: HaloDock? = null
        private var content: Content? = null
        private var active = false
        private var pulled = false
        private var x = point.x
        private var y = point.y
        @Volatile private var closed = false
        val expire = Runnable { close() }
        private fun usable() = !closed && !Runtime.retired && runCatching(valid).getOrDefault(false)

        val events = object : ResultReceiver(main) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (closed) return
                if (resultCode == MotionEvent.ACTION_CANCEL || resultData == null) { close(); return }
                x = resultData.getFloat("x")
                y = resultData.getFloat("y")
                when (resultCode) {
                    MotionEvent.ACTION_MOVE -> {
                        if (!pulled) {
                            val dm = ctx.resources.displayMetrics
                            pulled = DragGesture.isPull(point.x, x, y - point.y, dm.widthPixels, dm.density)
                        }
                        if (!active) {
                            active = true
                            content?.let { display(it) }
                            return
                        }
                        runCatching { overlay?.move(x, y, pulled) }.onFailure {
                            close(); L.w("Drag", "move: $it")
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        val drop = runCatching { overlay?.dropAt(x, y) }.onFailure { L.w("Drag", "drop target: $it") }.getOrNull()
                        val hit = content
                        val commit = pulled && usable()
                        close(dropped = commit && drop != null && hit != null)
                        if (commit && drop != null && hit != null) {
                            runCatching { drop() }.onFailure { report(it) }
                        } else {
                            L.i("Drag", "release skipped: pulled=$pulled commit=$commit target=${drop != null} content=${hit != null}")
                        }
                    }
                    else -> close()
                }
            }
        }

        fun start(fallbackLayout: () -> String?) {
            captureWorker.execute {
                val hit = runCatching { capture(fallbackLayout) }.onFailure { L.w("Drag", "capture: $it") }.getOrNull()
                if (hit == null || closed) { main.post { close() }; return@execute }
                main.post {
                    if (closed) return@post
                    content = hit
                    if (active) display(hit)
                }
            }
        }

        private fun capture(fallbackLayout: () -> String?): Content? {
            if (!usable()) return null
            // The portal needs the original background even when the native hit needs no OCR.
            val screen = runCatching {
                val capture = cl.cls("com.miui.contentextension.utils.DisplayCaptureUtils")
                    ?.method("getFullScreenshot", Context::class.java) ?: return@runCatching null
                val original = capture.invoke(null, ctx.applicationContext) as? Bitmap ?: return@runCatching null
                try { original.copy(Bitmap.Config.ARGB_8888, false) } finally { original.recycle() }
            }.onFailure { L.w("Drag", "press screenshot: $it") }.getOrNull() ?: return null
            if (closed || point.x >= screen.width || point.y >= screen.height) return null
            val result = try {
                native?.get(1500L, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                native?.complete(null)
                native?.getNow(null)
            }
            if (!usable()) return null
            val hit = result?.takeUnless { it.getBoolean(MediaCaptureHook.WEB_PREVIEW) }
            val text = hit?.getString("viewContent")?.takeUnless { OcrFallbackHook.isDouyinPlaybackLabel(source.packageName, it) }
            val image = hit != null && !hit.containsKey("viewContent")
            val layoutEnabled = Config.layoutCaptureEnabled(ctx)
            val pick = result?.getString(MediaCaptureHook.PICK_ID)
                ?: if (layoutEnabled) runCatching(fallbackLayout).getOrNull() else null
            val bounds = (hit?.getParcelable(MediaCaptureHook.PICK_BOUNDS, Rect::class.java)
                ?: hit?.getParcelable("view_rect", Rect::class.java))?.takeUnless { it.isEmpty }
            val bitmap = if (image) hit?.getParcelable("viewBitmap", Bitmap::class.java)?.takeUnless { it.isRecycled } else null
            val points = listOf(point)
            fun content(value: String?, rect: Rect): Content? {
                val r = Rect(rect)
                if (!r.intersect(0, 0, screen.width, screen.height)) return null
                if (!value.isNullOrBlank()) return Content(value, null, r, screen, pick)
                val crop = bitmap ?: Bitmap.createBitmap(screen, r.left, r.top, r.width(), r.height())
                return Content(null, crop, r, screen, pick)
            }
            if (pick != null && layoutEnabled) {
                val layout = MediaCaptureHook.layoutFor(pick) ?: MediaCaptureHook.awaitDragLayout(pick, source.packageName)
                if (!usable()) return null
                if (layout?.first == source.packageName) {
                    val nodes = PopupHook.layoutNodes(layout.second)
                    val index = PopupHook.capturedNodeIndex(nodes, points, bounds, image)
                    val selected = nodes.getOrNull(index) ?: nodes.asSequence().filter {
                        point.x >= it.left && point.x < it.right && point.y >= it.top && point.y < it.bottom &&
                            when {
                                image -> it.hasImage
                                text != null -> it.hasText && it.text.trim() == text.replace('\n', ' ')
                                else -> !OcrFallbackHook.isDouyinPlaybackLabel(source.packageName, it.text)
                            }
                    }.minByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
                    if (selected != null) {
                        val value = when {
                            selected.hasImage -> null
                            selected.type == "HtmlText" || text == null -> selected.text
                            selected.text.length > text.length && selected.text.contains(text) -> selected.text
                            else -> text
                        }
                        return content(value, Rect(selected.left, selected.top, selected.right, selected.bottom))
                    }
                }
            }
            if (text != null || image) {
                val rect = bounds ?: OcrFallbackHook.nativePressFrame(ctx, screen, points, bitmap != null) ?: return null
                return content(text, rect)
            }
            val node = runCatching {
                CaptureRequest.query(ctx, source, points, SystemClock.uptimeMillis() + CaptureRequest.TIMEOUT_MS)
            }.getOrNull()
            if (!usable()) return null
            if (node != null && node.text != "图片" && !OcrFallbackHook.isDouyinPlaybackLabel(source.packageName, node.text))
                content(node.text, node.bounds)?.let { return it }
            val match = OcrFallbackHook.scanPress(screen, point, ctx, cl)
            if (match.text.isNullOrBlank() && match.bounds.width() == screen.width && match.bounds.height() == screen.height) return null
            return content(match.text, match.bounds)
        }

        private fun background(block: () -> Unit) {
            worker.execute { runCatching(block).onFailure { main.post { report(it) } } }
        }

        private fun routes(hit: Content) = HaloRoutes(ctx, source.packageName, hit.text, hit.image,
            // The host's onStartPick requests a privacy update, which rejects the main looper.
            portal = { background { open(hit.text, hit.image, hit.bounds, hit.screen, hit.pick) } },
            share = { component -> share(hit, component) },
            background = ::background)

        private fun display(hit: Content) {
            if (!usable()) { close(); return }
            runCatching {
                val routes = routes(hit)
                val dock = HaloDock(ctx, point, hit.text, hit.image, routes.pins(), onError = {
                    close()
                    L.w("Drag", "overlay: $it")
                }, subAction = routes::execute)
                overlay = dock
                dock.show()
                dock.move(x, y, pulled)
                background {
                    if (closed) return@background
                    val apps = runCatching { routes.items { closed } }.onFailure { L.w("Drag", "routes: $it") }.getOrDefault(emptyList())
                    main.post {
                        if (!closed) runCatching { dock.setApps(apps) }
                            .onFailure { L.w("Drag", "share targets: $it") }
                    }
                }
            }.onFailure { close(); L.w("Drag", "overlay: $it") }
        }

        fun close(dropped: Boolean = false) {
            closed = true
            native?.complete(null)
            main.removeCallbacks(expire)
            overlay?.dismiss(dropped)
            overlay = null
            content = null
            if (current === this) current = null
        }

        private fun report(t: Throwable) {
            L.e("Drag", "drop failed", t)
            Toast.makeText(ctx, "无法打开目标", Toast.LENGTH_SHORT).show()
        }

        private fun share(hit: Content, app: ComponentName) {
            val send = Intent(Intent.ACTION_SEND).setType(hit.mime).setComponent(app)
            val image = hit.image
            if (image == null) {
                send.putExtra(Intent.EXTRA_TEXT, hit.text)
                HaloRoutes.launch(ctx, send, small = true)
                return
            }
            worker.execute {
                runCatching {
                    val local = ShareCache.stage(ctx, "png") { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    try {
                        val uri = ShareCache.external(ctx, local)
                        send.putExtra(Intent.EXTRA_STREAM, uri)
                        send.clipData = ClipData.newRawUri(null, uri)
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        HaloRoutes.launch(ctx, send, small = true)
                    } catch (e: Exception) {
                        ShareCache.discard(ctx, local)
                        throw e
                    }
                }.onFailure { main.post { report(it) } }
            }
        }
    }
}
