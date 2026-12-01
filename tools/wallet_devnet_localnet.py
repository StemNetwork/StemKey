"""Fund and relay the Android wallet acceptance run on a disposable bridge."""

from dataclasses import dataclass
import json
from pathlib import Path
import re
import shlex
import signal
import subprocess
import sys
import time

from bridge_localnet import (CKB, FEE, binary, ckb_hash, dependency, hex_bytes, le, output, packed_script, point, script,
                             transaction, wallet_group)
from fixture_wire import cell, native_script
from localnet import run, write_json
from native_bridge_localnet import attest_confirmed_payout, attain_mint, deposit_and_mint, lane_proof, start, wait_for

ROOT = Path(__file__).resolve().parents[1]
WALLET_OWNER = "0x196f6c1f21f7dbf0df814539b840059facbafc24"
WALLET_FUNDING = 2500 * CKB
WALLET_TRANSFER = 500 * CKB
WALLET_ACTIONS = {"CKB payment", "Stem payment", "Deposit", "Withdrawal", "Payout"}
XUDT_ACTIONS = {"xUDT deposit", "xUDT withdrawal", "xUDT payout"}
SPORE_ACTIONS = {"Spore CKB transfer", "Spore deposit", "Spore import", "Spore transfer", "Spore return", "Spore release"}
SPACE_ACTIONS = {"Shared payment", "Time lock payment"}
INTERCELL_ACTIONS = {"CKB message", "STEM import", "STEM message", "CKB delivery"}
MARKET_ACTIONS = {"Fee funding", "AMM swap", "AMM rejected swap", "CLOB place", "CLOB cancel", "Fee return"}
STAKE_ACTIONS = {"Validator register", "Validator increase", "Delegate", "Reduce", "Unbond", "Validator exit", "Validator withdraw"}
REWARD_ACTIONS = {"Reward accrual", "Reward redemption", "Reward payout"}
TX_ID = r"(0x[0-9a-f]{64})"
XUDT_ISSUED, XUDT_DEPOSITED, XUDT_RETURNED = 1200, 900, 525
XUDT_MIXED_TRANSFER = 225


@dataclass
class WalletRoute:
    name: str
    lane: str
    vault: dict
    fee_input: dict
    deposit_lock: dict
    deposit_data: str
    wrapped_dep: dict | None = None
    escrow_input: dict | None = None
    mint: dict | None = None
    checkpoint: dict | None = None
    pending: str | None = None
    result: dict | None = None


def fund_ckb(l1, fixture, vault):
    lock = dict(fixture.standard, args=WALLET_OWNER)
    outputs = [output(WALLET_FUNDING, lock), output(vault["change"] - WALLET_FUNDING - FEE, fixture.standard)]
    tx = transaction([vault["change_point"]], outputs, ["0x", "0x"], [vault["secp"]])
    return l1.send(fixture.sign("android-ckb-funding", tx, [wallet_group(0, [fixture.faucet])]))


def fund_xudt(l1, fixture, token):
    wallet_lock = dict(fixture.standard, args=WALLET_OWNER)
    carrying = 1000 * CKB
    escrow = token["escrow_capacity"]
    outputs = [output(carrying, wallet_lock, token["l1_type"]), output(escrow, token["escrow_lock"], token["l1_type"]),
               output(token["fee_capacity"] - carrying - escrow - FEE, fixture.standard)]
    tx = transaction([token["issuance"]], outputs, [hex_bytes(le(XUDT_ISSUED, 16)), hex_bytes(bytes(16)), "0x"],
                     [token["token_dep"], token["secp"]])
    funded = l1.send(fixture.sign("android-xudt-funding", tx, [wallet_group(0, [token["issuer"]])]))
    return point(funded, 0), point(funded, 1)


def export_profile(args, l1, vault, spec_path, lock_dep, client, relay, token=None, wrapped_dep=None,
                   *, spore=None, intercell=None, markets=None, checkpoint_depth=None, stake_registry=None, shared_vault_dep=None,
                   payment_deps=None):
    checkpoint = args.output / "wallet-checkpoint-type.json"
    write_json(checkpoint, relay.type)
    profile = args.output / "wallet-profile.json"

    def outpoint_text(value):
        return f"{value['tx_hash']}:{value['index']}"

    command = [sys.executable, ROOT / "wallet/profile.py", "--stem", args.binary, "--genesis", spec_path,
               "--name", "Android bridge devnet", "--ckb-rpc", l1.url, "--ckb-hrp", "ckt",
               "--ckb-secp-dep", outpoint_text(vault["secp"]["out_point"]), "--stem-host", "127.0.0.1",
               "--stem-port", str(client.port), "--stem-lock", args.native_lock,
               "--stem-lock-dep", outpoint_text(lock_dep), "--checkpoint-type", checkpoint]
    if checkpoint_depth is None:
        command += ["--vault-code-dep", outpoint_text(vault["vault_code"]["out_point"])]
    else:
        command += ["--ckb-genesis", vault["genesis"], "--checkpoint-confirmations", str(checkpoint_depth)]
    if token is not None:
        assets = args.output / "wallet-xudt-lane.json"
        write_json(assets, [{"l1_type": token["l1_type"], "l1_dep": token["token_dep"], "wrapped_dep": wrapped_dep,
                            "payout_gate_dep": token["gate_dep"]["out_point"], "symbol": "XUDT", "decimals": 0}])
        command += ["--xudt-lanes", assets]
    if spore is not None:
        routes = args.output / "wallet-spore-route.json"
        write_json(routes, [spore])
        command += ["--spore-routes", routes]
    if intercell is not None:
        mailbox = args.output / "wallet-intercell-mailbox.json"
        write_json(mailbox, intercell)
        command += ["--intercell-mailboxes", mailbox]
    if markets is not None:
        command += ["--markets", markets]
    if stake_registry is not None:
        command += ["--stake-registry-dep", outpoint_text(stake_registry)]
    if shared_vault_dep is not None:
        command += ["--shared-vault-lock", args.android_stem_space_assets, "--shared-vault-lock-dep", outpoint_text(shared_vault_dep)]
    if payment_deps is not None:
        for name, program, dep in zip(("capped-token", "collectible"), args.android_mixed_payment, payment_deps, strict=True):
            command += [f"--{name}", program, f"--{name}-dep", outpoint_text(dep)]
    raw = run(*command)
    profile.write_text(raw + "\n")
    return profile


def find_deposit(l1, lock, data, type_=None):
    query = {"script": lock, "script_type": "lock", "script_search_mode": "exact", "with_data": True}
    rows = l1.call("get_cells", query, "asc", "0x10")["objects"]
    matches = [row for row in rows if row["output_data"] == data
               and int(row["output"]["capacity"], 16) == WALLET_TRANSFER and row["output"]["type"] == type_]
    if len(matches) > 1:
        raise RuntimeError("More than one matching Android wallet deposit Cell")
    return matches[0] if matches else None


def mint_wallet_deposit(args, l1, fixture, route, spec_path, client, anchor, custody, deposit):
    vault, current = route.vault, route.vault["vault"]
    live_vault = l1.call("get_live_cell", point(current, 0), True)["cell"]
    fee = l1.call("get_live_cell", route.fee_input, False)["cell"]["output"]
    capacity = int(live_vault["output"]["capacity"], 16) + WALLET_TRANSFER
    inputs = [point(current, 0), deposit["out_point"]]
    outputs = [output(capacity, vault["lock"], vault["type"])]
    data = [live_vault["data"]["content"]]
    if route.escrow_input is None:
        deps = [vault["deposit_code"]]
    else:
        inputs.append(route.escrow_input)
        outputs.append(output(vault["escrow_capacity"], vault["escrow_lock"], vault["l1_type"]))
        data.append(route.deposit_data)
        deps = [vault["gate_dep"], vault["token_dep"]]
    fee_index = len(inputs)
    inputs.extend([route.fee_input, custody])
    outputs.extend([output(int(fee["capacity"], 16) - FEE, fixture.standard), output(vault["authorization"], vault["custody"])])
    tx = transaction(inputs, outputs, data + ["0x", "0x"], [vault["vault_code"], *deps, vault["multisig"], vault["secp"]])
    groups = [wallet_group(fee_index + 1, fixture.l1_keys[:2], hex_bytes(fixture.multisig_prefix)),
              wallet_group(fee_index, [fixture.faucet])]
    name = f"android-{route.name}"
    consolidation = l1.send(fixture.sign(f"{name}-consolidation", tx, groups))
    _, minted, votes, _ = attain_mint(args, l1, fixture, vault, spec_path, route.lane, consolidation, client, name,
                                      anchor["confirmed_height"], anchor["confirmed_hash"],
                                      [dependency(route.wrapped_dep)] if route.wrapped_dep else [])
    return {"deposit": deposit["out_point"], "consolidation": consolidation,
            "mint": minted, "custody": point(consolidation, len(outputs) - 1), "anchor": votes[0]["mint"]}


def pending_withdrawal(client, lane):
    key = hex_bytes(binary(lane) + le(0, 8))
    result = client.query("/stem/bridge-withdrawal", data=key, prove=True)
    if "error" in result:
        raise RuntimeError(result["error"])
    return result["height"], json.loads(bytes.fromhex(result["value"]))["record"]


def read_android_transactions(path, expected):
    text = path.read_text()
    report = text.partition("INSTRUMENTATION_STATUS: walletDevnetTransactions=")[2]
    matches = re.findall(r"^([\w ]+) (0x[0-9a-f]{64})\s*$", report, re.MULTILINE)
    ids = dict(matches)
    if len(matches) != len(expected) or ids.keys() != expected or len(set(ids.values())) != len(expected):
        raise RuntimeError(f"Incomplete Android transaction report in {path}")
    return ids


def start_android(args, profile, *options):
    log = args.output / "android-wallet-acceptance.log"
    command = [sys.executable, ROOT / "wallet/acceptance.py", "android-devnet", "--profile", profile,
               "--serial", args.android_serial, "--adb", args.android_adb,
               "--stage-timeout", str(args.android_stage_timeout), *options]
    android = start(args, command, log.name)
    print(f"Android wallet acceptance is running. See {log}", flush=True)
    return android, log


def stop_android(android):
    if android.poll() is None:
        android.send_signal(signal.SIGINT)
        try:
            android.wait(timeout=8)
        except subprocess.TimeoutExpired:
            android.kill()
            android.wait()


def await_ckb_index(l1):
    ready_height = int(l1.call("get_tip_block_number"), 16)
    wait_for(lambda: int((l1.call("get_indexer_tip") or {}).get("block_number", "0x0"), 16) >= ready_height,
             "CKB Indexer catching up before the Android run")


class AndroidRelaySession:
    def __init__(self, args, l1, profile, scenario, *options):
        self.args, self.l1, self.profile, self.scenario = args, l1, profile, scenario
        self.events = args.output / "android-wallet-events.log"
        self.options = options

    def __enter__(self):
        await_ckb_index(self.l1)
        self.android, self.log = start_android(self.args, self.profile, f"--{self.scenario}", *self.options, "--events-file", self.events)
        return self

    def __exit__(self, *_):
        stop_android(self.android)

    def stage(self, description, check, *, stages=1, startup=False, mine=False):
        deadline = time.monotonic() + stages * self.args.android_stage_timeout + (1200 if startup else 0)
        while time.monotonic() < deadline:
            if result := check():
                return result
            if self.android.poll() is not None:
                if result := check():
                    return result
                raise RuntimeError(f"Android exited while waiting for {description}. See {self.log}")
            if mine:
                self.l1.mine(1)
            time.sleep(.40)
        raise TimeoutError(f"Timed out waiting for {description}. See {self.log}")

    def event(self, description, event, fields, **wait):
        pattern = re.compile(rf"^INSTRUMENTATION_STATUS: {event}={fields}\r?$", re.MULTILINE)

        def find():
            if self.events.is_file():
                return pattern.search(self.events.read_text(encoding="utf-8", errors="replace"))
            return None

        return self.stage(description, find, **wait).groups()

    def committed_ckb(self, description, tx):
        def committed():
            result = self.l1.call("get_transaction", tx)
            state = (result or {}).get("tx_status", {}).get("status")
            if state == "rejected":
                raise RuntimeError(f"CKB rejected {tx}. See {self.log}")
            return result["transaction"] if state == "committed" else None

        return self.stage(description, committed, mine=True)

    def upload_file(self, tx, path):
        destination = f"files/wallet-devnet-{self.scenario}-{tx}.json"
        temporary = destination + ".tmp"
        upload = shlex.join(["run-as", "org.stem.wallet.dev.acceptance", "sh", "-c",
                             f"cat > {temporary} && mv {temporary} {destination}"])
        subprocess.run([self.args.android_adb, "-s", self.args.android_serial, "shell", "-T", upload],
                       input=path.read_bytes(), check=True, timeout=20)

    def completed(self, expected):
        self.stage("Android verification", lambda: self.android.poll() is not None, stages=5, mine=True)
        if self.android.returncode:
            raise RuntimeError(f"Android wallet acceptance exited with status {self.android.returncode}. See {self.log}")
        return read_android_transactions(self.log, expected)


def spore_wallet_round(args, l1, profile, confirm_deposit, redeem):
    with AndroidRelaySession(args, l1, profile, "spore") as device:
        transfers = device.event("both same-chain CKB Spore transfers", "walletDevnetSporeCkbTransfers",
                                 f"{TX_ID} {TX_ID}", startup=True, mine=True)
        (deposit,) = device.event("the signed CKB Spore deposit", "walletDevnetSubmission",
                                  f"Deposit Spore {TX_ID}", mine=True)
        custody_tx = device.committed_ckb("CKB Spore custody confirmation", deposit)
        custody, votes = confirm_deposit(deposit, custody_tx, transfers)
        device.upload_file(deposit, votes)
        returning, message = device.event("the certified STEM Spore return", "walletDevnetSporeReturn",
                                          f"{TX_ID} {TX_ID}", stages=8, mine=True)
        released = redeem(deposit, message)
        ids = device.completed(SPORE_ACTIONS)
        if (ids["Spore CKB transfer"], ids["Spore deposit"], ids["Spore return"], ids["Spore release"]) != (
                transfers[-1], deposit, returning, released["hash"]):
            raise RuntimeError("Android Spore transaction report differs from the verified deposit and release")
        return {"profile": profile.name, "log": device.log.name, "transactions": ids,
                "custody": custody, "approvals": votes.name, "message": message, "release": released}


def spaces_wallet_round(args, l1, profile):
    with AndroidRelaySession(args, l1, profile, "spaces") as device:
        (record,) = device.event("the approved time-locked transaction", "walletDevnetTimeLock", r"(\{[^\r\n]+\})",
                                 startup=True, mine=True)
        locked = json.loads(record)
        early = locked["transaction"]
        median_seconds = int(l1.call("get_blockchain_info")["median_time"], 16) // 1000
        if median_seconds >= locked["unlock"]:
            raise RuntimeError("The early time-lock probe ran after the unlock")
        try:
            l1.call("send_transaction", early, "passthrough")
        except RuntimeError as error:
            if "immature" not in str(error).lower():
                raise
            rejection = str(error)
        else:
            raise RuntimeError("Nervos L1 accepted the transaction before the unlock")
        ids = device.completed(SPACE_ACTIONS)
        later = l1.call("get_transaction", ids["Time lock payment"])["transaction"]
        if any(later.get(key) != value for key, value in early.items()):
            raise RuntimeError("The eventual payment differs from the early time-locked transaction")
        return {"profile": profile.name, "log": device.log.name, "transactions": ids,
                "early_rejection": rejection, "unlock": locked["unlock"],
                "inclusion": {name: l1.prove_committed(tx) for name, tx in ids.items()}}


def space_assets_wallet_round(args, l1, profile, asset_type, token=False):
    with AndroidRelaySession(args, l1, profile, "space-assets") as device:
        ids = device.completed({"Space funding", "Asset funding", "Asset payment"})
        vault_lock = l1.call("get_transaction", ids["Space funding"])["transaction"]["outputs"][0]["lock"]
        funding = l1.call("get_transaction", ids["Asset funding"])["transaction"]
        sources = [(index, row) for index, row in enumerate(funding["outputs"]) if row["type"] == asset_type and row["lock"] == vault_lock]
        if len(sources) != 1:
            raise RuntimeError("The Android funding did not create one typed vault Cell")
        source_index, source = sources[0]
        data = funding["outputs_data"][source_index]
        payment = l1.call("get_transaction", ids["Asset payment"])["transaction"]
        point_used = point(ids["Asset funding"], source_index)
        if (point_used not in [entry["previous_output"] for entry in payment["inputs"]]
                or l1.call("get_live_cell", point_used, True)["status"] == "live"):
            raise RuntimeError("The agreed transaction did not consume the funded treasury asset")
        payout = payment["outputs"][0]
        if payout["type"] != asset_type or payout["lock"] == vault_lock:
            raise RuntimeError("The first output did not transfer the original asset out of the treasury")
        live = l1.call("get_live_cell", point(ids["Asset payment"], 0), True)
        if live["status"] != "live" or live["cell"]["output"] != payout:
            raise RuntimeError("The typed payout is not live")
        if token:
            change = payment["outputs"][1]
            if (data != hex_bytes(le(250, 16)) or payment["outputs_data"][:2] != [hex_bytes(le(125, 16))] * 2
                    or change["lock"] != vault_lock or change["type"] != asset_type
                    or l1.call("get_live_cell", point(ids["Asset payment"], 1), True)["status"] != "live"):
                raise RuntimeError("xUDT payout and typed treasury change differ from the approved amounts")
        elif live["cell"]["data"]["content"] != data or int(payout["capacity"], 16) < int(source["capacity"], 16):
            raise RuntimeError("The Spore's content or carried capacity changed during approval")
        return {"profile": profile.name, "log": device.log.name, "transactions": ids,
                "inclusion": {name: l1.prove_committed(tx) for name, tx in ids.items()}}


def stem_space_assets_wallet_round(args, l1, profile, client, seed, *, spore_data=None):
    with AndroidRelaySession(args, l1, profile, "stem-space-assets") as device:
        bridge = seed(device)
        ids = device.completed({"Space funding", "Asset funding", "Asset payment"})

        def live(tx, index):
            key = tx + le(index, 4).hex()
            query = client.query("/stem/cell", data=key, prove=True)
            result = json.loads(bytes.fromhex(query["value"]))
            if not result.get("cell") or not result.get("proof") or not binary(result["cell"]).startswith(binary(key)):
                raise RuntimeError("The approved asset output is not live on STEM")
            return {"height": query["height"], "finality": client.finality(query["height"])["proof"], **result}

        expected = [le(125, 16)] * 2 if spore_data is None else [spore_data]
        outputs = [live(ids["Asset payment"], index) for index in range(len(expected))]
        for output, content in zip(outputs, expected, strict=True):
            if not binary(output["cell"]).endswith(le(len(content), 4) + content):
                raise RuntimeError("The live recipient or change Cell differs from the original approved asset")
        return {"profile": profile.name, "log": device.log.name, "transactions": ids, "bridge": bridge, "outputs": outputs}


def mixed_payment_wallet_round(args, l1, profile, replicas, seed, token):
    with AndroidRelaySession(args, l1, profile, "mixed-payment") as device:
        bridge = seed(device)
        payment, height, sent, change = device.event("the certified mixed payment", "walletDevnetMixedPayment",
                                                      rf"{TX_ID} (\d+) (\d+) (\d+)")
        ids = device.completed({"xUDT deposit", "Mixed payment"})
        if ids != {"xUDT deposit": bridge["deposit"]["tx_hash"], "Mixed payment": payment}:
            raise RuntimeError("The Android report differs from the verified deposit and payment")
        height, sent, change = map(int, (height, sent, change))
        if sent not in range(5) or change not in (5, 6):
            raise RuntimeError("The mixed payment must emit five recipient Cells and two asset change Cells")

        def replica_outputs(peer):
            cells = []
            for index in range(7):
                key = payment + le(index, 4).hex()
                reply = peer.query("/stem/cell", data=key, prove=True)
                if "value" not in reply:
                    return None
                record = json.loads(bytes.fromhex(reply["value"]))
                if not record.get("proof") or not record.get("cell") or not binary(record["cell"]).startswith(binary(key)):
                    return None
                cells.append({"height": reply["height"], **record})
            return cells

        def agreed_outputs():
            if any(peer.status()["height"] < height for peer in replicas):
                return None
            groups = [replica_outputs(peer) for peer in replicas]
            if groups[0] and all(group and [item["cell"] for item in group] == [item["cell"] for item in groups[0]]
                                 for group in groups[1:]):
                return groups[0]
            return None

        outputs = wait_for(agreed_outputs, "matching recipient and change Cells on all STEM replicas")
        wrapped = native_script(script(hex_bytes(ckb_hash(args.wrapped.read_bytes())),
                                       hex_bytes(ckb_hash(packed_script(token["l1_type"]))), "data"))
        for index, units in ((sent, XUDT_MIXED_TRANSFER), (change, XUDT_DEPOSITED - XUDT_MIXED_TRANSFER)):
            if not binary(outputs[index]["cell"]).endswith(wrapped + le(16, 4) + le(units, 16)):
                raise RuntimeError("The certified wrapped Type or amount differs from the reviewed payment")
        escrow = l1.call("get_live_cell", point(bridge["consolidation"], 1), True)["cell"]["data"]["content"]
        if escrow != hex_bytes(le(XUDT_DEPOSITED, 16)):
            raise RuntimeError("The internal STEM payment changed the CKB xUDT backing")
        proof_heights = sorted({height, *(entry["height"] for entry in outputs)})
        headers = {str(at): {**replicas[0].header(at), "finality": replicas[0].finality(at)["proof"]} for at in proof_heights}
        return {"profile": profile.name, "log": device.log.name, "transactions": ids, "bridge": bridge, "height": height,
                "replicas": len(replicas), "headers": headers, "outputs": outputs,
                "wrapped_recipient": sent, "wrapped_change": change, "escrow_units": XUDT_DEPOSITED}


def council_wallet_round(args, l1, profile, asset_type):
    with AndroidRelaySession(args, l1, profile, "council") as device:
        ids = device.completed({"Council funding", "Asset funding", "Council resolution", "Council rules", "Updated council resolution"})
        txs = {name: l1.call("get_transaction", tx)["transaction"] for name, tx in ids.items()}
        funding = txs["Council funding"]["outputs"][0]
        vault = funding["lock"]
        funded_capacity = int(funding["capacity"], 16)
        asset_funding = txs["Asset funding"]
        sources = [point(ids["Asset funding"], index) for index, row in enumerate(asset_funding["outputs"])
                   if row["lock"] == vault and row["type"] == asset_type]
        if len(sources) != 1:
            raise RuntimeError("Expected one funded and typed council output")
        asset_point = sources[0]
        asset_index = int(asset_point["index"], 16)
        original = asset_funding["outputs"][asset_index]
        content = asset_funding["outputs_data"][asset_index]
        resolution = txs["Council resolution"]
        if ([entry["previous_output"] for entry in resolution["inputs"]] != [point(ids["Council funding"], 0)]
                or len(resolution["outputs"]) != 1 or resolution["outputs"][0]["lock"] != vault
                or int(resolution["outputs"][0]["capacity"], 16) != funded_capacity - FEE
                or b"Open the spring exhibition in May." not in binary(resolution["witnesses"][-1])):
            raise RuntimeError("The confirmed resolution changed the treasury or the reviewed decision")
        rotation = txs["Council rules"]
        successor = rotation["outputs"][0]["lock"]
        if (successor == vault or len(rotation["outputs"]) != 2
                or int(rotation["outputs"][0]["capacity"], 16) != funded_capacity - 2 * FEE
                or dict(original, lock=successor) != rotation["outputs"][1] or rotation["outputs_data"][1] != content
                or asset_point not in [entry["previous_output"] for entry in rotation["inputs"]]):
            raise RuntimeError("The rule change did not migrate the original treasury intact")
        live = l1.call("get_live_cell", point(ids["Council rules"], 1), True)
        if live["status"] != "live" or live["cell"]["data"]["content"] != content:
            raise RuntimeError("The migrated treasury asset is not live")
        updated = txs["Updated council resolution"]
        if ([entry["previous_output"] for entry in updated["inputs"]] != [point(ids["Council rules"], 0)]
                or len(updated["outputs"]) != 1 or updated["outputs"][0]["lock"] != successor
                or int(updated["outputs"][0]["capacity"], 16) != funded_capacity - 3 * FEE):
            raise RuntimeError("The updated signers did not spend the successor's treasury")
        return {"profile": profile.name, "log": device.log.name, "transactions": ids,
                "inclusion": {name: l1.prove_committed(tx) for name, tx in ids.items()}}


def apps_wallet_round(args, l1, profile, client):
    with AndroidRelaySession(args, l1, profile, "apps", *args.android_apps) as device:
        def result(kind):
            (record,) = device.event(f"website signed {kind}", f"walletDevnetApp{kind}", r"(\{[^\r\n]+\})",
                                     startup=kind == "Ckb", mine=True)
            return json.loads(record)

        def submit_ckb(packet):
            tx = packet["txId"]
            previous = l1.call("get_transaction", tx)
            if previous is not None and previous["tx_status"]["status"] != "unknown":
                raise RuntimeError("The wallet submitted the website transaction before returning it")
            if l1.call("send_transaction", packet["transaction"], "passthrough") != tx:
                raise RuntimeError("The website's signed CKB transaction ID differs from review")

            def committed():
                response = l1.call("get_transaction", tx)
                state = (response or {}).get("tx_status", {}).get("status")
                if state == "rejected":
                    raise RuntimeError(f"CKB rejected the website's signed transaction {tx}")
                if state == "committed":
                    return True
                l1.mine(1)
                return False

            wait_for(committed, "website CKB confirmation")
            return l1.prove_committed(tx)

        ckb = result("Ckb")
        ckb_proof = submit_ckb(ckb)
        stem = result("Stem")
        committed = client.call("broadcast_tx_commit", tx=stem["transaction"])
        if committed.get("hash") != stem["txId"].removeprefix("0x"):
            raise RuntimeError(f"The website's signed STEM transaction did not finalize: {committed}")
        space = result("Space")
        space_proof = submit_ckb(space)
        device.stage("Android website verification", lambda: device.android.poll() is not None, mine=True)
        if device.android.returncode:
            raise RuntimeError(f"Android app acceptance failed. See {device.log}")
        return {"profile": profile.name, "log": device.log.name,
                "transactions": {"CKB": ckb["txId"], "STEM": stem["txId"], "Shared space": space["txId"]},
                "inclusion": {"CKB": ckb_proof, "STEM": committed, "Shared space": space_proof}}


def peers_wallet_round(args, l1, profile):
    with AndroidRelaySession(args, l1, profile, "peers", args.android_peers) as device:
        ids = device.completed({"Paired payment"})
        payment = ids["Paired payment"]
        transaction = l1.call("get_transaction", payment)["transaction"]
        if int(transaction["outputs"][0]["capacity"], 16) != 155 * CKB:
            raise RuntimeError("The approved device payment has a different amount")
        return {"profile": profile.name, "log": device.log.name, "transactions": ids,
                "inclusion": l1.prove_committed(payment)}


def check_vault_payout(l1, ids, consolidation, pending, vault, capacity, units=0, *, owner=None):
    tx = l1.call("get_transaction", ids["Payout"])["transaction"]
    paid, successor = tx["outputs"][:2]
    state = binary(tx["outputs_data"][1])
    record = binary(pending)
    type_ = vault.get("l1_type")
    data = hex_bytes(le(units, 16)) if type_ is not None else "0x"
    if (tx["inputs"][0]["previous_output"] != point(consolidation, 0)
            or successor["type"] != vault["type"] or state[:10] != bytes([2 if type_ else 1, 1]) + le(1, 8)
            or state[114:146] != record[:32] or record[72:104] != binary(ids["Withdrawal"])
            or record[108:132] != le(capacity, 8) + le(units, 16) or record[132:] != packed_script(paid["lock"])
            or int(paid["capacity"], 16) != capacity or paid["type"] != type_ or tx["outputs_data"][0] != data
            or owner is not None and paid["lock"] != owner):
        raise RuntimeError("On-chain payout differs from the Android withdrawal or Vault")
    return tx


def verify_payout(l1, ids, deposit, pending, vault, units=0):
    if deposit["deposit"] != point(ids["Deposit"], 0):
        raise RuntimeError("Guardian mint did not consume the Android deposit output")
    tx = check_vault_payout(l1, ids, deposit["consolidation"], pending, vault, WALLET_TRANSFER, units)
    type_ = vault.get("l1_type")
    if type_ is not None:
        if (tx["outputs"][2] != output(vault["escrow_capacity"], vault["escrow_lock"], type_)
                or tx["outputs_data"][2] != hex_bytes(le(XUDT_DEPOSITED - units, 16))
                or tx["inputs"][1]["previous_output"] != point(deposit["consolidation"], 1)):
            raise RuntimeError("xUDT payout did not preserve the original token escrow")
        funding = l1.call("get_transaction", ids["Deposit"])["transaction"]
        change = sum(int.from_bytes(binary(data), "little") for cell, data in zip(funding["outputs"], funding["outputs_data"], strict=True)
                     if cell["type"] == type_ and cell["lock"] == tx["outputs"][0]["lock"])
        if change != XUDT_ISSUED - XUDT_DEPOSITED:
            raise RuntimeError("xUDT deposit did not preserve the wallet's original token change")
    return l1.prove_committed(ids["Payout"])


def reconcile_payout(args, l1, fixture, spec_path, client, relay, ids, lane, mint, heights, name, *, handoff_epochs=None):
    target = ids["Withdrawal"].removeprefix("0x")
    for height in heights:
        candidates = client.query("/stem/transactions", height=height)
        if "error" in candidates:
            raise RuntimeError(candidates["error"])
        transactions = json.loads(bytes.fromhex(candidates["value"]))
        if target in transactions:
            index = transactions.index(target)
            break
    else:
        raise RuntimeError("Wallet withdrawal is missing from the certified checkpoint history")
    header = relay.header(height)
    located = client.query("/stem/execution", data=hex_bytes(le(index, 4)), height=height, prove=True)
    if "error" in located:
        raise RuntimeError(located["error"])
    execution = json.loads(bytes.fromhex(located["value"]))
    audit = f"{name}-withdrawal"
    if handoff_epochs is None:
        commit, arguments, checked, handoffs = relay.audit_burn(audit, height, header)
    else:
        commit, arguments, checked, handoffs = relay.audit_burn(audit, height, header, handoff_epochs=handoff_epochs)
    request = {"lane": lane, "nonce": 0, "payout": ids["Payout"], "vault_input": point(mint["consolidation"], 0),
               "previous_l1_height": mint["anchor"]["confirmed_height"], "previous_l1_hash": mint["anchor"]["confirmed_hash"],
               "header": hex_bytes(header), "commit": commit.name,
               **{key: hex_bytes(binary(execution[key])) for key in ("transaction", "receipt", "proof")}}
    if handoffs is not None:
        request["handoffs"] = handoffs.name
    path = args.output / f"{name}-payout-request.json"
    write_json(path, request)
    votes, settlement, _ = attest_confirmed_payout(args, l1, fixture, spec_path, client, name, path, lane, 0, arguments)
    return {"transaction": settlement, "certified_withdrawal": checked, "lane_proof": lane_proof(client, lane)}, votes[0]


def find_payout(l1, route):
    key = {"script": route.vault["type"], "script_type": "type", "script_search_mode": "exact", "with_data": True}
    cells = l1.call("get_cells", key, "asc", "0x2")["objects"]
    if len(cells) != 1 or binary(cells[0]["output_data"])[114:146] != binary(route.pending)[:32]:
        return None
    return cells[0]["out_point"]["tx_hash"]


def finish_route(args, l1, fixture, spec, spec_path, client, relay, route, payout):
    ids = {"Deposit": route.mint["deposit"]["tx_hash"], "Withdrawal": hex_bytes(binary(route.pending)[72:104]),
           "Payout": payout}
    l1.mine(spec["bridge"]["confirmations"])
    units = XUDT_RETURNED if route.wrapped_dep else 0
    proof = verify_payout(l1, ids, route.mint, route.pending, route.vault, units)
    heights = range(route.checkpoint["stem_height"], int(route.mint["mint"]["height"]), -1)
    settlement, anchor = reconcile_payout(args, l1, fixture, spec_path, client, relay, ids, route.lane, route.mint, heights,
                                         f"android-{route.name}")
    if units:
        record = binary(settlement["lane_proof"]["record"])
        if record[-32:] != le(XUDT_DEPOSITED - units, 16) + bytes(16):
            raise RuntimeError("STEM lane balance or reserved xUDT units differ after payout settlement")
    route.result = {"transactions": ids, "mint": route.mint, "checkpoint": route.checkpoint,
                    "payout_proof": proof, "settlement": settlement}
    return anchor


def wallet_round(args, l1, fixture, vault, spec, spec_path, lane, client, publisher, token=None, *, replicas=()):
    funding = fund_ckb(l1, fixture, token or vault)
    bootstrap = deposit_and_mint(args, l1, fixture, vault, spec, spec_path, lane, client,
                                 payment_capacity=WALLET_FUNDING, payment_owner=WALLET_OWNER)
    payment_deps = bootstrap.get("mixed_payment_deps")
    wrapped_dep = point(bootstrap["mint_id"], 2) if token else None
    token_funding, escrow = fund_xudt(l1, fixture, token) if token else (None, None)
    profile = export_profile(args, l1, vault, spec_path, bootstrap["lock_dep"], client, publisher.relay, token, wrapped_dep,
                             shared_vault_dep=bootstrap.get("shared_vault_dep"), payment_deps=payment_deps)
    if args.android_funding:
        with AndroidRelaySession(args, l1, profile, "funding") as device:
            device.stage("the Android funding Cell payments", lambda: device.android.poll() == 0,
                         stages=4, startup=True, mine=True)
        ids = read_android_transactions(device.log, {"CKB maximum payment", "Stem maximum payment"})
        return {"wallet_funding": {"profile": profile.name, "log": device.log.name, "transactions": ids}}
    if args.android_council:
        return {"council": council_wallet_round(args, l1, profile, token["l1_type"])}
    if args.android_space_assets:
        return {"space_assets": space_assets_wallet_round(args, l1, profile, token["l1_type"], token=True)}
    if args.android_spaces:
        return {"spaces": spaces_wallet_round(args, l1, profile)}
    if args.android_apps:
        return {"apps": apps_wallet_round(args, l1, profile, client)}
    if args.android_peers:
        return {"peers": peers_wallet_round(args, l1, profile)}
    await_ckb_index(l1)
    deposit_lock = script(hex_bytes(ckb_hash(args.deposit_lock.read_bytes())), vault["vault_hash"], "data1")
    stem_lock = script(hex_bytes(ckb_hash(args.native_lock.read_bytes())), WALLET_OWNER, "data")
    memo = hex_bytes(b"STEM-PIN" + binary(spec["network_id"]) + binary(cell(WALLET_TRANSFER, stem_lock)))
    current = bootstrap["l1_consolidation"]
    routes = [WalletRoute("native", lane, dict(vault, vault=current), point(current, 1), deposit_lock, memo)]
    if token:
        vault_hash = binary(token["vault_hash"])
        token_lane = hex_bytes(ckb_hash(b"Stem bridge lane\0" + binary(vault["genesis"]) + vault_hash
                                       + b"\1" + ckb_hash(packed_script(token["l1_type"]))))
        gate_args = vault_hash + b"\0" + binary(spec["network_id"]) + packed_script(stem_lock)
        gate = dict(token["escrow_lock"], args=hex_bytes(gate_args))
        routes.append(WalletRoute("xudt", token_lane, token, token["fee_input"], gate, hex_bytes(le(XUDT_DEPOSITED, 16)),
                                  wrapped_dep, escrow))
    if args.android_stem_space_assets or payment_deps is not None:
        route = routes[-1]

        def mint(device):
            (tx,) = device.event("the signed xUDT deposit", "walletDevnetSubmission",
                                 f"CKB → (?:Stem|STEM) {TX_ID}", startup=True, mine=True)
            device.committed_ckb("xUDT deposit confirmation", tx)
            deposit = device.stage("the indexed xUDT deposit", lambda: find_deposit(l1, route.deposit_lock, route.deposit_data, token["l1_type"]))
            if deposit["out_point"]["tx_hash"] != tx:
                raise RuntimeError("The xUDT deposit differs from the Android submission")
            return mint_wallet_deposit(args, l1, fixture, route, spec_path, client, bootstrap, vault["custody_cell"], deposit)

        if payment_deps is not None:
            return {"mixed_payment": mixed_payment_wallet_round(args, l1, profile, replicas, mint, token)}
        return {"stem_space_assets": stem_space_assets_wallet_round(args, l1, profile, client, mint)}
    android, log = start_android(args, profile, "--events-file", args.output / "android-wallet-events.log",
                                 *(["--xudt"] if token else []))
    anchor, custody = bootstrap, vault["custody_cell"]
    next_route = 0
    deadline = time.monotonic() + args.android_stage_timeout * (44 if token else 28) + 1200
    try:
        while android.poll() is None:
            if time.monotonic() > deadline:
                raise TimeoutError(f"Android wallet acceptance exceeded its deadline. See {log}")
            l1.mine(1)
            if next_route < len(routes):
                route = routes[next_route]
                if route.mint is None:
                    found = find_deposit(l1, route.deposit_lock, route.deposit_data, route.vault.get("l1_type"))
                    if found:
                        route.mint = mint_wallet_deposit(args, l1, fixture, route, spec_path, client, anchor, custody, found)
                        custody = route.mint["custody"]
                elif route.checkpoint is None:
                    height, route.pending = pending_withdrawal(client, route.lane)
                    if route.pending:
                        route.checkpoint = publisher.publish(f"android-{route.name}-withdrawal", height)
                else:
                    payout = find_payout(l1, route)
                    if payout:
                        anchor = finish_route(args, l1, fixture, spec, spec_path, client, publisher.relay, route, payout)
                        next_route += 1
            time.sleep(.40)
        if android.returncode:
            raise RuntimeError(f"Android wallet acceptance exited with status {android.returncode}. See {log}")
        ids = read_android_transactions(log, WALLET_ACTIONS | XUDT_ACTIONS if token else WALLET_ACTIONS)
        for route in routes:
            if route.mint is None or route.checkpoint is None or route.pending is None:
                raise RuntimeError(f"Android run ended before mint and checkpoint for {route.name}")
            if route.result is None:
                payout = wait_for(lambda: find_payout(l1, route), f"confirmed Android {route.name} payout")
                finish_route(args, l1, fixture, spec, spec_path, client, publisher.relay, route, payout)
            expected = {role: ids[role if route.name == "native" else f"xUDT {role.lower()}"]
                        for role in ("Deposit", "Withdrawal", "Payout")}
            if route.result["transactions"] != expected:
                raise RuntimeError(f"Android transaction report differs from {route.name} settlement")
        return {"wallet": {"profile": profile.name, "log": log.name, "transactions": ids,
                           "ckb_funding": funding, "stem_funding": bootstrap["payment"], "xudt_funding": token_funding,
                           "ckb_payment_proof": l1.prove_committed(ids["CKB payment"]),
                           "routes": {route.name: route.result for route in routes}}, "lane": lane}
    finally:
        stop_android(android)
