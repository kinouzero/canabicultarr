"""Loopback HTTPS fixture shared by the native client acceptance tests."""

import json
import ssl
import subprocess
import sys
import threading
import time
from collections import deque
from contextlib import contextmanager
from http.client import HTTPConnection
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote
from urllib.request import HTTPCookieProcessor, HTTPSHandler, ProxyHandler, Request, build_opener


def exchange(method, path, body, headers):
    upstream = HTTPConnection("127.0.0.1", 8420, timeout=10)
    try:
        upstream.request(method, path, body, headers)
        response = upstream.getresponse()
        allowed = ("content-type", "set-cookie", "etag", "content-range", "retry-after")
        forwarded = [(name, value) for name, value in response.getheaders() if name.lower() in allowed]
        return response.status, forwarded, response.read()
    finally:
        upstream.close()


class Gateway(BaseHTTPRequestHandler):
    """Inject faults at the HTTP boundary without changing the app."""

    timeout = 20

    def log_message(self, *_):
        pass  # Native requests can contain credentials.

    def forward(self):
        if self.server.offline:
            return
        if not self.path.startswith("/api/v1/"):
            return self.send_error(404)
        length = self.headers.get("Content-Length", "0")
        if not length.isdecimal() or len(length) > 7 or int(length) > 1048576:
            return self.send_error(413)
        body = self.rfile.read(int(length))
        allowed = ("Host", "Authorization", "Content-Type", "Accept", "Cookie", "X-XSRF-TOKEN",
                   "Accept-Encoding", "Range", "If-Range")
        headers = {key: self.headers[key] for key in allowed if key in self.headers}
        headers["X-Forwarded-Proto"] = "https"
        status, forwarded, result = self.server.exchange(self.command, self.path, body, headers)
        if self.command == "POST" and "/offline-stock/" in self.path:
            self.server.writes.append((json.loads(body)["request_id"], status))
            if self.server.lose_receipt and 200 <= status < 300:
                self.server.lose_receipt = False
                return
        if self.command == "POST" and "/offline-attachments/" in self.path and 200 <= status < 300:
            self.server.uploads.append(json.loads(result)["data"]["id"])
            if self.server.lose_upload:
                self.server.lose_upload = False
                return
        if self.path == "/api/v1/native/workspace":
            if status == 429:
                self.server.workspace_retry = next(
                    (int(value) for name, value in forwarded if name.lower() == "retry-after" and value.isdecimal()), None
                )
            else:
                self.server.workspace_calls.append(time.monotonic())
        self.send_response(status)
        for key, value in forwarded:
            self.send_header(key, value)
        self.send_header("Content-Length", str(len(result)))
        # Each response ends the connection. Android may otherwise reuse it for the next POST.
        self.send_header("Connection", "close")
        self.end_headers()
        if self.command == "GET" and "/offline-files/" in self.path:
            self.server.downloads.append((headers.get("Range"), headers.get("If-Range"), status))
            if self.server.partial_download and status == 200:
                return self.server.partial_download(self.wfile, result)
        self.wfile.write(result)

    do_GET = do_POST = do_DELETE = forward


@contextmanager
def gateway(cert, key, container=None):
    def relay(method, path, body, headers):
        # Only the metadata is JSON. Multipart requests and downloads must keep their original bytes.
        response = subprocess.check_output(
            ["docker", "exec", "-i", "-u", "www-data", container, "python3", "-I", "/tmp/docker_gateway.py"],
            input=json.dumps([method, path, headers]).encode() + b"\n" + body, timeout=15,
        )
        metadata, result = response.split(b"\n", 1)
        status, forwarded = json.loads(metadata)
        return status, forwarded, result

    with ThreadingHTTPServer(("127.0.0.1", 0 if container else 18443), Gateway) as server:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert, key)
        # Defer the handshake to the request thread so idle mobile connections cannot block accept().
        server.socket = tls.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
        server.offline = server.lose_receipt = False
        server.writes = []
        server.workspace_calls = deque(maxlen=90)
        server.lose_upload = False
        server.partial_download = None
        server.uploads = []
        server.downloads = []
        server.exchange = relay if container else exchange
        server.origin = f"https://127.0.0.1:{server.server_port}"
        server.cert = cert
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            yield server
        finally:
            server.shutdown()


def web_account(server, credentials):
    cookies = CookieJar()
    browser = build_opener(ProxyHandler({}), HTTPCookieProcessor(cookies), HTTPSHandler(
        context=ssl.create_default_context(cafile=server.cert)))

    def send(method, route, payload=None):
        headers = {"Accept": "application/json", "Content-Type": "application/json"}
        for cookie in cookies:
            if cookie.name == "XSRF-TOKEN":
                headers["X-XSRF-TOKEN"] = unquote(cookie.value)
        request = Request(server.origin + "/api/v1/" + route, method=method, headers=headers,
                          data=json.dumps(payload).encode() if payload is not None else None)
        with browser.open(request, timeout=10) as response:
            if response.status != 204:
                return json.load(response)["data"]

    send("GET", "auth/csrf")
    send("POST", "auth/login", credentials)
    return send


if __name__ == "__main__":
    method, path, headers = json.loads(sys.stdin.buffer.readline())
    status, forwarded, result = exchange(method, path, sys.stdin.buffer.read(), headers)
    sys.stdout.buffer.write(json.dumps([status, forwarded]).encode() + b"\n" + result)
