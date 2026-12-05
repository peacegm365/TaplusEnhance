package com.taplus.enhance.copydirect

// Stop at whitespace and punctuation commonly surrounding a link in OCR prose.
private val webUrl = Regex("""https?://[^\s<>"“”‘’\p{IsHan}，。！？；：、（）【】]+""", RegexOption.IGNORE_CASE)

// OCR can wrap a URL between the host/path segments. Only join a slash-led
// continuation immediately after a complete URL at the end of a line.
private val wrappedPath = Regex(
    """(https?://[A-Za-z0-9.-]+(?::[0-9]+)?(?:/[A-Za-z0-9._~%+-]*)*)[ \t]*\r?\n[ \t]*(/[A-Za-z0-9._~%+-]+)""",
    RegexOption.IGNORE_CASE,
)

internal fun joinWrappedWebUrls(text: String): String = wrappedPath.replace(text, "$1$2")

internal fun webUrls(text: String): List<String> = webUrl.findAll(joinWrappedWebUrls(text))
    .mapNotNull { match ->
        val url = match.value
        if (url.endsWith("...") || url.endsWith('…')) null
        else url.trimEnd('.', ',', ';', '!', '?', ')', ']')
    }.toList()

/** Keep the host's word breaks except where they split a URL found in the original text. */
internal fun keepUrlWords(text: String?, words: List<String>): List<String> {
    if (text.isNullOrBlank()) return words
    val urls = webUrls(text)
    if (urls.isEmpty()) return words
    if (urls.singleOrNull() == text.trim()) return urls
    val joined = words.joinToString("")
    val offsets = joined.indices.filter { !joined[it].isWhitespace() }
    val compact = offsets.map { joined[it] }.joinToString("")
    var from = 0
    val spans = urls.mapNotNull { url ->
        val start = compact.indexOf(url, from)
        if (start < 0) return@mapNotNull null
        from = start + url.length
        offsets[start]..offsets[from - 1]
    }
    if (spans.isEmpty()) return words
    return buildList {
        var offset = 0
        var i = 0
        for (word in words) {
            val end = offset + word.length
            var cursor = offset
            while (i < spans.size && spans[i].first < end) {
                val span = spans[i]
                if (span.first >= offset) {
                    if (cursor < span.first) add(joined.substring(cursor, span.first))
                    add(joined.substring(span).filterNot(Char::isWhitespace))
                }
                cursor = span.last + 1
                if (cursor > end) break
                i++
            }
            if (cursor < end) add(joined.substring(cursor, end))
            offset = end
        }
    }
}