use std::collections::BTreeMap;

use anyhow::{Context, Result, ensure};
use ckb_jsonrpc_types::{JsonBytes, Uint64};
use ckb_types::{
    H256,
    core::Capacity,
    packed::{CellOutput, Script},
    prelude::*,
};
use prost::Message;
use serde::Deserialize;
use serde_json::{Value, json};
use stem_ledger::{
    Transaction,
    light::{self, VerifiedHeader},
    patricia::Proof,
    protocol::{Lane, RewardClaim, RewardEpochProof, RewardPosition, reward_balance_key, reward_claim_key},
    stake_proof::decode_epoch_rewards,
};
use stem_stake::{
    Hash32, Registry,
    delegation::DelegationTree,
    jolteon::{CommitteeChange, HandoffProof, roster_id},
    l1::{DelegationId, StakeCell},
    rewards::{CURRENT_EPOCH, epoch_key},
};

use crate::{
    account,
    payment::{Profile, hex, unhex},
    proofs, stem_rpc,
};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Epoch {
    epoch: u64,
    registry: JsonBytes,
    committee: JsonBytes,
    subjects: Vec<Subject>,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Subject {
    Validator { validator: H256, metadata: JsonBytes },
    Delegation { identity: JsonBytes, principal: u64, proof: JsonBytes },
}

impl Subject {
    fn position(self) -> Result<RewardPosition> {
        Ok(match self {
            Self::Validator { validator, metadata } => {
                RewardPosition::Validator { key: validator.as_bytes().try_into()?, metadata: metadata.into_bytes() }
            }
            Self::Delegation { identity, principal, proof } => {
                RewardPosition::Delegation { id: DelegationId::decode(identity.as_bytes())?, principal, proof: proof.into_bytes() }
            }
        })
    }
}

fn reward_profile(body: &Value) -> Result<Profile> {
    let profile = Profile::read(&body["profile"])?;
    ensure!(profile.staking.as_ref().is_some_and(|staking| staking.rewards), "Stake rewards are disabled for this deployment");
    Ok(profile)
}

fn recipient(body: &Value) -> Result<(Profile, Script)> {
    let profile = reward_profile(body)?;
    let args = JsonBytes::deserialize(&body["sender_args"])?;
    Ok((profile, account::ckb_lock(args.as_bytes().try_into()?)))
}

fn prove_balance(body: &Value, profile: &Profile, owner: &Hash32) -> Result<(u64, u64)> {
    let reply = proofs::query(body, "/stem/stake-reward-balance", 0, owner)?;
    let height = reply["height"].as_u64().context("Missing reward balance height")?;
    let certified = proofs::certified(body, profile, height)?;
    let value = &reply["value"];
    let balance = u64::from(Uint64::deserialize(&value["balance_shannons"])?);
    let data = (balance != 0).then(|| balance.to_le_bytes());
    let proof = unhex(value["proof"].as_str().context("Missing reward balance proof")?)?;
    ensure!(
        light::verify_system_record(
            &profile.stem.network,
            certified.header(),
            &reward_balance_key(owner),
            data.as_ref().map(|bytes| bytes.as_slice()),
            &Proof::decode(&proof)?
        ),
        "Reward balance does not match the finalized STEM Header"
    );
    Ok((height, balance))
}

pub(crate) fn balance(body: &Value) -> Result<Value> {
    let profile = reward_profile(body)?;
    let owner = crate::payment::staking::observed_ckb_owner(&profile, body)?.calc_script_hash().unpack();
    let (height, balance) = prove_balance(body, &profile, &owner)?;
    Ok(json!({"height": height, "balance": balance.to_string()}))
}

pub(crate) fn closed_epochs(body: &Value) -> Result<Value> {
    let (profile, _) = recipient(body)?;
    let registry = profile.staking.as_ref().context("Missing Stake Registry")?.registry_id();
    let before = body["before"].as_u64();
    let data = before.map(u64::to_le_bytes);
    let reply = proofs::query(body, "/stem/wallet-reward-epochs", 0, data.as_ref().map_or(&[][..], |bytes| &bytes[..]))?;
    let height = reply["height"].as_u64().context("Missing reward history height")?;
    let header = proofs::certified(body, &profile, height)?;
    let current = proofs::system_record(&header, CURRENT_EPOCH, &reply["value"]["current"])?
        .context("No stake reward epoch is configured")?;
    let current = decode_epoch_rewards(&current)?;
    ensure!(
        current.registry == registry && current.end_height == 0 && current.start_height <= height + 1,
        "Invalid active reward epoch"
    );
    let end = before.unwrap_or(current.epoch).min(current.epoch);
    let start = end.saturating_sub(8);
    let rows = reply["value"]["closed"].as_array().context("Missing closed reward epochs")?;
    ensure!(rows.len() as u64 == end - start, "Closed reward epoch range differs");
    let mut result = Vec::new();
    for (epoch, row) in (start..end).zip(rows) {
        let Some(raw) = proofs::system_record(&header, &epoch_key(epoch), row)? else { continue };
        let record = decode_epoch_rewards(&raw)?;
        ensure!(
            record.epoch == epoch && record.registry == registry && record.end_height != 0 && record.end_height <= height,
            "Invalid closed reward epoch"
        );
        if record.budget == 0 {
            continue;
        }
        let roster = if epoch == 0 {
            profile.stem.committee.as_bytes().to_vec()
        } else {
            let boundary = record.start_height - 1;
            let reply = stem_rpc::exchange(&body["profile"]["stem"], 22, boundary.to_le_bytes().to_vec())?;
            ensure!(reply["handoff"].as_bool() == Some(true), "Missing archived committee handoff");
            let proof = unhex(reply["proof"].as_str().context("Missing archived handoff proof")?)?;
            HandoffProof::decode(proof.as_slice())?.announcement
        };
        let committee = CommitteeChange::decode(&roster)?;
        ensure!(
            committee.epoch == epoch
                && committee.activation_height == record.start_height
                && roster_id(&roster) == record.committee_commitment,
            "Archived committee differs from the certified reward epoch"
        );
        result.push(json!({"epoch": epoch, "committee": hex(&roster),
            "registry_commitment": hex(&record.registry_commitment)}));
    }
    Ok(json!({"height": height, "epochs": result, "before": (start != 0).then_some(start)}))
}

fn positions(body: &Value) -> Result<Vec<RewardEpochProof>> {
    let mut bundle = Vec::<Epoch>::deserialize(body)?;
    ensure!(
        bundle.len() <= 8
            && bundle.iter().all(|epoch| !epoch.subjects.is_empty())
            && bundle.iter().map(|epoch| epoch.subjects.len()).sum::<usize>() <= 32,
        "Supply up to eight reward epochs and 32 positions"
    );
    bundle.sort_unstable_by_key(|epoch| epoch.epoch);
    ensure!(bundle.windows(2).all(|pair| pair[0].epoch < pair[1].epoch), "Duplicate reward epoch");
    bundle
        .into_iter()
        .map(|epoch| {
            let mut positions = epoch.subjects.into_iter().map(Subject::position).collect::<Result<Vec<_>>>()?;
            positions.sort_unstable_by_key(RewardPosition::id);
            ensure!(positions.windows(2).all(|pair| pair[0].id() < pair[1].id()), "Duplicate reward position");
            Ok(RewardEpochProof {
                epoch: epoch.epoch,
                registry: epoch.registry.into_bytes(),
                committee: epoch.committee.into_bytes(),
                positions,
            })
        })
        .collect()
}

struct RewardKeys {
    wire: Vec<u8>,
    names: Vec<Vec<u8>>,
}

impl RewardKeys {
    fn new(owner: &Hash32, epochs: &[RewardEpochProof], lane: Option<Hash32>) -> Self {
        let mut wire = [&owner[..], &[epochs.len() as u8, u8::from(lane.is_some())]].concat();
        let mut names = vec![reward_balance_key(owner)];
        if let Some(lane) = lane {
            wire.extend_from_slice(&lane);
        }
        for epoch in epochs {
            wire.extend_from_slice(&epoch.epoch.to_le_bytes());
            names.push(epoch_key(epoch.epoch));
        }
        for epoch in epochs {
            for position in &epoch.positions {
                let (kind, id) = position.id();
                wire.extend_from_slice(&epoch.epoch.to_le_bytes());
                wire.push(kind);
                wire.extend_from_slice(&id);
                names.push(reward_claim_key(epoch.epoch, kind, &id));
            }
        }
        if let Some(lane) = lane {
            names.push([b"bridge/lane/".as_slice(), &lane].concat());
        }
        Self { wire, names }
    }

    fn verify(self, header: &VerifiedHeader, value: &Value) -> Result<RewardSnapshot> {
        let rows = value.as_array().context("Missing reward proof rows")?;
        ensure!(rows.len() == self.names.len(), "Reward proof rows differ from the request");
        let mut records = BTreeMap::new();
        for (name, row) in self.names.into_iter().zip(rows) {
            let record = proofs::system_record(header, &name, row)?;
            records.insert(name, record);
        }
        Ok(RewardSnapshot { height: header.header().context.height, records })
    }
}

struct RewardSnapshot {
    height: u64,
    records: BTreeMap<Vec<u8>, Option<Vec<u8>>>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct HistoricalEpoch {
    epoch: u64,
    registry: JsonBytes,
    committee: JsonBytes,
    validators: Vec<HistoricalValidator>,
    delegations: Vec<HistoricalDelegation>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct HistoricalValidator {
    validator: H256,
    metadata: JsonBytes,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct HistoricalDelegation {
    identity: JsonBytes,
    active: String,
}

impl HistoricalEpoch {
    fn owned_positions(&self, network: &Hash32, registry_id: Hash32, owner: &Hash32, record: &[u8]) -> Result<Vec<RewardPosition>> {
        let registry = Registry::decode(self.registry.as_bytes())?;
        let committee = CommitteeChange::decode(self.committee.as_bytes())?;
        let record = decode_epoch_rewards(record)?;
        ensure!(record.epoch == self.epoch && record.registry == registry_id, "Historical rewards belong to another Registry");
        let terms = record.bind(network, &registry, &committee)?;
        let metadata: BTreeMap<_, _> = self.validators.iter().map(|row| (row.validator.clone(), row.metadata.as_bytes())).collect();
        ensure!(metadata.len() == self.validators.len(), "Duplicate historical Stake Cell");
        let mut delegations = BTreeMap::<_, Vec<_>>::new();
        for row in &self.delegations {
            let id = DelegationId::decode(row.identity.as_bytes())?;
            let amount = row.active.parse::<u64>().context("Invalid historical principal amount")?;
            ensure!(id.registry == registry_id && amount != 0, "Invalid historical reward delegation");
            delegations.entry(id.validator).or_default().push((id, amount));
        }
        let mut candidates = vec![];
        for member in &committee.members {
            let stake = registry.record(&member.key).context("Historical validator is missing")?;
            let data = metadata.get(&H256::from(member.key)).context("CKB archive is missing historical validator metadata")?;
            let cell = StakeCell::decode(data)?;
            ensure!(cell.commitment() == stake.stake_cell_hash, "Historical validator metadata differs from the epoch Registry");
            if cell.owner == *owner {
                candidates.push(RewardPosition::Validator { key: member.key, metadata: data.to_vec().into() });
            }
            let positions = delegations.remove(&member.key).unwrap_or_default();
            let mut tree = DelegationTree::new(*network, registry_id, member.key);
            for (id, principal) in &positions {
                tree.insert(*id, *principal)?;
            }
            ensure!(tree.root() == stake.delegation_root, "Historical delegation set differs from the epoch Registry");
            for (id, principal) in positions {
                if id.owner == *owner {
                    candidates.push(RewardPosition::Delegation { id, principal, proof: tree.prove(&id.commitment()).into() });
                }
            }
        }
        let mut eligible = Vec::new();
        for position in candidates {
            let quote = terms.quote(position.subject())?;
            ensure!(quote.owner == *owner, "Historical position pays another wallet");
            if quote.amount != 0 {
                eligible.push(position);
            }
        }
        eligible.sort_unstable_by_key(RewardPosition::id);
        Ok(eligible)
    }
}

pub(crate) fn discover(body: &Value) -> Result<Value> {
    let (profile, recipient) = recipient(body)?;
    let owner = recipient.calc_script_hash().unpack();
    let registry = profile.staking.as_ref().context("Missing Stake Registry")?.registry_id();
    let network = profile.stem.network.unpack();
    let mut history = Vec::<HistoricalEpoch>::deserialize(&body["history"])?;
    ensure!(
        history.len() <= 8
            && history.iter().all(|entry| entry.validators.len() <= stem_stake::MAX_RECORDS && entry.delegations.len() <= 4096),
        "Reward discovery history exceeds the wallet limit"
    );
    history.sort_unstable_by_key(|entry| entry.epoch);
    if history.is_empty() {
        return Ok(json!([]));
    }
    let empty = history
        .iter()
        .map(|entry| RewardEpochProof {
            epoch: entry.epoch,
            registry: entry.registry.as_bytes().to_vec().into(),
            committee: entry.committee.as_bytes().to_vec().into(),
            positions: vec![],
        })
        .collect::<Vec<_>>();
    let snapshot = RewardSnapshot::fetch(body, &profile, RewardKeys::new(&owner, &empty, None))?
        .context("This STEM node does not supply batch reward proofs")?;
    let mut selected = Vec::new();
    let mut remaining = 32usize;
    for (entry, mut epoch) in history.iter().zip(empty) {
        let raw = snapshot.get(&epoch_key(epoch.epoch))?.context("Reward epoch is not closed")?;
        let positions = entry.owned_positions(&network, registry, &owner, raw)?;
        let mut subjects = vec![];
        for candidates in positions.chunks(32) {
            epoch.positions = candidates.to_vec();
            let markers = RewardSnapshot::fetch(body, &profile, RewardKeys::new(&owner, std::slice::from_ref(&epoch), None))?
                .context("This STEM node does not supply batch reward proofs")?;
            for position in candidates {
                let (role, id) = position.id();
                if markers.get(&reward_claim_key(epoch.epoch, role, &id))?.is_none() {
                    subjects.push(match position {
                        RewardPosition::Validator { key, metadata } => {
                            json!({"kind":"validator", "validator":hex(key), "metadata":hex(metadata)})
                        }
                        RewardPosition::Delegation { id, principal, proof } => {
                            json!({"kind":"delegation", "identity":hex(&id.encode()), "principal":principal, "proof":hex(proof)})
                        }
                    });
                    remaining -= 1;
                    if remaining == 0 {
                        break;
                    }
                }
            }
            if remaining == 0 {
                break;
            }
        }
        if !subjects.is_empty() {
            selected
                .push(json!({"epoch":entry.epoch, "registry":entry.registry, "committee":entry.committee, "subjects":subjects}));
        }
        if remaining == 0 {
            break;
        }
    }
    Ok(json!(selected))
}

impl RewardSnapshot {
    fn get(&self, name: &[u8]) -> Result<Option<&[u8]>> {
        Ok(self.records.get(name).context("Missing requested reward proof")?.as_deref())
    }

    fn fetch(body: &Value, profile: &Profile, keys: RewardKeys) -> Result<Option<Self>> {
        let reply = match proofs::query(body, "/stem/wallet-rewards", 0, &keys.wire) {
            Ok(reply) => reply,
            Err(error) if error.to_string() == "unsupported native query" => return Ok(None),
            Err(error) => return Err(error),
        };
        let height = reply["height"].as_u64().context("Missing reward proof height")?;
        let header = proofs::certified(body, profile, height)?;
        Ok(Some(keys.verify(&header, &reply["value"])?))
    }
}

pub(crate) fn plan(body: &Value) -> Result<Value> {
    let (profile, recipient) = recipient(body)?;
    let owner: Hash32 = recipient.calc_script_hash().unpack();
    let redeem = body["redeem"].as_bool().context("Missing reward action")?;
    let epochs = positions(&body["epochs"])?;
    let lane = redeem.then(|| profile.lane_id(None)).transpose()?;
    let batch = RewardSnapshot::fetch(body, &profile, RewardKeys::new(&owner, &epochs, lane))?;
    build_plan(body, &profile, recipient, epochs, lane, batch.as_ref())
}

fn build_plan(
    body: &Value,
    profile: &Profile,
    recipient: Script,
    epochs: Vec<RewardEpochProof>,
    lane: Option<Hash32>,
    batch: Option<&RewardSnapshot>,
) -> Result<Value> {
    let owner: Hash32 = recipient.calc_script_hash().unpack();
    let registry_id = profile.staking.as_ref().context("Missing Stake Registry")?.registry_id();
    let mut earnings = 0u64;
    for epoch in &epochs {
        let key = epoch_key(epoch.epoch);
        let (height, record) = if let Some(batch) = batch {
            (batch.height, decode_epoch_rewards(batch.get(&key)?.context("Reward epoch is not closed")?)?)
        } else {
            let (height, record) = proofs::system(body, profile, "/stem/stake-reward-epoch", &epoch.epoch.to_le_bytes(), &key)?;
            (height, decode_epoch_rewards(&record.context("Reward epoch is not closed")?)?)
        };
        ensure!(
            record.registry == registry_id && record.epoch == epoch.epoch && record.end_height <= height,
            "Closed epoch differs from the authenticated Stake Registry"
        );
        let registry = Registry::decode(&epoch.registry)?;
        let committee = CommitteeChange::decode(&epoch.committee)?;
        let terms = record.bind(&profile.stem.network.unpack(), &registry, &committee)?;
        for position in &epoch.positions {
            let quote = terms.quote(position.subject())?;
            ensure!(quote.owner == owner && quote.amount > 0, "Reward position does not pay this wallet");
            let (kind, id) = position.id();
            let claim_key = reward_claim_key(epoch.epoch, kind, &id);
            let claimed = if let Some(batch) = batch {
                batch.get(&claim_key)?.is_some()
            } else {
                let input = [epoch.epoch.to_le_bytes().as_slice(), &[kind], &id].concat();
                proofs::system(body, profile, "/stem/stake-reward-claim", &input, &claim_key)?.1.is_some()
            };
            ensure!(!claimed, "A reward position was already claimed");
            earnings = earnings.checked_add(quote.amount).context("Reward amount overflow")?;
        }
    }
    let (height, balance) = if let Some(batch) = batch {
        let balance = batch
            .get(&reward_balance_key(&owner))?
            .map(|value| -> Result<u64> { Ok(u64::from_le_bytes(value.try_into()?)) })
            .transpose()?
            .unwrap_or(0);
        (batch.height, balance)
    } else {
        prove_balance(body, profile, &owner)?
    };
    let resulting = balance.checked_add(earnings).context("Reward balance overflow")?;
    let payout = if lane.is_some() { resulting } else { 0 };
    if let Some(lane) = lane {
        let minimum = CellOutput::new_builder().lock(recipient.clone()).build().occupied_capacity(Capacity::zero())?.as_u64();
        ensure!(payout >= minimum, "Reward payout requires at least {} CKB", minimum / 100_000_000);
        let available = if let Some(batch) = batch {
            let key = [b"bridge/lane/".as_slice(), &lane].concat();
            let (lane, _) = Lane::decode(batch.get(&key)?.context("Native bridge lane is absent")?)?;
            lane.capacity - lane.reserved_capacity
        } else {
            proofs::lane(body)?["available"].as_str().context("Missing native vault capacity")?.parse()?
        };
        ensure!(payout <= available, "The native vault cannot cover the reward payout yet");
    } else {
        ensure!(earnings != 0, "Select an unclaimed reward position");
    }
    let address = account::ckb_address(&profile.ckb.hrp, &recipient)?;
    let tx = Transaction::reward_claim(RewardClaim { payout, recipient, epochs })?;
    Ok(json!({
        "id": hex(tx.id(&profile.stem.network).as_slice()),
        "height": height, "inputs": [],
        "amount": if lane.is_some() { payout } else { earnings }.to_string(), "fee": "0", "change": "0",
        "balance": balance.to_string(), "earnings": earnings.to_string(), "recipient": address,
        "transaction": hex(tx.as_slice()),
    }))
}

#[cfg(test)]
#[path = "reward_tests.rs"]
mod tests;
