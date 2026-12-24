"""Ephemeral loopback bootstrap for the ordinary authenticated live tests.

The dedicated Android emulator reaches this listener as 10.0.2.2. No request
bodies, credentials or raw URLs are logged. No root privileges are required.
"""
import argparse
import base64
from contextlib import ExitStack
import hmac
import http.server
import json
import os
import select
import time

LIVE_PORT = 19857


def log(message):
    print("%s %s" % (time.strftime("%H:%M:%S"), message), flush=True)


class JsonHandler(http.server.BaseHTTPRequestHandler):
    server_version = "live-acceptance-fixture"
    sys_version = ""

    def log_message(self, fmt, *args):  # Request lines only; bodies are never logged.
        pass

    def reply(self, status, payload):
        body = json.dumps(payload, ensure_ascii=True, separators=(",", ":")).encode("ascii")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def dispatch(self, routes):
        started = time.monotonic()
        route = routes.get((self.command, self.path))
        if route is None:
            self.reply(404, {"error": "not found"})
            status = 404
        else:
            try:
                self.reply(200, route())
                status = 200
            except Exception as error:  # A fixed-path fixture error, not a credential.
                log("%s %s failed: %s" % (self.command, self.path, type(error).__name__))
                self.reply(500, {"error": type(error).__name__})
                status = 500
        log("Fixture request: %d %.1fs" % (status, time.monotonic() - started))


def current_code(secret):
    # RFC 6238, default MeshCentral authenticator settings. Keep the seed on the runner.
    key = base64.b32decode(secret + "=" * (-len(secret) % 8))
    digest = hmac.digest(key, (int(time.time()) // 30).to_bytes(8, "big"), "sha1")
    offset = digest[-1] & 15
    value = int.from_bytes(digest[offset:offset + 4], "big") & 0x7fffffff
    return {"code": f"{value % 1000000:06d}"}


def prepare_field(request, pipe):
    request.write(b"?")
    ready, _, _ = select.select([pipe], [], [], 5)
    return {"ready": bool(ready) and pipe.read(1) == b"R"}


def wait_for_field(pipe, timeout=8):
    ready, _, _ = select.select([pipe], [], [], timeout)
    return {"matched": bool(ready) and pipe.read(1) == b"M"}


def live_handler(config, desktop_pipes=None):
    if "access" in config:
        access = config["access"]
        seeds = access.pop("authenticators")
        routes = {
            ("GET", "/access"): lambda: access,
            ("GET", "/ordinary"): lambda: current_code(seeds["ordinary"]),
            ("GET", "/trusted"): lambda: current_code(seeds["trusted"]),
        }
        for name, (request, pipe) in (desktop_pipes or {}).items():
            os.set_blocking(pipe.fileno(), False)
            routes["GET", "/ready-" + name] = lambda req=request, pipe=pipe: prepare_field(req, pipe)
            routes["GET", "/" + name] = lambda pipe=pipe: wait_for_field(pipe)
    else:
        routes = {("GET", "/fixture"): lambda: config["liveFixture"]}

    class Handler(JsonHandler):
        def do_GET(self):
            self.dispatch(routes)
    return Handler



class ThreadingHttp(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--config", required=True)
    args = parser.parse_args()
    with open(args.config, encoding="utf-8") as handle:
        config = json.load(handle)
    # Keep the FIFO open before typing starts, even if delivery precedes the GET.
    with ExitStack() as stack:
        pipes = {}
        if "desktopDir" in config:
            for prefix in ("", "reference-"):
                for mode in ("desktop", "keys", "unicode"):
                    name = prefix + mode
                    path = os.path.join(config["desktopDir"], name)
                    request = os.path.join(config["desktopDir"], "ready-" + name)
                    pipes[name] = (stack.enter_context(open(request, "r+b", buffering=0)),
                                   stack.enter_context(open(path, "r+b", buffering=0)))
        with ThreadingHttp(("127.0.0.1", LIVE_PORT), live_handler(config, pipes)) as server:
            log("Fixture service listening on loopback")
            server.serve_forever()


if __name__ == "__main__":
    main()
