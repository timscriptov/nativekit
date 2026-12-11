package com.mcal.webrtc

import com.mcal.capture.VideoFrame
import com.mcal.capture.CaptureOwner
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal fun rtcObject(block: JsonObjectBuilder.()->Unit): JsonObject = buildJsonObject(block)
internal fun rtcError(kind: String, message: String): WebRtcException = WebRtcException(WebRtcFailure.entries.firstOrNull{it.name==kind}?:WebRtcFailure.Backend,message.take(4096))
internal fun rtcClosed(): WebRtcException = rtcError("Closed","WebRTC owner is closed")
internal fun requireReceiveMode(capabilities: WebRtcCapabilities,mode: WebRtcReceiveMode) {
    if(mode !in capabilities.receiveModes)throw rtcError("Unavailable","Requested WebRTC receive mode is unavailable")
}
internal fun rtcReply(json: String): JsonElement {
    if(json.length>1024*1024)throw rtcError("Limit","WebRTC reply exceeds its bound")
    val value=Json.parseToJsonElement(json).jsonObject
    if(value["ok"]?.jsonPrimitive?.boolean!=true)throw rtcError(value["kind"]?.jsonPrimitive?.content?:"Backend",value["message"]?.jsonPrimitive?.content?:"WebRTC operation failed")
    return value["value"]?:JsonNull
}
internal fun WebRtcRuntimeOptions.json(): String = rtcObject {
    put("maximumPeers",maximumPeers);put("maximumTracksPerPeer",maximumTracksPerPeer);put("eventCapacity",eventCapacity)
    put("maximumEncodedFrameBytes",maximumEncodedFrameBytes);put("maximumBufferBytes",maximumBufferBytes)
}.toString()
private fun WebRtcConfiguration.json(): JsonObject = rtcObject {
    put("relayOnly",relayOnly);put("receiveMode",receiveMode.name.lowercase());putJsonArray("iceServers") {for(server in iceServers)add(rtcObject {
        putJsonArray("urls"){for(url in server.urls)add(url)};put("username",server.username);put("credential",server.credential)
    })}
}
private fun WebRtcDescription.json(): JsonObject = rtcObject {put("type",type.name.lowercase());put("sdp",sdp)}
private fun decodeDescription(value: JsonElement): WebRtcDescription? = if(value is JsonNull)null else value.jsonObject.let {
    WebRtcDescription(WebRtcDescriptionType.entries.first{kind->kind.name.equals(it.getValue("type").jsonPrimitive.content,true)},it.getValue("sdp").jsonPrimitive.content)
}
private fun candidate(value: JsonElement): WebRtcIceCandidate? = if(value is JsonNull)null else value.jsonObject.let {
    WebRtcIceCandidate(it.getValue("candidate").jsonPrimitive.content,it["sdpMid"]?.jsonPrimitive?.contentOrNull,it["sdpMLineIndex"]?.jsonPrimitive?.intOrNull,it["usernameFragment"]?.jsonPrimitive?.contentOrNull)
}
private fun WebRtcIceCandidate.json(): JsonObject = rtcObject {
    put("candidate",candidate);put("sdpMid",sdpMid?.let(::JsonPrimitive)?:JsonNull);put("sdpMLineIndex",sdpMLineIndex?.let(::JsonPrimitive)?:JsonNull);put("usernameFragment",usernameFragment?.let(::JsonPrimitive)?:JsonNull)
}
private fun track(value: JsonElement): WebRtcTrack = value.jsonObject.let {
    WebRtcTrack(it.getValue("id").jsonPrimitive.content,if(it.getValue("kind").jsonPrimitive.content=="audio")WebRtcTrackKind.Audio else WebRtcTrackKind.Video,it.getValue("local").jsonPrimitive.boolean,it["label"]?.jsonPrimitive?.content?:"")
}
private fun JsonObject.peerState(previous: WebRtcState=WebRtcState()): WebRtcState = WebRtcState(
    this["connection"]?.jsonPrimitive?.content?:previous.connection,this["ice"]?.jsonPrimitive?.content?:previous.ice,
    this["gathering"]?.jsonPrimitive?.content?:previous.gathering,this["signaling"]?.jsonPrimitive?.content?:previous.signaling,previous.failure)

internal suspend fun openOwnedWebRtc(parent: CoroutineScope,options: WebRtcRuntimeOptions,captureOwner: CaptureOwner?): WebRtcRuntime {
    requireNotNull(parent.coroutineContext[Job]){"WebRTC needs an owning Job"};check(parent.isActive){"WebRTC owner is inactive"}
    val driver=platformWebRtc(options)
    try {currentCoroutineContext().ensureActive();check(parent.isActive){"WebRTC owner is inactive"};return OwnedWebRtc(parent,options,driver,captureOwner?:currentCoroutineContext()[CaptureOwner]?:parent.coroutineContext[CaptureOwner])}
    catch(e: Throwable){withContext(NonCancellable){driver.closeAndJoin()};throw e}
}
private class OwnedWebRtc(parent: CoroutineScope,private val options: WebRtcRuntimeOptions,private val driver: WebRtcDriver,private val captureOwner: CaptureOwner?): WebRtcRuntime {
    private val job=SupervisorJob(parent.coroutineContext[Job]);private val scope=CoroutineScope(parent.coroutineContext.minusKey(Job)+job)
    private val gate=Mutex();private val peers=mutableSetOf<OwnedPeer>();private val closing=atomic<CompletableDeferred<Unit>?>(null)
    override val capabilities: WebRtcCapabilities get()=driver.capabilities.copy(deviceCapture=true)
    @OptIn(DelicateCoroutinesApi::class,ExperimentalCoroutinesApi::class)
    private val watcher=scope.launch(start=CoroutineStart.ATOMIC) {try{awaitCancellation()}finally{withContext(NonCancellable){closeAndJoin()}}}
    private fun checkOpen(){if(closing.value!=null||!job.isActive)throw rtcClosed()}
    override suspend fun devices(): List<WebRtcDevice> {
        checkOpen();if(!driver.capabilities.deviceCapture)return sdkRtcDevices(captureOwner)
        val value=rtcReply(driver.request(rtcObject{put("op","devices")}.toString())).jsonArray
        if(value.size>256)throw rtcError("Limit","Device catalog exceeds its bound")
        return value.map {it.jsonObject.let {d->WebRtcDevice(d.getValue("id").jsonPrimitive.content,d.getValue("label").jsonPrimitive.content,d.getValue("kind").jsonPrimitive.content,d.getValue("group").jsonPrimitive.content)}}
    }
    override suspend fun createPeer(configuration: WebRtcConfiguration): WebRtcPeer = gate.withLock {
        checkOpen();if(peers.size>=options.maximumPeers)throw rtcError("Limit","Peer connection limit exceeded")
        requireReceiveMode(driver.capabilities,configuration.receiveMode)
        var id=0
        try {
            val response=withTimeout(options.operationTimeoutMillis){rtcReply(driver.request(rtcObject{put("op","peer");put("configuration",configuration.json())}.toString())).jsonObject}
            id=response.getValue("id").jsonPrimitive.int;check(id>0);currentCoroutineContext().ensureActive();checkOpen()
            OwnedPeer(scope,options,driver,id,response.peerState(),captureOwner){peer->gate.withLock{peers.remove(peer)}}.also{peers.add(it)}
        }catch(e: Throwable){if(id>0)withContext(NonCancellable){driver.closePeer(id)};throw e}
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        val done=CompletableDeferred<Unit>();if(!closing.compareAndSet(null,done)){checkNotNull(closing.value).await();return@withContext}
        var failure: Throwable?=null
        try {
            val owned=gate.withLock{peers.toList().also{peers.clear()}}
            for(peer in owned)try{peer.closeAndJoin()}catch(e: Throwable){if(failure==null)failure=e else failure!!.addSuppressed(e)}
            try{driver.closeAndJoin()}catch(e: Throwable){if(failure==null)failure=e else failure!!.addSuppressed(e)}
        }finally{job.cancel();if(failure==null)done.complete(Unit)else done.completeExceptionally(failure!!)}
        done.await()
    }
}
private class OwnedPeer(parent: CoroutineScope,private val options: WebRtcRuntimeOptions,private val driver: WebRtcDriver,private val id: Int,initial: WebRtcState,private val captureOwner: CaptureOwner?,private val retired: suspend (OwnedPeer)->Unit): WebRtcPeer {
    private val job=SupervisorJob(parent.coroutineContext[Job]);private val scope=CoroutineScope(parent.coroutineContext.minusKey(Job)+job)
    private val gate=Mutex();private val closing=atomic<CompletableDeferred<Unit>?>(null)
    private val mutableState=MutableStateFlow(initial);override val state: StateFlow<WebRtcState> = mutableState.asStateFlow()
    private val channel=Channel<WebRtcEvent>(options.eventCapacity);override val events: Flow<WebRtcEvent> = channel.receiveAsFlow()
    private val deviceGate=Mutex();private val devices=mutableMapOf<String,SdkRtcDevice>();private val openingDevices=mutableSetOf<Deferred<WebRtcTrack>>()
    private var frameSerial=0L
    private val pump=scope.launch {
        try {
            while(isActive){val json=driver.poll(id);if(json.length>1024*1024)throw rtcError("Limit","Event exceeds its bound")
                val value=Json.parseToJsonElement(json)
                if(value is JsonNull){delay(10);continue}
                val e=value.jsonObject;val event=when(e.getValue("type").jsonPrimitive.content){
                    "state"->{mutableState.value=e.peerState(state.value);null}
                    "ice"->WebRtcEvent.Ice(candidate(e["candidate"]?:JsonNull))
                    "negotiationNeeded"->WebRtcEvent.NegotiationNeeded
                    "track"->WebRtcEvent.Track(track(rtcObject {put("id",e.getValue("track"));put("kind",e.getValue("kind"));put("local",e.getValue("local"));put("label",e["label"]?:JsonPrimitive(""))}))
                    "trackEnded"->WebRtcEvent.TrackEnded(e.getValue("track").jsonPrimitive.content)
                    "error"->throw rtcError(e.getValue("kind").jsonPrimitive.content,e.getValue("message").jsonPrimitive.content)
                    "closed"->throw rtcClosed()
                    else->null
                }
                if(event!=null&&!channel.trySend(event).isSuccess)throw rtcError("Limit","Signaling consumer did not drain its bounded event queue")
            }
        }catch(e: CancellationException){throw e}catch(e: Throwable){
            val error=(e as? WebRtcException)?:rtcError("Backend",e.message?:"WebRTC event pump failed")
            mutableState.value=state.value.copy(connection="failed",failure=error);channel.trySend(WebRtcEvent.Failed(error));scope.launch{closeAndJoin()}
        }
    }
    private fun checkOpen(){if(closing.value!=null||!job.isActive)throw rtcClosed()}
    private suspend fun <T> operation(terminalOnCancellation: Boolean=false,block: suspend ()->T): T {
        checkOpen();val pending=scope.async {gate.withLock{checkOpen();withTimeout(options.operationTimeoutMillis){block()}}}
        try{return pending.await()}catch(e: CancellationException){if(terminalOnCancellation&&closing.value==null)withContext(NonCancellable){closeAndJoin()};throw e}finally{withContext(NonCancellable){pending.cancelAndJoin()}}
    }
    private suspend fun request(op: String,block: JsonObjectBuilder.()->Unit={}): JsonElement = operation(terminalOnCancellation=true) {rtcReply(driver.request(rtcObject{put("op",op);put("peer",id);block()}.toString()))}
    override suspend fun createOffer(iceRestart: Boolean): WebRtcDescription = checkNotNull(decodeDescription(request("offer"){put("iceRestart",iceRestart)}))
    override suspend fun createAnswer(): WebRtcDescription = checkNotNull(decodeDescription(request("answer")))
    override suspend fun setLocalDescription(description: WebRtcDescription): WebRtcDescription? = decodeDescription(request("localDescription"){put("description",description.json())})
    override suspend fun setRemoteDescription(description: WebRtcDescription){request("remoteDescription"){put("description",description.json())}}
    override suspend fun addIceCandidate(candidate: WebRtcIceCandidate?){request("ice"){put("candidate",candidate?.json()?:JsonNull)}}
    override suspend fun restartIce(){request("restartIce")}
    override suspend fun statistics(): String = request("stats").toString()
    override suspend fun addDeviceTrack(kind: WebRtcTrackKind,deviceId: String?,rearCamera: Boolean,video: WebRtcVideoOptions): WebRtcTrack {
        require(deviceId==null||deviceId.length in 1..4096)
        if(driver.capabilities.deviceCapture)return track(request("addDevice") {
            put("kind",kind.name.lowercase());deviceId?.let{put("deviceId",it)};put("rearCamera",rearCamera);put("width",video.width);put("height",video.height);put("frameRate",video.frameRate)
        })
        return openDeviceOwned { sdkDeviceTrack(kind,deviceId,rearCamera,video) }
    }
    private suspend fun openDeviceOwned(block: suspend ()->WebRtcTrack): WebRtcTrack {
        checkOpen();val pending=scope.async(start=CoroutineStart.LAZY){block()}
        try{deviceGate.withLock{checkOpen();openingDevices.add(pending)};pending.start();return pending.await()}
        finally{withContext(NonCancellable){pending.cancelAndJoin();deviceGate.withLock{openingDevices.remove(pending)}}}
    }
    private suspend fun sdkDeviceTrack(kind: WebRtcTrackKind,deviceId: String?,rearCamera: Boolean,video: WebRtcVideoOptions): WebRtcTrack {
        checkOpen();val sender=if(kind==WebRtcTrackKind.Audio)addAudioTrack()else addVideoTrack(video)
        var device: SdkRtcDevice?=null
        try {
            device=if(kind==WebRtcTrackKind.Audio)openSdkMicrophone(scope,this,sender,deviceId,::deviceFailure)else openSdkCamera(scope,this,sender,captureOwner,when(deviceId){null->rearCamera;"rear","environment"->true;"front","user"->false;else->throw rtcError("Configuration","SDK camera device must be front or rear")},video,::deviceFailure)
            currentCoroutineContext().ensureActive();val ownedDevice=checkNotNull(device);deviceGate.withLock{checkOpen();devices[sender.id]=ownedDevice};return sender
        }catch(e: Throwable){withContext(NonCancellable){try{device?.closeAndJoin()}finally{try{removeTrack(sender.id)}catch(_: Throwable){}}};throw e}
    }
    private fun deviceFailure(error: Throwable){val failure=(error as? WebRtcException)?:rtcError("Device",error.message?:"SDK device failed");mutableState.value=state.value.copy(failure=failure);if(!channel.trySend(WebRtcEvent.Failed(failure)).isSuccess)scope.launch{closeAndJoin()}}
    override suspend fun addAudioTrack(): WebRtcTrack = track(request("addAudio"))
    override suspend fun addVideoTrack(options: WebRtcVideoOptions): WebRtcTrack = track(request("addVideo"){put("width",options.width);put("height",options.height);put("frameRate",options.frameRate)})
    override suspend fun addEncodedTrack(codec: WebRtcCodec): WebRtcTrack = track(request("addEncoded"){put("codec",codec.mimeType);put("clockRate",codec.clockRate)})
    override suspend fun removeTrack(trackId: String){val device=deviceGate.withLock{devices.remove(trackId)};device?.closeAndJoin();request("removeTrack"){put("track",checkedTrack(trackId))}}
    override suspend fun setTrackEnabled(trackId: String,enabled: Boolean){request("enabled"){put("track",checkedTrack(trackId));put("enabled",enabled)}}
    override suspend fun selectDevice(trackId: String,deviceId: String){require(deviceId.length in 1..4096);val device=deviceGate.withLock{devices[trackId]};if(device!=null){device.select(deviceId);return};request("replaceDevice"){put("track",checkedTrack(trackId));put("deviceId",deviceId)}}
    override suspend fun activate(): Boolean = request("activate").jsonPrimitive.boolean
    override suspend fun writeAudio(trackId: String,samples: FloatArray,channels: Int): Boolean {
        require(channels in 1..2&&samples.isNotEmpty()&&samples.size%channels==0&&samples.size<=4800*channels&&samples.all{it.isFinite()})
        return operation{driver.writeAudio(id,checkedTrack(trackId),samples,channels)}
    }
    override suspend fun readAudio(trackId: String): WebRtcAudioBlock? = operation{driver.readAudio(id,checkedTrack(trackId))}
    override suspend fun writeVideo(trackId: String,frame: VideoFrame) {
        require(frame.width in 1..1920&&frame.height in 1..1920&&frame.rgba.size.toLong()==frame.width.toLong()*frame.height*4)
        operation{driver.writeVideo(id,checkedTrack(trackId),frame.copy(resource=null))}
    }
    override suspend fun readVideo(trackId: String): VideoFrame? = operation{driver.readVideo(id,checkedTrack(trackId))?.copy(serial=++frameSerial)}
    override suspend fun writeEncoded(trackId: String,bytes: ByteArray,durationNanos: Long) {
        require(bytes.isNotEmpty()&&bytes.size<=options.maximumEncodedFrameBytes&&durationNanos in 1..1_000_000_000L)
        operation{driver.writeEncoded(id,checkedTrack(trackId),bytes,durationNanos)}
    }
    override suspend fun readRtp(trackId: String): WebRtcRtpPacket? = operation{driver.readRtp(id,checkedTrack(trackId))}
    override suspend fun closeAndJoin() {
        val initiating=currentCoroutineContext()[Job]
        withContext(NonCancellable) {
            val done=CompletableDeferred<Unit>();if(!closing.compareAndSet(null,done)){checkNotNull(closing.value).await();return@withContext}
            var failure: Throwable?=null
            fun failed(error: Throwable){if(failure==null)failure=error else failure!!.addSuppressed(error)}
            val opening=deviceGate.withLock{openingDevices.toList()};for(pending in opening)if(pending!==initiating)pending.cancel();for(pending in opening)if(pending!==initiating)pending.join()
            val owned=deviceGate.withLock{devices.values.toList().also{devices.clear()}}
            for(device in owned)try{device.closeAndJoin()}catch(e: Throwable){failed(e)}
            try{driver.closePeer(id)}catch(e: Throwable){failed(e)}
            pump.cancelAndJoin();job.cancel();channel.close();mutableState.value=state.value.copy(connection="closed",ice="closed",signaling="closed")
            try{retired(this@OwnedPeer)}catch(e: Throwable){failed(e)}
            if(failure==null)done.complete(Unit)else done.completeExceptionally(failure!!);done.await()
        }
    }
}
private fun checkedTrack(value: String): String {require(value.length in 1..256 && '\u0000' !in value);return value}
