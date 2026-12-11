@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class,kotlinx.coroutines.DelicateCoroutinesApi::class,kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.text

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.*
import kotlin.test.*

private fun fonts():List<ByteArray> {
    val directory=checkNotNull(getenv("NATIVEKIT_FONT_DIRECTORY")).toKString()
    return listOf("Inter.ttf","NotoSansArabic.ttf").map { name ->
        val file=checkNotNull(fopen("$directory/$name","rb"))
        try {
            check(fseek(file,0,SEEK_END)==0);val size=ftell(file).toInt();check(size in 1..8*1024*1024);rewind(file)
            ByteArray(size).also{bytes->bytes.usePinned{check(fread(it.addressOf(0),1u,size.toULong(),file)==size.toULong())}}
        }finally{fclose(file)}
    }
}
class TextRuntimeTest {
    @Test fun ownership()=runBlocking{TextRuntimeContract(fonts()).enginesSurviveFactoryCloseAndDisposeTheirLayouts()}
    @Test fun visualMovement()=runBlocking{TextRuntimeContract(fonts()).visualCaretMovementUsesGraphemesAndWrappedBidiGeometry()}
    @Test fun attributedAttachments()=runBlocking{TextRuntimeContract(fonts()).attributedFontsAndInlineAttachmentsShareNativeAndWasmGeometry()}
    @Test fun shaping()=runBlocking{TextRuntimeContract(fonts()).unicodeShapingCaretsRtlAndOwnedPixelsUseOneApi()}
    @Test fun creationFailure()=runBlocking{TextRuntimeContract(fonts()).failedCreationDoesNotDisposeTheFactoryOrAnotherEngine()}
    @Test fun siblingEngines()=runBlocking{TextRuntimeContract(fonts()).convenienceFactoriesAndSiblingEnginesHaveIndependentLifetimes()}
    @Test fun editorWorkerRetainsCodeAfterTheUiOwnerClosesTheFactory()=runBlocking<Unit> {
        val runtime=TextRuntime.open();val data=fonts()
        val ready=CompletableDeferred<Unit>();val proceed=CompletableDeferred<Unit>()
        val dispatcher=newSingleThreadContext("nativekit-font-test")
        try {
            val task=async(dispatcher) {
                runtime.create(data).use { engine ->
                    ready.complete(Unit);proceed.await()
                    engine.layout("editor worker").use{assertTrue(engine.raster(it).rgba.isNotEmpty())}
                }
            }
            ready.await();runtime.close();proceed.complete(Unit);task.await()
            assertFailsWith<IllegalStateException>{runtime.create(data)}
        }finally{proceed.complete(Unit);runtime.close();dispatcher.close()}
    }
}
