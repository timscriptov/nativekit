package com.mcal.io

import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(NativeStorageHostApi::class)
class NativeStorageHostTest {
    @Test fun sdkDriversResolveTheSameFileAndRejectPathsOutsideTheStorageNamespace() = runTest {
        val files = FileSystem.applicationData("com.mcal.io.capture-test")
        files.createDirectories("recordings")
        val path = "recordings/голос.m4a"
        val native = files.nativeFilePath(path)
        assertTrue(native.endsWith("/com.mcal.io.capture-test/$path"))
        files.openWrite(path).use { it.writeAt(0, byteArrayOf(1, 2, 3)) }
        NativeFiles.openRead(native).use { input ->
            val bytes = ByteArray(3)
            assertEquals(3, input.readAt(0, bytes)); assertContentEquals(byteArrayOf(1, 2, 3), bytes)
        }
        for (invalid in listOf("", "../outside", "/absolute", "recordings/../outside", "C:\\outside")) {
            assertFailsWith<IllegalArgumentException>(invalid) { files.nativeFilePath(invalid) }
        }
        files.delete(path); files.delete("recordings")
    }
}
