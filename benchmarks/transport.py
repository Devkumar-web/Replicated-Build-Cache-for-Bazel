"""Loopback HTTP meter for trusted benchmark services. Count payload bytes in both directions."""
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Lock, Thread
from urllib.parse import urlsplit


@contextmanager
def meter(endpoint):
    upstream = urlsplit(endpoint)
    if upstream.scheme != "http" or upstream.path not in ("", "/"):
        raise ValueError("Use an HTTP endpoint or an SSH-forwarded loopback URL")
    counts = dict(upload=0, download=0)
    callbacks = []
    failures = []
    lock = Lock()

    class Relay(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        disable_nagle_algorithm = True
        def log_message(self, *args):
            pass

        def forward(self):
            if self.command == "GET" and "/cas/" in self.path:
                with lock:
                    if callbacks:
                        try:
                            callbacks.pop()()
                        except Exception as error:
                            failures.append(error)
                    if failures:
                        self.send_error(503, "Outage hook failed")
                        return
            data = bytearray()
            if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
                while True:
                    size = int(self.rfile.readline().split(b";")[0].strip(), 16)
                    if not size:
                        while self.rfile.readline().strip():
                            pass
                        break
                    data.extend(self.rfile.read(size))
                    self.rfile.read(2)
            else:
                data.extend(self.rfile.read(int(self.headers.get("Content-Length", 0))))
            conn = HTTPConnection(upstream.hostname, upstream.port, timeout=60)
            try:
                conn.request(self.command, self.path, body=bytes(data) if self.command=="PUT" else None,
                             headers={"Content-Type":"application/octet-stream"})
                resp = conn.getresponse()
                payload = resp.read()
                with lock:
                    counts["upload"] += len(data)
                    counts["download"] += len(payload)
                self.send_response(resp.status)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            finally:
                conn.close()

        do_GET = do_PUT = forward

    with ThreadingHTTPServer(("127.0.0.1",0),Relay) as server:
        thread = Thread(target=server.serve_forever,daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}", counts, callbacks
            if failures:
                raise RuntimeError("Outage injection failed") from failures[0]
        finally:
            server.shutdown()
            thread.join()
