"""Exercise wallet-signed Registry transitions on CKB and Jolteon."""

import base64
import json

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from bridge_localnet import CKB, FEE, binary, ckb_hash, hex_bytes, le, output, point, script, script_hash, transaction, wallet_group, write_key
from fixture_wire import cell
from jolteon_bridge_localnet import Client, fee_payment
from jolteon_checkpoint_localnet import Relay
from jolteon_localnet import write_configuration
from localnet import run, write_json
from native_bridge_localnet import bridge_configuration, deploy, deposit_and_mint, start, wait_for
from stake_localnet import CHAIN, DELAY, Scenario, generation, mk_record, proof, signable
from wallet_devnet_localnet import AndroidRelaySession, REWARD_ACTIONS, STAKE_ACTIONS, TX_ID, WALLET_OWNER, export_profile
from wallet_reward_localnet import FUND_SHARE, REWARD_FEE, wallet_reward_round

BLOCKS_PER_EPOCH = 24
SIGNING_WINDOW = 18


def decode_registry(scenario, state):
    header, length = 106, 171
    count = int.from_bytes(state[104:106], "little")
    if (len(state) != header + count * length or state[:32] != scenario.network
            or state[40:72] != generation(scenario.authority)):
        raise RuntimeError("Invalid wallet Registry successor")
    records = {}
    for offset in range(header, len(state), length):
        record = state[offset:offset + length]
        records[record[:32]] = record
    if list(records) != sorted(records) or len(records) != count:
        raise RuntimeError("Wallet Registry records are not uniquely ordered")
    return int.from_bytes(state[32:40], "little"), records


def verify_wallet_return(l1, tx, owner, returned):
    def owned_capacity(cells):
        return sum(int(cell["capacity"], 16) for cell in cells if cell["lock"] == owner and cell["type"] is None)

    sources = [entry["previous_output"] for entry in tx["inputs"]]
    previous = [l1.call("get_transaction", source["tx_hash"])["transaction"]["outputs"][int(source["index"], 16)]
                for source in sources]
    fee = sum(int(row["capacity"], 16) for row in previous) - sum(int(row["capacity"], 16) for row in tx["outputs"])
    if fee != 100_000 or owned_capacity(tx["outputs"]) - owned_capacity(previous) + fee != returned:
        raise RuntimeError("Wallet release did not return the complete eligible capacity to the beneficiary")


def adopt_wallet_change(scenario, tx_id, tx, operation, validator, owner):
    if (tx["inputs"][0]["previous_output"] != point(scenario.registry_tx, 0)
            or tx["outputs"][0] != output(scenario.registry_capacity, scenario.lock, scenario.registry_type)):
        raise RuntimeError("Wallet did not spend the current CKB Stake Registry")
    signed = binary(tx["witnesses"][0])
    start = int.from_bytes(signed[8:12], "little") + 4
    if signed[start:start + 1] != bytes([operation]):
        raise RuntimeError("Wallet submitted a different CKB Stake Registry operation")
    state = binary(tx["outputs_data"][0])
    sequence, committed = decode_registry(scenario, state)
    if sequence != scenario.sequence + 1:
        raise RuntimeError("Wallet Registry sequence did not advance")

    points = dict(scenario.stake_points)
    records = dict(scenario.records)
    positions = dict(scenario.delegations)
    if operation in (0, 1, 2):
        position = tx["outputs"][1]
        data = binary(tx["outputs_data"][1])
        position_type = dict(scenario.registry_type, args=hex_bytes(scenario.registry_id + validator))
        if position["type"] != position_type or position["lock"] != scenario.lock or data[24:56] != script_hash(owner):
            raise RuntimeError("Wallet's new Stake Cell does not name the validator and beneficiary")
        points[validator] = (point(tx_id, 1), int(position["capacity"], 16))
        records[validator] = (committed[validator], data)
    elif operation == 5:
        points.pop(validator)
        records.pop(validator)
        verify_wallet_return(scenario.l1, tx, owner, scenario.stake_points[validator][1])
    else:
        position = tx["outputs"][1]
        location = point(tx_id, 1)
        data = binary(tx["outputs_data"][1])
        identity_bytes = signed[start + 1:start + 129]
        identity = hex_bytes(identity_bytes)
        commitment = hex_bytes(ckb_hash(b"Stem CKB delegation identity\0" + identity_bytes))
        if (len(identity_bytes) != 128 or identity_bytes[:96] != scenario.registry_id + validator + script_hash(owner)
                or position["type"] != dict(scenario.registry_type, args=commitment)
                or position["lock"] != dict(scenario.registry_type, args="0x") or len(data) != 40):
            raise RuntimeError("Wallet delegation does not belong to the expected validator and beneficiary")
        values = [int.from_bytes(data[i:i + 8], "little") for i in range(0, 40, 8)]
        active, unbonding, sequence_field, cutoff, activation = values
        previous = positions.get("android")
        if previous and (identity != previous[0]["identity"] or tx["inputs"][1]["previous_output"] != previous[2]):
            raise RuntimeError("Wallet did not spend its existing delegation")
        if operation == 14:
            verify_wallet_return(scenario.l1, tx, owner, previous[1][1])
        bond = (active, unbonding, sequence_field if unbonding else 0, cutoff,
                sequence_field if operation == 9 else 0, activation)
        positions["android"] = ({"type": position["type"], "lock": position["lock"], "identity": identity}, bond, location, owner)

    if points.keys() != committed.keys() or records.keys() != committed.keys():
        raise RuntimeError("Wallet Registry positions do not cover the live records")
    scenario.records = {key: (raw, records[key][1]) for key, raw in committed.items()}
    scenario.stake_points, scenario.delegations = points, positions
    scenario.registry_tx, scenario.state, scenario.sequence = tx_id, state, sequence
    scenario.retired_root = state[72:104]
    if operation == 5:
        scenario.retired.add(validator)
    return scenario.l1.prove_committed(tx_id)


def snapshot(args, scenario, client, relay, parent, label, handoff_epochs, *, minimum_epoch=1):
    blocks = scenario.blocks_per_epoch
    status = client.status()
    height, previous_epoch = status["height"], status["epoch"]
    epoch = max(minimum_epoch, (height + 6) // blocks + 1)
    signing_height = epoch * blocks - SIGNING_WINDOW
    wait_for(lambda: client.status()["height"] >= signing_height, "the current Registry snapshot window", seconds=65)
    header = relay.header(signing_height)
    anchor = hex_bytes(ckb_hash(b"Stem Header\0" + scenario.network + header))
    votes = scenario.observe(label, epoch, parent, count=3, signing_anchor=anchor)
    file = args.output / f"{label}-votes.json"
    write_json(file, votes)
    tx = json.loads(run(args.binary, "stake", "snapshot", "--observations", file))
    admitted = client.call("broadcast_tx_commit", tx=tx)
    if admitted["check_tx"]["code"] != 0:
        raise RuntimeError(admitted)
    effective = epoch * blocks + 1
    def applied():
        status = client.status()
        return status["height"] >= effective and status["epoch"] == epoch

    wait_for(applied, "the attested Registry becomes effective", seconds=65)
    # The incoming roster cannot advance the CKB Type until the outgoing terminal certificate rotates it.
    outgoing = client.handoff(previous_epoch)
    handoff_file = args.output / f"android-stake-handoff-{previous_epoch}.json"
    write_json(handoff_file, outgoing["proof"])
    relay.advance(effective - 1, scenario.secp, proof_file=handoff_file, terminal=True)
    handoff_epochs.append(previous_epoch)
    response = client.query("/stem/stake-registry-application", data=hex_bytes(scenario.registry_id + le(scenario.sequence, 8)), prove=True)
    application = json.loads(bytes.fromhex(response["value"]))
    if (application["effective_height"] != effective or application["sequence"] != scenario.sequence
            or application["l1_hash"] != votes[0]["registry"]["block_hash"]):
        raise RuntimeError("Authenticated Registry application differs from the CKB observation")
    checkpoint = relay.advance(response["height"], scenario.secp)
    scenario.l1.mine(2)
    return votes[0]["registry"], application, checkpoint


def wallet_stake_round(args, l1, fixture, children):
    scenario = Scenario(args, l1, fixture, blocks_per_epoch=BLOCKS_PER_EPOCH)
    incumbent, wallet_validator = [Ed25519PrivateKey.generate() for _ in range(2)]
    current_key, new_key = [key.public_key().public_bytes_raw() for key in (incumbent, wallet_validator)]
    scenario.activate_validator("wallet-incumbent", incumbent, 250 * CKB, 0)
    genesis_votes = scenario.observe("wallet-stake-genesis", 0, count=3)
    verified, _ = scenario.verify_genesis_snapshot(genesis_votes)
    owner = dict(fixture.standard, args=WALLET_OWNER)
    vault = lane = bridge = None
    funding_point = scenario.deployment_change
    if args.android_rewards:
        args.xudt = None
        network = hex_bytes(scenario.network)
        vault = deploy(args, l1, fixture, network, funding_point, checkpoint_anchor=scenario.checkpoint)
        bridge, lane = bridge_configuration(args, l1, fixture, vault, None, network)
        bridge["fee_funds"] = [
            {"basis_points": share,
             "recipient": dict(fixture.standard, args=hex_bytes(ckb_hash(f"wallet-reward-fund-{index}".encode())[:20]))}
            for index, share in enumerate((FUND_SHARE, 1500, 1000, 1000))
        ]
        funding_point = vault["change_point"]
    available = int(l1.call("get_live_cell", funding_point, False)["cell"]["output"]["capacity"], 16)
    funding = 6000 * CKB
    fund = transaction([funding_point],
                       [output(funding, owner), output(available - funding - FEE, fixture.standard)],
                       ["0x", "0x"], [scenario.secp])
    funded = l1.send(fixture.sign("android-stake-funding", fund, [wallet_group(0, [fixture.faucet])]))
    spec = {"chain_id": CHAIN.decode(), "network_id": hex_bytes(scenario.network), "genesis_time_ms": 1_735_689_600_000,
            "capacity": {"bond_per_byte": 1_000_000, "state_overhead": 80},
            "limits": {"transaction_count": 64, "transaction_bytes": 2 * 1024 * 1024, "transaction_cycles": 20_000_000,
                       "block_cycles": 400_000_000, "cell_reads": 1024, "cell_read_bytes": 64 * 1024 * 1024,
                       "cell_write_bytes": 4 * 1024 * 1024, "header_dep_age": 64},
            "stake": {"trust": "snapshot-trust.json", "observations": "genesis-observations.json",
                      "signing_window": SIGNING_WINDOW, "limits": {"operations": 1, "bytes": 256 * 1024, "signatures": 8}}}
    if vault is None:
        program = args.native_lock.read_bytes()
        lock = script(hex_bytes(ckb_hash(program)), WALLET_OWNER, "data")
        lock_dep = point(hex_bytes(ckb_hash(b"Android stake fixture lock\0" + scenario.network)), 0)
        spec["development_cells"] = [{"out_point": lock_dep, "cell": cell((len(program) + 500) * CKB, lock, program)}]
    else:
        spec["bridge"] = bridge
    spec_path = args.output / "stem-genesis.json"
    write_json(spec_path, spec)
    keys = {current_key: incumbent, new_key: wallet_validator}
    ports = {key: args.port + i for i, key in enumerate(sorted(keys))}
    config = write_configuration(args.output, sorted(keys), [ports[key] for key in sorted(keys)], 800, 2400)
    homes = {key: args.output / f"node-{ports[key]}" for key in keys}
    files = {}
    for i, (key, actor) in enumerate(keys.items()):
        files[key] = write_key(args.output, f"android-stake-consensus-{i}", actor.private_bytes_raw())
        children.append(start(args, [args.binary, "run", "--home", homes[key], "--genesis", spec_path,
                                     "--configuration", config, "--key-file", files[key], "--archive", "--initialize"],
                              f"android-stake-node-{ports[key]}.log"))
    client, entrant = [Client(args, ports[key], spec["network_id"]) for key in keys]
    wait_for(lambda: all(node.status()["height"] >= 2 for node in (client, entrant)), "staking replicas", seconds=40)
    relay = Relay(args, l1, fixture, scenario.checkpoint, homes[current_key] / "db", spec_path, verified["validators"], client)
    relay.advance(1, scenario.secp)
    bootstrap = None
    if vault is not None:
        bootstrap = deposit_and_mint(args, l1, fixture, vault, spec, spec_path, lane, client)
        lock_dep = bootstrap["lock_dep"]
    profile = export_profile(args, l1, vault or {"genesis": hex_bytes(scenario.genesis), "secp": scenario.secp},
                             spec_path, lock_dep, client, relay, checkpoint_depth=2 if vault is None else None,
                             stake_registry=scenario.code["out_point"])
    genesis = json.loads(profile.read_text())["stem"]["genesis"]
    parent = genesis_votes[0]["registry"]
    result = {}
    rewards = None
    handoff_epochs = []
    with AndroidRelaySession(args, l1, profile, "staking") as device:
        device.event("the staking wallet connection", "walletDevnetStakeReady", genesis, startup=True)
        parameters = args.output / "wallet-staking-parameters.json"
        write_json(parameters, {"validator": hex_bytes(new_key), "incumbent": hex_bytes(current_key),
                                "blocks_per_epoch": scenario.blocks_per_epoch})
        device.upload_file(genesis, parameters)
        digest, supplied = device.event("the validator's registration challenge", "walletDevnetStakeRequest",
                                        rf"{TX_ID} ([A-Za-z0-9_=-]+)", stages=3)
        request = args.output / "wallet-validator-registration.json"
        challenge = json.loads(base64.urlsafe_b64decode(supplied))
        if (challenge["validator"] != hex_bytes(new_key) or challenge["registry_type"] != scenario.registry_type
                or binary(challenge["before"]) != scenario.state or binary(challenge["metadata"])[:32] != script_hash(owner)):
            raise RuntimeError("Wallet registration challenge does not match the validator, owner and live Registry")
        write_json(request, challenge)
        seal = json.loads(run(args.binary, "stake", "sign-registration", "--request", request, "--key-file", files[new_key]))
        if seal["digest"] != digest:
            raise RuntimeError("The validator's signed request differs from the wallet's digest")
        signature = args.output / "wallet-validator-signature.txt"
        signature.write_text(seal["signature"])
        device.upload_file(digest, signature)

        def change(label, caption, operation, key, *, activate=False, confirm=None, minimum_epoch=1):
            nonlocal parent
            (tx_id,) = device.event(caption, "walletDevnetSubmission", f"{caption} {TX_ID}", stages=6)
            tx = device.committed_ckb(caption, tx_id)
            inclusion = adopt_wallet_change(scenario, tx_id, tx, operation, key, owner)
            if activate:
                raw = scenario.records[key][1]
                amount = int.from_bytes(raw[:8], "little")
                epoch = int.from_bytes(raw[8:16], "little")
                meta = raw[24:56] + le(1 + epoch * scenario.blocks_per_epoch, 8) + raw[64:]
                minimum_epoch = epoch
                scenario.change("activate-android-validator", 3, key, mk_record(key, amount, epoch, None, meta),
                    lambda before, after: proof(scenario.authority, signable(b"Stem CKB Stake activation\0",
                        scenario.network, scenario.genesis, scenario.registry_id, before, after)))
            if operation == 2:
                minimum_epoch = int.from_bytes(scenario.records[key][1][16:24], "little")
            parent, application, checkpoint = snapshot(args, scenario, client, relay, parent, label, handoff_epochs,
                                                       minimum_epoch=minimum_epoch)
            event = {"transaction": tx_id, "inclusion": inclusion, "application": application, "checkpoint": checkpoint}
            if confirm in (13, 16):
                event["delegation_confirmation"] = scenario.delegation(f"confirm-android-{label}", confirm,
                    key, label="android", application=application, checkpoint=checkpoint, funded_by_owner=False)
                l1.mine(2)
            result[label] = event
            return event

        def publish_maturity(key, origin):
            header = l1.prove_committed(origin)["header"]
            height = int(header["number"], 16) + DELAY
            unlock = args.output / f"{key}-unlock.json"
            write_json(unlock, height)
            device.upload_file(f"{key}-unlock", unlock)
            return height

        def reach_maturity(key, height):
            tip = int(l1.call("get_tip_block_number"), 16)
            if tip >= height:
                raise RuntimeError("The fixture reached the withdrawal block before checking the locked position")
            l1.mine(height - tip)
            ready = args.output / f"{key}-mature.json"
            write_json(ready, height)
            device.upload_file(key, ready)

        change("Validator register", "Register validator", 0, new_key, activate=True)
        wait_for(lambda: entrant.status().get("voting_power") == 400, "the wallet's new validator votes", seconds=40)
        change("Validator increase", "Increase validator bond", 1, new_key)
        wait_for(lambda: entrant.status().get("voting_power") == 450, "increased wallet bond power", seconds=40)
        delegated = change("Delegate", "Delegate CKB", 9, current_key, confirm=16)
        if vault is not None:
            epoch = (delegated["application"]["effective_height"] - 1) // scenario.blocks_per_epoch
            epoch_status = client.status()
            if epoch_status["epoch"] != epoch or epoch_status["voting_power"] != 350 or entrant.status()["voting_power"] != 450:
                raise RuntimeError("The reward epoch does not have the wallet's expected validator and delegation weights")
            charged = client.call("broadcast_tx_commit", tx=fee_payment(args, fixture, spec_path, bootstrap, client, REWARD_FEE))
            if charged["check_tx"]["code"] != 0:
                raise RuntimeError(charged)
            parent, _, _ = snapshot(args, scenario, client, relay, parent, "Rewards closed", handoff_epochs)
            rewards = wallet_reward_round(args, l1, fixture, spec_path, client, relay, device,
                epoch=epoch, validator=new_key, delegation=scenario.delegations["android"][0]["identity"], owner=owner,
                vault=vault, lane=lane, bootstrap=bootstrap, handoff_epochs=handoff_epochs, ready=delegated["transaction"])
            rewards["fee_charge"] = charged
        reduced = change("Reduce", "Reduce delegation", 12, current_key, confirm=13)
        reduction_key = reduced["transaction"]
        maturity = publish_maturity(reduction_key, scenario.delegations["android"][2]["tx_hash"])
        device.event("the locked delegation and rejected immature review", "walletDevnetStakeUnbond", reduction_key, stages=4)
        reach_maturity(reduction_key, maturity)
        change("Unbond", "Withdraw unbonded delegation", 14, current_key)
        exited = change("Validator exit", "Request validator exit", 2, new_key)
        wait_for(lambda: entrant.status().get("voting_power") is None and entrant.status()["height"] >= exited["application"]["effective_height"],
                 "the wallet's validator leaves the certified committee", seconds=40)

        marker = client.query("/stem/stake-retirement", data=hex_bytes(new_key), prove=True)
        marker_height = marker["height"]
        checkpoint = relay.advance(marker_height, scenario.secp)
        marker_path, header_path = [args.output / f"wallet-retirement-{label}.json" for label in ("marker", "header")]
        write_json(marker_path, json.loads(bytes.fromhex(marker["value"])))
        write_json(header_path, hex_bytes(relay.header(marker_height)))
        witness = binary(json.loads(run(args.binary, "stake", "retirement-witness", "--genesis", spec_path,
            "--validator", hex_bytes(new_key), "--marker", marker_path, "--header", header_path)))
        raw = scenario.records[new_key][1]
        exit_epoch = int.from_bytes(raw[16:24], "little")
        meta = raw[24:64] + le(exited["application"]["effective_height"], 8) + raw[72:]
        retired = scenario.change("retire-android-validator", 4, new_key,
            mk_record(new_key, 450 * CKB, int.from_bytes(raw[8:16], "little"), exit_epoch, meta),
            lambda *_: witness, dependencies=[checkpoint], relayer=True)
        exit_key = exited["transaction"]
        maturity = publish_maturity(exit_key, retired)
        device.event("the locked validator bond", "walletDevnetStakeRetired", exit_key, stages=4)
        reach_maturity(exit_key, maturity)
        change("Validator withdraw", "Withdraw validator bond", 5, new_key)
        ids = device.completed(STAKE_ACTIONS | REWARD_ACTIONS if rewards else STAKE_ACTIONS)
        expected = {label: value["transaction"] for label, value in result.items()}
        if rewards:
            expected.update(rewards["transactions"])
        if ids != expected:
            raise RuntimeError("Wallet staking transaction report differs from the CKB and STEM proofs")
    return {"wallet": ids, "profile": profile.name, "log": device.log.name, "funding": funded, "rewards": rewards,
            "retirement": l1.prove_committed(retired), "receipts": result, "checkpoints": relay.report()}
