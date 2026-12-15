package com.taplus.enhance.popup

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/** White control frames in the portal window. Node bounds are in screen coordinates. */
class LayoutInspectorView(
    context: Context,
    private var nodes: List<LayoutNode>,
    private val onPick: (LayoutNode) -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val origin = IntArray(2)
    private val rect = RectF()
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = Color.WHITE
    }
    private var downNode: LayoutNode? = null
    private var selected: LayoutNode? = null
    private var accent = Color.WHITE

    fun update(nodes: List<LayoutNode>, selected: LayoutNode?, accent: Int) {
        if (this.nodes == nodes && this.selected == selected && this.accent == accent) return
        if (this.nodes != nodes) downNode = null
        this.nodes = nodes
        this.selected = selected
        this.accent = accent
        invalidate()
    }

    init { isClickable = true }

    private fun bounds(node: LayoutNode) {
        rect.set((node.left - origin[0]).toFloat(), (node.top - origin[1]).toFloat(),
            (node.right - origin[0]).toFloat(), (node.bottom - origin[1]).toFloat())
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(origin)
        canvas.drawColor(0x55000000)
        border.color = Color.WHITE
        for (node in nodes) {
            if (node == selected) continue
            bounds(node)
            canvas.drawRect(rect, border)
        }
        selected?.let { node ->
            bounds(node)
            border.color = accent
            canvas.drawRect(rect, border)
        }
    }

    private fun hit(x: Float, y: Float): LayoutNode? = nodes.asSequence().filter {
        x >= it.left && x <= it.right && y >= it.top && y <= it.bottom
    }.maxWithOrNull(compareBy<LayoutNode> { it.path.count { c -> c == '.' } }
        .thenByDescending { (it.right - it.left).toLong() * (it.bottom - it.top) }
        .thenBy { if (it.hasText || it.hasImage) 1 else 0 })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> downNode = hit(event.rawX, event.rawY)
            MotionEvent.ACTION_UP -> {
                val node = downNode
                downNode = null
                if (node != null && node.path == hit(event.rawX, event.rawY)?.path) post {
                    if (isShown) onPick(node)
                }
            }
            MotionEvent.ACTION_CANCEL -> downNode = null
        }
        return true
    }
}
