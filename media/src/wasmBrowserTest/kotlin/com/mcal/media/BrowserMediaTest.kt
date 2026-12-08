package com.mcal.media
import com.mcal.io.BrowserFiles
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.js.*
import org.khronos.webgl.*
import org.w3c.files.Blob

class BrowserMediaTest {
    @Test fun lifecycleAndParentCancellationJoinPendingOpenAndSeek()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaOwnerConformance.lifecycleAndParentCancellationJoinPendingOpenAndSeek()}}
    @Test fun realSourceCallbacksRejectSiblingAndOwnerReentry()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaOwnerConformance.realSourceCallbacksRejectSiblingAndOwnerReentry()}}
    @Test fun ioBudgetDoesNotPrefetchOutsideTheRequestedRange()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.ioBudgetDoesNotPrefetchOutsideTheRequestedRange()}}
    @Test fun streamingSeekAndEof()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.streamingSeekAndEof()}}
    @Test fun asynchronousShortReadsAndBorrowedInput()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.asynchronousShortReadsAndBorrowedInput()}}
    @Test fun cancelledReadAndParentCloseJoinCallbacks()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.cancelledReadAndParentCloseJoinCallbacks()}}
    @Test fun failureAndSourceCallbackReentry()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.failureAndSourceCallbackReentry()}}
    @Test fun limitsAndInvalidInput()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.limitsAndInvalidInput()}}
    @Test fun immutableBlobUsesTheSameDecoder()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){
        val root = openMediaRuntime()
        try {
            val bytes = mediaTestWave(1024); val source = BrowserFiles.openRead(testBlob(bytes.toInt8Array()))
            val decoder = root.openAudio(source); assertEquals(1024L,decoder.info.totalFrames)
            assertEquals(23L,decoder.seek(23)); assertEquals(23L,decoder.read(FloatArray(50)).firstFrame)
        } finally { root.closeAndJoin() }
        println("MEDIA_BLOB_DONE")
    }}
}
@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun testBlob(bytes: Int8Array): Blob = js("new Blob([bytes])")
