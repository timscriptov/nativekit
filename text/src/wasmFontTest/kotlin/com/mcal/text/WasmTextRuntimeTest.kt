@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.text

import kotlin.js.Promise
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import org.khronos.webgl.*
import kotlin.test.Test
import kotlin.test.assertTrue

private fun font(name:String):Promise<Int8Array> = js("""(async()=>{
    const response=await fetch(new URL('nativekit/text-test/'+name,document.baseURI));
    if(!response.ok)throw new Error('Cannot load test font');
    return new Int8Array(await response.arrayBuffer());
})()""")
private suspend fun contract():TextRuntimeContract {
    verifyTextBrowserGateEnvironment()
    return TextRuntimeContract(listOf(font("Inter.ttf").await().toByteArray(),font("NotoSansArabic.ttf").await().toByteArray()))
}
class WasmTextRuntimeTest {
    @Test fun freshSourceAssets()=runTest{assertTrue(verifyTextBrowserGateEnvironment().matches(Regex("[0-9a-f]{64}")))}
    @Test fun ownership()=runTest{contract().enginesSurviveFactoryCloseAndDisposeTheirLayouts()}
    @Test fun visualMovement()=runTest{contract().visualCaretMovementUsesGraphemesAndWrappedBidiGeometry()}
    @Test fun attributedAttachments()=runTest{contract().attributedFontsAndInlineAttachmentsShareNativeAndWasmGeometry()}
    @Test fun shaping()=runTest{contract().unicodeShapingCaretsRtlAndOwnedPixelsUseOneApi()}
    @Test fun creationFailure()=runTest{contract().failedCreationDoesNotDisposeTheFactoryOrAnotherEngine()}
    @Test fun siblingEngines()=runTest{contract().convenienceFactoriesAndSiblingEnginesHaveIndependentLifetimes()}
}
