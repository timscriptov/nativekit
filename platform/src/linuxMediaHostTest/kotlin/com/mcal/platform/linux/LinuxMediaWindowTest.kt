@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.linux

import com.mcal.platform.*
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.*

class LinuxMediaWindowTest {
    @Test fun windowJoinsMediaSourcesBeforeApplicationClosed() {
        val assets=checkNotNull(getenv("NATIVEKIT_LINUX_TEST_ASSETS")).toKString()
        for (seek in listOf(false,true)) {
            val app=WindowMediaApplication(seek)
            // External observer must remain alive while the host joins its cancelled UI scope.
            val verifier=CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val validation=verifier.async {
                try { withTimeout(15000) { app.finalizing.await() }; app.assertStillClosing() }
                finally { app.release.complete(Unit) }
            }
            try {
                NativeKitLinux.run(app,LinuxWindowOptions("NativeKit Media lifetime",390,640,software=true,
                    resourcesDirectory=assets,runtimePath="$assets/lib/libnativekit_runtime.so"))
                runBlocking { validation.await() }; assertTrue(app.closed)
            } finally { app.release.complete(Unit); verifier.cancel(); runBlocking { verifier.coroutineContext[Job]?.join() } }
        }
        println("MEDIA_LINUX_WINDOW_JOIN_DONE")
    }
}
