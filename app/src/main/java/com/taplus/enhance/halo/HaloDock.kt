// Adapted from HyperHalo's PortalOverlayController (GPL-3.0). See NOTICE.md.
package com.taplus.enhance.halo

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.util.TypedValue
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.taplus.enhance.hooks.DragGesture
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal class HaloDock(
    private val ctx: Context,
    private val origin: PointF,
    label: String?,
    image: Bitmap?,
    pinned: List<Item>,
    private val onError: (Throwable) -> Unit,
    private val subAction: (SubAction) -> Unit,
) {
    class Item(val title: String, val icon: Bitmap, val actions: List<SubAction> = emptyList(), val drop: () -> Unit)
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val metrics = OverlayDesignTokens.getSafeScreenMetrics(wm, ctx.resources)
    private val dark = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val density = ctx.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val frames = Choreographer.getInstance()
    private val rows = linkedMapOf<View, Item>()
    private val loc = IntArray(2)
    private val hasPinnedZone = pinned.isNotEmpty()
    private val dialogAnimators = mutableMapOf<Dialog, ValueAnimator>()
    private var dockExpanded = false
    private var targetsReady = false
    private val dockWidth = dp(66)
    private val rail = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = true
        clipToPadding = true
        setPadding(dp(3), dp(8), dp(3), dp(8))
    }
    private val apps = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        clipToPadding = false
        setPadding(dp(6), dp(4), dp(6), dp(4))
    }
    private val footer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        clipToPadding = false
        setPadding(dp(6), dp(4), dp(6), dp(4))
        visibility = if (hasPinnedZone) View.VISIBLE else View.GONE
    }
    private val scroll: MaxHeightScrollView
    private val backdrop = FrameLayout(ctx).apply {
        setBackgroundColor(Color.parseColor(if (dark) "#16000000" else "#0A000000"))
        alpha = 0f
    }
    private val glassCard = image == null
    private val card = if (image == null) textCard(label.orEmpty()) else imageCard(image)
    private val dragCard = if (glassCard) card else card.getChildAt(0)
    private val lift = dialog()
    private val dock = dialog()
    private val capsule = SecondaryCapsule(ctx, wm, dark) { dialog() }
    private var side: PortalSide? = null
    private var hovered: View? = null
    private var lastX = origin.x
    private var lastY = origin.y
    private var pulled = false
    private var closed = false
    private var moving = false
    private var dockHover = false
    private var liftReady = false
    private var lastHaptic = 0L
    private var framePending = false
    private var scrollVelocity = 0f
    private var lastScrollFrame = 0L
    private var scrollRemainder = 0f
    private val frame = Choreographer.FrameCallback { time ->
        framePending = false
        if (!closed) runCatching { update(time, releasing = false) }.onFailure(onError)
    }

    private fun dp(n: Int) = (n * density).roundToInt()
    private fun rounded(radius: Int, color: Int = Color.TRANSPARENT) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }
    private fun dialog() = Dialog(ctx, android.R.style.Theme_Translucent_NoTitleBar).apply {
        setCancelable(false)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setType(WindowManager.LayoutParams.TYPE_PHONE)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or WindowManager.LayoutParams.FLAG_SECURE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            attributes = attributes.apply {
                OverlayDesignTokens.configureEdgeToEdgeWindow(this)
                gravity = Gravity.TOP or Gravity.LEFT
            }
        }
    }
    private fun animateDialogWindow(
        dialog: Dialog?,
        fromX: Int?,
        toX: Int?,
        fromAlpha: Float,
        toAlpha: Float,
        durationMs: Long,
        interpolator: TimeInterpolator,
        onEnd: (() -> Unit)? = null
    ) {
        if (dialog == null) {
            onEnd?.invoke()
            return
        }
        dialogAnimators.remove(dialog)?.cancel()

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = interpolator
            var cancelled = false
            addUpdateListener { anim ->
                val win = dialog.window ?: return@addUpdateListener
                if (!dialog.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                val f = anim.animatedFraction
                val lp = win.attributes
                if (fromX != null && toX != null) {
                    lp.x = (fromX + (toX - fromX) * f).roundToInt()
                }
                lp.alpha = fromAlpha + (toAlpha - fromAlpha) * f
                runCatching { win.windowManager.updateViewLayout(win.decorView, lp) }.onFailure { win.attributes = lp }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                    if (dialogAnimators[dialog] === animation) {
                        dialogAnimators.remove(dialog)
                    }
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (dialogAnimators[dialog] === animation) {
                        dialogAnimators.remove(dialog)
                    }
                    if (!cancelled) {
                        onEnd?.invoke()
                    }
                }
            })
        }
        dialogAnimators[dialog] = animator
        animator.start()
    }

    private fun textCard(label: String): FrameLayout {
        val textView = TextView(ctx).apply {
            text = label.trim().ifBlank { "拖拽到侧边图标" }
            setTextColor(
                if (dark) BackdropContrastResolver.LIGHT_TEXT_COLOR
                else BackdropContrastResolver.DARK_TEXT_COLOR
            )
            setShadowLayer(
                dp(2).toFloat(),
                0f,
                0f,
                if (dark) BackdropContrastResolver.LIGHT_TEXT_SHADOW
                else BackdropContrastResolver.DARK_TEXT_SHADOW
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(176)
            setPadding(dp(15), dp(11), dp(15), dp(11))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        return FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            addView(textView)
        }
    }

    private fun imageCard(image: Bitmap): FrameLayout {
        val pad = dp(18)
        val wrapper = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(pad, pad, pad, pad)
        }
        val maxSide = dp(108)
        val safeW = image.width.coerceAtLeast(1)
        val safeH = image.height.coerceAtLeast(1)
        val ratio = safeW.toFloat() / safeH.toFloat()
        val targetW = if (ratio >= 1f) maxSide else (maxSide * ratio).toInt().coerceAtLeast(dp(64))
        val targetH = if (ratio >= 1f) (maxSide / ratio).toInt().coerceAtLeast(dp(64)) else maxSide

        val frameRadius = dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat()
        val frame = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(targetW, targetH)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = frameRadius
            }
            foreground = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = frameRadius
                setStroke(dp(2), Color.parseColor(if (dark) "#66FFFFFF" else "#CCFFFFFF"))
            }
            elevation = dp(7).toFloat()
            clipChildren = false
            clipToPadding = false
            outlineAmbientShadowColor = Color.parseColor(if (dark) "#33000000" else "#1F000000")
            outlineSpotShadowColor = Color.parseColor(if (dark) "#40000000" else "#2E000000")
        }
        val img = ImageView(ctx).apply {
            setImageBitmap(image)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, frameRadius)
                }
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        frame.addView(img)
        wrapper.addView(frame)
        return wrapper
    }

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cappedSpec)
        }
    }

    init {
        pinned.forEachIndexed { idx, item ->
            val slotFrame = FrameLayout(ctx).apply {
                val size = dp(48)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    bottomMargin = if (idx == pinned.lastIndex) 0 else dp(6)
                }
                clipChildren = false
                clipToPadding = false
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = dp(OverlayDesignTokens.PINNED_SLOT_RADIUS_DP).toFloat()
                }
                setPadding(dp(2), dp(2), dp(2), dp(2))
            }
            val iconView = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setImageBitmap(item.icon)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            slotFrame.addView(iconView)
            slotFrame.contentDescription = item.title
            footer.addView(slotFrame)
            rows[slotFrame] = item
        }
        val dividerThickness = dp(1).coerceAtLeast(1)
        val dividerGroup = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(38), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
            visibility = if (hasPinnedZone) View.VISIBLE else View.GONE
        }
        val topEtch = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dividerThickness)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#4DFFFFFF" else "#33000000"))
                cornerRadius = dividerThickness / 2f
            }
        }
        dividerGroup.addView(topEtch)
        val dockVerticalPadPx = dp(16)
        val pinnedReservePx = if (hasPinnedZone) {
            pinned.size * dp(48) +
                (pinned.size - 1).coerceAtLeast(0) * dp(6) +
                dp(22) +
                dockVerticalPadPx
        } else {
            dockVerticalPadPx
        }
        val totalMaxDockH = (metrics.height * 0.58f).toInt()
        val scrollMaxH = (totalMaxDockH - pinnedReservePx).coerceAtLeast(dp(254))
        scroll = MaxHeightScrollView(ctx, scrollMaxH).apply {
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BOUNDS
            layoutParams = LinearLayout.LayoutParams(
                dp(60),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(apps)
        }
        rail.addView(scroll)
        rail.addView(dividerGroup)
        rail.addView(footer)
    }

    /** Snapshot the actual slot hierarchy without showing either overlay window. */
    fun previewRail(): Bitmap {
        rail.measure(View.MeasureSpec.makeMeasureSpec(dockWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        rail.layout(0, 0, dockWidth, rail.measuredHeight)
        rail.background = rounded(OverlayDesignTokens.PANEL_RADIUS_DP,
            Color.parseColor(if (dark) "#ED333438" else "#EDF6F7FA"))
        val scale = 132f / dockWidth
        val bitmap = Bitmap.createBitmap(132, (rail.height * scale).roundToInt(), Bitmap.Config.ARGB_8888)
        rail.draw(android.graphics.Canvas(bitmap).apply { scale(scale, scale) })
        return bitmap
    }

    fun setApps(targets: List<Item>) {
        if (closed || targetsReady) return
        targetsReady = true
        targets.forEachIndexed { idx, item ->
            val slotFrame = FrameLayout(ctx).apply {
                val size = dp(48)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    bottomMargin = if (idx == targets.lastIndex) 0 else dp(8)
                }
                clipChildren = false
                clipToPadding = false
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = dp(12).toFloat()
                }
                setPadding(dp(1), dp(1), dp(1), dp(1))
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        val pad = dp(1)
                        val w = v.width - pad * 2
                        val h = v.height - pad * 2
                        if (w > 0 && h > 0) {
                            val r = w * (11f / 46f)
                            outline.setRoundRect(pad, pad, v.width - pad, v.height - pad, r)
                            outline.alpha = 0.85f
                        }
                    }
                }
                outlineAmbientShadowColor = Color.parseColor(if (dark) "#29000000" else "#16000000")
                outlineSpotShadowColor = Color.parseColor(if (dark) "#4D000000" else "#26000000")
            }

            val iconView = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(item.icon)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            slotFrame.addView(iconView)
            slotFrame.contentDescription = item.title
            apps.addView(slotFrame)
            rows[slotFrame] = item
        }
        // The reference reveals both groups together, including when there are no app matches.
        rail.post {
            if (!closed) {
                dock.window?.decorView?.invalidateOutline()
                scheduleFrame()
            }
        }
    }

    private fun animateAppIcons(interpolator: TimeInterpolator) {
        repeat(apps.childCount) { idx ->
            val icon = (apps.getChildAt(idx) as ViewGroup).getChildAt(0)
            icon.animate().cancel()
            icon.scaleX = 0.94f
            icon.scaleY = 0.94f
            icon.translationY = dp(6).toFloat()
            icon.animate().scaleX(1f).scaleY(1f).translationY(0f)
                .setStartDelay(idx.coerceAtMost(6) * 10L)
                .setDuration(160L).setInterpolator(interpolator)
                .withEndAction { icon.animate().setStartDelay(0L) }.start()
        }
    }

    private fun configure(dialog: Dialog, view: View, title: String, radius: Int, width: Int = WRAP_CONTENT) {
        val win = requireNotNull(dialog.window)
        if (view.parent == null) dialog.setContentView(view, ViewGroup.LayoutParams(width, WRAP_CONTENT))
        win.setTitle(title)
        if (dialog !== lift || glassCard) runCatching {
            HyperMaterialHelper.applyWindowGlassBlur(ctx, win, dp(radius).toFloat(), dark, smoothCorner = dialog !== lift)
        }.onFailure {
            win.setBackgroundDrawable(rounded(radius, if (dark) 0xf02a2a30.toInt() else 0xf0f8f9ff.toInt()))
        }
        win.setLayout(width, WRAP_CONTENT)
    }

    // Keep the dim backdrop behind the lifted card.
    private fun showBackdrop() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT
        ).apply {
            title = "TaplusDragBackdrop"
            gravity = Gravity.TOP or Gravity.LEFT
            OverlayDesignTokens.configureEdgeToEdgeWindow(this)
        }
        wm.addView(backdrop, params)
        backdrop.animate().alpha(1f).setDuration(150L).start()
    }

    fun show() {
        showBackdrop()
        configure(dock, rail, "TaplusDragDock", 20, dockWidth)
        requireNotNull(dock.window).apply {
            // Android caps non-touchable TYPE_PHONE windows at 80% opacity, including their icons.
            // Keep the dock non-focusable and non-modal; the active drag already has its pointer stream.
            clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            attributes = attributes.apply {
                gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL
                x = -(dockWidth + dp(80))
                alpha = 1f
            }
        }
        dock.show()
        card.measure(0, 0)
        configure(lift, card, "TaplusDragCard", 18)
        val win = requireNotNull(lift.window)
        win.attributes = win.attributes.apply {
            x = cardX(origin.x)
            y = cardY(origin.y)
            if (glassCard) alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
        }
        if (glassCard) {
            HyperMaterialHelper.resolveScaleTargetView(win).apply {
                scaleX = 0.90f
                scaleY = 0.90f
            }
        } else {
            dragCard.alpha = 0f
            dragCard.scaleX = 0.84f
            dragCard.scaleY = 0.84f
        }
        lift.show()
        card.post {
            if (closed || !lift.isShowing) return@post
            if (glassCard) HyperMaterialHelper.runWhenMaterialReady(lift) { revealDragCard() }
            else revealDragCard()
        }
    }

    private fun revealDragCard() {
        if (closed || liftReady || !lift.isShowing) return
        liftReady = true
        dragCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (glassCard) {
            val win = requireNotNull(lift.window)
            win.decorView.invalidateOutline()
            val st = HyperMaterialHelper.resolveScaleTargetView(win)
            if (win.decorView !== st) {
                win.decorView.scaleX = 1f
                win.decorView.scaleY = 1f
            }
            st.resetPivot()
            val scale = if (dockHover) 0.88f else 1f
            val interp = OverlayDesignTokens.enterInterpolator()
            st.animate().setStartDelay(0L).scaleX(scale).scaleY(scale)
                .setDuration(OverlayDesignTokens.CARD_ENTER_MS).setInterpolator(interp).start()
            animateDialogWindow(lift, null, null, win.attributes.alpha, if (dockHover) 0.90f else 1f,
                OverlayDesignTokens.CARD_ENTER_MS, interp)
        } else {
            val scale = if (dockHover) 0.78f else if (moving) 1.05f else 1f
            dragCard.animate().setStartDelay(0L).alpha(1f).scaleX(scale).scaleY(scale)
                .setDuration(175L).setInterpolator(OvershootInterpolator(1.15f)).start()
        }
    }

    private fun updateDialogWindowPosition(dialog: Dialog, x: Int, y: Int) {
        val win = dialog.window ?: return
        val lp = win.attributes
        if (lp.x == x && lp.y == y) return
        lp.x = x
        lp.y = y
        runCatching {
            win.windowManager.updateViewLayout(win.decorView, lp)
        }.onFailure {
            win.attributes = lp
        }
    }

    private fun expandOrSwitchDock(newSide: PortalSide) {
        val switching = side != null
        side = newSide
        dragCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (!switching) {
            enterDock(newSide)
            return
        }
        dockExpanded = false
        select(null)
        resetScroll()
        setDockHover(false)
        val lp = requireNotNull(dock.window).attributes
        animateDialogWindow(dock, lp.x, -dp(24), lp.alpha, 0f, 95L, AccelerateInterpolator()) {
            if (!closed && side == newSide) {
                scroll.scrollTo(0, 0)
                enterDock(newSide)
            }
        }
    }

    private fun enterDock(target: PortalSide) {
        val win = requireNotNull(dock.window)
        win.attributes = win.attributes.apply {
            gravity = (if (target == PortalSide.LEFT) Gravity.LEFT else Gravity.RIGHT) or Gravity.CENTER_VERTICAL
            x = -dockWidth
            alpha = 1f
        }
        HyperMaterialHelper.runWhenMaterialReady(dock) {
            if (closed || !dock.isShowing || side != target) return@runWhenMaterialReady
            dockExpanded = true
            val curve = OverlayDesignTokens.enterInterpolator()
            animateAppIcons(curve)
            animateDialogWindow(dock, -dockWidth, dp(11), 1f, 1f, OverlayDesignTokens.PANEL_ENTER_MS, curve) {
                scheduleFrame()
            }
            scheduleFrame()
        }
    }

    fun move(x: Float, y: Float, pulled: Boolean) {
        if (closed) return
        lastX = x
        lastY = y
        this.pulled = pulled
        scheduleFrame()
    }
    private fun scheduleFrame() {
        if (closed || framePending) return
        framePending = true
        frames.postFrameCallback(frame)
    }
    private fun cardX(x: Float) = (x - card.measuredWidth / 2f).roundToInt()
        .coerceIn(0, (metrics.width - card.measuredWidth).coerceAtLeast(0))
    private fun cardY(y: Float) = (y - card.measuredHeight / 2f).roundToInt()
        .coerceIn(metrics.topInset, (metrics.height - metrics.bottomInset - card.measuredHeight).coerceAtLeast(metrics.topInset))
    private fun update(time: Long, releasing: Boolean) {
        if (!moving && hypot(lastX - origin.x, lastY - origin.y) > dp(6)) {
            moving = true
            if (!glassCard && liftReady && !releasing) {
                dragCard.animate()
                    .setStartDelay(0L)
                    .scaleX(1.05f)
                    .scaleY(1.05f)
                    .setDuration(90L)
                    .setInterpolator(OverlayDesignTokens.hoverInterpolator())
                    .start()
            }
        }
        if (targetsReady && !releasing) {
            val edge = DragGesture.atEdge(lastX, metrics.width, density)
            if (pulled || (side == null && edge)) {
                val anchor = if (edge) lastX else origin.x
                val next = SmartHoldSideResolver.resolveNextSide(side, lastX, anchor, metrics.width, dp(20).toFloat())
                if (next != null && next != side) expandOrSwitchDock(next)
            }
        }
        if (!moving) return
        if (!releasing) {
            val w = card.width.coerceAtLeast(dp(108))
            val h = card.height.coerceAtLeast(dp(64))
            updateDialogWindowPosition(lift, (lastX - w / 2f).roundToInt(), (lastY - h / 2f).roundToInt())
        }
        if (!pulled) return
        if (capsule.isShowing && capsule.updatePointer(lastX, lastY)) resetScroll() else updateHover(time, releasing)
    }

    private fun resetScroll() {
        scrollVelocity = 0f
        lastScrollFrame = 0L
        scrollRemainder = 0f
    }
    private fun updateHover(time: Long, releasing: Boolean) {
        if (!dockExpanded || !dock.isShowing || rail.height == 0) return
        // Final hit-testing uses the latest coordinates but never scrolls or opens a window on release.
        rail.getLocationOnScreen(loc)
        val inward = dp(if (dockHover && !releasing) 56 else 38)
        val outward = dp(24)
        val left = loc[0] - if (side == PortalSide.LEFT) outward else inward
        val right = loc[0] + rail.width + if (side == PortalSide.LEFT) inward else outward
        if (lastX < left || lastX > right) {
            resetScroll()
            select(null, releasing)
            setDockHover(false)
            return
        }
        val dockTop = loc[1]
        if (!releasing && scroll.height > 0) {
            scroll.getLocationOnScreen(loc)
            scrollVelocity = computeAutoScrollStepDp(lastY, loc[1].toFloat(), (loc[1] + scroll.height).toFloat(),
                (dockTop + rail.height).toFloat(), hasPinnedZone, scroll.canScrollVertically(-1),
                scroll.canScrollVertically(1), density) * 60f * density
            if (scrollVelocity != 0f) {
                val dtSec = if (lastScrollFrame == 0L) 1f / 120f else
                    (time - lastScrollFrame).coerceIn(1_000_000L, 40_000_000L) / 1_000_000_000f
                lastScrollFrame = time
                if (scrollRemainder * scrollVelocity < 0f) scrollRemainder = 0f
                scrollRemainder += scrollVelocity * dtSec
                val wholePx = scrollRemainder.toInt()
                if (wholePx != 0) {
                    scrollRemainder -= wholePx
                    scroll.scrollBy(0, wholePx)
                }
                select(null)
                setDockHover(true)
                scheduleFrame()
                return
            }
        }
        resetScroll()
        val hit = findHitTargetInColumn(lastY, dockTop)
        select(hit, releasing)
        if (!releasing) setDockHover(hit != null)
    }

    private fun computeProgressiveScrollStepDp(depthDp: Float, edgeZoneDp: Float = 48f): Float {
        if (depthDp <= 0f) return 0f
        val edgeProgress = (depthDp / edgeZoneDp).coerceIn(0f, 1f)
        val outsideProgress = ((depthDp - edgeZoneDp) / 140f).coerceIn(0f, 1.4f)
        return (1.5f + 4.0f * edgeProgress * edgeProgress + 24.0f * outsideProgress * outsideProgress)
            .coerceAtMost(38f)
    }

    private fun computeAutoScrollStepDp(
        rawY: Float,
        scrollTop: Float,
        scrollBottom: Float,
        dockBottom: Float,
        hasPinnedZone: Boolean,
        canScrollUp: Boolean,
        canScrollDown: Boolean,
        density: Float
    ): Float {
        if (density <= 0f) return 0f
        val edgeZoneDp = 48f
        val edgeZonePx = edgeZoneDp * density

        if (rawY < scrollTop + edgeZonePx && canScrollUp) {
            val depthDp = ((scrollTop + edgeZonePx) - rawY) / density
            return -computeProgressiveScrollStepDp(depthDp, edgeZoneDp)
        }

        if (hasPinnedZone) {
            val pinnedGuardBottom = dockBottom + 12f * density
            // Never scroll while the dragged card/finger is hovering over the fixed bottom utility zone.
            if (rawY >= scrollBottom && rawY <= pinnedGuardBottom) {
                return 0f
            }
            if (rawY > pinnedGuardBottom && canScrollDown) {
                val depthDp = edgeZoneDp + (rawY - pinnedGuardBottom) / density
                return computeProgressiveScrollStepDp(depthDp, edgeZoneDp)
            }
            if (rawY > scrollBottom - edgeZonePx && rawY < scrollBottom && canScrollDown) {
                val depthDp = (rawY - (scrollBottom - edgeZonePx)) / density
                return computeProgressiveScrollStepDp(depthDp, edgeZoneDp)
            }
        } else {
            if (rawY > scrollBottom - edgeZonePx && canScrollDown) {
                val depthDp = (rawY - (scrollBottom - edgeZonePx)) / density
                return computeProgressiveScrollStepDp(depthDp, edgeZoneDp)
            }
        }
        return 0f
    }

    private fun findHitTargetInColumn(rawY: Float, dockTop: Int): View? {
        val bottomPad = if (hasPinnedZone) dp(12) else dp(10)
        if (rawY < dockTop - dp(10) || rawY > dockTop + rail.height + bottomPad) return null

        scroll.getLocationOnScreen(loc)
        val scrollTop = loc[1].toFloat()
        val scrollBottom = (loc[1] + scroll.height).toFloat()
        val baseOffsetY = scrollTop + apps.top - scroll.scrollY
        val visTop = scrollTop - dp(6)
        val visBottom = scrollBottom + dp(4)
        val inPinnedRegion = hasPinnedZone && rawY >= scrollBottom

        var bestTarget: View? = null
        var bestScore = Float.MAX_VALUE
        var bestRawDist = Float.MAX_VALUE
        for (target in rows.keys) {
            if (target.height == 0) continue
            val visualCenterY = if (target.parent === footer) {
                if (!inPinnedRegion && rawY < scrollBottom - dp(4)) continue
                target.getLocationOnScreen(loc)
                loc[1] + target.height / 2f
            } else {
                if (inPinnedRegion) continue
                val cy = baseOffsetY + target.top + target.height / 2f
                if (cy < visTop || cy > visBottom) continue
                cy
            }
            val rawDist = kotlin.math.abs(rawY - visualCenterY)
            val score = if (target === hovered) rawDist - dp(4) else rawDist
            if (score < bestScore) {
                bestScore = score
                bestTarget = target
                bestRawDist = rawDist
            }
        }
        val chosen = bestTarget ?: return null
        val maxDist = chosen.height / 2f + dp(10)
        return if (bestRawDist <= maxDist) chosen else null
    }

    private fun setDockHover(active: Boolean) {
        if (dockHover == active) return
        dockHover = active
        if (!liftReady || !lift.isShowing) return
        val hoverInterp = OverlayDesignTokens.hoverInterpolator()
        if (glassCard) {
            val win = requireNotNull(lift.window)
            val targetScale = if (active) 0.88f else 1f
            val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
            scaleTarget.resetPivot()
            scaleTarget.animate().cancel()
            scaleTarget.animate().setStartDelay(0L).scaleX(targetScale).scaleY(targetScale)
                .setDuration(OverlayDesignTokens.HOVER_MS).setInterpolator(hoverInterp).start()
            val curAlpha = win.attributes.alpha
            val targetAlpha = if (active) 0.90f else 1f
            if (abs(curAlpha - targetAlpha) > 0.01f || lift in dialogAnimators) {
                animateDialogWindow(lift, null, null, curAlpha, targetAlpha, OverlayDesignTokens.HOVER_MS, hoverInterp)
            }
        } else {
            val targetScale = if (active) 0.78f else 1.05f
            dragCard.animate().setStartDelay(0L).scaleX(targetScale).scaleY(targetScale)
                .setDuration(OverlayDesignTokens.HOVER_MS).setInterpolator(hoverInterp).start()
        }
    }

    private val dwell = Runnable {
        val row = hovered ?: return@Runnable
        val items = rows[row]?.actions.orEmpty()
        if (!closed && items.isNotEmpty()) runCatching {
            row.getLocationOnScreen(loc)
            val center = (loc[1] + row.height * row.scaleY / 2f).roundToInt()
            rail.getLocationOnScreen(loc)
            capsule.show(items, center, loc[0], loc[0] + rail.width, side == PortalSide.RIGHT) {
                if (!closed) rail.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }.onFailure(onError)
    }
    private fun select(row: View?, releasing: Boolean = false) {
        if (row === hovered) return
        handler.removeCallbacks(dwell)
        capsule.dismiss()
        hovered?.let {
            it.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(OverlayDesignTokens.HOVER_MS).start()
            (it.background as GradientDrawable).apply { setColor(Color.TRANSPARENT); setStroke(0, Color.TRANSPARENT) }
        }
        hovered = row
        if (releasing || row == null) return
        val pinned = row.parent === footer
        if (pinned) (row.background as GradientDrawable).apply {
            setColor(if (dark) 0x38ffffff else 0x7affffff)
            setStroke(dp(1).coerceAtLeast(1), if (dark) 0x59ffffff else 0xb8ffffff.toInt())
        }
        row.animate().scaleX(1.12f).scaleY(1.12f).translationZ(if (pinned) 0f else dp(4).toFloat())
            .setInterpolator(OverlayDesignTokens.hoverInterpolator()).setDuration(OverlayDesignTokens.HOVER_MS).start()
        val now = SystemClock.uptimeMillis()
        if (now - lastHaptic >= 55L) {
            lastHaptic = now
            rail.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        val item = rows.getValue(row)
        if (item.actions.isNotEmpty()) handler.postDelayed(dwell, 500L)
    }

    fun dropAt(x: Float, y: Float): (() -> Unit)? {
        lastX = x
        lastY = y
        update(0L, releasing = true)
        val sub = capsule.highlighted
        return if (sub != null) ({ subAction(sub) }) else hovered?.let { rows[it]?.drop }
    }

    fun dismiss(dropped: Boolean = false) {
        if (closed) return
        closed = true
        frames.removeFrameCallback(frame)
        handler.removeCallbacks(dwell)
        capsule.dismiss()
        dialogAnimators.values.toList().forEach { it.cancel() }
        if (dropped && hovered != null && dock.isShowing) {
            insertAndDismiss(requireNotNull(hovered))
            return
        }
        dismissBackdrop(OverlayDesignTokens.PANEL_EXIT_MS)
        val exit = OverlayDesignTokens.exitInterpolator()
        val win = lift.window
        if (win != null && lift.isShowing && liftReady) {
            val target = if (glassCard) HyperMaterialHelper.resolveScaleTargetView(win) else dragCard
            val scale = if (glassCard) 0.76f else 0.55f
            target.animate().setStartDelay(0L).scaleX(scale).scaleY(scale)
                .setDuration(145L).setInterpolator(exit).start()
            animateDialogWindow(lift, null, null, win.attributes.alpha, 0f, 145L, exit) {
                runCatching { lift.dismiss() }
            }
        } else runCatching { lift.dismiss() }
        val lp = dock.window?.attributes
        if (lp != null && dock.isShowing && lp.alpha > 0.01f) {
            animateDialogWindow(dock, lp.x, -dp(80), lp.alpha, 0f, OverlayDesignTokens.PANEL_EXIT_MS, exit) {
                runCatching { dock.dismiss() }
            }
        } else runCatching { dock.dismiss() }
    }

    private fun dismissBackdrop(duration: Long) {
        if (!backdrop.isAttachedToWindow) return
        backdrop.animate().alpha(0f).setDuration(duration).setInterpolator(OverlayDesignTokens.exitInterpolator())
            .withEndAction {
                runCatching { wm.removeViewImmediate(backdrop) }
            }.start()
    }

    private fun insertAndDismiss(target: View) {
        target.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        target.animate()
            .scaleX(0.88f)
            .scaleY(0.88f)
            .setDuration(75)
            .withEndAction {
                target.animate().scaleX(1f).scaleY(1f).setDuration(85).start()
            }
            .start()
        val exit = OverlayDesignTokens.exitInterpolator()
        handler.postDelayed({
            dismissBackdrop(110L)
            val lp = requireNotNull(dock.window).attributes
            animateDialogWindow(dock, lp.x, -dp(64), lp.alpha, 0f, 110L, exit) {
                runCatching { dock.dismiss() }
            }
        }, 30L)
        val win = requireNotNull(lift.window)
        val view = if (glassCard) HyperMaterialHelper.resolveScaleTargetView(win) else dragCard
        val scale = if (glassCard) 0.72f else 0.22f
        view.animate().setStartDelay(0L).scaleX(scale).scaleY(scale).setDuration(115L).setInterpolator(exit).start()
        val fromX = if (glassCard) win.attributes.x else null
        val insertShift = if (side == PortalSide.RIGHT) dp(24) else -dp(24)
        animateDialogWindow(lift, fromX, fromX?.plus(insertShift), win.attributes.alpha, 0f, 115L, exit) {
            runCatching { lift.dismiss() }
        }
    }
}
