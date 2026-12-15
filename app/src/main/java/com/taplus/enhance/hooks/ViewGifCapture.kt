package com.taplus.enhance.hooks

import android.graphics.Bitmap
import android.view.ViewGroup
import java.lang.reflect.Method
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import com.taplus.enhance.config.Config
import com.taplus.enhance.popup.LottieHost
import com.taplus.inject.GuideAsset
import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Samples only the View selected by a normal AES image pick in this process. */
internal object ViewGifCapture {
    const val PICK_ID = "taplus_enh_sampled_view"
    const val MAX_EDGE = 1080
    private const val MAX_FRAMES = 36
    private const val SAMPLE_WINDOW_MS = 3200L
    private const val IMAGE_PICK = "${Config.HOST}#image_pick#image_pick_mode"
    private data class Candidate(val view: WeakReference<View>, val read: (View) -> Bitmap?)
    private val candidates = WeakHashMap<Bundle, Candidate>()
    private val resampling = ThreadLocal<Boolean>()
    private val fetchers = mutableSetOf<Class<*>>()
    @Volatile private var latest: Capture? = null

    data class Frames(val width: Int, val height: Int, val pixels: List<IntArray>, val delays: List<Int>)

    class GuideAnimation(context: android.content.Context, private val viewType: Class<*>, val composition: Any, val assetName: String?) {
        private var conversion: AnimatedImageExport.Conversion? = null

        init { AnimatedImageExport.conversionFormat(context)?.let { prepare(context, it) } }

        fun prepare(context: android.content.Context, format: String): AnimatedImageExport.Conversion {
            conversion?.takeIf { it.format == format }?.let { return it }
            return AnimatedImageExport.Conversion(context, format) { output ->
                LottieHost.writeAnimation(context, composition, output, format)
            }.also { conversion = it }
        }

        fun createView(context: android.content.Context): android.widget.ImageView {
            val view = viewType.getConstructor(android.content.Context::class.java, android.util.AttributeSet::class.java)
                .newInstance(context, null) as android.widget.ImageView
            view.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            view.contentDescription = "首页动图"
            viewType.getMethod("setComposition", composition.javaClass).invoke(view, composition)
            viewType.getMethod("setRepeatCount", Integer.TYPE).invoke(view, -1)
            view.callNoArgs("playAnimation")
            return view
        }
    }

    private fun guideAnimation(view: View): GuideAnimation? {
        if (!view.isShown) return null
        if (view.id != View.NO_ID && view.javaClass.name == "com.airbnb.lottie.LottieAnimationView") {
            val name = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
            if (name == "copy_animation" || name == "taplus_one_finger_gif" || name == "taplus_double_finger_gif") {
                val composition = view.callNoArgs("getComposition") ?: return null
                val asset = GuideAsset.find(view) ?: runCatching { view.fieldDeep("animationName")?.get(view) as? String }.getOrNull()
                    ?.takeIf { it.endsWith(".json", true) && '/' !in it && '\\' !in it }
                return GuideAnimation(view.context.applicationContext ?: view.context, view.javaClass, composition, asset)
            }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                guideAnimation(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val proxy = cl.cls("miui.contentcatcher.InterceptorProxy") ?: return
        val interceptor = proxy.field("mInterceptor") ?: return
        val set = proxy.methodsAny("setInterceptor").singleOrNull() ?: return
        val manager = cl.cls("miui.contentcatcher.sdk.ContentCatcherManager") ?: return
        val deliver = manager.methodsAny("onContentCatched").singleOrNull { it.parameterCount == 1 } ?: return
        val resultMap = deliver.parameterTypes[0].field("mResultMap") ?: return
        val dispatch = proxy.methodsAny("dispatchTouchEvent").singleOrNull() ?: return
        fun watch(impl: Any?) {
            val nativeImpl = if (impl?.javaClass?.name == "com.taplus.inject.Entry") {
                runCatching { impl.javaClass.getDeclaredField("nativeInterceptor").apply { isAccessible = true }.get(impl) }.getOrNull()
            } else impl
            if (nativeImpl == null || nativeImpl.javaClass.name != "com.miui.contentcatcher.Interceptor") return
            val fetcher = nativeImpl.javaClass.classLoader?.cls("com.miui.catcherpatch.ViewContentFetcher") ?: return
            synchronized(fetchers) {
                if (fetcher in fetchers) return
                val native = fetcher.method("fetchViewContent", View::class.java, Integer.TYPE, java.lang.Boolean.TYPE) ?: return
                val web = fetcher.method("fetchWebViewBitmap", View::class.java, Integer.TYPE)
                fun hook(method: Method) {
                    api.hook(method).intercept { chain ->
                        val result = chain.proceed()
                        if (resampling.get() == true || Runtime.retired) return@intercept result
                        runCatching {
                            val bundle = result as? Bundle ?: return@runCatching
                            val view = chain.getArg(0) as? View ?: return@runCatching
                            val fetcherInstance = chain.getThisObject() ?: return@runCatching
                            val type = chain.getArg(1) as? Int ?: return@runCatching
                            if (bundle.getParcelable<Bitmap>("viewBitmap") == null) return@runCatching
                            val collect = method == native && chain.getArg(2) == true
                            synchronized(candidates) {
                                candidates[bundle] = Candidate(WeakReference(view)) { target ->
                                    resampling.set(true)
                                    try {
                                        val sampled = if (method == native) method.invoke(fetcherInstance, target, type, collect)
                                            else method.invoke(fetcherInstance, target, type)
                                        (sampled as? Bundle)?.getParcelable("viewBitmap") as? Bitmap
                                    } finally { resampling.remove() }
                                }
                            }
                        }
                        result
                    }
                }
                hook(native)
                web?.let(::hook)
                fetchers += fetcher
            }
        }
        api.hook(set).intercept { chain ->
            runCatching { watch(chain.getArg(0)) }.onFailure { L.w("ViewGif", "AES hook unavailable: $it") }
            chain.proceed()
        }
        // Also cover an interceptor created before LSPosed hot reload.
        api.hook(dispatch).intercept { chain ->
            val impl = runCatching { interceptor.get(chain.getThisObject()) }.getOrNull()
            if (impl != null) runCatching { watch(impl) }
            chain.proceed()
        }
        api.hook(deliver).intercept { chain ->
            runCatching {
                val bundle = (resultMap.get(chain.getArg(0)) as? Map<*, *>)?.get(IMAGE_PICK) as? Bundle
                    ?: return@runCatching
                val candidate = synchronized(candidates) { candidates.remove(bundle) } ?: return@runCatching
                if (Runtime.retired || bundle.getBoolean(ScreenHoldReceiver.FORCE_LOCAL)) return@runCatching
                val capture = Capture(candidate)
                latest = capture
                bundle.putString(PICK_ID, capture.id)
                capture.start()
            }.onFailure { L.w("ViewGif", "AES sample unavailable: $it") }
            chain.proceed()
        }
    }

    fun guide(id: String): GuideAnimation? = latest?.takeIf { it.id == id }?.guide

    fun await(id: String): Frames? {
        val capture = latest?.takeIf { it.id == id } ?: return null
        if (!capture.done.await(SAMPLE_WINDOW_MS + 600, TimeUnit.MILLISECONDS)) return null
        return capture.result
    }

    private class Capture(private val candidate: Candidate) : Runnable {
        val id: String = UUID.randomUUID().toString()
        val done = CountDownLatch(1)
        var result: Frames? = null
            private set
        @Volatile var guide: GuideAnimation? = null
            private set
        private val started = SystemClock.uptimeMillis()
        private val pixels = mutableListOf<IntArray>()
        private val times = mutableListOf<Long>()
        private var width = 0
        private var height = 0

        fun start() {
            val view = candidate.view.get()
            if (view?.handler?.post {
                    guide = runCatching { guideAnimation(view) }.getOrNull()
                    if (guide != null) finish() else run()
                } != true) finish()
        }

        override fun run() {
            val view = candidate.view.get()
            val now = SystemClock.uptimeMillis()
            if (view == null || !view.isAttachedToWindow || !view.isShown || Runtime.retired ||
                latest !== this || now - started >= SAMPLE_WINDOW_MS || view.width <= 0 || view.height <= 0 ||
                view.width.toLong() * view.height > 2_097_152L) {
                finish()
                return
            }
            try {
                val frame = candidate.read(view)
                if (frame == null || frame.isRecycled) { finish(); return }
                // Bound the whole ARGB sample buffer to the previous indexed-frame budget.
                val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(frame.width, frame.height),
                    kotlin.math.sqrt(300_000f / (frame.width * frame.height)))
                val w = (frame.width * scale).roundToInt().coerceAtLeast(1)
                val h = (frame.height * scale).roundToInt().coerceAtLeast(1)
                if (width != 0 && (w != width || h != height)) { finish(); return }
                width = w; height = h
                val scaled = Bitmap.createScaledBitmap(frame, w, h, true)
                val readable = if (scaled.config == Bitmap.Config.HARDWARE) scaled.copy(Bitmap.Config.ARGB_8888, false) else scaled
                val sampled = IntArray(w * h)
                try {
                    if (readable == null) { finish(); return }
                    readable.getPixels(sampled, 0, w, 0, 0, w, h)
                } finally {
                    if (readable != null && readable !== scaled) readable.recycle()
                    if (scaled !== frame) scaled.recycle()
                }
                if (pixels.lastOrNull()?.contentEquals(sampled) != true) {
                    pixels += sampled
                    times += now
                }
                if (pixels.size >= MAX_FRAMES || view.handler?.postDelayed(this, 80L) != true) finish()
            } catch (e: Exception) {
                finish()
                L.w("ViewGif", "AES bitmap read unavailable: ${e.javaClass.simpleName}")
            }
        }

        private fun finish() {
            if (pixels.size >= 2) {
                val delays = times.zipWithNext { a, b -> (b - a).toInt() } +
                    (SystemClock.uptimeMillis() - times.last()).toInt().coerceAtLeast(100)
                result = Frames(width, height, pixels.toList(), delays)
            }
            done.countDown()
        }
    }
}
