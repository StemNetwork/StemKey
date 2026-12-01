use std::collections::{BTreeMap, BTreeSet};

use anyhow::{Context, Result, ensure};
use ckb_hash::blake2b_256;
use ckb_types::{packed::Script, prelude::*};
use secp256k1::{
    Message, Secp256k1,
    ecdsa::{RecoverableSignature, RecoveryId},
};
use serde::Deserialize;
use serde_json::{Value, json};
use stem_ledger::{ResolvedTransaction, ScriptGroupKind, Transaction};

use super::{MAX_WIRE_BYTES, PROTOCOL, Profile, hex, unhex};
use crate::account;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct Packet {
    protocol: String,
    chain: String,
    genesis: String,
    tx_id: String,
    pub(super) transaction: Value,
    signed_group: usize,
    signed_groups: Option<Vec<usize>>,
    broadcast: bool,
}

impl Packet {
    pub(super) fn saved(body: &Value, chain: &str, genesis: &str, tx_id: &str) -> Result<Option<Self>> {
        body.get("saved").filter(|value| !value.is_null()).map(|value| {
            let packet = Self::read(value, chain, genesis, tx_id)?;
            ensure!(packet.transaction == body["request"]["transaction"], "The saved transaction changed");
            Ok(packet)
        }).transpose()
    }

    pub(super) fn read(value: &Value, chain: &str, genesis: &str, tx_id: &str) -> Result<Self> {
        let packet = Self::deserialize(value).context("Invalid signed contract file")?;
        ensure!(
            packet.protocol == PROTOCOL && packet.chain == chain && packet.genesis == genesis && !packet.broadcast,
            "This signature file uses a different network or format"
        );
        ensure!(packet.tx_id == tx_id, "The signature file belongs to a different transaction");
        Ok(packet)
    }

    fn check_groups(&self, groups: &BTreeSet<usize>) -> Result<()> {
        ensure!(
            groups.contains(&self.signed_group)
                && self.signed_groups.as_ref().is_none_or(|indices| indices.iter().copied().eq(groups.iter().copied())),
            "Claimed Lock groups differ from the verified signatures"
        );
        Ok(())
    }
}

pub(super) fn standard_owner(script: &Script, lock: impl FnOnce([u8; 20]) -> Script) -> Option<[u8; 20]> {
    let args = script.args().raw_data().as_ref().try_into().ok()?;
    (lock(args) == *script).then_some(args)
}

pub(super) fn has_seal(seal: &[u8]) -> bool {
    !seal.is_empty() && seal != [0u8; 65]
}

pub(super) fn verify_seal(digest: [u8; 32], raw: &[u8], owner: [u8; 20]) -> Result<()> {
    let raw: &[u8; 65] = raw.try_into().context("Invalid standard Lock signature length")?;
    let signature = RecoverableSignature::from_compact(&raw[..64], RecoveryId::try_from(i32::from(raw[64]))?)?;
    let standard = signature.to_standard();
    let mut normalized = standard;
    normalized.normalize_s();
    ensure!(normalized == standard, "Invalid standard Lock signature");
    let public = Secp256k1::verification_only().recover_ecdsa(&Message::from_digest(digest), &signature)?;
    ensure!(blake2b_256(public.serialize())[..20] == owner, "Signature does not match its Lock group");
    Ok(())
}

impl Packet {
    pub(super) fn merged(
        &self,
        base: Option<&Self>,
        tx: Value,
        existing: &BTreeSet<usize>,
        contributed: &BTreeSet<usize>,
        addresses: &BTreeMap<usize, String>,
    ) -> Result<Value> {
        if let Some(base) = base {
            base.check_groups(existing)?;
        }
        self.check_groups(contributed)?;
        let groups: Vec<_> = existing.union(contributed).copied().collect();
        let added: Vec<_> =
            contributed.difference(existing).map(|index| json!({"index": index, "address": addresses[index]})).collect();
        Ok(json!({
            "added": added, "verified": groups.len(), "standard": addresses.len(),
            "result": {"protocol": PROTOCOL, "chain": self.chain, "genesis": self.genesis, "txId": self.tx_id,
                "transaction": tx, "signedGroup": base.unwrap_or(self).signed_group, "signedGroups": groups, "broadcast": false}
        }))
    }
}

pub(super) fn stem(body: &Value, profile: &Profile, resolved: &ResolvedTransaction, genesis: &str) -> Result<Value> {
    let tx = resolved.transaction();
    let tx_id = hex(tx.id(&profile.stem.network).as_slice());
    let base = Packet::saved(body, "stem", genesis, &tx_id)?;
    let packet = Packet::read(&body["imported"], "stem", genesis, &tx_id)?;
    let wire = packet.transaction.as_str().context("Missing STEM transaction")?;
    let raw = unhex(wire)?;
    ensure!(raw.len() <= MAX_WIRE_BYTES && hex(&raw) == wire, "Use canonical STEM transaction bytes within the wallet size limit");
    let other = Transaction::from_bytes(raw.into())?;
    ensure!(
        tx.with_witnesses(vec![])?.as_slice() == other.with_witnesses(vec![])?.as_slice(),
        "The signature file changes the transaction or its group messages"
    );
    let incoming: BTreeMap<_, _> = other.witnesses().map(|witness| (witness.group_index, witness)).collect();
    let mut witnesses: BTreeMap<_, _> = tx.witnesses().map(|witness| (witness.group_index, witness)).collect();
    let mut existing = BTreeSet::new();
    let mut contributed = BTreeSet::new();
    let mut addresses = BTreeMap::new();
    ensure!(incoming.keys().all(|index| usize::from(*index) < resolved.groups().len()), "Unknown witness Lock group");
    for (number, group) in resolved.groups().iter().enumerate() {
        let index = u16::try_from(number)?;
        let left = witnesses.get(&index);
        let right = incoming.get(&index);
        let owner = (group.kind == ScriptGroupKind::Lock)
            .then(|| standard_owner(&group.script, |args| account::stem_lock(&profile.stem.lock_code, args)))
            .flatten();
        let Some(owner) = owner else {
            ensure!(left == right, "The signature file changes a witness outside the standard Lock groups");
            continue;
        };
        addresses.insert(number, account::stem_address(&profile.stem.network, owner)?);
        ensure!(
            left.is_none_or(|w| w.proof_data.is_empty()) && right.is_none_or(|w| w.proof_data.is_empty()),
            "A standard Lock witness contains unexpected proof data"
        );
        let left = left.filter(|w| has_seal(&w.seal));
        let right = right.filter(|w| has_seal(&w.seal));
        if left.is_some() {
            existing.insert(number);
        }
        if right.is_some() {
            contributed.insert(number);
        }
        if let (Some(first), Some(second)) = (left, right) {
            ensure!(first.seal == second.seal, "The signature file has a conflicting Lock signature");
        }
        if let Some(witness) = left.or(right) {
            verify_seal(resolved.lock_digest(group).unpack(), &witness.seal, owner)?;
        }
        if left.is_none() {
            if let Some(witness) = right {
                witnesses.insert(index, witness.clone());
            }
        }
    }
    let combined = tx.with_witnesses(witnesses.into_values().collect())?;
    ensure!(combined.as_slice().len() <= MAX_WIRE_BYTES, "The merged transaction exceeds the wallet size limit");
    packet.merged(base.as_ref(), json!(hex(combined.as_slice())), &existing, &contributed, &addresses)
}
