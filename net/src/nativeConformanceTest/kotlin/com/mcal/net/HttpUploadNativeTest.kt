@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.Test

class HttpUploadNativeTest {
    private suspend fun scenario(block: suspend HttpUploadConformance.() -> Unit) = withTimeout(20_000) {
        HttpUploadConformance(checkNotNull(getenv("NATIVEKIT_NET_TEST_URL")?.toKString())) {
            HttpClient.open(HttpClientOptions(systemProxy = false, maximumOpenResponses = 1))
        }.block()
    }
    @Test fun resume() = runBlocking { scenario { resumesAnIntraChunkPrefixAcrossNewFactories() } }
    @Test fun budgetsAndCancellation() = runBlocking { scenario { requestBudgetsAndCancellationPreserveConfirmedChunks() } }
    @Test fun sourceReplacement() = runBlocking { scenario { replacingTheSourceCannotAppendToThePreviousUpload() } }
    @Test fun conflictAndEmpty() = runBlocking { scenario { remoteConflictsResynchronizeAndEmptyFilesNeedNoPatch() } }
    @Test fun expiration() = runBlocking { scenario { expiredUploadsCreateAFreshResource() } }
    @Test fun protocolErrors() = runBlocking { scenario { protocolErrorsCannotSendBytesToAnotherOriginOrHideWrongOffsets() } }
    @Test fun reset() = runBlocking { scenario { resetAndDamagedJournalsNeverDeleteOrModifyTheSource() } }
    @Test fun bodyRanges() = runBlocking { scenario { bodyRangesAreRepeatableBorrowedAndBounded() } }
    @Test fun redirectPolicy() = runBlocking { scenario { rejectRedirectsNeverContactTheTargetAndStillAllow304() } }
    @Test fun earlyPeerClose() = runBlocking { scenario { earlyPeerCloseDuringUploadDoesNotKillTheHostOrLeakTheOnlySlot() } }
}
