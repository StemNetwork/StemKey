//! Public per-Lock activity from the cells an archive actually applied.

use std::collections::BTreeMap;

use anyhow::{Context, Result, ensure};
use ckb_db::internal::{ReadOptions, Snapshot, prelude::*};
use ckb_types::{packed::Byte32, prelude::*};
use serde_json::{Value, json};
use stem_ledger::{Cell, ResolvedTransaction, block::Header};

use super::{Batch, Store, TIP};

const COVERAGE: &[u8] = b"\0stem/wallet-activity-v1";
const ASSET_COVERAGE: &[u8] = b"\0stem/wallet-asset-activity-v1";
const DETAIL_COVERAGE: &[u8] = b"\0stem/wallet-asset-details-v1";
const CAPACITY_PREFIX: u8 = b'a';
const ASSET_PREFIX: u8 = b'A';
const DETAIL_PREFIX: u8 = b'Q';
const MAX_PAGE: usize = 24;
const MAX_DETAILS: usize = 16;
const MAX_LEGACY_TYPES: usize = 256;

#[derive(Default)]
struct CapacityChange {
    spent: u128,
    received: u128,
}

struct AssetSide {
    cells: u64,
    units: Option<u128>,
}

impl Default for AssetSide {
    fn default() -> Self {
        Self { cells: 0, units: Some(0) }
    }
}

impl AssetSide {
    fn merge(&mut self, other: Self) {
        self.cells += other.cells;
        self.units = self.units.zip(other.units).and_then(|(left, right)| left.checked_add(right));
    }

    fn observe(&mut self, cell: &Cell) {
        let data = cell.data();
        self.merge(Self { cells: 1, units: stem_bridge_wire::amount(&data) });
    }

    fn encode(&self, destination: &mut [u8]) {
        destination[..8].copy_from_slice(&self.cells.to_le_bytes());
        destination[8] = u8::from(self.units.is_some());
        destination[9..25].copy_from_slice(&self.units.unwrap_or_default().to_le_bytes());
    }
}

#[derive(Default)]
struct AssetChange {
    spent: AssetSide,
    received: AssetSide,
}

pub(super) struct Effects {
    id: Byte32,
    locks: BTreeMap<Byte32, CapacityChange>,
    assets: BTreeMap<(Byte32, Byte32), AssetChange>,
}

impl Effects {
    pub(super) fn from_transaction<'a>(id: Byte32, resolved: &ResolvedTransaction, outputs: impl Iterator<Item = &'a Cell>) -> Self {
        let mut effects = Self { id, locks: BTreeMap::new(), assets: BTreeMap::new() };
        for input in resolved.inputs() {
            effects.observe(&input.cell, false);
        }
        for output in outputs {
            effects.observe(output, true);
        }
        effects
    }

    fn observe(&mut self, cell: &Cell, receiving: bool) {
        let lock = cell.lock().calc_script_hash();
        let balance = self.locks.entry(lock.clone()).or_default();
        *if receiving { &mut balance.received } else { &mut balance.spent } += u128::from(cell.capacity());
        // The wallet's xUDT and Spore profiles recognize one exact Type per Cell.
        let mut types = cell.type_scripts();
        if types.len() == 1 {
            let ty = types.next().expect("one Cell Type").calc_script_hash();
            let change = self.assets.entry((lock, ty)).or_default();
            let side = if receiving { &mut change.received } else { &mut change.spent };
            side.observe(cell);
        }
    }

    pub(super) fn merge(id: Byte32, members: impl Iterator<Item = Self>) -> Self {
        let mut effects = Self { id, locks: BTreeMap::new(), assets: BTreeMap::new() };
        for member in members {
            for (lock, change) in member.locks {
                let total = effects.locks.entry(lock).or_default();
                total.spent += change.spent;
                total.received += change.received;
            }
            for (scope, change) in member.assets {
                let total = effects.assets.entry(scope).or_default();
                total.spent.merge(change.spent);
                total.received.merge(change.received);
            }
        }
        effects
    }
}

fn position(height: u64, id: &[u8]) -> [u8; 40] {
    let mut bytes = [0; 40];
    bytes[..8].copy_from_slice(&(!height).to_be_bytes());
    bytes[8..].copy_from_slice(id);
    bytes
}

fn height_at(position: &[u8]) -> u64 {
    !u64::from_be_bytes(position[..8].try_into().expect("wallet activity position"))
}

fn key(lock: &[u8], position: &[u8; 40]) -> [u8; 73] {
    let mut key = [0; 73];
    key[0] = CAPACITY_PREFIX;
    key[1..33].copy_from_slice(lock);
    key[33..].copy_from_slice(position);
    key
}

fn detail_key(lock: &[u8], position: &[u8; 40]) -> [u8; 73] {
    let mut result = key(lock, position);
    result[0] = DETAIL_PREFIX;
    result
}

fn asset_key(lock: &[u8], ty: &[u8], position: &[u8; 40]) -> [u8; 105] {
    let mut key = [0; 105];
    key[0] = ASSET_PREFIX;
    key[1..33].copy_from_slice(lock);
    key[33..65].copy_from_slice(ty);
    key[65..].copy_from_slice(position);
    key
}

fn coverage(bytes: &[u8]) -> Result<(u64, u64)> {
    let (first, last): (&[u8; 8], &[u8]) = bytes.split_first_chunk().context("Invalid wallet activity coverage")?;
    let last = u64::from_le_bytes(last.try_into()?);
    let first = u64::from_le_bytes(*first);
    ensure!(first > 0 && first <= last, "Invalid wallet activity height range");
    Ok((first, last))
}

pub(super) fn write(store: &Store, batch: &mut Batch, header: &Header, effects: Vec<Effects>) -> Result<()> {
    let height = header.context.height;
    for marker in [COVERAGE, ASSET_COVERAGE, DETAIL_COVERAGE] {
        let prior = store.read(marker)?.map(|value| coverage(value.as_ref())).transpose()?;
        let first = prior.filter(|&(_, last)| last == store.tip().context.height).map_or(height, |(first, _)| first);
        batch.put_owned(marker, [first.to_le_bytes(), height.to_le_bytes()].concat());
    }
    write_effects(batch, header, effects)
}

fn write_effects(batch: &mut Batch, header: &Header, effects: Vec<Effects>) -> Result<()> {
    let height = header.context.height;
    for effect in effects {
        let at = position(height, effect.id.as_slice());
        for (lock, change) in effect.locks {
            let mut value = [0u8; 40];
            value[..16].copy_from_slice(&change.spent.to_le_bytes());
            value[16..32].copy_from_slice(&change.received.to_le_bytes());
            value[32..].copy_from_slice(&header.context.timestamp_ms.to_le_bytes());
            batch.put(key(lock.as_slice(), &at), value);
        }
        let mut details = BTreeMap::<Byte32, (u32, Vec<u8>)>::new();
        for ((lock, ty), change) in effect.assets {
            let mut value = [0u8; 58];
            change.spent.encode(&mut value[..25]);
            change.received.encode(&mut value[25..50]);
            value[50..].copy_from_slice(&header.context.timestamp_ms.to_le_bytes());
            batch.put(asset_key(lock.as_slice(), ty.as_slice(), &at), value);
            let (count, keys) = details.entry(lock).or_default();
            *count = count.checked_add(1).context("Too many transaction asset types")?;
            if *count as usize <= MAX_DETAILS {
                keys.extend_from_slice(ty.as_slice());
            }
        }
        for (lock, (count, keys)) in details {
            batch.put_owned(detail_key(lock.as_slice(), &at), [&count.to_le_bytes()[..], &keys].concat());
        }
    }
    Ok(())
}

pub(super) fn page(snapshot: &Snapshot<'_>, query: &[u8]) -> Result<Value> {
    if query.len() == 72 {
        return asset_details(snapshot, query);
    }
    ensure!(matches!(query.len(), 41 | 74 | 81 | 114), "Invalid wallet activity query length");
    let lock = &query[..32];
    let through = u64::from_le_bytes(query[32..40].try_into()?);
    let limit = usize::from(query[40]);
    ensure!((1..=MAX_PAGE).contains(&limit), "Invalid wallet activity page size");
    let remainder = &query[41..];
    let (selection, tail) = if matches!(remainder.len(), 33 | 73) {
        let (asset, tail) = remainder.split_at(33);
        ensure!(matches!(asset[0], 1 | 2), "Invalid wallet asset activity units");
        (Some((asset[0], &asset[1..])), tail)
    } else {
        (None, remainder)
    };
    let after: Option<&[u8; 40]> = (!tail.is_empty()).then(|| tail.try_into()).transpose()?;
    let tip = Header::decode(&snapshot.get(TIP)?.context("Missing wallet activity tip")?)?.context.height;
    ensure!(through <= tip, "Wallet activity has not reached the requested height");
    let marker = if selection.is_some() { ASSET_COVERAGE } else { COVERAGE };
    let Some(data) = snapshot.get(marker)? else {
        return Ok(json!({"first": null, "through": through, "entries": [], "next": null}));
    };
    let (first, last) = coverage(&data)?;
    ensure!(last == tip, "Wallet activity is still catching up");
    if let Some(after) = after {
        ensure!((first..=through).contains(&height_at(after)), "Invalid wallet activity cursor");
    }
    if through < first {
        return Ok(json!({"first": null, "through": through, "entries": [], "next": null}));
    }
    let at = after.copied().unwrap_or_else(|| position(through, &[0; 32]));
    let start = match selection {
        Some((_, ty)) => asset_key(lock, ty, &at).to_vec(),
        None => key(lock, &at).to_vec(),
    };
    let prefix = start.len() - at.len();
    let mut options = ReadOptions::default();
    options.fill_cache(false);
    let mut iterator = snapshot.get_raw_iter(&options);
    iterator.seek(&start);
    if after.is_some() && iterator.key() == Some(start.as_slice()) {
        iterator.next();
    }
    let mut entries = Vec::with_capacity(limit);
    let mut last_position = None;
    let mut next = None;
    while let Some(found) = iterator.key().filter(|found| found.starts_with(&start[..prefix])) {
        ensure!(found.len() == start.len(), "Invalid wallet activity key");
        let at = &found[prefix..];
        let height = height_at(at);
        if height < first {
            break;
        }
        if entries.len() == limit {
            next = last_position.map(hex::encode);
            break;
        }
        let value = iterator.value().context("Missing wallet activity value")?;
        let id = format!("0x{}", hex::encode(&at[8..]));
        entries.push(match selection {
            Some((units, _)) => asset_row(id, height, value, units)?,
            None => {
                ensure!(value.len() == 40, "Invalid wallet activity value");
                json!({
                    "id": id, "height": height,
                    "spent": u128::from_le_bytes(value[..16].try_into()?).to_string(),
                    "received": u128::from_le_bytes(value[16..32].try_into()?).to_string(),
                    "timestamp_ms": u64::from_le_bytes(value[32..].try_into()?),
                })
            }
        });
        last_position = Some(<[u8; 40]>::try_from(at)?);
        iterator.next();
    }
    Ok(json!({"first": first, "through": through, "entries": entries, "next": next}))
}

fn asset_details(snapshot: &Snapshot<'_>, query: &[u8]) -> Result<Value> {
    let lock = &query[..32];
    let height = u64::from_le_bytes(query[32..40].try_into()?);
    let hash = &query[40..];
    let id = format!("0x{}", hex::encode(hash));
    let tip = Header::decode(&snapshot.get(TIP)?.context("Missing wallet activity tip")?)?.context.height;
    ensure!(height <= tip, "Wallet activity has not reached the requested height");
    let unavailable = || json!({"id": id, "height": height, "covered": false, "touched": false, "assets": [], "more": 0});
    let in_range = |marker: &[u8]| -> Result<bool> {
        let Some(bytes) = snapshot.get(marker)? else { return Ok(false) };
        let (first, last) = coverage(&bytes)?;
        ensure!(last == tip, "Wallet asset details are still catching up");
        Ok(height >= first)
    };
    let indexed = in_range(DETAIL_COVERAGE)?;
    if !indexed && !in_range(ASSET_COVERAGE)? {
        return Ok(unavailable());
    }
    let at = position(height, hash);
    let Some(capacity) = snapshot.get(key(lock, &at))? else {
        return Ok(json!({"id": id, "height": height, "covered": true, "touched": false, "assets": [], "more": 0}));
    };
    ensure!(capacity.len() == 40, "Invalid wallet activity value");
    let capacity = json!({
        "spent": u128::from_le_bytes(capacity[..16].try_into()?).to_string(),
        "received": u128::from_le_bytes(capacity[16..32].try_into()?).to_string(),
    });
    let (count, types) = if indexed {
        if let Some(index) = snapshot.get(detail_key(lock, &at))? {
            let (count, keys) = index.split_first_chunk::<4>().context("Invalid transaction asset index")?;
            let count = u32::from_le_bytes(*count) as usize;
            ensure!(keys.len() == count.min(MAX_DETAILS) * 32, "Invalid transaction asset index length");
            (count, keys.to_vec())
        } else {
            (0, Vec::new())
        }
    } else if let Some(types) = legacy_asset_types(snapshot, lock, &at)? {
        types
    } else {
        return Ok(unavailable());
    };
    let more = count - types.len() / 32;
    let rows = types.chunks_exact(32).map(|ty| -> Result<Value> {
            let value = snapshot.get(asset_key(lock, ty, &at))?.context("Missing transaction asset effect")?;
            ensure!(value.len() == 58, "Invalid transaction asset effect");
            let side = |bytes: &[u8]| -> Result<(u64, Option<String>)> {
                let cells = u64::from_le_bytes(bytes[..8].try_into()?);
                let units = match bytes[8] {
                    0 => None,
                    1 => Some(u128::from_le_bytes(bytes[9..25].try_into()?).to_string()),
                    _ => anyhow::bail!("Invalid transaction asset amount"),
                };
                Ok((cells, units))
            };
            let (inputs, spent) = side(&value[..25])?;
            let (outputs, received) = side(&value[25..50])?;
            Ok(json!({"type": format!("0x{}", hex::encode(ty)), "inputs": inputs, "outputs": outputs,
                "spent": spent, "received": received}))
    }).collect::<Result<Vec<_>>>()?;
    Ok(json!({"id": id, "height": height, "covered": true, "touched": true,
        "capacity": capacity, "assets": rows, "more": more}))
}

// The older asset index orders each address's history by Type. Seek over
// entire Type ranges and probe only the requested transaction in each range.
fn legacy_asset_types(snapshot: &Snapshot<'_>, lock: &[u8], at: &[u8; 40]) -> Result<Option<(usize, Vec<u8>)>> {
    let prefix = [&[ASSET_PREFIX][..], lock].concat();
    let mut options = ReadOptions::default();
    options.fill_cache(false);
    let mut iter = snapshot.get_raw_iter(&options);
    iter.seek(&prefix);
    let mut types = Vec::new();
    let mut count = 0;
    for _ in 0..MAX_LEGACY_TYPES {
        let Some(key) = iter.key().filter(|key| key.starts_with(&prefix)) else { return Ok(Some((count, types))) };
        ensure!(key.len() == 105, "Invalid wallet asset index key");
        let mut ty: [u8; 32] = key[33..65].try_into()?;
        if snapshot.get(asset_key(lock, &ty, at))?.is_some() {
            count += 1;
            if count <= MAX_DETAILS {
                types.extend_from_slice(&ty);
            }
        }
        let Some(last) = ty.iter().rposition(|byte| *byte != u8::MAX) else { return Ok(Some((count, types))) };
        ty[last] += 1;
        ty[last + 1..].fill(0);
        iter.seek(&[&prefix[..], &ty].concat());
    }
    Ok(if iter.key().is_some_and(|key| key.starts_with(&prefix)) { None } else { Some((count, types)) })
}

fn asset_row(id: String, height: u64, value: &[u8], units: u8) -> Result<Value> {
    ensure!(value.len() == 58, "Invalid wallet asset activity value");
    let side = |data: &[u8]| -> Result<(bool, Option<String>)> {
        let cells = u64::from_le_bytes(data[..8].try_into()?);
        let amount = match (units, data[8]) {
            (2, _) => Some(cells.to_string()),
            (1, 1) => Some(u128::from_le_bytes(data[9..25].try_into()?).to_string()),
            (1, 0) => None,
            _ => anyhow::bail!("Invalid wallet asset activity amount"),
        };
        Ok((cells > 0, amount))
    };
    let (has_input, spent) = side(&value[..25])?;
    let (has_output, received) = side(&value[25..50])?;
    Ok(json!({"id": id, "height": height, "spent": spent, "received": received, "has_input": has_input,
        "has_output": has_output, "timestamp_ms": u64::from_le_bytes(value[50..].try_into()?) }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use ckb_db::internal::{DB, Options};
    use stem_ledger::block::{HeaderContext, StateCommitment};

    #[test]
    fn wallet_asset_activity_preserves_exact_units_and_cell_counts() -> Result<()> {
        let mut spent = AssetSide { cells: 1, units: Some(u128::MAX - 1) };
        spent.merge(AssetSide { cells: 1, units: Some(1) });
        let received = AssetSide { cells: 1, units: Some(42) };
        let mut encoded = [0; 58];
        spent.encode(&mut encoded[..25]);
        received.encode(&mut encoded[25..50]);
        encoded[50..].copy_from_slice(&13u64.to_le_bytes());
        let amount = asset_row("tx".into(), 4, &encoded, 1)?;
        assert_eq!(amount["spent"], u128::MAX.to_string());
        assert_eq!(amount["received"], "42");
        assert_eq!(amount["timestamp_ms"], 13);
        assert_eq!(amount["has_input"], true);
        let count = asset_row("tx".into(), 4, &encoded, 2)?;
        assert_eq!(count["spent"], "2");
        assert_eq!(count["received"], "1");

        spent.merge(AssetSide { cells: 1, units: Some(1) });
        spent.encode(&mut encoded[..25]);
        assert!(asset_row("tx".into(), 4, &encoded, 1)?["spent"].is_null());
        assert_eq!(asset_row("tx".into(), 4, &encoded, 2)?["spent"], "3");
        Ok(())
    }

    #[test]
    fn wallet_asset_activity_keys_isolate_locks_and_types_from_capacity() {
        let at = position(17, &[6; 32]);
        let base = asset_key(&[2; 32], &[4; 32], &at);
        assert_ne!(base, asset_key(&[3; 32], &[4; 32], &at));
        assert_ne!(base, asset_key(&[2; 32], &[5; 32], &at));
        assert!(!base.starts_with(&key(&[2; 32], &at)[..33]));
        assert!(asset_key(&[2; 32], &[4; 32], &position(18, &[6; 32])) < base);
    }

    #[test]
    fn wallet_asset_activity_details_round_trip_from_written_effects() -> Result<()> {
        use ckb_types::{bytes::Bytes, packed::Script};

        let home = tempfile::tempdir()?;
        let mut options = Options::default();
        options.create_if_missing(true);
        let db = DB::open(&options, home.path())?;
        let tip = Header {
            context: HeaderContext { height: 5, timestamp_ms: 120, parent: Byte32::default(), transaction_root: Byte32::default() },
            state: StateCommitment { cell_root: Byte32::default(), system_root: Byte32::default(), history_root: Byte32::default() },
            receipt_root: Byte32::default(),
        };
        let lock = Script::new_builder().code_hash([3u8; 32]).build();
        let token = Script::new_builder().code_hash([4u8; 32]).build();
        let object = Script::new_builder().code_hash([5u8; 32]).build();
        let id: Byte32 = [9u8; 32].pack();
        let mut effects = Effects { id: id.clone(), locks: BTreeMap::new(), assets: BTreeMap::new() };
        let cell = |ty, data: Bytes| Cell::new(50_000_000_000, lock.clone(), vec![ty], data);
        effects.observe(&cell(token.clone(), Bytes::copy_from_slice(&375u128.to_le_bytes()))?, false);
        effects.observe(&cell(token.clone(), Bytes::copy_from_slice(&125u128.to_le_bytes()))?, true);
        effects.observe(&cell(object.clone(), Bytes::from_static(b"artwork"))?, true);
        let mut batch = Batch::default();
        write_effects(&mut batch, &tip, vec![effects])?;
        db.put(TIP, tip.encode())?;
        db.put(DETAIL_COVERAGE, [5u64.to_le_bytes(), 5u64.to_le_bytes()].concat())?;
        for (key, value) in batch.writes {
            db.put(key, value.context("Missing stored effect")?)?;
        }
        let display_hash = |hash: Byte32| format!("0x{}", hex::encode(hash.as_slice()));
        let result = stem_wallet_android::with_test_transport(
            move |kind, body| {
                assert_eq!(kind, 29);
                assert_eq!(&body[..64], &[&[1; 32][..], &[2; 32]].concat());
                page(&db.snapshot(), &body[64..])
            },
            || stem_wallet_android::request("stem_wallet_asset_details", json!({
                "profile": { "stem": { "network": hex::encode([1; 32]), "genesis": hex::encode([2; 32]) } },
                "id": display_hash(id), "height": 5, "lock": display_hash(lock.calc_script_hash()),
            }), &[]),
        )?;
        assert_eq!(result["covered"], true);
        assert_eq!(result["touched"], true);
        assert_eq!(result["more"], 0);
        assert_eq!(result["capacity"], json!({"spent": "50000000000", "received": "100000000000"}));
        let rows = result["assets"].as_array().context("Missing asset rows")?;
        assert_eq!(rows.len(), 2);
        let find = |ty: &Script| rows.iter().find(|asset| asset["type"] == display_hash(ty.calc_script_hash())).unwrap();
        assert_eq!(find(&token)["spent"], "375");
        assert_eq!(find(&token)["received"], "125");
        let collectible = find(&object);
        assert_eq!(collectible["outputs"], 1);
        assert!(collectible["received"].is_null());
        Ok(())
    }

    #[test]
    fn wallet_asset_activity_pages_one_scope_and_reports_its_upgrade_boundary() -> Result<()> {
        let home = tempfile::tempdir()?;
        let mut options = Options::default();
        options.create_if_missing(true);
        let db = DB::open(&options, home.path())?;
        let tip = Header {
            context: HeaderContext { height: 12, timestamp_ms: 120, parent: Byte32::default(), transaction_root: Byte32::default() },
            state: StateCommitment { cell_root: Byte32::default(), system_root: Byte32::default(), history_root: Byte32::default() },
            receipt_root: Byte32::default(),
        };
        db.put(TIP, tip.encode())?;
        let window = |first: u64| [first.to_le_bytes(), 12u64.to_le_bytes()].concat();
        db.put(COVERAGE, window(1))?;
        db.put(ASSET_COVERAGE, window(3))?;
        db.put(DETAIL_COVERAGE, window(8))?;
        let lock = [7; 32];
        let ty = [8; 32];
        let mut encoded = [0; 58];
        AssetSide::default().encode(&mut encoded[..25]);
        AssetSide { cells: 1, units: Some(23) }.encode(&mut encoded[25..50]);
        for height in [2u64, 9, 11] {
            db.put(asset_key(&lock, &ty, &position(height, &[height as u8; 32])), encoded)?;
        }
        db.put(asset_key(&lock, &[9; 32], &position(12, &[3; 32])), encoded)?;
        db.put(asset_key(&[6; 32], &ty, &position(12, &[2; 32])), encoded)?;
        db.put(key(&lock, &position(2, &[1; 32])), [0; 40])?;
        let legacy = position(6, &[17; 32]);
        db.put(key(&lock, &legacy), [0; 40])?;
        db.put(asset_key(&lock, &[249; 32], &legacy), encoded)?;
        let tx = position(11, &[11; 32]);
        db.put(key(&lock, &tx), [0; 40])?;
        let mut details = 18u32.to_le_bytes().to_vec();
        for tag in 8..24 {
            let ty = [tag; 32];
            details.extend_from_slice(&ty);
            db.put(asset_key(&lock, &ty, &tx), encoded)?;
        }
        db.put(detail_key(&lock, &tx), details)?;

        let reader = |query: &[u8]| page(&db.snapshot(), query);
        let query = |through: u64| [&lock[..], &through.to_le_bytes(), &[1, 1], &ty].concat();
        let before = reader(&query(2))?;
        assert!(before["first"].is_null() && before["entries"].as_array().unwrap().is_empty());

        let initial = reader(&query(12))?;
        assert_eq!(initial["first"], 3);
        assert_eq!(initial["entries"][0]["height"], 11);
        let cursor = hex::decode(initial["next"].as_str().context("missing cursor")?)?;
        let older = reader(&[query(12), cursor].concat())?;
        assert_eq!(older["entries"][0]["height"], 9);
        assert!(older["next"].is_null());
        let capacity = reader(&[&lock[..], &2u64.to_le_bytes(), &[1]].concat())?;
        assert_eq!(capacity["first"], 1);
        assert_eq!(capacity["entries"][0]["height"], 2);
        let details = reader(&[&lock[..], &11u64.to_le_bytes(), &[11; 32]].concat())?;
        assert_eq!(details["covered"], true);
        assert_eq!(details["more"], 2);
        assert_eq!(details["assets"].as_array().unwrap().len(), 16);
        assert_eq!(details["assets"][0]["type"], format!("0x{}", hex::encode(ty)));
        assert_eq!(details["assets"][0]["received"], "23");
        assert_eq!(details["assets"][0]["outputs"], 1);
        let legacy = reader(&[&lock[..], &6u64.to_le_bytes(), &[17; 32]].concat())?;
        assert_eq!(legacy["covered"], true);
        assert_eq!(legacy["assets"].as_array().unwrap().len(), 1);
        assert_eq!(legacy["assets"][0]["type"], format!("0x{}", hex::encode([249; 32])));
        assert_eq!(reader(&[&lock[..], &2u64.to_le_bytes(), &[1; 32]].concat())?["covered"], false);
        let unrelated = reader(&[&[6; 32][..], &11u64.to_le_bytes(), &[11; 32]].concat())?;
        assert_eq!(unrelated["touched"], false);
        assert!(unrelated["assets"].as_array().unwrap().is_empty());
        Ok(())
    }
}
