package com.taplus.enhance.ocr

import android.content.Context
import android.graphics.Bitmap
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

    override fun available(context: Context): Boolean = supported() && unpack() != null

    /**
     * Lines recognized in the image, or null when the engine is unusable.
     * A single pass on a small crop often misses text (detector resolution), so read
     * the crop and an upscaled copy and keep the richer result — the same policy the system
     * engine uses. Retry policy lives inside the engine; callers just get lines.
     */
    override fun read(bitmap: Bitmap, context: Context): List<String>? {
        val source = bitmap.takeIf { !it.isRecycled } ?: return null
        fun once(image: Bitmap) = recognizeOnce(image, context)
        val direct = once(source)
        val scaled = upscale(source)
        val viaScale = scaled?.let { once(it) }
        scaled?.recycle()
        return listOfNotNull(direct, viaScale).maxByOrNull { it.sumOf { line -> line.length } }
    }

    /** Raw single-pass recognition, no retry. */
    fun recognizeOnce(bitmap: Bitmap?, context: Context?): List<String>? {
        val source = bitmap?.takeIf { !it.isRecycled } ?: return null
        if (!supported()) return null
        val dir = unpack()?.absolutePath ?: return null
        val lines = runCatching { nativeRecognize(source, dir, targetSize(context), "\n") }
            .onFailure { L.w(TAG, "ppocr failed: ${it.javaClass.simpleName}") }.getOrNull() ?: return null
        return lines.map { it.trim() }.filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }
    }

    /** Backwards-compatible alias. */
    fun recognize(bitmap: Bitmap?, context: Context?): List<String>? =
        bitmap?.let { read(it, context ?: return null) }

    /** True when the native library is present; models are checked on first use. */
    fun supported(): Boolean = library ?: runCatching {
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
    private fun unpack(): File? = runCatching {
        val target = File(cacheDir, "$DIRECTORY/v1")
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

    private val cacheDir: File by lazy {
        listOf(
            File(System.getProperty("user.home"), ".taplus-ocr"),
            File(android.os.Environment.getDownloadCacheDirectory(), "taplus-ocr"),
            File(System.getProperty("java.io.tmpdir"), "taplus-ocr"),
        ).firstOrNull { it.isDirectory || it.mkdirs() } ?: File(".")
    }

    private external fun nativeRecognize(
        bitmap: Bitmap,
        dir: String,
        targetSize: Int,
        separator: String,
    ): Array<String>?
}