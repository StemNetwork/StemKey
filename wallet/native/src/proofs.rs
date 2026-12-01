use std::{collections::{BTreeMap, BTreeSet, VecDeque}, sync::Mutex};

use anyhow::{Context, Result, ensure};
use ckb_jsonrpc_types::{
    HeaderView as JsonHeader, OutPoint as JsonPoint, Script as JsonScript, Transaction as JsonTx, TransactionAndWitnessProof,
};
use ckb_types::{
    H256,
    core::ScriptHashType,
    packed::{Byte32, OutPoint, Script},
    prelude::*,
};
use serde_json::{Value, json};
use stem_ledger::{
    LiveCell, Transaction,
    block::Receipt,
    light::{self, FinalityVerifier, VerifiedHeader},
    patricia::{Namespace, Patricia, Proof},
    proof::InclusionProof,
    protocol::Lane,
    record, replay,
};
use stem_stake::{
    finality::VaultPolicy,
    jolteon::CommitteeChange,
    settlement::ckb::{Policy, Tip},
};

use crate::{
    payment::{Bridge, Profile, hex, unhex},
    stem_rpc,
};

pub(crate) fn verifier(profile: &Profile) -> Result<FinalityVerifier> {
    let committee = CommitteeChange::decode(profile.stem.committee.as_bytes())?;
    ensure!(committee.epoch == 0 && committee.activation_height == 1, "Expected the genesis committee");
    FinalityVerifier::new(profile.stem.network.clone(), profile.stem.genesis.clone(), &committee.members)
}

pub(crate) fn bridge_policy(profile: &Profile, bridge: &Bridge, vault: &JsonScript) -> Result<()> {
    checkpoint_policy(profile, &bridge.checkpoint_type, bridge.confirmations)?;
    let vault: Script = vault.clone().into();
    let vault_policy = VaultPolicy::decode(&vault.args().raw_data())?;
    let checkpoint: Script = bridge.checkpoint_type.clone().into();
    let args = checkpoint.args().raw_data();
    ensure!(
        vault.hash_type() == ScriptHashType::Data2.into()
            && checkpoint.code_hash().as_slice() == vault_policy.checkpoint.code_hash
            && args.starts_with(&vault_policy.checkpoint.type_id)
            && vault_policy.ckb_genesis == profile.ckb.genesis.as_bytes()
            && vault_policy.network == profile.stem.network.as_slice(),
        "Bridge vault or checkpoint belongs to another deployment"
    );
    Ok(())
}

pub(crate) fn checkpoint_policy(profile: &Profile, type_: &JsonScript, confirmations: u64) -> Result<()> {
    let checkpoint: Script = type_.clone().into();
    let args = checkpoint.args().raw_data();
    let policy = Policy::decode(&args)?;
    ensure!(
        checkpoint.hash_type() == ScriptHashType::Data2.into()
            && checkpoint.code_hash() != Byte32::default()
            && policy.ckb_genesis == profile.ckb.genesis.as_bytes()
            && policy.network == profile.stem.network.as_slice()
            && policy.genesis == profile.stem.genesis.as_slice()
            && policy.initial_roster == stem_stake::jolteon::roster_id(profile.stem.committee.as_bytes())
            && (1..=1000).contains(&confirmations),
        "CKB checkpoint belongs to another deployment or has invalid confirmation depth"
    );
    Ok(())
}

fn profile(body: &Value) -> Result<Profile> {
    Profile::read(&body["profile"])
}

pub(crate) fn query(body: &Value, path: &str, height: u64, data: &[u8]) -> Result<Value> {
    stem_rpc::query(&json!({
        "host": body["profile"]["stem"]["host"], "port": body["profile"]["stem"]["port"],
        "https_rpc": body["profile"]["stem"]["https_rpc"],
        "path": path, "height": height, "data": hex(data), "prove": true,
    }))
}

pub(crate) fn checkpoint_query(body: &Value, path: &str, height: u64, data: &[u8]) -> Result<Value> {
    match query(body, path, height, data) {
        Ok(reply) => {
            ensure!(reply["height"].as_u64() == Some(height), "STEM node returned a different checkpoint height");
            Ok(reply)
        }
        // Old or pruning nodes can still provide the path when their current SystemRoot matches.
        Err(checkpoint_error) => {
            query(body, path, 0, data).with_context(|| format!("Checkpoint proof unavailable: {checkpoint_error:#}"))
        }
    }
}

fn bytes(value: &Value) -> Result<Vec<u8>> {
    unhex(value.as_str().context("STEM proof bytes missing")?)
}

pub(crate) fn certified(body: &Value, profile: &Profile, height: u64) -> Result<VerifiedHeader> {
    type CacheEntry = (([u8; 32], u64), VerifiedHeader);
    static ACCEPTED: Mutex<VecDeque<CacheEntry>> = Mutex::new(VecDeque::new());
    static COMMITTEES: Mutex<VecDeque<([u8; 32], FinalityVerifier)>> = Mutex::new(VecDeque::new());
    let mut trust = ckb_hash::new_blake2b();
    trust.update(profile.stem.network.as_slice());
    trust.update(profile.stem.genesis.as_slice());
    trust.update(profile.stem.committee.as_bytes());
    let mut anchor = [0; 32];
    trust.finalize(&mut anchor);
    let key = (anchor, height);
    if let Ok(cache) = ACCEPTED.lock()
        && let Some((_, header)) = cache.iter().find(|(cached, _)| *cached == key)
    {
        return Ok(header.clone());
    }

    let node = &body["profile"]["stem"];
    let result = stem_rpc::exchange(node, 22, height.to_le_bytes().to_vec())?;
    let epoch = result["epoch"].as_u64().context("Missing certificate epoch")?;
    let prior = COMMITTEES.lock().ok().and_then(|mut cache| {
        let index = cache
            .iter()
            .enumerate()
            .filter(|(_, (trust, light))| *trust == anchor && light.epoch() <= epoch)
            .max_by_key(|(_, (_, light))| light.epoch())?
            .0;
        cache.remove(index).map(|(_, light)| light)
    });
    let mut light = match prior {
        Some(prior) => prior,
        None => verifier(profile)?,
    };
    let verification = (|| -> Result<VerifiedHeader> {
        for _ in 0..64 {
            if light.epoch() >= epoch {
                break;
            }
            let proof = stem_rpc::exchange(node, 24, light.epoch().to_le_bytes().to_vec())?;
            light.accept_handoff(&bytes(&proof["proof"])?)?;
        }
        ensure!(light.epoch() == epoch, "Verifying committee history through epoch {} of {}", light.epoch(), epoch);
        let terminal = result["handoff"].as_bool().context("Missing certificate kind")?;
        let header = light.verify(&bytes(&result["proof"])?, terminal)?;
        ensure!(header.header().context.height == height, "Certificate height differs");
        Ok(header)
    })();
    if let Ok(mut cache) = COMMITTEES.lock() {
        cache.retain(|(trust, prior)| *trust != anchor || prior.epoch() != light.epoch());
        if cache.len() >= 8 {
            cache.pop_front();
        }
        cache.push_back((anchor, light));
    }
    let header = verification?;
    if let Ok(mut cache) = ACCEPTED.lock() {
        if cache.len() >= 64 {
            cache.pop_front();
        }
        cache.push_back((key, header.clone()));
    }
    Ok(header)
}

fn point(value: &Value) -> Result<OutPoint> {
    Ok(JsonPoint::deserialize(value)?.into())
}
use serde::Deserialize;

pub(crate) fn live(body: &Value) -> Result<Value> {
    let profile = profile(body)?;
    let point = point(&body["point"])?;
    let raw = query(body, "/stem/cell", 0, point.as_slice())?;
    let height = raw["height"].as_u64().context("Missing Live Cell height")?;
    let header = certified(body, &profile, height)?;
    let value = &raw["value"];
    let cell = if value["cell"].is_null() {
        None
    } else {
        let (actual, cell) = record::decode_cell(&bytes(&value["cell"])?)?;
        ensure!(point == actual, "Live Cell proof returned a different OutPoint");
        Some(cell)
    };
    let tree = Patricia::new(profile.stem.network.clone(), Namespace::Cells);
    ensure!(
        record::verify_cell(
            &tree,
            &header.header().state.cell_root.unpack(),
            &point,
            cell.as_ref(),
            &Proof::decode(&bytes(&value["proof"])?)?
        ),
        "Live Cell proof does not match the certified Header"
    );
    Ok(json!({
        "height": height, "live": cell.is_some(),
        "capacity": cell.as_ref().map(|item| item.cell.capacity().to_string()),
        "type_count": cell.as_ref().map(|item| item.cell.type_scripts().len()),
    }))
}

pub(crate) fn contract_cells(
    body: &Value,
    profile: &Profile,
    points: &BTreeSet<OutPoint>,
) -> Result<(VerifiedHeader, BTreeMap<OutPoint, LiveCell>)> {
    let points: Vec<_> = points.iter().collect();
    let mut entries = Vec::new();
    let mut height = None;
    for group in points.chunks(12) {
        let points = group.iter().flat_map(|point| point.as_slice().iter().copied()).collect::<Vec<_>>();
        let reply = query(body, "/stem/cells", 0, &points)?;
        let observed = reply["height"].as_u64().context("Missing certified Cell height")?;
        ensure!(height.is_none_or(|prior| prior == observed), "The STEM tip changed while resolving the transaction. Review again.");
        height = Some(observed);
        let rows = reply["value"].as_array().context("Missing certified Cell proofs")?;
        ensure!(rows.len() == group.len(), "Certified Cell proof count differs");
        entries.extend(rows.iter().cloned());
    }
    let header = certified(body, profile, height.context("The transaction has no Cells to resolve")?)?;
    let tree = Patricia::new(profile.stem.network.clone(), Namespace::Cells);
    let root = header.header().state.cell_root.unpack();
    let records = points.into_iter().zip(entries).map(|(point, entry)| {
        ensure!(!entry["cell"].is_null(), "A transaction Cell is spent or unavailable");
        let (actual, cell) = record::decode_cell(&bytes(&entry["cell"])?)?;
        ensure!(
            actual == *point && record::verify_cell(&tree, &root, point, Some(&cell), &Proof::decode(&bytes(&entry["proof"])?)?),
            "Cell differs from its certified proof"
        );
        Ok((point.clone(), cell))
    }).collect::<Result<_>>()?;
    Ok((header, records))
}

fn verified_execution(body: &Value, profile: &Profile) -> Result<(VerifiedHeader, Transaction, Receipt)> {
    let height = body["height"].as_u64().context("Missing execution height")?;
    let index = u32::try_from(body["index"].as_u64().context("Missing transaction position")?)?;
    let raw = query(body, "/stem/execution", height, &index.to_le_bytes())?;
    ensure!(raw["height"].as_u64() == Some(height), "Execution height differs");
    let header = certified(body, profile, height)?;
    let value = &raw["value"];
    let tx = Transaction::from_slice(&bytes(&value["transaction"])?)?;
    let receipt = Receipt::decode(&bytes(&value["receipt"])?)?;
    let (tx_proof, receipt_proof) = InclusionProof::decode_execution_pair(&bytes(&value["proof"])?)?;
    ensure!(tx.id(&profile.stem.network).as_slice() == bytes(&body["id"])?, "Execution proof belongs to a different transaction");
    ensure!(
        tx_proof.position == index
            && tx_proof.verify_execution(&profile.stem.network, &header.header().execution(), &tx, &receipt_proof, &receipt),
        "Execution proof does not match the certified Header"
    );
    Ok((header, tx, receipt))
}

pub(crate) fn stem_vault_spend(body: &Value) -> Result<Value> {
    let profile = profile(body)?;
    let (header, tx, _) = verified_execution(body, &profile)?;
    let mut result = crate::payment::stem_spaces::discover_spend(&profile, &tx, &body["origins"])?;
    result["height"] = json!(header.header().context.height);
    result["block"] = json!(hex(header.header().id(&profile.stem.network).as_slice()));
    Ok(result)
}

pub(crate) fn execution(body: &Value) -> Result<Value> {
    let profile = profile(body)?;
    let (header, tx, receipt) = verified_execution(body, &profile)?;
    let height = header.header().context.height;
    if let Some(message) = body["message_id"].as_str() {
        ensure!(receipt.protocol_result.as_ref() == unhex(message)?, "Certified execution contains a different Intercell result");
    }

    let mut nonce = None;
    let mut withdrawal_ticket = None;
    if body["withdrawal"].as_bool() == Some(true) {
        let tickets = receipt.protocol_result.as_ref();
        let length = u32::from_le_bytes(tickets.get(..4).context("Withdrawal receipt missing")?.try_into()?) as usize;
        let ticket = tickets.get(4..).filter(|item| item.len() == length).context("Invalid withdrawal receipt length")?;
        let lane = profile.lane_id(body["asset_id"].as_str())?;
        let network = profile.stem.network.unpack();
        let commitment = stem_bridge_wire::withdrawal_receipt_id(&network, ticket);
        let record = [commitment.as_slice(), ticket].concat();
        let decoded = stem_bridge_wire::Withdrawal::decode(&network, &record).context("Malformed withdrawal ticket")?;
        ensure!(decoded.lane == lane, "Withdrawal lane differs");
        nonce = Some(decoded.nonce);
        withdrawal_ticket = Some(hex(&record));
    }
    let market = if body["market_trade"].as_bool() == Some(true) {
        use stem_ledger::lineage::Outcome;
        ensure!(tx.has_lineage_command(), "Expected an executed market command");
        let outcome = match Outcome::decode(&receipt.protocol_result)? {
            Outcome::Applied => "applied",
            Outcome::Rejected => "rejected",
            _ => anyhow::bail!("Unexpected market execution outcome"),
        };
        Some(json!({ "outcome": outcome, "fee": receipt.fee.to_string() }))
    } else {
        None
    };
    let council = if body["council_packet"].is_null() {
        None
    } else {
        Some(crate::payment::stem_spaces::confirm(&profile, &body["council_packet"], &tx)?)
    };
    Ok(json!({"height": height, "nonce": nonce, "withdrawal_ticket": withdrawal_ticket, "market": market, "council": council}))
}

pub(crate) fn system(body: &Value, profile: &Profile, path: &str, input: &[u8], name: &[u8]) -> Result<(u64, Option<Vec<u8>>)> {
    let raw = query(body, path, 0, input)?;
    let height = raw["height"].as_u64().context("Missing SystemRoot height")?;
    let header = certified(body, profile, height)?;
    Ok((height, system_record(&header, name, &raw["value"])?))
}

pub(crate) fn system_record(header: &VerifiedHeader, name: &[u8], value: &Value) -> Result<Option<Vec<u8>>> {
    ensure!(value.get("record").is_some(), "Missing SystemRoot record field");
    let record = (!value["record"].is_null()).then(|| bytes(&value["record"])).transpose()?;
    let proof = Proof::decode(&bytes(&value["proof"])?)?;
    ensure!(
        light::verify_system_record(header.network(), header.header(), name, record.as_deref(), &proof),
        "SystemRoot proof does not match the certified Header"
    );
    Ok(record)
}

pub(crate) fn deposit(body: &Value) -> Result<Value> {
    let profile = profile(body)?;
    let deposit = point(&body["point"])?;
    let id =
        replay::Key::Deposit { l1_genesis: profile.ckb.genesis.pack(), deposit: deposit.clone() }.commitment(&profile.stem.network);
    let mut name = b"bridge/deposit/".to_vec();
    name.extend_from_slice(id.as_slice());
    let (_, record) = system(body, &profile, "/stem/wallet-deposit", deposit.as_slice(), &name)?;
    let height = record.map(|bytes| -> Result<u64> { Ok(u64::from_le_bytes(bytes.as_slice().try_into()?)) }).transpose()?;
    Ok(json!({"height": height}))
}

pub(crate) fn registry_progress(body: &Value) -> Result<Value> {
    use stem_stake::l1::{APPLIED_REGISTRY_SEQUENCE, registry_application_key};

    let profile = profile(body)?;
    let registry = profile.staking.as_ref().context("No Stake Registry configured")?.registry_id();
    let requested = body["sequence"].as_u64().context("Missing reviewed Registry sequence")?;
    let (_, applied) = system(body, &profile, "/stem/stake-applied-registry", &[], APPLIED_REGISTRY_SEQUENCE)?;
    let Some(applied) = applied else {
        return Ok(Value::Null);
    };
    let sequence = u64::from_le_bytes(applied.as_slice().try_into()?);
    if sequence < requested {
        return Ok(Value::Null);
    }
    let input = [registry.as_slice(), &sequence.to_le_bytes()].concat();
    let (height, record) =
        system(body, &profile, "/stem/stake-registry-application", &input, &registry_application_key(&registry, sequence))?;
    let record = record.context("Missing authenticated Registry application")?;
    let application = stem_ledger::stake_proof::decode_registry_application(&record)?;
    ensure!(
        application.effective_height != 0 && application.effective_height <= height,
        "Registry application height differs from the certified Header"
    );
    Ok(json!({
        "sequence": sequence, "effective_height": application.effective_height,
        "anchor_height": application.l1_anchor.height, "anchor_hash": hex(&application.l1_anchor.hash),
    }))
}

pub(crate) fn lane(body: &Value) -> Result<Value> {
    let profile = profile(body)?;
    let lane = profile.lane_id(body["asset_id"].as_str())?;
    let mut name = b"bridge/lane/".to_vec();
    name.extend_from_slice(&lane);
    let (_, value) = system(body, &profile, "/stem/bridge-lane", &lane, &name)?;
    let value = value.context("Native bridge lane is absent")?;
    let (lane, _) = Lane::decode(&value)?;
    Ok(json!({
        "vault": JsonPoint::from(lane.vault),
        "next_nonce": lane.next_nonce,
        "available": (lane.capacity - lane.reserved_capacity).to_string(),
        "available_units": (lane.units - lane.reserved_units).to_string(),
    }))
}

pub(crate) fn checkpoint(body: &Value) -> Result<Value> {
    let profile = profile(body)?;
    Ok(json!({"height": verified_checkpoint(body, &profile)?.height()}))
}

pub(crate) fn verified_checkpoint(body: &Value, profile: &Profile) -> Result<Tip> {
    let type_ = profile
        .bridge
        .as_ref()
        .map(|bridge| &bridge.checkpoint_type)
        .or_else(|| profile.checkpoint.as_ref().map(|checkpoint| &checkpoint.checkpoint_type))
        .context("No checkpoint configured")?;
    let point = point(&body["point"])?;
    let block: Byte32 = H256::deserialize(&body["block"])?.pack();
    let header = JsonHeader::deserialize(&body["header"])?.into();
    let transaction: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let inclusion = TransactionAndWitnessProof::deserialize(&body["inclusion"])?;
    let (output, data) = crate::l1_proof::verify_output(&block, &header, &point, &transaction.into_view(), &inclusion)?;
    let script: Script = type_.clone().into();
    ensure!(output.type_().to_opt().as_ref() == Some(&script), "CKB checkpoint Type differs");
    Ok(Tip::decode(&data)?)
}

pub(crate) fn ckb_inclusion(body: &Value, transaction: &ckb_types::core::TransactionView) -> Result<u64> {
    let block: Byte32 = H256::deserialize(&body["block"])?.pack();
    let header: ckb_types::core::HeaderView = JsonHeader::deserialize(&body["header"])?.into();
    let inclusion = TransactionAndWitnessProof::deserialize(&body["inclusion"])?;
    crate::l1_proof::verify_transaction(&block, &header, transaction, &inclusion)?;
    Ok(header.number())
}

pub(crate) fn intercell(body: &Value) -> Result<Value> {
    use stem_bridge_wire::intercell::{Message, record_key};
    let profile = profile(body)?;
    let id: [u8; 32] = bytes(&body["id"])?.as_slice().try_into().context("Enter the complete Intercell message ID")?;
    let inbound = body["inbound"].as_bool().context("Missing Intercell direction")?;
    let path = if inbound { "/stem/intercell/inbox" } else { "/stem/intercell/outbox" };
    let (height, raw) = system(body, &profile, path, &id, &record_key(inbound, &id))?;
    let Some(raw) = raw else {
        return Ok(json!({"found": false}));
    };
    let message = Message::decode(&raw).context("Invalid certified Intercell record")?;
    ensure!(message.id() == id, "Intercell identifier differs");
    let (stem, ckb) = if inbound { (message.destination, message.source) } else { (message.source, message.destination) };
    ensure!(stem == profile.stem.network.as_slice() && ckb == profile.ckb.genesis.as_bytes(), "Intercell network differs");
    Ok(json!({
        "found": true, "height": height, "record_hash": hex(&ckb_hash::blake2b_256(&raw)), "sender": hex(&message.sender), "receiver": hex(&message.receiver),
        "payload": String::from_utf8_lossy(message.payload), "payload_hex": hex(message.payload),
    }))
}
