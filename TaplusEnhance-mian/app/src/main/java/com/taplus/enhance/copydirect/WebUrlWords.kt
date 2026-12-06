package com.taplus.enhance.copydirect

// Stop at whitespace and punctuation commonly surrounding a link in OCR prose.
// Use the explicit script property spelling shared by Android ICU and the JVM.
private val webUrl = Regex("""https?://[^\s<>"“”‘’\p{sc=Han}，。！？；：、（）【】]+""", RegexOption.IGNORE_CASE)

// Restore separators OCR confidently identifies as belonging to a URL. Do not
// concatenate arbitrary whitespace-separated words in surrounding prose.
private val spacedWebPrefix = Regex(
    """\b(https?)[ \t]*[:：][ \t]*[/／][ \t]*[/／][ \t]*((?:[A-Za-z0-9-]+[ \t]*[.．][ \t]*)+[A-Za-z]{2,})(?![A-Za-z0-9-])""",
    RegexOption.IGNORE_CASE,
)
private val spacedQuarkShare = Regex(
    """(https?://pan\.quark\.cn)\s*/\s*s\s*/\s*((?:[a-f0-9]\s*){11}[a-f0-9])(?![A-Za-z0-9_-])""",
    RegexOption.IGNORE_CASE,
)

// OCR can wrap a URL between the host/path segments. Only join a slash-led
// continuation immediately after a complete URL at the end of a line.
private val wrappedPath = Regex(
    """(https?://[A-Za-z0-9.-]+(?::[0-9]+)?(?:/[A-Za-z0-9._~%+-]*)*)[ \t]*\r?\n[ \t]*(/[A-Za-z0-9._~%+-]+)""",
    RegexOption.IGNORE_CASE,
)

// OCR also breaks a link with a space inside one line, right after a path segment or
// before a query. Rejoin only when the continuation is unambiguously part of the link:
// a slash-led path, or a query that carries its own `?`/`=`. A plain word after the URL is
// prose, and guessing would corrupt the link.
private val splitUrl = Regex(
    """(https?://[A-Za-z0-9.-]+(?::[0-9]+)?(?:/[A-Za-z0-9._~%+-]*)*)[ \t]+([/?][A-Za-z0-9._~%?=&+-]+)""",
    RegexOption.IGNORE_CASE,
)

// The leading slash on a wrapped Coolapk feed ID is sometimes lost by OCR.
// Require the share-query shape before supplying punctuation; never change token characters.
private val coolapkShareOcr = Regex(
    """(https?://(?:www\.)?coolapk\.com/feed)\s*/?\s*(\d+)\s*\?\s*s\s*=\s*([A-Za-z0-9_-]+(?:[ \t]*\r?\n[ \t]*(?=[A-Za-z0-9_-]*\d)[A-Za-z0-9_-]{6,})*)""",
    RegexOption.IGNORE_CASE,
)

// A link may appear without a scheme. Accept `www.` hosts, a host with a known
// top-level domain plus a path, or a bare host with a known top-level domain.
// The lookbehind keeps the host of a scheme link from matching a second time.
private const val KNOWN_TLD =
    "com|cn|net|org|io|co|cc|tv|me|app|dev|xyz|top|info|gov|edu|link|site|vip|club|shop|wiki|blog|live|fun|pro|mobi|asia|news|tech|store"
private const val URL_TAIL = """[^\s<>"“”‘’\p{sc=Han}，。！？；：、（）【】]*"""
private val bareWebUrl = Regex(
    """(?<![A-Za-z0-9@._/-])(?:(?:www\.)(?:[A-Za-z0-9-]+\.)+(?:$KNOWN_TLD)(?::[0-9]+)?$URL_TAIL|(?:[A-Za-z0-9-]+\.)+(?:$KNOWN_TLD)/$URL_TAIL|(?:[A-Za-z0-9-]+\.)+(?:$KNOWN_TLD))""",
    RegexOption.IGNORE_CASE,
)

internal fun repairOcrShareUrl(text: String): String = coolapkShareOcr.replace(text) { m ->
    val (feed, id, token) = m.destructured
    "$feed/$id?s=${token.filterNot { it.isWhitespace() }}"
}

internal fun joinWrappedWebUrls(text: String): String {
    var result = spacedWebPrefix.replace(text.replace('\u00a0', ' ').replace('\u202f', ' ')) { match ->
        val (scheme, host) = match.destructured
        "$scheme://${host.replace('．', '.').filterNot(Char::isWhitespace)}"
    }
    result = spacedQuarkShare.replace(result) { match ->
        val (host, token) = match.destructured
        "$host/s/${token.filterNot(Char::isWhitespace)}"
    }
    result = wrappedPath.replace(result, "$1$2")
    // A single pass misses a link broken in more than one place; repeat until stable.
    repeat(3) {
        val joined = splitUrl.replace(result, "$1$2")
        if (joined == result) return@repeat
        result = joined
    }
    return result
}

internal fun webUrls(text: String): List<String> {
    val joined = joinWrappedWebUrls(text)
    val urls = webUrl.findAll(joined).mapNotNull { cleanUrl(it.value) }.toMutableList()
    val covered = webUrl.findAll(joined).map { it.range }.toList()
    for (match in bareWebUrl.findAll(joined)) {
        if (covered.any { match.range.first >= it.first && match.range.last <= it.last }) continue
        cleanUrl(match.value)?.let { urls += it }
    }
    return urls
}

private fun cleanUrl(url: String): String? = when {
    url.endsWith("...") || url.endsWith('…') -> null
    else -> url.trimEnd('.', ',', ';', '!', '?', ')', ']')
}

/** Keep the host's word breaks except where they split a URL found in the original text. */
internal fun keepUrlWords(text: String?, words: List<String>): List<String> {
    // Some image OCR callbacks supply only WordBeans. Keep their boundaries while
    // locating a URL; joining every chip without spaces would swallow nearby prose.
    val source = joinWrappedWebUrls(text.takeUnless { it.isNullOrBlank() } ?: words.joinToString(" "))
    val urls = webUrls(source)
    if (urls.isEmpty()) return words
    if (urls.singleOrNull() == source.trim()) return urls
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