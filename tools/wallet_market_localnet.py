"""Drive the seeded on-device AMM and order book against both devnets."""

import json
import sys
import time

from bridge_localnet import CKB, binary, dependency, hex_bytes, le
from fixture_wire import receipt_protocol_result
from localnet import run, write_json
from native_bridge_localnet import signing_cell
from wallet_devnet_localnet import AndroidRelaySession, MARKET_ACTIONS, ROOT, TX_ID, WALLET_OWNER, export_profile

FEE = 100_000


def seed_markets(args, fixture, spec_path):
    if args.native_lock.read_bytes() != (args.android_markets / "stem-lock").read_bytes():
        raise ValueError("The bridge and market fixture must use the same STEM Lock")
    seeded = args.output / "market-seed"
    keys = (fixture.owner, fixture.friend, fixture.faucet)
    users = [fixture.key(key)["blake160"] for key in keys]
    users.insert(2, WALLET_OWNER)
    command = [sys.executable, ROOT / "wallet/market_seed.py", "generate", "--stem", args.binary,
               "--genesis", spec_path, "--contracts", args.android_markets, "--operator-key", fixture.owner,
               "--operator-fee-cells", "4", "--output", seeded]
    for owner in users:
        command.extend(("--wallet-owner", owner))
    run(*command)
    return seeded


def query(client, path, *, data="0x", height=0, prove=True):
    reply = client.query(path, data=data, height=height, prove=prove)
    if "error" in reply:
        raise RuntimeError(reply["error"])
    return json.loads(bytes.fromhex(reply["value"]))


def certified_execution(client, tx, height, outcome=None):
    transactions = query(client, "/stem/transactions", height=height, prove=False)
    index = transactions.index(tx.removeprefix("0x"))
    proof = query(client, "/stem/execution", data=hex_bytes(le(index, 4)), height=height)
    if outcome is not None:
        result = receipt_protocol_result(binary(proof["receipt"]))
        if result != bytes([outcome]):
            raise RuntimeError(f"Market transaction {tx} expected outcome {outcome}, received {result.hex() or 'none'}")
    return {"transaction": tx, "height": height, "execution": proof, "certificate": client.finality(height)["proof"]}


def compete(args, client, fixture, seed, market_config, venue, trade, fee, name):
    programs = [market_config["marker"], market_config["fee_lock"], venue["executor"]]
    heads = [venue["head"]]
    if venue["kind"] == "amm":
        programs.append(venue["reserve"])
        heads.append(venue["position"])
    targets = [{"reference": json.loads(run(args.binary, "wallet", "lineage", "reference", "--id", head)),
                "min_capacity": 1000 * CKB - FEE} for head in sorted(heads)]
    executor = venue["executor"]
    paths = [args.output / f"competition-{name}-{label}.json" for label in ("request", "draft", "context")]
    request, draft, context = paths
    write_json(request, {"cell_deps": [dependency(program["dep"]) for program in programs], "fee_input": fee,
                "valid_before_height": client.status()["height"] + 128, "executor": executor["code"],
                "executor_dep": executor["dep"], "executor_cycles": 600_000, "validation_cycles": 5_000_000,
                "fee": FEE, "payload": hex_bytes(trade), "targets": targets})
    write_json(draft, json.loads(run(args.binary, "wallet", "lineage", "build", "--request", request)))
    write_json(context, {"cells": [signing_cell(client, fee), signing_cell(client, executor["dep"])]})
    signed = json.loads(run(args.binary, "wallet", "lineage", "sign", "--genesis", seed / "genesis.json",
                           "--transaction", draft, "--context", context, "--code", args.android_markets / "stem-lineage-lock",
                           "--executor-hash", executor["code"], "--max-fee", str(FEE), "--key-file", fixture.owner))
    committed = client.call("broadcast_tx_commit", tx=signed)
    if committed["check_tx"]["code"] != 0:
        raise RuntimeError(committed)
    return certified_execution(client, "0x" + committed["hash"], committed["height"], outcome=1)


def wallet_market_round(args, l1, fixture, vault, seed, client, publisher):
    spec = seed / "genesis.json"
    registrations = []
    for tx in json.loads((seed / "registrations.json").read_text()):
        committed = client.call("broadcast_tx_commit", tx=tx)
        if committed["check_tx"]["code"] != 0:
            raise RuntimeError(committed)
        registrations.append(committed)
    profile = export_profile(args, l1, vault, spec, json.loads((seed / "stem-lock-dep.json").read_text()),
                             client, publisher.relay, markets=seed / "markets-3.json",
                             checkpoint_depth=publisher.config["confirmations"])
    other = json.loads((seed / "markets-1.json").read_text())
    fee_for_swap, *depth_fees = json.loads((seed / "operator-fees.json").read_text())
    amm, clob = other["venues"]
    certified_fields = rf"{TX_ID} ([1-9][0-9]*)"
    with AndroidRelaySession(args, l1, profile, "markets") as device:
        (stale,) = device.event("a zero-slippage AMM review", "walletDevnetMarketQuote", TX_ID, stages=8, startup=True)
        move_price = compete(args, client, fixture, seed, other, amm,
                             le(20_000, 16) + le(1, 16) + b"\0", fee_for_swap, "amm")
        change = args.output / "amm-price-move.json"
        write_json(change, move_price["height"])
        device.upload_file(stale, change)
        rejected, rejected_height = device.event("the fee-only AMM execution", "walletDevnetMarketRejected", certified_fields, stages=4)
        if rejected != stale or int(rejected_height) <= move_price["height"]:
            raise RuntimeError("Wallet rejection did not follow the signed competing swap")
        rejection = certified_execution(client, rejected, int(rejected_height), outcome=0)

        place, place_height = device.event("the resting CLOB order", "walletDevnetMarketDepth", certified_fields, stages=6)
        limit = certified_execution(client, place, int(place_height), outcome=1)
        depth = []
        for price, fee in zip((96, 95, 94), depth_fees, strict=True):
            depth.append(compete(args, client, fixture, seed, other, clob,
                                 b"\0\0" + le(price, 8) + le(1, 8), fee, f"clob-{price}"))
            time.sleep(.3)
        cancel, cancel_height = device.event("the canceled CLOB remainder", "walletDevnetMarketCheckpoint", certified_fields, stages=6)
        cancellation = certified_execution(client, cancel, int(cancel_height), outcome=1)
        checkpoint = publisher.publish("android-markets", int(cancel_height))
        ids = device.completed(MARKET_ACTIONS)
        if [ids[k] for k in ("AMM rejected swap", "CLOB place", "CLOB cancel")] != [stale, place, cancel]:
            raise RuntimeError("Android market IDs differ from the certified contract outcomes")
    return {"wallet": {"transactions": ids, "profile": profile.name, "log": device.log.name},
            "registrations": registrations, "amm_price_move": move_price, "amm_rejection": rejection,
            "clob_place": limit, "clob_depth_updates": depth, "clob_cancel": cancellation, "checkpoint": checkpoint}
