use std::collections::{BTreeMap, BTreeSet};

use anyhow::{Context, Result, ensure};
use ckb_hash::new_blake2b;
use ckb_jsonrpc_types::{HeaderView as JsonHeader, OutPoint as JsonPoint, Transaction as JsonTx, Uint64};
use ckb_types::{
    bytes::Bytes,
    core::{Capacity, DepType, EpochNumberWithFraction as Epoch, HeaderView, ScriptHashType, TransactionView},
    packed::{self, Byte32, CellOutput, OutPoint, OutPointVec, Script, WitnessArgs},
    prelude::*,
};
use serde::Deserialize;
use serde_json::{Value, json};

use super::{
    ContractAction, MAX_OUTPUTS, MAX_REFERENCES, MAX_WIRE_BYTES, PROTOCOL, Profile, data_view, hex,
    merge::{Packet, has_seal, standard_owner, verify_seal},
    review_commitment, script_view, unhex,
};
use crate::account;

mod dao;

const SINCE_VALUE: u64 = 0x00ff_ffff_ffff_ffff;
const SINCE_RELATIVE: u64 = 0x8000_0000_0000_0000;
const SINCE_METRIC: u64 = 0x6000_0000_0000_0000;
const SINCE_EPOCH: u64 = 0x2000_0000_0000_0000;
const SINCE_TIME: u64 = 0x4000_0000_0000_0000;

pub(super) fn transaction(body: &Value) -> Result<TransactionView> {
    let json = JsonTx::deserialize(body).context("Use the Nervos L1 JSON transaction format")?;
    let packed = packed::Transaction::from(json);
    ensure!(serde_json::to_value(JsonTx::from(packed.clone()))? == *body, "Use canonical Nervos L1 transaction JSON");
    let tx = packed.into_view();
    ensure!(
        tx.version() == 0
            && !tx.is_cellbase()
            && (1..=MAX_REFERENCES).contains(&tx.inputs().len())
            && (1..=MAX_OUTPUTS).contains(&tx.outputs().len())
            && tx.outputs().len() == tx.outputs_data().len()
            && tx.cell_deps().len() <= MAX_REFERENCES
            && tx.header_deps().len() <= 8
            && tx.data().serialized_size_in_block() <= MAX_WIRE_BYTES,
        "Unsupported Nervos L1 transaction structure or size"
    );
    let mut inputs = BTreeSet::new();
    for input in tx.inputs() {
        ensure!(!input.previous_output().is_null() && inputs.insert(input.previous_output()), "Duplicate or invalid input OutPoint");
        let since = u64::from(input.since());
        ensure!(since & 0x1f00_0000_0000_0000 == 0 && since & SINCE_METRIC != SINCE_METRIC, "Invalid input Since");
    }
    let mut deps = BTreeSet::new();
    for dep in tx.cell_deps() {
        DepType::try_from(dep.dep_type())?;
        let point = dep.out_point();
        ensure!(!point.is_null() && !inputs.contains(&point) && deps.insert(point), "Duplicate, invalid or consumed Cell Dep");
    }
    let mut headers = BTreeSet::new();
    ensure!(tx.header_deps().into_iter().all(|hash| headers.insert(hash)), "Duplicate Header Dep");
    Ok(tx)
}

pub(crate) fn references(body: &Value) -> Result<Value> {
    let tx = transaction(body)?;
    Ok(json!({
        "inputs": tx.inputs().into_iter().map(|input| json!({
            "point": JsonPoint::from(input.previous_output()),
            "timestamp": u64::from(input.since()) & SINCE_METRIC == SINCE_TIME,
            "relative_timestamp": u64::from(input.since()) & (SINCE_RELATIVE | SINCE_METRIC) == (SINCE_RELATIVE | SINCE_TIME),
        })).collect::<Vec<_>>(),
        "deps": tx.cell_deps().into_iter().map(ckb_jsonrpc_types::CellDep::from).collect::<Vec<_>>(),
        "headers": tx.header_deps().into_iter().map(|hash| hex(hash.as_slice())).collect::<Vec<_>>(),
    }))
}

fn members(data: &[u8]) -> Result<OutPointVec> {
    let members = OutPointVec::from_slice(data).context("Invalid Nervos L1 Dep Group")?;
    ensure!(!members.is_empty() && members.len() <= MAX_REFERENCES, "Unsupported Dep Group size");
    Ok(members)
}

pub(crate) fn group_points(body: &Value) -> Result<Value> {
    let bytes = unhex(body["content"].as_str().context("Missing Dep Group data")?)?;
    Ok(json!({"points": members(&bytes)?.into_iter().map(JsonPoint::from).collect::<Vec<_>>()}))
}

fn header(value: &Value) -> Result<HeaderView> {
    let declared = JsonHeader::deserialize(value).context("Missing Nervos L1 Header")?;
    let expected: Byte32 = declared.hash.pack();
    let actual = packed::Header::from(declared.inner).into_view();
    ensure!(actual.hash() == expected, "Nervos L1 Header hash differs");
    Ok(actual)
}

fn uint(value: &Value) -> Result<u64> {
    Ok(Uint64::deserialize(value)?.value())
}

struct Origin {
    tx: TransactionView,
    header: HeaderView,
    parent_median: Option<u64>,
}

struct ResolvedCell {
    output: CellOutput,
    data: Bytes,
}

fn resolve_cells(body: &Value) -> Result<(BTreeMap<OutPoint, ResolvedCell>, BTreeMap<Byte32, Origin>)> {
    let origins = body["origins"].as_array().context("Missing Nervos L1 transaction origins")?;
    let mut by_hash = BTreeMap::new();
    for row in origins {
        let tx = packed::Transaction::from(JsonTx::deserialize(&row["transaction"])?).into_view();
        let declared = row["hash"].as_str().context("Missing origin transaction hash")?;
        ensure!(hex(tx.hash().as_slice()) == declared, "Origin transaction hash differs from the OutPoint");
        let header = header(&row["header"])?;
        let parent_median = row.get("parent_median").map(uint).transpose()?;
        ensure!(by_hash.insert(tx.hash(), Origin { tx, header, parent_median }).is_none(), "Duplicate transaction origin");
    }
    let rows = body["cells"].as_array().context("Missing live Nervos L1 Cells")?;
    ensure!(rows.len() <= MAX_REFERENCES + 3, "Too many resolved Nervos L1 Cells");
    let mut cells = BTreeMap::new();
    for row in rows {
        let point: OutPoint = JsonPoint::deserialize(&row["point"])?.into();
        let origin = by_hash.get(&point.tx_hash()).context("Missing Cell transaction origin")?;
        let index = u32::from(point.index()) as usize;
        let output = origin.tx.output(index).context("Missing Cell in its transaction origin")?;
        let data = origin.tx.outputs_data().get(index).context("Missing data in its transaction origin")?.raw_data();
        let live: CellOutput = ckb_jsonrpc_types::CellOutput::deserialize(&row["live"]["output"])?.into();
        let live_data = row["live"]["data"]["content"].as_str().context("Missing live Cell data")?;
        ensure!(output == live && data.as_ref() == unhex(live_data)?, "Live Cell differs from its transaction origin");
        ensure!(cells.insert(point, ResolvedCell { output, data }).is_none(), "Duplicate live Cell");
    }
    Ok((cells, by_hash))
}

fn next_epoch(tip: &HeaderView) -> Result<Epoch> {
    let epoch = tip.epoch();
    if epoch.index() + 1 < epoch.length() {
        Ok(Epoch::new(epoch.number(), epoch.index() + 1, epoch.length()))
    } else {
        ensure!(epoch.number() < 0xff_ffff, "Nervos L1 epoch overflow");
        Ok(Epoch::new(epoch.number() + 1, 0, 1))
    }
}

fn mature(epoch: Epoch, origin: Epoch, maturity: Epoch) -> bool {
    epoch.to_rational() >= origin.to_rational() + maturity.normalize().to_rational()
}

pub(crate) fn cellbase_mature(body: &Value) -> Result<Value> {
    let tip = header(&body["tip"])?;
    let origin = header(&body["origin"])?;
    ensure!(origin.number() <= tip.number(), "Nervos L1 Cell origin is ahead of the funding checkpoint");
    let maturity = Epoch::from_full_value_unchecked(uint(&body["maturity"])?);
    ensure!(maturity.is_well_formed_increment(), "Invalid Nervos L1 cellbase maturity");
    Ok(Value::Bool(mature(next_epoch(&tip)?, origin.epoch(), maturity)))
}

fn since_view(
    since: u64,
    origin: &Origin,
    tip: &HeaderView,
    epoch: Epoch,
    timestamp: Option<u64>,
    block_time_start: bool,
) -> Result<Value> {
    if since == 0 {
        return Ok(Value::Null);
    }
    let value = since & SINCE_VALUE;
    let relative = since & SINCE_RELATIVE != 0;
    let (unit, ready) = match since & SINCE_METRIC {
        SINCE_EPOCH => {
            let lock = Epoch::from_full_value_unchecked(value);
            ensure!(lock.is_well_formed_increment(), "Invalid input Since epoch");
            let ready = if relative { mature(epoch, origin.header.epoch(), lock) } else { epoch >= lock.normalize() };
            ("Epoch", ready)
        }
        SINCE_TIME => {
            let now = timestamp.context("Missing Nervos L1 median time")?;
            let amount = value.checked_mul(1000).context("Invalid input Since timestamp")?;
            let start = if !relative {
                0
            } else if block_time_start {
                origin.header.timestamp()
            } else {
                origin.parent_median.context("Missing origin median time")?
            };
            ("Timestamp", start.checked_add(amount).is_some_and(|target| now >= target))
        }
        _ => {
            let start = if relative { origin.header.number() } else { 0 };
            ("Block height", start.checked_add(value).is_some_and(|target| tip.number().saturating_add(1) >= target))
        }
    };
    ensure!(ready, "A Nervos L1 input time lock has not matured");
    Ok(json!({"name": format!("{} {}", if relative { "Relative" } else { "Absolute" }, unit.to_lowercase()),
        "raw": format!("0x{since:x}")}))
}

#[derive(Default)]
struct Group {
    inputs: Vec<usize>,
    outputs: Vec<usize>,
}

fn validate_program(tx: &TransactionView, script: &Script, deps: &[&ResolvedCell], is_type: bool, group: &Group) -> Result<()> {
    let kind = ScriptHashType::try_from(script.hash_type())?;
    let code = script.code_hash();
    if is_type && kind == ScriptHashType::Type && code.as_slice()[..25] == [0; 25] && &code.as_slice()[25..] == b"TYPE_ID" {
        let args = script.args().raw_data();
        ensure!(args.len() == 32 && group.inputs.len() <= 1 && group.outputs.len() <= 1, "Invalid built-in Type ID group");
        if group.inputs.is_empty() {
            let first = tx.inputs().get(0).context("Missing Type ID seed input")?;
            let index = group.outputs.first().context("Missing Type ID output")?;
            let mut hash = new_blake2b();
            hash.update(first.as_slice());
            hash.update(&(*index as u64).to_le_bytes());
            let mut expected = [0; 32];
            hash.finalize(&mut expected);
            ensure!(args.as_ref() == expected, "Type ID does not match its seed input and output index");
        }
        return Ok(());
    }
    let hashes: BTreeSet<_> = deps
        .iter()
        .filter(|dep| !dep.data.is_empty())
        .filter_map(|dep| {
            let data_hash = CellOutput::calc_data_hash(&dep.data);
            let matches = if kind == ScriptHashType::Type {
                dep.output.type_().to_opt().is_some_and(|ty| ty.calc_script_hash() == code)
            } else {
                data_hash == code
            };
            matches.then_some(data_hash)
        })
        .collect();
    ensure!(hashes.len() == 1, "Missing or ambiguous Nervos L1 script dependency");
    Ok(())
}

fn prepare_witnesses(
    tx: &TransactionView,
    group: &Group,
    groups: &BTreeMap<(bool, Script), Group>,
) -> Result<(Vec<packed::Bytes>, WitnessArgs)> {
    let first = group.inputs[0];
    let mut witnesses: Vec<_> = tx.witnesses().into_iter().collect();
    if first >= witnesses.len() {
        let contributed = groups.iter().any(|((is_type, _), other)| {
            !*is_type
                && other.inputs.first().is_some_and(|first_other| {
                    *first_other < witnesses.len()
                        && !witnesses[*first_other].raw_data().is_empty()
                        && other.inputs.iter().any(|index| (*index >= witnesses.len()) && *index < first)
                })
        });
        ensure!(!contributed, "The transaction needs explicit witness slots to preserve its other signatures");
        witnesses.resize_with(first + 1, Default::default);
    }
    let raw = witnesses[first].raw_data();
    let args = if raw.is_empty() { WitnessArgs::default() } else { WitnessArgs::from_slice(&raw)? };
    ensure!(
        args.lock().to_opt().is_none_or(|lock| lock.raw_data().is_empty() || lock.raw_data().as_ref() == [0u8; 65]),
        "The wallet Lock witness already contains a nonstandard or completed signature"
    );
    Ok((witnesses, args))
}

fn lock_digest(tx: &TransactionView, group: &Group, witnesses: &[packed::Bytes], args: &WitnessArgs) -> [u8; 32] {
    let blank = args.clone().as_builder().lock(Some(Bytes::from_static(&[0; 65])).pack()).build();
    let mut hash = new_blake2b();
    hash.update(tx.hash().as_slice());
    hash.update(&(blank.as_slice().len() as u64).to_le_bytes());
    hash.update(blank.as_slice());
    for witness in
        group.inputs.iter().skip(1).filter_map(|index| witnesses.get(*index)).chain(witnesses.iter().skip(tx.inputs().len()))
    {
        let data = witness.raw_data();
        hash.update(&(data.len() as u64).to_le_bytes());
        hash.update(&data);
    }
    let mut digest = [0; 32];
    hash.finalize(&mut digest);
    digest
}

fn witness_args(raw: &packed::Bytes) -> Result<WitnessArgs> {
    let data = raw.raw_data();
    if data.is_empty() { Ok(WitnessArgs::default()) } else { Ok(WitnessArgs::from_slice(&data)?) }
}

fn merge(
    body: &Value,
    profile: &Profile,
    tx: &TransactionView,
    groups: &BTreeMap<(bool, Script), Group>,
    genesis: &str,
    dao: &dao::Review,
) -> Result<Value> {
    let tx_id = hex(tx.hash().as_slice());
    let base = Packet::saved(body, "ckb", genesis, &tx_id)?;
    let incoming = Packet::read(&body["imported"], "ckb", genesis, &tx_id)?;
    let other = transaction(&incoming.transaction)?;
    ensure!(
        tx.data().raw().as_slice() == other.data().raw().as_slice(),
        "The signature file changes the transaction inputs, outputs or dependencies"
    );

    let standards: BTreeMap<_, _> = groups
        .iter()
        .enumerate()
        .filter_map(|(index, ((is_type, script), group))| {
            if *is_type {
                return None;
            }
            standard_owner(script, account::ckb_lock).map(|owner| (group.inputs[0], (index, owner, group, script)))
        })
        .collect();
    let empty = packed::Bytes::default();
    let first: Vec<_> = tx.witnesses().into_iter().collect();
    let second: Vec<_> = other.witnesses().into_iter().collect();
    let mut witnesses = first.clone();
    let mut existing = BTreeSet::new();
    let mut contributed = BTreeSet::new();
    let mut addresses = BTreeMap::new();
    let mut checks = Vec::new();
    let input_count = tx.inputs().len();
    for position in 0..first.len().max(second.len()).max(input_count) {
        let left = first.get(position);
        let right = second.get(position);
        let Some((index, owner, group, script)) = standards.get(&position) else {
            let same = if position < input_count { left.unwrap_or(&empty) == right.unwrap_or(&empty) } else { left == right };
            ensure!(same, "The signature file changes a witness outside the standard Lock signatures");
            continue;
        };
        addresses.insert(*index, account::ckb_address(&profile.ckb.hrp, script)?);
        let a = witness_args(left.unwrap_or(&empty))?;
        let b = witness_args(right.unwrap_or(&empty))?;
        ensure!(
            a.input_type() == b.input_type() && a.output_type() == b.output_type(),
            "The signature file changes witness Type data"
        );
        let a_seal = a.lock().to_opt().map(|bytes| bytes.raw_data()).unwrap_or_default();
        let b_seal = b.lock().to_opt().map(|bytes| bytes.raw_data()).unwrap_or_default();
        let a_signed = has_seal(&a_seal);
        let b_signed = has_seal(&b_seal);
        if a_signed {
            existing.insert(*index);
        }
        if b_signed {
            contributed.insert(*index);
        }
        ensure!(!a_signed || !b_signed || a_seal == b_seal, "The signature file has a conflicting Lock signature");
        if a_signed {
            checks.push((*group, *owner, a, a_seal));
        } else if b_signed {
            if witnesses.len() <= position {
                witnesses.resize_with(position + 1, Default::default);
            }
            witnesses[position] = b.as_bytes().pack();
            checks.push((*group, *owner, b, b_seal));
        }
    }
    for (group, owner, args, seal) in checks {
        ensure!(
            !dao.compensation.contains_key(&group.inputs[0]) || args.as_slice().len() <= dao::WITNESS_LIMIT,
            "Nervos DAO claim witness exceeds the script limit"
        );
        verify_seal(lock_digest(tx, group, &witnesses, &args), &seal, owner)?;
    }
    let combined = tx.as_advanced_builder().set_witnesses(witnesses).build();
    ensure!(combined.data().serialized_size_in_block() <= MAX_WIRE_BYTES, "The merged transaction exceeds the wallet size limit");
    incoming.merged(base.as_ref(), json!(JsonTx::from(combined.data())), &existing, &contributed, &addresses)
}

fn cell_view(profile: &Profile, output: &CellOutput, data: &[u8], owner: &Script) -> Result<Value> {
    let lock = output.lock();
    Ok(json!({"capacity": u64::from(output.capacity()).to_string(), "wallet": lock == *owner,
        "address": account::ckb_address(&profile.ckb.hrp, &lock).ok(), "lock": script_view(&lock),
        "types": output.type_().to_opt().into_iter().map(|ty| script_view(&ty)).collect::<Vec<_>>(), "data": data_view(data)}))
}

pub(super) fn review(body: &Value, action: ContractAction<'_>) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let request = &body["request"];
    let genesis = hex(profile.ckb.genesis.as_bytes());
    ensure!(request["genesis"].as_str() == Some(&genesis), "Contract transaction uses a different network");
    let tx = transaction(&request["transaction"])?;
    let tip = header(&body["tip"])?;
    let epoch = next_epoch(&tip)?;
    let consensus = &body["consensus"];
    ensure!(consensus["genesis_hash"].as_str() == Some(&genesis), "Nervos L1 consensus belongs to a different network");
    let maturity = Epoch::from_full_value_unchecked(uint(&consensus["cellbase_maturity"])?);
    ensure!(maturity.is_well_formed_increment(), "Invalid Nervos L1 cellbase maturity");
    let activated = |rfc: &str| {
        consensus["hardfork_features"].as_array().into_iter().flatten().any(|feature| {
            feature["rfc"].as_str() == Some(rfc) && uint(&feature["epoch_number"]).is_ok_and(|start| start <= epoch.number())
        })
    };
    let timestamp = body.get("median_time").map(uint).transpose()?;
    let dao_code = Byte32::from_slice(&unhex(consensus["dao_type_hash"].as_str().context("Missing Nervos DAO Type hash")?)?)?;
    let available = body["headers"].as_array().context("Missing Nervos L1 Header Deps")?;
    ensure!(available.len() == tx.header_deps().len(), "Nervos L1 Header Dep count differs");
    let headers = tx
        .header_deps()
        .into_iter()
        .zip(available)
        .map(|(expected, raw)| {
            let dep = header(raw)?;
            ensure!(dep.hash() == expected && dep.number() <= tip.number(), "Nervos L1 Header Dep differs from the reviewed chain");
            ensure!(activated("0036") || mature(epoch, dep.epoch(), maturity), "A Nervos L1 Header Dep is immature");
            Ok(dep)
        })
        .collect::<Result<Vec<_>>>()?;
    let (cells, origins) = resolve_cells(body)?;
    let cell_for = |point: &OutPoint| cells.get(point).context("A transaction Cell is spent or unavailable");
    let mut groups = BTreeMap::<(bool, Script), Group>::new();
    let args: [u8; 20] =
        unhex(body["sender_args"].as_str().context("Missing signing account")?)?.try_into().ok().context("Invalid signing account")?;
    let owner = account::ckb_lock(args);
    let dao = dao::review(&tx, &dao_code, &cells, &origins, &headers, &owner, &profile.ckb.hrp)?;
    let mut inputs = Vec::new();
    let mut outputs = Vec::new();
    let (mut incoming, mut outgoing, mut wallet_inputs, mut wallet_outputs) = (0u64, 0u64, 0u64, 0u64);
    let mut consumed = BTreeSet::new();
    for (index, input) in tx.inputs().into_iter().enumerate() {
        let point = input.previous_output();
        consumed.insert(point.clone());
        let cell = cell_for(&point)?;
        let origin = origins.get(&point.tx_hash()).context("Missing input origin")?;
        ensure!(origin.header.number() <= tip.number(), "An input origin is ahead of the reviewed tip");
        if origin.header.number() > 0 && origin.tx.is_cellbase() {
            ensure!(mature(epoch, origin.header.epoch(), maturity), "A Nervos L1 cellbase input is immature");
        }
        let lock = cell.output.lock();
        if let Some(ty) = cell.output.type_().to_opt() {
            groups.entry((true, ty)).or_default().inputs.push(index);
        }
        groups.entry((false, lock.clone())).or_default().inputs.push(index);
        let value = u64::from(cell.output.capacity());
        let compensation = dao.compensation.get(&index).copied().unwrap_or(0);
        incoming = incoming.checked_add(value).and_then(|total| total.checked_add(compensation)).context("Input capacity overflow")?;
        if lock == owner {
            wallet_inputs = wallet_inputs.checked_add(value).context("Wallet input capacity overflow")?;
        }
        let mut row = cell_view(&profile, &cell.output, &cell.data, &owner)?;
        row["out_point"] = json!(JsonPoint::from(point));
        row["since"] = since_view(input.since().into(), origin, &tip, epoch, timestamp, activated("0028"))?;
        inputs.push(row);
    }
    for (index, (output, data)) in tx.outputs_with_data_iter().enumerate() {
        let value = u64::from(output.capacity());
        ensure!(
            value >= output.occupied_capacity(Capacity::bytes(data.len())?)?.as_u64(),
            "Insufficient occupied capacity on a Nervos L1 output"
        );
        outgoing = outgoing.checked_add(value).context("Output capacity overflow")?;
        if output.lock() == owner {
            wallet_outputs = wallet_outputs.checked_add(value).context("Wallet output capacity overflow")?;
        }
        if let Some(ty) = output.type_().to_opt() {
            groups.entry((true, ty)).or_default().outputs.push(index);
        }
        outputs.push(cell_view(&profile, &output, &data, &owner)?);
    }
    let fee = incoming.checked_sub(outgoing).context("Nervos L1 outputs exceed input capacity")?;
    let mut expanded = BTreeSet::new();
    let mut dep_points = BTreeSet::new();
    for dep in tx.cell_deps() {
        let point = dep.out_point();
        let cell = cell_for(&point)?;
        dep_points.insert(point.clone());
        if DepType::try_from(dep.dep_type())? == DepType::DepGroup {
            expanded.extend(members(&cell.data)?);
        } else {
            expanded.insert(point);
        }
    }
    dep_points.extend(expanded.iter().cloned());
    ensure!(
        dep_points.len() + consumed.len() <= MAX_REFERENCES && dep_points.is_disjoint(&consumed),
        "A Cell Dep is consumed by this transaction or exceeds the reference limit"
    );
    let mut programs = Vec::new();
    for point in &dep_points {
        let cell = cell_for(point)?;
        let origin = origins.get(&point.tx_hash()).context("Missing Cell Dep origin")?;
        ensure!(origin.header.number() <= tip.number(), "A Cell Dep origin is ahead of the reviewed tip");
        if origin.header.number() > 0 && origin.tx.is_cellbase() {
            ensure!(mature(epoch, origin.header.epoch(), maturity), "A Nervos L1 cellbase dependency is immature");
        }
        if expanded.contains(point) {
            programs.push(cell);
        }
    }
    let secp: OutPoint = profile.ckb.secp_dep.clone().into();
    ensure!(
        members(&cell_for(&secp)?.data)?.into_iter().all(|point| expanded.contains(&point)),
        "Include the wallet’s standard Nervos L1 Lock dependencies"
    );
    for ((is_type, script), group) in &groups {
        validate_program(&tx, script, &programs, *is_type, group)?;
    }
    if matches!(action, ContractAction::Merge) {
        return merge(body, &profile, &tx, &groups, &genesis, &dao);
    }
    let wallet_group = groups
        .keys()
        .position(|(is_type, script)| !is_type && *script == owner)
        .context("The transaction has no Lock group for this account")?;
    let selected = &groups[&(false, owner.clone())];
    let (mut witnesses, args_witness) = prepare_witnesses(&tx, selected, &groups)?;
    if dao.compensation.contains_key(&selected.inputs[0]) {
        let sealed_size = args_witness.clone().as_builder().lock(Some(Bytes::from_static(&[0; 65])).pack()).build().as_slice().len();
        ensure!(sealed_size <= dao::WITNESS_LIMIT, "Nervos DAO claim witness exceeds the script limit after signing");
    }
    let digest = lock_digest(&tx, selected, &witnesses, &args_witness);
    let commitment = review_commitment(tx.data().as_slice(), &digest);
    let tx_id = hex(tx.hash().as_slice());
    if let ContractAction::Sign(key) = action {
        ensure!(account::arguments(key) == args, "The selected signing account changed");
        ensure!(
            body["review_height"].as_u64().is_some_and(|last| tip.number() >= last)
                && body["review_commitment"].as_str() == Some(&commitment),
            "Contract signing material changed. Review again."
        );
        let seal = account::sign(key, digest);
        witnesses[selected.inputs[0]] =
            args_witness.as_builder().lock(Some(Bytes::copy_from_slice(&seal)).pack()).build().as_bytes().pack();
        let tx = tx.as_advanced_builder().set_witnesses(witnesses).build();
        return Ok(json!({"protocol": PROTOCOL, "chain": "ckb", "genesis": genesis, "txId": tx_id,
            "transaction": JsonTx::from(tx.data()), "signedGroup": wallet_group, "broadcast": false}));
    }
    let groups = groups
        .into_iter()
        .enumerate()
        .map(|(index, ((is_type, script), group))| {
            let used = if is_type {
                vec![]
            } else {
                group
                    .inputs
                    .iter()
                    .filter_map(|position| {
                        witnesses
                            .get(*position)
                            .filter(|bytes| !bytes.raw_data().is_empty())
                            .map(|bytes| json!({"index": position, "data": data_view(&bytes.raw_data())}))
                    })
                    .collect::<Vec<_>>()
            };
            let seal = group
                .inputs
                .first()
                .and_then(|first| witnesses.get(*first))
                .and_then(|bytes| WitnessArgs::from_slice(&bytes.raw_data()).ok())
                .and_then(|args| args.lock().to_opt())
                .map(|bytes| data_view(&bytes.raw_data()));
            json!({"index": index, "kind": if is_type { "Type" } else { "Lock" }, "inputs": group.inputs, "outputs": group.outputs,
            "script": script_view(&script), "seal": if is_type { None } else { seal }, "witnesses": used})
        })
        .collect::<Vec<_>>();
    let extra: Vec<_> = witnesses
        .iter()
        .enumerate()
        .skip(tx.inputs().len())
        .map(|(index, bytes)| json!({"index": index, "data": data_view(&bytes.raw_data())}))
        .collect();
    let dependencies = dep_points.iter().map(|point| Ok(json!({
        "out_point": JsonPoint::from(point.clone()), "data_hash": hex(CellOutput::calc_data_hash(&cell_for(point)?.data).as_slice())
    }))).collect::<Result<Vec<_>>>()?;
    let headers = headers.iter().map(|dep| json!({"hash": hex(dep.hash().as_slice()), "height": dep.number()})).collect::<Vec<_>>();
    Ok(json!({"protocol": PROTOCOL, "chain": "ckb", "tx_id": tx_id, "height": tip.number(), "commitment": commitment,
        "wallet_group": wallet_group, "wallet_inputs": wallet_inputs.to_string(), "wallet_outputs": wallet_outputs.to_string(),
        "fee": fee.to_string(), "inputs": inputs, "outputs": outputs, "groups": groups, "extra_witnesses": extra,
        "dependencies": dependencies, "headers": headers, "dao": dao.actions}))
}
