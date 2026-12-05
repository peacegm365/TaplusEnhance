package com.taplus.enhance.hooks

/** Finds a rectangular image by looking for continuous edges around the touch points. */
internal object ImageBounds {
    data class Frame(val left: Int, val top: Int, val right: Int, val bottom: Int)

    fun find(pixels: IntArray, width: Int, height: Int, touches: List<Pair<Int, Int>>): Frame? {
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
