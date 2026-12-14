package com.taplus.enhance.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LabelRowsTest {
    @Test fun fullGroupMayHaveAHeading() {
        assertEquals(1, LabelRows.lineIndex(1, 4, 4, false, false, false))
        assertEquals(2, LabelRows.lineIndex(1, 4, 5, true, false, false))
    }

    @Test fun alignFromUnclippedEnd() {
        assertEquals(2, LabelRows.lineIndex(1, 4, 9, true, false, true))
        assertEquals(5, LabelRows.lineIndex(3, 7, 9, false, true, false))
    }

    @Test fun ambiguousOrIncompleteGroupsFallBack() {
        assertNull(LabelRows.lineIndex(1, 4, 9, false, true, true))
        assertNull(LabelRows.lineIndex(1, 4, 6, true, false, false))
        assertNull(LabelRows.lineIndex(1, 4, 3, false, false, true))
    }
}
