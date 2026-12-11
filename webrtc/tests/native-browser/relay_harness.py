#!/usr/bin/env python3
"""Opt-in local coturn variant of the unchanged duplex media/restart oracle."""
import json
import os
import pathlib
import secrets
import signal
import socket
import subprocess
import sys
import tempfile
import time

import harness as h


def unused_ports(excluded=(), listener=None):
    # Hold the whole candidate range while selecting it; coturn will bind it after
    # release. A competing process winning that race makes the gate fail, never
    # fall back to a public or direct transport.
    for _ in range(100):
        start = 30000 + secrets.randbelow(30000 - 64)
        if any(start <= end and start + 63 >= begin for begin, end in excluded) or (listener is not None and start <= listener <= start + 63):
            continue
        held = []
        try:
            for port in range(start, start + 64):
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                held.append(sock)
                sock.bind(('127.0.0.1', port))
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as listen:
                listen.bind(('127.0.0.1', 0))
                listen_port = listen.getsockname()[1]
                if start <= listen_port < start + 64:
                    continue
                return listen_port, start, start + 63
        except OSError:
            pass
        finally:
            for sock in held:
                sock.close()
    raise h.GateError('RelayPortsUnavailable')


class OwnedRelay:
    """Only this fixture's coturn; its stopped child is always killed/reaped before replacement."""
    def __init__(self, directory, listen, first, last, user, password):
        self.directory, self.listen = directory, listen
        self.original_range, self.range = (first, last), (first, last)
        self.user, self.password = user, password
        self.process, self.paused, self.generation = None, False, 0
        try:
            self.start(first, last)
        except BaseException:
            self.close()
            raise

    def alive(self):
        h.require(self.process is not None and self.process.poll() is None, "CoturnExited")

    def start(self, first, last):
        h.require(self.process is None, "CoturnStartOrder")
        self.generation += 1
        self.range = first, last
        config = pathlib.Path(self.directory) / ("turn-%d.conf" % self.generation)
        fd = os.open(config, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, 'w') as stream:
            stream.write('\n'.join(['listening-ip=127.0.0.1', 'relay-ip=127.0.0.1',
                'listening-port=%d' % self.listen, 'min-port=%d' % first, 'max-port=%d' % last,
                'realm=nativekit.local', 'lt-cred-mech', 'user=%s:%s' % (self.user, self.password),
                'fingerprint', 'allow-loopback-peers', 'allowed-peer-ip=127.0.0.1',
                'denied-peer-ip=0.0.0.0-255.255.255.255',
                'no-multicast-peers', 'no-cli', 'no-tcp', 'no-tls', 'no-dtls',
                'no-tcp-relay', 'no-stdout-log', 'log-file=/dev/null']) + '\n')
        self.process = subprocess.Popen(['/usr/bin/turnserver', '-c', str(config)], stdin=subprocess.DEVNULL,
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        # A real bounded loopback STUN Binding exchange establishes listener readiness.
        deadline = time.monotonic() + 5
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
            probe.settimeout(.2)
            while time.monotonic() < deadline:
                self.alive()
                transaction = secrets.token_bytes(12)
                request = b'\x00\x01\x00\x00\x21\x12\xa4\x42' + transaction
                probe.sendto(request, ('127.0.0.1', self.listen))
                try:
                    response, sender = probe.recvfrom(1024)
                except socket.timeout:
                    continue
                if sender == ('127.0.0.1', self.listen) and len(response) >= 20 and response[:2] == b'\x01\x01' and response[4:20] == request[4:20] and int.from_bytes(response[2:4], 'big') % 4 == 0 and len(response) == 20 + int.from_bytes(response[2:4], 'big'):
                    self.alive()
                    return
        raise h.GateError('CoturnReadyDeadline')

    def pause(self):
        self.alive()
        h.require(not self.paused and self.generation == 1, 'CoturnPauseOrder')
        self.process.send_signal(signal.SIGSTOP)
        self.paused = True
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            self.alive()
            with open('/proc/%d/status' % self.process.pid) as stream:
                state = next((line.split()[1] for line in stream if line.startswith('State:')), None)
            if state in ('T', 't'):
                return
            time.sleep(.02)
        raise h.GateError('CoturnStopDeadline')

    def replace(self):
        h.require(self.paused and self.generation == 1, 'CoturnReplaceOrder')
        self.close()
        _, first, last = unused_ports((self.original_range,), self.listen)
        self.start(first, last)
        return self.range

    def close(self):
        process = self.process
        if process is None:
            return
        # TERM cannot be handled by a SIGSTOP child. KILL also destroys its old allocations.
        if process.poll() is None:
            if self.paused:
                process.kill()
            else:
                process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                raise h.GateError('CoturnJoinDeadline')
            raise h.GateError('CoturnTerminateDeadline')
        finally:
            if process.poll() is not None:
                self.process = None
                self.paused = False


# Relay-only orchestration is injected into the existing fixture, never into the SDK module.
# Exact anchors fail on fixture drift; all original negotiation/media/ownership assertions remain.
RELAY_METHODS = r"""
  relayCredentials(description){
    const extract=prefix=>{const values=new Set(description.sdp.split(/\r?\n/).filter(line=>line.startsWith(prefix)).map(line=>line.slice(prefix.length).trim()));
      check(values.size>0&&values.size<=4&&[...values].every(value=>value.length>0&&value.length<=256),'RelayIceCredentialsLayout');return values;};
    return {ufrag:extract('a=ice-ufrag:'),pwd:extract('a=ice-pwd:')};
  }
  relayPairs(entries,range,waiting=false){
    check(Array.isArray(range)&&range.length===2&&range.every(port=>Number.isSafeInteger(port)&&port>0&&port<=65535)&&range[0]<=range[1],'RelayRangeLayout');
    check(Array.isArray(entries)&&entries.length<=4096,'RelayStatsBound');
    const byId=new Map(entries.map(value=>[value.id,value])),selected=entries.filter(value=>value.type==='transport'&&value.selectedCandidatePairId);
    check(selected.length<=8,'RelaySelectedPairBound');if(waiting&&!selected.length)return null;check(selected.length>0,'RelaySelectedPairMissing');
    const ports=selected.map(transport=>{
      const pair=byId.get(transport.selectedCandidatePairId),local=byId.get(pair?.localCandidateId),remote=byId.get(pair?.remoteCandidateId);
      const relay=pair?.state==='succeeded'&&local?.candidateType==='relay'&&remote?.candidateType==='relay';
      const fresh=relay&&[local.port,remote.port].every(port=>Number.isSafeInteger(port)&&port>=range[0]&&port<=range[1]);
      if(waiting&&!fresh)return null;check(relay,'RelaySelectedPairRequired');check(fresh,'RelayCandidateGeneration');
      return [local.port,remote.port];
    });
    return ports.some(pair=>pair===null)?null:ports;
  }
  relayTraffic(entries){
    return ['audio','video'].flatMap(kind=>{
      const rows=entries.filter(value=>value.type==='inbound-rtp'&&(value.kind||value.mediaType)===kind);
      check(rows.length>0&&rows.length<=8,'RelayInboundStatsMissing');
      return ['bytesReceived','packetsReceived'].map(key=>{
        check(rows.every(row=>Number.isSafeInteger(row[key])&&row[key]>=0),'RelayInboundStatsLayout');
        const sum=rows.reduce((total,row)=>total+row[key],0);check(Number.isSafeInteger(sum)&&sum>0,'RelayInboundStatsEmpty');return sum;
      });
    });
  }
  relayDrain(){
    if(this.remoteAudio)for(let n=0;n<8;n++){const block=this.runtime.readAudio(this.peer,this.remoteAudio);if(!block)break;try{check(!block.error,'RelayAudioRead');}finally{this.runtime.release(block.lease);}}
    if(this.remoteVideo){const frame=this.runtime.readVideo(this.peer,this.remoteVideo);if(frame)try{check(!frame.error,'RelayVideoRead');}finally{this.runtime.release(frame.lease);}}
  }
  async relayOutage(){
    const initial=await this.br({op:'stats'});this.relayPairs(initial,config.relayPortRange);this.relayTraffic(initial);
    this.relayOldIce=this.relayIce;
    check(this.relayOldIce,'RelayInitialCredentialsMissing');
    const browserStart=[this.accepted,this.sent];await rpc({op:'relayPause'});
    const deadline=performance.now()+12000;let last=null,quietSince=0,quietProducer=null,stalled=false;
    // Give already decoded/queued packets a bounded opportunity to drain after the real stop.
    await sleep(2000);
    while(performance.now()<deadline){
      this.healthy();this.relayDrain();
      const [entries,native]=await Promise.all([this.br({op:'stats'}),rpc({op:'relayProbe'})]);
      const counters=this.relayTraffic(entries),now=performance.now();
      if(last===null||counters.some((value,index)=>value!==last[index])){last=counters;quietSince=now;quietProducer=[this.accepted,this.sent];}
      if(now-quietSince>=3000&&native.quietMilliseconds>=3000){
        check(this.accepted>browserStart[0]&&this.sent>browserStart[1]&&this.accepted>quietProducer[0]&&this.sent>quietProducer[1],'RelayBrowserProducerStopped');
        await rpc({op:'relayStalled',browserQuietMilliseconds:Math.floor(now-quietSince),browserProducerContinued:true,browserMediaStalled:true});
        stalled=true;break;
      }
      await sleep(100);
    }
    check(stalled,'RelayTrafficStallDeadline');
    this.relayNewRange=(await rpc({op:'relayReplace'})).range;
  }
  async relayRecovered(){
    let ports;await this.wait('RelayNewSelectedPairDeadline',async()=>{this.relayDrain();const selected=this.relayPairs(await this.br({op:'stats'}),this.relayNewRange,true);if(selected===null)return false;ports=selected;return true;});
    check(['native','browser'].every(side=>changed(this.relayOldIce[side].ufrag,this.relayIce[side].ufrag)&&changed(this.relayOldIce[side].pwd,this.relayIce[side].pwd)),'RelayIceCredentialsUnchanged');
    await rpc({op:'relayRecovered',ports,nativeCredentialsChanged:true,browserCredentialsChanged:true});
    this.relayOldIce=null;this.relayIce=null;this.relayNewRange=null;
  }
"""


def relay_browser_source():
    source = (h.ROOT / 'browser.mjs').read_text()
    replacements = {
        '  async restartAndPhase(old){': RELAY_METHODS + '\n  async restartAndPhase(old){',
        '    return {native:credentials(offer),browser:credentials(answer)};':
            '    this.relayIce={native:this.relayCredentials(offer),browser:this.relayCredentials(answer)};\n    return {native:credentials(offer),browser:credentials(answer)};',
        '    await this.gathered();const before=[this.nativeIce,this.browserIce];':
            '    await this.gathered();await this.relayOutage();const before=[this.nativeIce,this.browserIce];',
        '    this.restart={performed:true,nativeCredentialsChanged:true,browserCredentialsChanged:true,newNativeIce:this.nativeIce-before[0],newBrowserIce:this.browserIce-before[1]};':
            '    await this.relayRecovered();\n    this.restart={performed:true,nativeCredentialsChanged:true,browserCredentialsChanged:true,newNativeIce:this.nativeIce-before[0],newBrowserIce:this.browserIce-before[1]};',
    }
    for anchor, replacement in replacements.items():
        h.require(source.count(anchor) == 1, 'RelayFixtureSourceDrift')
        source = source.replace(anchor, replacement)
    return source.encode()


def main():
    relay = None
    result = 1
    try:
        h.require(any(arg == '--chrome' or arg.startswith('--chrome=') for arg in sys.argv[1:]), 'ChromeRequired')
        h.require(pathlib.Path('/usr/bin/turnserver').is_file(), 'CoturnMissing')
        browser_source = relay_browser_source()
        listen, first, last = unused_ports()
        user, password = secrets.token_hex(16), secrets.token_hex(32)
        peer_config = {'iceServers': [{'urls': ['turn:127.0.0.1:%d?transport=udp' % listen],
                                       'username': user, 'credential': password}], 'relayOnly': True}
        with tempfile.TemporaryDirectory(prefix='nativekit-turn-') as directory:
            os.chmod(directory, 0o700)
            relay = OwnedRelay(directory, listen, first, last, user, password)
            base_api, base_handler, base_coordinator = h.NativeApi, h.make_handler, h.Coordinator
            class RelayCoordinator(base_coordinator):
                def __init__(self, api):
                    super().__init__(api)
                    self.recovery = 'initial'
                    self.native_last = self.native_started = None
                    self.native_quiet = 0
                    self.native_quiet_producer = None
                    self.native_video_generations = 0
                    self.loss_report = None

                def native_probe(self):
                    session = self.session
                    h.require(session is not None and not session.failure, 'RelayNativeSession')
                    with session.lock:
                        h.require(session.producing and session.phase == 0, 'RelayNativeProducerStopped')
                        counters = session.window.total, session.frame_stamp
                        h.require(counters[0] > 0 and counters[1] >= 0, 'RelayNativeMediaMissing')
                        if self.native_last != counters:
                            self.native_quiet = time.monotonic()
                            self.native_quiet_producer = session.accepted, session.sent_video
                            if self.native_last is None or self.native_last[1] != counters[1]:
                                self.native_video_generations += 1
                            self.native_last = counters
                        return dict(quietMilliseconds=int((time.monotonic()-self.native_quiet)*1000),
                                    receivedSamples=counters[0],receivedVideoGenerations=self.native_video_generations,
                                    acceptedPCM=session.accepted,sentRGBA=session.sent_video)

                def dispatch(self, value):
                    with self.control_lock:
                        try:
                            return super().dispatch(value)
                        except BaseException:
                            # Failures during the stopped phase must not leave the child suspended.
                            relay.close()
                            raise

                def _dispatch(self, value):
                    h.require(isinstance(value, dict), 'FixtureRequestLayout')
                    operation = value.get('op')
                    if operation != 'fail':
                        relay.alive()
                    if operation == 'relayPause':
                        h.require(self.recovery == 'initial' and not self.rounds and self.session is not None and len(self.session.phases) == 1, 'RelayPauseOrder')
                        relay.pause()
                        self.recovery = 'paused'
                        self.native_started = self.native_probe()
                        return dict(paused=True)
                    if operation == 'relayProbe':
                        h.require(self.recovery == 'paused' and relay.paused, 'RelayProbeOrder')
                        return self.native_probe()
                    if operation == 'relayStalled':
                        h.require(self.recovery == 'paused', 'RelayStallOrder')
                        native = self.native_probe()
                        quiet = value.get('browserQuietMilliseconds')
                        h.require(h.finite_number(quiet) and 3000 <= quiet <= 12000 and native['quietMilliseconds'] >= 3000, 'RelayStallOracle')
                        h.require(value.get('browserMediaStalled') is True and value.get('browserProducerContinued') is True and
                                  native['acceptedPCM'] > self.native_started['acceptedPCM'] and native['sentRGBA'] > self.native_started['sentRGBA'] and
                                  native['acceptedPCM'] > self.native_quiet_producer[0] and native['sentRGBA'] > self.native_quiet_producer[1], 'RelayProducerOracle')
                        self.loss_report = dict(controlledProcessStop=True,nativeDecodedMediaStalled=True,browserInboundMediaStalled=True,
                                                nativeQuietMilliseconds=native['quietMilliseconds'],browserQuietMilliseconds=quiet,
                                                nativeProducerContinued=True,browserProducerContinued=True)
                        self.recovery = 'stalled'
                        return None
                    if operation == 'relayReplace':
                        h.require(self.recovery == 'stalled', 'RelayReplaceOrder')
                        fresh = relay.replace()
                        self.recovery = 'replaced'
                        return dict(range=fresh)
                    if operation == 'relayRecovered':
                        h.require(self.recovery == 'replaced' and relay.generation == 2, 'RelayRecoverOrder')
                        ports = value.get('ports')
                        h.require(isinstance(ports,list) and 1 <= len(ports) <= 8 and all(isinstance(pair,list) and len(pair) == 2 and
                                  all(isinstance(port,int) and not isinstance(port,bool) and relay.range[0] <= port <= relay.range[1] for port in pair) for pair in ports), 'RelayNewSelectedCandidates')
                        h.require(value.get('nativeCredentialsChanged') is True and value.get('browserCredentialsChanged') is True, 'RelayFreshCredentials')
                        self.loss_report.update(newRelayCandidates=True,selectedPairRelayBeforeAndAfter=True,
                                                nativeIceUfragAndPasswordChanged=True,browserIceUfragAndPasswordChanged=True,
                                                oldAllocationsDestroyed=True,newSelectedPairs=len(ports))
                        self.recovery = 'transportRecovered'
                        return None
                    if operation == 'phase' and not self.rounds:
                        h.require(self.recovery == 'transportRecovered', 'RelayMediaRecoveryOrder')
                    if operation == 'close' and not self.rounds:
                        h.require(self.recovery == 'mediaRecovered', 'RelayMediaRecoveryMissing')
                    if operation == 'finish':
                        h.require(self.recovery == 'mediaRecovered' and self.loss_report is not None, 'RelayRecoveryMissing')
                    result = super()._dispatch(value)
                    if operation == 'phaseComplete' and not self.rounds and self.session.phase == 1:
                        h.require(self.recovery == 'transportRecovered', 'RelayRecoveredPhaseOrder')
                        self.loss_report['duplexDecodedMediaResumed'] = True
                        self.recovery = 'mediaRecovered'
                    if operation == 'finish':
                        relay.close()
                        self.result['relayLossRecovery'] = dict(self.loss_report, coturnProcessesJoined=True)
                    return result

                def close(self):
                    # Join any dispatch before releasing the child it can pause or replace.
                    with self.control_lock:
                        self.closing = True
                        failure = None
                        try:
                            relay.close()
                        except BaseException as error:
                            failure = error
                        try:
                            super().close()
                        except BaseException as error:
                            if failure is None: failure = error
                        if failure is not None: raise failure

            class RelayApi(base_api):
                def request(self, runtime, value):
                    if value.get('op') == 'peer':
                        value = dict(value, configuration=peer_config)
                    return super().request(runtime, value)
            def handler(coordinator, module, token, sha):
                base = base_handler(coordinator, module, token, sha)
                class RelayHandler(base):
                    def do_GET(self):
                        if not self.valid_host():
                            self.reply(403, b'{}')
                        elif self.path == '/fixture.mjs':
                            self.reply(200, browser_source, 'application/javascript')
                        elif self.path == '/config':
                            self.reply(200, h.encoded(dict(token=token, moduleSha256=sha, options=h.OPTIONS,
                                                            relay=True, relayPortRange=[first,last], peerConfiguration=peer_config)))
                        else:
                            super().do_GET()
                return RelayHandler
            h.NativeApi, h.make_handler, h.Coordinator = RelayApi, handler, RelayCoordinator
            try:
                result = h.main(overall_seconds=240)
                if result == 0:
                    h.require(relay.process is None, 'CoturnJoinMissing')
            finally:
                h.NativeApi, h.make_handler, h.Coordinator = base_api, base_handler, base_coordinator
                relay.close()
    except BaseException as error:
        # Do not expose subprocess arguments, config, TURN credentials or SDP.
        sys.stderr.write(json.dumps({'status': 'failed', 'code': h.safe_error(error)}) + '\n')
        result = 1
    finally:
        if relay is not None:
            try:
                relay.close()
            except BaseException as error:
                sys.stderr.write(json.dumps({'status': 'failed', 'code': h.safe_error(error)}) + '\n')
                result = 1
    return result


if __name__ == '__main__':
    raise SystemExit(main())
