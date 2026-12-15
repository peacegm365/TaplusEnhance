package com.taplus.enhance.hooks

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.provider.Settings
import android.view.View
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/** Bind action bubbles to the installed app icon before the host queues its image load. */
internal object BubbleIcon {
    private val bindingIcon = ThreadLocal<Drawable>()

    const val WEBSITE_ENABLED = "copy_website_enabled"
    private const val BROWSER_PACKAGE = "taplus_copy_website_browser"
    const val SYSTEM_BROWSER = "default"
    private const val OFF = "off"

    // A hostless URL excludes apps registered only for their own domains.
    private fun browserProbe() = Intent(Intent.ACTION_VIEW, Uri.parse("https://")).addCategory(Intent.CATEGORY_BROWSABLE)

    fun browserChoices(ctx: Context): Map<String, String> {
        val pm = ctx.packageManager
        val choices = linkedMapOf(OFF to "关闭", SYSTEM_BROWSER to "系统默认")
        pm.queryIntentActivities(browserProbe(), PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo }.filter { it.exported && it.packageName != "android" && it.packageName != "com.android.intentresolver" }
            .distinctBy { it.packageName }
            .map { it.packageName to it.applicationInfo.loadLabel(pm).toString() }
            .sortedBy { it.second }.toMap(choices)
        return choices
    }

    fun browserChoice(ctx: Context): String {
        val resolver = ctx.contentResolver
        if (Settings.Secure.getInt(resolver, WEBSITE_ENABLED, 1) == 0) return OFF
        return Settings.Secure.getString(resolver, BROWSER_PACKAGE) ?: SYSTEM_BROWSER
    }

    fun saveBrowserChoice(ctx: Context, choice: String): Boolean = runCatching {
        val resolver = ctx.contentResolver
        if (choice != OFF && !Settings.Secure.putString(resolver, BROWSER_PACKAGE, choice)) return false
        Settings.Secure.putInt(resolver, WEBSITE_ENABLED, if (choice == OFF) 0 else 1)
    }.onFailure { L.w("BubbleIcon", "browser choice: $it") }.getOrDefault(false)

    fun defaultBrowser(ctx: Context): String? {
        return ctx.packageManager.resolveActivity(browserProbe(), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName?.takeUnless { it == "android" || it == "com.android.intentresolver" }
    }

    fun selectedBrowser(ctx: Context, choice: String = browserChoice(ctx)): String? {
        if (choice == OFF) return null
        if (choice != SYSTEM_BROWSER && browserProbe().setPackage(choice).resolveActivity(ctx.packageManager) != null) return choice
        return defaultBrowser(ctx)
    }

    /** Only for the dedicated open-website action, never an app-specific rule. */
    fun websiteIntent(ctx: Context, intent: Intent): Intent? {
        if (intent.action != Intent.ACTION_VIEW || (intent.scheme != "https" && intent.scheme != "http")) return intent
        val choice = browserChoice(ctx)
        if (choice == OFF) return null
        val browser = selectedBrowser(ctx, choice) ?: return intent
        val target = Intent(intent).setComponent(null).setPackage(browser).addCategory(Intent.CATEGORY_BROWSABLE)
        return if (target.resolveActivity(ctx.packageManager) != null) target else intent
    }

    fun localIcon(ctx: Context, intent: Intent?, website: Boolean = false): Drawable {
        val pm = ctx.packageManager
        val pkg = (if (website) intent?.`package` ?: selectedBrowser(ctx) else null) ?: intent?.let {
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
        val clipboardUtils = cl.cls("com.miui.contentextension.clipboard.utils.ClipboardUtils") ?: return
        // The host adds its own URL card for clipboard NER type 2 before the rule cards.
        clipboardUtils.method("generateNerEntityListByType", Context::class.java, String::class.java, INT)?.let { entities ->
            api.hook(entities).intercept { chain ->
                val ctx = chain.getArg(0) as? Context
                if (chain.getArg(2) == 2 && ctx != null && browserChoice(ctx) == OFF) emptyList<Any>()
                else chain.proceed()
            }
        }
        val buildIntent = clipboardUtils.method("generateNerIntent", Context::class.java, String::class.java, String::class.java) ?: return
        api.hook(buildIntent).intercept { chain ->
            val intent = chain.proceed()
            if (intent !is Intent || chain.getArg(1) != "URL") return@intercept intent
            val ctx = chain.getArg(0) as? Context ?: return@intercept intent
            runCatching { websiteIntent(ctx, intent) }.getOrDefault(intent)
        }

        val entity = cl.cls("com.miui.contentextension.data.recognition.Entity") ?: return
        val base = cl.cls("com.miui.contentextension.text.cardview.TaplusRecommendBaseCard") ?: return
        val shrink = cl.cls("com.miui.contentextension.text.cardview.TaplusRecommendShrinkCard") ?: return
        val bind = base.method("bindNerInfo", entity) ?: return
        val load = cl.cls("com.miui.contentextension.view.SourceIcon")
            ?.method("loadIcon", Drawable::class.java, String::class.java) ?: return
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