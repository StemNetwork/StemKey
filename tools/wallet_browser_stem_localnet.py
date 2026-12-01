"""Fund a Chromium wallet and verify its transfer on a four-replica Stem network."""

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

from bridge_localnet import CKB, L1, SIGHASH_CODE, ckb_hash, hex_bytes, point, script
from fixture_wire import STATUS, cell, rpc
from jolteon_localnet import evidence_keys, write_configuration
from localnet import run, write_json
from native_bridge_localnet import start, wait_for
from wallet_browser_ckb_localnet import fund_browser_ckb


ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chrome", required=True, type=Path)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--lock", type=Path, required=True)
    parser.add_argument("--l1", type=Path, help="include a funded CKB account alongside Stem")
    parser.add_argument("--binary", type=Path, default=ROOT / "target/release/stem")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--port", type=int, default=18645)
    args = parser.parse_args()
    args.output = args.output.resolve()
    args.output.mkdir(parents=True, exist_ok=False)
    args.validators = 4
    args.l1_port = args.port + 20
    args.ckb_indexer = True
    keys = evidence_keys(args)
    ports = list(range(args.port, args.port + len(keys)))
    config = write_configuration(args.output, [key for key, _ in keys], ports, 300, 1600)
    network = hex_bytes(ckb_hash(b"Stem Chromium payment devnet"))
    keys_file = args.output / "public-wallet.json"
    keys_file.write_text(run("node", "--input-type=module", "-e", """
import { mnemonicToSeedSync } from './wallet/ccc/node_modules/@scure/bip39/index.js';
import { addresses, ckbAccountLock } from './wallet/ccc/browser-crypto.mjs';
const seed = mnemonicToSeedSync('abandon '.repeat(11) + 'about');
const profile = { ckb: { hrp: 'ckt' }, stem: { network: process.argv[1] } };
console.log(JSON.stringify({ sender: ckbAccountLock(seed, 1).args, address: addresses(seed, 1, profile).stem,
    recipientAddress: addresses(seed, 2, profile).stem, chain: "stem" }));
""", network))
    browser = json.loads(keys_file.read_bytes())
    program = args.lock.read_bytes()
    owner = script(hex_bytes(ckb_hash(program)), browser["sender"], "data")
    lock_dep = point(hex_bytes(bytes([101]) * 32), 0)
    funding = hex_bytes(bytes([102]) * 32)
    genesis = args.output / "genesis.json"
    write_json(genesis, {
        "chain_id": "stem-browser-payment-devnet", "network_id": network, "genesis_time_ms": 1735689600000,
        "capacity": {"bond_per_byte": 1_000_000, "state_overhead": 80},
        "limits": {"transaction_count": 64, "transaction_bytes": 2 * 1024 * 1024, "transaction_cycles": 30_000_000,
                   "block_cycles": 500_000_000, "cell_reads": 1024, "cell_read_bytes": 64 * 1024 * 1024,
                   "cell_write_bytes": 4 * 1024 * 1024, "header_dep_age": 64},
        "development_validators": [{"ed25519": hex_bytes(key), "power": 1} for key, _ in keys],
        "development_cells": [
            {"out_point": lock_dep, "cell": cell((len(program) + 200) * CKB, owner, program)},
            {"out_point": point(funding, 0), "cell": cell(600 * CKB, owner)},
            {"out_point": point(funding, 1), "cell": cell(400 * CKB, owner)},
            {"out_point": point(funding, 2), "cell": cell(160 * CKB, owner, b"not spendable capacity")},
        ],
    })
    gateway_port = args.port + 10
    profile = args.output / "wallet-profile.json"
    profile.write_text(run(sys.executable, ROOT / "wallet/profile.py", "--stem", args.binary, "--genesis", genesis,
        "--name", "Wallet development networks", "--ckb-rpc", "http://10.0.2.2:1", "--ckb-hrp", "ckt",
        "--ckb-genesis", hex_bytes(bytes([91]) * 32), "--ckb-secp-dep", f"{lock_dep['tx_hash']}:0",
        "--stem-host", "127.0.0.1", "--stem-port", str(ports[0]), "--stem-lock", args.lock,
        "--stem-lock-dep", f"{lock_dep['tx_hash']}:0", "--stem-rpc", f"http://127.0.0.1:{gateway_port}/wallet"))
    processes = []
    l1 = None
    try:
        if args.l1:
            l1 = L1(args)
            ckb, _ = fund_browser_ckb(args, l1, script(SIGHASH_CODE, browser["sender"]))
            write_json(profile, {**json.loads(profile.read_bytes()), "ckb": ckb})
        for index, (_, key) in enumerate(keys):
            command = [args.binary, "run", "--home", args.output / f"node-{index}", "--genesis", genesis,
                       "--configuration", config, "--key-file", key, "--initialize"]
            if index == 0:
                command.append("--archive")
            processes.append(start(args, command, f"node-{index}.log"))
        wait_for(lambda: all(rpc(port, STATUS).get("height", 0) >= 2 for port in ports), "Stem devnet", 35)
        processes.append(start(args, [sys.executable, ROOT / "wallet/stem_gateway.py", "--port", str(gateway_port),
                                      "--node-port", str(ports[0])], "gateway.log"))
        subprocess.run(["node", ROOT / "tools/wallet_browser_local.mjs", args.chrome, args.output / "browser", profile, keys_file],
                       cwd=ROOT, env={**os.environ, "STEM_WALLET_WASM_DIR": str(args.sdk.resolve())}, check=True)
    finally:
        if l1 is not None:
            l1.stop()
        for process in processes:
            if process.poll() is None:
                process.terminate()
        for process in processes:
            try:
                process.wait(timeout=8)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


if __name__ == "__main__":
    main()
