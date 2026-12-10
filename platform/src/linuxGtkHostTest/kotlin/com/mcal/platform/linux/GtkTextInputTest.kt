package com.mcal.platform.linux

import kotlin.test.*

class GtkTextInputTest {
    @Test fun surroundingDeletionOffsetsDoNotSplitSurrogatePairs() {
        val text = "A🦀Б"
        assertEquals(1, shiftCodePoints(text, 3, -1))
        assertEquals(3, shiftCodePoints(text, 1, 1))
        assertEquals(0, shiftCodePoints(text, 3, Int.MIN_VALUE))
        assertEquals(4, shiftCodePoints(text, 0, Int.MAX_VALUE))
    }
}
