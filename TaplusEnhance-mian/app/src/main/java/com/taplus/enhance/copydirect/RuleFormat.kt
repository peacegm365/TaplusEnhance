package com.taplus.enhance.copydirect

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.UUID

/** v1 wire format. This source is also compiled by the repository submission check. */
internal object RuleFormat {
    const val PAGE = "custom_rules"
    const val BROWSER_SEARCH = "\${browser:search}"
    const val LIMIT = 256 * 1024
    val placeholder = Regex("""\$\{([^}]+)\}""")

    data class Entry(
        val id: String = UUID.randomUUID().toString(), val name: String = "", val pkg: String = "",
        val trigger: String = "", val extract: String = "", val template: String = "", val enabled: Boolean = true,
        val pageId: String = "", val switchTitle: String = "",
        val author: String = "", val version: Int = 0, val versionName: String = "", val desc: String = "",
    )

    fun readText(input: InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            require(bytes.size() + n <= LIMIT) { "JSON 超过 256 KB" }
            bytes.write(buffer, 0, n)
        }
        return bytes.toString("UTF-8")
    }

    fun encode(entries: List<Entry>): String = JSONObject().put("format", "taplus-custom-rules").put("schemaVersion", 1)
        .put("rules", JSONArray(entries.map {
            JSONObject().put("id", it.id).put("name", it.name).put("package", it.pkg)
                .put("trigger", it.trigger).put("extract", it.extract).put("template", it.template).put("enabled", it.enabled)
                .put("pageId", it.pageId).put("switchTitle", it.switchTitle)
                .put("author", it.author).put("version", it.version).put("versionName", it.versionName)
                .put("description", it.desc)
        })).toString(2)

    fun newer(existing: Entry?, candidate: Entry): Entry =
        if (existing == null || candidate.version > existing.version) candidate else existing

    fun decode(text: String): List<Entry> = decode(text, repository = false)

    fun decodeRepository(text: String): Entry {
        require(text.toByteArray().size <= LIMIT) { "JSON 超过 256 KB" }
        // JSONObject is lenient on Android. Reject non-JSON syntax and trailing data for remote files.
        JsonReader(text.trim().removePrefix("\uFEFF").reader()).use { reader ->
            reader.skipValue()
            require(reader.peek() == JsonToken.END_DOCUMENT) { "JSON 结尾有多余内容" }
        }
        return decode(text, repository = true).singleOrNull()
            ?: throw IllegalArgumentException("每个仓库文件必须恰好包含一条规则")
    }

    private fun decode(text: String, repository: Boolean): List<Entry> {
        require(text.toByteArray().size <= LIMIT) { "JSON 超过 256 KB" }
        val json = JSONObject(text.trim().removePrefix("\uFEFF"))
        require(json.optString("format") == "taplus-custom-rules" && (if (repository) json.opt("schemaVersion") == 1 else json.optInt("schemaVersion") == 1)) { "不是支持的自定义规则 JSON" }
        val rows = json.getJSONArray("rules")
        require(rows.length() <= 200) { "规则数量超过 200 条" }
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            try {
                if (repository) validateTypes(row)
                validate(Entry(row.getString("id"), row.getString("name"), row.optString("package"),
                    row.getString("trigger"), row.optString("extract"), row.optString("template"), row.optBoolean("enabled", true),
                    row.optString("pageTitle").ifBlank { row.optString("pageId") }, row.optString("switchTitle"),
                    row.optString("author"), if (repository) repositoryVersion(row) else row.optInt("version", 0), row.optString("versionName"),
                    row.optString("description").ifBlank { row.optString("desc") })).also {
                    if (repository) validatePlaceholders(it)
                }
            } catch (e: Exception) { throw IllegalArgumentException("第 ${index + 1} 条：${e.message}", e) }
        }.also { require(it.distinctBy(Entry::id).size == it.size) { "规则 ID 重复" } }
    }

    private fun validateTypes(row: JSONObject) {
        for (field in listOf("id", "name", "package", "trigger", "extract", "template", "pageId",
            "pageTitle", "switchTitle", "author", "versionName", "description", "desc")) {
            require(!row.has(field) || row.opt(field) is String) { "$field 必须是字符串" }
        }
        require(!row.has("enabled") || row.opt("enabled") is Boolean) { "enabled 必须是布尔值" }
    }

    private fun repositoryVersion(row: JSONObject): Int {
        if (!row.has("version")) return 0
        return row.opt("version") as? Int ?: throw IllegalArgumentException("版本号必须是非负整数")
    }

    fun validateWrite(entry: Entry): Entry = validate(entry).also {
        require(it.switchTitle.isNotEmpty()) { "请输入设置页开关标题" }
        validatePlaceholders(it)
    }

    private fun validatePlaceholders(row: Entry) {
        if (row.template == BROWSER_SEARCH) return
        val groups = if (row.extract.isBlank()) 0 else Regex(row.extract).toPattern().matcher("").groupCount()
        val values = buildSet {
            add("input")
            add("match")
            if (groups > 0) add("r1")
            for (group in 1..groups) {
                add("r1_$group")
                add("p$group")
            }
        }
        require(placeholder.findAll(row.template).all {
            val key = it.groupValues[1]
            (when {
                key.startsWith("raw:") -> key.removePrefix("raw:")
                key.startsWith("url:") -> key.removePrefix("url:")
                else -> key
            }) in values
        } && !placeholder.replace(row.template, "").contains("\${")) { "跳转模板包含无效占位符" }
    }

    private fun validate(entry: Entry): Entry {
        require(runCatching { UUID.fromString(entry.id).toString() == entry.id }.getOrDefault(false)) { "规则 ID 无效" }
        val row = entry.copy(name = entry.name.trim(), pkg = entry.pkg.trim(), template = entry.template.trim(),
            pageId = entry.pageId.trim(), switchTitle = entry.switchTitle.trim(), author = entry.author.trim(),
            versionName = entry.versionName.trim(), desc = entry.desc.trim())
        require(row.author.length <= 40) { "作者名最多 40 字" }
        require(row.version >= 0) { "版本号必须是非负整数" }
        require(row.desc.length <= 200) { "规则说明最多 200 字" }
        require(row.name.length in 1..80) { "请输入规则名称（最多 80 字）" }
        require(row.pkg.isEmpty() || row.pkg.length <= 200 && Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+").matches(row.pkg)) { "应用包名无效" }
        require(row.trigger.isNotBlank() && row.trigger.length <= 500 && row.extract.length <= 500) { "匹配正则为空或过长" }
        require(runCatching { Regex(row.trigger); if (row.extract.isNotBlank()) Regex(row.extract) }.isSuccess) { "正则表达式无效" }
        require(row.pageId.length <= 80 && row.pageId != PAGE && row.pageId != "自定义规则" &&
            row.pageId.none { it.isISOControl() }) { "设置页面名称无效，最多 80 字，不能使用保留名称「自定义规则」" }
        require(row.switchTitle.length <= 80) { "设置页开关标题最多 80 字" }
        val scheme = row.template.substringBefore(':').lowercase()
        require(row.template.length <= 2048 && when {
            row.template.isEmpty() -> row.pkg.isNotEmpty()
            row.template == BROWSER_SEARCH -> row.pkg.isEmpty() && row.extract.isBlank()
            row.template == "\${url:input}" -> true
            !Regex("[a-z][a-z0-9+.-]*://[^\\s]+").matches(row.template.replaceBefore(':', scheme)) -> false
            scheme in setOf("intent", "file", "content", "javascript", "data", "android-app") -> false
            else -> scheme in setOf("http", "https") || row.pkg.isNotEmpty()
        }) { "请输入有效网址或应用链接；搜索模板必须留空包名与提取正则" }
        return row
    }
}
