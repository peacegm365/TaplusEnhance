package com.taplus.enhance.hooks

import kotlin.math.abs
import kotlin.math.hypot

internal object DragGesture {
    fun atEdge(x: Float, width: Int, density: Float) = minOf(x, width - x) <= 32f * density

    fun isPull(startX: Float, x: Float, dy: Float, width: Int, density: Float): Boolean {
        val dx = abs(x - startX)
        // At the edge there may be no room to pull farther out. Ignore stationary jitter.
        if (atEdge(x, width, density)) return hypot(dx, dy) > 8f * density
        return dx > 28f * density && dx > abs(dy) * 1.3f
    }
}
