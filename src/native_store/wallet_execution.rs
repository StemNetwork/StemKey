//! Wallet execution discovery over one committed snapshot. Locations are hints.

use std::{
    collections::BTreeSet,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use ckb_db::internal::{ReadOptions, Snapshot, prelude::*};
use ckb_types::{packed::Byte32, prelude::*};
use serde_json::{Value, json};
use stem_ledger::{Transaction, block::Header};

use super::{EXECUTION, TIP, index_key, take_record, take_u32};

const MAX_BLOCKS: u64 = 256;
const MAX_LOOKUP_IDS: usize = 16;
const MAX_SCAN_BYTES: usize = 32 * 1024 * 1024;
const MAX_SCAN_TIME: Duration = Duration::from_secs(4);

pub(super) fn locate(snapshot: &Snapshot<'_>, network: &Byte32, transaction_limit: u32, query: &[u8]) -> Result<Value> {
    let (range, ids) = query.split_first_chunk::<16>().context("Missing wallet execution range")?;
    let from = u64::from_le_bytes(range[..8].try_into()?);
    let through = u64::from_le_bytes(range[8..].try_into()?);
    ensure!(from > 0 && from <= through, "Invalid wallet execution range");
    ensure!(
        ids.len().is_multiple_of(32) && (1..=MAX_LOOKUP_IDS).contains(&(ids.len() / 32)),
        "Invalid wallet transaction ID count"
    );
    let mut wanted = ids.as_chunks::<32>().0.iter().copied().collect::<BTreeSet<_>>();
    ensure!(wanted.len() == ids.len() / 32, "Duplicate wallet transaction ID");

    let tip = Header::decode(&snapshot.get(TIP)?.context("Missing wallet execution snapshot tip")?)?.context.height;
    let last = through.min(from.saturating_add(MAX_BLOCKS - 1)).min(tip);
    if last < from {
        return Ok(json!({"height": tip, "scanned_through": null, "positions": []}));
    }
    let mut options = ReadOptions::default();
    options.fill_cache(false);
    let started = Instant::now();
    let mut bytes: usize = 0;
    let mut scanned_through = from - 1;
    let mut positions = vec![];
    for height in from..=last {
        if height != from && started.elapsed() >= MAX_SCAN_TIME {
            break;
        }
        if let Some(block) = snapshot.get_opt(index_key(EXECUTION, &height.to_be_bytes()), &options)? {
            if bytes != 0 && bytes.saturating_add(block.len()) > MAX_SCAN_BYTES {
                break;
            }
            bytes += block.len();
            scan_block(network, transaction_limit, block.as_ref(), height, &mut wanted, &mut positions)?;
        }
        scanned_through = height;
        if wanted.is_empty() {
            break;
        }
    }
    Ok(json!({"height": tip, "scanned_through": scanned_through, "positions": positions}))
}

fn scan_block(
    network: &Byte32,
    transaction_limit: u32,
    mut block: &[u8],
    height: u64,
    wanted: &mut BTreeSet<[u8; 32]>,
    positions: &mut Vec<Value>,
) -> Result<()> {
    let count = take_u32(&mut block)?;
    ensure!(count <= transaction_limit, "Invalid execution item count");
    for index in 0..count {
        let tx = Transaction::from_slice(take_record(&mut block)?)?;
        let _receipt = take_record(&mut block)?;
        let id: [u8; 32] = tx.id(network).unpack();
        if wanted.remove(&id) {
            positions.push(json!({"id": format!("0x{}", hex::encode(id)), "height": height, "index": index}));
            if wanted.is_empty() {
                return Ok(());
            }
        }
    }
    ensure!(block.is_empty(), "Trailing block execution bytes");
    Ok(())
}
