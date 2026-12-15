package com.taplus.enhance.hooks

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Forced capture operates on the portal's full-screen screenshot, independent of native picks. */
internal object ForcedCaptureEngine {
    data class Match(val text: String?, val bounds: Rect)

    /** Restrict detector work to the touched rows while keeping the full line width. */
    fun textBand(screenshot: Bitmap, points: List<PointF>, density: Float): Rect {
        val margin = (96 * density).roundToInt()
        return Rect(0, (floor(points.minOf { it.y }).toInt() - margin).coerceAtLeast(0), screenshot.width,
            (ceil(points.maxOf { it.y }).toInt() + margin).coerceAtMost(screenshot.height))
    }

    /** Use the original screenshot for the visual fallback if no nearby text was found. */
    fun scan(
        screenshot: Bitmap,
        point: PointF,
        density: Float,
        recognize: (Bitmap, Rect) -> Match?,
    ): Match {
        require(!screenshot.isRecycled && screenshot.width > 0 && screenshot.height > 0)
        val safePoint = PointF(point.x.coerceIn(0f, (screenshot.width - 1).toFloat()),
            point.y.coerceIn(0f, (screenshot.height - 1).toFloat()))
        val area = textBand(screenshot, listOf(safePoint), density)
        val textMatch = runCatching {
            val band = Bitmap.createBitmap(screenshot, area.left, area.top, area.width(), area.height())
            try { recognize(band, area) } finally { if (band !== screenshot) band.recycle() }
        }.getOrNull()
            ?.takeIf { !it.bounds.isEmpty && it.bounds.intersect(0, 0, screenshot.width, screenshot.height) }
        if (textMatch != null) return Match(textMatch.text, Rect(textMatch.bounds))

        val frame = OcrFallbackHook.ballFrame(screenshot, safePoint)
        val radius = (45 * density).toInt().coerceAtLeast(1)
        val bounds = frame ?: Rect((safePoint.x - radius).toInt(), (safePoint.y - radius).toInt(),
            (safePoint.x + radius).toInt(), (safePoint.y + radius).toInt())
        bounds.intersect(0, 0, screenshot.width, screenshot.height)
        if (bounds.isEmpty) bounds.set(0, 0, screenshot.width, screenshot.height)
        return Match(null, bounds)
    }
}
