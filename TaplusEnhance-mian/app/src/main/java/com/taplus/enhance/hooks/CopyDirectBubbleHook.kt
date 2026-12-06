package com.taplus.enhance.hooks

import com.taplus.enhance.xposed.HostWorkers
import com.taplus.enhance.xposed.Runtime
import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.animation.TimeInterpolator
import android.view.ViewPropertyAnimator
import androidx.core.view.doOnLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import com.taplus.enhance.copydirect.CopyDirectEngine
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/** Adds rule destinations to the host's clipboard and recognition windows without changing their results. */
internal object CopyDirectBubbleHook {
    private val worker = HostWorkers.Worker()
    private val rendered = WeakHashMap<Any, MutableSet<String>>()

    private data class OcrCapture(val text: String, val searchText: String?)
    private val ocrCaptures = WeakHashMap<Any, OcrCapture>()
    private var showOcr: ((Any, OcrCapture) -> Unit)? = null
    // The bubble row the host reuses for the next pick keeps its cards until the row is rebuilt.
    private var batch = 0

    internal fun retire() {
        batch++
        rendered.clear()
        ocrCaptures.clear()
        showOcr = null
    }

    // Called on the main thread, after OCR has verified this is still the current pick.
    fun onOcrText(splash: Any, text: String, searchText: String?) {
        if (Runtime.retired) return
        val capture = OcrCapture(text, searchText)
        ocrCaptures[splash] = capture
        showOcr?.invoke(splash, capture)
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val splash = cl.cls("com.miui.contentextension.text.floatview.TaplusSplashFloatView") ?: return
        val base = cl.cls("com.miui.contentextension.text.floatview.BaseFloatView") ?: return
        val entity = cl.cls("com.miui.contentextension.data.recognition.Entity") ?: return
        val cardBase = cl.cls("com.miui.contentextension.text.cardview.TaplusRecommendBaseCard") ?: return
        val showClipboard = splash.method("showClipboardFloatView") ?: return
        val showRecognition = splash.method("showRecognizeFloatView") ?: return
        val createCard = splash.method("generateNerCard", entity, LinearLayout::class.java) ?: return
        val hide = splash.method("hideSplashFloatView", BOOL) ?: return
        val updateLayout = base.method("updateViewLayout") ?: return
        val rootField = base.field("mMainView") ?: return
        val finishing = base.field("mIsFinishing") ?: return
        val pending = splash.field("mPeddingAnimator") ?: return
        val enter = cl.cls("com.miui.contentextension.utils.FloatViewAnimUtil")
            ?.field("FLOAT_IN_INTERPOLATOR")?.get(null) as? TimeInterpolator ?: return
        val title = cardBase.field("mRecommendTitle") ?: return
        val subtitle = cardBase.field("mRecommendAbstract") ?: return
        val service = cl.cls("com.miui.contentextension.services.TextContentExtensionService") ?: return
        val clipboard = service.method("getClipboardContent") ?: return
        val content = service.field("sContent") ?: return
        val isTextMode = service.method("isTextMode") ?: return
        val start = cl.cls("com.miui.contentextension.utils.AppsUtils")
            ?.method("startActivity", Context::class.java, Intent::class.java) ?: return
        val entityCtor = entity.getConstructor(String::class.java, String::class.java, INT, INT)

        fun enqueue(
            self: Any, text: String, fromClipboard: Boolean,
            searchText: String? = text, currentText: () -> String?,
        ) {
            if (Runtime.retired) return
            val round = ++batch
            runCatching {
                val input = text.trim()
                if (input.isEmpty()) return@runCatching
                val root = rootField.get(self) as? View ?: return@runCatching
                val ctx = root.context
                val groupId = ctx.resources.getIdentifier(if (fromClipboard) "ner_group" else "recommend_group", "id", ctx.packageName)
                val group = root.findViewById<LinearLayout>(groupId) ?: return@runCatching
                worker.execute {
                    runCatching {
                        val candidates = CopyDirectEngine.bubbleHits(ctx, input, fromClipboard = fromClipboard,
                            searchText = searchText).map { hit ->
                            hit to BubbleIcon.localIcon(ctx, hit.intent, website = hit.browser)
                        }
                        if (candidates.isEmpty()) {
                            L.d("CopyDirectBubble", "no enabled, resolvable target for captured text (length=${input.length})")
                            return@runCatching
                        }
                        root.post {
                            runCatching render@{
                                if (round != batch || !root.isAttachedToWindow || finishing.getBoolean(self) ||
                                    currentText() != text) return@render
                                val shown = rendered.getOrPut(self) { mutableSetOf() }
                                val marginId = ctx.resources.getIdentifier("item_card_margin_right", "dimen", ctx.packageName)
                                val margin = ctx.resources.getDimensionPixelSize(marginId)
                                if (shown.isNotEmpty()) {
                                    // This is a new pick: drop the previous row so its cards cannot be tapped again.
                                    (0 until group.childCount).reversed()
                                        .filter { group.getChildAt(it).visibility != View.GONE }
                                        .forEach { group.removeViewAt(it) }
                                    shown.clear()
                                    val fresh = group.layoutParams as RelativeLayout.LayoutParams
                                    fresh.width -= margin
                                    group.layoutParams = fresh
                                }
                                val additions = candidates.filter { (hit, _) -> hit.bubbleKey !in shown }
                                if (additions.isEmpty()) return@render
                                val layout = group.layoutParams as RelativeLayout.LayoutParams
                                // Leave the host cards right-aligned; reserve actual hit-test space for our inset.
                                if (shown.isEmpty()) layout.width += margin
                                group.gravity = Gravity.END
                                group.layoutParams = layout
                                additions.forEachIndexed { index, (hit, icon) ->
                                    // Valid host resources for binding, but never put this entity into the NER list.
                                    val card = BubbleIcon.withLocalIcon(icon) {
                                        createCard.invoke(self, entityCtor.newInstance(hit.label, "URL", 0, 0), null) as View
                                    }
                                    // The host binder reads the clipboard even for cards created by long press.
                                    (title.get(card) as TextView).text = hit.label
                                    (subtitle.get(card) as TextView).text = hit.subtitle
                                    card.setOnClickListener {
                                        runCatching {
                                            L.i("CopyDirectBubble", "launch ${hit.appName}")
                                            hide.invoke(self, true)
                                            start.invoke(null, card.context, Intent(hit.intent))
                                        }.onFailure { L.w("CopyDirectBubble", "click failed: ${it.cause ?: it}") }
                                    }
                                    val params = LinearLayout.LayoutParams(card.layoutParams).apply {
                                        gravity = Gravity.END
                                        marginEnd = margin
                                    }
                                    group.addView(card, params)
                                    shown.add(hit.bubbleKey)
                                    card.doOnLayout {
                                        card.postDelayed({
                                            if (Runtime.retired || !card.isAttachedToWindow || finishing.getBoolean(self)) return@postDelayed
                                            // Match the host's additional NER cards: animate after measurement,
                                            // from outside the window, and let host dismissal cancel the entrance.
                                            card.translationX = card.width.toFloat() + margin
                                            card.visibility = View.VISIBLE
                                            val animation = card.animate().translationX(0f)
                                                .setDuration(350L).setInterpolator(enter)
                                            @Suppress("UNCHECKED_CAST")
                                            (pending.get(self) as? MutableList<ViewPropertyAnimator>)?.add(animation)
                                            animation.start()
                                        }, (index + 1) * 100L)
                                    }
                                }
                                group.visibility = View.VISIBLE
                                updateLayout.invoke(self)
                                L.i("CopyDirectBubble", "visible targets: ${additions.joinToString { it.first.appName }}")
                            }.onFailure { L.w("CopyDirectBubble", "card failed: ${it.cause ?: it}") }
                        }
                    }.onFailure { L.w("CopyDirectBubble", "recognition failed: $it") }
                }
            }.onFailure { L.w("CopyDirectBubble", "capture window unavailable: $it") }
        }

        showOcr = { self, capture ->
            enqueue(self, capture.text, false, searchText = capture.searchText) {
                ocrCaptures[self]?.takeIf { it === capture }?.text
            }
        }
        api.hook(showClipboard).intercept { chain ->
            val result = chain.proceed()
            val self = chain.getThisObject() ?: return@intercept result
            runCatching {
                (clipboard.invoke(null) as? String)?.let { text -> enqueue(self, text, true) { clipboard.invoke(null) as? String } }
            }.onFailure { L.w("CopyDirectBubble", "clipboard text unavailable: ${it.javaClass.simpleName}") }
            result
        }
        api.hook(showRecognition).intercept { chain ->
            val result = chain.proceed()
            val self = chain.getThisObject() ?: return@intercept result
            runCatching {
                val recognized = ocrCaptures[self]
                if (recognized != null) {
                    showOcr?.invoke(self, recognized)
                } else if (isTextMode.invoke(null) == true) {
                    (content.get(null) as? String)?.let { text -> enqueue(self, text, false) { content.get(null) as? String } }
                }
            }.onFailure { L.w("CopyDirectBubble", "recognized text unavailable: ${it.javaClass.simpleName}") }
            result
        }
        L.i("CopyDirectBubble", "clipboard and long-press hooks installed")
    }
}