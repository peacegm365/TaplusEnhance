package com.taplus.enhance.copydirect

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.taplus.enhance.hooks.BubbleIcon
import com.taplus.enhance.util.L
import org.json.JSONObject

/** Matches and resolves actions declared by the local rule catalog. */
object CopyDirectEngine {
    data class Hit(val appName: String, val intent: Intent, val label: String, val browser: Boolean, val subtitle: String,
                   internal val search: Boolean = false) {
        internal val bubbleKey: String get() = if (search) RuleFormat.BROWSER_SEARCH else "${appName}\u0000${intent.toUri(0)}"
    }

    private class Rule(val data: CopyDirectCatalog.Rule) {
        private val json = data.payload
        val triggers = json.patterns("triggers")
        val extraction = json.patterns("extract")
        val template = json.getString("template")
        val parse = json.getBoolean("parse")
        val intentUri = json.getBoolean("intent")
        val action = json.getString("action")
        val clipboard = json.optBoolean("clipboard", true)
        val wholeBubble = json.optBoolean("wholeBubble")
        val browser = json.optBoolean("browser")
        val linkLabel = json.optBoolean("linkLabel")
        val encodeInput = json.optBoolean("encodeInput")
        val subtitle = json.optString("subtitle", "打开${data.name}")
        val extras = json.optJSONObject("extras")
        val optional = json.optJSONArray("optional")?.let { array ->
            List(array.length()) { array.getString(it) }
        }.orEmpty()
    }

    private fun JSONObject.patterns(key: String): List<Regex> = getJSONArray(key).let { values ->
        List(values.length()) { Regex(values.getString(it)) }
    }

    @Volatile private var cached: List<Rule>? = null
    private fun rules(ctx: Context): List<Rule> = cached ?: synchronized(this) {
        cached ?: CopyDirectCatalog.read(ctx).rules.mapNotNull { row ->
            runCatching { Rule(row) }.onFailure { L.w("CopyDirect", "invalid rule ${row.name}: $it") }.getOrNull()
        }.also { if (it.isNotEmpty()) cached = it }
    }

    private var customCache: Pair<List<RuleFormat.Entry>, List<Rule>>? = null

    @Synchronized private fun customRules(ctx: Context): List<Rule> = runCatching {
        val entries = CustomRules.read(ctx)
        customCache?.takeIf { it.first === entries }?.second ?: entries.filter { it.enabled && it.template != RuleFormat.BROWSER_SEARCH }
            .map { Rule(it.asRule(CustomRules.builtInPageKey(ctx, it))) }.also { customCache = entries to it }
    }.onFailure { L.w("CopyDirect", "custom rules unavailable: $it") }.getOrDefault(emptyList())

    private fun enabled(ctx: Context, key: String): Boolean =
        key.isEmpty() || Settings.Secure.getInt(ctx.contentResolver, key, 1) != 0

    fun recognize(ctx: Context, text: String): Hit? = matches(ctx, text, forBubble = false, fromClipboard = false).firstOrNull()

    fun bubbleHits(
        ctx: Context, text: String, fromClipboard: Boolean = true, searchText: String? = text,
    ): List<Hit> {
        // Clipboard bubbles are only requested after the host shows its native clipboard window.
        if (text.isBlank()) return emptyList()
        // OCR text is one batch: match the whole text and hand every candidate URL to rules.
        val normalized = joinWrappedWebUrls(text)
        val regular = matches(ctx, normalized, forBubble = true, fromClipboard = fromClipboard)
                    // Several rules can target one app with different payloads; keep the first hit per app.
            .distinctBy { it.appName }.toList()
        val query = searchText?.takeIf { it.isNotBlank() } ?: return regular
        val search = runCatching {
            val rule = CustomRules.read(ctx).firstOrNull {
                it.enabled && it.template == RuleFormat.BROWSER_SEARCH && enabled(ctx, CustomRules.builtInPageKey(ctx, it)) && Regex(it.trigger).containsMatchIn(query)
            } ?: return@runCatching null
            if (!enabled(ctx, BubbleIcon.WEBSITE_ENABLED)) return@runCatching null
            browserSearchIntent(ctx, query, BubbleIcon.selectedBrowser(ctx))?.takeIf { it.resolveActivity(ctx.packageManager) != null }
                ?.let { Hit(rule.name, it, query, true, "搜索", search = true) }
        }.onFailure { L.w("CopyDirect", "custom search unavailable: $it") }.getOrNull()
        return if (search == null) regular else regular + search
    }

    internal fun browserSearchIntent(ctx: Context, text: String, browser: String? = BubbleIcon.selectedBrowser(ctx) ?: BubbleIcon.defaultBrowser(ctx)): Intent? {
        val query = text.trim()
        if (query.isEmpty() || browser == null) return null
        for (action in arrayOf(Intent.ACTION_WEB_SEARCH, Intent.ACTION_SEARCH)) {
            val search = Intent(action).setPackage(browser).putExtra(SearchManager.QUERY, query)
            if (search.resolveActivity(ctx.packageManager) != null) return search
        }
        // Baidu exposes its search page through a native URI instead of the Android search actions.
        if (browser == "com.baidu.searchbox" || browser == "com.baidu.searchbox.lite") {
            val uri = Uri.parse("baiduboxapp://search").buildUpon().appendQueryParameter("word", query).build()
            val search = Intent(Intent.ACTION_VIEW, uri).setPackage(browser)
            if (search.resolveActivity(ctx.packageManager) != null) return search
        }
        return null
    }

    private fun matches(ctx: Context, text: String, forBubble: Boolean, fromClipboard: Boolean): Sequence<Hit> = sequence {
        if (text.isBlank() || text.length > 1500) return@sequence
        val urls = webUrls(text)
        for (rule in rules(ctx) + customRules(ctx)) {
            // The host already renders its own ordinary URL action.
            if (fromClipboard && !rule.clipboard) continue
            if (!enabled(ctx, rule.data.section) || !enabled(ctx, rule.data.key)) continue
            val match = rule.triggers.firstNotNullOfOrNull { pattern ->
                if (forBubble && rule.wholeBubble) pattern.matchEntire(text) else pattern.find(text)
            } ?: continue
            val link = RuleTemplate.matchingUrl(urls, rule.triggers)
            val intent = runCatching { resolve(ctx, rule, text, match.value, link) }.getOrNull() ?: continue
            if (intent.resolveActivity(ctx.packageManager) != null) {
                yield(Hit(rule.data.name, intent, if (rule.linkLabel) link ?: text else text, rule.browser, rule.subtitle))
            }
        }
    }

    private fun resolve(ctx: Context, rule: Rule, text: String, matchedText: String, link: String?): Intent? {
        val pkg = rule.data.pkg
        if (rule.template.isEmpty()) return ctx.packageManager.getLaunchIntentForPackage(pkg)
        val expand = RuleTemplate.expander(text, matchedText, link, rule.extraction, rule.parse,
            rule.encodeInput, rule.optional) ?: return null
        val destination = expand(rule.template, true) ?: return null
        val intent = (if (rule.intentUri) Intent.parseUri(destination, Intent.URI_INTENT_SCHEME)
            else Intent(rule.action, Uri.parse(destination))).apply {
            if (pkg.isNotEmpty()) setPackage(pkg)
            rule.extras?.let { extras ->
                for (key in extras.keys()) putExtra(key, expand(extras.getString(key), false) ?: return null)
            }
        }
        return if (rule.browser && pkg.isEmpty()) BubbleIcon.websiteIntent(ctx, intent) else intent
    }

    fun jump(ctx: Context, hit: Hit): Boolean = runCatching {
        ctx.startActivity(Intent(hit.intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { L.w("CopyDirect", "jump failed: ${it.javaClass.simpleName}") }.isSuccess
}