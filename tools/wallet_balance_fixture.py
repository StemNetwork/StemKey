#!/usr/bin/env python3
"""Serve deterministic loopback balance snapshots and CKB receipt status."""

import argparse
import json
import socketserver
import struct
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from time import sleep

from bridge_localnet import SIGHASH_CODE, binary, ckb_hash, hex_bytes, le, point, script, script_hash
from fixture_wire import cell, varint

CKB = 100_000_000
GENESIS = "0x" + "01" * 32
ZERO = "0x" + "00" * 32
WALLET_OWNER = "0x196f6c1f21f7dbf0df814539b840059facbafc24"
ASSET = {"code_hash": "0x" + "ab" * 32, "hash_type": "type", "args": "0x" + "cd" * 32}


def sample_hash(byte):
    return hex_bytes(bytes([byte]) * 32)


def payment_asset_bridge(wrapped_code=sample_hash(20)):
    committee = le(0, 8) + le(1, 8) + bytes([0x66]) * 32 + le(1, 8)
    roster = ckb_hash(b"Stem Jolteon checkpoint roster\0" + committee)
    checkpoint_code, checkpoint_id = bytes([11]) * 32, bytes([12]) * 32

    def vault(tag):
        return script(sample_hash(13), hex_bytes(bytes([tag]) * 32 + checkpoint_code +
                                                checkpoint_id + bytes([1]) * 32 + bytes([2]) * 32), "data2")

    checkpoint = script(hex_bytes(checkpoint_code), hex_bytes(checkpoint_id + bytes([2]) * 32 +
                                                              bytes([1]) * 32 + bytes([4]) * 32 + roster), "data2")
    tokens = [
        dict(vault_type=vault(vault_tag), l1_type=script(sample_hash(16), sample_hash(type_tag), "data1"),
             l1_dep={"out_point": point(sample_hash(18), 0), "dep_type": "code"},
             wrapped_dep=point(sample_hash(19), 0), wrapped_code=wrapped_code, symbol="TKN", decimals=2)
        for vault_tag, type_tag in [(15, 17), (16, 18)]
    ]
    return dict(checkpoint_type=checkpoint, vault_type=vault(14), burn_code=sample_hash(9),
                confirmations=2, tokens=tokens)


PAYMENT_BRIDGE = payment_asset_bridge()
PAYMENT_TYPES = [token["l1_type"] for token in PAYMENT_BRIDGE["tokens"]]
WRAPPED_TYPES = [script(sample_hash(20), hex_bytes(script_hash(original)), "data") for original in PAYMENT_TYPES]
WALLET_PROGRAM = b"synthetic STEM wallet lock"
WRAPPED_PROGRAM = b"synthetic wrapped xUDT"
CAPPED_PROGRAM = b"synthetic capped token"
COLLECTIBLE_PROGRAM = b"synthetic collectible"
SPORE_ENDPOINT_PROGRAM = b"synthetic Stem Spore endpoint"
STANDALONE_XUDT_PROGRAM = b"synthetic CKB xUDT program"
STANDALONE_XUDT = script(hex_bytes(ckb_hash(STANDALONE_XUDT_PROGRAM)), sample_hash(17), "data1")
STANDALONE_XUDT_DEP = point(sample_hash(111), 0)


def ckb_header(height, epoch_number, epoch_index, timestamp=None):
    epoch = (100 << 40) | (epoch_index << 24) | epoch_number
    timestamp = height * 1000 if timestamp is None else timestamp
    raw = struct.pack("<IIQQQ", 0, 0x20010000, timestamp, height, epoch) + bytes(176)
    return dict(version="0x0", compact_target="0x20010000", timestamp=hex(timestamp), number=hex(height),
                epoch=hex(epoch), parent_hash=ZERO, transactions_root=ZERO, proposals_hash=ZERO, extra_hash=ZERO,
                dao=ZERO, nonce="0x0", hash=hex_bytes(ckb_hash(raw)))


TIP = ckb_header(220, 8, 30)
OLDER_TIP = ckb_header(219, 8, 29)
MATURE = ckb_header(65, 1, 0)
IMMATURE = ckb_header(214, 7, 80)
ACTIVITY_BLOCK = ckb_header(211, 7, 77, 1_795_651_200_000)
OLDER_ACTIVITY_BLOCK = ckb_header(209, 7, 75, 1_795_564_800_000)
CKB_HEADERS = {header["number"]: header for header in (MATURE, IMMATURE, ACTIVITY_BLOCK, OLDER_ACTIVITY_BLOCK)}


def ckb_row(amount, lock, tag, height, tx_index, asset=None, data="0x"):
    return dict(out_point=point(sample_hash(tag), 0),
                output=dict(capacity=hex(amount * CKB), lock=lock, type=asset),
                output_data=data, block_number=hex(height), tx_index=hex(tx_index))


def stem_record(amount, tag, data=b"", types=(), lock=None):
    lock = lock or stem_wallet_lock()
    return sample_hash(tag) + "00000000" + "00" * 48 + cell(amount * CKB, lock, data, types).removeprefix("0x")


def stem_wallet_lock():
    return script(hex_bytes(ckb_hash(WALLET_PROGRAM)) if Mode.native_assets else sample_hash(6), WALLET_OWNER, "data")


def studio_capped_type(role):
    return script(hex_bytes(ckb_hash(CAPPED_PROGRAM)), hex_bytes(b"SCT1" + bytes([role]) + bytes([41]) * 36), "data")


def native_holdings():
    collectible_hash = hex_bytes(ckb_hash(COLLECTIBLE_PROGRAM))
    editor = script_hash(stem_wallet_lock())
    artwork_type = lambda role: script(collectible_hash, hex_bytes(b"STN1" + bytes([role]) + editor + bytes([42]) * 36), "data")
    name, symbol, label = b"Studio Credit", b"STUDIO", b"Paper Study"
    supply = b"SCS1" + bytes([2, len(name), len(symbol), 0]) + le(5000, 16) + le(4000, 16) + bytes(16) + name + symbol
    artwork = b"SCM1\x01" + le(2, 8) + le(len(label), 2) + bytes(12) + label
    return {3: [stem_record(100, 51, le(4000, 16), [studio_capped_type(1)]), stem_record(100, 52, supply, [studio_capped_type(2)])],
            4: [stem_record(120, 53, types=[artwork_type(1)]), stem_record(100, 54, artwork, [artwork_type(2)])]}


def spore_route(tag, label):
    return dict(object_id=sample_hash(tag), label=label, endpoint_code=hex_bytes(ckb_hash(SPORE_ENDPOINT_PROGRAM)),
                endpoint_dep=point(sample_hash(82), 0),
                mailbox_code=sample_hash(83), mailbox_dep=point(sample_hash(84), 0), mailbox_id=sample_hash(tag + 10),
                escrow_code=sample_hash(85), escrow_dep=point(sample_hash(86), 0), spore_dep=point(sample_hash(87), 0))


WATCH_SPORES = [spore_route(91, "Paper Original"), spore_route(92, "Letterpress Proof")]
SPORE_CODE = "0x4a4dce1df3dffff7f8b2cd7dff7303df3b6150c9788cb75dcf6747247132b9f5"


def spore_data(mime, content):
    content_offset = 16 + 4 + len(mime)
    cluster_offset = content_offset + 4 + len(content)
    return struct.pack("<IIII", cluster_offset, 16, content_offset, cluster_offset) + le(len(mime), 4) + mime + le(len(content), 4) + content


WATCH_SPORE_DATA = spore_data(b"text/plain", b"Workshop edition")


def original_spore_type(route):
    return script(SPORE_CODE, route["object_id"], "data1")


def wrapped_spore_type(route):
    policy = PAYMENT_BRIDGE["checkpoint_type"]
    bond_args = (script_hash(original_spore_type(route)) + binary(GENESIS) + binary(route["mailbox_code"]) +
                 binary(route["mailbox_id"]) + binary(route["escrow_code"]) + binary(policy["code_hash"]) + binary(policy["args"])[:32])
    bond = script(route["endpoint_code"], hex_bytes(bond_args), "data")
    return script(route["endpoint_code"], hex_bytes(script_hash(bond)), "data")


class Mode:
    fail_ckb = False
    fail_wallet_ckb = False
    fail_wallet_stem = False
    balance_failure_delay = 0
    legacy_stem = False
    payment_assets = False
    standalone_xudt = False
    standalone_xudt_code_matches = True
    standalone_xudt_holding = (WALLET_OWNER, 12_345, False)
    standalone_xudt_extra_units = 0
    payment_token_delta = 0
    stem_payment_token_delta = 0
    native_assets = False
    receipt_id = None
    receipt_status = "unknown"
    receipt_reads = 0
    broadcasts = 0
    submission_ack = False
    submitted_transactions = []
    payment_cells = {}
    payment_input_state = None
    stem_live = {}
    stale_native_metadata = False
    watch_holdings = False
    ckb_typed_discovery = False
    ckb_typed_spent = False
    watch_asset_failure = False
    capped_scan_failure_after = None
    ckb_genesis = GENESIS
    watch_spore_artwork_failure = False
    watch_stem_spore_spent = False
    account_recheck = None
    activity_by_lock = {}
    activity_feed = None


def stem_fixture_cells(rows):
    if Mode.native_assets:
        Mode.stem_live.update({row[:74]: row for row in rows})
    return rows


def stem_plain_wallet_cells():
    _, stem_delta, _ = Mode.account_recheck or (0, 0, "ready")
    return [stem_record(780 + stem_delta, 31), stem_record(120, 32)]


def payment_cell_key(out_point):
    return out_point["tx_hash"], int(out_point["index"], 16)


def indexer_page(rows):
    if Mode.payment_assets:
        Mode.payment_cells.update({payment_cell_key(row["out_point"]): row for row in rows})
    return {"objects": rows, "last_cursor": "0x01"}


def ckb_result(method, params):
    if method == "test_activity_feed":
        Mode.activity_feed = params[0]
        return True
    if method == "test_activity_accounts":
        Mode.activity_by_lock = params[0]
        return True
    if method == "test_account_recheck":
        ckb_delta, stem_delta, state = params
        if state not in {"ready", "older", "unavailable"}:
            raise ValueError("Unknown account recheck state")
        Mode.account_recheck = int(ckb_delta), int(stem_delta), state
        return True
    if method == "test_payment_token_delta" and Mode.payment_assets:
        Mode.payment_token_delta = int(params[0])
        return True
    if method == "test_standalone_xudt_code" and Mode.standalone_xudt:
        Mode.standalone_xudt_code_matches = bool(params[0])
        return True
    if method == "test_standalone_xudt_holding" and Mode.standalone_xudt:
        owner, units, unavailable = params
        Mode.standalone_xudt_holding = owner, int(units), bool(unavailable)
        return True
    if method == "test_standalone_xudt_extra_holding" and Mode.standalone_xudt:
        Mode.standalone_xudt_extra_units = int(params[0])
        return True
    if method == "test_payment_input_state" and Mode.payment_assets:
        point, state = params
        if state not in {"ready", "unavailable", "spent"}:
            raise ValueError("Unknown payment input state")
        Mode.payment_input_state = None if state == "ready" else (payment_cell_key(point), state)
        return True
    if method == "test_stem_payment_token_delta" and Mode.watch_holdings:
        Mode.stem_payment_token_delta = int(params[0])
        return True
    ckb_delta, _, recheck_state = Mode.account_recheck or (0, 0, "ready")
    tip = OLDER_TIP if recheck_state == "older" else TIP
    if method == "test_native_payment_metadata" and Mode.native_assets:
        Mode.stale_native_metadata = bool(params[0])
        return True
    if method == "test_watch_asset_failure" and Mode.watch_holdings:
        Mode.watch_asset_failure = bool(params[0])
        return True
    if method == "test_capped_scan_failure_after" and Mode.watch_holdings:
        Mode.capped_scan_failure_after = (binary(params[0]), int(params[1])) if params[0] else None
        return True
    if method == "test_ckb_genesis" and Mode.watch_holdings:
        Mode.ckb_genesis = params[0] or GENESIS
        return True
    if method == "test_ckb_typed_spent" and Mode.ckb_typed_discovery:
        Mode.ckb_typed_spent = bool(params[0])
        return True
    if method == "test_watch_spore_artwork_failure" and Mode.watch_holdings:
        Mode.watch_spore_artwork_failure = bool(params[0])
        return True
    if method == "test_watch_stem_spore_spent" and Mode.watch_holdings:
        Mode.watch_stem_spore_spent = bool(params[0])
        return True
    if method == "test_balance_mode":
        Mode.fail_ckb, Mode.legacy_stem = params
        return True
    if method == "test_home_balances":
        Mode.fail_wallet_ckb, Mode.fail_wallet_stem, Mode.balance_failure_delay = params
        return True
    if method == "test_receipt_mode":
        receipt_id, status = params[:2]
        reset = len(params) == 3 and params[2]
        if status not in {"unknown", "pending", "committed", "rejected", "unavailable"}:
            raise ValueError("Unknown fixture receipt status")
        if reset or Mode.receipt_id != receipt_id:
            Mode.receipt_reads = Mode.broadcasts = 0
            Mode.submission_ack = False
            Mode.submitted_transactions = []
        Mode.receipt_id, Mode.receipt_status = receipt_id, status
        return True
    if method == "test_receipt_counts":
        return {"reads": Mode.receipt_reads, "broadcasts": Mode.broadcasts}
    if method == "test_submission_ack":
        Mode.submission_ack, = params
        return True
    if method == "test_submitted_transactions":
        return Mode.submitted_transactions
    if method == "get_block_hash":
        return Mode.ckb_genesis if params[0] == "0x0" else tip["hash"]
    if method == "get_indexer_tip":
        return {"block_number": tip["number"], "block_hash": tip["hash"]}
    if method == "get_header":
        return TIP
    if method == "get_tip_block_number":
        return tip["number"]
    if method == "get_header_by_number":
        return CKB_HEADERS[params[0]]
    if method == "get_consensus":
        return {"genesis_hash": Mode.ckb_genesis, "cellbase_maturity": hex((1 << 40) | 4)}
    if method == "get_transactions" and Mode.activity_feed is not None:
        query = params[0]
        owner = query["script"]["args"]
        feed = Mode.activity_feed
        cursor = "0x01"
        if "typed_pages" in feed and query.get("filter", {}).get("script") == feed["type"]:
            after = params[3] or "start"
            page = feed["typed_pages"].get(owner, {}).get(after, {})
            entries, cursor = page.get("entries", ()), page.get("next", "0x")
        else:
            entries = feed["accounts"].get(owner, ())
        return {"objects": [{"tx_hash": entry["id"], "block_number": entry.get("height", ACTIVITY_BLOCK["number"]),
                             "cells": entry["cells"]} for entry in entries], "last_cursor": cursor}
    if method == "get_transactions" and Mode.account_recheck is not None:
        if recheck_state == "unavailable":
            raise ValueError("Fixture history unavailable")
        if Mode.activity_by_lock:
            tags = Mode.activity_by_lock.get(params[0]["script"]["args"], ())
        else:
            tags = (0x76,) if recheck_state == "older" else (0x75, 0x74) if ckb_delta else (0x74,)
        return {"objects": [{"tx_hash": sample_hash(tag), "block_number": ACTIVITY_BLOCK["number"],
                              "cells": [["output", "0x0"]]} for tag in tags], "last_cursor": "0x01"}
    if method == "get_transaction":
        if Mode.activity_feed is not None and params[0] in Mode.activity_feed["transactions"]:
            block = Mode.activity_feed.get("blocks", {}).get(params[0], ACTIVITY_BLOCK["number"])
            header = CKB_HEADERS[block]
            return {"tx_status": {"status": "committed", "block_hash": header["hash"]},
                    "transaction": Mode.activity_feed["transactions"][params[0]]}
        if params[0] == Mode.receipt_id:
            Mode.receipt_reads += 1
            if Mode.receipt_status == "unavailable":
                raise ValueError("Fixture receipt status unavailable")
            if Mode.receipt_status != "unknown":
                return {"tx_status": {"status": Mode.receipt_status, "block_hash": TIP["hash"]}}
        return None
    if method == "send_transaction":
        Mode.broadcasts += 1
        Mode.submitted_transactions = (Mode.submitted_transactions + [params[0]])[-16:]
        if Mode.submission_ack and Mode.receipt_id is not None:
            return Mode.receipt_id
        raise ValueError("The receipt fixture does not accept broadcasts")
    if method == "get_live_cell" and Mode.payment_assets:
        key = payment_cell_key(params[0])
        if Mode.payment_input_state == (key, "unavailable"):
            raise ValueError("Payment input lookup temporarily unavailable")
        if Mode.payment_input_state == (key, "spent"):
            return {"status": "dead", "cell": None}
        if Mode.watch_spore_artwork_failure and key == (sample_hash(97), 0):
            raise ValueError("Spore artwork temporarily unavailable")
        row = Mode.payment_cells.get(key)
        if Mode.standalone_xudt and key == payment_cell_key(STANDALONE_XUDT_DEP):
            code = STANDALONE_XUDT_PROGRAM if Mode.standalone_xudt_code_matches else b"unrelated program"
            row = ckb_row(250, script(SIGHASH_CODE, WALLET_OWNER), 111, 65, 0, data=hex_bytes(code))
        if row is None and key in {(sample_hash(3), 0), (sample_hash(18), 0), (sample_hash(87), 0)}:
            # The synthetic profile pins these dependencies. The fixture rejects submissions.
            row = ckb_row(100, script(sample_hash(6), WALLET_OWNER), 3, 65, 0)
        if row is None:
            return {"status": "unknown", "cell": None}
        return {"status": "live", "cell": {"output": row["output"], "data": {"content": row["output_data"]}}}
    if method == "get_cells":
        if recheck_state == "unavailable":
            raise ValueError("Fixture balance scan unavailable")
        query = params[0]
        lock = query["script"]
        token_owner, token_units, token_unavailable = Mode.standalone_xudt_holding
        standalone = (
            [ckb_row(300, lock, 112, 215, 1, STANDALONE_XUDT, hex_bytes(le(token_units, 16)))]
            if Mode.standalone_xudt and token_units and lock["args"] == token_owner else []
        )
        extra = Mode.standalone_xudt_extra_units
        if Mode.standalone_xudt and extra and lock["args"] == token_owner:
            standalone.append(ckb_row(250, lock, 113, 216, 1, STANDALONE_XUDT, hex_bytes(le(extra, 16))))
        if Mode.fail_wallet_ckb and query.get("filter", {}).get("script_len_range") == ["0x0", "0x1"]:
            sleep(Mode.balance_failure_delay)
            raise ValueError("Fixture CKB balance scan unavailable")
        if Mode.watch_holdings and query["script_type"] == "type":
            original = original_spore_type(WATCH_SPORES[0])
            return indexer_page([ckb_row(250, script(SIGHASH_CODE, WALLET_OWNER), 97, 214, 1,
                                         original, hex_bytes(WATCH_SPORE_DATA))] if lock == original else [])
        if query.get("with_data") is False and query.get("filter", {}).get("script_len_range", [None])[0] == "0x1":
            if Mode.fail_ckb:
                raise ValueError("Fixture balance scan unavailable")
            if Mode.standalone_xudt:
                return indexer_page(standalone + [ckb_row(250, lock, 24, 217, 1, ASSET)])
            if not Mode.ckb_typed_discovery:
                return indexer_page([ckb_row(250, lock, 24, 217, 1, ASSET)])
            if lock["args"] != WALLET_OWNER:
                return indexer_page([])
            rows = [
                ckb_row(250, lock, 61, 215, 1, PAYMENT_TYPES[0], hex_bytes(le(1250, 16))),
                ckb_row(250, lock, 97, 214, 1, original_spore_type(WATCH_SPORES[0]), hex_bytes(WATCH_SPORE_DATA)),
            ]
            if not Mode.ckb_typed_spent:
                rows.extend([
                    ckb_row(250, lock, 24, 217, 1, ASSET),
                    ckb_row(300, lock, 26, 218, 1, ASSET, hex_bytes(le(9_000, 16))),
                    ckb_row(500, script(SIGHASH_CODE, "0x" + "dc" * 20), 27, 218, 1, ASSET),
                ])
            return indexer_page(rows)
        asset = query.get("filter", {}).get("script")
        if Mode.standalone_xudt and asset == STANDALONE_XUDT:
            if token_unavailable and lock["args"] == token_owner:
                raise ValueError("Fixture xUDT holdings are temporarily unavailable")
            return indexer_page(standalone)
        if Mode.payment_assets and asset in PAYMENT_TYPES:
            if asset == PAYMENT_TYPES[0]:
                rows = [ckb_row(250, lock, 61, 215, 1, asset, hex_bytes(le(1250 + Mode.payment_token_delta, 16))),
                        ckb_row(250, lock, 62, 215, 1, asset, hex_bytes(le(4000, 16))),
                        ckb_row(250, lock, 63, 214, 0, asset, hex_bytes(le(8700, 16)))]
            else:
                rows = [ckb_row(250, lock, 64, 215, 1, asset, hex_bytes(le(2600, 16)))]
            return indexer_page(rows)
        rows = [ckb_row(1200 + ckb_delta, lock, 21, 65, 0), ckb_row(375, lock, 22, 210, 1),
                ckb_row(100, lock, 23, 214, 0)]
        if "filter" not in query:
            if Mode.fail_ckb:
                raise ValueError("Fixture balance scan unavailable")
            rows.extend(standalone)
            rows.extend((ckb_row(250, lock, 24, 217, 1, ASSET), ckb_row(200, lock, 25, 218, 1, data="0xdead")))
        return indexer_page(rows)
    raise ValueError(f"Unsupported fixture RPC: {method}")


class CkbHandler(BaseHTTPRequestHandler):
    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        reply = {"jsonrpc": "2.0", "id": request["id"]}
        try:
            method, params = request["method"], request["params"]
            if self.path == "/different-genesis" and method == "get_block_hash" and params == ["0x0"]:
                reply["result"] = sample_hash(99)
            else:
                reply["result"] = ckb_result(method, params)
        except (ValueError, KeyError) as failure:
            reply["error"] = {"code": -32000, "message": str(failure)}
        body = json.dumps(reply).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


class StemHandler(socketserver.StreamRequestHandler):
    def handle(self):
        size = struct.unpack(">I", self.rfile.read(4))[0]
        frame = self.rfile.read(size)
        prefix = b"\x08" + varint(0xffffffff) + b"\x10"
        if not frame.startswith(prefix):
            raise ValueError("Unexpected fixture client frame")
        kind = frame[len(prefix)]
        reply = {"height": 84}
        if kind == 25:
            identity = dict(genesis=sample_hash(4), network=sample_hash(2),
                            wallet_cell_scan_v1=True, wallet_lock_snapshot_v1=not Mode.legacy_stem)
            if Mode.payment_assets:
                identity.update(bridge_burn_code=sample_hash(9), bridge_wrapped_code=PAYMENT_BRIDGE["tokens"][0]["wrapped_code"])
            value = identity
            if Mode.native_assets:
                identity.update(wallet_capped_cells_v1=True, wallet_collectible_cells_v1=True,
                                bond_per_byte=1_000_000, state_overhead=80)
                query = json.loads(frame[frame.index(b'{"'):])
                if query["path"] == "/stem/cell":
                    raw = Mode.stem_live.get(query["data"])
                    if raw is not None and Mode.stale_native_metadata and raw.startswith(sample_hash(52)):
                        raw = raw.removesuffix(b"STUDIO".hex()) + b"STUDIX".hex()
                    value = {"cell": raw}
            if Mode.watch_holdings and query["path"] != "/stem/cell":
                identity.update(intercell_mailbox_code=WATCH_SPORES[0]["mailbox_code"], wallet_activity_v1=True,
                                wallet_asset_activity_v1=True, wallet_asset_details_v1=True)
            reply["value"] = hex_bytes(json.dumps(value).encode())
        elif kind == 27:
            identity = bytes([2]) * 32 + bytes([4]) * 32
            mode = frame[-129] if frame[-128:-64] == identity else frame[-97]
            if mode == 0 and Mode.fail_wallet_stem:
                sleep(Mode.balance_failure_delay)
                reply.update(cells=[], error="Fixture Stem balance scan unavailable")
            elif Mode.watch_holdings and mode == 2:
                watched = script_hash(stem_wallet_lock())
                spore = wrapped_spore_type(WATCH_SPORES[1])
                reply["cells"] = [stem_record(250, 98, WATCH_SPORE_DATA, [spore])] \
                    if not Mode.watch_stem_spore_spent and frame[-64:-32] == watched and frame[-32:] == script_hash(spore) else []
            elif Mode.native_assets and mode in (3, 4):
                owner = frame[-64:-32]
                fail = mode == 3 and Mode.watch_asset_failure
                failure = Mode.capped_scan_failure_after
                if mode == 3 and failure is not None and owner == failure[0]:
                    remaining = failure[1]
                    fail = fail or remaining == 0
                    Mode.capped_scan_failure_after = (owner, remaining - 1) if remaining > 0 else None
                if fail:
                    reply.update(cells=[], error="Capped-token scan temporarily unavailable")
                else:
                    lock = script_hash(stem_wallet_lock())
                    reply["cells"] = stem_plain_wallet_cells() + native_holdings()[mode] if owner == lock else []
            elif Mode.payment_assets and mode == 1:
                asset = next((asset for asset in WRAPPED_TYPES if script_hash(asset) == frame[-32:]), None)
                if asset == WRAPPED_TYPES[0]:
                    reply["cells"] = [stem_record(250, 71, le(3425 + Mode.stem_payment_token_delta, 16), [asset]),
                                      stem_record(250, 72, le(6000, 16), [asset])]
                elif asset == WRAPPED_TYPES[1]:
                    reply["cells"] = [stem_record(250, 73, le(1500, 16), [asset])]
                else:
                    reply["cells"] = []
            else:
                rows = stem_plain_wallet_cells()
                reply["cells"] = rows + [stem_record(450, 33, b"data")] if mode == 5 and not Mode.legacy_stem else rows
            stem_fixture_cells(reply["cells"])
        elif kind == 29 and Mode.watch_holdings:
            scope = bytes([2]) * 32 + bytes([4]) * 32 + script_hash(stem_wallet_lock())
            detail = frame[-136:]
            if detail[:96] == scope and detail[96:104] == le(82, 8) and detail[104:] == binary(sample_hash(99)):
                reply.update(id=sample_hash(99), height=82, covered=True, touched=True, more=0,
                    capacity=dict(spent="8500000000", received="11000000000"), assets=[
                    dict(type=hex_bytes(script_hash(studio_capped_type(1))), inputs=0, outputs=1, spent="0", received="4000"),
                    dict(type=hex_bytes(script_hash(WRAPPED_TYPES[0])), inputs=1, outputs=0, spent="725", received="0"),
                    dict(type=hex_bytes(script_hash(studio_capped_type(2))), inputs=1, outputs=1, spent=None, received=None),
                    dict(type=sample_hash(96), inputs=1, outputs=1, spent=None, received=None),
                ])
            elif frame[-138:-42] != scope or frame[-33] != 1 or frame[-32:] != script_hash(studio_capped_type(1)):
                reply["error"] = "Unexpected watched asset history request"
            else:
                reply.update(through=int.from_bytes(frame[-42:-34], "little"), first=80, next=None,
                             entries=[dict(id=sample_hash(99), height=82, timestamp_ms=1_795_651_200_000,
                                           spent="0", received="4000", has_input=False, has_output=True)])
        elif kind != 26:
            reply["error"] = "No fixture transaction at this height"
        body = json.dumps(reply).encode()
        self.wfile.write(struct.pack(">I", len(body)) + body)


def main():
    global PAYMENT_BRIDGE, WRAPPED_TYPES
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--payment-assets", action="store_true")
    parser.add_argument("--native-payment-assets", action="store_true")
    parser.add_argument("--watch-holdings", action="store_true")
    parser.add_argument("--ckb-typed-discovery", action="store_true")
    parser.add_argument("--standalone-xudt", action="store_true")
    args = parser.parse_args()
    Mode.watch_holdings = args.watch_holdings or args.ckb_typed_discovery
    Mode.ckb_typed_discovery = args.ckb_typed_discovery
    Mode.native_assets = args.native_payment_assets or Mode.watch_holdings
    Mode.standalone_xudt = args.standalone_xudt
    Mode.payment_assets = args.payment_assets or Mode.native_assets or Mode.standalone_xudt
    if Mode.native_assets:
        wrapped_hash = hex_bytes(ckb_hash(WRAPPED_PROGRAM))
        PAYMENT_BRIDGE = payment_asset_bridge(wrapped_hash)
        WRAPPED_TYPES = [script(wrapped_hash, hex_bytes(script_hash(original)), "data") for original in PAYMENT_TYPES]
        if Mode.watch_holdings:
            PAYMENT_BRIDGE["spores"] = WATCH_SPORES
        programs = {5: WALLET_PROGRAM, 19: WRAPPED_PROGRAM, 68: CAPPED_PROGRAM, 69: COLLECTIBLE_PROGRAM}
        if Mode.watch_holdings:
            programs[82] = SPORE_ENDPOINT_PROGRAM
        stem_fixture_cells([stem_record(100, tag, binary) for tag, binary in programs.items()])
    with ThreadingHTTPServer(("127.0.0.1", 0), CkbHandler) as ckb, \
            socketserver.ThreadingTCPServer(("127.0.0.1", 0), StemHandler) as stem:
        stem.daemon_threads = True
        Thread(target=stem.serve_forever, daemon=True).start()
        metadata = {"ckb_port": ckb.server_port, "stem_port": stem.server_address[1]}
        if args.payment_assets or Mode.native_assets:
            metadata["bridge"] = PAYMENT_BRIDGE
        if Mode.standalone_xudt:
            metadata["ckb_payment_tokens"] = [{"type": STANDALONE_XUDT, "dep": STANDALONE_XUDT_DEP, "symbol": "DEMO", "decimals": 2}]
        if Mode.native_assets:
            metadata.update(stem_lock_code=stem_wallet_lock()["code_hash"],
                            capped_token={"code_hash": hex_bytes(ckb_hash(CAPPED_PROGRAM)), "dep": point(sample_hash(68), 0)},
                            collectible={"code_hash": hex_bytes(ckb_hash(COLLECTIBLE_PROGRAM)), "dep": point(sample_hash(69), 0)})
        print(json.dumps(metadata), flush=True)
        ckb.serve_forever()


if __name__ == "__main__":
    main()
