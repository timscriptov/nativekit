#!/usr/bin/env python3
# Linux x64 NativeKit <-> real Chrome local conformance harness. Source-only authoring lane.
import argparse
import collections
import ctypes as C
import hashlib
import http.server
import json
import math
import os
import pathlib
import platform
import re
import secrets
import selectors
import signal
import statistics
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent
ENTRY = "nativekit/webrtc/nativekit-webrtc.mjs"
MAX_JSON = 1024 * 1024
RATE, WIDTH, HEIGHT, WINDOW = 48000, 64, 48, 24000
OPTIONS = dict(maximumPeers=1, maximumTracksPerPeer=4, eventCapacity=256,
               maximumEncodedFrameBytes=4*1024*1024, maximumBufferBytes=32*1024*1024)
TONES = {"native": (440, 554), "browser": (660, 880)}
COLORS = {"native": (((220,20,20),(20,20,220)),((20,220,20),(220,20,20))),
          "browser": (((20,220,20),(220,220,20)),((20,20,220),(20,220,220)))}
KINDS = {"Closed", "Configuration", "Backend", "Limit", "Unavailable", "PermissionDenied", "Device", "ActivationRequired"}
_PINNED = []

class GateError(Exception):
    pass

def require(value, code):
    if not value:
        raise GateError(code)

def safe_error(error):
    return str(error) if isinstance(error, GateError) else "Internal" + type(error).__name__

def encoded(value):
    return json.dumps(value, separators=(",", ":"), allow_nan=False).encode()

def file_sha(path):
    result = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(65536), b""):
            result.update(block)
    return result.hexdigest()

def pinned(path, expected, code):
    require(pathlib.Path(path).is_absolute(),"InputPathMustBeAbsolute")
    result = pathlib.Path(path).resolve(strict=True)
    require(result.is_file() and re.fullmatch(r"[0-9a-fA-F]{64}", expected), code)
    require(file_sha(result) == expected.lower(), code)
    return result

def pattern(side, phase):
    return bytes(channel for _y in range(HEIGHT) for x in range(WIDTH)
                 for channel in (*COLORS[side][phase][0 if x < 32 else 1], 255))

def pixels(data, side, phase):
    require(len(data) == WIDTH*HEIGHT*4, "DecodedDimensions")
    for half, x in enumerate((16,48)):
        sums = [0,0,0,0]
        for y in range(20,28):
            for px in range(x-4,x+4):
                for channel in range(4):
                    sums[channel] += data[(y*WIDTH+px)*4+channel]
        if sums[3]/64 < 200 or any(abs(sums[c]/64-COLORS[side][phase][half][c]) > 40 for c in range(3)):
            return False
    return True

class AudioWindow:
    def __init__(self):
        self.samples = collections.deque(maxlen=WINDOW)
        self.total = self.blocks = 0
        self.timestamp = -1
    def add(self, samples, channels, rate, stamp, dropped):
        require(channels in (1,2) and rate == RATE and samples and len(samples)%channels == 0, "DecodedPcmLayout")
        require(stamp >= self.timestamp and dropped >= 0, "PcmClock")
        self.timestamp = stamp
        require(all(math.isfinite(v) and abs(v) <= 1.001 for v in samples), "DecodedPcmValue")
        self.samples.extend(sum(samples[i:i+channels])/channels for i in range(0,len(samples),channels))
        self.total += len(samples)//channels
        self.blocks += 1
    def measure(self, expected):
        if len(self.samples) < WINDOW:
            return None
        data = list(self.samples)[WINDOW//5:WINDOW*4//5]
        rms = math.sqrt(sum(v*v for v in data)/len(data))
        if rms < .02:
            return None
        threshold = max(.01,rms*.1)
        crossings, armed = [], False
        for i in range(1,len(data)):
            if data[i] <= -threshold:
                armed = True
            if armed and data[i-1] < 0 <= data[i]:
                crossings.append(i-1-data[i-1]/(data[i]-data[i-1]))
                armed = False
        if len(crossings) < 50:
            return None
        periods = [b-a for a,b in zip(crossings,crossings[1:])]
        middle = statistics.median(periods)
        if sum(abs(v-middle) <= middle*.05 for v in periods) < len(periods)*.95 or statistics.median(abs(v-middle) for v in periods)/middle > .02:
            return None
        frequency = RATE/middle
        if abs(frequency-expected) > 3:
            return None
        return dict(frequencyHz=frequency,rms=rms,samples=self.total,pcmBlocks=self.blocks)

class NativeApi:
    # All symbols, even optional media paths unused here, are checked against the exact Root.
    def __init__(self, path):
        require(sys.platform.startswith("linux") and platform.machine().lower() in ("x86_64","amd64")
                and C.sizeof(C.c_void_p) == C.sizeof(C.c_size_t) == 8 and sys.byteorder == "little", "LinuxX64Required")
        self.library = C.CDLL(str(path), mode=os.RTLD_NOW | os.RTLD_LOCAL)
        _PINNED.append(self.library)
        u8, size, u64, i64, i32 = C.POINTER(C.c_uint8), C.c_size_t, C.c_uint64, C.c_int64, C.c_int32
        signature = {
            "abi_version": (C.c_uint32, []), "open": (u64,[u8,size]),
            "request": (u64,[u64,u8,size]), "job_poll": (i64,[u64,u8,size]),
            "job_cancel": (None,[u64]), "job_release": (i32,[u64]),
            "event": (i64,[u64,u64,u8,size]), "peer_close": (u64,[u64,u64]), "close": (u64,[u64]),
            "write_encoded": (u64,[u64,u64,u8,size,u8,size,u64]),
            "read_rtp": (i64,[u64,u64,u8,size,u8,size]),
            "write_audio": (u64,[u64,u64,u8,size,C.POINTER(C.c_float),size,size]),
            "write_video": (u64,[u64,u64,u8,size,u8,size,size,size]),
            "read_audio": (i64,[u64,u64,u8,size,u8,size]), "read_video": (i64,[u64,u64,u8,size,u8,size])}
        try:
            lookup = self.library.nk_runtime_lookup
        except AttributeError:
            raise GateError("MissingRuntimeLookup") from None
        lookup.restype, lookup.argtypes = C.c_void_p, [u8,size]
        class DlInfo(C.Structure):
            _fields_ = [("file",C.c_char_p),("base",C.c_void_p),("symbol",C.c_char_p),("address",C.c_void_p)]
        dladdr = C.CDLL(None).dladdr
        dladdr.restype, dladdr.argtypes = C.c_int,[C.c_void_p,C.POINTER(DlInfo)]
        self.functions = {}
        for short,(result,args) in signature.items():
            name = ("nk_webrtc_"+short).encode()
            pointer = lookup(self.buffer(name),len(name))
            require(pointer, "MissingNativeSymbol")
            info = DlInfo()
            require(dladdr(pointer,C.byref(info)) and info.file and pathlib.Path(os.fsdecode(info.file)).resolve() == path, "NativeSymbolOwnerMismatch")
            try:
                direct = C.cast(getattr(self.library,name.decode()),C.c_void_p).value
            except AttributeError:
                direct = pointer
            require(direct == pointer, "NativeLookupAddressMismatch")
            self.functions[short] = C.CFUNCTYPE(result,*args)(pointer)
        require(self.functions["abi_version"]() == 1, "NativeAbiMismatch")
    @staticmethod
    def buffer(data):
        return (C.c_uint8*len(data)).from_buffer_copy(data)
    def job(self, handle):
        require(handle, "NativeJobRejected")
        deadline = time.monotonic()+10
        try:
            while True:
                count = self.functions["job_poll"](handle,None,0)
                if count == -1:
                    require(time.monotonic()<deadline,"NativeJobDeadline")
                    time.sleep(.002)
                    continue
                require(1 <= count <= MAX_JSON, "NativeJobLayout")
                output = (C.c_uint8*count)()
                require(self.functions["job_poll"](handle,output,count) == count,"NativeJobChanged")
                reply = json.loads(bytes(output))
                if reply.get("ok") is not True:
                    kind = reply.get("kind")
                    raise GateError("Native"+(kind if kind in KINDS else "Backend"))
                return reply.get("value")
        finally:
            self.functions["job_cancel"](handle)
            deadline = time.monotonic()+5
            while self.functions["job_release"](handle) == 0:
                require(time.monotonic()<deadline,"NativeJobJoinDeadline")
                time.sleep(.002)
    def request(self, runtime, request):
        data = encoded(request)
        require(len(data) <= MAX_JSON,"RequestBound")
        return self.job(self.functions["request"](runtime,self.buffer(data),len(data)))
    def event(self, runtime, peer):
        count = self.functions["event"](runtime,peer,None,0)
        if count == 0:
            return None
        require(1 <= count <= MAX_JSON,"NativeEventLayout")
        # State coalescing can grow the head between peek and copy. A fixed MAX_JSON
        # buffer handles every valid event; reads are consumed only on sufficient capacity.
        output = (C.c_uint8*MAX_JSON)()
        copied = self.functions["event"](runtime,peer,output,MAX_JSON)
        require(1 <= copied <= MAX_JSON,"NativeEventChanged")
        return json.loads(bytes(output[:copied]))
    def audio(self, runtime, peer, track, cursor, phase):
        name = track.encode()
        samples = (C.c_float*960)(*(.25*math.sin(2*math.pi*TONES["native"][phase]*(cursor+i)/RATE) for i in range(960)))
        job = self.functions["write_audio"](runtime,peer,self.buffer(name),len(name),samples,960,1)
        C.memset(samples,0,C.sizeof(samples))
        require(self.job(job) is True,"NativePcmNotAccepted")
    def video(self, runtime, peer, track, phase):
        name, data = track.encode(), self.buffer(pattern("native",phase))
        job = self.functions["write_video"](runtime,peer,self.buffer(name),len(name),data,len(data),WIDTH,HEIGHT)
        C.memset(data,0,len(data))
        self.job(job)
    def read_audio(self, runtime, peer, track):
        name, output = track.encode(), (C.c_uint8*(32+5760*2*4))()
        count = self.functions["read_audio"](runtime,peer,self.buffer(name),len(name),output,len(output))
        if count == 0:
            return None
        require(32 <= count <= len(output),"NativePcmLayout")
        data = bytes(output[:count])
        channels,rate,stamp,dropped,samples,reserved = struct.unpack_from("<IIQQII",data)
        require(reserved == 0 and samples > 0 and count == 32+samples*4,"NativePcmLayout")
        return struct.unpack_from("<"+"f"*samples,data,32),channels,rate,stamp,dropped
    def read_video(self, runtime, peer, track):
        name, output = track.encode(), (C.c_uint8*(16+WIDTH*HEIGHT*4))()
        count = self.functions["read_video"](runtime,peer,self.buffer(name),len(name),output,len(output))
        if count == 0:
            return None
        require(count == len(output),"DecodedDimensions")
        width,height,stamp = struct.unpack_from("<IIQ",output)
        require((width,height) == (WIDTH,HEIGHT),"DecodedDimensions")
        return bytes(output[16:]),stamp

SAFE_STATES = {"new","connecting","connected","completed","complete","checking","disconnected","failed","closed","stable","have-local-offer","have-remote-offer","gathering"}
def state_only(value):
    return {key:value.get(key) if value.get(key) in SAFE_STATES else "unknown" for key in ("connection","ice","gathering","signaling")}

def mime_types(value):
    result, pending = set(),[value]
    for _ in range(4096):
        if not pending:
            break
        item = pending.pop()
        if isinstance(item,dict):
            for key,body in item.items():
                if key in ("mimeType","mime_type") and isinstance(body,str) and re.fullmatch(r"(?:audio|video)/[A-Za-z0-9._-]{1,48}",body,re.IGNORECASE):
                    result.add(body)
                elif isinstance(body,(dict,list)):
                    pending.append(body)
        elif isinstance(item,list):
            pending.extend(item[:1024])
    return sorted(result)

class NativeSession:
    def __init__(self, api):
        self.api, self.lock, self.stop = api,threading.RLock(),threading.Event()
        self.runtime = self.peer = 0
        self.thread = None
        self.closed = self.producing = False
        self.failure = None
        self.phase = self.cursor = self.accepted = self.sent_video = self.received_video = self.ice = 0
        self.remote_audio = self.remote_video = None
        self.events = collections.deque()
        self.event_bytes = 0
        self.window, self.rgba, self.frame_stamp = AudioWindow(),False,-1
        self.started_phases, self.phases = [0],[]
        self.paused_counts = None
        options = encoded(OPTIONS)
        self.runtime = api.functions["open"](api.buffer(options),len(options))
        require(self.runtime,"NativeOpenRejected")
        try:
            self.peer = api.request(self.runtime,dict(op="peer",configuration=dict(iceServers=[],relayOnly=False)))["id"]
            self.audio_track = api.request(self.runtime,dict(op="addAudio",peer=self.peer))["id"]
            self.video_track = api.request(self.runtime,dict(op="addVideo",peer=self.peer,width=WIDTH,height=HEIGHT,frameRate=25))["id"]
            self.thread = threading.Thread(target=self.worker,name="interop-native-owner",daemon=True)
            self.thread.start()
        except BaseException:
            self.close()
            raise
    def request(self, value):
        require(isinstance(value,dict) and value.get("op") in {"offer","answer","localDescription","remoteDescription","ice","restartIce","state","stats","activate"},"InvalidFixtureOperation")
        with self.lock:
            require(not self.closed,"NativeClosed")
            request = dict(value,peer=self.peer)
            return self.api.request(self.runtime,request)
    def worker(self):
        next_media = time.monotonic()
        try:
            while not self.stop.is_set():
                with self.lock:
                    for _ in range(256):
                        event = self.api.event(self.runtime,self.peer)
                        if event is None:
                            break
                        require(event.get("type") != "error","NativePeer"+(event.get("kind") if event.get("kind") in KINDS else "Backend"))
                        if event.get("type") == "track":
                            if event.get("kind") == "audio": self.remote_audio = event["track"]
                            elif event.get("kind") == "video": self.remote_video = event["track"]
                        if event.get("type") == "ice" and event.get("candidate") is not None: self.ice += 1
                        self.event_bytes += len(encoded(event))
                        require(len(self.events)<256 and self.event_bytes <= MAX_JSON-4096,"FixtureEventOverflow")
                        self.events.append(event)
                    now = time.monotonic()
                    if self.producing and now >= next_media:
                        self.api.audio(self.runtime,self.peer,self.audio_track,self.cursor,self.phase)
                        self.cursor += 960
                        self.accepted += 1
                        if self.accepted % 2 == 1:
                            self.api.video(self.runtime,self.peer,self.video_track,self.phase)
                            self.sent_video += 1
                        next_media = max(next_media+.02,time.monotonic())
                    if self.remote_audio:
                        for _ in range(4):
                            block = self.api.read_audio(self.runtime,self.peer,self.remote_audio)
                            if block is None: break
                            self.window.add(*block)
                    if self.remote_video:
                        frame = self.api.read_video(self.runtime,self.peer,self.remote_video)
                        if frame:
                            data,stamp = frame
                            require(stamp >= self.frame_stamp,"VideoClock")
                            self.frame_stamp = stamp
                            self.received_video += 1
                            self.rgba |= pixels(data,"browser",self.phase)
                self.stop.wait(.005)
        except BaseException as error:
            self.failure = safe_error(error)
    def drain_events(self):
        with self.lock:
            require(not self.failure,self.failure or "NativeWorkerFailed")
            result = list(self.events)
            self.events.clear()
            self.event_bytes = 0
            return result
    def status(self):
        with self.lock:
            require(not self.failure,self.failure or "NativeWorkerFailed")
            measurement = self.window.measure(TONES["browser"][self.phase])
            return dict(state=state_only(self.api.request(self.runtime,dict(op="state",peer=self.peer))),phase=self.phase,
                        acceptedPCM=self.accepted,sentRGBA=self.sent_video,receivedRGBA=self.received_video,ice=self.ice,
                        audio=measurement,rgba=self.rgba,receivedSamples=self.window.total)
    def start(self, phase):
        with self.lock:
            require(phase == 0 and not self.producing and self.paused_counts is None,"InvalidStart")
            self.producing = True
    def set_phase(self, phase):
        with self.lock:
            require(phase == 1 and self.phase == 0 and len(self.phases) == 1,"InvalidPhaseTransition")
            self.phase = phase
            self.started_phases.append(phase)
            self.window, self.rgba, self.received_video = AudioWindow(),False,0
    def pause(self):
        with self.lock:
            self.producing = False # Lock is a barrier: the last owned write job has joined.
            self.paused_counts = [self.accepted,self.sent_video]
            return self.paused_counts
    def close(self):
        if self.closed:
            return
        self.stop.set()
        if self.thread:
            self.thread.join(20)
            require(not self.thread.is_alive(),"NativeProducerJoinDeadline")
        with self.lock:
            if self.runtime:
                runtime, peer = self.runtime,self.peer
                failure = None
                if peer:
                    try:
                        self.api.job(self.api.functions["peer_close"](runtime,peer))
                    except BaseException as error:
                        failure = error
                try:
                    # Even a failed peer close must not abandon the runtime owner.
                    # Runtime close owns and joins any peer left by that failure.
                    self.api.job(self.api.functions["close"](runtime))
                except BaseException as error:
                    if failure is None:
                        failure = error
                    else:
                        failure.add_note("Native runtime close also failed: " + safe_error(error))
                else:
                    self.runtime = 0
                    self.closed = True
                    try:
                        require(self.api.functions["event"](runtime,peer,None,0) == -2,"NativeReadAfterClose")
                        request = encoded(dict(op="peer",configuration=dict(iceServers=[],relayOnly=False)))
                        require(self.api.functions["request"](runtime,self.api.buffer(request),len(request)) == 0,"NativeRequestAfterClose")
                        require(self.api.functions["close"](runtime) == 0,"NativeRepeatedClose")
                    except BaseException as error:
                        if failure is None:
                            failure = error
                        else:
                            failure.add_note("Native close verification also failed: " + safe_error(error))
                if failure is not None:
                    raise failure
            self.closed = True

def finite_number(value):
    return isinstance(value,(int,float)) and not isinstance(value,bool) and math.isfinite(value)

def validate_browser_media(value, phase):
    require(isinstance(value,dict) and set(value) == {"frequencyHz","rms","samples","pcmBlocks","rgba","videoFrames","state"},"BrowserMediaReportLayout")
    require(all(finite_number(value[key]) for key in ("frequencyHz","rms","samples","pcmBlocks","videoFrames")),"BrowserMediaReportNumbers")
    require(abs(value["frequencyHz"]-TONES["native"][phase]) <= 3 and .02 <= value["rms"] <= .5 and WINDOW <= value["samples"] <= RATE*35
            and value["pcmBlocks"] >= 2 and value["rgba"] is True and value["videoFrames"] >= 1,"BrowserMediaOracle")
    require(value["state"] == state_only(value["state"]) and value["state"]["connection"] == "connected" and value["state"]["ice"] in ("connected","completed"),"BrowserConnectionReport")
    return value

class Coordinator:
    def __init__(self, api):
        self.api, self.session, self.rounds = api,None,[]
        self.done = threading.Event()
        self.result = None
        self.failure = None
        self.browser_diagnostic = None
        self.control_lock = threading.RLock()
        self.closing = False
    def dispatch(self, value):
        with self.control_lock:
            require(not self.closing,"FixtureClosing")
            return self._dispatch(value)
    def _dispatch(self, value):
        require(isinstance(value,dict),"FixtureRequestLayout")
        operation = value.get("op")
        if operation == "open":
            require(self.session is None and len(self.rounds)<2,"FixtureOpenOrder")
            self.session = NativeSession(self.api)
            return dict(round=len(self.rounds),options=OPTIONS)
        if operation == "fail":
            code = value.get("code")
            self.failure = code if isinstance(code,str) and re.fullmatch(r"[A-Za-z0-9]{1,80}",code) else "BrowserFailure"
            diagnostic = value.get("diagnostic",{})
            if isinstance(diagnostic,dict):
                clean = {}
                for key in ("acceptedPCM","sentRGBA","receivedSamples","receivedRGBA"):
                    number = diagnostic.get(key)
                    if finite_number(number) and 0 <= number <= 10_000_000: clean[key] = number
                clean["codecMimes"] = [mime for mime in diagnostic.get("codecMimes",[])[:32] if isinstance(mime,str) and re.fullmatch(r"(?:audio|video)/[A-Za-z0-9._-]{1,48}",mime,re.IGNORECASE)] if isinstance(diagnostic.get("codecMimes"),list) else []
                if isinstance(diagnostic.get("state"),dict): clean["state"] = state_only(diagnostic["state"])
                self.browser_diagnostic = clean
            return None
        if operation == "finish":
            require(self.session is None and len(self.rounds) == 2,"IncompleteRounds")
            require([phase["phase"] for phase in self.rounds[0]["phases"]] == [0,1] and [phase["phase"] for phase in self.rounds[1]["phases"]] == [0],"IncompletePhases")
            self.result = dict(status="passed",rounds=self.rounds)
            return None
        require(self.session is not None,"FixtureSessionMissing")
        session = self.session
        if operation == "request": return session.request(value.get("request"))
        if operation == "events": return session.drain_events()
        if operation == "status": return session.status()
        if operation == "start": session.start(value.get("phase")); return None
        if operation == "phase": session.set_phase(value.get("phase")); return None
        if operation == "pause": return session.pause()
        if operation == "phaseComplete":
            with session.lock:
                phase = session.phase
                require(not session.phases or session.phases[-1]["phase"] != phase,"DuplicatePhase")
                native = session.status()
                require(native["audio"] is not None and native["audio"]["rms"] <= .5 and native["acceptedPCM"] > 0 and native["sentRGBA"] > 0 and native["receivedRGBA"] > 0 and native["rgba"] and native["state"]["connection"] == "connected" and native["state"]["ice"] in ("connected","completed"),"NativeMediaOracle")
                browser = validate_browser_media(value.get("browser"),phase)
                session.phases.append(dict(phase=phase,native=native,browser=browser))
                return None
        if operation == "close":
            require(value.get("browserClosed") is True and value.get("browserProducerJoined") is True,"BrowserCloseReport")
            require(all(finite_number(value.get(key)) and 0 < value[key] <= 256 for key in ("initialNativeIce","initialBrowserIce")),"InitialCandidateOracle")
            expected = [0,1] if not self.rounds else [0]
            require([phase["phase"] for phase in session.phases] == expected,"IncompletePhases")
            require(session.paused_counts == [session.accepted,session.sent_video],"NativeWritesAfterPause")
            restart = value.get("restart")
            require(isinstance(restart,dict) and set(restart) == {"performed","nativeCredentialsChanged","browserCredentialsChanged","newNativeIce","newBrowserIce"},"RestartReportLayout")
            if not self.rounds:
                require(all(restart[key] is True for key in ("performed","nativeCredentialsChanged","browserCredentialsChanged")) and restart["newNativeIce"] > 0 and restart["newBrowserIce"] > 0,"IceRestartOracle")
            else:
                require(restart["performed"] is False,"UnexpectedReopenRestart")
            session.close()
            self.rounds.append(dict(phases=session.phases,restart=restart,initialNativeIce=value["initialNativeIce"],initialBrowserIce=value["initialBrowserIce"],nativeProducerJoined=True,browserProducerJoined=True,joinedClose=True,closedReplies=True))
            self.session = None
            return None
        raise GateError("InvalidFixtureOperation")
    def diagnostic(self):
        session = self.session
        if session is None: return dict(completedRounds=len(self.rounds))
        result = dict(completedRounds=len(self.rounds),acceptedPCM=session.accepted,sentRGBA=session.sent_video,
                      receivedRGBA=session.received_video,receivedSamples=session.window.total,phase=session.phase,nativeWorkerFailure=session.failure)
        try:
            with session.lock:
                result["state"] = state_only(session.api.request(session.runtime,dict(op="state",peer=session.peer)))
                result["codecMimes"] = mime_types(session.api.request(session.runtime,dict(op="stats",peer=session.peer)))
        except BaseException:
            result["diagnosticUnavailable"] = True
        return result
    def close(self):
        with self.control_lock:
            self.closing = True
            if self.session is not None: self.session.close()


def preflight(args):
    library = pinned(args.native_runtime,args.native_sha256,"NativeShaMismatch")
    jar = pinned(args.resources_jar,args.resources_sha256,"ResourcesShaMismatch")
    source = pinned(args.source_module,args.module_sha256,"SourceModuleShaMismatch")
    stage = pinned(pathlib.Path(args.stage_directory)/ENTRY,args.module_sha256,"StagedModuleShaMismatch")
    with zipfile.ZipFile(jar) as archive:
        entries = [item for item in archive.infolist() if item.filename == ENTRY]
        require(len(entries) == 1 and 0 < entries[0].file_size <= MAX_JSON and entries[0].compress_size <= MAX_JSON,"PackagedModuleEntry")
        module = archive.read(entries[0])
    require(hashlib.sha256(module).hexdigest() == args.module_sha256.lower() and module == source.read_bytes() == stage.read_bytes(),"PackagedModuleShaMismatch")
    return library,module,dict(nativeRuntime=str(library),nativeSha256=args.native_sha256.lower(),resourcesJar=str(jar),resourcesSha256=args.resources_sha256.lower(),moduleSha256=args.module_sha256.lower(),abi=1,symbols=15)

class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = False
    request_queue_size = 8
    def __init__(self, address, handler):
        self.slots = threading.BoundedSemaphore(8)
        super().__init__(address,handler)
    def process_request(self, request, address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request,address)
        except BaseException:
            self.slots.release()
            raise
    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request,address)
        finally:
            self.slots.release()
    def handle_error(self, request, client_address):
        pass # No exception/URL/body logging; sanitized errors go to the fixture report only.


def make_handler(coordinator, module, token, module_sha):
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *_): pass
        def setup(self):
            super().setup()
            self.connection.settimeout(10)
        def reply(self, status, content, mime="application/json"):
            self.send_response(status)
            self.send_header("Content-Type",mime)
            self.send_header("Content-Length",str(len(content)))
            self.send_header("Cache-Control","no-store")
            self.send_header("X-Content-Type-Options","nosniff")
            self.end_headers()
            self.wfile.write(content)
        def valid_host(self):
            return self.client_address[0] == "127.0.0.1" and self.headers.get("Host") == "127.0.0.1:"+str(self.server.server_address[1])
        def do_GET(self):
            if not self.valid_host(): self.reply(403,b"{}"); return
            if self.path == "/": self.reply(200,b"<!doctype html><meta charset=utf-8><title>NativeKit interop</title><body>Running local interoperability gate<script type=module src=/fixture.mjs></script>","text/html; charset=utf-8")
            elif self.path == "/config": self.reply(200,encoded(dict(token=token,moduleSha256=module_sha,options=OPTIONS)))
            elif self.path == "/"+ENTRY: self.reply(200,module,"application/javascript")
            elif self.path in ("/fixture.mjs","/oracle.mjs"):
                self.reply(200,(ROOT/("browser.mjs" if self.path == "/fixture.mjs" else "oracle.mjs")).read_bytes(),"application/javascript")
            else: self.reply(404,b"{}")
        def do_POST(self):
            origin = "http://127.0.0.1:"+str(self.server.server_address[1])
            if not self.valid_host() or self.path != "/rpc" or self.headers.get("Origin") != origin or self.headers.get("X-NativeKit-Interop") != token:
                self.reply(403,b"{}"); return
            try:
                count = int(self.headers.get("Content-Length","-1"))
                require(0 < count <= MAX_JSON,"FixtureRequestBound")
                require(self.headers.get("Content-Type") == "application/json","FixtureContentType")
                value = json.loads(self.rfile.read(count))
                output = coordinator.dispatch(value)
                data = encoded(dict(ok=True,value=output))
                require(len(data)<=MAX_JSON,"FixtureResponseBound")
                self.reply(200,data)
                if value.get("op") in ("finish","fail"):
                    coordinator.done.set() # Publish terminal state only after the HTTP reply.
            except BaseException as error:
                code = safe_error(error)
                self.reply(400,encoded(dict(ok=False,code=code)))
    return Handler


class ChromeStderr:
    # Drain continuously so Chrome cannot block on its stderr pipe. Inspect at most
    # 256KiB, retaining only fixed category names/counters, never raw output or lines.
    LIMIT = 256 * 1024
    MARKERS = {
        "DiskQuota": (b"disk quota exceeded", b"edquot"),
        "StorageSpace": (b"no space left on device", b"enospc"),
        "SharedMemory": (b"shared_memory_posix", b"shared memory file", b"/dev/shm"),
        "Allocation": (b"out of memory", b"cannot allocate memory", b"allocation failed", b"bad_alloc"),
        "ProfileLock": (b"processsingleton", b"singletonlock", b"profile appears to be in use"),
        "Sandbox": (b"no usable sandbox", b"running as root without --no-sandbox", b"sandbox_linux"),
        "Display": (b"missing x server", b"missing $display", b"ozone_platform_x11"),
        "GpuProcess": (b"gpu process exited", b"gpu_process_host", b"viz_main_impl"),
        "GraphicsBackend": (b"vulkan", b"swiftshader", b"egl initialization", b"angle display"),
        "Loader": (b"error while loading shared libraries", b"symbol lookup error"),
        "LaunchConfiguration": (b"unrecognized command line", b"unknown option", b"file descriptors are not open"),
        "FatalCheck": (b"check failed", b"fatal:", b"received signal", b"segmentation fault", b"trace/breakpoint trap"),
        "Permission": (b"permission denied", b"operation not permitted"),
        "Dbus": (b"dbus", b"d-bus"),
        "WebRtc": (b"webrtc", b"peerconnection"),
    }
    def __init__(self, stream):
        self.stream, self.lock, self.stop = stream,threading.Lock(),threading.Event()
        self.hints = set()
        self.bytes_read = self.bytes_scanned = 0
        self.read_failed = False
        self.thread = threading.Thread(target=self.read,name="interop-chrome-stderr",daemon=True)
        self.thread.start()
    def read(self):
        carry = b""
        try:
            os.set_blocking(self.stream.fileno(),False)
            with selectors.DefaultSelector() as selector:
                selector.register(self.stream,selectors.EVENT_READ)
                while not self.stop.is_set():
                    if not selector.select(.1): continue
                    try: chunk = os.read(self.stream.fileno(),4096)
                    except BlockingIOError: continue
                    if not chunk: break
                    with self.lock:
                        self.bytes_read = min(self.bytes_read+len(chunk),2**31-1)
                        remaining = self.LIMIT-self.bytes_scanned
                        if remaining > 0:
                            inspected = chunk[:remaining].lower()
                            scan = carry+inspected
                            for label,markers in self.MARKERS.items():
                                if any(marker in scan for marker in markers): self.hints.add(label)
                            self.bytes_scanned += len(inspected)
                            carry = scan[-256:] if self.bytes_scanned < self.LIMIT else b""
        except BaseException:
            with self.lock: self.read_failed = True
        finally:
            carry = b""
            self.stream.close()
    def finish(self):
        self.thread.join(1) # A closed Chrome normally supplies EOF immediately.
        if self.thread.is_alive():
            self.stop.set() # Do not wait on a descendant retaining the pipe forever.
            self.thread.join(2)
        return not self.thread.is_alive()
    def snapshot(self):
        with self.lock:
            return dict(stderrCategoryHints=sorted(self.hints),stderrBytesDrained=self.bytes_read,
                        stderrBytesScanned=self.bytes_scanned,stderrScanLimitBytes=self.LIMIT,
                        stderrScanTruncated=self.bytes_read>self.bytes_scanned,stderrReadFailed=self.read_failed)


def chrome_exit(code):
    # Exit observed before cleanup is kept separate from our expected SIGTERM/SIGKILL.
    value = dict(exitCode=code,kind="running" if code is None else "normal-exit" if code == 0 else "signal" if code < 0 else "nonzero-exit")
    if code is not None and code < 0:
        try: value["signal"] = signal.Signals(-code).name
        except ValueError: value["signal"] = "OtherSignal"
    return value


def main(overall_seconds=180):
    require(isinstance(overall_seconds, int) and not isinstance(overall_seconds, bool) and 120 <= overall_seconds <= 600, "OverallDeadlineConfiguration")
    parser = argparse.ArgumentParser(description="Root-owned local-only native/Chrome interoperability gate")
    for key in ("native-runtime","native-sha256","resources-jar","resources-sha256","stage-directory","source-module","module-sha256","report"):
        parser.add_argument("--"+key,required=True)
    parser.add_argument("--chrome",help="Optional installed Chrome executable; root invokes this explicit owned launch")
    args = parser.parse_args()
    # Discard arbitrary native backend diagnostics at OS-fd level. Chrome stderr is
    # privately reduced to fixed bounded category hints, never echoed. Only sanitized
    # JSON status uses this saved stream, so SDP/ICE/credentials cannot enter console logs.
    output = os.fdopen(os.dup(1),"w",buffering=1)
    null = os.open(os.devnull,os.O_WRONLY)
    os.dup2(null,1); os.dup2(null,2); os.close(null)
    report, server, thread, coordinator, browser, profile = dict(status="failed"),None,None,None,None,None
    chrome_stderr = None
    observed_chrome_exit = None
    start = time.monotonic()
    try:
        require(pathlib.Path(args.report).is_absolute(),"ReportPathMustBeAbsolute")
        report_file = pathlib.Path(args.report).resolve()
        report_stream = report_file.open("x",encoding="utf-8")
        library,module,identity = preflight(args)
        report["inputs"] = identity
        api = NativeApi(library)
        require(file_sha(library) == args.native_sha256.lower(),"NativeChangedDuringLoad")
        coordinator = Coordinator(api)
        server = Server(("127.0.0.1",0),make_handler(coordinator,module,secrets.token_urlsafe(32),args.module_sha256.lower()))
        thread = threading.Thread(target=server.serve_forever,name="interop-loopback-http",daemon=True)
        thread.start()
        url = "http://127.0.0.1:"+str(server.server_address[1])+"/"
        output.write(json.dumps(dict(status="ready",url=url))+"\n")
        if args.chrome:
            require(pathlib.Path(args.chrome).is_absolute(),"ChromePathMustBeAbsolute")
            chrome = pathlib.Path(args.chrome).resolve(strict=True)
            require(chrome.is_file() and os.access(chrome,os.X_OK),"ChromeMissing")
            profile = tempfile.TemporaryDirectory(prefix="nativekit-rtc-interop-")
            browser = subprocess.Popen([str(chrome),"--headless=new","--no-sandbox","--autoplay-policy=no-user-gesture-required","--mute-audio",
                "--disable-background-networking","--disable-sync","--disable-component-update","--no-first-run","--no-default-browser-check",
                "--disable-background-timer-throttling","--disable-renderer-backgrounding","--disable-features=WebRtcHideLocalIpsWithMdns",
                "--user-data-dir="+profile.name,url],stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE,bufsize=0)
            chrome_stderr = ChromeStderr(browser.stderr)
        deadline = time.monotonic()+overall_seconds
        while not coordinator.done.wait(.1):
            require(time.monotonic()<deadline,"OverallDeadline")
            if browser is not None:
                code = browser.poll()
                if code is not None:
                    observed_chrome_exit = code
                    raise GateError("ChromeExited")
            session = coordinator.session
            require(session is None or not session.failure,session.failure if session else "NativeWorkerFailed")
        require(coordinator.failure is None,coordinator.failure or "BrowserFailure")
        require(coordinator.result is not None,"MissingSuccessfulScenarios")
        report.update(coordinator.result)
    except BaseException as error:
        report.update(status="failed",code=safe_error(error))
        if coordinator:
            report["diagnostic"] = coordinator.diagnostic()
            if coordinator.browser_diagnostic is not None: report["browserDiagnostic"] = coordinator.browser_diagnostic
    finally:
        cleanup = []
        if server:
            try:
                if thread and thread.is_alive(): server.shutdown()
                server.server_close()
            except BaseException as error: cleanup.append(safe_error(error))
        if thread and thread.ident is not None:
            thread.join(5)
            if thread.is_alive(): cleanup.append("HttpJoinDeadline")
        if coordinator:
            try: coordinator.close()
            except BaseException as error: cleanup.append(safe_error(error))
        if browser:
            before_cleanup = observed_chrome_exit if observed_chrome_exit is not None else browser.poll()
            report["chromeDiagnostic"] = dict(beforeCleanup=chrome_exit(before_cleanup),
                observedExitBeforeHarnessCleanup=before_cleanup is not None,
                inheritedLoaderOverrides={name:bool(os.environ.get(name)) for name in ("LD_PRELOAD","LD_LIBRARY_PATH")})
            try:
                if browser.poll() is None: browser.terminate()
                try: browser.wait(5)
                except subprocess.TimeoutExpired:
                    browser.kill()
                    try: browser.wait(5)
                    except subprocess.TimeoutExpired: cleanup.append("ChromeJoinDeadline")
            except BaseException as error: cleanup.append(safe_error(error))
            report["chromeDiagnostic"]["afterCleanup"] = chrome_exit(browser.poll())
            if chrome_stderr:
                if not chrome_stderr.finish(): cleanup.append("ChromeStderrJoinDeadline")
                report["chromeDiagnostic"].update(chrome_stderr.snapshot())
            elif browser.stderr:
                browser.stderr.close()
        if profile:
            try: profile.cleanup()
            except BaseException: cleanup.append("ChromeProfileCleanup")
        if cleanup: report.update(status="failed",cleanup=cleanup)
        report["elapsedSeconds"] = round(time.monotonic()-start,3)
        if "report_stream" in locals():
            json.dump(report,report_stream,indent=2,allow_nan=False); report_stream.write("\n"); report_stream.close()
        output.write(json.dumps(dict(status=report["status"],code=report.get("code"),report=args.report))+"\n")
        output.close()
    return 0 if report["status"] == "passed" else 1

if __name__ == "__main__":
    raise SystemExit(main())
