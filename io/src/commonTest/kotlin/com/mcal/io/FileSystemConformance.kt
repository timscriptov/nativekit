package com.mcal.io

import kotlinx.coroutines.*
import kotlin.random.Random
import kotlin.test.*

/** Executed unchanged against native application storage and real browser OPFS. */
internal class FileSystemConformance {
    private val id = "nativekit-test-${Random.nextLong().toULong().toString(16)}"
    private suspend fun files(): FileSystem = FileSystem.applicationData(id)

    suspend fun persistsAcrossFactoriesAndKeepsApplicationNamespacesSeparate() {
        val first = files()
        val second = files()
        val other = FileSystem.applicationData("$id-other")
        val path = "заметки/фото/данные.bin"
        val payload = ByteArray(150_007) { (it * 31 + 9).toByte() }
        try {
            first.createDirectories("заметки/фото")
            first.createDirectories("заметки/фото")
            first.openWrite(path).use { output ->
                ByteArraySource(payload).use { source ->
                    output.sink(closeUnderlying = false).use { sink ->
                        assertEquals(payload.size.toLong(), source.copyTo(sink, payload.size.toLong(), bufferSize = 4093))
                    }
                }
            }
            assertEquals(FileInfo(FileKind.File, payload.size.toLong()), second.info(path))
            assertNull(other.info(path))
            second.openRead(path).use { input ->
                input.source(closeUnderlying = false).use { source -> assertContentEquals(payload, source.readByteArray(payload.size)) }
            }
            second.openWrite(path, FileWriteMode.OpenExisting).use { it.writeAt(70_000, byteArrayOf(1, 2, 3)); it.resize(70_003) }
            first.openRead(path).use { input ->
                assertEquals(70_003L, input.size())
                val actual = ByteArray(3); assertEquals(3, input.readAt(70_000, actual)); assertContentEquals(byteArrayOf(1, 2, 3), actual)
            }
            first.openWrite(path).use { assertEquals(0L, it.size()) }
            second.openRead(path).use { assertEquals(0L, it.size()) }
        } finally {
            withContext(NonCancellable) {
                first.delete(path); first.delete("заметки/фото"); first.delete("заметки")
            }
        }
    }

    suspend fun streamsDirectoriesWithLimitsAndOwnsCursorLifetime() {
        val files = files()
        try {
            files.createDirectories("items/sub")
            for (name in listOf("a.bin", "б.bin", "c.bin")) files.openWrite("items/$name").close()
            val entries = files.list("items", maximumEntries = 4).associate { it.name to it.kind }
            assertEquals(mapOf("sub" to FileKind.Directory, "a.bin" to FileKind.File, "б.bin" to FileKind.File, "c.bin" to FileKind.File), entries)
            assertFailsWith<IoLimitException> { files.list("items", maximumEntries = 3) }
            assertEquals(emptyList(), files.list("items/sub", maximumEntries = 0))
            assertFailsWith<IoException> { files.delete("items") }
            val cursor = files.openDirectory("items")
            cursor.use {
                val names = mutableSetOf<String>()
                while (true) { val entry = cursor.next() ?: break; assertTrue(names.add(entry.name)) }
                assertEquals(entries.keys, names)
                assertNull(cursor.next())
            }
            cursor.close()
            assertFailsWith<IllegalStateException> { cursor.next() }
            val cancelledOwner = files.openDirectory("items")
            coroutineScope {
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { cancelledOwner.close() }
                }
                job.cancelAndJoin()
            }
            assertFailsWith<IllegalStateException> { cancelledOwner.next() }
        } finally {
            withContext(NonCancellable) {
                for (name in listOf("a.bin", "б.bin", "c.bin", "sub")) files.delete("items/$name")
                files.delete("items")
            }
        }
    }

    suspend fun missingPathsAndTypeErrorsHaveConsistentSemantics() {
        val files = files()
        assertEquals(FileInfo(FileKind.Directory), files.info())
        assertNull(files.info("missing")); assertNull(files.info("missing/deep/file"))
        assertFalse(files.delete("missing")); assertFalse(files.delete("missing/deep/file"))
        assertFailsWith<IoException> { files.openRead("missing") }
        assertFailsWith<IoException> { files.openWrite("missing", FileWriteMode.OpenExisting) }
        assertNull(files.info("missing"))
        assertFailsWith<IoException> { files.openWrite("missing/file") }
        assertFailsWith<IoException> { files.openDirectory("missing") }
        try {
            files.openWrite("file").close()
            assertFailsWith<IoException> { files.createDirectories("file/sub") }
            assertFailsWith<IoException> { files.info("file/sub") }
            assertFailsWith<IoException> { files.openDirectory("file") }
            assertEquals(FileInfo(FileKind.File, 0), files.info("file"))
            assertTrue(files.delete("file")); assertFalse(files.delete("file"))
        } finally { withContext(NonCancellable) { files.delete("file") } }
    }

    suspend fun rejectsAbsoluteTraversalAndNonportablePathsBeforeAnyIo() {
        val files = files()
        for (path in listOf("/absolute", "../escape", "a/../b", "a//b", "a/", "a/./b", "C:/file", "a\\b", "nul", "COM1.txt", "x\u0000y", "a.", "a ")) {
            assertFailsWith<IllegalArgumentException>(path) { files.openWrite(path) }
            assertFailsWith<IllegalArgumentException>(path) { files.info(path) }
            assertFailsWith<IllegalArgumentException>(path) { files.delete(path) }
        }
        assertFailsWith<IllegalArgumentException> { files.openRead("") }
        assertFailsWith<IllegalArgumentException> { files.openWrite("") }
        assertFailsWith<IllegalArgumentException> { files.delete("") }
        files.createDirectories("")
    }
}
