"""Isolated passive-receive gate; reuses duplex gate's pinned inputs and sandbox."""
import collections
import ctypes as C
import json
import re
import threading
import time

import harness as h

ORIGINAL_HANDLER = h.make_handler

class PassiveSession(h.NativeSession):
    def __init__(self, api, scenario):
        self.api, self.lock, self.stop = api, threading.RLock(), threading.Event()
        self.runtime = self.peer = 0
        self.thread = None
        self.closed = self.producing = False
        self.failure = None
        self.scenario, self.phase, self.ice = scenario, 0, 0
        self.remote_audio = self.remote_video = None
        self.events, self.event_bytes = collections.deque(), 0
        self.rgba, self.received_video, self.packets, self.payload_type = False, 0, 0, None
        self.retained = None
        self.audio_track = self.video_track = None
        data = h.encoded(h.OPTIONS)
        self.runtime = api.functions["open"](api.buffer(data), len(data))
        h.require(self.runtime, "NativeOpenRejected")
        try:
            caps = api.request(self.runtime, dict(op="capabilities"))
            h.require({"decoded", "rtp"}.issubset(caps.get("receiveModes", [])), "NativeReceiveModesMissing")
            h.require("video/H264" in caps.get("decodedCodecs", []), "NativeH264CapabilityMissing")
            mode = {"nativeDecoded":"decoded", "nativeRtp":"rtp", "nativeRtpH264":"rtp", "browserDecoded":"automatic"}[scenario]
            self.peer = api.request(self.runtime, dict(op="peer", configuration=dict(iceServers=[], relayOnly=False, receiveMode=mode)))["id"]
            if scenario == "browserDecoded":
                self.video_track = api.request(self.runtime, dict(op="addVideo", peer=self.peer, width=h.WIDTH, height=h.HEIGHT, frameRate=25))["id"]
            self.thread = threading.Thread(target=self.worker, name="interop-passive-owner", daemon=True)
            self.thread.start()
        except BaseException:
            self.close()
            raise

    def worker(self):
        next_frame = time.monotonic()
        try:
            while not self.stop.is_set():
                with self.lock:
                    for _ in range(256):
                        event = self.api.event(self.runtime, self.peer)
                        if event is None: break
                        h.require(event.get("type") != "error", "NativePeerFailure")
                        if event.get("type") == "track" and event.get("kind") == "video": self.remote_video = event["track"]
                        if event.get("type") == "ice" and event.get("candidate") is not None: self.ice += 1
                        self.event_bytes += len(h.encoded(event))
                        h.require(len(self.events) < 256 and self.event_bytes <= h.MAX_JSON - 4096, "FixtureEventOverflow")
                        self.events.append(event)
                    now = time.monotonic()
                    if self.producing and self.video_track and now >= next_frame:
                        self.api.video(self.runtime, self.peer, self.video_track, self.phase)
                        next_frame = max(next_frame + .04, time.monotonic())
                    if self.remote_video:
                        frame = self.api.read_video(self.runtime, self.peer, self.remote_video)
                        if self.scenario in ("nativeRtp", "nativeRtpH264"):
                            h.require(frame is None, "UnexpectedDecodedRgba")
                            name = self.remote_video.encode(); out = (C.c_uint8 * 65543)()
                            count = self.api.functions["read_rtp"](self.runtime, self.peer, self.api.buffer(name), len(name), out, len(out))
                            if count > 0:
                                h.require(count > 20, "EmptyRtpPacket")
                                packet = bytes(out[8:count]); header = 12 + (packet[0] & 15) * 4
                                h.require(packet[0] >> 6 == 2 and len(packet) > header, "InvalidRtpPacket")
                                if packet[0] & 16:
                                    h.require(len(packet) >= header + 4, "InvalidRtpExtension")
                                    header += 4 + int.from_bytes(packet[header+2:header+4], "big") * 4
                                h.require(len(packet) > header, "EmptyRtpPayload")
                                self.payload_type = packet[1] & 127; self.packets += 1
                        elif frame:
                            data, _ = frame; self.received_video += 1
                            if h.pixels(data, "browser", self.phase):
                                self.rgba = True
                                if self.retained is None: self.retained = bytes(data)
                self.stop.wait(.005)
        except BaseException as error:
            self.failure = h.safe_error(error)

    def status(self):
        with self.lock:
            h.require(not self.failure, self.failure or "NativeWorkerFailed")
            if self.phase == 1 and self.retained is not None:
                h.require(h.pixels(self.retained, "browser", 0), "RetainedFrameMutated")
            return dict(state=h.state_only(self.api.request(self.runtime, dict(op="state",peer=self.peer))),
                        rgba=self.rgba, frames=self.received_video, packets=self.packets,
                        payloadType=self.payload_type, ice=self.ice)


class PassiveCoordinator:
    def __init__(self, api):
        self.api, self.session, self.done = api, None, threading.Event()
        self.result = self.failure = self.browser_diagnostic = None
        self.completed = []
        self.control_lock = threading.RLock()

    def dispatch(self, value):
        with self.control_lock:
            op = value.get("op")
            if op == "open":
                scenario = value.get("scenario")
                h.require(self.session is None and scenario in ("nativeDecoded", "nativeRtp", "nativeRtpH264", "browserDecoded") and scenario not in self.completed, "InvalidScenario")
                self.session = PassiveSession(self.api, scenario); return {"options":h.OPTIONS}
            if op == "fail":
                code=value.get("code");self.failure=code if isinstance(code,str) and re.fullmatch(r"[A-Za-z0-9]{1,80}",code) else "BrowserFailure";return None
            if op == "finish":
                h.require(self.session is None and self.completed == ["nativeDecoded", "nativeRtp", "nativeRtpH264", "browserDecoded"], "IncompleteScenarios")
                self.result = dict(status="passed", scenarios=self.completed); return None
            session = self.session; h.require(session is not None, "FixtureSessionMissing")
            if op == "request": return session.request(value.get("request"))
            if op == "events": return session.drain_events()
            if op == "status": return session.status()
            if op == "phase":
                with session.lock:
                    session.phase=value.get("phase");h.require(session.phase in (0,1), "InvalidPhase")
                    session.rgba=False;session.received_video=0;session.producing=True
                return None
            if op == "close":
                h.require(value.get("browserClosed") is True and value.get("producerJoined") is True, "BrowserCloseReport")
                session.close();self.completed.append(session.scenario);self.session=None;return None
            raise h.GateError("InvalidFixtureOperation")

    def diagnostic(self):
        return {"completedScenarios":len(self.completed),"nativeWorkerFailure":self.session.failure if self.session else None}
    def close(self):
        if self.session:self.session.close();self.session=None


def passive_handler(coordinator, module, token, sha):
    base = ORIGINAL_HANDLER(coordinator,module,token,sha)
    class Handler(base):
        def do_GET(self):
            if self.path == "/fixture.mjs" and self.valid_host():
                self.reply(200,(h.ROOT/"passive-browser.mjs").read_bytes(),"application/javascript")
            else: super().do_GET()
    return Handler


if __name__ == "__main__":
    h.Coordinator = PassiveCoordinator
    h.make_handler = passive_handler
    raise SystemExit(h.main())
