@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.Test

class HttpDownloadNativeTest {
    private suspend fun scenario(block: suspend HttpDownloadConformance.() -> Unit) = withTimeout(20_000) {
        HttpDownloadConformance(checkNotNull(getenv("NATIVEKIT_NET_TEST_URL")?.toKString())) {
            HttpClient.open(HttpClientOptions(systemProxy = false))
        }.block()
    }
    @Test fun resume() = runBlocking { scenario { resumesAfterFailureAcrossNewFactoriesAndRecognizesCompletedFiles() } }
    @Test fun entityChanged() = runBlocking { scenario { aNewEntityReplacesTheOldPrefix() } }
    @Test fun redirectChanged() = runBlocking { scenario { redirectsCannotReuseAnotherResourcesEntityTag() } }
    @Test fun noRangeOrValidator() = runBlocking { scenario { missingValidatorsAndIgnoredRangesRestartSafely() } }
    @Test fun invalidResponse() = runBlocking { scenario { invalidRangesAndHttpErrorsKeepTheReceivedPrefix() } }
    @Test fun cancelAndLimit() = runBlocking { scenario { cancellationCommitsThePrefixAndLimitsRejectBeforeWriting() } }
    @Test fun segmented() = runBlocking { scenario { segmentedResponsesRespectRequestBudgetsAndResumeOffsets() } }
    @Test fun targetOwnership() = runBlocking { scenario { ownershipEmptyResourcesAndResetHaveConsistentSemantics() } }
}
