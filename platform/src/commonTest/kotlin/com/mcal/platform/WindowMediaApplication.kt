package com.mcal.platform

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp

import com.mcal.io.RandomAccessSource
import com.mcal.media.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlin.test.*

/** Real decoder Source; teardown pauses in its callback finalizer before releasing bytes. */
internal class WindowMediaApplication(private val seek: Boolean) : NativeKitApplication {
    override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
    val entered = CompletableDeferred<Unit>()
    val finalizing = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    private val blocking = atomic(false)
    private val active = atomic(0)
    private val sourceClosed = atomic(0)
    private val childStopped = atomic(false)
    private val root = atomic<MediaRuntime?>(null)
    private val owner = atomic<MediaOwner?>(null)
    var closed = false
        private set
    private val bytes = ByteArray(1000044).also { bytes ->
        fun text(at: Int, value: String) { value.encodeToByteArray().copyInto(bytes,at) }
        fun number(at: Int, value: Int, count: Int) { repeat(count) { bytes[at+it]=(value ushr (8*it)).toByte() } }
        text(0,"RIFF"); number(4,bytes.size-8,4); text(8,"WAVEfmt "); number(16,16,4)
        number(20,1,2); number(22,1,2); number(24,48000,4); number(28,96000,4); number(32,2,2); number(34,16,2)
        text(36,"data"); number(40,bytes.size-44,4)
    }
    override fun create(window: ApplicationWindow) {
        kotlin.test.assertNotNull(window.scope.coroutineContext[com.mcal.image.ui.ImageUiOwner])
        owner.value = window.media
        window.setContent { Text("NativeKit window-owned Media") }
        window.scope.launch {
            try {
                val media = openMediaRuntime(); root.value = media
                val source = object : RandomAccessSource {
                    override suspend fun size() = bytes.size.toLong()
                    override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
                        active.incrementAndGet()
                        try {
                            if (blocking.value) {
                                try { entered.complete(Unit); awaitCancellation() }
                                finally { withContext(NonCancellable) { finalizing.complete(Unit); release.await() } }
                            }
                            if (position >= bytes.size) return -1
                            val count = minOf(length,bytes.size-position.toInt())
                            bytes.copyInto(destination,offset,position.toInt(),position.toInt()+count); return count
                        } finally { active.decrementAndGet() }
                    }
                    override suspend fun close() { assertEquals(0,active.value); assertEquals(1,sourceClosed.incrementAndGet()) }
                }
                if (seek) {
                    val decoder = media.openAudio(source); blocking.value = true; decoder.seek(450000)
                } else { blocking.value = true; media.openAudio(source) }
                fail("Blocked media operation must be cancelled by its window")
            } finally { childStopped.value = true }
        }
        // Runs on the host dispatcher. No application-specific media teardown is required.
        window.scope.launch { entered.await(); window.close() }
    }
    fun assertStillClosing() {
        assertFalse(closed); assertFalse(childStopped.value); assertEquals(0,sourceClosed.value); assertEquals(1,active.value)
    }
    override fun closed() {
        assertTrue(childStopped.value); assertEquals(1,sourceClosed.value); assertEquals(0,active.value)
        assertEquals(0,checkNotNull(owner.value).runtimeCount); assertEquals(0,checkNotNull(root.value).decoderCount)
        closed = true
    }
}
