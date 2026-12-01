#!/usr/bin/env python3
"""Export an Android wallet profile from a configured STEM deployment."""
import argparse
import hashlib
import json
import re
from pathlib import Path
import subprocess
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]


def parse_point(value):
    tx_hash, sep, index = value.rpartition(":")
    if not sep or not tx_hash.startswith("0x") or len(tx_hash) != 66:
        raise argparse.ArgumentTypeError("use 0x<32-byte transaction hash>:<index>")
    try:
        bytes.fromhex(tx_hash[2:])
        number = int(index, 0)
        if not 0 <= number <= 0xFFFFFFFF:
            raise ValueError()
    except ValueError:
        raise argparse.ArgumentTypeError("invalid transaction hash or output index") from None
    return {"tx_hash": tx_hash, "index": hex(number)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stem", type=Path, default=ROOT / "target/release/stem")
    parser.add_argument("--genesis", type=Path, required=True, help="STEM genesis JSON")
    parser.add_argument("--name", required=True)
    parser.add_argument("--ckb-rpc", required=True)
    parser.add_argument("--ckb-light-config", type=Path,
                        help="JSON with the CKB chain spec URL, SHA-256 digest, peer ID and WSS tunnel")
    parser.add_argument("--ckb-genesis", help="required for an unbridged deployment")
    parser.add_argument("--ckb-hrp", choices=("ckb", "ckt"), required=True)
    parser.add_argument("--ckb-secp-dep", type=parse_point, required=True)
    parser.add_argument("--stem-host")
    parser.add_argument("--stem-port", type=int, help="Jolteon client port")
    parser.add_argument("--stem-https-rpc", help="public HTTPS address of the Android wallet gateway")
    parser.add_argument("--stem-rpc", help="HTTPS address of the browser wallet gateway")
    parser.add_argument("--stem-lock", type=Path, required=True, help="deployed stem-lock ELF")
    parser.add_argument("--stem-lock-dep", type=parse_point, required=True)
    parser.add_argument("--checkpoint-type", type=Path,
                        help="JSON containing the complete Jolteon Checkpoint Type Script")
    parser.add_argument("--checkpoint-confirmations", type=int,
                        help="CKB confirmation depth for a checkpoint without a bridge (default: 2)")
    parser.add_argument("--vault-code-dep", type=parse_point,
                        help="Live CKB code OutPoint for the Vault payout executable")
    parser.add_argument("--xudt-lanes", type=Path,
                        help="JSON array with xUDT Type, label, display decimals and code dependencies")
    parser.add_argument("--spore-routes", type=Path,
                        help="JSON array describing deployed CKB-origin Spore V2 mailbox routes")
    parser.add_argument("--intercell-mailboxes", type=Path,
                        help="JSON with the CKB mailbox dependency and this wallet's mailbox Type IDs")
    parser.add_argument("--stake-registry-dep", type=parse_point,
                        help="CKB OutPoint that publishes the Stake Registry executable")
    parser.add_argument("--markets", type=Path,
                        help="JSON with the deployed Lineage programs, market Heads, and wallet AMM positions")
    parser.add_argument("--capped-token", type=Path, help="deployed stem-capped-token ELF")
    parser.add_argument("--capped-token-dep", type=parse_point, help="Live STEM OutPoint publishing the capped-token ELF")
    parser.add_argument("--intent-lock", type=Path, help="deployed stem-intent-lock ELF for capped-token swaps")
    parser.add_argument("--intent-lock-dep", type=parse_point, help="Live STEM OutPoint publishing the Intent Lock ELF")
    parser.add_argument("--collectible", type=Path, help="deployed stem-collectible ELF")
    parser.add_argument("--collectible-dep", type=parse_point, help="Live STEM OutPoint publishing the collectible ELF")
    parser.add_argument("--shared-vault-lock", type=Path, help="deployed stem-shared-vault ELF")
    parser.add_argument("--shared-vault-lock-dep", type=parse_point, help="Live STEM OutPoint publishing the shared-vault Lock")
    parser.add_argument("--governance", type=Path, help="deployed stem-governance ELF")
    parser.add_argument("--governance-dep", type=parse_point, help="Live STEM OutPoint publishing the governance ELF")
    args = parser.parse_args()
    if bool(args.capped_token) != bool(args.capped_token_dep):
        parser.error("capped tokens require both --capped-token and --capped-token-dep")
    if bool(args.intent_lock) != bool(args.intent_lock_dep) or (args.intent_lock and not args.capped_token):
        parser.error("token swaps require --intent-lock, --intent-lock-dep and a capped-token deployment")
    if bool(args.collectible) != bool(args.collectible_dep):
        parser.error("collectibles require both --collectible and --collectible-dep")
    if bool(args.shared_vault_lock) != bool(args.shared_vault_lock_dep):
        parser.error("STEM vaults require both --shared-vault-lock and --shared-vault-lock-dep")
    if bool(args.governance) != bool(args.governance_dep):
        parser.error("STEM communities require both --governance and --governance-dep")
    if (args.xudt_lanes or args.spore_routes or args.intercell_mailboxes or args.vault_code_dep) and not args.checkpoint_type:
        parser.error("asset routes require --checkpoint-type")
    config = json.loads(args.genesis.read_text())
    stake = config.get("stake")
    if args.stake_registry_dep and not stake:
        parser.error("--stake-registry-dep requires a stake-backed genesis")
    trust = json.loads(subprocess.check_output([
        str(args.stem.resolve()), "jolteon-trust", "--genesis", str(args.genesis),
    ]))
    bridge = config.get("bridge")
    if not bridge and any((args.xudt_lanes, args.spore_routes, args.intercell_mailboxes, args.vault_code_dep)):
        parser.error("asset routes require a CKB bridge in the genesis")
    if args.checkpoint_confirmations is not None and (
        bridge or not args.checkpoint_type or not 1 <= args.checkpoint_confirmations <= 1000
    ):
        parser.error("--checkpoint-confirmations requires a standalone checkpoint and a depth between 1 and 1000")
    ckb_genesis = bridge["l1_genesis"] if bridge else args.ckb_genesis
    if not ckb_genesis or (args.ckb_genesis and args.ckb_genesis.lower() != ckb_genesis.lower()):
        parser.error("provide the matching CKB genesis")
    if args.stem_https_rpc:
        try:
            url = urlsplit(args.stem_https_rpc)
            valid = (args.stem_https_rpc.startswith("https://") and len(args.stem_https_rpc) <= 1024
                     and url.hostname and url.username is None and url.password is None and not url.fragment
                     and (url.port is None or 1 <= url.port <= 65535))
        except ValueError:
            valid = False
        if not valid or args.stem_host is not None or args.stem_port is not None or args.stem_rpc:
            parser.error("provide one Android HTTPS endpoint or the TCP host and port")
        endpoint = {"https_rpc": args.stem_https_rpc}
    else:
        if not args.stem_host or args.stem_port is None or not 1 <= args.stem_port <= 65535:
            parser.error("provide a Stem host and valid Jolteon client port")
        endpoint = {"host": args.stem_host, "port": args.stem_port}

    code_hash = hashlib.blake2b(args.stem_lock.read_bytes(), digest_size=32,
                                person=b"ckb-default-hash").hexdigest()
    profile = {
        "version": 1,
        "name": args.name,
        "ckb": {
            "rpc": args.ckb_rpc, "genesis": ckb_genesis, "hrp": args.ckb_hrp,
            "secp_dep": args.ckb_secp_dep,
        },
        "stem": {
            **endpoint,
            "network": trust["network_id"], "genesis": trust["genesis_id"],
            "committee": trust["initial_committee"], "lock_code": "0x" + code_hash,
            "lock_dep": args.stem_lock_dep,
        },
    }
    if args.ckb_light_config:
        try:
            light = json.loads(args.ckb_light_config.read_text())
            if not isinstance(light, dict) or light.keys() != {"spec", "sha256", "peer", "tunnel"}:
                raise ValueError("expected spec, sha256, peer and tunnel")
            for field, scheme in (("spec", "https"), ("tunnel", "wss")):
                value = light[field]
                url = urlsplit(value)
                if (not value.startswith(scheme + "://") or len(value) > 1024 or not url.hostname
                        or url.username is not None or url.password is not None or url.fragment
                        or (url.port is not None and url.port == 0)):
                    raise ValueError(f"{field} must use {scheme}")
            if not re.fullmatch("[a-f0-9]{64}", light["sha256"]):
                raise ValueError("sha256 must contain 64 lowercase hex digits")
            if not re.fullmatch("[1-9A-HJ-NP-Za-km-z]{46,64}", light["peer"]):
                raise ValueError("peer must be a Base58 CKB peer ID")
        except (OSError, ValueError, TypeError, AttributeError) as exc:
            parser.error(f"invalid CKB light configuration: {exc}")
        profile["ckb"]["light_client"] = light

    if args.stem_rpc:
        capacity = config.get("capacity", {})
        profile["stem"].update(rpc=args.stem_rpc, bond_per_byte=capacity.get("bond_per_byte", 100_000_000),
                               state_overhead=capacity.get("state_overhead", 0))
    if "header_dep_age" in config.get("limits", {}):
        profile["stem"]["header_dep_age"] = config["limits"]["header_dep_age"]

    for name, program, dep in (("capped_token", args.capped_token, args.capped_token_dep),
                               ("intent_lock", args.intent_lock, args.intent_lock_dep),
                               ("collectible", args.collectible, args.collectible_dep),
                               ("shared_vault", args.shared_vault_lock, args.shared_vault_lock_dep),
                               ("governance", args.governance, args.governance_dep)):
        if program:
            digest = hashlib.blake2b(program.read_bytes(), digest_size=32, person=b"ckb-default-hash").hexdigest()
            profile[name] = {"code_hash": "0x" + digest, "dep": dep}
    if args.shared_vault_lock:
        # Each signature recovery costs 1,900,000 VM cycles. Reserve cycles for the vault program and proof parsing.
        maximum = min(16, (config["limits"]["transaction_cycles"] - 1_000_000) // 1_900_000)
        if maximum < 1:
            parser.error("The STEM transaction cycle limit is too low for a vault signature")
        profile["shared_vault"]["max_threshold"] = maximum

    if args.stake_registry_dep:
        trust_path = args.genesis.parent / stake["trust"]
        stake_trust = json.loads(trust_path.read_text())
        profile["staking"] = {
            "registry_type": stake_trust["registry_type"],
            "registry_dep": args.stake_registry_dep,
            "rewards": bool(bridge and bridge.get("fee_funds") and args.checkpoint_type),
        }

    if args.markets:
        markets = json.loads(args.markets.read_text())
        marker = markets.get("marker", {}).get("code") if isinstance(markets, dict) else None
        if not marker or marker != config.get("lineage_type"):
            parser.error("market marker must match the Lineage Type in the STEM genesis")
        profile["markets"] = markets

    if args.checkpoint_type:
        checkpoint_type = json.loads(args.checkpoint_type.read_text())
        if not isinstance(checkpoint_type, dict) or checkpoint_type.get("hash_type") != "data2":
            parser.error("the deployed Jolteon Checkpoint Type must use data2")
        if not bridge:
            profile["checkpoint"] = {"checkpoint_type": checkpoint_type, "confirmations": args.checkpoint_confirmations or 2}
    if args.checkpoint_type and bridge:
        lanes = [lane for lane in bridge["lanes"] if lane.get("l1_type") is None]
        if len(lanes) != 1:
            parser.error("the wallet requires exactly one native CKB lane")
        profile["bridge"] = {
            "vault_type": lanes[0]["vault_type"],
            "checkpoint_type": checkpoint_type,
            "burn_code": bridge["burn_code_hash"],
            "confirmations": bridge["confirmations"],
        }
        if args.vault_code_dep:
            profile["bridge"]["payout_vault_dep"] = args.vault_code_dep
        if bridge.get("intercell_mailbox_code"):
            profile["bridge"]["intercell_mailbox_code"] = bridge["intercell_mailbox_code"]
        if args.xudt_lanes:
            tokens = []
            for metadata in json.loads(args.xudt_lanes.read_text()):
                l1_type = metadata["l1_type"]
                lanes = [lane for lane in bridge["lanes"] if lane.get("l1_type") == l1_type]
                if len(lanes) != 1:
                    parser.error(f'{metadata["symbol"]} must identify an exact xUDT Type in the genesis')
                token = {field: metadata[field] for field in ("l1_type", "l1_dep", "wrapped_dep", "symbol", "decimals")}
                if "payout_gate_dep" in metadata:
                    token["payout_gate_dep"] = metadata["payout_gate_dep"]
                token.update(vault_type=lanes[0]["vault_type"], wrapped_code=bridge["wrapped_code_hash"])
                tokens.append(token)
            profile["bridge"]["tokens"] = tokens
        if args.spore_routes:
            routes = json.loads(args.spore_routes.read_text())
            if not isinstance(routes, list) or not all(
                isinstance(route, dict) and route.get("mailbox_code") == bridge.get("intercell_mailbox_code")
                and route.get("mailbox_code") for route in routes
            ):
                parser.error("each Spore route must use the Intercell mailbox code pinned by the genesis")
            profile["bridge"]["spores"] = routes
        if args.intercell_mailboxes:
            intercell = json.loads(args.intercell_mailboxes.read_text())
            if not isinstance(intercell, dict) or not bridge.get("intercell_mailbox_code"):
                parser.error("Intercell mailbox code must be pinned by the genesis")
            profile["bridge"]["intercell"] = {
                "code": bridge["intercell_mailbox_code"],
                "dep": intercell["dep"],
                "mailboxes": intercell["mailboxes"],
            }
        if args.spore_routes or args.intercell_mailboxes:
            profile["bridge"]["reference_authority"] = {
                "generation": bridge["guardian_generation"],
                "guardians": bridge["guardians"],
            }
    print(json.dumps(profile, indent=2))


if __name__ == "__main__":
    main()
