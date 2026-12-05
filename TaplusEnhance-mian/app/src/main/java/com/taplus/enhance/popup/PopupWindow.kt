package com.taplus.enhance.popup

import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.RelativeLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import com.taplus.enhance.util.FLog

/** 在宿主截图视图上方只加入底部卡片；屏幕其余区域仍由宿主处理。 */
class PopupWindow {
    private var root: ViewGroup? = null
    private var composeView: ComposeView? = null
    private var controlsView: FrameLayout? = null
    private var cardSlide: ValueAnimator? = null
    private var collapsed by mutableStateOf(false)
    private val location = IntArray(2)
    private var owners: ComposeOwners? = null
    private var shown = false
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
            val view = ComposeView(parent.context)
            composeView = view
            root = parent
            floating = parent.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            setTreeOwners(parent, own)
            setTreeOwners(view, own)
            view.visibility = View.INVISIBLE
            view.setContent { RecognitionSheet(SheetBus.model, floating) { action -> SheetBus.onUiAction(action) } }
            parent.addView(view, if (floating) RelativeLayout.LayoutParams(1, 1) else
                RelativeLayout.LayoutParams(-1, -2).apply { addRule(RelativeLayout.ALIGN_PARENT_BOTTOM) })
            val density = parent.resources.displayMetrics.density
            fun px(dp: Float) = (dp * density + 0.5f).toInt()
            val buttons = ComposeView(parent.context).apply {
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

    fun show(parent: ViewGroup): Boolean {
        if (composeView == null && !prepare(parent)) return false
        if (root !== parent) return false
        val card = composeView ?: return false
        val controls = controlsView ?: return false
        if (shown) return true
        shown = true
        collapsed = false
        if (floating) {
            layoutFloating()
            for (view in listOf(card, controls)) {
                view.alpha = 0f
                view.visibility = View.VISIBLE
                view.animate().alpha(1f).setDuration(ENTRY_MS).start()
            }
            return true
        }
        val distance = slideDistance(card)
        for (view in listOf(card, controls)) {
            view.animate().cancel()
            view.translationX = 0f
            view.translationY = distance
            view.visibility = View.VISIBLE
            view.animate().translationY(0f).setInterpolator(AccelerateDecelerateInterpolator())
                .setDuration(ENTRY_MS).start()
        }
        FLog.w("Popup", "sheet attached to host")
        return true
    }

    private fun toggle() {
        if (!shown) return
        val card = composeView ?: return
        val controls = controlsView ?: return
        card.animate().cancel()
        controls.animate().cancel()
        cardSlide?.cancel()
        collapsed = !collapsed
        val hide = collapsed
        if (floating) {
            card.alpha = 1f
            card.visibility = if (hide) View.INVISIBLE else View.VISIBLE
            return
        }
        // Keep the same laid-out card visible throughout both directions of the slide.
        card.visibility = View.VISIBLE
        cardSlide = ValueAnimator.ofFloat(card.translationY, if (hide) slideDistance(card) else 0f).apply {
            duration = ENTRY_MS
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val y = it.animatedValue as Float
                card.translationY = y
                if (hide && y >= slideDistance(card)) card.visibility = View.INVISIBLE
            }
            start()
        }
        if (!hide) {
            controls.animate().translationX(0f).translationY(0f).setDuration(ENTRY_MS)
                .setInterpolator(AccelerateDecelerateInterpolator()).start()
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

    fun slideOutThen(onEnd: () -> Unit) {
        val card = composeView
        val controls = controlsView
        if (card == null || controls == null || !shown) {
            onEnd()
            return
        }
        shown = false
        cardSlide?.cancel()
        card.animate().cancel()
        controls.animate().cancel()
        if (floating) {
            card.animate().alpha(0f).setDuration(EXIT_MS).start()
            controls.animate().alpha(0f).setDuration(EXIT_MS).withEndAction(onEnd).start()
            return
        }
        if (card.visibility == View.VISIBLE) {
            card.animate().translationY(slideDistance(card)).setDuration(EXIT_MS)
                .setInterpolator(DecelerateInterpolator()).start()
        }
        controls.animate().translationY(((root?.height ?: controls.bottom) - controls.top).toFloat())
            .setDuration(EXIT_MS).setInterpolator(DecelerateInterpolator()).withEndAction(onEnd).start()
    }

    fun isVisible(): Boolean = shown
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

    private fun setTreeOwners(view: View, own: ComposeOwners) {
        for (name in arrayOf(
            "androidx.lifecycle.ViewTreeLifecycleOwner",
            "androidx.lifecycle.ViewTreeViewModelStoreOwner",
            "androidx.savedstate.ViewTreeSavedStateRegistryOwner",
        )) {
            val cls = Class.forName(name)
            cls.methods.first { it.name == "set" && it.parameterTypes.size == 2 }
                .invoke(null, view, own)
        }
    }

    fun hide() {
        shown = false
        cardSlide?.cancel()
        cardSlide = null
        root?.removeOnLayoutChangeListener(floatingLayoutListener)
        composeView?.removeOnLayoutChangeListener(floatingLayoutListener)
        controlsView?.removeOnLayoutChangeListener(floatingLayoutListener)
        floating = false
        floatingX = Float.NaN
        floatingY = Float.NaN
        listOfNotNull(composeView, controlsView).forEach { view ->
            runCatching { view.animate().cancel() }
            runCatching { root?.removeView(view) }
        }
        runCatching { owners?.destroy() }
        composeView = null
        controlsView = null
        collapsed = false
        owners = null
        root = null
    }

    companion object {
        private const val ENTRY_MS = 300L
        private const val EXIT_MS = 200L

        fun toImageBitmap(b: Bitmap?): ImageBitmap? {
            if (b == null || b.isRecycled || b.width <= 0 || b.height <= 0) return null
            return runCatching { b.asImageBitmap() }.getOrNull()
        }
    }
}