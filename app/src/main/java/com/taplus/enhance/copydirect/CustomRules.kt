package com.taplus.enhance.copydirect

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal object CustomRules {
    @Volatile private var cached: List<RuleFormat.Entry>? = null
    private fun file(ctx: Context) = AtomicFile(File(ctx.filesDir, "taplus-custom-rules.json"))

    @Synchronized fun read(ctx: Context): List<RuleFormat.Entry> = cached ?: (try {
        file(ctx).openRead().use { RuleFormat.decode(RuleFormat.readText(it)) }
    } catch (_: FileNotFoundException) { emptyList() }).also { cached = it }

    fun builtInPageKey(ctx: Context, row: RuleFormat.Entry): String = CopyDirectCatalog.read(ctx).sections
        .firstOrNull { it.opensPage && it.key == row.pageId }?.key.orEmpty()

    fun pageKey(sections: List<CopyDirectCatalog.Section>, row: RuleFormat.Entry): String {
        val section = sections.firstOrNull { it.key == row.pageId || it.title == row.pageId }
        require(section == null || section.opensPage) { "${row.pageId} 不是三级页面" }
        return section?.key ?: row.pageId
    }

    @Synchronized fun merge(ctx: Context, entries: List<RuleFormat.Entry>) {
        val merged = read(ctx).associateByTo(LinkedHashMap()) { it.id }
        val sections = CopyDirectCatalog.read(ctx).sections
        entries.forEach { row ->
            merged[row.id] = row.copy(pageId = pageKey(sections, row))
        }
        save(ctx, merged.values.toList())
    }

    @Synchronized fun setEnabled(ctx: Context, id: String, enabled: Boolean) {
        val rows = read(ctx)
        require(rows.any { it.id == id }) { "规则不存在" }
        save(ctx, rows.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    @Synchronized fun remove(ctx: Context, id: String) = save(ctx, read(ctx).filterNot { it.id == id })

    private fun save(ctx: Context, entries: List<RuleFormat.Entry>) {
        val bytes = RuleFormat.encode(entries).toByteArray()
        require(entries.size <= 200 && bytes.size <= RuleFormat.LIMIT) { "最多保存 200 条规则或 256 KB" }
        val file = file(ctx)
        val out = file.startWrite()
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        cached = entries
    }
}

internal fun RuleFormat.Entry.asRule(section: String) = CopyDirectCatalog.Rule(section, "", name, pkg, false, JSONObject()
    .put("triggers", JSONArray(listOf(trigger)))
    .put("extract", JSONArray(if (extract.isBlank()) emptyList() else listOf(extract)))
    .put("template", template).put("intent", false).put("parse", extract.isNotBlank())
    .put("action", "android.intent.action.VIEW"))
