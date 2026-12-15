package com.taplus.enhance.popup

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RelativeLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.taplus.enhance.ui.forModuleCompose
import com.taplus.enhance.util.FLog

/** 在宿主截图视图上方只加入底部卡片；屏幕其余区域仍由宿主处理。 */
class PopupWindow(private val screenshotView: View?) {
    private var root: ViewGroup? = null
    private var composeView: ComposeView? = null
    private var controlsView: FrameLayout? = null
    private var layoutFrames: LayoutInspectorView? = null
    private var cardSlide: ValueAnimator? = null
    private var collapsed by mutableStateOf(false)
    private val location = IntArray(2)
    private var owners: ComposeOwners? = null
    private val restoreRootOwners = mutableListOf<() -> Unit>()
    private var shown = false
    private var exiting = false
    private var floating = false
    private var floatingX = Float.NaN
    private var floatingY = Float.NaN
    private val floatingLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        layoutFloating()
    }

    /**
     * 预组合：窗口刚建好就把 ComposeView 建出来、内容组合完，藏到不可见。
     * 这样拉起时不需要创建 ComposeView / Owner / 主题 / backdrop，也不需要首帧组合。
     */
    fun prepare(parent: ViewGroup): Boolean {
        if (composeView != null) return root === parent
        return runCatching {
            val own = ComposeOwners().also { it.create() }
            owners = own
            val composeContext = parent.context.forModuleCompose()
            val view = ComposeView(composeContext)
            composeView = view
            root = parent
            floating = parent.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            // Compose resolves its window recomposer from the host content root,
            // before consulting the owners on the individual ComposeView.
            setTreeOwners(parent, own, restoreRootOwners)
            setTreeOwners(view, own)
            view.visibility = View.INVISIBLE
            view.setContent {
                RecognitionSheet(SheetBus.model, floating, ::updateLayoutFrames) { action -> SheetBus.onUiAction(action) }
            }
            parent.addView(view, if (floating) RelativeLayout.LayoutParams(1, 1) else
                RelativeLayout.LayoutParams(-1, -2).apply { addRule(RelativeLayout.ALIGN_PARENT_BOTTOM) })
            val density = parent.resources.displayMetrics.density
            fun px(dp: Float) = (dp * density + 0.5f).toInt()
            val buttons = ComposeView(composeContext).apply {
                setTreeOwners(this, own)
                setContent {
                    SheetControls(collapsed, ::toggle) { SheetBus.onUiAction("close") }
                }
            }
            val controls = object : FrameLayout(parent.context) {
                private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
                private var canDrag = false
                private var dragging = false
                private var lastX = 0f
                private var lastY = 0f

                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            canDrag = floating || collapsed
                            dragging = false
                            lastX = event.rawX
                            lastY = event.rawY
                        }
                        MotionEvent.ACTION_MOVE -> if (canDrag) {
                            val dx = event.rawX - lastX
                            val dy = event.rawY - lastY
                            if (!dragging && dx * dx + dy * dy > slop * slop) {
                                dragging = true
                                // A swipe on either button moves the group instead of triggering a click.
                                val cancel = MotionEvent.obtain(event)
                                cancel.action = MotionEvent.ACTION_CANCEL
                                try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                            }
                            if (dragging) {
                                lastX = event.rawX
                                lastY = event.rawY
                                dragControls(dx, dy)
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            canDrag = false
                            if (dragging) {
                                dragging = false
                                return true
                            }
                        }
                    }
                    return super.dispatchTouchEvent(event)
                }
            }.apply {
                visibility = View.INVISIBLE
                addView(buttons, FrameLayout.LayoutParams(-2, -2))
            }
            controlsView = controls
            parent.addView(controls, RelativeLayout.LayoutParams(-2, -2).apply {
                if (!floating) {
                    addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                    addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                    rightMargin = px(16f)
                    bottomMargin = px(SheetHeight.value + 10f)
                }
            })
            if (floating) {
                parent.addOnLayoutChangeListener(floatingLayoutListener)
                view.addOnLayoutChangeListener(floatingLayoutListener)
                controls.addOnLayoutChangeListener(floatingLayoutListener)
                layoutFloating()
            }
            view.createComposition()
            buttons.createComposition()
            FLog.w("Popup", "sheet precomposed")
            true
        }.onFailure {
            FLog.w("Popup", "sheet preload failed: $it")
            hide()
        }.getOrDefault(false)
    }

    private fun updateLayoutFrames(nodes: List<LayoutNode>, selected: LayoutNode?, accent: Int) {
        val parent = root ?: return
        val wasVisible = hasLayoutFrames()
        if (nodes.isEmpty()) {
            layoutFrames?.visibility = View.GONE
            if (wasVisible) screenshotView?.invalidate()
            return
        }
        val frames = layoutFrames ?: LayoutInspectorView(parent.context, nodes) { node ->
            val index = SheetBus.model.layoutNodes.indexOf(node)
            if (index >= 0) SheetBus.onUiAction("layoutNode:$index")
        }.also { inspector ->
            inspector.translationZ = ((0 until parent.childCount).maxOfOrNull { parent.getChildAt(it).z } ?: 0f) + 1f
            parent.addView(inspector, RelativeLayout.LayoutParams(-1, -1))
            // The card and its controls must still draw and receive touches above the frames.
            composeView?.z = inspector.z + 1f
            controlsView?.z = inspector.z + 1f
            layoutFrames = inspector
        }
        frames.update(nodes, selected, accent)
        frames.visibility = View.VISIBLE
        if (!wasVisible) screenshotView?.invalidate()
    }

    fun hasLayoutFrames(): Boolean = layoutFrames?.visibility == View.VISIBLE

    fun show(parent: ViewGroup): Boolean {
        if (composeView == null && !prepare(parent)) return false
        if (root !== parent) return false
        val card = composeView ?: return false
        val controls = controlsView ?: return false
        if (shown) return true
        if (exiting) return false
        shown = true
        collapsed = false
        val observer = parent.viewTreeObserver
        observer.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val active = shown && root === parent && !collapsed
                if (active && (!parent.isShown || card.height == 0 || controls.height == 0)) return true
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                if (!active) return true
                if (floating) {
                    layoutFloating()
                    card.alpha = 0f
                    controls.alpha = 0f
                } else {
                    card.translationY = slideDistance(card)
                    controls.translationY = (parent.height - controls.top).toFloat()
                }
                card.visibility = View.VISIBLE
                controls.visibility = View.VISIBLE
                parent.postOnAnimation {
                    if (shown && root === parent && !collapsed) animateSheet(open = true, moveControls = true)
                }
                return true
            }
        })
        parent.invalidate()
        FLog.w("Popup", "sheet attached to host")
        return true
    }

    private fun toggle() {
        if (!shown) return
        collapsed = !collapsed
        animateSheet(open = !collapsed, moveControls = !collapsed)
    }

    private fun animateSheet(open: Boolean, moveControls: Boolean, onEnd: () -> Unit = {}) {
        val parent = root ?: return
        val card = composeView ?: return
        val controls = controlsView ?: return
        cardSlide?.cancel()
        if (open) {
            card.visibility = View.VISIBLE
            if (moveControls) controls.visibility = View.VISIBLE
        }
        val start = if (floating) card.alpha else card.translationY
        val end = if (floating) (if (open) 1f else 0f) else (if (open) 0f else slideDistance(card))
        val controlX = controls.translationX
        val controlY = controls.translationY
        val controlAlpha = controls.alpha
        val controlsEndY = if (open) 0f else (parent.height - controls.top).toFloat()
        cardSlide = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (open) ENTRY_MS else EXIT_MS
            interpolator = if (open) ENTER_CURVE else EXIT_CURVE
            addUpdateListener {
                val f = it.animatedValue as Float
                val value = start + (end - start) * f
                if (floating) card.alpha = value else card.translationY = value
                if (moveControls) {
                    if (floating) {
                        controls.alpha = controlAlpha + ((if (open) 1f else 0f) - controlAlpha) * f
                    } else {
                        if (open) controls.translationX = controlX * (1f - f)
                        controls.translationY = controlY + (controlsEndY - controlY) * f
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    cardSlide = null
                    if (!open) {
                        card.visibility = View.INVISIBLE
                        if (moveControls) controls.visibility = View.INVISIBLE
                    }
                    onEnd()
                }
            })
            start()
        }
    }

    private fun layoutFloating(dx: Float = 0f, dy: Float = 0f) {
        val parent = root ?: return
        val card = composeView ?: return
        val controls = controlsView ?: return
        if (!floating || parent.width <= 0 || parent.height <= 0) return
        val density = parent.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density + 0.5f).toInt()
        val insets = ViewCompat.getRootWindowInsets(parent)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        val left = maxOf(parent.paddingLeft, insets?.left ?: 0) + px(10)
        val top = maxOf(parent.paddingTop, insets?.top ?: 0) + px(10)
        val right = parent.width - maxOf(parent.paddingRight, insets?.right ?: 0) - px(10)
        val bottom = parent.height - maxOf(parent.paddingBottom, insets?.bottom ?: 0) - px(10)
        val availableW = (right - left).coerceAtLeast(1)
        val availableH = (bottom - top).coerceAtLeast(1)
        val width = minOf(px(360), (availableW * 0.60f).toInt().coerceAtLeast(1))
        val header = px(54)
        val height = minOf(px(320), (availableH * 0.85f).toInt() - header).coerceAtLeast(1)
        val params = card.layoutParams
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            card.layoutParams = params
        }
        val maxX = (right - width).coerceAtLeast(left).toFloat()
        val maxY = (bottom - height - header).coerceAtLeast(top).toFloat()
        floatingX = ((if (floatingX.isNaN()) maxX else floatingX) + dx).coerceIn(left.toFloat(), maxX)
        floatingY = ((if (floatingY.isNaN()) maxY else floatingY) + dy).coerceIn(top.toFloat(), maxY)
        card.translationX = floatingX - card.left
        card.translationY = floatingY + header - card.top
        controls.translationX = floatingX + (width - controls.width).coerceAtLeast(0) - controls.left
        controls.translationY = floatingY - controls.top
    }

    private fun dragControls(dx: Float, dy: Float) {
        if (floating) {
            layoutFloating(dx, dy)
            return
        }
        val parent = root ?: return
        val view = controlsView ?: return
        view.translationX = (view.translationX + dx)
            .coerceIn(-view.left.toFloat(), (parent.width - view.right).coerceAtLeast(0).toFloat())
        view.translationY = (view.translationY + dy)
            .coerceIn(-view.top.toFloat(), (parent.height - view.bottom).coerceAtLeast(0).toFloat())
    }

    fun slideOutThen(onEnd: () -> Unit): Boolean {
        if (exiting) return true
        val parent = root ?: return false
        if (!shown || !parent.isShown || !parent.isAttachedToWindow) return false
        shown = false
        exiting = true
        animateSheet(open = false, moveControls = true, onEnd = onEnd)
        return true
    }

    fun isVisible(): Boolean = shown || exiting
    fun hasParent(parent: Any?): Boolean = root != null && root === parent
    fun isCollapsed(): Boolean = collapsed

    fun contains(x: Float, y: Float): Boolean = shown &&
        (contains(controlsView, x, y) || (!collapsed && contains(composeView, x, y)))

    private fun contains(view: View?, x: Float, y: Float): Boolean {
        if (view == null || view.visibility != View.VISIBLE) return false
        view.getLocationOnScreen(location)
        return x >= location[0] && x < location[0] + view.width &&
            y >= location[1] && y < location[1] + view.height
    }

    private fun slideDistance(card: View): Float =
        (if (card.height > 0) card.height else root?.height ?: 0).toFloat()

    private fun setTreeOwners(view: View, own: ComposeOwners, restore: MutableList<() -> Unit>? = null) {
        for (name in arrayOf(
            "androidx.lifecycle.ViewTreeLifecycleOwner",
            "androidx.lifecycle.ViewTreeViewModelStoreOwner",
            "androidx.savedstate.ViewTreeSavedStateRegistryOwner",
        )) {
            val cls = Class.forName(name)
            val set = cls.methods.first { it.name == "set" && it.parameterTypes.size == 2 }
            if (restore != null) {
                val get = cls.getMethod("get", View::class.java)
                // Reuse an existing host owner rather than overwrite it.
                if (get.invoke(null, view) != null) continue
                restore.add { if (get.invoke(null, view) === own) set.invoke(null, view, null) }
            }
            set.invoke(null, view, own)
        }
    }

    fun hide() {
        shown = false
        exiting = false
        cardSlide?.cancel()
        cardSlide = null
        root?.removeOnLayoutChangeListener(floatingLayoutListener)
        composeView?.removeOnLayoutChangeListener(floatingLayoutListener)
        controlsView?.removeOnLayoutChangeListener(floatingLayoutListener)
        floating = false
        floatingX = Float.NaN
        floatingY = Float.NaN
        listOfNotNull(composeView, controlsView, layoutFrames).forEach { view ->
            runCatching { view.animate().cancel() }
            runCatching { root?.removeView(view) }
        }
        runCatching { owners?.destroy() }
        restoreRootOwners.forEach { restore -> runCatching(restore) }
        restoreRootOwners.clear()
        composeView = null
        controlsView = null
        layoutFrames = null
        collapsed = false
        owners = null
        root = null
    }

    companion object {
        // iOS-style settle: fast initial motion with a critically damped, no-bounce tail.
        private fun spring(t: Float, response: Float): Float {
            val x = t * response
            val end = 1f - (1f + response) * kotlin.math.exp(-response)
            return ((1f - (1f + x) * kotlin.math.exp(-x)) / end).coerceIn(0f, 1f)
        }

        private val ENTER_CURVE = TimeInterpolator { spring(it, 8f) }
        private val EXIT_CURVE = TimeInterpolator { 1f - spring(1f - it, 5f) }
        private const val ENTRY_MS = 320L
        private const val EXIT_MS = 230L

        fun toImageBitmap(b: Bitmap?): ImageBitmap? {
            if (b == null || b.isRecycled || b.width <= 0 || b.height <= 0) return null
            return runCatching { b.asImageBitmap() }.getOrNull()
        }
    }
}
