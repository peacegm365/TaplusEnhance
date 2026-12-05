package com.taplus.enhance.text

import com.taplus.enhance.copydirect.webUrls

/**
 * Replaces the host's word segmentation for the recognition sheet.
 *
 * Chinese is cut one character per chip (the user selects single characters). A
 * detected web URL is kept as one chip so it can be copied/shared whole. Every chip
 * still maps back to an exact slice of the source text.
 */
internal object TextSegmenter {
    /** A chip's source span, so a selection rebuilds the exact text back. */
    data class Piece(val text: String, val start: Int, val end: Int)

    fun segment(text: String): List<Piece> {
        val pieces = mutableListOf<Piece>()
        // Mark URL ranges first so the loop below never splits inside one.
        val urlSpans = mutableListOf<Pair<Int, Int>>()
        runCatching {
            var from = 0
            for (url in webUrls(text)) {
                val at = text.indexOf(url, from)
                if (at >= 0) {
                    urlSpans += at to (at + url.length)
                    from = at + url.length
                }
            }
        }
        var index = 0
        while (index < text.length) {
            if (text[index].isWhitespace()) {
                index++
                continue
            }
            // A whole URL is one chip.
            val url = urlSpans.firstOrNull { it.first == index }
            if (url != null) {
                pieces += Piece(text.substring(url.first, url.second), url.first, url.second)
                index = url.second
                continue
            }
            val start = index
            val ch = text[index]
            // Chinese: one character per chip.
            if (isHan(ch)) {
                pieces += Piece(ch.toString(), start, start + 1)
                index++
                continue
            }
            var kind = kindOf(ch)
            index++
            while (index < text.length) {
                val current = text[index]
                if (current.isWhitespace() || isHan(current) || urlSpans.any { it.first == index }) break
                val currentKind = kindOf(current)
                if (currentKind != kind && !glued(text, index)) break
                kind = currentKind
                index++
            }
            val piece = text.substring(start, index)
            if (piece.isNotEmpty()) pieces += Piece(piece, start, index)
        }
        return pieces
    }

    private fun kindOf(c: Char): Int = when {
        c.isDigit() -> DIGITS
        c.isLetter() || c == '_' -> WORD
        c in GLUE -> GLUED
        else -> SYMBOL
    }

    /** CJK unified ideographs (incl. extensions and compatibility). */
    private fun isHan(c: Char): Boolean = c in '\u3400'..'\u9FFF' || c in '\uF900'..'\uFAFF'

    /** A symbol joins the run it sits inside: `/` in a link, `@` in a handle, `-` in a word. */
    private fun glued(text: String, index: Int): Boolean {
        val c = text[index]
        if (c !in GLUE) return false
        val previous = text[index - 1]
        val next = text.getOrNull(index + 1) ?: return false
        return previous.isLetterOrDigit() && next.isLetterOrDigit()
    }

    private const val DIGITS = 1
    private const val WORD = 2
    private const val GLUED = 4
    private const val SYMBOL = 3
    private val GLUE = setOf('@', '.', '#', '-', '&', '_', '/', ':', '+', '?', '=', '%', '~')

    fun rebuild(pieces: List<Piece>): String = pieces.joinToString("") { it.text }
}
