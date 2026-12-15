package com.taplus.enhance.hooks

import kotlin.math.abs

/** Scores complete outlines instead of stopping at the first edge near a finger. */
internal object ForceImageBounds {
    fun find(pixels: IntArray, width: Int, height: Int, touches: List<Pair<Int, Int>>): ImageBounds.Frame? {
        if (width < 20 || height < 20 || touches.isEmpty() ||
            touches.any { (x, y) -> x !in 0 until width || y !in 0 until height }) return null
        val minX = touches.minOf { it.first }
        val maxX = touches.maxOf { it.first }
        val minY = touches.minOf { it.second }
        val maxY = touches.maxOf { it.second }
        letterbox(pixels, width, height, minY, maxY)?.let { return it }
        val horizontal = Edges(pixels, width, height, vertical = false)
        val vertical = Edges(pixels, width, height, vertical = true)
        val lefts = vertical.candidates(minX, minY, maxY, before = true)
        val rights = vertical.candidates(maxX, minY, maxY, before = false)
        val tops = horizontal.candidates(minY, minX, maxX, before = true)
        val bottoms = horizontal.candidates(maxY, minX, maxX, before = false)
        var best: ImageBounds.Frame? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for (left in lefts) for (right in rights) {
            if (right - left < 20) continue
            for (top in tops) for (bottom in bottoms) {
                if (bottom - top < 20) continue
                val clipped = (if (left == 0) 1 else 0) + (if (right == width) 1 else 0) +
                    (if (top == 0) 1 else 0) + (if (bottom == height) 1 else 0)
                // Full-width video is handled separately, before internal edges can win.
                if (clipped > 1) continue
                val a = if (left == 0) 0f else vertical.support(left, top, bottom)
                val b = if (right == width) 0f else vertical.support(right, top, bottom)
                val c = if (top == 0) 0f else horizontal.support(top, left, right)
                val d = if (bottom == height) 0f else horizontal.support(bottom, left, right)
                if ((left != 0 && a == 0f) || (right != width && b == 0f) ||
                    (top != 0 && c == 0f) || (bottom != height && d == 0f)) continue
                val score = (a + b + c + d) / (4 - clipped) - 0.15f * clipped +
                    0.12f * (right - left) * (bottom - top) / (width * height)
                if (score > bestScore) {
                    bestScore = score
                    best = ImageBounds.Frame(left, top, right, bottom)
                }
            }
        }
        return best?.let { frame ->
            val bottom = trimDarkBottom(pixels, width, frame.left, frame.right, frame.bottom, maxY + 1, frame.top)
            frame.copy(bottom = bottom)
        }
    }

    /** Remove only a continuous, nearly black strip with a visible inner edge. */
    private fun trimDarkBottom(pixels: IntArray, width: Int, left: Int, right: Int,
                               bottom: Int, minimum: Int, top: Int): Int {
        fun dark(y: Int): Boolean = (0 until 24).count { i ->
            delta(pixels[y * width + left + (2 * i + 1) * (right - left) / 48], 0) <= 24
        } >= 23
        val limit = maxOf(minimum, top + 20, bottom - maxOf(1, (bottom - top) / 12))
        var edge = bottom
        while (edge > limit && dark(edge - 1)) edge--
        if (edge == bottom || edge == limit && dark(edge - 1)) return bottom
        val hits = (0 until 24).count { i ->
            val x = left + (2 * i + 1) * (right - left) / 48
            delta(pixels[(edge - 1) * width + x], pixels[edge * width + x]) >= 24
        }
        return if (hits >= 18) edge else bottom
    }

    fun refineBottom(rows: IntArray, width: Int, left: Int, right: Int, bottom: Int): Int {
        // At full resolution, choose the strongest continuous transition within the sampling interval.
        var best = bottom
        var score = 0
        for (y in bottom downTo 1) {
            val hits = (0 until 24).count { i ->
                val x = left + (2 * i + 1) * (right - left) / 48
                delta(rows[(y - 1) * width + x], rows[y * width + x]) >= 24
            }
            if (hits >= 18 && hits > score) { best = y; score = hits }
        }
        return best
    }

    private fun letterbox(pixels: IntArray, width: Int, height: Int, minY: Int, maxY: Int): ImageBounds.Frame? {
        val dark = BooleanArray(height) { y ->
            // A player control or caption can cover the middle of a black bar.
            (0 until 24).count { delta(pixels[y * width + (2 * it + 1) * width / 48], 0) <= 36 } >= 18
        }
        val depth = (width / 40).coerceIn(4, 10)
        val side = width / 6
        fun changesOnSide(edge: Int, inward: Int, from: Int, to: Int): Boolean = (0 until 8).count { i ->
            val x = from + (2 * i + 1) * (to - from) / 16
            val outside = pixels[(edge - inward) * width + x]
            delta(outside, 0) <= 36 && (0..2).any { d ->
                delta(pixels[(edge + inward * d) * width + x], outside) >= 24
            }
        } >= 4
        val darkCount = IntArray(height + 1)
        for (y in 0 until height) darkCount[y + 1] = darkCount[y] + if (dark[y]) 1 else 0
        // Start at the screen margins, not at the fingers. A dark band inside the video
        // (e.g. a subtitle panel or a dark scene) is not an outer black bar.
        fun boundary(inward: Int): Int? {
            val positions = if (inward > 0) depth..minY else (height - depth - 1) downTo maxY
            for (edge in positions) {
                if (edge + inward * 2 !in 0 until height) continue
                val outside = if (inward > 0) edge else height - edge - 1
                val black = if (inward > 0) darkCount[edge] else darkCount[height] - darkCount[edge + 1]
                if (black * 5 < outside * 4) break
                if ((1..depth).all { dark[edge - inward * it] } &&
                    (0..1).all { !dark[edge + inward * it] } &&
                    changesOnSide(edge, inward, 0, side) && changesOnSide(edge, inward, width - side, width)) {
                    return if (inward > 0) edge else edge + 1
                }
            }
            return null
        }
        val topEdge = boundary(1)
        val bottomEdge = boundary(-1)
        if (topEdge == null && bottomEdge == null) return null
        val top = topEdge ?: 0
        val bottom = bottomEdge ?: height
        // With no proven bar on the opposite side, keep the video up to the screen edge.
        if ((bottomEdge == null && top < width / 6) || (topEdge == null && height - bottom < width / 6)) return null
        if (bottom - top < width / 3 || (darkCount[bottom] - darkCount[top]) * 4 > bottom - top) return null
        return ImageBounds.Frame(0, top, width, bottom)
    }

    private class Edges(pixels: IntArray, width: Int, height: Int, vertical: Boolean) {
        private val limit = if (vertical) width else height
        private val length = if (vertical) height else width
        private val stride = length + 1
        private val counts = IntArray(limit * stride)

        init {
            val across = if (vertical) 1 else width
            val along = if (vertical) width else 1
            for (at in 1 until limit) {
                val base = at * stride
                for (i in 0 until length) {
                    val p = at * across + i * along
                    val before = pixels[p - across]
                    val after = pixels[p]
                    val contrast = delta(before, after)
                    val texture = maxOf(
                        if (at > 1) delta(before, pixels[p - 2 * across]) else 0,
                        if (at + 1 < limit) delta(after, pixels[p + across]) else 0,
                    )
                    counts[base + i + 1] = counts[base + i] + if (contrast >= 16 && contrast >= texture + 6) 1 else 0
                }
            }
        }

        private fun coverage(at: Int, from: Int, to: Int): Float {
            val base = at * stride
            return (counts[base + to] - counts[base + from]).toFloat() / (to - from)
        }

        fun candidates(anchor: Int, first: Int, last: Int, before: Boolean): List<Int> {
            val positions = if (before) 1..anchor else (anchor + 1) until limit
            val candidates = mutableSetOf<Int>()
            // Several spans keep a nearby texture edge from hiding a longer outer edge.
            for (radius in intArrayOf(12, length / 8, length / 4)) {
                val from = (first - radius).coerceAtLeast(0)
                val to = (last + radius + 1).coerceAtMost(length)
                positions.asSequence().map { it to coverage(it, from, to) }
                    .filter { it.second >= 0.28f }
                    .sortedWith(compareByDescending<Pair<Int, Float>> { it.second }.thenBy { abs(it.first - anchor) })
                    .fold(mutableListOf<Int>()) { selected, (at, _) ->
                        if (selected.size < 4 && selected.none { abs(it - at) <= 2 }) selected.add(at)
                        selected
                    }.let(candidates::addAll)
            }
            candidates.add(if (before) 0 else limit)
            return candidates.toList()
        }

        fun support(at: Int, from: Int, to: Int): Float {
            val start = from + 2 // Ignore rounded corners, but not whole missing ends.
            val end = to - 2
            val overall = coverage(at, start, end)
            if (overall < 0.56f) return 0f
            for (part in 0 until 4) {
                val a = start + (end - start) * part / 4
                val b = start + (end - start) * (part + 1) / 4
                if (coverage(at, a, b) < 0.30f) return 0f
            }
            return overall
        }
    }

    private fun delta(a: Int, b: Int): Int = maxOf(
        abs((a shr 16 and 255) - (b shr 16 and 255)),
        abs((a shr 8 and 255) - (b shr 8 and 255)),
        abs((a and 255) - (b and 255)),
    )
}
