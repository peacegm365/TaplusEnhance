package com.taplus.enhance.copydirect

import android.net.Uri

internal object RuleTemplate {
    fun matchingUrl(urls: List<String>, triggers: List<Regex>): String? =
        urls.firstOrNull { url -> triggers.any { it.containsMatchIn(url) } } ?: urls.firstOrNull()

    fun expander(
        text: String, matchedText: String, link: String?, extraction: List<Regex>, parse: Boolean,
        encodeInput: Boolean, optional: List<String>,
    ): ((String, Boolean) -> String?)? {
        val values = mutableMapOf("input" to text, "match" to matchedText)
        var legacy = 1
        extraction.forEachIndexed { i, regex ->
            val match = regex.find(text) ?: return@forEachIndexed
            for (j in 1 until match.groups.size) {
                val value = match.groups[j]?.value ?: continue
                if (j == 1) values["r${i + 1}"] = value
                values["r${i + 1}_$j"] = value
                values["p${legacy++}"] = value
            }
        }
        if (parse && extraction.isNotEmpty() && legacy == 1) return null
        fun expand(template: String, encode: Boolean): String? {
            var missing = false
            val result = RuleFormat.placeholder.replace(template) {
                val key = it.groupValues[1]
                when {
                    key == "url:input" -> link
                    key.startsWith("url:") -> webUrls(values[key.removePrefix("url:")].orEmpty()).firstOrNull()
                    key.startsWith("raw:") -> values[key.removePrefix("raw:")]
                    key == "input" -> if (encode && encodeInput) Uri.encode(text) else text
                    else -> values[key]?.let { value -> if (encode) Uri.encode(value) else value }
                } ?: "".also { if (key !in optional) missing = true }
            }
            return result.takeUnless { missing }
        }
        return ::expand
    }
}
