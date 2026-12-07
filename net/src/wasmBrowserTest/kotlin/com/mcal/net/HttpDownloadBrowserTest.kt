@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.Test

private fun downloadFixtureUrl(): String = js("globalThis.__karma__.config.nativekitHttpUrl")
private fun recordDownloadCompleted(base: String): Promise<JsAny?> = js("fetch(base+'/download-completed',{method:'POST',body:'passed'}).then(response=>{if(response.status!==201)throw new Error('Cannot record test completion');return null;})")
class HttpDownloadBrowserTest {
    private suspend fun scenario(block: suspend HttpDownloadConformance.() -> Unit) = withContext(Dispatchers.Default) {
        withTimeout(20_000) {
            HttpDownloadConformance(downloadFixtureUrl()) { HttpClient.open() }.block()
            recordDownloadCompleted(downloadFixtureUrl()).await()
        }
    }
    @Test fun resume() = runTest { scenario { resumesAfterFailureAcrossNewFactoriesAndRecognizesCompletedFiles() } }
    @Test fun entityChanged() = runTest { scenario { aNewEntityReplacesTheOldPrefix() } }
    @Test fun redirectChanged() = runTest { scenario { redirectsCannotReuseAnotherResourcesEntityTag() } }
    @Test fun noRangeOrValidator() = runTest { scenario { missingValidatorsAndIgnoredRangesRestartSafely() } }
    @Test fun invalidResponse() = runTest { scenario { invalidRangesAndHttpErrorsKeepTheReceivedPrefix() } }
    @Test fun cancelAndLimit() = runTest { scenario { cancellationCommitsThePrefixAndLimitsRejectBeforeWriting() } }
    @Test fun segmented() = runTest { scenario { segmentedResponsesRespectRequestBudgetsAndResumeOffsets() } }
    @Test fun targetOwnership() = runTest { scenario { ownershipEmptyResourcesAndResetHaveConsistentSemantics() } }
}
