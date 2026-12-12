package com.mcal.media

import com.mcal.io.RandomAccessSource
import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeSource

public enum class MediaVideoAudio { Required, Disabled }
public data class MediaVideoPlayerOptions(
    public val video: MediaVideoDecodeOptions = MediaVideoDecodeOptions(maximumBufferedFrames = 1),
    public val audioDecode: MediaDecodeOptions = MediaDecodeOptions(),
    public val audio: MediaAudioPlayerOptions = MediaAudioPlayerOptions(),
    public val audioMode: MediaVideoAudio = MediaVideoAudio.Required,
    public val initiallyPaused: Boolean = true,
) {
    internal fun snapshot() = copy(audio = audio.snapshot())
    // Current immutable snapshot, transient replacement snapshot and reusable decode buffer.
    internal val bufferBytes: Int get() = (video.maximumWidth.toLong()*video.maximumHeight*12).toInt()
}
public sealed interface MediaVideoPlayerState {
    public data object Paused : MediaVideoPlayerState
    public data object Playing : MediaVideoPlayerState
    public data class Seeking(public val timestampNanos: Long, public val playWhenReady: Boolean) : MediaVideoPlayerState
    public data object Ended : MediaVideoPlayerState
    public data object Closed : MediaVideoPlayerState
    public data class Failed(public val error: Throwable) : MediaVideoPlayerState
}
/** Immutable, retained RGBA8 sRGB snapshot. Copies belong to the caller's memory budget. */
public class MediaVideoFrame internal constructor(
    public val generation: Long, public val info: MediaVideoInfo,
    public val timestampNanos: Long, public val durationNanos: Long, private val pixels: ByteArray,
) {
    public fun copyTo(destination: ByteArray, offsetBytes: Int = 0) {
        require(offsetBytes >= 0 && offsetBytes <= destination.size && pixels.size <= destination.size-offsetBytes)
        pixels.copyInto(destination, offsetBytes)
    }
    public fun copyPixels(): ByteArray = pixels.copyOf()
}

/** Audio's consumed source timeline is master. Silence/shorter audio uses a monotonic clock.
 * Calls are serialized by the owning player; discontinuities are retained rather than averaged.
 */
internal class MediaVideoClock(private val now: () -> Long) {
    private var base = 0L
    private var mark = 0L
    private var running = false
    private var following = false
    fun reset(position: Long, playing: Boolean, audio: Boolean) { base=position;mark=now();running=playing;following=audio }
    fun position(): Long {
        if (!running || following) return base
        val elapsed=(now()-mark).coerceAtLeast(0)
        return if(elapsed > Long.MAX_VALUE-base) Long.MAX_VALUE else base+elapsed
    }
    fun pause() { base=position();running=false }
    fun play() { if(!running){mark=now();running=true} }
    fun audio(timestamp: Long, complete: Boolean) {
        if(!following || !running) return
        base=timestamp.coerceAtLeast(base);mark=now()
        if(complete) following=false
    }
}
internal class MediaSharedInput(source: RandomAccessSource) : RandomAccessSource {
    private val gate=Mutex()
    private var input: RandomAccessSource?=source
    override suspend fun size(): Long=gate.withLock { (input ?: throw mediaClosed()).size() }
    override suspend fun readAt(position: Long,destination: ByteArray,offset: Int,length: Int): Int=
        gate.withLock { (input ?: throw mediaClosed()).readAt(position,destination,offset,length) }
    // Track decoders borrow this view. Only the player's outer source owner closes the original.
    override suspend fun close() = Unit
    suspend fun release() { gate.withLock { input=null } }
}
internal suspend fun openMediaVideoPlayer(runtime: MediaRuntime, source: RandomAccessSource, options: MediaVideoPlayerOptions,
    closeSource: Boolean, audioFactory: suspend () -> MediaPlayerAudio): MediaVideoPlayer {
    rejectMediaReentry(runtime)
    val owner=MediaSourceOwner(runtime,source,closeSource)
    var player: MediaVideoPlayer?=null
    try {
        val frozen=options.snapshot();val parent=currentCoroutineContext()[MediaCall]
        val created=runtime.createPlayer(frozen.bufferBytes) { lease -> MediaVideoPlayer(runtime,MediaSharedInput(source),owner,lease,frozen,audioFactory,parent) }
        player=created;created.initialize();currentCoroutineContext().ensureActive();runtime.alive();return created
    }catch(error: Throwable){
        withContext(NonCancellable){try{if(player!=null)player.closeAndJoin() else owner.close()}catch(close: Throwable){if(close!==error)error.addSuppressed(close)}}
        if(error is CancellationException){currentCoroutineContext().ensureActive();if(runtime.isClosing)throw mediaClosed()};throw error
    }
}

/** Owns both tracks and all epochs. Frames are conflated for UI consumers, never queued without
 * a bound. Retaining older frame snapshots explicitly transfers that storage to the caller.
 * Audio follows consumed mixer frames; physical display/speaker latency is not compensated.
 */
public class MediaVideoPlayer internal constructor(
    private val runtime: MediaRuntime, private val input: MediaSharedInput, private val owner: MediaSourceOwner,
    private val lease: MediaLease, private val options: MediaVideoPlayerOptions,
    audioFactory: suspend () -> MediaPlayerAudio, parent: MediaCall?,
) : AsyncCloseable {
    private val scope=CoroutineScope(runtime.scope.coroutineContext+SupervisorJob(runtime.scope.coroutineContext[Job]))
    private val controls=Mutex()
    private val tasks=mutableListOf<Deferred<*>>()
    private var completion: CompletableDeferred<Unit>?=null
    private var failure: Throwable?=null
    private var audio: MediaAudioPlayer?=null
    private var metadata: MediaVideoInfo?=null
    public val info: MediaVideoInfo get()=synchronized(runtime.lock){checkNotNull(metadata)}
    private val mutableFrame=MutableStateFlow<MediaVideoFrame?>(null)
    public val frame: StateFlow<MediaVideoFrame?> = mutableFrame.asStateFlow()
    private val playing=MutableStateFlow(!options.initiallyPaused)
    private val mutableState=MutableStateFlow<MediaVideoPlayerState>(MediaVideoPlayerState.Paused)
    public val state: StateFlow<MediaVideoPlayerState> = mutableState.asStateFlow()
    private val origin=TimeSource.Monotonic.markNow()
    private val clock=MediaVideoClock { origin.elapsedNow().inWholeNanoseconds }
    private var epoch: Epoch?=null
    private var generation=0L
    private val startup=scope.async(context=parent ?: EmptyCoroutineContext,start=CoroutineStart.LAZY){
        if(options.audioMode==MediaVideoAudio.Required) {
            val opened=openMediaAudioPlayer(runtime,input,options.audio.copy(source=options.audio.source.copy(paused=true)),options.audioDecode,closeSource=false,countAsPlayer=false,preserveLeadingSilence=true,audioFactory=audioFactory)
            synchronized(runtime.lock){audio=opened}
            scope.launch {
                val terminal=opened.state.first { it is MediaPlayerState.Failed || it == MediaPlayerState.Closed }
                fail((terminal as? MediaPlayerState.Failed)?.error ?: mediaClosed())
            }
        }
        // The paused audio epoch includes any leading gap on the video timeline.
        replace(0,seekAudio=false)
    }
    internal suspend fun initialize(){startup.start();startup.await()}
    private fun alive(){failure?.let{throw it};if(completion!=null || runtime.isClosing || !scope.isActive)throw mediaClosed()}
    /** Invoke directly from a browser user action when audio requires activation. */
    public suspend fun activate(): Boolean { rejectMediaReentry(runtime);return synchronized(runtime.lock){alive();audio}?.activate() ?: true }
    public suspend fun play(){activate();command {
        if(synchronized(runtime.lock){alive();mutableState.value==MediaVideoPlayerState.Ended}){
            synchronized(runtime.lock){alive();playing.value=true};replace(0)
        } else {
            audio?.setPaused(false,replayEnded=false)
            synchronized(runtime.lock){alive();clock.play();playing.value=true;mutableState.value=MediaVideoPlayerState.Playing}
        }
    }}
    public suspend fun pause(){command {
        audio?.pause();refreshClock()
        synchronized(runtime.lock){alive();clock.pause();playing.value=false;if(mutableState.value!=MediaVideoPlayerState.Ended)mutableState.value=MediaVideoPlayerState.Paused}
    }}
    public suspend fun seek(timestampNanos: Long){require(timestampNanos>=0);command{replace(timestampNanos)}}
    public suspend fun positionNanos(): Long { rejectMediaReentry(runtime);refreshClock();return synchronized(runtime.lock){alive();clock.position()} }
    private suspend fun refreshClock(){
        val selected=synchronized(runtime.lock){alive();epoch}
        val sound=synchronized(runtime.lock){audio}
        if(sound!=null && selected!=null){
            val position=sound.position()
            synchronized(runtime.lock){alive();if(epoch===selected)clock.audio(position.timestampNanos,position.complete)}
        }
    }
    private suspend fun replace(target: Long,seekAudio: Boolean=true){
        val old=synchronized(runtime.lock){alive();mutableState.value=MediaVideoPlayerState.Seeking(target,playing.value);epoch.also{epoch=null}}
        old?.closeAndJoin();audio?.pause()
        var decoder: MediaVideoDecoder?=null
        try {
            decoder=runtime.openVideo(input,options.video,closeSource=false)
            val selected=decoder.info
            synchronized(runtime.lock){alive();metadata?.let{if(it.width!=selected.width || it.height!=selected.height || it.trackId!=selected.trackId || it.codec!=selected.codec)throw MediaException(MediaFailure.FormatChanged,"Stable video source changed")}}
            decoder.seek(target)
            audio?.takeIf{seekAudio}?.let{sound ->
                val rate=sound.info.format.sampleRate
                val whole=target/1_000_000_000
                if(whole>Long.MAX_VALUE/rate)throw MediaException(MediaFailure.Limit,"Audio seek overflow")
                val fraction=target%1_000_000_000*rate/1_000_000_000
                val first=whole*rate
                if(fraction>Long.MAX_VALUE-first)throw MediaException(MediaFailure.Limit,"Audio seek overflow")
                sound.seek(first+fraction)
            }
            val created=synchronized(runtime.lock){
                alive();if(generation==Long.MAX_VALUE)throw MediaException(MediaFailure.Limit,"Video epoch exhausted")
                metadata=selected;generation++;mutableFrame.value=null;clock.reset(target,playing.value,audio!=null)
                Epoch(checkNotNull(decoder),generation).also{epoch=it;mutableState.value=if(playing.value)MediaVideoPlayerState.Playing else MediaVideoPlayerState.Paused}
            }
            decoder=null;audio?.setPaused(!playing.value,replayEnded=false);created.start()
        }finally{withContext(NonCancellable){decoder?.closeAndJoin()}}
    }
    private suspend fun <T> command(block: suspend () -> T): T {
        rejectMediaReentry(runtime);val parent=currentCoroutineContext()[MediaCall]
        val task=synchronized(runtime.lock){alive();if(tasks.size>=16)throw MediaException(MediaFailure.Limit,"Too many video controls")
            scope.async(context=parent ?: EmptyCoroutineContext,start=CoroutineStart.LAZY){controls.withLock{synchronized(runtime.lock){alive()};block()}}.also{tasks+=it}}
        try{task.start();return task.await()}catch(error: Throwable){
            withContext(NonCancellable){task.cancel();task.join();if(error !is CancellationException)synchronized(runtime.lock){if(completion==null && !runtime.isClosing){failure=failure ?: error;mutableState.value=MediaVideoPlayerState.Failed(checkNotNull(failure))}}
                try{closeAndJoin()}catch(close: Throwable){if(close!==error)error.addSuppressed(close)}}
            if(error is CancellationException){currentCoroutineContext().ensureActive();throw mediaClosed()};throw error
        }finally{synchronized(runtime.lock){tasks.removeAll{it===task}}}
    }
    private fun fail(error: Throwable,selected: Epoch?=null){
        val terminal=synchronized(runtime.lock){
            if((selected==null || epoch===selected) && completion==null && !runtime.isClosing && failure==null){
                failure=error;mutableState.value=MediaVideoPlayerState.Failed(error);true
            }else false
        }
        if(terminal)runtime.scope.launch{runCatching{this@MediaVideoPlayer.closeAndJoin()}}
    }
    private inner class Epoch(val decoder: MediaVideoDecoder,val id: Long): AsyncCloseable {
        private val disposal=Mutex()
        private var disposed=false
        private var closeFailure: Throwable?=null
        private val work=scope.launch(start=CoroutineStart.LAZY){
            var error: Throwable?=null
            try {
                val pixels=ByteArray(decoder.info.frameBytes);var preview=true;var lastEnd=0L
                while(true){
                    if(!preview)playing.first{it}
                    val read=decoder.read(pixels)
                    // A final result may contain both a valid frame and EOF.
                    if(read.bytes>0){
                        val timestamp=read.timestampNanos.coerceAtLeast(0)
                        lastEnd=if(read.durationNanos>Long.MAX_VALUE-timestamp)Long.MAX_VALUE else timestamp+read.durationNanos
                        while(true){
                            if(!preview)playing.first{it}
                            refreshClock()
                            // Controls may suspend while touching audio. Serialize the final
                            // timestamp check and publication with the complete control.
                            val published=controls.withLock{synchronized(runtime.lock){
                                alive()
                                if(epoch!==this@Epoch)throw CancellationException("Retired video epoch")
                                if((preview && !playing.value) || (playing.value && clock.position()>=read.timestampNanos)){
                                    mutableFrame.value=MediaVideoFrame(id,decoder.info,read.timestampNanos,read.durationNanos,pixels.copyOf());true
                                }else false
                            }}
                            if(published)break
                            delay(10)
                        }
                        preview=false
                    }
                    if(read.end){
                        // Dispose before Ended so a close failure is terminal, and cache the
                        // result for an overlapping seek/close to await exactly once.
                        dispose()
                        while(true){
                            playing.first{it};refreshClock()
                            val ended=controls.withLock{synchronized(runtime.lock){
                                alive()
                                if(epoch!==this@Epoch)throw CancellationException("Retired video epoch")
                                if(playing.value && clock.position()>=lastEnd && (audio==null || audio!!.state.value==MediaPlayerState.Ended)){
                                    clock.pause();playing.value=false;mutableState.value=MediaVideoPlayerState.Ended;true
                                }else false
                            }}
                            if(ended)break
                            delay(10)
                        }
                        break
                    }
                }
            }catch(cancel: CancellationException){throw cancel}catch(cause: Throwable){error=cause}
            finally{withContext(NonCancellable){
                try{dispose()}catch(close: Throwable){if(error==null)error=close else if(error!==close)error!!.addSuppressed(close)}
                error?.let{fail(it,this@Epoch)}
            }}
        }
        fun start(){work.start()}
        private suspend fun dispose(): Unit=withContext(NonCancellable){disposal.withLock{
            if(!disposed){
                disposed=true
                try{decoder.closeAndJoin()}catch(error: Throwable){closeFailure=error}
            }
            closeFailure?.let{throw it}
        }}
        override suspend fun closeAndJoin(): Unit=withContext(NonCancellable){work.cancelAndJoin();dispose()}
    }
    override suspend fun closeAndJoin(){
        rejectMediaReentry(runtime)
        withContext(NonCancellable){
            var first=false
            val done=synchronized(runtime.lock){completion ?: CompletableDeferred<Unit>().also{completion=it;first=true}}
            if(first){
                var error: Throwable?=null
                suspend fun release(block: suspend () -> Unit){try{block()}catch(next: Throwable){if(error==null)error=next else if(error!==next)error!!.addSuppressed(next)}}
                scope.cancel();release{scope.coroutineContext[Job]?.join()}
                release{synchronized(runtime.lock){epoch.also{epoch=null}}?.closeAndJoin()}
                release{audio?.closeAndJoin()};release{input.release()};release{owner.close()}
                synchronized(runtime.lock){
                    audio=null;mutableFrame.value=null;tasks.clear();clock.pause();playing.value=false;lease.release();runtime.retire(this@MediaVideoPlayer)
                    if(error!=null && failure==null)failure=error
                    mutableState.value=failure?.let{MediaVideoPlayerState.Failed(it)} ?: MediaVideoPlayerState.Closed
                }
                error?.let{done.completeExceptionally(it)} ?: done.complete(Unit)
            }
            done.await()
        }
    }
}
