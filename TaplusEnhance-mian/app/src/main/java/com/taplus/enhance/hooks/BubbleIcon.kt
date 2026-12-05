package com.taplus.enhance.hooks

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.view.View
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/** Bind action bubbles to the installed app icon before the host queues its image load. */
internal object BubbleIcon {
    private val bindingIcon = ThreadLocal<Drawable>()

    fun defaultBrowser(ctx: Context): String? {
        // Resolving a real URL may return the app-link chooser instead of the default browser.
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://")).addCategory(Intent.CATEGORY_BROWSABLE)
        return ctx.packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName?.takeUnless { it == "android" || it == "com.android.intentresolver" }
    }

    fun localIcon(ctx: Context, intent: Intent?, website: Boolean = false): Drawable {
        val pm = ctx.packageManager
        val pkg = (if (website) defaultBrowser(ctx) else null) ?: intent?.let {
            it.component?.packageName ?: it.`package`
                ?: pm.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        }
        val icon = pkg?.takeUnless { it == "android" || it == "com.android.intentresolver" }
            ?.let { runCatching { pm.getApplicationIcon(it) }.getOrNull() }
        L.d("BubbleIcon", "action icon: ${if (icon != null) pkg else "system fallback"}")
        return icon ?: pm.defaultActivityIcon
    }

    fun <T> withLocalIcon(icon: Drawable, bind: () -> T): T {
        val previous = bindingIcon.get()
        bindingIcon.set(icon)
        return try {
            bind()
        } finally {
            if (previous == null) bindingIcon.remove() else bindingIcon.set(previous)
        }
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val entity = cl.cls("com.miui.contentextension.data.recognition.Entity") ?: return
        val base = cl.cls("com.miui.contentextension.text.cardview.TaplusRecommendBaseCard") ?: return
        val shrink = cl.cls("com.miui.contentextension.text.cardview.TaplusRecommendShrinkCard") ?: return
        val bind = base.method("bindNerInfo", entity) ?: return
        val load = cl.cls("com.miui.contentextension.view.SourceIcon")
            ?.method("loadIcon", Drawable::class.java, String::class.java) ?: return
        val buildIntent = cl.cls("com.miui.contentextension.clipboard.utils.ClipboardUtils")
            ?.method("generateNerIntent", Context::class.java, String::class.java, String::class.java) ?: return
        val clipboard = cl.cls("com.miui.contentextension.services.TextContentExtensionService")
            ?.method("getClipboardContent") ?: return

        api.hook(load).intercept { chain ->
            val local = bindingIcon.get()
            if (local == null) chain.proceed() else chain.proceed(arrayOf<Any>(local, ""))
        }
        api.hook(bind).intercept { chain ->
            val card = chain.getThisObject() as? View ?: return@intercept chain.proceed()
            if (!shrink.isInstance(card) || bindingIcon.get() != null) return@intercept chain.proceed()
            val icon = runCatching {
                val category = chain.getArg(0).callNoArgs("getEntityClass") as? String ?: return@runCatching null
                if (category !in setOf("URL", "LOC", "TEL", "MAIL")) return@runCatching null
                val text = clipboard.invoke(null) as? String
                val intent = buildIntent.invoke(null, card.context, category, text) as? Intent
                localIcon(card.context, intent, website = category == "URL")
            }.onFailure { L.w("BubbleIcon", "local icon unavailable: ${it.javaClass.simpleName}") }.getOrNull()
            if (icon == null) chain.proceed() else withLocalIcon(icon) { chain.proceed() }
        }
        L.i("BubbleIcon", "local action icon binding installed")
    }
}