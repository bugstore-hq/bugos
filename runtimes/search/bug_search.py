# SPDX-License-Identifier: Apache-2.0
"""Starts SearXNG for Bug on this device.

    python bug_search.py <port> <token>

It listens on 127.0.0.1 only, and only answers under /<token>/, so another app on the phone that finds the
port still cannot use it. It prints "READY <port>" once it can answer, and stops when its parent goes away
(stdin closes) or when nobody has asked it anything for BUG_SEARCH_IDLE seconds.
"""
import os, secrets, sys, threading, time


def main():
    port, token = int(sys.argv[1]), sys.argv[2]
    if len(token) < 16:
        raise SystemExit("the token is too short")
    here = os.path.dirname(os.path.abspath(__file__))
    os.environ.setdefault("SEARXNG_SETTINGS_PATH", os.path.join(here, "settings.yml"))
    os.environ["SEARXNG_SECRET"] = secrets.token_hex(32)
    started = time.monotonic()

    import logging
    logging.getLogger("werkzeug").setLevel(logging.ERROR)
    from werkzeug.serving import make_server
    import searx.webapp as webapp

    prefix = "/" + token
    last = [time.monotonic()]

    def gate(environ, start_response):
        path = environ.get("PATH_INFO", "")
        if not (path == prefix or path.startswith(prefix + "/")):
            start_response("404 Not Found", [("Content-Length", "0")])
            return [b""]
        last[0] = time.monotonic()
        rest = path[len(prefix):] or "/"
        if rest == "/healthz":
            start_response("200 OK", [("Content-Type", "text/plain"), ("Content-Length", "2")])
            return [b"ok"]
        environ["PATH_INFO"], environ["SCRIPT_NAME"] = rest, prefix
        environ.setdefault("HTTP_X_REAL_IP", "127.0.0.1")
        return webapp.app(environ, start_response)

    server = make_server("127.0.0.1", port, gate, threaded=True)

    def watch_parent():
        try:
            while sys.stdin.buffer.read(4096):
                pass
        except Exception:
            pass
        os._exit(0)

    def watch_idle(limit):
        while True:
            time.sleep(15)
            if time.monotonic() - last[0] > limit:
                os._exit(0)

    if os.environ.get("BUG_SEARCH_WATCH_STDIN", "1") == "1":
        threading.Thread(target=watch_parent, daemon=True).start()
    idle = int(os.environ.get("BUG_SEARCH_IDLE", "0"))
    if idle > 0:
        threading.Thread(target=watch_idle, args=(idle,), daemon=True).start()
    print(f"READY {server.server_port} {time.monotonic() - started:.1f}s", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
