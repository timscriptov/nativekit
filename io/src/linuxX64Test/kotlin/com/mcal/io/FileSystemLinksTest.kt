@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.coroutines.*
import platform.posix.*
import kotlin.test.*

class FileSystemLinksTest {
    @Test fun directoryAliasesWorkButMetadataAndDeletionDoNotFollowTheFinalLink() = runBlocking {
        val id = "nativekit-test-links-${getpid()}"
        val files = FileSystem.applicationData(id)
        val root = applicationDataRoot().trimEnd('/') + "/$id"
        try {
            files.createDirectories("real")
            files.openWrite("real/file").use { it.writeAt(0, byteArrayOf(7)) }
            assertEquals(0, symlink("real", "$root/alias"))
            assertEquals(FileInfo(FileKind.SymbolicLink), files.info("alias"))
            files.createDirectories("alias/nested")
            assertEquals(FileInfo(FileKind.Directory), files.info("real/nested"))
            assertEquals(FileKind.SymbolicLink, files.list().single { it.name == "alias" }.kind)
            assertTrue(files.delete("alias"))
            assertEquals(FileInfo(FileKind.File, 1), files.info("real/file"))
            assertEquals(FileInfo(FileKind.Directory), files.info("real/nested"))
        } finally {
            withContext(NonCancellable) {
                files.delete("alias"); files.delete("real/nested"); files.delete("real/file"); files.delete("real")
                rmdir(root)
            }
        }
    }
}
