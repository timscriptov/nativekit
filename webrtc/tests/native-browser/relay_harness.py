#!/usr/bin/env python3
"""Opt-in local coturn variant of the unchanged duplex media/restart oracle."""
import json
import os
import pathlib
import secrets
import socket
import subprocess
import sys
import tempfile

import harness as h


def unused_ports():
    # Hold the whole candidate range while selecting it; coturn will bind it after
    # release. A competing process winning that race makes the gate fail, never
    # fall back to a public or direct transport.
    for _ in range(100):
        start = 30000 + secrets.randbelow(30000 - 64)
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


def main():
    process = None
    try:
        h.require(any(arg == '--chrome' or arg.startswith('--chrome=') for arg in sys.argv[1:]), 'ChromeRequired')
        h.require(pathlib.Path('/usr/bin/turnserver').is_file(), 'CoturnMissing')
        listen, first, last = unused_ports()
        user, password = secrets.token_hex(16), secrets.token_hex(32)
        peer_config = {'iceServers': [{'urls': ['turn:127.0.0.1:%d?transport=udp' % listen],
                                       'username': user, 'credential': password}], 'relayOnly': True}
        with tempfile.TemporaryDirectory(prefix='nativekit-turn-') as directory:
            os.chmod(directory, 0o700)
            config = pathlib.Path(directory) / 'turn.conf'
            fd = os.open(config, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, 'w') as stream:
                stream.write('\n'.join(['listening-ip=127.0.0.1', 'relay-ip=127.0.0.1',
                    'listening-port=%d' % listen, 'min-port=%d' % first, 'max-port=%d' % last,
                    'realm=nativekit.local', 'lt-cred-mech', 'user=%s:%s' % (user, password),
                    'fingerprint', 'allow-loopback-peers', 'allowed-peer-ip=127.0.0.1',
                    'denied-peer-ip=0.0.0.0-255.255.255.255',
                    'no-multicast-peers', 'no-cli', 'no-tcp', 'no-tls', 'no-dtls',
                    'no-tcp-relay', 'no-stdout-log', 'log-file=/dev/null']) + '\n')
            process = subprocess.Popen(['/usr/bin/turnserver', '-c', str(config)], stdin=subprocess.DEVNULL,
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            base_api, base_handler, base_coordinator = h.NativeApi, h.make_handler, h.Coordinator
            class RelayCoordinator(base_coordinator):
                def _dispatch(self, value):
                    h.require(process.poll() is None, "CoturnExited")
                    result = super()._dispatch(value)
                    if value.get("op") == "finish":
                        process.terminate()
                        try:
                            process.wait(timeout=5)
                        except subprocess.TimeoutExpired:
                            process.kill()
                            process.wait(timeout=5)
                            raise h.GateError("CoturnJoinDeadline")
                    return result
            class RelayApi(base_api):
                def request(self, runtime, value):
                    if value.get('op') == 'peer':
                        value = dict(value, configuration=peer_config)
                    return super().request(runtime, value)
            def handler(coordinator, module, token, sha):
                base = base_handler(coordinator, module, token, sha)
                class RelayHandler(base):
                    def do_GET(self):
                        if self.path == '/config' and self.valid_host():
                            self.reply(200, h.encoded(dict(token=token, moduleSha256=sha, options=h.OPTIONS,
                                                            relay=True, peerConfiguration=peer_config)))
                        else:
                            super().do_GET()
                return RelayHandler
            h.NativeApi, h.make_handler, h.Coordinator = RelayApi, handler, RelayCoordinator
            try:
                result = h.main()
                if result == 0:
                    h.require(process.poll() is not None, 'CoturnJoinMissing')
            finally:
                if process.poll() is None:
                    process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
                process = None
            return result
    except BaseException as error:
        # Do not expose subprocess arguments, config, TURN credentials or SDP.
        sys.stderr.write(json.dumps({'status': 'failed', 'code': h.safe_error(error)}) + '\n')
        return 1
    finally:
        if process is not None:
            if process.poll() is None:
                process.kill()
            process.wait()


if __name__ == '__main__':
    raise SystemExit(main())
