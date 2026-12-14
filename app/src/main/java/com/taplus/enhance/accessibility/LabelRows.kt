package com.taplus.enhance.accessibility

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import kotlin.math.abs

/** Some virtual views merge a column of labels into the group's contentDescription. */
internal object LabelRows {
    fun at(description: String, group: Rect, parent: Rect, controls: List<Rect>, point: PointF): String? {
        val labels = description.lines()
        if (labels.any { it.isBlank() } || controls.size < 2) return null
        val rows = controls.sortedBy { it.top }
        if (rows.zipWithNext().any { (a, b) -> a.bottom > b.top }) return null
        val left = rows.minOf { it.left }
        val right = rows.maxOf { it.right }
        val column = Rect(group)
        when {
            left >= group.centerX() -> column.right = left
            right <= group.centerX() -> column.left = right
            else -> return null
        }
        val height = rows.maxOf { it.height() }
        val heading = rows.first().top - group.top >= height * 0.75f
        val row = rows.indexOfFirst { point.y >= it.top && point.y < it.bottom }
        val index = if (row < 0) {
            if (!heading || group.top <= parent.top || point.y >= rows.first().top) return null
            column.bottom = rows.first().top
            0
        } else {
            column.top = rows[row].top
            column.bottom = rows[row].bottom
            // A clipped edge can hide entire controls while their labels remain in the node.
            lineIndex(row, rows.size, labels.size, heading, group.top <= parent.top, group.bottom >= parent.bottom)
                ?: return null
        }
        if (!column.contains(point.x.toInt(), point.y.toInt())) return null
        group.set(column)
        return labels.getOrNull(index)
    }

    internal fun lineIndex(
        row: Int, count: Int, lines: Int, heading: Boolean, clippedTop: Boolean, clippedBottom: Boolean,
    ): Int? {
        val offset = if (heading) 1 else 0
        if (lines < count + offset || (clippedTop && clippedBottom)) return null
        return when {
            clippedTop -> lines - count + row
            clippedBottom || lines == count + offset -> row + offset
            else -> null
        }
    }

    /** A column is only an estimate. Require visible ink near the gesture on a flat background. */
    fun tighten(bitmap: Bitmap, box: Rect, points: List<PointF>, padding: Int): Boolean {
        val w = box.width()
        val h = box.height()
        if (w < 4 || h < 4 || w.toLong() * h > 512_000) return false
        val line = IntArray(w)
        var left = w
        var top = h
        var right = 0
        var bottom = 0
        fun differs(a: Int, b: Int) = abs((a shr 8 and 255) - (b shr 8 and 255)) > 48 ||
            abs((a shr 16 and 255) - (b shr 16 and 255)) > 48 || abs((a and 255) - (b and 255)) > 48
        for (y in 0 until h step 3) {
            bitmap.getPixels(line, 0, w, box.left, box.top + y, w, 1)
            if (differs(line.first(), line.last())) continue
            for (x in 0 until w step 3) {
                if (!differs(line[x], line[0])) continue
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x)
                bottom = maxOf(bottom, y)
            }
        }
        if (right <= left || bottom <= top) return false
        box.intersect(box.left + left - padding, box.top + top - padding,
            box.left + right + padding, box.top + bottom + padding)
        val x = points.map { it.x }.average()
        val y = points.map { it.y }.average()
        return x >= box.left - padding && x < box.right + padding &&
            y >= box.top - padding && y < box.bottom + padding
    }
}
