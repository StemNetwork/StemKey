#!/usr/bin/env python3
"""Serve the browser wallet's STEM proof and submission calls over HTTP."""

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import socket
import struct
from threading import BoundedSemaphore


MAX_PACKET = 24 * 1024 * 1024
MAX_REQUEST = 128 * 1024


def varint(value):
    output = bytearray()
    while value > 127:
        output.append((value & 127) | 128)
        value >>= 7
    output.append(value)
    return bytes(output)


def request_node(node, kind, data):
    frame = b"\x08" + varint(0xFFFFFFFF) + b"\x10" + varint(kind)
    if data:
        frame += b"\x1a" + varint(len(data)) + data
    with socket.create_connection(node, timeout=10) as connection:
        connection.sendall(struct.pack(">I", len(frame)) + frame)
        with connection.makefile("rb") as reply:
            prefix = reply.read(4)
            if len(prefix) != 4:
                raise OSError("Truncated node response")
            length, = struct.unpack(">I", prefix)
            if not 1 <= length <= MAX_PACKET:
                raise OSError("Invalid node response length")
            data = reply.read(length)
            if len(data) != length:
                raise OSError("Truncated node response")
    result = json.loads(data)
    if not isinstance(result, dict):
        raise OSError("Invalid node response")
    return result


def hex_bytes(value, minimum, maximum=None):
    maximum = minimum if maximum is None else maximum
    if (not isinstance(value, str) or not re.fullmatch(r"0x(?:[0-9a-f]{2})*", value)
            or not minimum <= (len(value) - 2) // 2 <= maximum):
        raise ValueError("Invalid binary parameter")
    return bytes.fromhex(value[2:])


def uint(value, maximum=2**53 - 1):
    if type(value) is not int or not 0 <= value <= maximum:
        raise ValueError("Invalid numeric parameter")
    return value


def query(path, data=b"", height=0, prove=False):
    return 25, json.dumps({"path": path, "data": "0x" + data.hex(),
                           "height": height, "prove": prove}).encode()


def to_node(method, params):
    match method, params:
        case "stem_network", []:
            return query("/stem/wallet-network")
        case "stem_walletCells", [network, genesis, lock]:
            return 27, b"\x00" + hex_bytes(network, 32) + hex_bytes(genesis, 32) + hex_bytes(lock, 32)
        case "stem_cellProofs", [points, height] if isinstance(points, list) and 1 <= len(points) <= 12:
            unique = [hex_bytes(point, 36) for point in points]
            if len(set(unique)) != len(unique):
                raise ValueError("Repeated Cell outpoint")
            return query("/stem/cells", b"".join(unique), uint(height), True)
        case "stem_finality", [height]:
            return 22, struct.pack("<Q", uint(height))
        case "stem_handoff", [epoch]:
            return 24, struct.pack("<Q", uint(epoch))
        case "stem_walletExecution", [network, genesis, first, last, transaction]:
            first, last = uint(first), uint(last)
            if not 0 < first <= last <= first + 255:
                raise ValueError("Invalid execution scan range")
            return 28, (hex_bytes(network, 32) + hex_bytes(genesis, 32) + struct.pack("<QQ", first, last)
                        + hex_bytes(transaction, 32))
        case "stem_executionProof", [height, index]:
            return query("/stem/execution", struct.pack("<I", uint(index, 2**32 - 1)), uint(height), True)
        case "stem_submit", [transaction]:
            return 20, hex_bytes(transaction, 1, 64 * 1024 - 1024)
    raise ValueError("Unsupported STEM wallet method or parameters")


class Gateway(ThreadingHTTPServer):
    def __init__(self, listen, node):
        self.node = node
        self.slots = BoundedSemaphore(16)
        super().__init__(listen, Handler)


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        self.request.settimeout(15)
        super().setup()

    def respond(self, status, body):
        data = json.dumps(body, separators=(",", ":")).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        if self.path != "/wallet":
            self.respond(404, {"error": "Unknown wallet endpoint"})
            return
        if self.headers.get_content_type() != "application/json":
            self.respond(415, {"error": "Use application/json"})
            return
        if not self.server.slots.acquire(blocking=False):
            self.respond(503, {"error": "Wallet service is busy"})
            return
        try:
            self.exchange()
        finally:
            self.server.slots.release()

    def exchange(self):
        identifier = None
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= MAX_REQUEST:
                self.respond(413, {"error": "Invalid wallet request length"})
                return
            packet = json.loads(self.rfile.read(length))
            if not isinstance(packet, dict) or packet.get("jsonrpc") != "2.0" or type(packet.get("id")) is not int:
                raise ValueError("Invalid wallet request")
            identifier = uint(packet["id"])
            kind, data = to_node(packet.get("method"), packet.get("params"))
        except (ValueError, TimeoutError):
            self.rpc_error(identifier, -32602, "Invalid STEM wallet request")
            return
        try:
            reply = request_node(self.server.node, kind, data)
        except (OSError, ValueError):
            self.rpc_error(identifier, -32001, "STEM node is unavailable")
            return
        if "error" in reply:
            busy = str(reply["error"]).startswith("Wallet readers are busy")
            self.rpc_error(identifier, -32003 if busy else -32002, "STEM node is busy" if busy else "STEM node rejected the request")
            return
        self.respond(200, {"jsonrpc": "2.0", "id": identifier, "result": reply})

    def rpc_error(self, identifier, code, message):
        self.respond(200, {"jsonrpc": "2.0", "id": identifier, "error": {"code": code, "message": message}})

    def log_message(self, *_):
        pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", required=True, type=int, help="local HTTP port behind an HTTPS reverse proxy")
    parser.add_argument("--node-host", default="127.0.0.1")
    parser.add_argument("--node-port", required=True, type=int)
    args = parser.parse_args()
    with Gateway(("127.0.0.1", args.port), (args.node_host, args.node_port)) as gateway:
        gateway.serve_forever()


if __name__ == "__main__":
    main()
