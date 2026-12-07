package com.mcal.nativekit.launcher

import kotlin.test.*

class AndroidEditSessionTest {
    private fun snapshot(text: String, a: Int = text.length, c: Int = a, from: Int = -1, to: Int = -1) =
        NativeKitEditSession.Snapshot(text, a, c, from, to)

    @Test fun anEditorActionWaitsForItsLastBatchedEditAndIsDeliveredOnce() {
        val session = NativeKitEditSession()
        session.open("field"); session.accept("field", 7, 0)
        session.last = snapshot("before")
        session.changed(snapshot("final text"))
        session.requestSubmit()
        assertFalse(session.takeSubmit())
        assertTrue(session.accept("field", 7, 1))
        assertTrue(session.takeSubmit())
        assertFalse(session.takeSubmit())
    }

    @Test fun aPendingEditorActionCannotSubmitAnotherFieldOrANewEpoch() {
        val session = NativeKitEditSession()
        session.open("first"); session.accept("first", 8, 0); session.requestSubmit()
        session.open("second"); session.accept("second", 8, 0)
        assertFalse(session.takeSubmit())
        session.requestSubmit(); session.accept("second", 9, 0)
        assertFalse(session.takeSubmit())
    }

    @Test fun anUnacknowledgedBatchCannotBeOverwrittenByAnOlderNativeFrame() {
        val session = NativeKitEditSession()
        session.open("field"); assertTrue(session.accept("field", 7, 0))
        session.last = snapshot("before")
        assertEquals(1L, session.changed(snapshot("Привет 😀", 2, 9, 0, 6)))
        assertEquals(0L, session.delivered) // A batch may still be open in the platform editor.
        assertFalse(session.accept("field", 7, 0))
        assertEquals("Привет 😀", session.last.text)
        assertTrue(session.accept("field", 7, 1))
        assertEquals(1L, session.delivered)
    }

    @Test fun staleConnectionsCannotEditTheNextFieldOrAResumedSession() {
        val session = NativeKitEditSession()
        session.open("first"); session.accept("first", 8, 0)
        val generation = session.generation
        assertTrue(session.valid(8, generation))
        session.active = false; session.generation++
        assertFalse(session.valid(8, generation))
        session.active = true
        assertFalse(session.valid(8, generation))
        session.open("second"); session.accept("second", 8, 0)
        assertFalse(session.valid(8, generation))
        assertFalse(session.accept("first", 8, Long.MAX_VALUE))
        session.clear(); assertFalse(session.valid(8, session.generation))
    }

    @Test fun modelEpochChangesSupersedeLocalCompositionWithoutLosingLongPrecision() {
        val session = NativeKitEditSession()
        val epoch = (1L shl 54) + 71
        session.open("field"); session.accept("field", epoch, 0)
        val generation = session.generation
        session.changed(snapshot("日本語", 3, 0, 0, 3))
        assertFalse(session.accept("field", epoch, 0))
        assertTrue(session.accept("field", epoch + 1, 0))
        assertFalse(session.valid(epoch, generation))
        assertEquals(epoch + 1, session.epoch)
        assertEquals(0L, session.sequence)
    }

    @Test fun selectionAndCompositionChangesAreEditsAndInvalidRangesAreRejected() {
        val session = NativeKitEditSession(); session.open("field"); session.accept("field", 1, 0)
        assertEquals(1L, session.changed(snapshot("😀ab", 4, 2)))
        assertEquals(0L, session.changed(snapshot("😀ab", 4, 2)))
        assertEquals(2L, session.changed(snapshot("😀ab", 4, 2, 2, 4)))
        assertEquals(3L, session.changed(snapshot("😀ab", 4, 2)))
        assertFailsWith<IllegalArgumentException> { snapshot("a", 2) }
        assertFailsWith<IllegalArgumentException> { snapshot("a", 0, 0, 1, 2) }
    }
}
