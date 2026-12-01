#!/usr/bin/env python3
"""An opaque mailbox relay for paired STEM Wallet devices."""

import argparse
from contextlib import contextmanager
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import sqlite3
import time

MESSAGE = re.compile(r"/v1/device-inbox/([0-9a-f]{32}|closure)")
PAIR = re.compile(r"/v1/pair/(join|inviter|joiner)")
TRANSFER = re.compile(r"/v1/transfer/(payload|receipt)")
BEARER = re.compile(r"Bearer ([A-Za-z0-9_-]{43})")
MAX_FRAME = 1024 * 1024 + 4096


@contextmanager
def open_database(path):
    database = sqlite3.connect(path, timeout=5)
    try:
        with database:
            yield database
    finally:
        database.close()


def relay_handler(path):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.0"

        def setup(self):
            super().setup()
            self.connection.settimeout(6)

        def response(self, status, payload=b"", content_type="application/octet-stream"):
            self.send_response(status)
            if payload:
                self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if payload:
                self.wfile.write(payload)

        def mailbox(self):
            bearer = BEARER.fullmatch(self.headers.get("Authorization", ""))
            if bearer is None:
                self.response(401)
                return None
            return sha256(bearer[1].encode("ascii")).digest()

        def slot(self):
            if match := PAIR.fullmatch(self.path):
                size = 91 if match[1] == "join" else 32
                return "pair", match[1], size, 630
            if match := MESSAGE.fullmatch(self.path):
                size, duration = (32, 2_592_030) if match[1] == "closure" else (MAX_FRAME, 86_430)
                return "inbox", match[1], size, duration
            if match := TRANSFER.fullmatch(self.path):
                size, duration = (MAX_FRAME, 630) if match[1] == "payload" else (32, 87_030)
                return "transfer", match[1], size, duration
            return None

        def do_GET(self):
            mailbox = self.mailbox()
            if mailbox is None:
                return
            now = int(time.time())
            with open_database(path) as database:
                if self.path == "/v1/device-inbox":
                    records = database.execute(
                        "SELECT slot, expires FROM frames WHERE mailbox=? AND kind='inbox' AND slot<>'closure' "
                        "AND hidden=0 AND expires>? ORDER BY expires, slot LIMIT 64", (mailbox, now),
                    ).fetchall()
                    payload = json.dumps([{"id": slot, "expires": expires} for slot, expires in records]).encode()
                    self.response(200, payload, "application/json")
                    return
                slot = self.slot()
                stored = database.execute(
                    "SELECT frame FROM frames WHERE mailbox=? AND kind=? AND slot=? AND expires>? AND hidden=0",
                    (mailbox, *slot[:2], now),
                ).fetchone() if slot else None
            self.response(404 if stored is None else 200, stored[0] if stored else b"")

        def do_PUT(self):
            mailbox = self.mailbox()
            slot = self.slot()
            if mailbox is None:
                return
            if slot is None:
                self.response(404)
                return
            kind, identifier, limit, lifetime = slot
            now = int(time.time())
            try:
                size = int(self.headers.get("Content-Length", ""))
                expires = int(self.headers.get("X-Expires-At", ""))
                if not 0 < size <= limit or not now < expires <= now + lifetime:
                    raise ValueError()
                if (kind == "pair" or identifier in ("closure", "receipt")) and size != limit:
                    raise ValueError()
            except ValueError:
                self.response(400)
                return
            data = self.rfile.read(size)
            if len(data) != size:
                self.response(400)
                return
            with open_database(path) as database:
                database.execute("BEGIN IMMEDIATE")
                database.execute("DELETE FROM frames WHERE expires<=?", (now,))
                old = database.execute(
                    "SELECT frame, expires FROM frames WHERE mailbox=? AND kind=? AND slot=?",
                    (mailbox, kind, identifier),
                ).fetchone()
                if old is not None:
                    status = 204 if old == (data, expires) else 409
                elif kind == "transfer" and identifier == "payload" and database.execute(
                        "SELECT 1 FROM frames WHERE mailbox=? AND kind='transfer' AND slot='receipt'", (mailbox,),
                ).fetchone():
                    status = 409
                elif database.execute("SELECT count(*) FROM frames WHERE mailbox=?", (mailbox,)).fetchone()[0] >= 64:
                    status = 429
                elif database.execute("SELECT count(*) FROM frames").fetchone()[0] >= 4096:
                    status = 503
                else:
                    database.execute(
                        "INSERT INTO frames (mailbox, kind, slot, frame, expires) VALUES (?, ?, ?, ?, ?)",
                        (mailbox, kind, identifier, data, expires),
                    )
                    if kind == "transfer" and identifier == "receipt":
                        database.execute("UPDATE frames SET hidden=1 WHERE mailbox=? AND kind='transfer' AND slot='payload'", (mailbox,))
                    status = 204
            self.response(status)

        def do_DELETE(self):
            mailbox = self.mailbox()
            if mailbox is None:
                return
            match = MESSAGE.fullmatch(self.path)
            if match is None or match[1] == "closure":
                self.response(404)
                return
            with open_database(path) as database:
                database.execute("UPDATE frames SET hidden=1 WHERE mailbox=? AND kind='inbox' AND slot=?", (mailbox, match[1]))
            self.response(204)

    return Handler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database", required=True)
    parser.add_argument("--listen", default="127.0.0.1")
    parser.add_argument("--port", default=9794, type=int)
    parser.add_argument("--cert")
    parser.add_argument("--key")
    options = parser.parse_args()
    if bool(options.cert) != bool(options.key):
        parser.error("Supply both --cert and --key.")
    with open_database(options.database) as database:
        database.execute("PRAGMA journal_mode=WAL")
        database.execute(
            "CREATE TABLE IF NOT EXISTS frames (mailbox BLOB, kind TEXT, slot TEXT, frame BLOB, "
            "expires INTEGER, hidden INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mailbox, kind, slot))"
        )
        database.execute("CREATE INDEX IF NOT EXISTS expiring_frames ON frames(expires)")
    with ThreadingHTTPServer((options.listen, options.port), relay_handler(options.database)) as server:
        if options.cert:
            import ssl

            tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.load_cert_chain(options.cert, options.key)
            server.socket = tls.wrap_socket(server.socket, server_side=True)
        print(f"STEM Wallet relay listening on {server.server_address[0]}:{server.server_address[1]}", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
