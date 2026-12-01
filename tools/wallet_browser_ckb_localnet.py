"""Fund a synthetic browser account and verify a Chromium transfer on CKB devnet."""

import argparse
import json
from pathlib import Path
import subprocess

from bridge_localnet import CKB, FAUCET_ARG, FEE, Fixtures, L1, dependency, output, point, transaction, wallet_group
from localnet import run, write_json
from native_bridge_localnet import wait_for


ROOT = Path(__file__).resolve().parents[1]


def fund_browser_ckb(args, l1, sender):
    block = l1.call("get_block_by_number", "0x0")
    faucet, deps = block["transactions"][:2]
    faucet_index, funds = next((index, cell) for index, cell in enumerate(faucet["outputs"])
                               if cell["lock"]["args"] == FAUCET_ARG)
    secp = point(deps["hash"], 0)
    fixture = Fixtures(args)
    funding = transaction([point(faucet["hash"], faucet_index)], [
        output(600 * CKB, sender), output(400 * CKB, sender), output(160 * CKB, sender),
        output(int(funds["capacity"], 16) - 1160 * CKB - FEE, fixture.standard),
    ], ["0x", "0x", "0x01", "0x"], [dependency(secp, "dep_group")])
    txid = l1.send(fixture.sign("browser-funding", funding, [wallet_group(0, [fixture.faucet])]))
    wait_for(lambda: (l1.call("get_indexer_tip") or {}).get("block_number") == l1.call("get_tip_block_number"),
             "CKB indexer")
    return {"genesis": block["header"]["hash"], "hrp": "ckt", "rpc": l1.url, "secp_dep": secp}, txid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--l1", required=True, type=Path)
    parser.add_argument("--chrome", required=True, type=Path)
    parser.add_argument("--binary", type=Path, default=ROOT / "target/release/stem")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--l1-port", type=int, default=18614)
    args = parser.parse_args()
    args.output = args.output.resolve()
    args.output.mkdir(parents=True, exist_ok=False)
    args.ckb_indexer = True
    l1 = L1(args)
    try:
        test_payment = json.loads(run("node", "--input-type=module", "-e", """
import { mnemonicToSeedSync } from './wallet/ccc/node_modules/@scure/bip39/index.js';
import { ckbAccountLock, ckbLockAddress } from './wallet/ccc/browser-crypto.mjs';
const seed = mnemonicToSeedSync('abandon '.repeat(11) + 'about');
const profile = { ckb: { hrp: 'ckt' } };
const sender = ckbAccountLock(seed, 1);
const recipient = ckbAccountLock(seed, 2);
console.log(JSON.stringify({ sender, recipient,
    address: ckbLockAddress(profile, sender), recipientAddress: ckbLockAddress(profile, recipient) }));
"""))
        ckb, test_payment["funding"] = fund_browser_ckb(args, l1, test_payment["sender"])
        profile_file = args.output / "wallet-profile.json"
        write_json(profile_file, {"version": 1, "name": "CKB devnet", "ckb": ckb,
                                  "stem": {"genesis": "0x" + "55" * 32, "network": "0x" + "66" * 32}})
        payment_file = args.output / "test-payment.json"
        write_json(payment_file, test_payment)
        subprocess.run(["node", ROOT / "tools/wallet_browser_local.mjs", args.chrome, args.output / "browser",
                        profile_file, payment_file], cwd=ROOT, check=True)
    finally:
        l1.stop()


if __name__ == "__main__":
    main()
