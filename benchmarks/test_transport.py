"""Regression tests for HTTP framing and outage callbacks on the measurement path."""
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from unittest import TestCase, main
from urllib.parse import urlsplit

from transport import meter


class PayloadMeterTest(TestCase):
    def test_chunked_upload_and_callback(self):
        payload = b"sample-object"
        received = []

        class Store(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_PUT(self):
                received.append(self.rfile.read(int(self.headers["Content-Length"])))
                self.send_response(204)
                self.end_headers()

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

        with ThreadingHTTPServer(("127.0.0.1", 0), Store) as store:
            thread = Thread(target=store.serve_forever, daemon=True)
            thread.start()
            try:
                with meter(f"http://127.0.0.1:{store.server_port}") as (url, counts, hooks):
                    conn = HTTPConnection("127.0.0.1", urlsplit(url).port, timeout=3)
                    try:
                        conn.request("PUT", "/cas/sample", iter([payload[:1], payload[1:]]), encode_chunked=True)
                        response = conn.getresponse()
                        self.assertEqual((response.version, response.status, response.read()), (11, 204, b""))
                        ran = []
                        hooks.append(lambda: ran.append(True))
                        for _ in range(2):
                            conn.request("GET", "/cas/sample")
                            self.assertEqual(conn.getresponse().read(), payload)
                        self.assertEqual(ran, [True])
                        self.assertEqual(received, [payload])
                        self.assertEqual(counts, dict(upload=len(payload), download=2*len(payload)))
                    finally:
                        conn.close()
            finally:
                store.shutdown()
                thread.join()


if __name__ == "__main__":
    main()
