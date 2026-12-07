"""Loopback fixture for native and browser net conformance tests."""
import argparse
import http.server
import json
import pathlib
import signal
import ssl
import subprocess
import threading
import time


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    requests = {}
    requests_lock = threading.Lock()
    request_log = None

    def record_request(self):
        with self.requests_lock:
            key = self.command + " " + self.path
            self.requests[key] = self.requests.get(key, 0) + 1
            pending = self.request_log.with_suffix(".tmp")
            pending.write_text(json.dumps(self.requests))
            pending.replace(self.request_log)

    def log_message(self, *_):
        pass

    def headers_for(self, status, length):
        self.send_response(status)
        self.send_header("Content-Length", str(length))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Expose-Headers", "X-Repeat, Content-Length")
        self.send_header("Connection", "close")

    def do_OPTIONS(self):
        self.headers_for(204, 0)
        self.send_header("Access-Control-Allow-Methods", "GET, POST, PUT, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "*")
        self.end_headers()

    def do_GET(self):
        self.record_request()
        try:
            if self.path.startswith("/headers-slow"):
                time.sleep(1)
                data = b"late"
            elif self.path.startswith("/body-slow"):
                self.headers_for(200, 100000)
                self.end_headers()
                self.wfile.write(b"x")
                self.wfile.flush()
                time.sleep(1)
                self.wfile.write(b"y" * 99999)
                return
            elif self.path.startswith("/cut"):
                self.headers_for(200, 100)
                self.end_headers()
                self.wfile.write(b"abc")
                return
            else:
                data = bytes(n % 251 for n in range(300017))
            self.headers_for(200, len(data))
            self.send_header("X-Repeat", "one")
            self.send_header("X-Repeat", "two")
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError):
            pass

    def do_POST(self):
        self.record_request()
        try:
            if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
                data = bytearray()
                while True:
                    line = self.rfile.readline(128)
                    if not line:
                        return
                    length = int(line.split(b";", 1)[0].strip(), 16)
                    if length == 0:
                        break
                    if length > 1024 * 1024 or len(data) + length > 8 * 1024 * 1024:
                        raise ValueError("fixture upload exceeds budget")
                    data.extend(self.rfile.read(length))
                    self.rfile.read(2)
            else:
                length = int(self.headers.get("Content-Length", "0"))
                if length > 8 * 1024 * 1024:
                    raise ValueError("fixture upload exceeds budget")
                data = self.rfile.read(length)
            self.headers_for(201, len(data))
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError, ValueError):
            pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=pathlib.Path)
    args = parser.parse_args()
    folder = args.directory
    folder.mkdir(parents=True, exist_ok=True)
    Handler.request_log = folder / "requests.json"
    certificate = folder / "certificate.pem"
    key = folder / "key.pem"
    subprocess.run([
        "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
        "-nodes", "-keyout", str(key), "-out", str(certificate), "-days", "1", "-subj", "/CN=localhost",
        "-addext", "subjectAltName=DNS:localhost", "-addext", "basicConstraints=critical,CA:FALSE",
    ], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    plain = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    secure = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(certificate, key)
    secure.socket = context.wrap_socket(secure.socket, server_side=True)
    stop = threading.Event()
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    for server in [plain, secure]:
        threading.Thread(target=server.serve_forever, daemon=True).start()
    (folder / "fixture.json").write_text(json.dumps({
        "http": f"http://127.0.0.1:{plain.server_port}",
        "https": f"https://localhost:{secure.server_port}",
        "certificate": str(certificate),
    }))
    stop.wait()
    for server in [plain, secure]:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
