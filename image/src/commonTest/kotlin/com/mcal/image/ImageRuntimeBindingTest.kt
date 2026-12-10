package com.mcal.image

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.*

class ImageRuntimeBindingTest {
    @Test fun desktopBindingIncludingMacDylibIsAuthoritativeAndNeverReadsFallback() {
        val selected=ImageRuntimeBinding("/selected/private/libnativekit_runtime.dylib")
        assertEquals("/selected/private/libnativekit_runtime.dylib",imageRuntimeLibraryPath(selected){error("fallback must not run")})
        assertFalse("private/libnativekit" in selected.toString())
    }
    @Test fun unboundIosStaticOrStandaloneCallPreservesEnvironmentThenProcessRoot() {
        var reads=0
        assertEquals("environment-runtime",imageRuntimeLibraryPath(EmptyCoroutineContext){reads++;"environment-runtime"})
        assertNull(imageRuntimeLibraryPath(EmptyCoroutineContext){reads++;null})
        assertEquals(2,reads)
    }
    @Test fun siblingAndNestedScopesRemainIsolatedWithoutChangingTheirParent()=runTest {
        val first=ImageRuntimeBinding("first-runtime.so");val second=ImageRuntimeBinding("second-runtime.so")
        coroutineScope {
            val a=async(first){yield();val before=imageRuntimeLibraryPath(currentCoroutineContext()){null};val nested=withContext(second){imageRuntimeLibraryPath(currentCoroutineContext()){null}};val after=imageRuntimeLibraryPath(currentCoroutineContext()){null};listOf(before,nested,after)}
            val b=async(second){yield();imageRuntimeLibraryPath(currentCoroutineContext()){null}}
            assertEquals(listOf("first-runtime.so","second-runtime.so","first-runtime.so"),a.await());assertEquals("second-runtime.so",b.await())
        }
        assertEquals("parent",imageRuntimeLibraryPath(currentCoroutineContext()){"parent"})
    }
    @Test fun pathValidationPrecedesNativeAllocation() {
        for(path in listOf(""," ","bad\u0000path","\uD800","x".repeat(32768)))assertFailsWith<IllegalArgumentException>{ImageRuntimeBinding(path)}
        assertEquals("C:/user/Unicode 世界/runtime.dll",ImageRuntimeBinding("C:/user/Unicode 世界/runtime.dll").libraryPath)
    }
}
