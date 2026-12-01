use std::collections::{BTreeMap, BTreeSet};

use anyhow::{Context, Result, ensure};
use ckb_hash::{blake2b_256, new_blake2b};
use ckb_jsonrpc_types::{OutPoint as JsonPoint, Script as JsonScript};
use ckb_types::{
    bytes::Bytes,
    core::DepType,
    packed::{Byte32, OutPoint, OutPointVec, Script},
    prelude::*,
};
use serde::Deserialize;
use serde_json::{Value, json};
use stem_ledger::{
    CapacityPolicy, Cell, GroupWitness, LiveCell, ResolvedTransaction, ScriptGroupKind, Transaction, block::Header, time::BlockContext,
};

use super::{Profile, hex, unhex};
use crate::{
    account::{self, WalletKey},
    proofs,
};

mod ckb;
mod merge;

const PROTOCOL: &str = "stem-wallet-contract/1";
const MAX_REFERENCES: usize = 48;
const MAX_OUTPUTS: usize = 48;
const MAX_WIRE_BYTES: usize = 240 * 1024;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct HeaderLocator {
    hash: String,
    height: u64,
}

fn add_dependencies(tx: &Transaction, records: &BTreeMap<OutPoint, LiveCell>, points: &mut BTreeSet<OutPoint>) -> Result<()> {
    for dep in tx.cell_deps() {
        if DepType::try_from(dep.dep_type())? != DepType::DepGroup {
            continue;
        }
        let group = records.get(&dep.out_point()).context("Dep Group is unavailable")?;
        let members = OutPointVec::from_slice(&group.cell.data())?;
        ensure!(!members.is_empty() && members.len() <= MAX_REFERENCES, "Unsupported Dep Group size");
        points.extend(members);
        ensure!(points.len() <= MAX_REFERENCES, "The transaction references too many Cells");
    }
    Ok(())
}

fn script_view(script: &Script) -> Value {
    json!({"hash": hex(script.calc_script_hash().as_slice()), "script": JsonScript::from(script.clone())})
}

fn data_view(data: &[u8]) -> Value {
    json!({"hash": hex(&blake2b_256(data)), "size": data.len(), "preview": hex(&data[..data.len().min(64)])})
}

fn cell_view(profile: &Profile, cell: &Cell, owner: &Script) -> Result<Value> {
    let lock = cell.lock();
    let spendable =
        lock.code_hash() == profile.stem.lock_code && lock.hash_type() == owner.hash_type() && lock.args().raw_data().len() == 20;
    let address = if spendable {
        Some(account::stem_address(&profile.stem.network, lock.args().raw_data().as_ref().try_into()?)?)
    } else {
        None
    };
    Ok(json!({"capacity": cell.capacity().to_string(), "wallet": lock == *owner, "address": address,
        "lock": script_view(&lock), "types": cell.type_scripts().map(|ty| script_view(&ty)).collect::<Vec<_>>(),
        "data": data_view(&cell.data())}))
}

fn wallet_capacity(cells: impl Iterator<Item = Cell>, owner: &Script) -> Result<u64> {
    cells
        .filter(|cell| cell.lock() == *owner)
        .try_fold(0u64, |total, cell| total.checked_add(cell.capacity()).context("Wallet capacity overflow"))
}

fn review_commitment(wire: &[u8], digest: &[u8]) -> String {
    let mut hash = new_blake2b();
    hash.update(b"Stem Wallet contract review v1\0");
    hash.update(wire);
    hash.update(digest);
    let mut value = [0; 32];
    hash.finalize(&mut value);
    hex(&value)
}

pub(crate) fn review(body: &Value, key: Option<&WalletKey>) -> Result<Value> {
    resolve(body, key.map_or(ContractAction::Review, ContractAction::Sign))
}

pub(crate) fn merge(body: &Value) -> Result<Value> {
    resolve(body, ContractAction::Merge)
}

pub(crate) fn check_backup(body: &Value) -> Result<Value> {
    let request = &body["request"];
    let genesis = request["genesis"].as_str().context("Missing saved contract genesis")?;
    let result = body.get("result").filter(|value| !value.is_null());
    match request["chain"].as_str() {
        Some("ckb") => {
            let before = ckb::transaction(&request["transaction"])?;
            if let Some(result) = result {
                let packet = merge::Packet::read(result, "ckb", genesis, &hex(before.hash().as_slice()))?;
                let after = ckb::transaction(&packet.transaction)?;
                ensure!(
                    before.data().raw().as_slice() == after.data().raw().as_slice(),
                    "Saved signature belongs to a different transaction"
                );
            }
        }
        Some("stem") => {
            let before = ordinary_stem_transaction(&request["transaction"])?;
            if let Some(result) = result {
                let id = if let Some(profile) = body.get("profile") {
                    hex(before.id(&Profile::read(profile)?.stem.network).as_slice())
                } else {
                    let id = result["txId"].as_str().context("Missing saved contract transaction ID")?;
                    let raw = unhex(id)?;
                    ensure!(raw.len() == 32 && hex(&raw) == id, "Invalid saved contract transaction ID");
                    id.to_owned()
                };
                let packet = merge::Packet::read(result, "stem", genesis, &id)?;
                let after = ordinary_stem_transaction(&packet.transaction)?;
                ensure!(
                    before.with_witnesses(vec![])?.as_slice() == after.with_witnesses(vec![])?.as_slice(),
                    "Saved signature belongs to a different transaction"
                );
            }
        }
        _ => anyhow::bail!("Invalid saved contract network"),
    }
    Ok(Value::Bool(true))
}

#[derive(Clone, Copy)]
enum ContractAction<'a> {
    Review,
    Sign(&'a WalletKey),
    Merge,
}

fn resolve(body: &Value, action: ContractAction<'_>) -> Result<Value> {
    if body["request"]["chain"].as_str() == Some("ckb") {
        return ckb::review(body, action);
    }
    review_stem(body, action)
}

pub(crate) use ckb::{cellbase_mature as ckb_cellbase_mature, group_points as ckb_group_points, references as ckb_references};

fn ordinary_stem_transaction(value: &Value) -> Result<Transaction> {
    let wire = value.as_str().context("Missing STEM transaction")?;
    let raw = unhex(wire)?;
    ensure!(raw.len() <= MAX_WIRE_BYTES && hex(&raw) == wire, "Use canonical STEM transaction bytes within the wallet size limit");
    let tx = Transaction::from_bytes(raw.into())?;
    ensure!(
        tx.operation().is_none()
            && tx.l1_reference_certificate().is_none()
            && !tx.has_lineage_command()
            && tx.keeper_schedule().is_none()
            && tx.keeper_action().is_none(),
        "Use an ordinary STEM Cell transaction for this request"
    );
    ensure!(
        tx.inputs().len() > 0 && tx.outputs().len() > 0 && tx.outputs().len() <= MAX_OUTPUTS,
        "Unsupported contract transaction input or output count"
    );
    Ok(tx)
}

fn review_stem(body: &Value, action: ContractAction<'_>) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let request = &body["request"];
    let genesis = hex(profile.stem.genesis.as_slice());
    ensure!(
        request["chain"].as_str() == Some("stem") && request["genesis"].as_str() == Some(genesis.as_str()),
        "Contract transaction uses a different network"
    );
    let tx = ordinary_stem_transaction(&request["transaction"])?;
    let input_points: Vec<_> = tx.inputs().map(|input| input.previous_output).collect();
    let mut points: BTreeSet<_> = input_points.iter().cloned().chain(tx.cell_deps().map(|dep| dep.out_point())).collect();
    ensure!(points.len() <= MAX_REFERENCES, "The transaction references too many Cells");
    let (mut tip, mut records) = proofs::contract_cells(body, &profile, &points)?;
    let declared = points.len();
    add_dependencies(&tx, &records, &mut points)?;
    if points.len() != declared {
        (tip, records) = proofs::contract_cells(body, &profile, &points)?;
        add_dependencies(&tx, &records, &mut points)?;
    }
    let height = tip.header().context.height;
    let mut headers = BTreeMap::<Byte32, Header>::new();
    let locators = request.get("headers").map(Vec::<HeaderLocator>::deserialize).transpose()?.unwrap_or_default();
    ensure!(tx.header_deps().len() == locators.len() && locators.len() <= 8, "Provide an exact height for each Header Dep");
    for (hash, reference) in tx.header_deps().zip(locators) {
        ensure!(
            reference.height > 0 && reference.height <= height && reference.hash == hex(hash.as_slice()),
            "Header Dep locator differs from the transaction"
        );
        let horizon = profile.stem.header_dep_age.context("Import a network profile with the STEM Header Dep horizon")?;
        ensure!(
            height - reference.height < horizon,
            "A Header Dep is outside the network’s signing horizon. Ask the site for a new request."
        );
        let header = proofs::certified(body, &profile, reference.height)?;
        ensure!(header.header().id(&profile.stem.network) == hash, "Header Dep differs from its certified proof");
        headers.insert(hash, header.header().clone());
    }
    let capacity = CapacityPolicy {
        bond_per_byte: body["bond_per_byte"].as_u64().context("Missing STEM Storage Bond price")?,
        state_overhead: body["state_overhead"].as_u64().context("Missing STEM Storage Bond overhead")?,
    };
    let context =
        BlockContext::after(&profile.stem.network, tip.header(), tip.header().context.timestamp_ms, Byte32::default(), capacity)?;
    let resolved = ResolvedTransaction::resolve(
        tx,
        &context,
        |point| records.get(point).cloned().context("Missing certified transaction Cell"),
        |hash| headers.get(hash).cloned().context("Missing certified Header Dep"),
    )?;
    let tx = resolved.transaction();
    // Resolve executable programs for every group before signing or verifying incoming signatures.
    for group in resolved.groups() {
        resolved.program_index(&group.script)?;
    }
    if matches!(action, ContractAction::Merge) {
        return merge::stem(body, &profile, &resolved, &genesis);
    }
    let args: [u8; 20] =
        unhex(body["sender_args"].as_str().context("Missing signing account")?)?.try_into().ok().context("Invalid signing account")?;
    let owner = account::stem_lock(&profile.stem.lock_code, args);
    let group = resolved
        .groups()
        .iter()
        .position(|group| group.kind == ScriptGroupKind::Lock && group.script == owner)
        .context("The transaction has no Lock group for this account")?;
    let index = u16::try_from(group)?;
    let previous = tx.witness(index);
    ensure!(
        previous
            .as_ref()
            .is_none_or(|witness| witness.proof_data.is_empty() && (witness.seal.is_empty() || witness.seal.as_ref() == [0u8; 65])),
        "The wallet Lock group must use an unsigned standard witness"
    );
    let digest = resolved.lock_digest(&resolved.groups()[group]);
    let commitment = review_commitment(tx.as_slice(), digest.as_slice());
    let tx_id = hex(tx.id(&profile.stem.network).as_slice());
    if let ContractAction::Sign(key) = action {
        ensure!(account::arguments(key) == args, "The selected signing account changed");
        ensure!(
            body["review_height"].as_u64().is_some_and(|reviewed| height >= reviewed)
                && body["review_commitment"].as_str() == Some(commitment.as_str()),
            "Contract signing material changed. Review again."
        );
        let mut witnesses: Vec<_> = tx.witnesses().filter(|witness| witness.group_index != index).collect();
        let seal = account::sign(key, digest.unpack());
        witnesses.push(GroupWitness { group_index: index, proof_data: Bytes::new(), seal: Bytes::copy_from_slice(&seal) });
        witnesses.sort_by_key(|witness| witness.group_index);
        let signed = tx.with_witnesses(witnesses)?;
        return Ok(json!({"protocol": PROTOCOL, "chain": "stem", "genesis": genesis, "txId": tx_id,
            "transaction": hex(signed.as_slice()), "signedGroup": index, "broadcast": false}));
    }

    let spent = wallet_capacity(resolved.inputs().iter().map(|record| record.cell.clone()), &owner)?;
    let received = wallet_capacity(resolved.outputs().iter().cloned(), &owner)?;
    let inputs = input_points
        .iter()
        .cloned()
        .zip(resolved.inputs())
        .map(|(point, record)| {
            let mut row = cell_view(&profile, &record.cell, &owner)?;
            row["out_point"] = json!(JsonPoint::from(point));
            Ok(row)
        })
        .collect::<Result<Vec<_>>>()?;
    let outputs = resolved.outputs().iter().map(|cell| cell_view(&profile, cell, &owner)).collect::<Result<Vec<_>>>()?;
    let groups: Vec<_> = resolved
        .groups()
        .iter()
        .enumerate()
        .map(|(number, item)| {
            let witness = tx.witness(number as u16);
            json!({"kind": if item.kind == ScriptGroupKind::Lock { "Lock" } else { "Type" }, "index": number,
            "inputs": item.inputs, "outputs": item.outputs, "script": script_view(&item.script),
            "message": resolved.group_message(number as u16).map(|bytes| data_view(bytes)),
            "proof": witness.as_ref().filter(|w| !w.proof_data.is_empty()).map(|w| data_view(&w.proof_data)),
            "seal": witness.as_ref().filter(|w| !w.seal.is_empty()).map(|w| data_view(&w.seal))})
        })
        .collect();
    let dependencies: Vec<_> = records
        .iter()
        .filter(|(point, _)| !input_points.contains(point))
        .map(|(point, record)| {
            json!({
                "out_point": JsonPoint::from(point.clone()),
                "data_hash": hex(record.cell.data_hash().as_slice()),
            })
        })
        .collect();
    Ok(
        json!({"protocol": PROTOCOL, "chain": "stem", "tx_id": tx_id, "height": height, "commitment": commitment, "wallet_group": index,
        "expires_height": tx.valid_before_height(), "wallet_inputs": spent.to_string(), "wallet_outputs": received.to_string(),
        "fee": resolved.fee().to_string(), "inputs": inputs, "outputs": outputs, "groups": groups,
        "dependencies": dependencies, "headers": headers.iter().map(|(hash, header)| json!({
            "hash": hex(hash.as_slice()), "height": header.context.height,
        })).collect::<Vec<_>>() }),
    )
}
