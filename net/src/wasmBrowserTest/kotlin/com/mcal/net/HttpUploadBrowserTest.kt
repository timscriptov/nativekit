@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.Test

private fun uploadFixtureUrl(): String = js("globalThis.__karma__.config.nativekitHttpUrl")
private fun recordUploadCompleted(base: String): Promise<JsAny?> = js("fetch(base+'/upload-completed',{method:'POST',body:'passed'}).then(response=>{if(response.status!==201)throw new Error('Cannot record test completion');return null;})")
class HttpUploadBrowserTest {
    private suspend fun scenario(block: suspend HttpUploadConformance.() -> Unit) = withContext(Dispatchers.Default) {
        withTimeout(20_000) {
            HttpUploadConformance(uploadFixtureUrl()) { HttpClient.open(HttpClientOptions(maximumBufferedUploadBytes = 1, maximumOpenResponses = 1)) }.block()
            recordUploadCompleted(uploadFixtureUrl()).await()
        }
    }
    @Test fun resume() = runTest { scenario { resumesAnIntraChunkPrefixAcrossNewFactories() } }
    @Test fun budgetsAndCancellation() = runTest { scenario { requestBudgetsAndCancellationPreserveConfirmedChunks() } }
    @Test fun sourceReplacement() = runTest { scenario { replacingTheSourceCannotAppendToThePreviousUpload() } }
    @Test fun conflictAndEmpty() = runTest { scenario { remoteConflictsResynchronizeAndEmptyFilesNeedNoPatch() } }
    @Test fun expiration() = runTest { scenario { expiredUploadsCreateAFreshResource() } }
    @Test fun protocolErrors() = runTest { scenario { protocolErrorsCannotSendBytesToAnotherOriginOrHideWrongOffsets() } }
    @Test fun reset() = runTest { scenario { resetAndDamagedJournalsNeverDeleteOrModifyTheSource() } }
    @Test fun bodyRanges() = runTest { scenario { bodyRangesAreRepeatableBorrowedAndBounded() } }
    @Test fun redirectPolicy() = runTest { scenario { rejectRedirectsNeverContactTheTargetAndStillAllow304() } }
    @Test fun earlyPeerClose() = runTest { scenario { earlyPeerCloseDuringUploadDoesNotKillTheHostOrLeakTheOnlySlot() } }
}
