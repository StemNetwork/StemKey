use std::{cell::RefCell, rc::Rc};

use ckb_types::core::ScriptHashType;
use ed25519_dalek::Signer;
use prost::Message;
use stem::native_store::{BridgeGenesis, FeeFundDestination, LaneGenesis, RecipientLock, Retention, StakeGenesis, Store, lane_id};
use stem_bridge_wire::Withdrawal;
use stem_ledger::{
    Cell, Transaction,
    proof::Tree,
    protocol::{
        BridgeMint, BridgeSettlement, L1Anchor, Limits, MintObservation, Operation, SettlementAction,
        StakeSnapshot as SnapshotOperation, VaultUpdate, settlement_digest, snapshot_body, snapshot_commitment, snapshot_digest,
    },
    record,
};
use stem_stake::{
    Anchor, Attestation, RegistryAnchor, StakeConfig, StakeDomain, StakeSnapshot,
    delegation::DelegationTree,
    jolteon::{Committee, HandoffProof, Point},
    l1::{DelegationId, guardian_generation},
};

use super::{support::*, value::build_ckb, *};

#[test]
fn wallet_stake_rewards_accrue_and_settle_after_a_real_ckb_committee_handoff() -> Result<()> {
    let mut ckb = Fixture::new()?;
    let mut native = super::super::Fixture::new()?;
    native.spec.network = NETWORK.pack();
    native.spec.limits.cell_write_bytes = 512 * 1024;
    let genesis = Byte32::from_slice(&hex_bytes(&ckb.profile["ckb"]["genesis"])?)?;
    let fee_key = [101; 32];
    let publisher = CheckpointPublisher::new(&ckb, fee_key)?;
    let vault_program = build_contract("--bin", "vault-type")?;
    let deposit_program = build_contract("--bin", "deposit-lock")?;
    let vault_code = ckb_hash::blake2b_256(&vault_program);
    let deposit_code = ckb_hash::blake2b_256(&deposit_program);
    let checkpoint = [publisher.code, publisher.id].concat();
    let vault_type =
        script(vault_code, ScriptHashType::Data2, &[&[102; 32][..], &checkpoint, genesis.as_slice(), &NETWORK].concat());
    let relayer = relayer_lock(&ckb.owner(), &fee_key)?;
    let vault_lock = script(
        vault_code,
        ScriptHashType::Data2,
        &[vault_type.calc_script_hash().as_slice(), relayer.args().raw_data().as_ref()].concat(),
    );
    let owner_hash = ckb.owner().calc_script_hash();
    let state = |payout: Option<&Withdrawal<'_>>| -> Bytes {
        let mut raw = vec![0; stem_bridge_wire::NATIVE_VAULT_SIZE];
        raw[0] = 1;
        raw[10..42].copy_from_slice(&deposit_code);
        raw[42..74].copy_from_slice(relayer.code_hash().as_slice());
        if let Some(payout) = payout {
            raw[1] = 1;
            raw[2..10].copy_from_slice(&(payout.nonce + 1).to_le_bytes());
            raw[74..82].copy_from_slice(&payout.capacity.to_le_bytes());
            raw[82..114].copy_from_slice(owner_hash.as_slice());
            raw[114..146].copy_from_slice(&payout.id);
        }
        raw.into()
    };
    let live_vault = ckb_cell(103, 100_000, vault_lock, Some(vault_type.clone()), state(None));
    let lane = lane_id(&genesis, &vault_type.calc_script_hash(), None);
    let guardian = SigningKey::from_bytes(&[104; 32]);
    let guardians = vec![Member { key: guardian.verifying_key().to_bytes(), power: 1 }];
    let generation = guardian_generation(&guardians);
    let at = |height: u64| L1Anchor { height, hash: [height as u8; 32].pack() };
    let budget = Limits { operations: 4, bytes: 128 * 1024, signatures: 4 };
    native.spec.bridge = Some(BridgeGenesis {
        l1_genesis: genesis.clone(),
        confirmations: 1,
        anchor: at(38),
        guardian_generation: generation.pack(),
        guardians: guardians.clone(),
        wrapped_code_hash: [105; 32].pack(),
        burn_code_hash: [106; 32].pack(),
        lanes: vec![LaneGenesis { vault_type: vault_type.clone(), vault: point(107), l1_type: None }],
        recipient_locks: vec![RecipientLock { code_hash: ckb.owner().code_hash(), hash_type: ScriptHashType::Type, args_len: 20 }],
        reserved_recipient_locks: vec![],
        mint_limits: budget,
        settlement_limits: budget,
        anchor_limits: budget,
        deposits_per_block: 4,
        intercell_mailbox_code: None,
        checkpoint_fee_fund_code: None,
        fee_funds: Some(std::array::from_fn(|index| FeeFundDestination {
            basis_points: [6500, 1500, 1000, 1000][index],
            recipient: ckb.owner().as_builder().args(Bytes::from(vec![108 + index as u8; 20])).build(),
        })),
    });

    let initial_key = ckb.key();
    let successor_key = SigningKey::from_bytes(&[112; 32]);
    let next_key = successor_key.verifying_key().to_bytes();
    let stake_args = [
        &[113; 32][..],
        &NETWORK,
        genesis.as_slice(),
        &(100 * CKB).to_le_bytes(),
        &5u64.to_le_bytes(),
        &12u64.to_le_bytes(),
        &checkpoint,
        native.spec.chain_id.as_bytes(),
    ]
    .concat();
    let registry_type = ckb.registry_type.clone().as_builder().args(Bytes::from(stake_args)).build();
    let registry_id: [u8; 32] = registry_type.calc_script_hash().unpack();
    let domain = StakeDomain { stem_network_id: NETWORK, ckb_genesis: genesis.unpack(), registry_id };
    let owner: [u8; 32] = ckb.owner().calc_script_hash().unpack();
    let delegation = DelegationId { registry: registry_id, validator: initial_key, owner, nonce: [114; 32] };
    let mut delegation_tree = DelegationTree::new(NETWORK, registry_id, initial_key);
    delegation_tree.insert(delegation, 100 * CKB)?;
    let mut original_validator = stake(initial_key, 0);
    original_validator.delegated_amount = 100 * CKB;
    original_validator.delegation_root = delegation_tree.root();
    let registry = Registry::new(NETWORK, 1, generation, [0; 32], vec![original_validator])?;
    let registry_anchor = |registry: &Registry, height: u64| RegistryAnchor {
        block: Anchor { height, hash: [height as u8; 32] },
        sequence: registry.sequence(),
        commitment: registry.commitment(),
    };
    let initial = StakeSnapshot {
        domain,
        guardian_generation: generation,
        parent: None,
        target_epoch: 0,
        registry: registry_anchor(&registry, 38),
    };
    let config = StakeConfig {
        minimum_bond: 100 * CKB,
        shannons_per_power: 100 * CKB,
        max_validators: 2,
        max_total_power: 100,
        blocks_per_epoch: 5,
    };
    let lock_code = native.spec.development_cells.remove(0).1;
    native.spec.development_cells.clear();
    native.spec.stake = Some(StakeGenesis {
        registry_type: registry_type.clone(),
        config,
        signing_window: 4,
        limits: budget,
        statement: initial,
        registry: registry.clone(),
        guardians,
        signatures: vec![Attestation { guardian: 0, signature: guardian.sign(&initial.signing_digest()).to_bytes() }],
    });
    let directory = tempfile::tempdir()?;
    let mut store = Store::open(directory.path(), &native.spec, Retention::Archive)?;
    let roster = CommitteeChange {
        epoch: 0,
        activation_height: 1,
        members: store.genesis_validators().iter().map(|(key, power)| Member { key: *key, power: *power as u64 }).collect(),
    };
    assert_eq!(roster.members, vec![Member { key: initial_key, power: 2 }]);
    ckb.profile["stem"]["committee"] = json!(hex(&roster.encode()));
    ckb.profile["stem"]["genesis"] = json!(hex(store.genesis_id().as_slice()));
    ckb.profile["stem"]["lock_code"] = json!(hex(native.lock.code_hash().as_slice()));
    ckb.profile["staking"]["registry_type"] = json!(JsonScript::from(registry_type));
    ckb.profile["staking"]["rewards"] = json!(true);
    let checkpoint = publisher.kind(&ckb, &store)?;
    ckb.profile["bridge"] = json!({
        "vault_type": JsonScript::from(vault_type), "checkpoint_type": JsonScript::from(checkpoint.clone()),
        "confirmations":1, "burn_code":hex(&[106;32]),
    });
    let wallet = stem_wallet_android::request("account", ckb.profile.clone(), PHRASE)?;
    let stem_owner = script(native.lock.code_hash().unpack(), ScriptHashType::Data, &hex_bytes(&wallet["args"])?);
    let funds = Cell::new(2_000 * CKB, stem_owner, vec![], Bytes::new())?;
    let outputs = vec![lock_code, funds];
    let mint = BridgeMint { l1_genesis: genesis.clone(), deposits: vec![point(115)] };
    let observation = MintObservation {
        authority: generation.pack(),
        previous_anchor: at(38),
        anchor: at(39),
        vault: VaultUpdate { lane: lane.clone(), input: point(107), output: live_vault.out_point.clone() },
        capacity: outputs.iter().map(Cell::capacity).sum(),
        units: 0,
    };
    let digest = Transaction::bridge_mint_signing_digest(store.network(), &mint, &observation, vec![], outputs.clone())?;
    let tx = Transaction::bridge_mint(mint, certificate(&guardian, digest.as_slice(), observation.encode())?, vec![], outputs)?;
    let minted = next_block(&mut store, tx)?;
    assert_eq!(store.tip().context.height, 1);
    let lock_point = OutPoint::new(minted.clone(), 0);
    ckb.profile["stem"]["lock_dep"] = json!(JsonPoint::from(lock_point.clone()));

    original_validator.exit_epoch = Some(1);
    let mut validators = vec![original_validator, stake(next_key, 1)];
    validators.sort_unstable_by_key(|record| record.validator_pubkey);
    let next_registry = Registry::new(NETWORK, 2, generation, [0; 32], validators)?;
    let next = StakeSnapshot {
        domain,
        guardian_generation: generation,
        parent: Some(initial.registry),
        target_epoch: 1,
        registry: registry_anchor(&next_registry, 39),
    };
    let body = snapshot_body(&next, &next_registry, &[])?;
    let snapshot = SnapshotOperation {
        epoch: 1,
        signing_anchor: store.tip().id(store.network()),
        commitment: snapshot_commitment(store.network(), &body),
    };
    let digest = snapshot_digest(store.network(), &snapshot);
    next_block(
        &mut store,
        Transaction::control(Operation::StakeSnapshot(snapshot), certificate(&guardian, digest.as_slice(), body)?)?,
    )?;
    let funding = OutPoint::new(minted, 1);
    let payment = json!({
        "profile": ckb.profile, "kind": "stem", "sender_args": wallet["args"], "recipient": wallet["stem"],
        "amount": "100", "fee": "800", "stem_cells": [live(&store, &funding)?],
        "stem_code": live(&store, &lock_point)?, "bond_per_byte": native.spec.capacity.bond_per_byte,
        "state_overhead": native.spec.capacity.state_overhead,
    });
    let (_, fee_payment) = sign_stem(payment, PHRASE)?;
    let payment_output = OutPoint::new(next_block(&mut store, fee_payment)?, 0);
    let boundary = config.effective_height(1)? - 1;
    while store.tip().context.height < boundary {
        store.commit(store.prepare(&[], store.tip().context.timestamp_ms + 1, false)?)?;
    }
    let (record, path) = store.prove_reward_epoch(0)?;
    let closed = record.context("Epoch did not close after the election")?;
    assert!(Store::verify_reward_epoch(store.network(), store.tip(), &closed, &path));
    assert_eq!(closed.budget, 520 * CKB);
    let (announcement, path) = store.prove_announced_committee()?;
    let incoming = CommitteeChange::decode(&announcement)?;
    assert_eq!(incoming.members, vec![Member { key: next_key, power: 1 }]);
    let genesis_id = store.genesis_id().unpack();
    let outgoing = Committee::new(NETWORK, genesis_id, 0, &roster.members)?;
    let boundary_id = store.tip().id(store.network()).unpack();
    let handoff = HandoffProof {
        boundary_header: store.tip().encode().to_vec(),
        parent_qc: committee_vote(
            &outgoing,
            &ckb.validator,
            Point { view: boundary, parent_view: boundary - 1, header: boundary_id },
        )?,
        seal_qc: committee_vote(
            &outgoing,
            &ckb.validator,
            Point { view: boundary + 1, parent_view: boundary, header: outgoing.seal_header(boundary_id) },
        )?,
        announcement,
        path: path.encode()?.to_vec(),
    }
    .encode_to_vec();
    let first_checkpoint = publisher.advance(
        &ckb,
        &store,
        checkpoint.clone(),
        None,
        CheckpointAdvance { height: boundary, committee: &roster, proof: handoff.clone(), terminal: true },
    )?;
    let committee = Committee::at_anchor(NETWORK, genesis_id, 1, boundary_id, &incoming.members)?;
    let store = Rc::new(RefCell::new(store));
    let provider = RewardNode { store: store.clone(), boundary, handoff, committee, signer: successor_key };

    stem_wallet_android::with_test_transport(
        move |kind, packet| provider.reply(kind, packet),
        || {
            let prove_cell = |point: &OutPoint| {
                stem_wallet_android::request(
                    "prove_live",
                    json!({
                        "profile": ckb.profile, "point": JsonPoint::from(point.clone()),
                    }),
                    &[],
                )
            };
            let live = prove_cell(&payment_output)?;
            assert_eq!(live["height"], boundary);
            assert_eq!(live["live"], true);
            assert_eq!(live["capacity"], (100 * CKB).to_string());
            assert_eq!(prove_cell(&funding)?["live"], false);

            let window = stem_wallet_android::request(
                "stake_reward_epochs",
                json!({
                    "profile": ckb.profile, "sender_args": wallet["args"],
                }),
                &[],
            )?;
            assert_eq!(window["height"], boundary);
            assert_eq!(window["epochs"][0]["epoch"], 0);
            assert_eq!(window["epochs"][0]["registry_commitment"], hex(&registry.commitment()));
            assert_eq!(window["epochs"][0]["committee"], hex(&roster.encode()));
            let metadata = StakeCell { owner: [119; 32], first_active_height: 1, first_inactive_height: 0, penalty: [0; 32] };
            let discovery = json!({
                "profile": ckb.profile, "sender_args": wallet["args"],
                "history": [{"epoch":0, "committee":window["epochs"][0]["committee"], "registry":hex(&registry.encode()),
                    "validators":[{"validator":hex(&initial_key),"metadata":hex(&metadata.encode())}],
                    "delegations":[{"identity":hex(&delegation.encode()),"active":(100*CKB).to_string()}],
                }],
            });
            let mut missing = discovery.clone();
            missing["history"][0]["delegations"] = json!([]);
            assert!(stem_wallet_android::request("stake_reward_discover", missing, &[]).is_err());
            let epochs = stem_wallet_android::request("stake_reward_discover", discovery.clone(), &[])?;
            assert_eq!(epochs[0]["subjects"].as_array().unwrap().len(), 1);
            assert_eq!(epochs[0]["subjects"][0]["identity"], hex(&delegation.encode()));
            assert_eq!(epochs[0]["subjects"][0]["proof"], hex(&delegation_tree.prove(&delegation.commitment())));
            let claim_request = json!({
                "profile": ckb.profile, "sender_args": wallet["args"], "redeem": false, "epochs":epochs,
            });
            let accrual = stem_wallet_android::request("stake_reward_plan", claim_request.clone(), &[])?;
            assert_eq!(accrual["amount"], (260 * CKB).to_string());
            let accrual_id = admit_and_commit(&store, &ckb, &accrual)?;
            assert_eq!(stem_wallet_android::request("stake_reward_discover", discovery, &[])?, json!([]));
            let replay = stem_wallet_android::request("stake_reward_plan", claim_request, &[]).expect_err("Duplicate earnings");
            assert!(replay.to_string().contains("already claimed"));
            let duplicate = Transaction::from_slice(&hex_bytes(&accrual["transaction"])?)?;
            assert!(store.borrow().check(&duplicate).is_err());
            let (mark, path) = store.borrow().prove_stake_reward_claim(0, 1, &delegation.commitment())?;
            let mark: [u8; 40] = mark.context("Missing reward claim marker")?.try_into().unwrap();
            assert_eq!(&mark[..32], accrual_id.as_slice());
            assert!(Store::verify_stake_reward_claim(
                store.borrow().network(),
                store.borrow().tip(),
                0,
                1,
                &delegation.commitment(),
                Some(&mark),
                &path
            ));
            let payout_request = json!({"profile":ckb.profile, "sender_args":wallet["args"], "redeem":true, "epochs":[]});
            let payout = stem_wallet_android::request("stake_reward_plan", payout_request.clone(), &[])?;
            assert_eq!(payout["amount"], accrual["amount"]);
            assert_eq!(payout["recipient"], wallet["ckb"]);
            let id = admit_and_commit(&store, &ckb, &payout)?;
            let height = store.borrow().tip().context.height;
            let receipt = stem_wallet_android::request(
                "prove_execution",
                json!({
                    "profile":ckb.profile, "height":height, "index":0, "id":hex(id.as_slice()), "withdrawal":true,
                }),
                &[],
            )?;
            assert_eq!(receipt["height"], height);
            assert_eq!(receipt["nonce"], 0);
            assert!(stem_wallet_android::request("stake_reward_plan", payout_request, &[]).is_err());

            let (record, path) = store.borrow().prove_bridge_withdrawal(&lane, 0)?;
            let data = record.context("Missing reward withdrawal")?;
            assert_eq!(receipt["withdrawal_ticket"], hex(&data));
            let ticket = Withdrawal::decode(&NETWORK, &data).context("Malformed reward withdrawal")?;
            assert_eq!(ticket.capacity, 260 * CKB);
            assert_eq!(Script::from_slice(ticket.recipient)?, ckb.owner());
            let witness = [&(data.len() as u32).to_le_bytes()[..], &data, &path.encode()?].concat();
            let proof = certify_height(
                &store.borrow(),
                height,
                boundary,
                &Committee::at_anchor(NETWORK, genesis_id, 1, boundary_id, &incoming.members)?,
                &SigningKey::from_bytes(&[112; 32]),
            )?;
            let published = publisher.advance(
                &ckb,
                &store.borrow(),
                checkpoint,
                Some(&first_checkpoint),
                CheckpointAdvance { height, committee: &incoming, proof, terminal: false },
            )?;

            let relay_fee = ckb_cell(116, 1_000, relayer.clone(), None, Bytes::new());
            let beneficiary = CellOutput::new_builder().lock(ckb.owner()).capacity(ticket.capacity).build();
            let vault_after = live_vault.cell_output.clone().as_builder().capacity(100_000 * CKB - ticket.capacity).build();
            let change = relay_fee.cell_output.clone().as_builder().capacity(1_000 * CKB - FEE).build();
            let inputs = vec![live_vault.clone(), relay_fee];
            let outputs = vec![(beneficiary, Bytes::new()), (vault_after, state(Some(&ticket))), (change, Bytes::new())];
            let mut deps = vec![code_cell(117, vault_program), code_cell(118, deposit_program), first_checkpoint.cell];
            let early = sign_relay(build_ckb(&ckb, &deps, &inputs, outputs.clone(), Some(witness.clone())), 1, &fee_key)?;
            let error =
                ckb.execute_with(early, inputs.clone(), deps.clone()).expect_err("Handoff checkpoint lacks the new withdrawal");
            assert!(format!("{error:#}").contains("error code 16"));
            deps[2] = published.cell;
            let tx = sign_relay(build_ckb(&ckb, &deps, &inputs, outputs, Some(witness)), 1, &fee_key)?;
            ckb.execute_with(tx.clone(), inputs, deps).context("CKB Vault payout of wallet stake rewards")?;
            let mut evidence = json!({
                "profile":ckb.profile, "withdrawal_ticket":receipt["withdrawal_ticket"],
                "point":JsonPoint::from(OutPoint::new(tx.hash(), 1)), "transaction":JsonTx::from(tx.data()),
            });
            add_inclusion(&mut evidence, &tx);
            assert_eq!(stem_wallet_android::request("vault_release", evidence, &[])?, json!({"candidate":true, "verified":true}));
            let release = tx.output(0).unwrap();
            assert_eq!(release.lock(), ckb.owner());
            assert_eq!(u64::from(release.capacity()), ticket.capacity);

            let settled = BridgeSettlement {
                l1_genesis: genesis,
                authority: generation.pack(),
                previous_anchor: at(39),
                anchor: at(40),
                action: SettlementAction::WithdrawalPaid {
                    vault: VaultUpdate { lane: lane.clone(), input: live_vault.out_point, output: OutPoint::new(tx.hash(), 1) },
                    nonce: 0,
                    receipt: ticket.id.pack(),
                },
            };
            let digest = settlement_digest(store.borrow().network(), &settled);
            let settled = Transaction::control(
                Operation::BridgeSettlement(settled),
                certificate(&guardian, digest.as_slice(), Bytes::new())?,
            )?;
            next_block(&mut store.borrow_mut(), settled)?;
            let proved = stem_wallet_android::request("prove_lane", json!({"profile":ckb.profile}), &[])?;
            assert_eq!(proved["next_nonce"], 1);
            assert_eq!(proved["vault"], json!(JsonPoint::from(OutPoint::new(tx.hash(), 1))));
            assert!(store.borrow().bridge_receipt(&lane, 0)?.is_none());
            Ok(())
        },
    )
}

fn stake(validator_pubkey: [u8; 32], activation_epoch: u64) -> StakeData {
    let metadata = StakeCell {
        owner: [119; 32],
        first_active_height: if activation_epoch == 0 { 1 } else { 6 },
        first_inactive_height: 0,
        penalty: [0; 32],
    };
    StakeData {
        validator_pubkey,
        bonded_amount: 100 * CKB,
        delegated_amount: 0,
        delegation_root: [0; 32],
        commission_bps: 0,
        unbonding_amount: 0,
        activation_epoch,
        exit_epoch: None,
        fault_height: 0,
        fault_start_height: 0,
        first_active_height: metadata.first_active_height,
        first_inactive_height: 0,
        stake_cell_hash: metadata.commitment(),
    }
}

fn next_block(store: &mut Store, tx: Transaction) -> Result<Byte32> {
    let id = tx.id(store.network());
    store.commit(store.prepare(&[tx], store.tip().context.timestamp_ms + 1, false)?)?;
    Ok(id)
}

fn admit_and_commit(store: &Rc<RefCell<Store>>, ckb: &Fixture, plan: &Value) -> Result<Byte32> {
    stem_wallet_android::request(
        "stem_submit",
        json!({
            "host": ckb.profile["stem"]["host"], "port": ckb.profile["stem"]["port"], "transaction": plan["transaction"],
        }),
        &[],
    )?;
    let tx = Transaction::from_slice(&hex_bytes(&plan["transaction"])?)?;
    let id = next_block(&mut store.borrow_mut(), tx)?;
    assert_eq!(plan["id"], hex(id.as_slice()));
    Ok(id)
}

struct RewardNode {
    store: Rc<RefCell<Store>>,
    boundary: u64,
    handoff: Vec<u8>,
    committee: Committee,
    signer: SigningKey,
}

impl RewardNode {
    fn reply(&self, kind: u32, packet: &[u8]) -> Result<Value> {
        let store = self.store.borrow();
        match kind {
            20 => {
                let tx = Transaction::from_slice(packet)?;
                store.check(&tx)?;
                Ok(json!({"admitted": hex(&ckb_hash::blake2b_256(packet))}))
            }
            22 => {
                let height = u64::from_le_bytes(packet.try_into()?);
                anyhow::ensure!(height >= self.boundary);
                if height == self.boundary {
                    return Ok(json!({"epoch":0,"handoff":true,"proof":hex(&self.handoff)}));
                }
                let proof = certify_height(&store, height, self.boundary, &self.committee, &self.signer)?;
                Ok(json!({"epoch":1,"handoff":false,"proof":hex(&proof)}))
            }
            24 => {
                assert_eq!(packet, 0u64.to_le_bytes());
                Ok(json!({"proof":hex(&self.handoff)}))
            }
            25 => {
                let query: Value = serde_json::from_slice(packet)?;
                let data = hex_bytes(&query["data"])?;
                let height = store.tip().context.height;
                assert_eq!(query["prove"], true);
                let bytes = match query["path"].as_str() {
                    Some("/stem/wallet-rewards") => store.wallet_reward_proofs(&data)?,
                    Some("/stem/wallet-reward-epochs") => {
                        let before = if data.is_empty() { None } else { Some(u64::from_le_bytes(data.as_slice().try_into()?)) };
                        store.wallet_reward_epochs(before)?
                    }
                    Some("/stem/cell") => {
                        let point = OutPoint::from_slice(&data)?;
                        let (cell, proof) = store.prove_cell(&point)?;
                        let cell = cell.map(|cell| hex(&record::encode_cell(&point, &cell)));
                        serde_json::to_vec(&json!({"cell":cell,"proof":hex(&proof.encode()?)}))?.into()
                    }
                    Some("/stem/bridge-lane") => {
                        let ((lane, request), proof) = store.prove_bridge_lane(&Byte32::from_slice(&data)?)?;
                        serde_json::to_vec(&json!({"record":hex(&lane.encode(request)),"proof":hex(&proof.encode()?)}))?.into()
                    }
                    Some("/stem/execution") => {
                        assert_eq!(query["height"], height);
                        let position = u32::from_le_bytes(data.as_slice().try_into()?);
                        let (txs, receipts) = store.execution(height)?.context("Missing executed reward")?;
                        let tx = Tree::transactions(store.network().clone(), &txs)?.prove(position)?;
                        let receipt = Tree::receipts(store.network().clone(), &receipts)?.prove(position)?;
                        serde_json::to_vec(&json!({
                            "transaction":hex(txs[position as usize].as_slice()), "receipt":hex(&receipts[position as usize].encode()),
                            "proof":hex(&tx.encode_execution_pair(&receipt)?),
                        }))?
                        .into()
                    }
                    other => anyhow::bail!("Unexpected wallet proof query {other:?}"),
                };
                Ok(json!({"height":height,"value":hex(&bytes)}))
            }
            other => anyhow::bail!("Unexpected wallet request {other}"),
        }
    }
}
