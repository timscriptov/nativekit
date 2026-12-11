package com.mcal.image

import com.mcal.assets.AssetBytes
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public data class ImageLimits(
    public val maxEncodedBytes: Int = 16 * 1024 * 1024,
    public val maxDecodeBytes: Long = 128L * 1024 * 1024,
    public val maxDimension: Int = 4096,
    public val maxFrames: Int = 1000,
    public val maxFrameDurationMillis: Int = 60_000,
) {
    init {
        require(maxEncodedBytes in 1..256 * 1024 * 1024)
        require(maxDecodeBytes in 1..(2L * 1024 * 1024 * 1024))
        require(maxDimension in 1..32768 && maxFrames in 1..100_000 && maxFrameDurationMillis > 0)
    }
}
public enum class ImageFormat { Png, Jpeg, Gif, WebP }
public data class ImageInfo(public val width: Int, public val height: Int, public val animated: Boolean, public val format: ImageFormat)
/** Straight-alpha RGBA8 row-major bytes; a fresh snapshot is returned on each access. */
public class ImageFrame internal constructor(bytes: ByteArray, public val durationMillis: Int) {
    private val bytes = AssetBytes(bytes)
    public fun rgba(): ByteArray = bytes.copy()
}
public class ImageException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Old published engines can decode once but may lack this additive capability. */
public class ImageResetUnsupportedException : IllegalStateException("Image decoder reset is unavailable")

internal interface ImageDriver {
    val info: ImageInfo
    suspend fun next(): ImageFrame?
    suspend fun reset(): Unit = throw ImageResetUnsupportedException()
    suspend fun close()
}
internal expect suspend fun openImageDriver(encoded: ByteArray, limits: ImageLimits): ImageDriver

/** One owned, sequential decode. Closing waits for active decode and platform cleanup. */
public class ImageSequence internal constructor(private val driver: ImageDriver) : AsyncCloseable {
    private val lock = Mutex()
    private var closed = false
    private var closeFailure: Throwable? = null
    public val info: ImageInfo = driver.info
    public suspend fun nextFrame(): ImageFrame? = lock.withLock {
        check(!closed) { "Image sequence is closed" }
        driver.next()
    }
    /** Rebuilds the iterator from retained encoded bytes under the same worker/ownership gate.
     * Previously returned frame snapshots stay valid. Unsupported leaves the sequence unchanged;
     * a failed supported native reset leaves the decoder terminal.
     */
    public suspend fun reset() { lock.withLock {
        check(!closed) { "Image sequence is closed" }
        currentCoroutineContext().ensureActive();driver.reset();currentCoroutineContext().ensureActive()
    } }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        lock.withLock {
            if (!closed) {
                closed = true
                try { driver.close() } catch (error: Throwable) { closeFailure = error }
            }
            closeFailure?.let { throw it }
            Unit
        }
    }
    public companion object {
        /** The input is copied, and the platform decoder owns its own independent snapshot. */
        public suspend fun open(encoded: AssetBytes, limits: ImageLimits = ImageLimits()): ImageSequence {
            require(encoded.size in 1..limits.maxEncodedBytes)
            val driver = openImageDriver(encoded.copy(), limits)
            try { currentCoroutineContext().ensureActive(); return ImageSequence(driver) }
            catch (e: Throwable) { withContext(NonCancellable) { try { driver.close() } catch (close: Throwable) { e.addSuppressed(close) } }; throw e }
        }
    }
}
