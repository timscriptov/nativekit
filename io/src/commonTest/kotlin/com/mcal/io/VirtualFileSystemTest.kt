package com.mcal.io
import kotlinx.coroutines.test.runTest
import kotlin.test.*
class VirtualFileSystemTest {
    private class Files : FileSystem() {
        val opens=mutableListOf<String>()
        override suspend fun openRead(path:String):RandomAccessSource{opens.add(path);return ByteArraySource(byteArrayOf(42))}
        override suspend fun openWrite(path:String,mode:FileWriteMode):RandomAccessSink=error("unused")
        override suspend fun info(path:String)=FileInfo(FileKind.Directory)
        override suspend fun createDirectories(path:String){}
        override suspend fun delete(path:String)=true
        override suspend fun openDirectory(path:String)=object:DirectoryReader{override suspend fun next():DirectoryEntry?=null;override suspend fun close(){}}
    }
    @Test fun exactSegmentsChooseLongestMountAndSyntheticParents()=runTest {
        val root=Files();val nested=Files();val mounts=MountedFileSystem(mapOf("" to root,"media/private" to nested))
        mounts.openRead("media/private/file").close();mounts.openRead("media/privately/file").close()
        assertEquals(listOf("file"),nested.opens);assertEquals(listOf("media/privately/file"),root.opens)
        assertEquals(FileKind.Directory,mounts.info("media")?.kind)
        assertEquals(listOf(DirectoryEntry("media",FileKind.Directory)),mounts.list())
        assertFailsWith<IoException>{mounts.delete("media/private")}
    }
    @Test fun subtreeCannotTraverseAndDoesNotOwnService()=runTest {
        val files=Files();val child=files.subtree("prefix")
        child.openRead("file").close();assertEquals(listOf("prefix/file"),files.opens)
        assertFailsWith<IllegalArgumentException>{child.openRead("../file")};assertFailsWith<IllegalArgumentException>{child.delete("")}
    }
}
