package com.taplus.enhance.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import com.taplus.enhance.util.L
import java.io.File

/**
 * Bundled PP-OCRv5 engine (ncnn), shipped inside the module APK.
 *
 * The host process loads the module, so the models are read through this class's own
 * resources and unpacked once into a cache directory; nothing is downloaded.
 */
object PPOcrEngine : OcrEngine {
    override val id = "ppocrv5"
    override val title = "PP-OCRv5（内置）"

    private const val TAG = "PPOcr"
    private const val DIRECTORY = "ppocr"
    private val FILES = listOf("det.param", "det.bin", "rec.param", "rec.bin")

    @Volatile private var modelDir: String? = null
    @Volatile private var library: Boolean? = null

    private var nativeLoadFrozen = false

    @Synchronized
    internal fun freezeNativeLoad(): Boolean {
        if (library == true) return false
        nativeLoadFrozen = true
        return true
    }

    @Synchronized
    internal fun resumeNativeLoad() { nativeLoadFrozen = false }

    override fun available(context: Context): Boolean = supported() && unpack(context) != null

    /** Run on the portal's OCR worker after engine selection. A failed load is retried by recognition. */
    internal fun preload(context: Context) {
        if (!supported()) return
        val dir = unpack(context)?.absolutePath ?: return
        runCatching { check(nativePreload(dir, targetSize(context))) }
            .onFailure { L.w(TAG, "model preload failed: ${it.javaClass.simpleName}") }
    }

    private external fun nativePreload(dir: String, targetSize: Int): Boolean

    /**
     * Lines recognized in the image, or null when the engine is unusable.
     * A single pass on a small crop often misses text (detector resolution), so read
     * a small crop again at higher resolution only when the first pass finds nothing.
     */
    override fun read(bitmap: Bitmap, context: Context): List<String>? {
        val source = bitmap.takeIf { !it.isRecycled } ?: return null
        val direct = recognizeOnce(source, context)
        // Try a larger detector input only for small images where the first pass found no text.
        if (direct != null || maxOf(source.width, source.height) >= targetSize(context)) return direct
        val scaled = upscale(source) ?: return null
        return try { recognizeOnce(scaled, context) } finally { scaled.recycle() }
    }

    /** Raw single-pass recognition, no retry. */
    fun recognizeOnce(bitmap: Bitmap?, context: Context?): List<String>? {
        val source = bitmap?.takeIf { !it.isRecycled } ?: return null
        if (!supported()) return null
        val dir = unpack(context ?: return null)?.absolutePath ?: return null
        val software = if (source.config == Bitmap.Config.ARGB_8888) source else
            runCatching { source.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
        val lines = try {
            runCatching { nativeRecognize(software, dir, targetSize(context), null, Float.NaN, Float.NaN, 0f) }
                .onFailure { L.w(TAG, "ppocr failed: ${it.javaClass.simpleName}") }.getOrNull()
        } finally {
            if (software !== source) software.recycle()
        } ?: return null
        return lines.map { it.trim() }.filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }
    }

    /** Backwards-compatible alias. */
    fun recognize(bitmap: Bitmap?, context: Context?): List<String>? =
        bitmap?.let { read(it, context ?: return null) }

    /** True when the native library is present; models are checked on first use. */
    @Synchronized
    fun supported(): Boolean = if (nativeLoadFrozen) false else library ?: runCatching {
        System.loadLibrary("taplus_ocr")
        true
    }.getOrElse {
        L.w(TAG, "native library unavailable: ${it.javaClass.simpleName}")
        false
    }.also { library = it }

    private fun targetSize(ctx: Context?): Int =
        ((ctx?.resources?.displayMetrics?.density ?: 2.75f) * 640f).toInt().coerceIn(320, 1280)

    private fun upscale(source: Bitmap): Bitmap? {
        if (source.width !in 1..4096 || source.height !in 1..4096) return null
        val scale = (1600f / maxOf(source.width, source.height)).let { if (it > 2f) 2f else it }
        if (scale <= 1f) return null
        val w = (source.width * scale).toInt().coerceAtLeast(1)
        val h = (source.height * scale).toInt().coerceAtLeast(1)
        return runCatching {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { out ->
                android.graphics.Canvas(out).drawBitmap(
                    source, null, android.graphics.Rect(0, 0, w, h),
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG),
                )
            }
        }.getOrNull()
    }

    /**
     * The module APK is loaded into the host process, so its assets are read as class
     * resources of this class, the same way the built-in rule catalog seeds its database.
     */
    @Synchronized private fun unpack(context: Context): File? = runCatching {
        val target = File(context.cacheDir, "$DIRECTORY/v1")
        if (FILES.all { File(target, it).length() > 0 }) return@runCatching target
        target.deleteRecursively()
        target.mkdirs()
        FILES.forEach { name ->
            val input = javaClass.getResourceAsStream("/assets/$DIRECTORY/$name")
                ?: error("missing $name")
            input.use { source ->
                File(target, name).outputStream().use { source.copyTo(it) }
            }
        }
        check(FILES.all { File(target, it).length() > 0 }) { "incomplete models" }
        target
    }.onFailure { L.w(TAG, "model setup failed: ${it.javaClass.simpleName}") }.getOrNull()


    internal fun readLocated(bitmap: Bitmap, context: Context, point: PointF?, reach: Float): List<Pair<String, Rect>> {
        if (bitmap.isRecycled || !supported()) return emptyList()
        val dir = unpack(context)?.absolutePath ?: return emptyList()
        val bounds = IntArray(200 * 4) // Same line limit as the native detector.
        val software = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else
            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return emptyList()
        val lines = try {
            runCatching { nativeRecognize(software, dir, targetSize(context), bounds, point?.x ?: Float.NaN, point?.y ?: Float.NaN, reach) }
                .onFailure { L.w(TAG, "located OCR failed: ${it.javaClass.simpleName}") }
                .getOrNull()
        } finally {
            if (software !== bitmap) software.recycle()
        } ?: return emptyList()
        return lines.mapIndexedNotNull { i, line ->
            val text = line.trim().takeIf { it.isNotEmpty() } ?: return@mapIndexedNotNull null
            val j = i * 4
            text to Rect(bounds[j], bounds[j + 1], bounds[j + 2], bounds[j + 3])
        }
    }

    /** Use the same pixel bounds for system and bundled OCR, without loading the models. */
    internal fun tightenLine(bitmap: Bitmap, rect: Rect): Rect {
        if (bitmap.isRecycled || bitmap.config != Bitmap.Config.ARGB_8888 || !supported()) return rect
        val bounds = intArrayOf(rect.left, rect.top, rect.right, rect.bottom)
        return if (runCatching { nativeTightenLine(bitmap, bounds) }.getOrDefault(false)) {
            Rect(bounds[0], bounds[1], bounds[2], bounds[3])
        } else rect
    }

    private external fun nativeTightenLine(bitmap: Bitmap, bounds: IntArray): Boolean

    private external fun nativeRecognize(
        bitmap: Bitmap,
        dir: String,
        targetSize: Int,
        bounds: IntArray?,
        touchX: Float,
        touchY: Float,
        reach: Float,
    ): Array<String>?
}