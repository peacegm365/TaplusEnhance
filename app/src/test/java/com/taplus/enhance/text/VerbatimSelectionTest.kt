package com.taplus.enhance.text

import org.junit.Assert.assertEquals
import org.junit.Test

class VerbatimSelectionTest {
    @Test fun selectAllKeepsOriginalWhitespaceAndPunctuation() {
        val source = "  Flutter\u00a0界面\r\n\t①  e\u0301 👩🏽‍💻\nhttps://example.com /a?b=1  "
        val pieces = TextSegmenter.segment(source)
        assertEquals(source, TextSegmenter.selected(source, pieces, pieces.map { true }))
        assertEquals("", TextSegmenter.selected(source, pieces, pieces.map { false }))
    }

    @Test fun contiguousRangeKeepsSeparatorsAndOffsetsAfterEmoji() {
        val source = "🙂前  A_1\n\tB-2  后"
        val pieces = TextSegmenter.segment(source)
        val picked = pieces.map { it.text in listOf("A_1", "B-2") }
        assertEquals("A_1\n\tB-2", TextSegmenter.selected(source, pieces, picked))
    }

    @Test fun skippedChipsDoNotLeakIntoCopy() {
        val source = "one  two  three"
        val pieces = TextSegmenter.segment(source)
        assertEquals("one three", TextSegmenter.selected(source, pieces, listOf(true, false, true)))
        assertEquals("", TextSegmenter.selected(source, pieces, listOf(true)))
    }
}
