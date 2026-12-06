package com.mcal.io

import kotlinx.coroutines.test.runTest
import kotlin.test.*

class StoragePathTest {
    @Test fun validatesApplicationIdentityBeforeAccessingAPlatform() = runTest {
        for (id in listOf("", ".", "..", "../app", "a/app", "C:app", "nul", "CON.txt", "a.", "a ", "x".repeat(129)))
            assertFailsWith<IllegalArgumentException>(id) { FileSystem.applicationData(id) }
    }
    @Test fun portablePathsRetainUnicodeAndRejectMalformedUtf16() {
        assertEquals(listOf("заметки", "📷.bin"), storageSegments("заметки/📷.bin"))
        assertFailsWith<IllegalArgumentException> { storageSegments("\uD800") }
    }
}
