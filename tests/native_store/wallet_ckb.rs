use std::{fs::OpenOptions, io::Write, os::unix::fs::OpenOptionsExt, process::Command, sync::Arc};

use anyhow::{Context, Result};
use ckb_chain_spec::{ChainSpec, consensus::ConsensusBuilder};
use ckb_jsonrpc_types::{CellOutput as JsonOutput, OutPoint as JsonPoint, Script as JsonScript, Transaction as JsonTx};
use ckb_resource::{Resource, SPEC_DEV_FILE_NAME};
use ckb_script::{TransactionScriptsVerifier, TxVerifyEnv};
use ckb_traits::{CellDataProvider, ExtensionProvider, HeaderProvider};
use ckb_types::{
    bytes::Bytes,
    core::{
        EpochNumberWithFraction, HeaderBuilder, HeaderView, TransactionView,
        cell::{CellMeta, CellMetaBuilder, ResolvedTransaction},
        hardfork::HardForks,
    },
    packed::{self, Byte32, CellOutput, OutPoint, OutPointVec, Script},
    prelude::*,
};
use ed25519_dalek::SigningKey;
use serde_json::{Value, json};
use stem_stake::{
    Member, Registry, StakeData,
    jolteon::CommitteeChange,
    l1::{DelegationBond, RELATIVE_BLOCKS, StakeCell},
};

use super::polytype_attachment::build_contract;

#[path = "wallet_ckb/rewards.rs"]
mod rewards;
#[path = "wallet_ckb/spore.rs"]
mod spore;
#[path = "wallet_ckb/support.rs"]
mod support;
#[path = "wallet_ckb/value.rs"]
mod value;

const PHRASE: &[u8] = b"abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const CKB: u64 = 100_000_000;
const NETWORK: [u8; 32] = [2; 32];
const FEE: u64 = 100_000;

fn hex(data: &[u8]) -> String {
    format!("0x{}", hex::encode(data))
}

#[derive(Clone)]
struct CkbContext;

impl CellDataProvider for CkbContext {
    fn get_cell_data(&self, _: &OutPoint) -> Option<Bytes> {
        None
    }
    fn get_cell_data_hash(&self, _: &OutPoint) -> Option<Byte32> {
        None
    }
}
impl HeaderProvider for CkbContext {
    fn get_header(&self, _: &Byte32) -> Option<HeaderView> {
        None
    }
}
impl ExtensionProvider for CkbContext {
    fn get_block_extension(&self, _: &Byte32) -> Option<packed::Bytes> {
        None
    }
}

struct Fixture {
    profile: Value,
    account: Value,
    validator: SigningKey,
    registry_type: Script,
    script_dep: CellMeta,
    secp_group: CellMeta,
    secp_deps: Vec<CellMeta>,
}

impl Fixture {
    fn new() -> Result<Self> {
        let registry_code = build_contract("--bin", "stake-registry")?;
        let script_dep = CellMetaBuilder::from_cell_output(CellOutput::default(), registry_code.clone())
            .out_point(OutPoint::new([16; 32].pack(), 0))
            .build();
        let genesis = ChainSpec::load_from(&Resource::bundled(SPEC_DEV_FILE_NAME.to_owned()))
            .and_then(|spec| spec.build_consensus())
            .map_err(|error| anyhow::anyhow!("test chain genesis: {error}"))?
            .genesis_block()
            .clone();
        let txs = genesis.transactions();
        let dep_group_tx = &txs[1];
        let secp_group = CellMetaBuilder::from_cell_output(
            dep_group_tx.output(0).unwrap(),
            dep_group_tx.outputs_data().get(0).unwrap().raw_data(),
        )
        .out_point(OutPoint::new(dep_group_tx.hash(), 0))
        .build();
        let secp_deps = OutPointVec::from_slice(secp_group.mem_cell_data.as_ref().unwrap())?
            .into_iter()
            .map(|point| {
                let index: u32 = point.index().unpack();
                let tx = txs.iter().find(|tx| tx.hash() == point.tx_hash()).unwrap();
                CellMetaBuilder::from_cell_output(
                    tx.output(index as usize).unwrap(),
                    tx.outputs_data().get(index as usize).unwrap().raw_data(),
                )
                .out_point(point)
                .build()
            })
            .collect();
        let args = [
            &[6; 32][..],
            &NETWORK,
            genesis.hash().as_slice(),
            &(100 * CKB).to_le_bytes(),
            &10u64.to_le_bytes(),
            &4u64.to_le_bytes(),
            &[7; 32],
            &[8; 32],
            b"wallet-stake",
        ]
        .concat();
        let registry_type = Script::new_builder()
            .code_hash(ckb_hash::blake2b_256(&registry_code))
            .hash_type(ckb_types::core::ScriptHashType::Data2)
            .args(Bytes::from(args))
            .build();
        let validator = SigningKey::from_bytes(&[19; 32]);
        let committee = CommitteeChange {
            epoch: 0,
            activation_height: 1,
            members: vec![Member { key: *validator.verifying_key().as_bytes(), power: 1 }],
        }
        .encode();
        let profile = json!({
            "version": 1, "name": "Wallet staking test",
            "ckb": { "rpc": "https://ckb.invalid", "hrp": "ckt", "genesis": hex(genesis.hash().as_slice()),
                "secp_dep": JsonPoint::from(secp_group.out_point.clone()) },
            "stem": { "host": "stem.invalid", "port": 9000, "network": hex(&NETWORK), "genesis": hex(&[3; 32]),
               "committee": hex(&committee), "lock_code": hex(&[4; 32]), "lock_dep": JsonPoint::from(OutPoint::new([5; 32].pack(), 0)) },
            "staking": { "registry_type": JsonScript::from(registry_type.clone()), "registry_dep": JsonPoint::from(script_dep.out_point.clone()) },
        });
        let account = stem_wallet_android::request("account", profile.clone(), PHRASE)?;
        Ok(Self { profile, account, validator, registry_type, script_dep, secp_group, secp_deps })
    }

    fn key(&self) -> [u8; 32] {
        *self.validator.verifying_key().as_bytes()
    }

    fn owner(&self) -> Script {
        serde_json::from_value::<JsonScript>(self.account["ckb_lock"].clone()).unwrap().into()
    }

    fn registry(&self, point: u8, old: Registry) -> CellMeta {
        let output = CellOutput::new_builder()
            .capacity(1000 * CKB)
            .lock(
                self.registry_type
                    .clone()
                    .as_builder()
                    .args(Bytes::from([self.registry_type.calc_script_hash().as_slice(), &[0]].concat()))
                    .build(),
            )
            .type_(Some(self.registry_type.clone()).pack())
            .build();
        CellMetaBuilder::from_cell_output(output, old.encode().into()).out_point(OutPoint::new([point; 32].pack(), 0)).build()
    }

    fn funds(&self, point: u8) -> CellMeta {
        CellMetaBuilder::from_cell_output(CellOutput::new_builder().capacity(10_000 * CKB).lock(self.owner()).build(), Bytes::new())
            .out_point(OutPoint::new([point; 32].pack(), 0))
            .build()
    }

    fn request(&self, kind: &str, amount: u64, registry: &CellMeta, funds: &CellMeta) -> Value {
        json!({
            "profile": self.profile, "sender_args": self.account["args"], "kind": kind,
            "recipient": hex(&self.key()), "amount": amount.to_string(), "fee": "0.001",
            "ckb_cells": [wire(funds)], "staking": {"registry": wire(registry) }
        })
    }

    fn sign(&self, mut draft: Value) -> Result<(Value, TransactionView)> {
        let review = stem_wallet_android::request("prepare", draft.clone(), &[])?;
        let template: packed::Transaction = serde_json::from_value::<JsonTx>(review["ckb_template"].clone())?.into();
        draft["ccc_transaction"] = json!(hex(template.as_slice()));
        let signed = stem_wallet_android::request("sign", draft, PHRASE)?;
        assert_eq!(signed["id"], review["id"]);
        let tx: packed::Transaction = serde_json::from_value::<JsonTx>(signed["transaction"].clone())?.into();
        Ok((signed, tx.into_view()))
    }

    fn execute(&self, tx: TransactionView, inputs: Vec<CellMeta>) -> Result<()> {
        self.execute_with(tx, inputs, [self.script_dep.clone()])
    }

    fn execute_with(
        &self,
        tx: TransactionView,
        inputs: Vec<CellMeta>,
        contracts: impl IntoIterator<Item = CellMeta>,
    ) -> Result<()> {
        let total_input: u64 = inputs.iter().map(|cell| u64::from(cell.cell_output.capacity())).sum();
        let total_output: u64 = tx.outputs().into_iter().map(|cell| u64::from(cell.capacity())).sum();
        assert_eq!(total_input - total_output, FEE);
        let mut deps = self.secp_deps.clone();
        deps.extend(contracts);
        let resolved = ResolvedTransaction {
            transaction: tx,
            resolved_inputs: inputs,
            resolved_cell_deps: deps,
            resolved_dep_groups: vec![self.secp_group.clone()],
        };
        let consensus = ConsensusBuilder::default().hardfork_switch(HardForks::new_dev()).build();
        let tip = HeaderBuilder::default().number(200u64).epoch(EpochNumberWithFraction::new(200, 0, 1)).build();
        TransactionScriptsVerifier::new(
            Arc::new(resolved),
            CkbContext,
            Arc::new(consensus),
            Arc::new(TxVerifyEnv::new_commit(&tip)),
        )
        .verify(100_000_000)
        .context("wallet transaction rejected by CKB consensus scripts")?;
        Ok(())
    }
}

fn wire(cell: &CellMeta) -> Value {
    json!({
        "out_point": JsonPoint::from(cell.out_point.clone()), "output": JsonOutput::from(cell.cell_output.clone()),
        "output_data": hex(cell.mem_cell_data.as_ref().unwrap()),
    })
}

fn successor(tx: &TransactionView, index: u32) -> CellMeta {
    CellMetaBuilder::from_cell_output(tx.output(index as usize).unwrap(), tx.outputs_data().get(index as usize).unwrap().raw_data())
        .out_point(OutPoint::new(tx.hash(), index))
        .build()
}

#[test]
fn wallet_stake_registration_increase_and_exit_execute_on_ckb_vm() -> Result<()> {
    let f = Fixture::new()?;
    let registry = f.registry(20, Registry::new(NETWORK, 0, [21; 32], [0; 32], vec![])?);
    let funds = f.funds(22);
    let mut draft = f.request("stake_register", 500, &registry, &funds);
    draft["staking"]["epoch"] = json!(1);
    draft["staking"]["commission_bps"] = json!(350);
    let challenge = stem_wallet_android::request("prepare", draft.clone(), &[])?;
    let signing_dir = tempfile::tempdir()?;
    let request_file = signing_dir.path().join("request.json");
    let key_file = signing_dir.path().join("key");
    std::fs::write(&request_file, serde_json::to_vec(&challenge["registration_request"])?)?;
    OpenOptions::new().write(true).create_new(true).mode(0o600).open(&key_file)?.write_all(&f.validator.to_bytes())?;
    let validator_seal = Command::new(env!("CARGO_BIN_EXE_stem"))
        .args(["stake", "sign-registration", "--request"])
        .arg(&request_file)
        .arg("--key-file")
        .arg(&key_file)
        .output()?;
    anyhow::ensure!(
        validator_seal.status.success(),
        "validator registration signer: {}",
        String::from_utf8_lossy(&validator_seal.stderr)
    );
    let signature: Value = serde_json::from_slice(&validator_seal.stdout)?;
    assert_eq!(signature["digest"], challenge["validator_digest"]);
    draft["staking"]["signature"] = signature["signature"].clone();
    let (_, registered) = f.sign(draft.clone())?;
    f.execute(registered.clone(), vec![registry, funds])?;
    draft["staking"]["commission_bps"] = json!(351);
    assert!(f.sign(draft).is_err());

    let registry = successor(&registered, 0);
    let stake = successor(&registered, 1);
    let funds = successor(&registered, 2);
    let event = stem_wallet_android::request(
        "stake_reward_registry_event",
        json!({
            "profile":f.profile, "point":JsonPoint::from(registry.out_point.clone()), "input_index":0u64,
            "transaction":JsonTx::from(registered.data()),
        }),
        &[],
    )?;
    let historical = Registry::decode(registry.mem_cell_data.as_ref().unwrap())?;
    assert_eq!(event["registry_commitment"], hex(&historical.commitment()));
    let metadata = support::hex_bytes(&event["validator"]["metadata"])?;
    assert_eq!(StakeCell::decode(&metadata)?.owner, f.owner().calc_script_hash().as_slice());
    let mut ownership = json!({
        "profile": f.profile, "sender_args": f.account["args"], "registry": wire(&registry),
        "validator_positions": [wire(&stake)],
    });
    let validators = stem_wallet_android::request("stake_summary", ownership.clone(), &[])?;
    assert_eq!(validators["validators"][0]["key"], hex(&f.key()));
    assert_eq!(validators["validators"][0]["owned"], true);
    ownership["sender_args"] = json!(hex(&[17; 20]));
    assert_eq!(stem_wallet_android::request("stake_summary", ownership, &[])?["validators"][0]["owned"], false);
    let mut draft = f.request("stake_increase", 25, &registry, &funds);
    draft["staking"]["position"] = wire(&stake);
    let (_, increased) = f.sign(draft)?;
    f.execute(increased.clone(), vec![registry, stake, funds])?;

    let registry = successor(&increased, 0);
    let stake = successor(&increased, 1);
    let funds = successor(&increased, 2);
    let mut draft = f.request("stake_exit", 0, &registry, &funds);
    draft["staking"]["position"] = wire(&stake);
    draft["staking"]["epoch"] = json!(4);
    let (_, exited) = f.sign(draft)?;
    f.execute(exited.clone(), vec![registry, stake, funds])?;
    let old = Registry::decode(successor(&exited, 0).mem_cell_data.as_ref().unwrap())?;
    let record = old.record(&f.key()).unwrap();
    assert_eq!((record.bonded_amount, record.exit_epoch), (525 * CKB, Some(4)));

    // Start from the live CKB successor produced after checkpoint-authenticated retirement.
    let retired = StakeCell {
        owner: f.owner().calc_script_hash().unpack(),
        first_active_height: 11,
        first_inactive_height: 41,
        penalty: [0; 32],
    };
    let record = StakeData { first_active_height: 11, first_inactive_height: 41, stake_cell_hash: retired.commitment(), ..record };
    let registry =
        f.registry(25, Registry::new(NETWORK, old.sequence() + 1, old.guardian_generation(), old.retired_root(), vec![record])?);
    let data = [&record.bonded_amount.to_le_bytes()[..], &1u64.to_le_bytes(), &4u64.to_le_bytes(), &retired.encode()].concat();
    let position = CellMetaBuilder::from_cell_output(exited.output(1).unwrap(), Bytes::from(data))
        .out_point(OutPoint::new([26; 32].pack(), 1))
        .build();
    let funds = successor(&exited, 2);
    let mut draft = f.request("stake_withdraw", 0, &registry, &funds);
    draft["staking"]["position"] = wire(&position);
    draft["staking"]["origin_height"] = json!(100);
    draft["staking"]["tip_height"] = json!(104);
    let (receipt, withdrawn) = f.sign(draft)?;
    assert_eq!(receipt["stake"]["returned"], u64::from(position.cell_output.capacity()).to_string());
    f.execute(withdrawn.clone(), vec![registry, position, funds])?;
    let final_state = Registry::decode(successor(&withdrawn, 0).mem_cell_data.as_ref().unwrap())?;
    assert!(final_state.record(&f.key()).is_none());
    assert_ne!(final_state.retired_root(), [0; 32]);
    Ok(())
}

#[test]
fn wallet_delegation_and_unbonding_execute_on_ckb_vm() -> Result<()> {
    let f = Fixture::new()?;
    let owner = f.owner().calc_script_hash().unpack();
    let active = StakeCell { owner, first_active_height: 11, first_inactive_height: 0, penalty: [0; 32] };
    let validator = StakeData {
        validator_pubkey: f.key(),
        bonded_amount: 500 * CKB,
        delegated_amount: 0,
        unbonding_amount: 0,
        delegation_root: [0; 32],
        commission_bps: 250,
        activation_epoch: 1,
        exit_epoch: None,
        fault_height: 0,
        fault_start_height: 0,
        first_active_height: 11,
        first_inactive_height: 0,
        stake_cell_hash: active.commitment(),
    };
    let registry = f.registry(23, Registry::new(NETWORK, 7, [21; 32], [0; 32], vec![validator])?);
    let funds = f.funds(24);
    let (review, delegated) = f.sign(f.request("delegate", 100, &registry, &funds))?;
    f.execute(delegated.clone(), vec![registry, funds])?;

    let registry = successor(&delegated, 0);
    let mut position = successor(&delegated, 1);
    let funds = successor(&delegated, 2);
    let identity = review["stake"]["identity"].clone();
    let mut recovered = json!({
        "profile": f.profile, "sender_args": f.account["args"],
        "position": wire(&position), "transaction": JsonTx::from(delegated.data()),
    });
    let indexed = stem_wallet_android::request("stake_delegation_position", recovered.clone(), &[])?;
    assert_eq!(indexed["identity"], identity);
    assert_eq!(indexed["active"], (100 * CKB).to_string());
    assert_eq!(indexed["verified"], false);
    support::add_inclusion(&mut recovered, &delegated);
    let verified = stem_wallet_android::request("stake_delegation_position", recovered.clone(), &[])?;
    assert_eq!(verified["identity"], identity);
    assert_eq!(verified["verified"], true);
    assert_eq!(verified["owned"], true);
    let mut foreign = recovered.clone();
    foreign["sender_args"] = json!(hex(&[17; 20]));
    assert_eq!(stem_wallet_android::request("stake_delegation_position", foreign, &[])?["owned"], false);
    let mut witnesses: Vec<_> = delegated.witnesses().into_iter().collect();
    witnesses.push(Bytes::from_static(b"changed witness").pack());
    let forged = delegated.as_advanced_builder().set_witnesses(witnesses).build();
    assert_eq!(delegated.hash(), forged.hash());
    recovered["transaction"] = json!(JsonTx::from(forged.data()));
    assert!(stem_wallet_android::request("stake_delegation_position", recovered, &[]).is_err());

    let mut another = f.request("delegate", 50, &registry, &funds);
    let challenge = stem_wallet_android::request("prepare", another.clone(), &[])?;
    assert!(challenge["delegation_identity"].is_string());
    another["staking"]["delegations"] = json!([]);
    assert!(f.sign(another.clone()).is_err());
    let principal = json!({"identity": verified["identity"], "active": verified["active"]});
    another["staking"]["delegations"] = json!([principal]);
    let (second, delegated_more) = f.sign(another)?;
    assert_eq!(second["stake"]["identity"], challenge["delegation_identity"]);
    f.execute(delegated_more.clone(), vec![registry, funds])?;
    let registry = successor(&delegated_more, 0);
    let funds = successor(&delegated_more, 2);
    let second_position = stem_wallet_android::request(
        "stake_delegation_position",
        json!({
            "profile": f.profile, "sender_args": f.account["args"], "position": wire(&successor(&delegated_more, 1)),
            "transaction": JsonTx::from(delegated_more.data()),
        }),
        &[],
    )?;
    assert_eq!(second_position["active"], (50 * CKB).to_string());
    assert_ne!(second_position["identity"], identity);

    // A checkpoint relayer confirms activation before the beneficiary can reduce principal.
    let mut draft = f.request("delegate_reduce", 25, &registry, &funds);
    draft["staking"]["position"] = wire(&position);
    draft["staking"]["identity"] = identity.clone();
    assert!(f.sign(draft.clone()).is_err());
    let mut bond = DelegationBond::decode(position.mem_cell_data.as_ref().unwrap())?;
    bond.creation_sequence = 0;
    bond.first_active_height = 21;
    position.mem_cell_data = Some(Bytes::copy_from_slice(&bond.encode()));
    position.mem_cell_data_hash = Some(ckb_hash::blake2b_256(bond.encode()).pack());
    draft["staking"]["position"] = wire(&position);
    assert!(f.sign(draft.clone()).is_err());
    draft["staking"]["delegations"] = json!([
        principal, {"identity": second_position["identity"], "active": second_position["active"]},
    ]);
    let (_, reduced) = f.sign(draft)?;
    f.execute(reduced.clone(), vec![registry, position, funds])?;
    let after_reduction = Registry::decode(successor(&reduced, 0).mem_cell_data.as_ref().unwrap())?;
    let validator = after_reduction.record(&f.key()).unwrap();
    assert_eq!((validator.delegated_amount, validator.unbonding_amount), (125 * CKB, 25 * CKB));
    let event = stem_wallet_android::request(
        "stake_reward_registry_event",
        json!({
            "profile": f.profile, "point":JsonPoint::from(OutPoint::new(reduced.hash(), 0)), "input_index":0u64,
            "transaction":JsonTx::from(reduced.data()),
        }),
        &[],
    )?;
    assert_eq!(event["registry_commitment"], hex(&after_reduction.commitment()));
    assert_eq!(event["delegation"]["identity"], identity);
    assert_eq!(event["delegation"]["active"], (75 * CKB).to_string());

    // Once the checkpointed cutoff is in the position, the wallet enforces the CKB delay.
    let registry = successor(&reduced, 0);
    let mut position = successor(&reduced, 1);
    let funds = successor(&reduced, 2);
    let mut bond = DelegationBond::decode(position.mem_cell_data.as_ref().unwrap())?;
    bond.cutoff_height = 31;
    position.mem_cell_data = Some(Bytes::copy_from_slice(&bond.encode()));
    position.mem_cell_data_hash = Some(ckb_hash::blake2b_256(bond.encode()).pack());
    let mut draft = f.request("delegate_withdraw", 0, &registry, &funds);
    draft["staking"]["position"] = wire(&position);
    draft["staking"]["identity"] = identity;
    draft["staking"]["origin_height"] = json!(100);
    draft["staking"]["tip_height"] = json!(103);
    assert!(f.sign(draft.clone()).is_err());
    draft["staking"]["tip_height"] = json!(104);
    let (review, withdrawn) = f.sign(draft)?;
    let since: u64 = withdrawn.inputs().get(1).unwrap().since().unpack();
    assert_eq!(since, RELATIVE_BLOCKS | 4);
    assert_eq!(review["stake"]["returned"], (25 * CKB).to_string());
    f.execute(withdrawn, vec![registry, position, funds])?;
    Ok(())
}

#[test]
fn wallet_intercell_crosses_ckb_and_stem_and_rejects_replay() -> Result<()> {
    use ckb_types::core::{Capacity, ScriptHashType, TransactionBuilder};
    use ed25519_dalek::Signer;
    use stem::native_store::{BridgeGenesis, LaneGenesis, RecipientLock, lane_id};
    use stem_bridge_wire::intercell::{MailboxState, Message};
    use stem_ledger::protocol::{
        BridgeMint, Certificate, L1Anchor, Limits, MintObservation, VaultUpdate,
        l1_reference::{L1Reference, L1ReferenceKind, encode_reference_set, l1_reference_digest},
    };
    use stem_stake::intercell::Inbox;
    use support::{CheckpointPublisher, add_inclusion, commit, hex_bytes, live, relayer_lock, sign_relay, sign_stem};

    let mut ckb = Fixture::new()?;
    let mut stem = super::Fixture::new()?;
    stem.spec.network = NETWORK.pack();
    let mailbox_bytes = build_contract("--bin", "intercell-mailbox")?;
    let mailbox_code: Byte32 = ckb_hash::blake2b_256(&mailbox_bytes).pack();
    ckb.script_dep = CellMetaBuilder::from_cell_output(CellOutput::default(), mailbox_bytes)
        .out_point(OutPoint::new([50; 32].pack(), 0))
        .build();
    let genesis = Byte32::from_slice(&hex::decode(ckb.profile["ckb"]["genesis"].as_str().unwrap().trim_start_matches("0x"))?)?;
    let owner = ckb.owner();
    let guardian = SigningKey::from_bytes(&[51; 32]);
    let generation: Byte32 = [52; 32].pack();
    let adopted = L1Anchor { height: 40, hash: [53; 32].pack() };
    let prior = L1Anchor { height: 38, hash: [48; 32].pack() };
    let resolve_policy = Limits { operations: 4, bytes: 64 * 1024, signatures: 4 };
    let script = |code: [u8; 32], hash_type: ScriptHashType, args: &[u8]| {
        Script::new_builder().code_hash(code).hash_type(hash_type).args(Bytes::copy_from_slice(args)).build()
    };
    let relay_key = [54; 32];
    let publisher = CheckpointPublisher::new(&ckb, relay_key)?;
    let checkpoint = publisher.code;
    let checkpoint_id = publisher.id;
    let vault = script(
        [56; 32],
        ScriptHashType::Data2,
        &[&[57; 32][..], &checkpoint, &checkpoint_id, genesis.as_slice(), &NETWORK].concat(),
    );
    stem.spec.bridge = Some(BridgeGenesis {
        l1_genesis: genesis.clone(),
        confirmations: 1,
        anchor: prior.clone(),
        guardian_generation: generation.clone(),
        guardians: vec![Member { key: guardian.verifying_key().to_bytes(), power: 1 }],
        wrapped_code_hash: [58; 32].pack(),
        burn_code_hash: [59; 32].pack(),
        lanes: vec![LaneGenesis { vault_type: vault.clone(), vault: OutPoint::new([60; 32].pack(), 0), l1_type: None }],
        recipient_locks: vec![RecipientLock { code_hash: owner.code_hash(), hash_type: ScriptHashType::Type, args_len: 20 }],
        reserved_recipient_locks: vec![],
        mint_limits: resolve_policy,
        settlement_limits: resolve_policy,
        anchor_limits: resolve_policy,
        deposits_per_block: 4,
        intercell_mailbox_code: Some(mailbox_code.clone()),
        checkpoint_fee_fund_code: None,
        fee_funds: None,
    });
    let committee = hex::decode(ckb.profile["stem"]["committee"].as_str().unwrap().trim_start_matches("0x"))?;
    let roster = stem_stake::jolteon::roster_id(&committee);
    let checkpoint_type =
        script(checkpoint, ScriptHashType::Data2, &[&checkpoint_id[..], &NETWORK, genesis.as_slice(), &[3; 32], &roster].concat());
    ckb.profile.as_object_mut().unwrap().remove("staking");
    ckb.profile["stem"]["lock_code"] = json!(hex(stem.lock.code_hash().as_slice()));
    ckb.profile["stem"]["lock_dep"] = json!(JsonPoint::from(stem.deps[0].out_point()));
    ckb.profile["bridge"] = json!({
        "vault_type": JsonScript::from(vault.clone()), "checkpoint_type": JsonScript::from(checkpoint_type),
        "confirmations": 1, "burn_code": hex(&[59; 32]),
        "reference_authority": { "generation": hex(generation.as_slice()),
            "guardians": [{"ed25519": hex(guardian.verifying_key().as_bytes()), "power": 1}] },
        "intercell": {"code": hex(mailbox_code.as_slice()), "dep": JsonPoint::from(ckb.script_dep.out_point.clone()),
            "mailboxes": [{"id": hex(&[61; 32]), "label": "Test mail"}]},
    });
    let account = stem_wallet_android::request("account", ckb.profile.clone(), PHRASE)?;
    let routes =
        stem_wallet_android::request("intercell_routes", json!({"profile": ckb.profile, "sender_args": account["args"]}), &[])?;
    let mailbox_kind: Script = serde_json::from_value::<JsonScript>(routes["mailboxes"][0]["type"].clone())?.into();
    let initial = CellOutput::new_builder().lock(owner.clone()).type_(Some(mailbox_kind).pack()).build();
    let capacity = initial.occupied_capacity(Capacity::bytes(MailboxState::HEADER)?)?;
    let mailbox = CellMetaBuilder::from_cell_output(
        initial.as_builder().capacity(capacity).build(),
        Bytes::from(vec![0; MailboxState::HEADER]),
    )
    .out_point(OutPoint::new([62; 32].pack(), 0))
    .build();
    let ckb_funds = ckb.funds(63);
    let payload = "CKB to STEM custody proof ".repeat(20);
    let request = json!({
        "profile": ckb.profile, "sender_args": account["args"], "kind": "intercell_ckb",
        "recipient": account["stem"], "amount": "0", "fee": "0.001", "payload": payload,
        "ckb_cells": [wire(&ckb_funds)], "intercell_material": {"mailbox_id": routes["mailboxes"][0]["id"], "mailbox": wire(&mailbox)},
    });
    let (posted, ckb_tx) = ckb.sign(request)?;
    assert_ne!(posted["intercell"]["top_up"], "0");
    ckb.execute(ckb_tx.clone(), vec![mailbox, ckb_funds])?;
    let output = successor(&ckb_tx, 0);
    let raw = output.mem_cell_data.as_ref().unwrap().clone();
    let message = Message::decode(MailboxState::decode(&raw).unwrap().outgoing).unwrap();
    let message_id = message.id();
    let receiver = message.receiver;
    assert_eq!(posted["message_id"], hex(&message_id));
    assert_eq!(message.payload, payload.as_bytes());
    assert_eq!(message.nonce, 0);

    let reference = L1Reference {
        kind: L1ReferenceKind::Historical,
        genesis: genesis.clone(),
        out_point: output.out_point.clone(),
        creation: L1Anchor { height: 39, hash: [64; 32].pack() },
        anchor: adopted.clone(),
        output: output.cell_output,
        data: raw,
    };
    let reference = reference.encode();
    let references = encode_reference_set(&[reference.clone()])?;
    let digest = l1_reference_digest(&stem.spec.network, &generation.unpack(), &references);
    let votes =
        json!([{"records": [hex(&reference)], "signer": 0, "signature": hex(&guardian.sign(digest.as_slice()).to_bytes())}]);
    let recipient = script(
        stem.lock.code_hash().unpack(),
        ScriptHashType::Data,
        &hex::decode(account["args"].as_str().unwrap().trim_start_matches("0x"))?,
    );
    assert_eq!(recipient.calc_script_hash().as_slice(), receiver.as_slice());
    let code = stem.spec.development_cells.remove(0).1;
    stem.spec.development_cells.clear();
    stem.spec.limits.cell_write_bytes = 512 * 1024;
    let funds = super::Cell::new(200 * CKB, recipient, vec![], Bytes::new())?;
    let outputs = vec![code, funds.clone(), funds];
    let mint = BridgeMint { l1_genesis: genesis.clone(), deposits: vec![OutPoint::new([65; 32].pack(), 0)] };
    let observation = MintObservation {
        authority: generation.clone(),
        previous_anchor: prior,
        anchor: adopted,
        vault: VaultUpdate {
            lane: lane_id(&genesis, &vault.calc_script_hash(), None),
            input: OutPoint::new([60; 32].pack(), 0),
            output: OutPoint::new([66; 32].pack(), 0),
        },
        capacity: outputs.iter().map(super::Cell::capacity).sum(),
        units: 0,
    };
    let digest = super::Transaction::bridge_mint_signing_digest(&stem.spec.network, &mint, &observation, vec![], outputs.clone())?;
    let cert = Certificate::new(
        observation.encode(),
        vec![stem_stake::Attestation { guardian: 0, signature: guardian.sign(digest.as_slice()).to_bytes() }],
    )?;
    let mint = super::Transaction::bridge_mint(mint, cert, vec![], outputs)?;
    let mint_id = mint.id(&stem.spec.network);
    let code_point = OutPoint::new(mint_id.clone(), 0);
    let inputs = [OutPoint::new(mint_id.clone(), 1), OutPoint::new(mint_id, 2)];
    ckb.profile["stem"]["lock_dep"] = json!(JsonPoint::from(code_point.clone()));
    let directory = tempfile::tempdir()?;
    let mut store = stem::native_store::Store::open(directory.path(), &stem.spec, stem::native_store::Retention::Archive)?;
    store.commit(store.prepare(&[mint], super::TIME, false)?)?;
    let receive = |store: &stem::native_store::Store, input: &OutPoint| -> Result<super::Transaction> {
        let live = |point| -> Result<String> {
            let (cell, _) = store.prove_cell(point)?;
            Ok(hex(&stem_ledger::record::encode_cell(point, &cell.context("missing STEM funding Cell")?)))
        };
        let draft = json!({
            "profile": ckb.profile, "sender_args": account["args"], "kind": "intercell_receive",
            "recipient": account["stem"], "amount": "0", "fee": "0.001",
            "bond_per_byte": stem.spec.capacity.bond_per_byte, "state_overhead": stem.spec.capacity.state_overhead,
            "intercell_material": {"votes": votes}, "stem_cells": [live(input)?], "stem_code": live(&code_point)?,
        });
        let reviewed = stem_wallet_android::request("prepare", draft.clone(), &[])?;
        assert_eq!(reviewed["message_hash"], posted["message_hash"]);
        let sealed = stem_wallet_android::request("sign", draft, PHRASE)?;
        assert_eq!(sealed["id"], reviewed["id"]);
        let bytes = hex::decode(sealed["transaction"].as_str().unwrap().trim_start_matches("0x"))?;
        super::Transaction::from_slice(&bytes)
    };
    let tx = receive(&store, &inputs[0])?;
    let block = store.prepare(&[tx], super::TIME, false)?;
    assert_eq!(block.receipts()[0].protocol_result.as_ref(), message_id.as_slice());
    store.commit(block)?;
    let (inbox, proof) = store.prove_intercell(true, &message_id)?;
    assert!(stem::native_store::Store::verify_intercell(store.network(), store.tip(), true, &message_id, inbox.as_deref(), &proof));
    let duplicate = receive(&store, &inputs[1])?;
    let error = store.check(&duplicate).expect_err("repeated delivery must fail");
    assert!(format!("{error:#}").contains("Intercell message nonce already used"));

    ckb.profile["stem"]["genesis"] = json!(hex(store.genesis_id().as_slice()));
    let checkpoint_type = publisher.kind(&ckb, &store)?;
    ckb.profile["bridge"]["checkpoint_type"] = json!(JsonScript::from(checkpoint_type.clone()));
    let recipient_lock = relayer_lock(&ckb.owner(), &relay_key)?;
    let recipient_mailbox = script(
        mailbox_code.unpack(),
        ScriptHashType::Data2,
        &[&[67; 32][..], genesis.as_slice(), &NETWORK, recipient_lock.calc_script_hash().as_slice(), &checkpoint, &checkpoint_id]
            .concat(),
    );
    let destination = stem_wallet_android::request(
        "intercell_destination",
        json!({
            "profile": ckb.profile, "type": JsonScript::from(recipient_mailbox.clone()),
        }),
        &[],
    )?;
    let draft = json!({
        "profile": ckb.profile, "sender_args": account["args"], "kind": "intercell", "recipient": destination["hash"],
        "amount": "0", "fee": "0.001", "payload": "STEM to CKB custody proof", "message_nonce": 41,
        "bond_per_byte": stem.spec.capacity.bond_per_byte, "state_overhead": stem.spec.capacity.state_overhead,
        "stem_cells": [live(&store, &inputs[1])?], "stem_code": live(&store, &code_point)?,
    });
    let (sent, tx) = sign_stem(draft.clone(), PHRASE)?;
    let change = OutPoint::new(commit(&mut store, tx)?, 0);
    let mut own_mailbox_draft = draft;
    own_mailbox_draft["recipient"] = routes["mailboxes"][0]["type_hash"].clone();
    let mut incoming = vec![];
    let mut change = change;
    for nonce in 42..=43 {
        own_mailbox_draft["message_nonce"] = json!(nonce);
        own_mailbox_draft["stem_cells"] = json!([live(&store, &change)?]);
        let (sent, tx) = sign_stem(own_mailbox_draft.clone(), PHRASE)?;
        change = OutPoint::new(commit(&mut store, tx)?, 0);
        let id = hex_bytes(&sent["message_id"])?.try_into().expect("Message ID length");
        let (record, proof) = store.prove_intercell(false, &id)?;
        incoming.push((sent, store.tip().context.height, record.context("Missing message in outbox")?, proof.encode()?));
    }
    let id: [u8; 32] = hex_bytes(&sent["message_id"])?.try_into().expect("Intercell ID length");
    let (outbox, path) = store.prove_intercell(false, &id)?;
    let outbox = outbox.context("Wallet message did not reach the certified outbox")?;
    assert!(stem::native_store::Store::verify_intercell(store.network(), store.tip(), false, &id, Some(&outbox), &path));
    let receiver: [u8; 32] = hex_bytes(&destination["hash"])?.try_into().expect("Mailbox hash length");
    let mut inbox = Inbox::new(receiver);
    let mailbox_data = |root: [u8; 32]| Bytes::from([&0u64.to_le_bytes()[..], &root].concat());
    let output = CellOutput::new_builder().lock(recipient_lock).type_(Some(recipient_mailbox).pack()).capacity(1_000 * CKB).build();
    let origin = TransactionBuilder::default().output(output.clone()).output_data(mailbox_data(inbox.root()).pack()).build();
    let previous = successor(&origin, 0);
    let replay = inbox.path(&id);
    inbox.insert(id)?;
    let path = path.encode()?;
    let witness =
        [&(outbox.len() as u32).to_le_bytes()[..], &(path.len() as u32).to_le_bytes(), &[0; 4], &outbox, &path, &replay].concat();
    let relay = |inputs: &[CellMeta], deps: &[CellMeta]| {
        let output = output.clone().as_builder().capacity(u64::from(inputs[0].cell_output.capacity()) - FEE).build();
        sign_relay(
            value::build_ckb(&ckb, deps, inputs, vec![(output, mailbox_data(inbox.root()))], Some(witness.clone())),
            0,
            &relay_key,
        )
    };
    let mut deps = vec![ckb.script_dep.clone()];
    let early = relay(std::slice::from_ref(&previous), &deps)?;
    let error = ckb.execute_with(early, vec![previous.clone()], deps.clone()).expect_err("CKB relay requires a checkpoint");
    assert!(format!("{error:#}").contains("error code 84"));
    let published = publisher.publish_with_transaction(&ckb, &store, checkpoint_type)?;
    let checkpoint_header = store.tip().clone();
    let checkpoint_height = checkpoint_header.context.height;
    deps.push(published.cell.clone());
    let delivered = relay(std::slice::from_ref(&previous), &deps)?;
    ckb.execute_with(delivered.clone(), vec![previous], deps.clone()).context("CKB relay of a certified STEM message")?;
    let mut evidence = json!({
        "profile": ckb.profile, "mailbox": destination["hash"], "message_id": sent["message_id"],
        "record_hash": sent["message_hash"], "transaction": JsonTx::from(delivered.data()),
        "tx_hash": hex(delivered.hash().as_slice()), "search":true,
    });
    let delivered_inputs = stem_wallet_android::request("intercell_delivery", evidence.clone(), &[])?;
    assert_eq!(delivered_inputs["inputs"], json!([JsonPoint::from(OutPoint::new(origin.hash(), 0))]));
    add_inclusion(&mut evidence, &delivered);
    evidence["origins"] = json!([JsonTx::from(origin.data())]);
    assert_eq!(stem_wallet_android::request("intercell_delivery", evidence, &[])?["matches"], true);
    let consumed = successor(&delivered, 0);
    let duplicate = relay(std::slice::from_ref(&consumed), &deps)?;
    let error = ckb.execute_with(duplicate, vec![consumed], deps.clone()).expect_err("CKB replay must fail");
    assert!(format!("{error:#}").contains("error code 85"));

    let mut evidence = json!({
        "point": JsonPoint::from(published.cell.out_point), "transaction": JsonTx::from(published.transaction.data()),
    });
    add_inclusion(&mut evidence, &published.transaction);
    own_mailbox_draft["message_nonce"] = json!(44);
    own_mailbox_draft["stem_cells"] = json!([live(&store, &change)?]);
    let (newer_message, newer_transaction) = sign_stem(own_mailbox_draft, PHRASE)?;
    commit(&mut store, newer_transaction)?;
    assert_ne!(store.tip().state.system_root, checkpoint_header.state.system_root);
    let newer_id = hex_bytes(&newer_message["message_id"])?.try_into().expect("Message ID length");
    let (missing, proof) = store.prove_intercell_at(false, &newer_id, checkpoint_height)?;
    assert!(missing.is_none());
    assert!(stem::native_store::Store::verify_intercell(store.network(), &checkpoint_header, false, &newer_id, None, &proof));
    let mut mailbox = successor(&ckb_tx, 0);
    let mut origin = ckb_tx;
    let mut consumed_ids = vec![];
    for (index, (message, archived_height, archived_record, archived_proof)) in incoming.into_iter().enumerate() {
        let fee = ckb.funds(70 + index as u8);
        let mut draft = json!({
            "profile": ckb.profile, "sender_args": account["args"], "kind": "intercell_ckb_receive",
            "recipient": routes["mailboxes"][0]["type_hash"], "amount": "0", "fee": "0.001", "ckb_cells": [wire(&fee)],
            "intercell_material": {
                "mailbox_id": routes["mailboxes"][0]["id"], "mailbox": wire(&mailbox),
                "delivery": {"id": message["message_id"], "checkpoint": evidence, "consumed": consumed_ids},
            },
        });
        let id: [u8; 32] = hex_bytes(&message["message_id"])?.try_into().expect("Message ID length");
        let (record, proof) = store.prove_intercell_at(false, &id, checkpoint_height)?;
        assert!(stem::native_store::Store::verify_intercell(
            store.network(),
            &checkpoint_header,
            false,
            &id,
            record.as_deref(),
            &proof
        ));
        let reply = json!({"record": hex(&record.context("Missing message")?), "proof": hex(&proof.encode()?)});
        let observed = json!({"height": checkpoint_height, "value": hex(&serde_json::to_vec(&reply)?)});
        let reviewed = stem_wallet_android::with_test_transport(
            move |kind, packet| {
                assert_eq!(kind, 25);
                let query: Value = serde_json::from_slice(packet)?;
                assert_eq!(query["path"], "/stem/intercell/outbox");
                assert_eq!(query["data"], hex(&id));
                assert_eq!(query["height"], checkpoint_height);
                Ok(observed.clone())
            },
            || stem_wallet_android::request("prepare", draft.clone(), &[]),
        )?;
        assert_eq!(reviewed["message_id"], message["message_id"]);
        assert_eq!(reviewed["message_hash"], message["message_hash"]);
        assert_eq!(reviewed["source_checkpoint"], checkpoint_height);
        assert_eq!(reviewed["source_proof_height"], checkpoint_height);
        draft["intercell_material"]["delivery"]["input_type"] = reviewed["delivery_witness"].clone();
        if index == 0 {
            let index_path = tempfile::tempdir()?;
            let mut history = stem::native_store::HistoryIndex::open(directory.path(), index_path.path(), store.network().clone())?;
            let height = checkpoint_height;
            history.sync(height)?;
            let history = stem_ledger::history::HistoricalHeaderProof {
                header: history.header(archived_height)?,
                frontier: history.frontier_at(height)?.encode(),
                siblings: history.inclusion(archived_height, height)?,
            }
            .witness();
            let receiver = hex_bytes(&routes["mailboxes"][0]["type_hash"])?.try_into().expect("Mailbox hash length");
            let replay = Inbox::new(receiver).path(&id);
            let witness = [
                &(archived_record.len() as u32).to_le_bytes()[..],
                &(archived_proof.len() as u32).to_le_bytes(),
                &(history.len() as u32).to_le_bytes(),
                &archived_record,
                &archived_proof,
                &history,
                &replay,
            ]
            .concat();
            draft["intercell_material"]["delivery"]["input_type"] = json!(hex(&witness));
            let imported = stem_wallet_android::request("prepare", draft.clone(), &[])?;
            assert_eq!(imported["source_proof_height"], archived_height);
            assert_eq!(imported["source_checkpoint"], height);
            assert_eq!(imported["id"], reviewed["id"]);
        }
        let (signed, tx) = ckb.sign(draft.clone())?;
        assert_eq!(signed["id"], reviewed["id"]);
        ckb.execute_with(tx.clone(), vec![mailbox.clone(), fee], deps.clone())?;
        assert_eq!(tx.output(0).unwrap().capacity(), mailbox.cell_output.capacity());
        let mut receipt = json!({
            "profile": ckb.profile, "mailbox": routes["mailboxes"][0]["type_hash"], "message_id": signed["message_id"],
            "record_hash": signed["message_hash"], "transaction": JsonTx::from(tx.data()), "tx_hash": signed["id"],
            "origins": [JsonTx::from(origin.data())],
        });
        add_inclusion(&mut receipt, &tx);
        assert_eq!(stem_wallet_android::request("intercell_delivery", receipt, &[])?["matches"], true);
        let recovered = stem_wallet_android::request(
            "intercell_consumed_message",
            json!({
                "profile": ckb.profile, "type": routes["mailboxes"][0]["type"], "hash": signed["id"],
                "transaction": JsonTx::from(tx.data()), "input_index": 0, "output_index": 0,
            }),
            &[],
        )?;
        assert_eq!(recovered["id"], message["message_id"]);
        consumed_ids.push(recovered["id"].clone());
        mailbox = successor(&tx, 0);
        origin = tx;

        draft["intercell_material"]["mailbox"] = wire(&mailbox);
        let error = stem_wallet_android::request("prepare", draft, &[]).expect_err("Wallet must reject a replay");
        assert!(format!("{error:#}").contains("already delivered"));
    }
    Ok(())
}
