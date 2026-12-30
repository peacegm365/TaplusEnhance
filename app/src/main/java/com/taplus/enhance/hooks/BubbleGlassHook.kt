package com.taplus.enhance.hooks

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.descendants
import androidx.core.view.doOnPreDraw
import com.taplus.enhance.compose.applyMiuixGlass
import com.taplus.enhance.reflect.*
import com.taplus.enhance.util.L
import com.taplus.enhance.runtime.Runtime
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference

/** Apply the same Miuix material as the recognition sheet to the host's action bubbles. */
internal object BubbleGlassHook {
    private const val LOADING = "com.miui.contentextension.text.cardview.TaplusLoadingCard"
    private val cards = setOf(
        "com.miui.contentextension.text.cardview.TaplusClipboardShrinkCard",
        "com.miui.contentextension.text.cardview.TaplusRecognitionShrinkCard",
        "com.miui.contentextension.text.cardview.TaplusRecommendShrinkCard",
        LOADING,
    )

    private val surfaceForRoot by lazy {
        Class.forName("android.view.ViewRootImpl").method("getSurfaceControl")
    }
    private val blurType by lazy {
        SurfaceControl.Transaction::class.java.method("setMiBlurWinType", SurfaceControl::class.java, Int::class.javaPrimitiveType!!)
    }
    private val refresh by lazy {
        SurfaceControl.Transaction::class.java.method("setForceRefresh", SurfaceControl::class.java, Int::class.javaPrimitiveType!!)
    }

    // ViewRootImpl replays View-level blur requests on every draw. Submit only the current window change.
    private fun View.updateSampler(dragging: Boolean) {
        if (Build.VERSION.SDK_INT < 31 || !isAttachedToWindow) return
        runCatching {
            val root = rootSurfaceControl ?: return
            val surface = surfaceForRoot?.invoke(root) as? SurfaceControl ?: return
            if (!surface.isValid) return
            SurfaceControl.Transaction().use { transaction ->
                if (dragging) refresh?.invoke(transaction, surface, 120) ?: return
                else blurType?.invoke(transaction, surface, 1) ?: return
                transaction.apply()
            }
        }.onFailure { L.w("BubbleGlass", "window blur update failed: ${it.cause ?: it}") }
    }

    // Keep both screen-edge corners outside the visible blur and stroke, including during entry.
    private val loadingOutline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val bg = view.background as? GradientDrawable
            val radius = bg?.cornerRadii?.maxOrNull() ?: bg?.cornerRadius ?: view.height / 2f
            val extra = kotlin.math.ceil(radius).toInt()
            val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
            outline.setRoundRect(if (rtl) -extra else 0, 0, if (rtl) view.width else view.width + extra,
                view.height, radius)
        }
    }

    private fun View.applyBubbleGlass() {
        val loading = javaClass.name == LOADING
        if (loading && background == null) return
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        if (!applyMiuixGlass(passWindowBlur = true, loading = loading, dark = dark)) return
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        if (!loading && this is ViewGroup) {
            descendants.filterIsInstance<TextView>().forEach { label ->
                label.setTextColor(if (dark) Color.WHITE else Color.BLACK)
                // Host recommendation subtitles may override the TextView color with spans.
                val text = label.text as? Spanned ?: return@forEach
                val colors = text.getSpans(0, text.length, ForegroundColorSpan::class.java)
                if (colors.isNotEmpty()) label.text = SpannableString(text).apply { colors.forEach { removeSpan(it) } }
            }
        }
        if (loading) outlineProvider = loadingOutline
        doOnPreDraw { it.updateSampler(dragging = false) }
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (cl.cls("miuix.core.util.HyperMaterialUtils") == null) return
        View::class.java.getDeclaredMethod("onAttachedToWindow").let { method ->
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                val view = chain.getThisObject() as? View
                if (!Runtime.retired && view != null && view.javaClass.name in cards) view.applyBubbleGlass()
                result
            }
        }
        // The host assigns the loading drawable after attachment and replaces it during transitions.
        View::class.java.getDeclaredMethod("setBackground", Drawable::class.java).let { method ->
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                val view = chain.getThisObject() as? View
                if (!Runtime.retired && view != null && view.isAttachedToWindow && view.javaClass.name in cards) {
                    view.applyBubbleGlass()
                }
                result
            }
        }
        // A texture frame invalidates the window itself. Renew the sampling interval, not each MOVE.
        val base = cl.cls("com.miui.contentextension.text.floatview.BaseFloatView") ?: return
        val splash = cl.cls("com.miui.contentextension.text.floatview.TaplusSplashFloatView") ?: return
        val mainView = base.field("mMainView") ?: return
        var sampled = WeakReference<View>(null)
        var renewAt = 0L
        val updateLayout = base.method("updateViewLayout") ?: return
        api.hook(updateLayout).intercept { chain ->
            val result = chain.proceed()
            val self = chain.getThisObject()
            if (!Runtime.retired && splash.isInstance(self)) {
                val root = mainView.get(self) as? View
                val now = SystemClock.uptimeMillis()
                if (root?.isAttachedToWindow == true && (now >= renewAt || sampled.get() !== root)) {
                    if (sampled.get() !== root) sampled = WeakReference(root)
                    renewAt = now + 80L
                    root.updateSampler(dragging = true)
                }
            }
            result
        }

        // The host tests touch slop against the initial Y even after a drag has started.
        val dispatch = splash.method("dispatchTouchEvent", MotionEvent::class.java) ?: return
        val moved = splash.field("isMoved") ?: return
        val finishing = base.field("mIsFinishing") ?: return
        val params = base.field("wmParams") ?: return
        val grabOffset = splash.field("height") ?: return
        api.hook(dispatch).intercept { chain ->
            val handled = chain.proceed()
            val event = chain.args[0] as MotionEvent
            val self = chain.getThisObject()
            if (Runtime.retired || handled != false || event.action != MotionEvent.ACTION_MOVE ||
                !moved.getBoolean(self) || finishing.getBoolean(self)) return@intercept handled
            val window = params.get(self) as WindowManager.LayoutParams
            val y = event.rawY.toInt() - grabOffset.getInt(self)
            if (window.y != y) {
                window.y = y
                updateLayout.invoke(self)
            }
            true
        }
        L.i("BubbleGlass", "window Miuix sampler installed for clipboard and recognition bubbles")
    }
}
