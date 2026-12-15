package com.taplus.enhance.hooks

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import com.taplus.enhance.popup.LayoutNode
import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
import kotlin.math.hypot

/** A live, transparent gesture window. The portal starts its pick only after release. */
internal object PortalIntentBall {
    private var active: BallView? = null
    private val main = Handler(Looper.getMainLooper())
    private var terminal: Triple<String, Boolean, Long>? = null

    fun dismiss() { active?.close() }
    fun isVisible() = active != null
    fun finishSession(session: String?, cancelled: Boolean) {
        if (session == null) return
        val view = active?.takeIf { it.session == session }
        if (view == null) terminal = Triple(session, cancelled, SystemClock.uptimeMillis())
        else if (cancelled) view.cancel() else view.release()
    }

    fun updateLayout(pick: String, nodes: List<LayoutNode>) {
        main.post { active?.takeIf { it.pickId == pick }?.updateNodes(nodes) }
    }

    fun show(ctx: Context, nodes: List<LayoutNode>, session: String?, pickId: String,
             drop: (PointF) -> Unit, cancel: () -> Unit) {
        dismiss()
        try {
            val wm = ctx.getSystemService(WindowManager::class.java)
            val view = BallView(ctx, wm, nodes, session, pickId, drop, cancel)
            active = view
            val params = WindowManager.LayoutParams().apply {
                type = WindowManager.LayoutParams.TYPE_PHONE
                format = PixelFormat.TRANSLUCENT
                flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                gravity = Gravity.TOP or Gravity.LEFT
                width = ViewGroup.LayoutParams.MATCH_PARENT
                height = ViewGroup.LayoutParams.MATCH_PARENT
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setFitInsetsTypes(0)
                setTitle("TaplusIntentBall")
            }
            wm.addView(view, params)
            view.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
                private var handled = false
                override fun onDraw() {
                    if (handled) return
                    handled = true
                    view.post {
                        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnDrawListener(this)
                        if (active === view) {
                            view.handOffFromEdge()
                            terminal?.takeIf { it.first == session && SystemClock.uptimeMillis() - it.third in 0..1000 }?.let {
                                terminal = null
                                if (it.second) view.cancel() else view.release()
                            }
                        }
                    }
                }
            })
            L.i("IntentBall", "live ball attached pick=$pickId session=$session")
        } catch (e: Exception) {
            dismiss()
            L.w("IntentBall", "live ball unavailable: $e")
            cancel()
        }
    }

    private class BallView(ctx: Context, private val wm: WindowManager, private var nodes: List<LayoutNode>,
                           val session: String?, val pickId: String,
                           val drop: (PointF) -> Unit, val onCancel: () -> Unit) : FrameLayout(ctx) {
        private val renderer = XiaoAiIntentBall(ctx) { sideReturn ->
            if (sideReturn) cancel() else { animationDone = true; completeSelection() }
        }
        private val density = resources.displayMetrics.density
        private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(132, 170, 255); style = Paint.Style.STROKE; strokeWidth = 2f * density
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x16729cff }
        private var x = resources.displayMetrics.widthPixels / 2f
        private var y = resources.displayMetrics.heightPixels - renderer.radius * 2.5f
        private var dragging = false
        private var releaseRequested = false
        private var closed = false
        private var releasing = false
        private var animationDone = false
        private var selection: PointF? = null

        init {
            setWillNotDraw(false)
            addView(renderer.view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        private fun nx(value: Float) = value / width.coerceAtLeast(1)
        private fun ny(value: Float) = 1f - value / height.coerceAtLeast(1)
        private fun capturePoint(): PointF {
            val origin = IntArray(2)
            getLocationOnScreen(origin)
            return PointF(x + origin[0], y + origin[1])
        }
        private fun completeSelection() {
            val point = selection ?: return
            if (closed) return
            // 落点提交不能依赖小爱渲染器的 onReleaseComplete 动画回调；
            // 该回调缺失时 drop 会永远不执行，球就完全失效。
            close()
            // Removing the window precedes AES fetching and any fallback screenshot.
            drop(point)
        }

        fun close() {
            if (closed) return
            closed = true
            if (active === this) active = null
            runCatching { renderer.destroy() }.onFailure { L.w("IntentBall", "renderer destroy failed: $it") }
            if (isAttachedToWindow) wm.removeViewImmediate(this)
        }
        fun cancel() { if (!closed) { close(); onCancel() } }

        fun handOffFromEdge() {
            if (closed) return
            if (session.isNullOrEmpty()) {
                dragging = true
                renderer.spawn(nx(x), ny(y))
                move(x, y)
                if (releaseRequested) release()
                return
            }
            runCatching {
                val ready = context.contentResolver.call(android.net.Uri.parse("content://com.miui.home.gesture.enableState"),
                    "xiaoai_ball_ready", null, Bundle().apply { putString("session", session) }) ?: return
                if (ready.containsKey("finger_x") && ready.containsKey("finger_y")) {
                    val origin = IntArray(2)
                    getLocationOnScreen(origin)
                    val fx = ready.getFloat("finger_x") - origin[0]
                    val fy = ready.getFloat("finger_y") - origin[1]
                    dragging = true
                    renderer.enter(nx(ready.getFloat("edge_x") - origin[0]), ny(ready.getFloat("edge_y") - origin[1]), nx(fx), ny(fy))
                    move(fx, fy)
                    if (releaseRequested) release()
                }
            }.onFailure { L.w("IntentBall", "edge handoff unavailable: $it") }
        }

        fun release() {
            if (closed || releasing) return
            if (!dragging) { releaseRequested = true; return }
            releaseRequested = false
            releasing = true
            dragging = false
            selection = capturePoint()
            L.i("IntentBall", "ball released at ${selection!!.x.toInt()},${selection!!.y.toInt()}")
            renderer.release()
            completeSelection()
        }

        fun updateNodes(updated: List<LayoutNode>) { if (!closed) { nodes = updated; invalidate() } }

        private fun move(px: Float, py: Float) {
            x = px.coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
            y = py.coerceIn(0f, (height - 1).coerceAtLeast(0).toFloat())
            renderer.move(nx(x), ny(y))
            invalidate()
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean = onTouchEvent(event)
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (closed) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (releasing) return true
                    dragging = true
                    renderer.spawn(nx(event.x), ny(event.y))
                    move(event.x, event.y)
                }
                MotionEvent.ACTION_MOVE -> if (dragging) move(event.x, event.y)
                MotionEvent.ACTION_UP -> if (dragging) {
                    if (hypot(event.x-x, event.y-y) > 1f) move(event.x, event.y)
                    release()
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancel()
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            if (closed || Runtime.retired) { close(); return }
            super.onDraw(canvas)
            if (!dragging && !releasing) return
            val point = capturePoint()
            val node = nodes.asSequence().filter {
                point.x >= it.left && point.x < it.right && point.y >= it.top && point.y < it.bottom
            }.minWithOrNull(compareBy<LayoutNode> { (it.right-it.left).toLong()*(it.bottom-it.top) }.thenByDescending { it.depth }) ?: return
            val origin = IntArray(2)
            getLocationOnScreen(origin)
            val bounds = RectF((node.left-origin[0]).toFloat(), (node.top-origin[1]).toFloat(),
                (node.right-origin[0]).toFloat(), (node.bottom-origin[1]).toFloat())
            canvas.drawRoundRect(bounds, 12*density, 12*density, fillPaint)
            canvas.drawRoundRect(bounds, 12*density, 12*density, framePaint)
        }
    }
}
