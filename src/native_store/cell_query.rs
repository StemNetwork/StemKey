//! Read-only wallet discovery over a committed RocksDB view.

use std::{
    collections::BTreeSet,
    path::Path,
    sync::Arc,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use ckb_db::internal::{DB, DBRawIterator, Options, ReadOnlyDB, ReadOptions, Snapshot, prelude::*};
use ckb_types::{
    core::ScriptHashType,
    packed::{Byte32, OutPoint, Script},
    prelude::*,
};
use stem_ledger::{
    LiveCell,
    block::Header,
    patricia::{Key, Namespace},
    record,
};

use super::{STATE_RECORD, Store, TIP, state_key};

#[path = "../../contracts/src/capped_token_wire.rs"]
#[allow(dead_code)]
mod capped;
#[path = "../../contracts/src/collectible_wire.rs"]
#[allow(dead_code)]
mod collectible;

pub enum ScriptQuery {
    Lock(Byte32),
    Type(Byte32),
}

pub(crate) enum WalletFilter {
    Plain,
    Asset(Byte32),
    Spore(Byte32),
    All,
}

impl WalletFilter {
    fn matches(&self, record: &LiveCell) -> bool {
        let data = record.cell.data();
        let count = record.cell.type_scripts().len();
        let unique_type =
            |hash: &Byte32| count == 1 && record.cell.type_scripts().next().is_some_and(|kind| kind.calc_script_hash() == *hash);
        match self {
            Self::All => true,
            Self::Plain => count == 0 && data.is_empty(),
            Self::Asset(hash) => {
                (count == 0 && data.is_empty()) || (data.len() == stem_bridge_wire::AMOUNT_SIZE && unique_type(hash))
            }
            Self::Spore(hash) => {
                !data.is_empty() && data.len() <= stem_bridge_wire::spore::MAX_CELL_SPORE_DATA && unique_type(hash)
            }
        }
    }
}

pub(crate) struct WalletReader {
    db: Arc<DB>,
    network: Byte32,
    genesis: Byte32,
    transaction_limit: u32,
    activity: bool,
}

impl WalletReader {
    fn check_network(&self, identity: &[u8]) -> Result<()> {
        ensure!(
            identity[..32] == *self.network.as_slice() && identity[32..] == *self.genesis.as_slice(),
            "Wallet query belongs to another STEM network"
        );
        Ok(())
    }

    pub(crate) fn cells(&self, request: &[u8]) -> Result<serde_json::Value> {
        let (&mode, key) = request.split_first().context("Missing wallet Cell filter")?;
        let (identity, query) = key.split_at_checked(64).context("Missing wallet Cell network")?;
        self.check_network(identity)?;
        let (lock, asset) = query.split_at_checked(32).context("Missing wallet Cell Lock hash")?;
        if matches!(mode, 3 | 4) {
            let linked = if mode == 3 { capped_link } else { collectible_link };
            return read_asset_snapshot(&self.db.snapshot(), Byte32::from_slice(lock)?, Byte32::from_slice(asset)?, linked);
        }
        let filter = match (mode, asset.len()) {
            (0, 0) => WalletFilter::Plain,
            (1, 32) => WalletFilter::Asset(Byte32::from_slice(asset)?),
            (2, 32) => WalletFilter::Spore(Byte32::from_slice(asset)?),
            (5, 0) => WalletFilter::All,
            _ => anyhow::bail!("Invalid wallet Cell filter"),
        };
        read_wallet_snapshot(&self.db.snapshot(), Byte32::from_slice(lock)?, &filter)
    }

    pub(crate) fn execution(&self, request: &[u8]) -> Result<serde_json::Value> {
        let (identity, query) = request.split_at_checked(64).context("Missing wallet execution network")?;
        self.check_network(identity)?;
        super::wallet_execution::locate(&self.db.snapshot(), &self.network, self.transaction_limit, query)
    }

    pub(crate) fn activity(&self, request: &[u8]) -> Result<serde_json::Value> {
        ensure!(self.activity, "Wallet activity requires a STEM archive replica");
        let (identity, query) = request.split_at_checked(64).context("Missing wallet activity network")?;
        self.check_network(identity)?;
        super::wallet_history::page(&self.db.snapshot(), query)
    }
}

pub(super) fn read_wallet_snapshot(snapshot: &Snapshot<'_>, lock: Byte32, filter: &WalletFilter) -> Result<serde_json::Value> {
    let header = Header::decode(&snapshot.get(TIP)?.context("Missing wallet Cell snapshot tip")?)?;
    let mut options = ReadOptions::default();
    // A wallet scan should not evict the database's hot consensus blocks.
    options.fill_cache(false);
    let cells = scan_wallet(snapshot.get_raw_iter(&options), |record| record.cell.lock().calc_script_hash() == lock && filter.matches(record))?;
    Ok(serde_json::json!({"height": header.context.height, "cells": cells}))
}

fn scan_wallet(mut iterator: DBRawIterator<'_>, mut matches: impl FnMut(&LiveCell) -> bool) -> Result<Vec<String>> {
    let start = state_key(STATE_RECORD, Namespace::Cells, &[0; 32]);
    iterator.seek(&start);
    let mut cells = Vec::new();
    let mut returned = 0;
    let started = Instant::now();
    let mut scanned = 0;
    while iterator.key().is_some_and(|key| key.starts_with(&start[..2])) {
        ensure!(scanned < 1_000_000 && started.elapsed() < Duration::from_secs(4), "Wallet Cell scan exceeded the node limit");
        let raw = iterator.value().context("Missing wallet Cell record")?;
        let (_, record) = record::decode_cell(raw)?;
        if matches(&record) {
            ensure!(cells.len() < 4096, "STEM wallet has more than 4,096 live Cells");
            returned += raw.len();
            ensure!(returned <= 4 * 1024 * 1024, "Wallet Cell snapshot exceeds 4 MiB");
            cells.push(hex::encode(raw));
        }
        scanned += 1;
        iterator.next();
    }
    Ok(cells)
}

fn program_type(record: &LiveCell, code: &Byte32) -> Option<Script> {
    let mut types = record.cell.type_scripts();
    if types.len() != 1 { return None; }
    let script = types.next()?;
    (script.code_hash() == *code && u8::from(script.hash_type()) == ScriptHashType::Data as u8).then_some(script)
}

fn capped_link(script: &Script) -> Option<Option<Script>> {
    let args = script.args().raw_data();
    let (role, seed) = capped::identity(&args)?;
    Some((role == capped::HOLDING).then(|| {
        script.clone().as_builder().args(capped::arguments(capped::CONTROLLER, seed).as_slice().pack()).build()
    }))
}

fn collectible_link(script: &Script) -> Option<Option<Script>> {
    let args = script.args().raw_data();
    let (role, editor, seed) = collectible::identity(&args)?;
    let other = if role == collectible::TITLE { collectible::CONTENT } else { collectible::TITLE };
    Some(Some(script.clone().as_builder().args(collectible::arguments(other, editor, seed).as_slice().pack()).build()))
}

fn read_asset_snapshot(snapshot: &Snapshot<'_>, lock: Byte32, code: Byte32,
    link: fn(&Script) -> Option<Option<Script>>) -> Result<serde_json::Value> {
    let header = Header::decode(&snapshot.get(TIP)?.context("Missing wallet Cell snapshot tip")?)?;
    let mut options = ReadOptions::default();
    options.fill_cache(false);
    let mut needed = BTreeSet::new();
    let mut present = BTreeSet::new();
    let mut cells = scan_wallet(snapshot.get_raw_iter(&options), |record| {
        if record.cell.lock().calc_script_hash() != lock { return false; }
        let Some(script) = program_type(record, &code) else { return WalletFilter::Plain.matches(record); };
        let Some(counterpart) = link(&script) else { return false; };
        present.insert(script.calc_script_hash());
        if let Some(counterpart) = counterpart {
            needed.insert(counterpart.calc_script_hash());
        }
        true
    })?;
    needed.retain(|hash| !present.contains(hash));
    if !needed.is_empty() {
        cells.extend(scan_wallet(snapshot.get_raw_iter(&options), |record| {
            program_type(record, &code).is_some_and(|script| needed.contains(&script.calc_script_hash()))
        })?);
    }
    ensure!(cells.len() <= 4096 && cells.iter().map(String::len).sum::<usize>() <= 8 * 1024 * 1024, "Wallet Cell snapshot exceeds its limit");
    Ok(serde_json::json!({"height": header.context.height, "cells": cells}))
}

pub struct CellPage {
    pub header: Header,
    pub cells: Vec<(OutPoint, LiveCell)>,
    pub next: Option<Key>,
}

pub fn find_cells(database: &Path, query: &ScriptQuery, after: Option<Key>, limit: usize, height: Option<u64>) -> Result<CellPage> {
    let db = ReadOnlyDB::open(&Options::default(), database)?;
    let tip = Header::decode(&db.get(TIP)?.context("missing Stem database tip")?)?;
    scan(db.get_raw_iter(&Default::default()), tip, query, after, limit, height, None)
}

impl Store {
    pub(crate) fn wallet_reader(&self) -> WalletReader {
        WalletReader { db: self.db.clone(), network: self.network().clone(), genesis: self.genesis_id.clone(),
            transaction_limit: self.limits.transaction_count, activity: matches!(self.retention, super::Retention::Archive) }
    }

    pub(crate) fn wallet_cells(&self, lock: Byte32, filter: WalletFilter, after: Option<Key>, height: u64) -> Result<CellPage> {
        let snapshot = self.db.snapshot();
        let tip = Header::decode(&snapshot.get(TIP)?.context("missing Stem database tip")?)?;
        scan(snapshot.get_raw_iter(&Default::default()), tip, &ScriptQuery::Lock(lock), after, 128, Some(height), Some(filter))
    }

    pub(crate) fn wallet_network(&self) -> serde_json::Value {
        serde_json::json!({
            "network": format!("0x{}", hex::encode(self.network().as_slice())),
            "genesis": format!("0x{}", hex::encode(self.genesis_id.as_slice())),
            "wallet_cell_scan_v1": true,
            "wallet_capped_cells_v1": true,
            "wallet_collectible_cells_v1": true,
            "wallet_lock_snapshot_v1": true,
            "wallet_execution_scan_v1": true,
            "wallet_activity_v1": matches!(self.retention, super::Retention::Archive),
            "wallet_asset_activity_v1": matches!(self.retention, super::Retention::Archive),
            "wallet_asset_details_v1": matches!(self.retention, super::Retention::Archive),
            "bond_per_byte": self.capacity.bond_per_byte,
            "state_overhead": self.capacity.state_overhead,
            "stake_registry_id": self.staking.as_deref().map(|stake| format!("0x{}", hex::encode(stake.registry_id()))),
            "stake_rewards": self.staking.is_some() && self.fee_fund_policy().is_some(),
            "lineage_type": self.lineage.as_ref().map(|hash| format!("0x{}", hex::encode(hash.as_slice()))),
            "intercell_mailbox_code": self.wallet_mailbox_code().map(|hash| format!("0x{}", hex::encode(hash.as_slice()))),
            "bridge_wrapped_code": self.wallet_wrapped_code().map(|hash| format!("0x{}", hex::encode(hash.as_slice()))),
            "bridge_burn_code": self.wallet_burn_code().map(|hash| format!("0x{}", hex::encode(hash.as_slice()))),
        })
    }
}

fn scan(
    mut iterator: DBRawIterator<'_>,
    tip: Header,
    query: &ScriptQuery,
    after: Option<Key>,
    limit: usize,
    height: Option<u64>,
    wallet_filter: Option<WalletFilter>,
) -> Result<CellPage> {
    ensure!((1..=256).contains(&limit), "Cell page limit must be between 1 and 256");
    ensure!(after.is_none() || height.is_some(), "Cell pagination requires the prior page height");
    ensure!(height.is_none_or(|height| height == tip.context.height), "the Stem view advanced during Cell pagination");

    let start = state_key(STATE_RECORD, Namespace::Cells, &after.unwrap_or_default());
    iterator.seek(&start);
    if after.is_some() && iterator.key() == Some(start.as_slice()) {
        iterator.next();
    }
    let mut cells = Vec::new();
    let mut last = None;
    let mut scanned = 0;
    let mut returned = 0;
    while let Some(key) = iterator.key().filter(|key| key.starts_with(&start[..2])) {
        let raw = iterator.value().context("missing Live Cell at the current iterator position")?;
        let (point, record) = record::decode_cell(raw)?;
        let matches = match query {
            ScriptQuery::Lock(hash) => record.cell.lock().calc_script_hash() == *hash,
            ScriptQuery::Type(hash) => record.cell.type_scripts().any(|script| script.calc_script_hash() == *hash),
        };
        if matches && wallet_filter.as_ref().is_none_or(|filter| filter.matches(&record)) {
            if returned + raw.len() > 4 * 1024 * 1024 {
                break;
            }
            returned += raw.len();
            cells.push((point, record));
        }
        last = Some(key[2..].try_into()?);
        scanned += 1;
        iterator.next();
        if cells.len() == limit || scanned == if wallet_filter.is_some() { 512 } else { 4096 } {
            break;
        }
    }
    let next = last.filter(|_| iterator.key().is_some_and(|key| key.starts_with(&start[..2])));
    Ok(CellPage { header: tip, cells, next })
}
