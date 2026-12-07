package com.taplus.enhance.hooks

/** Finds a rectangular image by looking for continuous edges around the touch points. */
internal object ImageBounds {
    data class Frame(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** Segment a photo on a flat page by growing a connected foreground region
     * from the touch, using the side gutters as the background reference. */
    private fun segment(pixels: IntArray, width: Int, height: Int, touches: List<Pair<Int, Int>>, minimumFill: Int = 72): Frame? {
        fun close(a: Int, b: Int): Boolean =
            kotlin.math.abs((a shr 16 and 255) - (b shr 16 and 255)) <= 24 &&
                kotlin.math.abs((a shr 8 and 255) - (b shr 8 and 255)) <= 24 &&
                kotlin.math.abs((a and 255) - (b and 255)) <= 24

        val (x, y) = touches.first()
        // Start from the side gutters near the gesture, not the status/navigation bars.
        val background = pixels[y * width]
        if (!close(background, pixels[y * width + width - 1])) return null
        if (touches.any { (tx, ty) -> close(background, pixels[ty * width + tx]) }) return null
        val queue = IntArray(pixels.size)
        val seen = BooleanArray(pixels.size)
        var end = 0
        fun push(i: Int) {
            if (!seen[i] && !close(background, pixels[i])) {
                seen[i] = true
                queue[end++] = i
            }
        }
        push(y * width + x)
        var left = x; var right = x; var top = y; var bottom = y
        var head = 0
        while (head < end) {
            val i = queue[head++]
            val px = i % width; val py = i / width
            if (px == 0 || px == width - 1 || py == 0 || py == height - 1) return null
            left = minOf(left, px); right = maxOf(right, px)
            top = minOf(top, py); bottom = maxOf(bottom, py)
            push(i - 1); push(i + 1); push(i - width); push(i + width)
        }
        val w = right - left + 1; val h = bottom - top + 1
        if (w < 20 || h < 20 || end * 100 < w * h * minimumFill ||
            touches.any { (tx, ty) -> !seen[ty * width + tx] }) return null
        return Frame(left, top, right + 1, bottom + 1)
    }

    fun find(pixels: IntArray, width: Int, height: Int, touches: List<Pair<Int, Int>>, irregular: Boolean = false): Frame? {
        if (touches.isEmpty() || touches.any { (x, y) -> x !in 1 until width - 1 || y !in 1 until height - 1 }) return null
        val minX = touches.minOf { it.first }
        val maxX = touches.maxOf { it.first }
        val minY = touches.minOf { it.second }
        val maxY = touches.maxOf { it.second }

        fun edge(vertical: Boolean, at: Int, from: Int, to: Int): Boolean {
            if (to - from < 8) return false
            var hits = 0
            for (i in 0 until 16) {
                val along = from + (to - from - 1) * (2 * i + 1) / 32
                val index = if (vertical) along * width + at else at * width + along
                val before = pixels[index - if (vertical) 1 else width]
                val after = pixels[index]
                val delta = maxOf(
                    kotlin.math.abs((before shr 16 and 255) - (after shr 16 and 255)),
                    kotlin.math.abs((before shr 8 and 255) - (after shr 8 and 255)),
                    kotlin.math.abs((before and 255) - (after and 255)),
                )
                if (delta >= 24) hits++
            }
            return hits >= 12
        }

        fun detect(vertical: Boolean, start: Int, direction: Int, from: Int, to: Int): Int? {
            val limit = if (vertical) width else height
            var at = start + direction * 4
            while (at in 1 until limit) {
                if (edge(vertical, at, from, to)) return at
                at += direction
            }
            return null
        }

        if (irregular) segment(pixels, width, height, touches, minimumFill = 30)?.let { return it }

        // Letterboxed video: find flat dark bands from inside the picture outwards.
        // A centered player button may interrupt a band; it isn't the picture boundary.
        val samples = IntArray(32)
        val levels = IntArray(height) { -2 }
        fun bandLevel(y: Int): Int {
            if (levels[y] != -2) return levels[y]
            for (i in samples.indices) {
                val x = (2 * i + 1) * width / (2 * samples.size)
                val c = pixels[y * width + x]
                samples[i] = maxOf(c shr 16 and 255, c shr 8 and 255, c and 255)
            }
            samples.sort()
            val level = samples[16]
            return (if (level <= 64 && samples.count { kotlin.math.abs(it - level) <= 7 } >= 26) level else -1)
                .also { levels[y] = it }
        }
        fun innerEdge(start: Int, dir: Int): Pair<Int, Int>? {
            val depth = (width / 48).coerceIn(3, 10)
            var y = start
            while (y + dir * (depth - 1) in 0 until height && y - dir * 2 in 0 until height) {
                val level = bandLevel(y)
                if (level >= 0 && (1 until depth).all { bandLevel(y + dir * it) in (level - 7).coerceAtLeast(0)..level + 7 }
                    && (1..2).all { bandLevel(y - dir * it) < 0 }) {
                    return (if (dir < 0) y + 1 else y) to level
                }
                y += dir
            }
            return null
        }
        val upper = innerEdge(minY, -1)
        val lower = innerEdge(maxY, 1)
        if (upper != null && lower != null && upper.first <= minY && lower.first > maxY &&
            lower.first - upper.first >= 14 && kotlin.math.abs(upper.second - lower.second) <= 10) {
            return Frame(0, upper.first, width, lower.first)
        }

        segment(pixels, width, height, touches)?.let { return it }

        val probe = (minOf(width, height) / 20).coerceAtLeast(5)
        val xFrom = (minX - probe).coerceAtLeast(0)
        val xTo = (maxX + probe).coerceAtMost(width)
        val yFrom = (minY - probe).coerceAtLeast(0)
        val yTo = (maxY + probe).coerceAtMost(height)
        val top = detect(false, minY, -1, xFrom, xTo) ?: return null
        val bottom = detect(false, maxY, 1, xFrom, xTo) ?: return null
        if (bottom - top < 14) return null
        val left = detect(true, minX, -1, top, bottom) ?: return null
        val right = detect(true, maxX, 1, top, bottom) ?: return null
        if (right - left < 14 || !edge(false, top, left, right) || !edge(false, bottom, left, right)) return null
        return Frame(left, top, right, bottom)
    }
}
