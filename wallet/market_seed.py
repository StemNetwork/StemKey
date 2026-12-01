#!/usr/bin/env python3
"""Provision AMM and CLOB demo inventory for four wallet accounts on a fresh STEM devnet."""

import argparse
import json
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))

from bridge_localnet import CKB, binary, ckb_hash, dependency, hex_bytes, le, packed_script, point, script, script_hash
from localnet import write_json
from fixture_wire import SUBMIT, cell, rpc

PROGRAMS = ("stem-lock", "stem-lineage", "stem-lineage-lock", "stem-lineage-swap",
            "stem-lineage-reserve-udt", "stem-lineage-clob")
FEE = 100_000
ANCHOR = 1_000 * CKB


def cli(binary_path, *args):
    return json.loads(subprocess.check_output([binary_path, *args], text=True))


def public_owner(value):
    try:
        raw = binary(value)
        if len(raw) != 20 or raw == bytes(20):
            raise ValueError()
        return raw
    except ValueError:
        raise argparse.ArgumentTypeError("use the wallet's 20-byte public owner argument") from None


def initial_book(actors):
    data = le(3, 8) + bytes(16) + b"".join(actors)
    data += b"".join(le(base, 8) + le(quote, 8) for base, quote in (
        (10_000, 100_000 - 99 * 10), (10_000 - 10, 100_000), (10_000, 100_000), (10_000, 100_000)))
    data += le(1, 8) + le(99, 8) + le(10, 8) + bytes([0, 0])
    data += le(2, 8) + le(101, 8) + le(10, 8) + bytes([1, 1])
    return data.ljust(632, b"\0")


def generate(args):
    spec = json.loads(args.genesis.read_text())
    if spec.get("bridge"):
        raise ValueError("The fixed-supply reserve fixture requires a development genesis without a CKB Vault")
    network = binary(spec["network_id"])
    programs = {name: (args.contracts / name).read_bytes() for name in PROGRAMS}
    hashes = {name: hex_bytes(ckb_hash(code)) for name, code in programs.items()}
    if spec.get("lineage_type") not in (None, hashes["stem-lineage"]):
        raise ValueError("the supplied genesis pins a different Lineage Type")
    spec["lineage_type"] = hashes["stem-lineage"]
    # Preserve external genesis references when the generated spec is placed in another directory.
    if spec.get("stake"):
        for field in ("trust", "observations"):
            spec["stake"][field] = str((args.genesis.resolve().parent / spec["stake"][field]).resolve())
    operator = cli(args.stem, "ckb-wallet", "key", "--key-file", args.operator_key)["blake160"]
    operator_lock = script(hashes["stem-lock"], operator, "data")
    lineage_lock = lambda role, owner: script(hashes["stem-lineage-lock"], hex_bytes(bytes([role]) + owner), "data")
    head_lock = lineage_lock(1, binary(operator))

    def fixture_point(label):
        return point(hex_bytes(ckb_hash(b"Stem wallet market devnet\0" + network + label.encode())), 0)

    existing = spec.setdefault("development_cells", [])
    used = {(entry["out_point"]["tx_hash"], int(entry["out_point"]["index"], 16)) for entry in existing}

    def allocation(out, encoded):
        ident = out["tx_hash"], int(out["index"], 16)
        if ident in used:
            raise ValueError(f"duplicate fixture Cell {ident}")
        used.add(ident)
        row = {"out_point": out, "cell": encoded}
        existing.append(row)
        return row

    code_rows = {name: allocation(fixture_point(name), cell((len(code) + 200) * CKB, operator_lock, code))
                 for name, code in programs.items()}
    actors = [script_hash(lineage_lock(0, owner)) for owner in args.wallet_owner]
    reserve_types = [script(hashes["stem-lineage-reserve-udt"], hex_bytes(bytes([index])), "data") for index in range(2)]

    def reserve(x, y, role, owner):
        return le(x, 16) + le(y, 16) + bytes([role]) + owner

    heads = {}

    def seed(label, data, types, executor):
        anchor = fixture_point(label)
        # The first input and output index zero are the consensus Lineage ID preimage.
        identity = hex_bytes(ckb_hash(b"Stem Lineage ID\0" + network + binary(anchor["tx_hash"]) + le(0, 4) + le(0, 4)))
        row = allocation(anchor, cell(ANCHOR, operator_lock, data, types))
        marker = script(hashes["stem-lineage"], identity, "data")
        group = 1 + sum(packed_script(kind) < packed_script(marker) for kind in types)
        heads[label] = (identity, row, {
            "inputs": [{"out_point": anchor}], "outputs": [cell(ANCHOR - FEE, head_lock, data, [*types, marker])],
            "cell_deps": [dependency(code["out_point"]) for code in code_rows.values()],
            "messages": [{"group_index": group, "actions": [{"kind": 0, "data": hashes[executor]}]}],
        })

    seed("amm", reserve(1_000_000, 1_000_000, 0, bytes(32)), reserve_types, "stem-lineage-swap")
    seed("clob", initial_book(actors), [], "stem-lineage-clob")
    for index, owner in enumerate(args.wallet_owner):
        seed(f"position-{index + 1}", reserve(20_000, 20_000, 1, actors[index]), reserve_types, "stem-lineage-swap")
        allocation(fixture_point(f"capacity-{index + 1}"),
                   cell(1_000 * CKB, script(hashes["stem-lock"], hex_bytes(owner), "data")))

    operator_fees = []
    for index in range(args.operator_fee_cells):
        out = fixture_point(f"operator-fee-{index}")
        allocation(out, cell(30 * CKB, lineage_lock(0, binary(operator))))
        operator_fees.append(out)
    args.output.mkdir(parents=True, exist_ok=False)
    genesis = args.output / "genesis.json"
    write_json(genesis, spec)
    write_json(args.output / "operator-lock.json", operator_lock)
    write_json(args.output / "stem-lock-dep.json", code_rows["stem-lock"]["out_point"])
    if operator_fees:
        write_json(args.output / "operator-fees.json", operator_fees)
    cli(args.stem, "jolteon-trust", "--genesis", genesis)
    registrations = []
    for label, (_, anchor, request) in heads.items():
        source, draft, context = (args.output / f"{label}-{suffix}.json" for suffix in ("request", "draft", "context"))
        write_json(source, request)
        write_json(draft, cli(args.stem, "wallet", "build", "--request", source))
        write_json(context, {"cells": [anchor, *code_rows.values()]})
        registrations.append(cli(args.stem, "wallet", "sign", "--genesis", genesis, "--transaction", draft,
                                 "--context", context, "--group-index", "0", "--lock",
                                 args.output / "operator-lock.json", "--key-file", args.operator_key))
    write_json(args.output / "registrations.json", registrations)

    def program(name):
        return {"code": hashes[name], "dep": code_rows[name]["out_point"]}

    for index in range(1, 5):
        write_json(args.output / f"markets-{index}.json", {
            "marker": program("stem-lineage"), "fee_lock": program("stem-lineage-lock"),
            "venues": [
                {"head": heads["amm"][0], "kind": "amm", "name": "BASE / QUOTE swap", "base": "BASE", "quote": "QUOTE",
                 "executor": program("stem-lineage-swap"), "reserve": program("stem-lineage-reserve-udt"),
                 "position": heads[f"position-{index}"][0]},
                {"head": heads["clob"][0], "kind": "clob", "name": "BASE / QUOTE order book", "base": "BASE", "quote": "QUOTE",
                 "executor": program("stem-lineage-clob")},
            ],
        })


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    create = commands.add_parser("generate")
    create.add_argument("--stem", type=Path, default=ROOT / "target/release/stem")
    for flag in ("genesis", "contracts", "operator-key", "output"):
        create.add_argument(f"--{flag}", required=True, type=Path)
    create.add_argument("--wallet-owner", type=public_owner, action="append", required=True)
    create.add_argument("--operator-fee-cells", type=int, default=0, help="pre-fund the operator's independent devnet commands")
    submit = commands.add_parser("submit")
    submit.add_argument("--registrations", type=Path, required=True)
    submit.add_argument("--port", type=int, required=True)
    args = parser.parse_args()
    if args.action == "generate":
        if len(args.wallet_owner) != 4 or len(set(args.wallet_owner)) != 4:
            create.error("supply four distinct --wallet-owner arguments")
        if not 0 <= args.operator_fee_cells <= 16:
            create.error("--operator-fee-cells must be between 0 and 16")
        generate(args)
        print(args.output / "genesis.json")
    else:
        registrations = json.loads(args.registrations.read_text())
        for transaction in registrations:
            result = rpc(args.port, SUBMIT, binary(transaction))
            if "admitted" not in result:
                raise RuntimeError(f"market registration was not admitted: {result}")
            print(json.dumps(result))


if __name__ == "__main__":
    main()
