package com.taplus.enhance.update

import com.taplus.enhance.config.Config
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal object ReleaseUpdates {
    private const val PROJECT_URL = "https://gitlab.com/FengGuan/TaplusEnhance"
    private const val API = "https://gitlab.com/api/v4/projects/89965781"

    data class Release(
        val versionCode: Long,
        val version: String,
        val notes: String,
        val pageUrl: String,
        val apkUrl: String?,
        val addonUrl: String?,
        val testing: Boolean,
    )

    fun fetch(acceptTesting: Boolean): Release? {
        val connection = (URL("$API/releases?per_page=100").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", Config.TAG)
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = connection.responseCode
            if (code == 429) {
                error("更新接口请求次数已达上限，请稍后重试")
            }
            check(code in 200..299) { "更新服务返回 $code" }
            val json = connection.inputStream.bufferedReader().use { JSONArray(it.readText()) }
            return select(json, acceptTesting)
        } finally {
            connection.disconnect()
        }
    }

    fun select(releases: JSONArray, acceptTesting: Boolean): Release? =
        (0 until releases.length()).mapNotNull { index ->
            val json = releases.optJSONObject(index) ?: return@mapNotNull null
            runCatching { decode(json) }.getOrNull()?.takeIf { acceptTesting || !it.testing }
        }.maxByOrNull { it.versionCode }

    fun decode(json: JSONObject): Release {
        require(!json.optBoolean("upcoming_release")) { "尚未发布" }
        val tag = json.getString("tag_name")
        require(tag.matches(Regex("[0-9]+-[A-Za-z0-9._-]+"))) { "无法识别发布标签" }
        val code = tag.substringBefore('-').toLongOrNull()
        val version = tag.substringAfter('-', "").removePrefix("v").trim()
        require(code != null && code > 0 && version.isNotEmpty()) { "无法识别发布版本" }
        val page = "$PROJECT_URL/-/releases/$tag"
        val packages = "$API/packages/generic/TaplusEnhance/$tag/"
        val assets = json.optJSONObject("assets")?.optJSONArray("links") ?: JSONArray()
        var apk: String? = null
        var addon: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val url = asset.optString("url")
            if (!url.startsWith(packages)) continue
            val name = url.removePrefix(packages)
            if ('/' in name) continue
            if (name.startsWith("TaplusEnhance-") && name.endsWith(".apk")) apk = url
            if (name == "Taplus-AES-v$version.zip" ||
                (addon == null && name == "Taplus-AES-Magisk-v$version.zip")) addon = url
        }
        // GitLab has no prerelease flag. Mark testing releases in the release title.
        val testing = json.optString("name").startsWith("[Pre-release]", ignoreCase = true)
        return Release(code, version, json.optString("description").trim(), page, apk, addon, testing)
    }
}
