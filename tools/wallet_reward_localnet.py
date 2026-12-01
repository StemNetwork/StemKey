"""Audit Android reward discovery, accrual and wallet-signed CKB payment."""

import json

from bridge_localnet import CKB, binary, ckb_hash, hex_bytes, le, script_hash
from localnet import write_json
from wallet_devnet_localnet import TX_ID, check_vault_payout, pending_withdrawal, reconcile_payout

REWARD_FEE = 800 * CKB
FUND_SHARE = 6500


def wallet_reward_round(args, l1, fixture, spec_path, client, relay, device, *,
                        epoch, validator, delegation, owner, vault, lane, bootstrap, handoff_epochs, ready):
    def query(path, data="0x"):
        response = client.query(path, data=data, prove=True)
        if "error" in response:
            raise RuntimeError(response["error"])
        return json.loads(bytes.fromhex(response["value"]))

    budget = REWARD_FEE * FUND_SHARE // 10_000
    stake_epoch = query("/stem/stake-reward-epoch", hex_bytes(le(epoch, 8)))
    if int(stake_epoch["budget"], 16) != budget:
        raise RuntimeError("The closed committee epoch has a different fee budget")
    validator_amount = budget * 450 // 800
    incumbent_amount = budget * 350 // 800
    delegation_amount = incumbent_amount - incumbent_amount * 250 // 350
    amount = validator_amount + delegation_amount
    owner_hash = hex_bytes(script_hash(owner))

    closed = args.output / "android-wallet-reward-epoch.json"
    write_json(closed, {"epoch": epoch, "budget": budget})
    device.upload_file(ready, closed)
    (accrual,) = device.event("the certified wallet reward accrual", "walletDevnetRewardAccrued", TX_ID, stages=5)
    balance = query("/stem/stake-reward-balance", owner_hash)
    if int(balance["balance_shannons"], 16) != amount:
        raise RuntimeError("Certified wallet reward balance differs from both stake positions")
    marks = []
    ids = ((0, validator, validator_amount),
           (1, ckb_hash(b"Stem CKB delegation identity\0" + binary(delegation)), delegation_amount))
    for kind, identity, earned in ids:
        key = hex_bytes(le(epoch, 8) + bytes([kind]) + identity)
        mark = query("/stem/stake-reward-claim", key)
        if mark["record"] != hex_bytes(binary(accrual) + le(earned, 8)):
            raise RuntimeError("The certified claim marker differs from the accruing wallet transaction")
        marks.append({"key": key, "proof": mark})

    withdrawal, certified = device.event("the certified wallet reward withdrawal", "walletDevnetRewardWithdrawal",
                                         rf"{TX_ID} ([1-9][0-9]*)", stages=6)
    certified = int(certified)
    height, pending = pending_withdrawal(client, lane)
    if not pending or binary(pending)[72:104] != binary(withdrawal) or height < certified:
        raise RuntimeError("The wallet reward redemption did not queue the expected withdrawal")
    checkpoint = relay.advance(height, vault["secp"])
    l1.mine(2)
    (payout,) = device.event("the wallet-signed CKB reward release", "walletDevnetSubmission", f"CKB Vault payout {TX_ID}", stages=4)
    device.committed_ckb("the confirmed CKB payout transaction", payout)
    outcome = {"Withdrawal": withdrawal, "Payout": payout}
    check_vault_payout(l1, outcome, bootstrap["l1_consolidation"], pending, vault, amount, owner=owner)
    l1.mine(2)
    proven = l1.prove_committed(payout)
    settlement, _ = reconcile_payout(args, l1, fixture, spec_path, client, relay, outcome, lane,
                                     {"consolidation": bootstrap["l1_consolidation"], "anchor": bootstrap},
                                     range(certified, certified + 1), "android-stake-reward", handoff_epochs=handoff_epochs)
    for mark in marks:
        after = query("/stem/stake-reward-claim", mark["key"])
        if after["record"] != mark["proof"]["record"]:
            raise RuntimeError("The permanent reward claim marker changed after CKB payment")

    funds = query("/stem/fee-funds")["accounts"][0]
    backing = query("/stem/bridge-backing")
    get = lambda value, key: int(value[key], 16)
    if (get(query("/stem/stake-reward-balance", owner_hash), "balance_shannons") != 0
            or [get(funds, name) for name in ("accrued_shannons", "queued_shannons", "paid_shannons")] != [0, amount, amount]
            or get(backing, "liquid_shannons") != bootstrap["capacity"] - amount
            or get(backing, "circulating_shannons") != bootstrap["capacity"] - REWARD_FEE
            or get(backing, "unallocated_shannons") != REWARD_FEE - amount
            or get(backing, "pending_shannons") != 0):
        raise RuntimeError("The guardian settlement did not reconcile the wallet balance and its CKB backing")
    return {"transactions": {"Reward accrual": accrual, "Reward redemption": withdrawal, "Reward payout": payout},
            "closed_epoch": stake_epoch, "balance": balance, "claims": marks,
            "checkpoint": checkpoint, "payout_proof": proven, "settlement": settlement, "backing": backing}
