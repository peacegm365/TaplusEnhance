package com.taplus.enhance.text

import com.taplus.enhance.copydirect.webUrls
import java.text.BreakIterator
import java.util.Locale

/** Selectable spans for the recognition sheet; offsets are UTF-16 indices. */
internal object TextSegmenter {
    data class Piece(val text: String, val start: Int, val end: Int)

    fun segment(text: String, singleHan: Boolean = true): List<Piece> {
        val urls = mutableMapOf<Int, Int>()
        var from = 0
        for (url in webUrls(text)) {
            val at = text.indexOf(url, from)
            if (at >= 0) {
                from = at + url.length
                urls[at] = from
            }
        }
        val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
        val words = if (singleHan) null else BreakIterator.getWordInstance(Locale.CHINESE).apply { setText(text) }
        return buildList {
            var index = 0
            while (index < text.length) {
                val start = index
                val cp = text.codePointAt(start)
                index = urls[start] ?: if (isWord(cp)) wordEnd(text, start, urls)
                    else if (words != null && Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)
                        words.following(start).coerceAtMost(urls.keys.filter { it > start }.minOrNull() ?: text.length)
                    else characters.following(start)
                if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) {
                    add(Piece(text.substring(start, index), start, index))
                }
            }
        }
    }

    private fun wordEnd(text: String, start: Int, urls: Map<Int, Int>): Int {
        var index = start
        while (index < text.length && (index == start || index !in urls)) {
            val cp = text.codePointAt(index)
            val next = index + Character.charCount(cp)
            if (!isWord(cp) && Character.getType(cp) != Character.NON_SPACING_MARK.toInt() &&
                !(cp in connectors && next < text.length && next !in urls && isWord(text.codePointAt(next)))) break
            index = next
        }
        return index
    }

    private fun isWord(cp: Int): Boolean = Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN &&
        Character.isLetterOrDigit(cp)

    private val connectors = setOf('-'.code, '_'.code, '\''.code, '’'.code)

    fun rebuild(pieces: List<Piece>): String = pieces.joinToString("") { it.text }

    /** Preserve original separators inside each selected range, without copying skipped words. */
    fun selected(source: String, pieces: List<Piece>, selected: List<Boolean>): String {
        if (pieces.isEmpty() || pieces.size != selected.size) return ""
        if (selected.all { it }) return source
        return buildString {
            for ((i, piece) in pieces.withIndex()) {
                if (!selected[i]) continue
                if (i > 0 && selected[i - 1]) append(source, pieces[i - 1].end, piece.start)
                else if (isNotEmpty()) append(' ')
                append(piece.text)
            }
        }
    }
}
