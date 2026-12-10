"""Loopback fixture for native and browser net conformance tests."""
import argparse
import base64
import hashlib
import http.server
import json
import pathlib
import signal
import ssl
import struct
import subprocess
import threading
import time
import urllib.parse


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    requests = {}
    requests_lock = threading.Lock()
    request_log = None
    details_log = None
    request_details = []
    uploads = {}
    next_upload = 0
    upload_lock = threading.Lock()

    def record_request(self):
        with self.requests_lock:
            key = self.command + " " + self.path
            self.requests[key] = self.requests.get(key, 0) + 1
            pending = self.request_log.with_suffix(".tmp")
            pending.write_text(json.dumps(self.requests))
            pending.replace(self.request_log)
            self.request_details.append({"method": self.command, "path": self.path,
                                         "range": self.headers.get("Range"), "ifRange": self.headers.get("If-Range"),
                                         "uploadOffset": self.headers.get("Upload-Offset")})
            pending = self.details_log.with_suffix(".tmp")
            pending.write_text(json.dumps(self.request_details))
            pending.replace(self.details_log)

    def log_message(self, *_):
        pass

    def headers_for(self, status, length):
        self.send_response(status)
        self.send_header("Content-Length", str(length))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Expose-Headers", "X-Repeat, X-Header-Echo, X-Header-Invalid, Content-Length, Content-Range, ETag, Content-Encoding, Tus-Version, Tus-Extension, Tus-Max-Size, Tus-Resumable, Upload-Length, Upload-Offset, Upload-Metadata, Location")
        self.send_header("Connection", "close")

    def do_OPTIONS(self):
        self.record_request()
        self.headers_for(204, 0)
        self.send_header("Access-Control-Allow-Methods", "GET, HEAD, POST, PATCH, PUT, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "*")
        if self.path.startswith("/upload/"):
            self.send_header("Tus-Version", "1.0.0")
            self.send_header("Tus-Extension", "creation,expiration")
            self.send_header("Tus-Max-Size", "8000000")
        self.end_headers()

    def do_GET(self):
        self.record_request()
        try:
            if self.path.startswith("/header-echo"):
                # HTTP parser preserves arbitrary field bytes as Latin-1 code points.
                value = self.headers.get("X-Wire-Echo", "")
                data = value.encode("latin-1")
                self.headers_for(200, len(data))
                self.send_header("X-Header-Echo", value)
                self.send_header("X-Header-Invalid", "\xc3(")
                self.end_headers()
                self.wfile.write(data)
                return
            if self.path.startswith("/ws/"):
                self.websocket()
                return
            if self.path.startswith("/download/"):
                self.download()
                return
            if self.path.startswith("/upload/"):
                with self.upload_lock:
                    resource = self.uploads.get(self.path)
                    data = bytes(resource["data"]) if resource else b""
                self.headers_for(200 if resource else 404, len(data))
                self.end_headers()
                self.wfile.write(data)
                return
            if self.path.startswith("/redirect/"):
                self.headers_for(307, 0)
                self.send_header("Location", "/redirect-target" + self.path.removeprefix("/redirect"))
                self.end_headers()
                return
            if self.path.startswith("/not-modified"):
                self.headers_for(304, 0)
                self.end_headers()
                return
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
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError, EOFError, TimeoutError):
            pass

    def websocket(self):
        mode = urllib.parse.urlsplit(self.path).path.removeprefix("/ws/")
        self.close_connection = True
        self.connection.settimeout(4)
        if mode == "slow-open":
            time.sleep(0.5)
        if mode == "denied":
            self.headers_for(403, 0)
            self.end_headers()
            return
        key = self.headers["Sec-WebSocket-Key"]
        accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        self.send_response(101)
        self.send_header("Connection", "Upgrade")
        self.send_header("Upgrade", "websocket")
        self.send_header("Sec-WebSocket-Accept", accept)
        protocols = self.headers.get("Sec-WebSocket-Protocol", "").split(",")
        if "chat" in [p.strip() for p in protocols]:
            self.send_header("Sec-WebSocket-Protocol", "chat")
        self.send_header("X-Fixture-Header", self.headers.get("X-Custom", "none"))
        self.end_headers()
        self.wfile.flush()

        def exact(count):
            data = self.rfile.read(count)
            if len(data) != count:
                raise EOFError()
            return data

        def frame(opcode, payload):
            length = len(payload)
            head = bytes([0x80 | opcode])
            head += bytes([length]) if length < 126 else bytes([126]) + struct.pack("!H", length) if length < 65536 else bytes([127]) + struct.pack("!Q", length)
            self.wfile.write(head + payload)
            self.wfile.flush()

        if mode in {"peer-close", "fail"}:
            frame(1, "prefix 🌸".encode())
            if mode == "fail":
                return
            frame(2, b"")
            frame(8, struct.pack("!H", 1000) + b"bye")
        elif mode == "big":
            frame(2, b"x" * 512)
        elif mode == "flood":
            for _ in range(20):
                frame(1, b"queued")
        while True:
            first, second = exact(2)
            if not first & 0x80 or not second & 0x80:
                raise ValueError("Fixture expects masked, complete client frames")
            size = second & 127
            if size == 126:
                size = struct.unpack("!H", exact(2))[0]
            elif size == 127:
                size = struct.unpack("!Q", exact(8))[0]
            if size > 1024 * 1024:
                raise ValueError("Fixture frame exceeds budget")
            mask = exact(4)
            payload = bytes(byte ^ mask[i % 4] for i, byte in enumerate(exact(size)))
            opcode = first & 15
            if opcode == 8:
                if mode == "no-close":
                    time.sleep(0.5)
                elif mode != "peer-close":
                    frame(8, payload)
                return
            if opcode in {1, 2}:
                frame(opcode, payload)
            elif opcode == 9:
                frame(10, payload)

    def download(self):
        parsed = urllib.parse.urlsplit(self.path)
        mode = parsed.path.removeprefix("/download/")
        ordinal = self.requests["GET " + self.path]
        if mode == "moved":
            entity = "entity-a" if ordinal == 1 else "entity-b"
            self.headers_for(302, 0)
            self.send_header("Location", "/download/" + entity + "?" + parsed.query)
            self.end_headers()
            return
        changed = mode == "changed" and ordinal > 1 or mode == "entity-b"
        payload = bytes((n * 13 + (17 if changed else 7)) % 251 for n in range(300017))
        if mode == "empty":
            payload = b""
        etag = '"stable"' if mode.startswith("entity-") else '"two"' if changed else '"one"'
        if mode == "noetag":
            etag = None
        if mode == "denied" and ordinal > 1:
            self.headers_for(403, 0)
            self.end_headers()
            return
        requested = self.headers.get("Range", "bytes=0-")
        start = int(requested.removeprefix("bytes=").removesuffix("-"))
        if self.headers.get("If-Range") and self.headers.get("If-Range") != etag or mode == "ignore":
            start = 0
            ranged = False
        else:
            ranged = True
        if start >= len(payload) and ranged:
            self.headers_for(416, 0)
            self.send_header("Content-Range", f"bytes */{len(payload)}")
            if etag:
                self.send_header("ETag", etag)
            self.end_headers()
            return
        if mode == "wrong" and ordinal > 1 or mode == "bad-first":
            start += 1
        end = min(start + 39999, len(payload) - 1) if mode == "segments" else len(payload) - 1
        data = payload[start:end + 1]
        self.headers_for(206 if ranged else 200, len(data))
        if ranged:
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
        if etag:
            self.send_header("ETag", etag)
        self.end_headers()
        drop = ordinal == 1 and mode not in {"segments", "empty", "bad-first", "entity-b"}
        if drop:
            self.wfile.write(data[:60001])
            self.wfile.flush()
            time.sleep(1 if mode == "slow" else 0.2)
            if mode != "slow":
                return
            data = data[60001:]
        self.wfile.write(data)

    def do_POST(self):
        self.record_request()
        try:
            if self.path.startswith("/early-upload-close"):
                # Deliberately leave the upload unread and send no response. This may
                # produce EPIPE/SIGPIPE in a writer; it must remain a transport error.
                self.close_connection = True
                return
            if self.path.startswith("/upload/"):
                self.create_upload()
                return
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
            if self.path.startswith("/redirect/"):
                self.headers_for(307, 0)
                self.send_header("Location", "/redirect-target" + self.path.removeprefix("/redirect"))
                self.end_headers()
                return
            self.headers_for(201, len(data))
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError, ValueError):
            pass

    def create_upload(self):
        parsed = urllib.parse.urlsplit(self.path)
        mode = parsed.path.removeprefix("/upload/")
        with self.upload_lock:
            Handler.next_upload += 1
            number = Handler.next_upload
            target = f"/upload/{mode}/resource-{number}?{parsed.query}"
            self.uploads[target] = {"mode": mode, "length": int(self.headers["Upload-Length"]),
                                    "metadata": self.headers["Upload-Metadata"], "data": bytearray(), "patches": 0,
                                    "expire": mode == "expired" and self.requests["POST " + self.path] == 1}
        self.headers_for(201, 0)
        self.send_header("Tus-Resumable", "1.0.0")
        # Exercise relative resolution, including a parent segment.
        location = f"./{mode}/unused/../resource-{number}?{parsed.query}"
        if mode == "foreign":
            location = "http://localhost:1/should-not-receive-file"
        self.send_header("Location", location)
        self.end_headers()

    def do_HEAD(self):
        self.record_request()
        with self.upload_lock:
            resource = self.uploads.get(self.path)
            if resource is None:
                self.headers_for(404, 0)
            elif resource["expire"] and resource["patches"] == 1:
                del self.uploads[self.path]
                self.headers_for(410, 0)
            else:
                self.headers_for(200, 0)
                self.send_header("Tus-Resumable", "1.0.0")
                self.send_header("Upload-Offset", str(len(resource["data"])))
                self.send_header("Upload-Length", str(resource["length"]))
                metadata = "nativekit_sha256 invalid" if resource["mode"] == "bad-metadata" else resource["metadata"]
                self.send_header("Upload-Metadata", metadata)
        self.end_headers()

    def do_PATCH(self):
        self.record_request()
        try:
            with self.upload_lock:
                resource = self.uploads.get(self.path)
                if resource is None:
                    self.headers_for(404, 0); self.end_headers(); return
                if self.headers.get("Tus-Resumable") != "1.0.0" or self.headers.get("Content-Type") != "application/offset+octet-stream":
                    self.headers_for(400, 0); self.end_headers(); return
                resource["patches"] += 1
                ordinal = resource["patches"]
                if int(self.headers["Upload-Offset"]) != len(resource["data"]) or resource["mode"] == "conflict" and ordinal == 1:
                    # Preserve the 409 response on TCP: closing with unread request bytes
                    # can reset the connection and discard the response before the peer
                    # sees it. Abrupt transport failure is tested separately.
                    length = int(self.headers.get("Content-Length", "0"))
                    if not 0 <= length <= 16 * 1024 * 1024:
                        raise ValueError("fixture upload exceeds budget")
                    self.rfile.read(length)
                    self.headers_for(409, 0); self.end_headers(); return
                length = int(self.headers.get("Content-Length", "0"))
                if length > 16 * 1024 * 1024 or len(resource["data"]) + length > resource["length"]:
                    self.headers_for(413, 0); self.end_headers(); return
                cut = (resource["mode"] == "cut" or resource["expire"]) and ordinal == 1
                data = self.rfile.read(min(length, 60001) if cut else length)
                resource["data"].extend(data)
                end = len(resource["data"])
            if cut:
                # Persist an intra-chunk prefix, then disconnect without acknowledgement.
                self.close_connection = True
                return
            self.headers_for(204, 0)
            self.send_header("Tus-Resumable", "1.0.0")
            self.send_header("Upload-Offset", str(end + 1 if resource["mode"] == "bad-offset" else end))
            self.end_headers()
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError, ValueError):
            pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=pathlib.Path)
    args = parser.parse_args()
    folder = args.directory
    folder.mkdir(parents=True, exist_ok=True)
    Handler.request_log = folder / "requests.json"
    Handler.details_log = folder / "request-details.json"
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
