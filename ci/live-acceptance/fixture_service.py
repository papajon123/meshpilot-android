"""Ephemeral loopback bootstrap for the ordinary authenticated live tests.

The dedicated Android emulator reaches this listener as 10.0.2.2. No request
bodies, credentials or raw URLs are logged. No root privileges are required.
"""
import argparse
import http.server
import json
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


def live_handler(bootstrap):
    class Handler(JsonHandler):
        def do_GET(self):
            self.dispatch({("GET", "/fixture"): lambda: bootstrap})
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
    with ThreadingHttp(("127.0.0.1", LIVE_PORT), live_handler(config["liveFixture"])) as server:
        log("Fixture service listening on loopback")
        server.serve_forever()


if __name__ == "__main__":
    main()
