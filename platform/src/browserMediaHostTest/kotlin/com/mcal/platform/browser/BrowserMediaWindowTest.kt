package com.mcal.platform.browser

import com.mcal.platform.WindowMediaApplication
import kotlinx.browser.document
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class BrowserMediaWindowTest {
    @Test fun windowJoinsMediaSourcesBeforeApplicationClosed() = runTest(timeout=60.seconds) { withContext(Dispatchers.Default) {
        for (seek in listOf(false,true)) {
            val mount = "nativekit-media-window-test"
            document.createElement("div").also {
                it.id=mount; it.setAttribute("style","position:fixed;left:0;top:0;width:390px;height:640px")
                document.body!!.appendChild(it)
            }
            val app = WindowMediaApplication(seek); val errors = mutableListOf<Throwable>()
            var running: BrowserApplication? = null
            try {
                val host = NativeKitBrowser.open(app,BrowserWindowOptions(mount,onError=errors::add)); running=host
                withTimeout(15000) { app.finalizing.await() }
                app.assertStillClosing()
                val closing = async { host.awaitClosed() }; yield(); assertFalse(closing.isCompleted)
                app.release.complete(Unit); closing.await()
                assertTrue(app.closed); assertTrue(errors.isEmpty(),errors.joinToString { it.toString() })
            } finally { withContext(NonCancellable) {
                app.release.complete(Unit); running?.close()
                try { running?.awaitClosed() }
                finally { document.getElementById(mount)?.let { it.parentNode?.removeChild(it) } }
            } }
        }
        println("MEDIA_BROWSER_WINDOW_JOIN_DONE")
    } }
}
