#!/usr/bin/env python3
"""HTTPS fixture for the Android wallet's Google Drive app-data protocol."""

import argparse
from datetime import datetime, timezone
from email import policy
from email.parser import BytesParser
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import ssl
from threading import Lock
from urllib.parse import parse_qs, urlsplit

TOKEN = "stem-drive-fixture-token"
BACKUP_MAGIC = (b"STEM-WALLET-BACKUP-1\n", b"STEM-WALLET-BACKUP-2\n", b"STEM-WALLET-PASSKEY-1\n")


def handler():
    records = []
    lock = Lock()

    class Handler(BaseHTTPRequestHandler):
        def send(self, status, body=b"", kind="application/json"):
            self.send_response(status)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if body:
                self.wfile.write(body)

        def authorized(self):
            if self.headers.get("Authorization") == f"Bearer {TOKEN}":
                return True
            self.send(401)
            return False

        def do_GET(self):
            if not self.authorized():
                return
            url = urlsplit(self.path)
            args = parse_qs(url.query)
            if url.path == "/drive/v3/files":
                query = args.get("q", [""])[0]
                if args.get("spaces") != ["appDataFolder"] or "key='stemWalletBackup' and value='1'" not in query:
                    self.send(400)
                    return
                digest = re.search(r"key='sha256' and value='([0-9a-f]{64})'", query)
                offset = int(args.get("pageToken", ["0"])[0])
                with lock:
                    sorted_records = list(reversed(records))
                if digest:
                    sorted_records = [entry for entry in sorted_records if sha256(entry[1]).hexdigest() == digest[1]]
                result = {"files": [metadata for metadata, _ in sorted_records[offset:offset + 1]]}
                if offset + 1 < len(sorted_records):
                    result["nextPageToken"] = str(offset + 1)
                self.send(200, json.dumps(result).encode())
                return
            match = re.fullmatch(r"/drive/v3/files/(backup-[0-9]+)", url.path)
            if match and args.get("alt") == ["media"]:
                with lock:
                    payload = next((data for item, data in records if item["id"] == match[1]), None)
                if payload is not None:
                    self.send(200, payload, "application/octet-stream")
                    return
            self.send(404)

        def do_POST(self):
            if not self.authorized():
                return
            if self.path != "/upload/drive/v3/files?uploadType=multipart&fields=id":
                self.send(404)
                return
            try:
                length = int(self.headers["Content-Length"])
                kind = self.headers["Content-Type"]
                if not 0 < length <= 5_000_000 or not kind.startswith("multipart/related; "):
                    raise ValueError()
                raw = self.rfile.read(length)
                message = BytesParser(policy=policy.default).parsebytes(f"Content-Type: {kind}\r\n\r\n".encode() + raw)
                manifest, media = tuple(message.iter_parts())
                meta = json.loads(manifest.get_content())
                payload = media.get_payload(decode=True)
                attrs = meta["appProperties"]
                if (meta["parents"] != ["appDataFolder"] or meta["mimeType"] != "application/octet-stream"
                        or attrs["stemWalletBackup"] != "1" or attrs["sha256"] != sha256(payload).hexdigest()
                        or not payload.startswith(BACKUP_MAGIC) or b"abandon " in payload
                        or b"Studio treasury" in payload or b"studio.example" in payload):
                    raise ValueError()
            except (TypeError, ValueError, KeyError):
                self.send(400)
                return
            with lock:
                identifier = f"backup-{len(records) + 1}"
                records.append(({"id": identifier, "createdTime": datetime.now(timezone.utc).isoformat(), "size": str(len(payload))}, payload))
            if identifier == "backup-1":
                self.send(503)
            else:
                self.send(200, json.dumps({"id": identifier}).encode())

    return Handler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--key", required=True)
    args = parser.parse_args()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(args.cert, args.key)
    with ThreadingHTTPServer(("127.0.0.1", args.port), handler()) as server:
        server.socket = context.wrap_socket(server.socket, server_side=True)
        print(f"Wallet Drive fixture listening on port {args.port}", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
