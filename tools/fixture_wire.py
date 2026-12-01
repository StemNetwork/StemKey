"""Strand fixtures and the Jolteon client framing used by the devnet tools."""

import json
import socket
import struct

from bridge_localnet import binary, hex_bytes, le

SUBMIT, STATUS, FINALITY, HEADER, HANDOFF, QUERY = 20, 21, 22, 23, 24, 25


def native_script(lock):
    args = binary(lock["args"])
    address = {"data": 0, "type": 1}[lock["hash_type"]]
    return binary(lock["code_hash"]) + bytes([address]) + le(len(args), 4) + args


def cell(capacity, lock, data=b"", types=()):
    scripts = sorted(map(native_script, types))
    items = le(len(scripts), 4) + b"".join(scripts) if scripts else b""
    return hex_bytes(bytes([bool(scripts)]) + le(capacity, 8) + native_script(lock)
                     + items + le(len(data), 4) + data)


def varint(value):
    result = bytearray()
    while value > 127:
        result.append((value & 127) | 128)
        value >>= 7
    result.append(value)
    return bytes(result)


def _read_compact_u64(data, offset):
    value = 0
    for index, byte in enumerate(data[offset:offset + 10]):
        value |= (byte & 127) << (7 * index)
        if byte < 128:
            end = offset + index + 1
            if value >= 1 << 64 or data[offset:end] != varint(value):
                break
            return value, end
    raise ValueError("invalid Strand CompactUint64")


def receipt_protocol_result(data):
    """Read the optional Bytes field from the canonical Strand Receipt."""
    if not data or data[0] not in (0, 1):
        raise ValueError("invalid Strand Receipt flags")
    _, offset = _read_compact_u64(data, 1)  # Fee
    _, offset = _read_compact_u64(data, offset)  # Cycles
    if data[0] == 0 and offset == len(data):
        return b""
    if data[0] == 1 and offset + 4 < len(data):
        length = int.from_bytes(data[offset:offset + 4], "little")
        result = data[offset + 4:]
        if length == len(result):
            return result
    raise ValueError("invalid Strand Receipt protocol result")


def rpc(port, method, body=b""):
    frame = b"\x08" + varint(0xffffffff) + b"\x10" + varint(method)
    if body:
        frame += b"\x1a" + varint(len(body)) + body
    with socket.create_connection(("127.0.0.1", port), timeout=4) as conn:
        conn.sendall(struct.pack(">I", len(frame)) + frame)
        with conn.makefile("rb") as response:
            length = struct.unpack(">I", response.read(4))[0]
            return json.loads(response.read(length))
