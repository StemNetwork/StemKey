#!/usr/bin/env python3
"""Run native Android asset and shared-vault flows against four disposable STEM replicas."""

import argparse
import base64
import json
from pathlib import Path
import re
import subprocess
import sys

from bridge_localnet import CKB, FAUCET_ARG, Fixtures, L1, binary, ckb_hash, dependency, hex_bytes, le, output, point, script, script_hash, transaction, wallet_group, write_key
from fixture_wire import HEADER, QUERY, STATUS, cell, rpc
from jolteon_localnet import evidence_keys, write_configuration
from localnet import write_json
from native_bridge_localnet import start, wait_for
from wallet_devnet_localnet import WALLET_OWNER

ROOT = Path(__file__).resolve().parents[1]
ANDROID_APKS = ROOT / "wallet/android/app/build/outputs/apk"


def point_arg(value):
    return f"{value['tx_hash']}:{value['index']}"


def verify_mixed_payment(ports, output):
    match = re.search(r"Certified mixed payment (0x[0-9a-f]{64}) at height (\d+)", output)
    if match is None:
        raise ValueError("Android did not report a certified mixed payment")
    txid, height = match.groups()

    def outputs(port):
        cells = []
        for index in range(4):
            outpoint = txid + le(index, 4).hex()
            query = json.dumps({"path": "/stem/cell", "data": outpoint, "height": 0, "prove": False}).encode()
            value = rpc(port, QUERY, query).get("value")
            if value is None:
                return None
            record = json.loads(binary(value)).get("cell")
            if record is None:
                return None
            cells.append(record)
        return cells

    def replicas_agree():
        results = [outputs(port) for port in ports]
        return results[0] is not None and all(result == results[0] for result in results)

    wait_for(replicas_agree, "matching mixed-payment recipient Cells on all STEM replicas")
    print(f"Verified four recipient Cells for {txid} at height {height} across {len(ports)} STEM replicas")


def export_profile(args, port, genesis, lock_dep, deployments, l1):
    if l1 is None:
        l1_genesis, l1_dep, l1_port = hex_bytes(bytes([91]) * 32), lock_dep, 1
    else:
        block = l1.call("get_block_by_number", "0x0")
        l1_genesis, l1_dep, l1_port = block["header"]["hash"], point(block["transactions"][1]["hash"], 0), args.l1_port
    command = [
        sys.executable, ROOT / "wallet/profile.py", "--stem", args.binary, "--genesis", genesis,
        "--name", args.name, "--ckb-rpc", f"http://10.0.2.2:{l1_port}", "--ckb-hrp", "ckt",
        "--ckb-genesis", l1_genesis, "--ckb-secp-dep", point_arg(l1_dep),
        "--stem-host", "10.0.2.2", "--stem-port", str(port), "--stem-lock", args.lock,
        "--stem-lock-dep", point_arg(lock_dep),
    ]
    for flag, program, dep in deployments:
        command.extend([f"--{flag}", program, f"--{flag}-dep", point_arg(dep)])
    return subprocess.check_output(command)


def contract_fixture(args, port, profile, genesis, network, owner, foreign, key, records, funding, other, group):
    """Build a foreign-signed, typed issuance with independently resolvable Deps."""
    code = hex_bytes(ckb_hash(args.token.read_bytes()))
    seed = binary(funding["tx_hash"]) + le(int(funding["index"], 16), 4)
    controller = script(code, hex_bytes(b"SCT1\x02" + seed), "data")
    holding = script(code, hex_bytes(b"SCT1\x01" + seed), "data")
    name, ticker = b"Workshop credits", b"WORK"
    supply = b"SCS1" + bytes([0, len(name), len(ticker), 0]) + le(1000, 16) + le(250, 16) + le(0, 16) + name + ticker
    height = 2
    header = bytes.fromhex(rpc(port, HEADER, le(height, 8))["header"])
    anchor = hex_bytes(ckb_hash(b"Stem Header\0" + binary(network) + header))
    draft = args.output / "website-contract-draft.json"
    context = args.output / "website-contract-context.json"
    lock = args.output / "website-contract-lock.json"
    unsigned = args.output / "website-contract-unsigned.json"
    write_json(draft, {
        "inputs": [{"out_point": funding}, {"out_point": other}],
        "outputs": [cell(60 * CKB, owner, supply, [controller]), cell(40 * CKB, foreign, le(250, 16), [holding]),
                    cell(200 * CKB, foreign), cell(900 * CKB - CKB // 100, owner)],
        "cell_deps": [{"out_point": group, "dep_type": "dep_group"}],
        "header_deps": [anchor],
    })
    write_json(context, {"cells": records, "headers": [hex_bytes(header)]})
    write_json(lock, foreign)
    unsigned.write_bytes(subprocess.check_output([args.binary, "wallet", "build", "--request", draft]))
    foreign_group = int(binary(foreign["args"]) > binary(owner["args"]))
    transaction = json.loads(subprocess.check_output([
        args.binary, "wallet", "sign", "--genesis", genesis, "--transaction", unsigned,
        "--context", context, "--group-index", str(foreign_group), "--lock", lock, "--key-file", key,
    ]))
    if args.contract_merge:
        write_json(args.output / "foreign-contract-result.json", {"transaction": transaction, "signedGroup": foreign_group})
        transaction = json.loads(unsigned.read_bytes())
    request = {"chain": "stem", "genesis": json.loads(profile)["stem"]["genesis"], "transaction": transaction,
               "title": "Issue 250 workshop credits", "headers": [{"hash": anchor, "height": height}]}
    write_json(args.output / "website-contract-request.json", request)
    return base64.urlsafe_b64encode(json.dumps(request).encode()).decode()


def ckb_website_funds(args, l1):
    fixture = Fixtures(args)
    block = l1.call("get_block_by_number", "0x0")
    faucet, deps = block["transactions"][:2]
    faucet_index, funds = next((index, cell) for index, cell in enumerate(faucet["outputs"]) if cell["lock"]["args"] == FAUCET_ARG)
    secp = dependency(point(deps["hash"], 0), "dep_group")
    fee = CKB // 100
    wallet = dict(fixture.standard, args=WALLET_OWNER)
    foreign = fixture.owner_lock
    prepared = transaction([point(faucet["hash"], faucet_index)], [
        output(600 * CKB, wallet), output(200 * CKB, foreign), output(400 * CKB, wallet),
        output(int(funds["capacity"], 16) - 1200 * CKB - fee, fixture.standard),
    ], ["0x"] * 4, [secp])
    funding = l1.send(fixture.sign("fund-ckb-contract", prepared, [wallet_group(0, [fixture.faucet])]))
    return fixture, block, funding, secp, wallet, foreign


def ckb_contract_fixture(args, l1):
    fixture, block, funding, secp, wallet, foreign = ckb_website_funds(args, l1)
    fee = CKB // 100
    committed = l1.call("get_transaction", funding)["tx_status"]["block_hash"]
    args_bytes = hex_bytes(ckb_hash(le(0, 8) + binary(funding) + le(0, 4) + le(0, 8)))
    type_id = script(hex_bytes(bytes(25) + b"TYPE_ID"), args_bytes)
    draft = transaction([point(funding, index) for index in range(3)], [
        output(150 * CKB, wallet, type_id), output(240 * CKB, foreign), output(810 * CKB - fee, wallet),
    ], [hex_bytes(b"Workshop title"), "0x", "0x"], [secp])
    draft["inputs"][2]["since"] = "0x8000000000000001"
    draft["header_deps"] = [committed]
    witness_data = b"Reviewed details"
    witness_size = 20 + len(witness_data)
    draft["witnesses"] = [hex_bytes(b"".join(le(value, 4) for value in (witness_size, 16, 16, witness_size, len(witness_data))) + witness_data),
                          "0x", hex_bytes(b"Other wallet input"), hex_bytes(b"Original order")]
    signed = fixture.sign("website-ckb-contract", draft, [wallet_group(1, [fixture.owner])])
    if args.contract_merge:
        foreign_group = int(binary(foreign["args"]) > binary(wallet["args"]))
        write_json(args.output / "foreign-contract-result.json", {"transaction": signed["json"], "signedGroup": foreign_group})
    request = {"chain": "ckb", "genesis": block["header"]["hash"], "transaction": draft if args.contract_merge else signed["json"],
               "title": "Record a workshop title"}
    write_json(args.output / "website-contract-request.json", request)
    return base64.urlsafe_b64encode(json.dumps(request).encode()).decode()


def ckb_dao_fixture(args, l1):
    _, block, funding, secp, wallet, _ = ckb_website_funds(args, l1)
    code = l1.call("get_consensus")["dao_type_hash"]
    genesis_cells = block["transactions"][0]
    dao_index = next(i for i, cell in enumerate(genesis_cells["outputs"]) if cell["type"] is not None
                     and hex_bytes(script_hash(cell["type"])) == code)
    dao = script(code, "0x")
    draft = transaction([point(funding, 0)], [output(500 * CKB, wallet, dao), output(100 * CKB - CKB // 100, wallet)],
                        ["0x0000000000000000", "0x"], [secp, dependency(point(genesis_cells["hash"], dao_index))])
    request = {"chain": "ckb", "genesis": block["header"]["hash"], "transaction": draft, "title": "Deposit 500 CKB into Nervos DAO"}
    write_json(args.output / "dao-deposit-request.json", request)
    return base64.urlsafe_b64encode(json.dumps(request).encode()).decode()


def run(args):
    args.output.mkdir(parents=True)
    if args.governance is not None:
        args.asset, args.program, args.name = args.governance, "governance", "Stem devnet"
        test = "WalletDevnetTest#governanceWebsiteSignsExactStateAndReturnsToItsOrigin" if args.governance_apps else \
            "WalletDevnetTest#weightedCommunityVotesAndTreasuryExecuteOnStem"
        if args.governance_collectible_ballots:
            test = "WalletDevnetTest#governanceLocksTheChosenCollectiblesAndRefundsTheirExactTypes"
        flag = "stemWallet"
    elif args.shared_vault_lock is not None:
        args.asset, args.program, args.name = args.shared_vault_lock, "shared-vault-lock", "Stem vault devnet"
        test, flag = "WalletDevnetTest#stemVaultCoSignersAndTimeLocksConfirmOnStem", "stemWallet"
        if args.approval_relay:
            test = "WalletDevnetTest#pairedApprovalInboxReceivesCertifiedStemPayment"
        if args.browser_peer:
            test = "WalletDevnetTest#browserPeerReturnsExactStemProposalApprovals"
        if args.browser_websites:
            test = "WalletDevnetTest#browserWebsitesReturnSignaturesOnlyToOrigin"
        if args.browser_ckb_contract:
            args.name = "Nervos L1 contract devnet"
        if args.browser_messages:
            args.name = "Website message devnet"
            test = "WalletDevnetTest#browserMessagesSignExactTextOnlyForTheirOrigin"
        if args.message_link:
            args.name = "Message request devnet"
            test = "WalletDevnetTest#externalMessageLinksResumeAfterUnlockAndExport"
        if args.council:
            test = "WalletDevnetTest#stemCouncilDecisionsAndTreasuryMigrationAreCertified"
    elif args.collectible is not None:
        args.asset, args.program, args.name = args.collectible, "collectible", "Stem collectible devnet"
        test, flag = "WalletCollectibleTest", "stemCollectible"
    else:
        args.asset, args.program, args.name = args.token, "capped-token", "Stem token devnet"
        test, flag = "WalletCappedTokenTest", "stemCapped"
        if args.payment_collectible:
            args.name = "Stem mixed payment devnet"
            test, flag = "WalletNativePaymentAssetsTest#certifiesMixedNativePaymentAndChecksRecipientBalances", "stemMixedPayment"
        if args.browser_contract:
            args.name = "Stem contract devnet"
            test, flag = "WalletDevnetTest#browserWebsitesReturnSignaturesOnlyToOrigin", "stemWallet"
        if args.browser_funding:
            args.name = "Website funding devnet"
            test, flag = "WalletDevnetTest#browserFundingAccessCanBeGrantedAndRevoked", "stemWallet"
    if args.contract_import:
        args.name = ("CKB" if args.contract_import == "ckb" else "Stem") + " contract import"
        test, flag = "WalletDevnetTest#externalContractRequestsSignAndExportWithoutBroadcast", "stemWallet"
        if args.contract_merge:
            args.name = ("CKB" if args.contract_import == "ckb" else "Stem") + " signature merge"
            test = "WalletDevnetTest#externalContractCombinesIndependentSignatures"
        if args.paired_contract:
            args.name = ("CKB" if args.contract_import == "ckb" else "Stem") + " paired contract"
            test = "WalletDevnetTest#chromiumAndAndroidExchangeContractFilesAndSignatures" if args.browser_peer else \
                "WalletDevnetTest#pairedDevicesExchangeContractRequestsAndVerifiedSignatures"
        if args.contract_transfer:
            args.name = ("CKB" if args.contract_import == "ckb" else "Stem") + " contract transfer"
            test = "WalletDevnetTest#browserAndAndroidExchangeContractsWithReceivingCodes" if args.browser_peer else \
                "WalletDevnetTest#receivingCodesExchangeContractRequestsAndVerifiedSignatures"
        if args.contract_dao:
            args.name = "Nervos DAO devnet"
            test = "WalletDevnetTest#externalDaoDepositPrepareAndClaim"
    args.validators = 4
    keys = evidence_keys(args)
    ports = list(range(args.port, args.port + len(keys)))
    config = write_configuration(args.output, [key for key, _ in keys], ports, 300, 1600)
    network = hex_bytes(ckb_hash(f"STEM {args.program} wallet test".encode()))
    lock = args.lock.read_bytes()
    owner = script(hex_bytes(ckb_hash(lock)), WALLET_OWNER, "data")
    lock_dep, asset_dep, funding = [point(hex_bytes(bytes([101 + index]) * 32), 0) for index in range(3)]
    deployments = [(args.program, args.asset, asset_dep)]
    extra_programs = [("capped-token", args.vault_token), ("collectible", args.vault_collectible or args.payment_collectible)]
    for offset, (program_flag, program) in enumerate(extra_programs, 104):
        if program is not None:
            deployments.append((program_flag, program, point(hex_bytes(bytes([offset]) * 32), 0)))
    programs = [(program.read_bytes(), dep) for _, program, dep in deployments]
    development_cells = [
        {"out_point": lock_dep, "cell": cell((len(lock) + 200) * CKB, owner, lock)},
        {"out_point": funding, "cell": cell(1000 * CKB, owner)},
        *[{"out_point": dep, "cell": cell((len(program) + 200) * CKB, owner, program)} for program, dep in programs],
    ]
    if args.browser_funding:
        for index in range(1, 33):
            development_cells.append({"out_point": point(hex_bytes(bytes([143]) * 32), index), "cell": cell(10 * CKB, owner)})
        seed = bytes([142]) * 32 + le(0, 4)
        code = hex_bytes(ckb_hash(args.token.read_bytes()))
        holding = script(code, hex_bytes(b"SCT1\x01" + seed), "data")
        controller = script(code, hex_bytes(b"SCT1\x02" + seed), "data")
        supply = b"SCS1" + bytes([0, 8, 4, 0]) + le(1000, 16) + le(75, 16) + le(0, 16) + b"WorkshopWORK"
        development_cells.extend([
            {"out_point": point(hex_bytes(bytes([142]) * 32), 0), "cell": cell(120 * CKB, owner, le(75, 16), [holding])},
            {"out_point": point(hex_bytes(bytes([142]) * 32), 1), "cell": cell(120 * CKB, owner, supply, [controller])},
            {"out_point": point(hex_bytes(bytes([141]) * 32), 0), "cell": cell(10 * CKB, dict(owner, args=hex_bytes(bytes([1]) * 20)))},
        ])
    if args.browser_contract or args.contract_import == "stem":
        from cryptography.hazmat.primitives.asymmetric.ec import SECP256K1, derive_private_key
        from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

        raw = bytes([3]) * 32
        foreign_key = write_key(args.output, "contract-cosigner", raw)
        public = derive_private_key(int.from_bytes(raw, "big"), SECP256K1()).public_key()
        foreign = dict(owner, args=hex_bytes(ckb_hash(public.public_bytes(Encoding.X962, PublicFormat.CompressedPoint))[:20]))
        other, group = [point(hex_bytes(bytes([index]) * 32), 0) for index in (108, 109)]
        group_members = le(2, 4) + b"".join(binary(dep["tx_hash"]) + le(int(dep["index"], 16), 4) for dep in (lock_dep, asset_dep))
        development_cells.extend([
            {"out_point": other, "cell": cell(200 * CKB, foreign)},
            {"out_point": group, "cell": cell(60 * CKB, owner, group_members)},
        ])
    genesis = args.output / "genesis.json"
    write_json(genesis, {
        "chain_id": f"stem-wallet-{args.program}-devnet", "network_id": network, "genesis_time_ms": 1735689600000,
        "capacity": {"bond_per_byte": 1_000_000, "state_overhead": 80},
        "limits": {"transaction_count": 64, "transaction_bytes": 2 * 1024 * 1024,
                   "transaction_cycles": 30_000_000, "block_cycles": 500_000_000, "cell_reads": 1024,
                   "cell_read_bytes": 64 * 1024 * 1024, "cell_write_bytes": 4 * 1024 * 1024,
                   "header_dep_age": 256 if args.browser_contract or args.contract_import == "stem" else 64},
        "development_validators": [{"ed25519": hex_bytes(key), "power": 1} for key, _ in keys],
        "development_cells": development_cells,
    })
    nodes = []
    l1 = None
    browser = None
    mixed_device_port = None
    adb = ["adb", "-s", args.serial]
    try:
        if args.l1 is not None:
            args.l1_port = args.port + 10
            args.ckb_indexer = True
            if args.contract_dao:
                args.ckb_epoch_length = 2
            l1 = L1(args)
        profile = export_profile(args, ports[0], genesis, lock_dep, deployments, l1)
        if any(hex_bytes(ckb_hash(program)).encode() not in profile for program, _ in programs):
            raise ValueError("Wallet profile does not pin the deployed programs")
        for index, (_, key) in enumerate(keys):
            command = [args.binary, "run", "--home", args.output / f"node-{index}", "--genesis", genesis,
                       "--configuration", config, "--key-file", key, "--initialize"]
            if index == 0:
                command.append("--archive")
            nodes.append(start(args, command, f"node-{index}.log"))
        wait_for(lambda: all(rpc(port, STATUS).get("height", 0) >= 2 for port in ports), "STEM devnet", 35)
        if args.payment_collectible:
            assigned = subprocess.check_output([*adb, "reverse", "--no-rebind", "tcp:0", f"tcp:{ports[0]}"], text=True)
            mixed_device_port = int(assigned.strip().removeprefix("tcp:"))
            forwarded = json.loads(profile)
            forwarded["stem"].update(host="127.0.0.1", port=mixed_device_port)
            profile = json.dumps(forwarded).encode()
        (args.output / "wallet-profile.json").write_bytes(profile)
        for apk in ("debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"):
            subprocess.run([*adb, "install", "-r", "-t", ANDROID_APKS / apk], check=True)
        if args.shared_vault_lock is not None or args.governance is not None or args.browser_contract or args.browser_funding or args.contract_import:
            subprocess.run([*adb, "shell", "pm", "clear", "org.stem.wallet.dev.acceptance"], check=True)
        log = args.output / "android.log"
        relay = ["-e", "stemPeerRelay", args.approval_relay] if args.approval_relay else []
        if args.contract_import:
            if args.contract_import == "stem":
                contract = contract_fixture(args, ports[0], profile, genesis, network, owner, foreign, foreign_key,
                                            development_cells, funding, other, group)
            elif args.contract_dao:
                contract = ckb_dao_fixture(args, l1)
            else:
                contract = ckb_contract_fixture(args, l1)
            relay.extend(["-e", "stemExternalContract", contract])
            if args.contract_merge:
                remote = base64.urlsafe_b64encode((args.output / "foreign-contract-result.json").read_bytes()).decode()
                relay.extend(["-e", "stemExternalSignature", remote])
        if args.browser_peer:
            relay.extend(["-e", "stemBrowserPeer", "true"])
            if args.browser_websites:
                relay.extend(["-e", "stemBrowserSite", args.browser_websites[0]])
            if args.browser_contract:
                contract = contract_fixture(args, ports[0], profile, genesis, network, owner, foreign, foreign_key,
                                            development_cells, funding, other, group)
                relay.extend(["-e", "stemBrowserContract", contract])
            if args.browser_ckb_contract:
                relay.extend(["-e", "stemBrowserContract", ckb_contract_fixture(args, l1)])
            if args.browser_funding:
                ckb_website_funds(args, l1)
                relay.extend(["-e", "stemBrowserFunding", "true"])
            if args.browser_messages:
                relay.extend(["-e", "stemBrowserMessages", "true"])
            browser_scenario = "funding" if args.browser_funding else "messages" if args.browser_messages else None
            browser_args = [*(args.browser_websites or []), *([browser_scenario] if browser_scenario else [])]
            if args.paired_contract:
                browser_args = ["", "", "", "paired-contract"]
            elif args.contract_transfer:
                browser_args = ["", "", "", "contract-transfer"]
            browser = start(args, ["node", ROOT / "tools/wallet_browser_peer.mjs", args.browser_peer, args.serial,
                                   args.approval_relay, args.output, *browser_args], "browser.log")
        websites = ["-e", "stemGovernanceWebsite", "true", "-e", "stemAppFixture", args.governance_apps[0], "-e", "stemCommunityFixture", args.governance_apps[1]] \
            if args.governance_apps else []
        if args.governance_invitations:
            relay.extend(["-e", "stemGovernanceInvitations", "true"])
        with log.open("w") as stream:
            result = subprocess.run([*adb, "shell", "am", "instrument", "-w", "-r",
                "-e", "class", f"org.stem.wallet.{test}", "-e", f"{flag}Profile",
                base64.urlsafe_b64encode(profile).decode(), "-e", f"{flag}Screens", "true", *relay, *websites,
                "org.stem.wallet.dev.acceptance.test/androidx.test.runner.AndroidJUnitRunner"], stdout=stream, stderr=subprocess.STDOUT)
        output = log.read_text()
        if result.returncode != 0 or "OK (1 test)" not in output or "AssumptionViolatedException" in output:
            raise RuntimeError(f"Android {args.program} test failed. See {log}")
        if args.payment_collectible:
            verify_mixed_payment(ports, output)
        if args.paired_contract and not args.browser_peer and "Paired contract proved both signatures " not in output:
            raise RuntimeError(f"Android did not verify the paired contract. See {log}")
        if args.contract_transfer and ("Browser code contract " if args.browser_peer else "Receiving code proved both signatures ") not in output:
            raise RuntimeError(f"Android did not verify the receiving-code exchange. See {log}")
        if args.contract_merge and not (args.paired_contract or args.contract_transfer) and "Merged contract signatures " not in output:
            raise RuntimeError(f"Android did not verify the merged contract. See {log}")
        if args.contract_dao and not all(f"External DAO {kind} " in output for kind in ("deposit", "prepare", "claim")):
            raise RuntimeError(f"Android did not confirm all three DAO transactions. See {log}")
        if args.contract_import and not (args.contract_merge or args.contract_dao) and "External contract export " not in output:
            raise RuntimeError(f"Android did not verify the exported contract. See {log}")
        if args.council and not all(f"STEM council {kind} " in output for kind in ("resolution", "rules")):
            raise RuntimeError(f"Android council transactions did not certify. See {log}")
        governance_output = output.casefold()
        if args.governance_apps and not all(f"stem governance website {kind} " in governance_output for kind in ("proposal", "release", "payment", "archive")):
            raise RuntimeError(f"Android governance website signing did not certify its returned transactions. See {log}")
        if args.governance_apps and args.vault_collectible and "stem governance website collectible vote " not in governance_output:
            raise RuntimeError(f"Android governance website did not certify an exact collectible vote. See {log}")
        if args.governance_invitations and "stem governance invitation " not in governance_output:
            raise RuntimeError(f"Android did not finish reviewing and joining from the invitation. See {log}")
        if args.governance_collectible_ballots and "collectible ballot selected, certified and refunded" not in governance_output:
            raise RuntimeError(f"Android collectible ballot workflow did not certify exact voting assets. See {log}")
        if args.governance and not (args.governance_apps or args.governance_invitations or args.governance_collectible_ballots) and not all(f"stem governance {kind} " in governance_output for kind in
                                       ("created", "proposal", "vote", "released", "executed", "archived", "rules")):
            raise RuntimeError(f"Android weighted governance workflow did not certify. See {log}")
        if args.vault_token and args.shared_vault_lock and not args.council and not all(f"STEM vault {kind} payment" in output for kind in ("token", "collectible")):
            raise RuntimeError(f"Android vault asset payouts did not run. See {log}")
        browser_event = "Browser paired payment"
        if args.paired_contract:
            browser_event = "Browser paired contract"
        elif args.contract_transfer:
            browser_event = "Browser code contract"
        elif args.browser_funding:
            browser_event = "Website funding access"
        elif args.browser_messages:
            browser_event = "Website message proofs"
        elif args.browser_contract or args.browser_ckb_contract:
            browser_event = "Website peer contract"
        elif args.browser_websites:
            browser_event = "Website peer payment"
        if args.browser_peer and (f"walletDevnetTransactions={browser_event} " not in output or browser.wait(timeout=20)):
            raise RuntimeError(f"Browser and Android did not complete the paired workflow. See {log} and browser.log")
        if args.approval_relay and not (args.browser_peer or args.paired_contract or args.contract_transfer) and "walletDevnetTransactions=Paired payment " not in output:
            raise RuntimeError(f"Android approval inbox did not submit its STEM payment. See {log}")
    finally:
        if mixed_device_port is not None:
            subprocess.run([*adb, "reverse", "--remove", f"tcp:{mixed_device_port}"], check=False)
        if browser is not None and browser.poll() is None:
            browser.terminate()
            try:
                browser.wait(timeout=10)
            except subprocess.TimeoutExpired:
                browser.kill()
                browser.wait()
        for node in nodes:
            if node.poll() is None:
                node.terminate()
        for node in nodes:
            try:
                node.wait(timeout=10)
            except subprocess.TimeoutExpired:
                node.kill()
                node.wait()
        if l1 is not None:
            l1.stop()


if __name__ == "__main__":
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--serial", required=True)
    options.add_argument("--port", type=int, default=23480)
    options.add_argument("--l1", type=lambda value: Path(value).resolve(), help="optional CKB devnet binary")
    for argument in ("output", "binary", "lock"):
        options.add_argument(f"--{argument}", type=lambda value: Path(value).resolve(), required=True)
    programs = options.add_mutually_exclusive_group(required=True)
    programs.add_argument("--token", type=lambda value: Path(value).resolve())
    programs.add_argument("--collectible", type=lambda value: Path(value).resolve())
    programs.add_argument("--shared-vault-lock", type=lambda value: Path(value).resolve())
    programs.add_argument("--governance", type=lambda value: Path(value).resolve())
    options.add_argument("--payment-collectible", type=lambda value: Path(value).resolve(),
                         help="with --token, certify a mixed payment of both native assets and capacity")
    options.add_argument("--vault-token", type=lambda value: Path(value).resolve())
    options.add_argument("--vault-collectible", type=lambda value: Path(value).resolve())
    options.add_argument("--approval-relay", help="test paired approvals with the HTTPS relay reachable from the Android device")
    options.add_argument("--browser-peer", type=lambda value: Path(value).resolve(), metavar="CHROMIUM",
                         help="pair Android with the unpacked extension in Chromium")
    options.add_argument("--browser-websites", nargs=3, metavar=("PRIMARY_HTTPS", "OTHER_HTTPS", "CERTIFICATE"),
                         help="exercise external website requests through the paired browser")
    options.add_argument("--browser-contract", action="store_true", help="site submits a generic two-signer capped-token transaction")
    options.add_argument("--browser-ckb-contract", action="store_true", help="site submits a generic two-signer Nervos L1 Type ID transaction")
    options.add_argument("--browser-funding", action="store_true", help="site reads approved account funding on both networks")
    options.add_argument("--browser-messages", action="store_true", help="site verifies two address message proofs")
    options.add_argument("--message-link", action="store_true", help="open a message link through Android and export its proof")
    options.add_argument("--contract-import", choices=("stem", "ckb"), help="import and export a typed contract through Android")
    options.add_argument("--contract-merge", action="store_true", help="combine and verify independently signed contract variants")
    options.add_argument("--paired-contract", action="store_true", help="exchange contract requests and signatures through paired devices")
    options.add_argument("--contract-transfer", action="store_true", help="exchange contracts and verified signatures using one-time codes")
    options.add_argument("--contract-dao", action="store_true", help="sign and confirm a Nervos DAO deposit, preparation, and claim")
    options.add_argument("--council", action="store_true", help="test a certified STEM council and migrate its typed treasury")
    options.add_argument("--governance-apps", nargs=2, metavar=("COMMUNITY_HTTPS", "OTHER_HTTPS"),
                         help="exercise the governance website and an independent HTTPS origin")
    options.add_argument("--governance-invitations", action="store_true", help="run the governance flow through verified invitation acceptance")
    options.add_argument("--governance-collectible-ballots", action="store_true", help="verify explicit collectible ballots and refunds")
    arguments = options.parse_args()
    if arguments.payment_collectible and (not arguments.token or arguments.browser_contract or arguments.browser_funding
                                           or arguments.contract_import):
        options.error("A mixed payment requires --token and a standalone wallet run")
    if (arguments.vault_token or arguments.vault_collectible) and not (arguments.shared_vault_lock or arguments.governance):
        options.error("Vault asset programs require --shared-vault-lock or --governance")
    if arguments.shared_vault_lock and bool(arguments.vault_token) != bool(arguments.vault_collectible):
        options.error("Supply both vault asset programs for the combined test")
    if arguments.governance_apps and not arguments.governance:
        options.error("Governance websites require --governance")
    if arguments.governance_invitations and (not arguments.governance or arguments.governance_apps):
        options.error("Governance invitations require --governance without the website fixture")
    if arguments.governance_collectible_ballots and (not arguments.governance or not arguments.vault_collectible or not arguments.l1 or
                                                      arguments.governance_apps or arguments.governance_invitations):
        options.error("Collectible ballots require --governance, --vault-collectible and --l1")
    if arguments.governance and not (arguments.governance_apps or arguments.governance_collectible_ballots) and not arguments.vault_token:
        options.error("The governance test requires a capped-token program with --vault-token")
    if arguments.approval_relay and not (arguments.browser_contract or arguments.browser_funding or arguments.paired_contract or arguments.contract_transfer) and (not arguments.shared_vault_lock or arguments.vault_token):
        options.error("Paired approvals use a separate shared-vault test")
    if arguments.browser_peer and not arguments.approval_relay:
        options.error("Chromium pairing requires --approval-relay")
    if arguments.browser_websites and not arguments.browser_peer:
        options.error("External websites require --browser-peer")
    if arguments.browser_contract and not (arguments.token and arguments.browser_websites):
        options.error("The browser contract test requires --token and --browser-websites")
    if arguments.browser_ckb_contract and not (arguments.l1 and arguments.shared_vault_lock and arguments.browser_websites):
        options.error("The Nervos L1 contract test requires --l1, --shared-vault-lock and --browser-websites")
    if arguments.browser_funding and not (arguments.token and arguments.l1 and arguments.browser_websites):
        options.error("The website funding test requires --token, --l1 and --browser-websites")
    if arguments.browser_messages and not (arguments.shared_vault_lock and arguments.l1 and arguments.browser_websites):
        options.error("The website message test requires --l1, --shared-vault-lock and --browser-websites")
    if arguments.message_link and not arguments.shared_vault_lock:
        options.error("The external message link test requires --shared-vault-lock")
    if arguments.contract_import == "stem" and not arguments.token:
        options.error("The STEM import test requires --token")
    if arguments.contract_import == "ckb" and not (arguments.l1 and arguments.shared_vault_lock):
        options.error("The Nervos L1 import test requires --l1 and --shared-vault-lock")
    if arguments.contract_merge and not arguments.contract_import:
        options.error("The signature merge test requires --contract-import")
    if arguments.paired_contract and not (arguments.contract_merge and arguments.approval_relay):
        options.error("The paired contract test requires --contract-merge and --approval-relay")
    if arguments.contract_transfer and (not arguments.contract_merge or not arguments.approval_relay or arguments.paired_contract or arguments.browser_websites):
        options.error("The receiving-code test requires --contract-merge and --approval-relay without pairing")
    if arguments.contract_dao and (arguments.contract_import != "ckb" or arguments.contract_merge):
        options.error("The Nervos DAO test requires --contract-import ckb on its own")
    if arguments.council and not (arguments.shared_vault_lock and arguments.vault_token and arguments.vault_collectible):
        options.error("The council test requires the shared vault lock and both vault asset programs")
    run(arguments)
