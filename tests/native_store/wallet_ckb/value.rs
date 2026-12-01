use ckb_types::{
    core::{DepType, ScriptHashType, TransactionBuilder},
    packed::{CellDep, CellInput, WitnessArgs},
};
use stem::native_store::{BridgeGenesis, LaneGenesis, RecipientLock, Retention, Store, lane_id};
use stem_bridge_wire::{self as wire_format, Gate, Withdrawal};
use stem_ledger::{
    Cell, Transaction,
    patricia::{Namespace, Patricia},
    protocol::{
        BridgeMint, BridgeSettlement, L1Anchor, L1AnchorUpdate, Limits, MintObservation, Operation, SettlementAction, VaultUpdate,
        settlement_digest,
    },
    record,
};

use super::{support::*, *};

#[test]
fn wallet_capacity_round_trips_through_the_ckb_vault() -> Result<()> {
    round_trip(None)
}

#[test]
#[ignore = "requires a CKB xUDT executable supporting standard 16-byte amounts"]
fn wallet_xudt_round_trips_through_the_original_ckb_type() -> Result<()> {
    let path = std::env::var_os("STEM_WALLET_XUDT").context("Set STEM_WALLET_XUDT to the xUDT executable")?;
    round_trip(Some(std::fs::read(path)?.into()))
}

fn round_trip(token_binary: Option<Bytes>) -> Result<()> {
    let mut ckb = Fixture::new()?;
    let mut native = super::super::Fixture::new()?;
    native.spec.network = NETWORK.pack();
    native.spec.limits.cell_write_bytes = 512 * 1024;
    let genesis = Byte32::from_slice(&hex_bytes(&ckb.profile["ckb"]["genesis"])?)?;
    let vault_program = build_contract("--bin", "vault-type")?;
    let deposit_program = build_contract("--bin", "deposit-lock")?;
    let vault_code = ckb_hash::blake2b_256(&vault_program);
    let deposit_code = ckb_hash::blake2b_256(&deposit_program);
    let mut contracts = vec![code_cell(81, vault_program), code_cell(82, deposit_program)];
    let token = token_binary.map(|code| {
        let kind = script(ckb_hash::blake2b_256(&code), ScriptHashType::Data1, &[83; 32]);
        let dep = code_cell(84, code);
        let info = (kind, dep.out_point.clone());
        contracts.push(dep);
        info
    });
    let gate_code = if token.is_some() {
        let gate = build_contract("--bin", "xudt-gate")?;
        let code = ckb_hash::blake2b_256(&gate);
        contracts.push(code_cell(85, gate));
        code
    } else {
        [0; 32]
    };
    let wrapped = build_contract("--bin", "bridge-udt")?;
    let wrapped_hash: Byte32 = ckb_hash::blake2b_256(&wrapped).pack();
    let authority_key = [90; 32];
    let publisher = CheckpointPublisher::new(&ckb, authority_key)?;
    let checkpoint_code = publisher.code;
    let checkpoint_id = publisher.id;
    let vault = |id| {
        script(
            vault_code,
            ScriptHashType::Data2,
            &[&[id; 32][..], &checkpoint_code, &checkpoint_id, genesis.as_slice(), &NETWORK].concat(),
        )
    };
    let native_vault = vault(88);
    let asset_vault = if token.is_some() { vault(89) } else { native_vault.clone() };
    let authority = relayer_lock(&ckb.owner(), &authority_key)?;
    let vault_lock = script(
        vault_code,
        ScriptHashType::Data2,
        &[asset_vault.calc_script_hash().as_slice(), authority.args().raw_data().as_ref()].concat(),
    );
    let asset = token.as_ref().map(|(kind, _)| kind.calc_script_hash());
    let vault_state = |payout: Option<&Withdrawal<'_>>| {
        let mut data = vec![0; wire_format::NATIVE_VAULT_SIZE];
        data[0] = if asset.is_some() { 2 } else { 1 };
        data[10..42].copy_from_slice(&deposit_code);
        data[42..74].copy_from_slice(authority.code_hash().as_slice());
        if let Some(paid) = payout {
            data[1] = 1;
            data[2..10].copy_from_slice(&(paid.nonce + 1).to_le_bytes());
            data[74..82].copy_from_slice(&paid.capacity.to_le_bytes());
            data[82..114].copy_from_slice(Script::from_slice(paid.recipient).unwrap().calc_script_hash().as_slice());
            data[114..146].copy_from_slice(&paid.id);
        }
        if let Some(asset) = &asset {
            data.extend_from_slice(&gate_code);
            data.extend_from_slice(asset.as_slice());
            data.extend_from_slice(&payout.map_or(0, |paid| paid.units).to_le_bytes());
        }
        Bytes::from(data)
    };
    let starting = ckb_cell(91, 50_000, vault_lock.clone(), Some(asset_vault.clone()), vault_state(None));
    let starting_tx =
        TransactionBuilder::default().output(starting.cell_output.clone()).output_data(vault_state(None).pack()).build();
    let starting = successor(&starting_tx, 0);
    let native_origin = if token.is_some() { point(92) } else { starting.out_point.clone() };
    let genesis_vault = point(93);
    let native_lane = lane_id(&genesis, &native_vault.calc_script_hash(), None);
    let lane = lane_id(&genesis, &asset_vault.calc_script_hash(), asset.as_ref());
    let prior = mark(38);
    let guardian = SigningKey::from_bytes(&[94; 32]);
    let generation: Byte32 = [95; 32].pack();
    let mut lanes = vec![LaneGenesis { vault_type: native_vault.clone(), vault: genesis_vault.clone(), l1_type: None }];
    if let Some((kind, _)) = &token {
        lanes.push(LaneGenesis { vault_type: asset_vault.clone(), vault: starting.out_point.clone(), l1_type: Some(kind.clone()) });
    }
    let limits = Limits { operations: 4, bytes: 128 * 1024, signatures: 4 };
    native.spec.bridge = Some(BridgeGenesis {
        l1_genesis: genesis.clone(),
        confirmations: 1,
        anchor: prior.clone(),
        guardian_generation: generation.clone(),
        guardians: vec![Member { key: guardian.verifying_key().to_bytes(), power: 1 }],
        wrapped_code_hash: wrapped_hash.clone(),
        burn_code_hash: [96; 32].pack(),
        lanes,
        recipient_locks: vec![RecipientLock { code_hash: ckb.owner().code_hash(), hash_type: ScriptHashType::Type, args_len: 20 }],
        reserved_recipient_locks: vec![],
        mint_limits: limits,
        settlement_limits: limits,
        anchor_limits: limits,
        deposits_per_block: 4,
        intercell_mailbox_code: None,
        checkpoint_fee_fund_code: None,
        fee_funds: None,
    });
    let lock = native.spec.development_cells.remove(0).1;
    native.spec.development_cells.clear();
    native.spec.development_validators = vec![(ckb.key(), 1)];
    let wrapped = Cell::new(50_000 * CKB, lock.lock(), vec![], wrapped)?;
    let directory = tempfile::tempdir()?;
    let mut store = Store::open(directory.path(), &native.spec, Retention::Archive)?;
    let checkpoint = publisher.kind(&ckb, &store)?;
    let mint = |deposit, previous, anchor, vault, units, deps: Vec<CellDep>, outputs: Vec<Cell>| -> Result<Transaction> {
        let statement = BridgeMint { l1_genesis: genesis.clone(), deposits: vec![deposit] };
        let observation = MintObservation {
            authority: generation.clone(),
            previous_anchor: previous,
            anchor,
            vault,
            capacity: outputs.iter().map(Cell::capacity).sum(),
            units,
        };
        let digest =
            Transaction::bridge_mint_signing_digest(&native.spec.network, &statement, &observation, deps.clone(), outputs.clone())?;
        let cert = certificate(&guardian, digest.as_slice(), observation.encode())?;
        Transaction::bridge_mint(statement, cert, deps, outputs)
    };
    let boot = mint(
        point(97),
        prior,
        mark(39),
        VaultUpdate { lane: native_lane, input: genesis_vault, output: native_origin.clone() },
        0,
        vec![],
        vec![lock, wrapped],
    )?;
    let boot_id = commit(&mut store, boot)?;
    let lock_dep = OutPoint::new(boot_id.clone(), 0);
    let token_dep = OutPoint::new(boot_id, 1);
    let opening_capacity = store.bridge_lane(&lane)?.capacity;
    ckb.profile.as_object_mut().unwrap().remove("staking");
    ckb.profile["stem"]["genesis"] = json!(hex(store.genesis_id().as_slice()));
    ckb.profile["stem"]["lock_code"] = json!(hex(native.lock.code_hash().as_slice()));
    ckb.profile["stem"]["lock_dep"] = json!(JsonPoint::from(lock_dep.clone()));
    ckb.profile["bridge"] = json!({
        "vault_type": JsonScript::from(native_vault), "checkpoint_type": JsonScript::from(checkpoint.clone()),
        "confirmations": 1, "burn_code": hex(&[96; 32]),
    });
    if let Some((kind, dep)) = &token {
        ckb.profile["bridge"]["tokens"] = json!([{
            "l1_type": JsonScript::from(kind.clone()),
            "l1_dep": {"out_point": JsonPoint::from(dep.clone()), "dep_type": "code"},
            "wrapped_code": hex(wrapped_hash.as_slice()), "wrapped_dep": JsonPoint::from(token_dep.clone()),
            "vault_type": JsonScript::from(asset_vault.clone()), "symbol": "XUDT", "decimals": 0,
        }]);
    }
    let account = stem_wallet_android::request("account", ckb.profile.clone(), PHRASE)?;
    let deposited_units: u128 = if token.is_some() { 900 } else { 0 };
    let ckb_funds = ckb.funds(98);
    let mut ckb_inputs = vec![ckb_funds];
    if let Some((kind, _)) = &token {
        ckb_inputs.push(ckb_cell(99, 2_000, ckb.owner(), Some(kind.clone()), 1250u128.to_le_bytes().to_vec().into()));
    }
    let mut request = json!({
        "profile": ckb.profile, "kind": "deposit", "sender_args": account["args"], "recipient": account["stem"],
        "amount": "900", "fee": "0.001", "ckb_cells": ckb_inputs.iter().map(wire).collect::<Vec<_>>(),
        "vault_point": JsonPoint::from(starting.out_point.clone()), "vault_tx": JsonTx::from(starting_tx.data()),
        "bond_per_byte": native.spec.capacity.bond_per_byte, "state_overhead": native.spec.capacity.state_overhead,
    });
    if let Some(asset) = &asset {
        request["asset_id"] = json!(hex(asset.as_slice()));
        request["token_amount"] = json!(deposited_units.to_string());
    }
    let (_, deposited) = ckb.sign(request)?;
    let ckb_inputs =
        deposited.input_pts_iter().map(|point| ckb_inputs.iter().find(|cell| cell.out_point == point).unwrap().clone()).collect();
    let wallet_contracts = contracts
        .iter()
        .filter(|dep| deposited.cell_deps().into_iter().any(|used| used.out_point() == dep.out_point))
        .cloned()
        .collect::<Vec<_>>();
    ckb.execute_with(deposited.clone(), ckb_inputs, wallet_contracts).context("CKB wallet deposit")?;
    let deposit = successor(&deposited, 0);
    if let Some((kind, _)) = &token {
        let change = deposited
            .outputs_with_data_iter()
            .filter(|(cell, _)| cell.lock() == ckb.owner() && cell.type_().to_opt().as_ref() == Some(kind))
            .map(|(_, data)| wire_format::amount(&data).unwrap())
            .sum::<u128>();
        assert_eq!(deposited_units + change, 1250);
    }
    let funded = ckb_cell(100, 5_000, authority.clone(), None, Bytes::new());
    let mut inputs = vec![starting.clone(), deposit.clone(), funded.clone()];
    let mut outputs = vec![(starting.cell_output.clone().as_builder().capacity(50_900 * CKB).build(), vault_state(None))];
    if let Some((kind, _)) = &token {
        let escrow = script(gate_code, ScriptHashType::Data1, &[asset_vault.calc_script_hash().as_slice(), &[1]].concat());
        let empty = ckb_cell(101, 500, escrow, Some(kind.clone()), 0u128.to_le_bytes().to_vec().into());
        outputs.push((empty.cell_output.clone(), deposited_units.to_le_bytes().to_vec().into()));
        inputs.push(empty);
    }
    outputs.push((funded.cell_output.clone().as_builder().capacity(5_000 * CKB - FEE).build(), Bytes::new()));
    let consolidation = build_ckb(&ckb, &contracts, &inputs, outputs, None);
    let consolidation = sign_relay(consolidation, 2, &authority_key)?;
    ckb.execute_with(consolidation.clone(), inputs, contracts.clone()).context("CKB vault consolidation")?;
    let consolidated = successor(&consolidation, 0);
    let data = deposit.mem_cell_data.as_ref().unwrap();
    let minted_cell = if let Some(asset) = &asset {
        let args = deposit.cell_output.lock().args().raw_data();
        let (vault, Gate::Deposit { chain, recipient }) = wire_format::gate(&args).context("Missing wallet deposit Gate")? else {
            anyhow::bail!("Unexpected escrow Gate")
        };
        assert_eq!(vault.as_slice(), asset_vault.calc_script_hash().as_slice());
        assert_eq!(chain, &NETWORK);
        assert_eq!(wire_format::amount(data), Some(deposited_units));
        let wrapped = script(wrapped_hash.unpack(), ScriptHashType::Data, asset.as_slice());
        Cell::new(900 * CKB, Script::from_slice(recipient)?, vec![wrapped], data.clone())?
    } else {
        Cell::from_slice(
            data.strip_prefix(b"STEM-PIN").and_then(|data| data.strip_prefix(&NETWORK)).context("Wrong wallet deposit memo")?,
        )?
    };
    assert_eq!(minted_cell.capacity(), u64::from(deposit.cell_output.capacity()));
    assert_eq!(hex(minted_cell.lock().calc_script_hash().as_slice()), account["stem_lock_hash"]);
    let deps = if token.is_some() { vec![CellDep::new_builder().out_point(token_dep.clone()).build()] } else { vec![] };
    let mint = mint(
        deposit.out_point.clone(),
        mark(39),
        mark(40),
        VaultUpdate { lane: lane.clone(), input: starting.out_point, output: consolidated.out_point.clone() },
        deposited_units,
        deps,
        vec![minted_cell],
    )?;
    let credit = OutPoint::new(commit(&mut store, mint)?, 0);
    let (credited, path) = store.prove_cell(&credit)?;
    let tree = Patricia::new(store.network().clone(), Namespace::Cells);
    assert!(credited.is_some());
    assert!(record::verify_cell(&tree, &store.tip().state.cell_root.unpack(), &credit, credited.as_ref(), &path));

    let beneficiary = stem_wallet_android::request(
        "account",
        ckb.profile.clone(),
        b"legal winner thank year wave sausage worth useful legal winner thank yellow",
    )?;
    let recipient_args = hex_bytes(&beneficiary["args"])?;
    let beneficiary_lock = ckb.owner().as_builder().args(recipient_args.pack()).build();
    assert_ne!(beneficiary_lock, ckb.owner());
    let withdrawal_units = if token.is_some() { 525 } else { 0 };
    let mut request = json!({
        "profile": ckb.profile, "kind": "withdraw", "sender_args": account["args"], "recipient": beneficiary["ckb"],
        "amount": "500", "fee": "0.001", "stem_cells": [live(&store, &credit)?], "stem_code": live(&store, &lock_dep)?,
        "bond_per_byte": native.spec.capacity.bond_per_byte, "state_overhead": native.spec.capacity.state_overhead,
    });
    if let Some(asset) = &asset {
        request["asset_id"] = json!(hex(asset.as_slice()));
        request["token_amount"] = json!(withdrawal_units.to_string());
        request["wrapped_cell"] = json!(live(&store, &token_dep)?);
    }
    let (_, transaction) = sign_stem(request, PHRASE)?;
    let burn_id = commit(&mut store, transaction).context("STEM wallet withdrawal")?;
    let pending_budget = store.bridge_lane(&lane)?;
    assert_eq!(pending_budget.capacity - pending_budget.reserved_capacity, opening_capacity + 400 * CKB);
    assert_eq!(pending_budget.reserved_capacity, 500 * CKB);
    assert_eq!(pending_budget.units - pending_budget.reserved_units, deposited_units - withdrawal_units);
    assert_eq!(pending_budget.reserved_units, withdrawal_units);
    assert_eq!(pending_budget.next_nonce, 0);
    let (record, path) = store.prove_bridge_withdrawal(&lane, 0)?;
    let record = record.context("Wallet withdrawal did not queue a Vault payout")?;
    assert!(Store::verify_bridge_withdrawal(store.network(), store.tip(), &lane, 0, &record, &path));
    let ticket = Withdrawal::decode(&NETWORK, &record).context("Malformed wallet withdrawal")?;
    assert_eq!((ticket.capacity, ticket.units), (500 * CKB, withdrawal_units));
    let recipient = Script::from_slice(ticket.recipient)?;
    assert_eq!(recipient, beneficiary_lock);
    let expected = stem_ledger::protocol::withdrawal_receipt(&lane, 0, &burn_id, 0, ticket.capacity, ticket.units, &recipient);
    assert_eq!(&record[32..], expected);
    let witness = [&(record.len() as u32).to_le_bytes()[..], &record, &path.encode()?].concat();
    let payout_output = CellOutput::new_builder()
        .lock(recipient)
        .capacity(ticket.capacity)
        .type_(token.as_ref().map(|(kind, _)| kind.clone()).pack())
        .build();
    let beneficiary_data = if asset.is_some() { withdrawal_units.to_le_bytes().to_vec().into() } else { Bytes::new() };
    let change = successor(&consolidation, if token.is_some() { 2 } else { 1 });
    let mut inputs = vec![consolidated.clone(), change.clone()];
    let mut outputs = vec![
        (payout_output, beneficiary_data),
        (consolidated.cell_output.clone().as_builder().capacity(50_400 * CKB).build(), vault_state(Some(&ticket))),
        (change.cell_output.as_builder().capacity(5_000 * CKB - FEE * 2).build(), Bytes::new()),
    ];
    if token.is_some() {
        let escrow = successor(&consolidation, 1);
        outputs.push((escrow.cell_output.clone(), (deposited_units - withdrawal_units).to_le_bytes().to_vec().into()));
        inputs.push(escrow);
    }
    let early = build_ckb(&ckb, &contracts, &inputs, outputs, Some(witness.clone()));
    let early = sign_relay(early, 1, &authority_key)?;
    let error = ckb.execute_with(early, inputs, contracts.clone()).expect_err("payout without CKB checkpoint");
    assert!(format!("{error:#}").contains("error code 16"));

    let checkpoint = publisher.publish_with_transaction(&ckb, &store, checkpoint)?;
    let checkpoint_header = store.tip().clone();
    let height = checkpoint_header.context.height;
    let advance =
        L1AnchorUpdate { l1_genesis: genesis.clone(), authority: generation.clone(), previous_anchor: mark(40), anchor: mark(41) };
    let digest = advance.digest(store.network());
    let tx = Transaction::control(Operation::L1AnchorUpdate(advance), certificate(&guardian, digest.as_slice(), Bytes::new())?)?;
    commit(&mut store, tx)?;
    assert_ne!(store.tip().state.system_root, checkpoint_header.state.system_root);
    drop(store);
    let mut store = Store::open(directory.path(), &native.spec, Retention::Archive)?;
    let (archived_record, archived_path) = store.prove_bridge_withdrawal_at(&lane, 0, height)?;
    assert_eq!(archived_record.as_deref(), Some(record.as_slice()));
    assert!(Store::verify_bridge_withdrawal(store.network(), &checkpoint_header, &lane, 0, &record, &archived_path));
    let (latest, latest_path) = store.prove_bridge_withdrawal(&lane, 0)?;
    assert_eq!(latest.as_deref(), Some(record.as_slice()));
    assert!(!Store::verify_bridge_withdrawal(store.network(), &checkpoint_header, &lane, 0, &record, &latest_path));
    let mut checkpoint_evidence = json!({
        "point": JsonPoint::from(checkpoint.cell.out_point.clone()), "transaction": JsonTx::from(checkpoint.transaction.data()),
    });
    add_inclusion(&mut checkpoint_evidence, &checkpoint.transaction);
    let code = |dep: &CellMeta| {
        json!({
            "point": JsonPoint::from(dep.out_point.clone()), "code": hex(dep.mem_cell_data.as_ref().unwrap()),
        })
    };
    let fee = ckb.funds(125);
    let vault_code = code(&contracts[0]);
    ckb.profile["bridge"]["payout_vault_dep"] = vault_code["point"].clone();
    let mut inputs = vec![consolidated.clone()];
    let mut draft = json!({
        "fee": "0.001", "sender_args": account["args"], "asset_id": asset.as_ref().map(|id| hex(id.as_slice())),
        "withdrawal_ticket": hex(&record), "checkpoint": checkpoint_evidence, "vault": wire(&consolidated),
        "vault_code": vault_code, "ckb_cells": [wire(&fee)],
    });
    if asset.is_some() {
        let gate = contracts.iter().find(|dep| ckb_hash::blake2b_256(dep.mem_cell_data.as_ref().unwrap()) == gate_code).unwrap();
        draft["gate_code"] = code(gate);
        ckb.profile["bridge"]["tokens"][0]["payout_gate_dep"] = json!(JsonPoint::from(gate.out_point.clone()));
        let escrow = successor(&consolidation, 1);
        draft["escrow"] = json!([wire(&escrow)]);
        inputs.push(escrow);
    }
    draft["profile"] = ckb.profile.clone();
    inputs.push(fee);
    let route = stem_wallet_android::request("vault_payout_route", draft.clone(), &[])?;
    assert_eq!(route["vault_dep"], draft["vault_code"]["point"]);
    if asset.is_some() {
        assert_eq!(route["escrow"]["gate_dep"], draft["gate_code"]["point"]);
        assert_eq!(route["escrow"]["lock"], json!(JsonScript::from(inputs[1].cell_output.lock())));
    }
    let reply = json!({"record": hex(&record), "proof": hex(&archived_path.encode()?)});
    let reply = json!({"height": height, "value": hex(&serde_json::to_vec(&reply)?)});
    let key = hex(&[ticket.lane.as_slice(), &ticket.nonce.to_le_bytes()].concat());
    let newest = json!({"record": hex(&record), "proof": hex(&latest_path.encode()?)});
    let newest = json!({"height": store.tip().context.height, "value": hex(&serde_json::to_vec(&newest)?)});
    let not_archived = stem_wallet_android::with_test_transport(
        move |_, packet| {
            let query: Value = serde_json::from_slice(packet)?;
            if query["height"] == 0 { Ok(newest.clone()) } else { Ok(json!({"error": "History unavailable"})) }
        },
        || stem_wallet_android::request("vault_payout_prepare", draft.clone(), &[]),
    );
    assert!(
        format!("{:#}", not_archived.expect_err("latest proof must not authorize an older checkpoint")).contains("does not match")
    );
    let review = stem_wallet_android::with_test_transport(
        move |kind, packet| {
            let query: Value = serde_json::from_slice(packet)?;
            assert_eq!(kind, 25);
            assert_eq!(query, json!({"path": "/stem/bridge-withdrawal", "height": height, "data": key, "prove": true}));
            Ok(reply.clone())
        },
        || stem_wallet_android::request("vault_payout_prepare", draft.clone(), &[]),
    )?;
    assert_eq!(review["withdrawal_witness"], hex(&witness));
    assert_eq!(review["height"], height);
    assert_eq!(review["recipient"], beneficiary["ckb"]);
    draft["withdrawal_witness"] = review["withdrawal_witness"].clone();
    let mut invalid = draft.clone();
    let mut damaged_witness = witness;
    *damaged_witness.last_mut().unwrap() ^= 1;
    invalid["withdrawal_witness"] = json!(hex(&damaged_witness));
    assert!(stem_wallet_android::request("vault_payout_prepare", invalid, &[]).is_err());
    let mut wrong_code = draft.clone();
    wrong_code["vault_code"]["code"] = json!("0x00");
    assert!(stem_wallet_android::request("vault_payout_prepare", wrong_code, &[]).is_err());
    let template: packed::Transaction = serde_json::from_value::<JsonTx>(review["ckb_template"].clone())?.into();
    draft["ccc_transaction"] = json!(hex(template.as_slice()));
    let mut different_transaction = draft.clone();
    different_transaction["ccc_transaction"] = json!(hex(TransactionBuilder::default().build().data().as_slice()));
    assert!(stem_wallet_android::request("vault_payout_sign", different_transaction, PHRASE).is_err());
    let signed = stem_wallet_android::request("vault_payout_sign", draft, PHRASE)?;
    assert_eq!(signed["id"], review["id"]);
    let payout: packed::Transaction = serde_json::from_value::<JsonTx>(signed["transaction"].clone())?.into();
    let payout = payout.into_view();
    contracts.push(checkpoint.cell);
    ckb.execute_with(payout.clone(), inputs, contracts).context("Wallet CKB checkpoint-backed payout")?;
    let mut evidence = json!({
        "profile": ckb.profile, "asset_id": asset.as_ref().map(|id| hex(id.as_slice())), "withdrawal_ticket": hex(&record),
        "point": JsonPoint::from(OutPoint::new(payout.hash(), 1)), "transaction": JsonTx::from(payout.data()),
    });
    assert_eq!(
        stem_wallet_android::request("vault_release", evidence.clone(), &[])?,
        json!({"candidate": true, "verified": false})
    );
    let mut unrelated = evidence.clone();
    unrelated["point"] = json!(JsonPoint::from(OutPoint::new(payout.hash(), 0)));
    assert_eq!(stem_wallet_android::request("vault_release", unrelated, &[])?, json!({"candidate": false, "verified": false}));
    add_inclusion(&mut evidence, &payout);
    assert_eq!(stem_wallet_android::request("vault_release", evidence.clone(), &[])?, json!({"candidate": true, "verified": true}));
    let altered = payout.as_advanced_builder().set_witnesses(vec![ckb_types::packed::Bytes::default()]).build();
    assert_eq!(payout.hash(), altered.hash());
    evidence["transaction"] = json!(JsonTx::from(altered.data()));
    assert!(stem_wallet_android::request("vault_release", evidence, &[]).is_err());

    let released = successor(&payout, 0);
    assert_eq!(released.cell_output.lock(), beneficiary_lock);
    assert_eq!(released.cell_output.type_().to_opt(), token.map(|(kind, _)| kind));
    assert_eq!(u64::from(released.cell_output.capacity()), ticket.capacity);
    if asset.is_some() {
        assert_eq!(wire_format::amount(released.mem_cell_data.as_ref().unwrap()), Some(withdrawal_units));
        let escrow = successor(&payout, 2);
        assert_eq!(escrow.cell_output, successor(&consolidation, 1).cell_output);
        assert_eq!(wire_format::amount(escrow.mem_cell_data.as_ref().unwrap()), Some(deposited_units - withdrawal_units));
    }
    let settled = BridgeSettlement {
        l1_genesis: genesis.clone(),
        authority: generation.clone(),
        previous_anchor: mark(41),
        anchor: mark(42),
        action: SettlementAction::WithdrawalPaid {
            vault: VaultUpdate { lane: lane.clone(), input: consolidated.out_point, output: OutPoint::new(payout.hash(), 1) },
            nonce: 0,
            receipt: ticket.id.pack(),
        },
    };
    let digest = settlement_digest(store.network(), &settled);
    let tx = Transaction::control(Operation::BridgeSettlement(settled), certificate(&guardian, digest.as_slice(), Bytes::new())?)?;
    commit(&mut store, tx)?;
    let (result, path) = store.prove_bridge_lane(&lane)?;
    assert_eq!(result.0.vault, OutPoint::new(payout.hash(), 1));
    assert_eq!(
        (result.0.capacity, result.0.units, result.0.next_nonce),
        (opening_capacity + 400 * CKB, deposited_units - withdrawal_units, 1)
    );
    assert!(Store::verify_bridge_lane(store.network(), store.tip(), &lane, &result, &path));
    assert!(store.bridge_receipt(&lane, 0)?.is_none());
    Ok(())
}

fn mark(height: u64) -> L1Anchor {
    L1Anchor { height, hash: [height as u8; 32].pack() }
}

pub(super) fn build_ckb(
    ckb: &Fixture,
    deps: &[CellMeta],
    inputs: &[CellMeta],
    outputs: Vec<(CellOutput, Bytes)>,
    input_type: Option<Vec<u8>>,
) -> TransactionView {
    let mut tx = TransactionBuilder::default()
        .cell_dep(CellDep::new_builder().out_point(ckb.secp_group.out_point.clone()).dep_type(DepType::DepGroup).build())
        .cell_deps(deps.iter().map(|dep| CellDep::new_builder().out_point(dep.out_point.clone()).build()))
        .inputs(inputs.iter().map(|cell| CellInput::new_builder().previous_output(cell.out_point.clone()).build()));
    for (output, data) in outputs {
        tx = tx.output(output).output_data(data.pack());
    }
    if let Some(input_type) = input_type {
        let witness = WitnessArgs::new_builder().input_type(Some(Bytes::from(input_type)).pack()).build();
        tx = tx.witness(witness.as_bytes().pack());
    }
    tx.build()
}
