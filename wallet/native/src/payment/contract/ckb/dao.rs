use std::collections::{BTreeMap, BTreeSet};

use anyhow::{Context, Result, ensure};
use ckb_types::{
    core::{Capacity, EpochNumberWithFraction as Epoch, HeaderView, ScriptHashType, TransactionView},
    packed::{self, Byte32, OutPoint, Script, WitnessArgs},
    prelude::*,
};
use serde_json::{Value, json};

use super::{Origin, ResolvedCell, SINCE_EPOCH, SINCE_VALUE};
use crate::account;

const LOCK_PERIOD: u64 = 180;
pub(super) const WITNESS_LIMIT: usize = 32 * 1024;

#[derive(Default)]
pub(super) struct Review {
    pub(super) actions: Vec<Value>,
    pub(super) compensation: BTreeMap<usize, u64>,
}

fn number(data: &[u8]) -> Result<u64> {
    Ok(u64::from_le_bytes(data.try_into().context("Invalid Nervos DAO Cell data")?))
}

fn minimum_epoch(deposit: Epoch, prepare: Epoch) -> Result<Epoch> {
    ensure!(
        deposit.is_well_formed() && prepare.is_well_formed() && deposit < prepare,
        "Invalid Nervos DAO deposit and preparation epochs"
    );
    let fraction_advanced = prepare.index() * deposit.length() > deposit.index() * prepare.length();
    let elapsed = prepare.number() - deposit.number() + u64::from(fraction_advanced);
    let number = deposit.number() + elapsed.div_ceil(LOCK_PERIOD) * LOCK_PERIOD;
    ensure!(number <= 0xff_ffff, "Nervos DAO unlock epoch overflow");
    Ok(Epoch::new(number, deposit.index(), deposit.length()))
}

fn maximum_claim(cell: &ResolvedCell, deposit: &HeaderView, prepare: &HeaderView) -> Result<u64> {
    let deposit_ar = u64::from_le_bytes(deposit.dao().as_slice()[8..16].try_into()?);
    let prepare_ar = u64::from_le_bytes(prepare.dao().as_slice()[8..16].try_into()?);
    ensure!(deposit_ar > 0 && prepare_ar >= deposit_ar, "Invalid Nervos DAO accumulated rates");
    let occupied = cell.output.occupied_capacity(Capacity::bytes(cell.data.len())?)?.as_u64();
    let principal = u64::from(cell.output.capacity());
    let counted = principal.checked_sub(occupied).context("Invalid Nervos DAO occupied capacity")?;
    let adjusted = u128::from(counted) * u128::from(prepare_ar) / u128::from(deposit_ar);
    occupied.checked_add(u64::try_from(adjusted)?).context("Nervos DAO claim capacity overflow")
}

fn epoch_view(epoch: Epoch) -> Value {
    json!({"number": epoch.number(), "index": epoch.index(), "length": epoch.length()})
}

fn claim(
    tx: &TransactionView,
    headers: &[HeaderView],
    origins: &BTreeMap<Byte32, Origin>,
    index: usize,
    input: &packed::CellInput,
    cell: &ResolvedCell,
    stored_height: u64,
) -> Result<(u64, Value)> {
    let point = input.previous_output();
    let prepare = origins.get(&point.tx_hash()).context("Missing Nervos DAO preparation origin")?;
    ensure!(
        headers.iter().any(|header| header.hash() == prepare.header.hash()),
        "Include the Nervos DAO preparation block as a Header Dep"
    );
    let raw = tx.witnesses().get(index).context("Missing Nervos DAO claim witness")?.raw_data();
    ensure!(raw.len() <= WITNESS_LIMIT, "Nervos DAO claim witness exceeds the script limit");
    let witness = WitnessArgs::from_slice(&raw).context("Invalid Nervos DAO claim witness")?;
    let index_bytes = witness.input_type().to_opt().context("Missing Nervos DAO deposit Header Dep index")?.raw_data();
    let header_index = u64::from_le_bytes(index_bytes.as_ref().try_into().context("Invalid Nervos DAO deposit Header Dep index")?);
    let deposit = usize::try_from(header_index)
        .ok()
        .and_then(|position| headers.get(position))
        .context("Invalid Nervos DAO deposit Header Dep index")?;
    ensure!(
        deposit.number() == stored_height && deposit.number() < prepare.header.number(),
        "Nervos DAO deposit header differs from the withdrawing Cell"
    );
    let output_index = u32::from(point.index()) as usize;
    let original = prepare.tx.inputs().get(output_index).context("Missing original Nervos DAO deposit input")?.previous_output();
    let origin = origins.get(&original.tx_hash()).context("Missing original Nervos DAO deposit transaction")?;
    ensure!(origin.header.hash() == deposit.hash(), "Nervos DAO deposit header differs from the original deposit transaction");
    ensure!(
        prepare.tx.header_deps().into_iter().any(|hash| hash == deposit.hash()),
        "Nervos DAO preparation did not reference its deposit block"
    );
    let original_index = u32::from(original.index()) as usize;
    let output = origin.tx.output(original_index).context("Missing original Nervos DAO deposit Cell")?;
    let data = origin.tx.outputs_data().get(original_index).context("Missing original Nervos DAO deposit data")?;
    ensure!(
        output.type_() == cell.output.type_() && output.capacity() == cell.output.capacity() && data.raw_data().as_ref() == [0; 8],
        "Original Nervos DAO deposit does not match the withdrawing Cell"
    );

    let since = u64::from(input.since());
    ensure!(since & !SINCE_VALUE == SINCE_EPOCH, "Nervos DAO claims require an absolute epoch time lock");
    let unlock = minimum_epoch(deposit.epoch(), prepare.header.epoch())?;
    let requested = Epoch::from_full_value_unchecked(since & SINCE_VALUE);
    ensure!(
        requested.is_well_formed_increment() && requested.normalize() >= unlock,
        "Nervos DAO claim time lock is earlier than the minimum unlock epoch"
    );
    let gross = maximum_claim(cell, deposit, &prepare.header)?;
    let principal = u64::from(cell.output.capacity());
    let compensation = gross.checked_sub(principal).context("Invalid Nervos DAO compensation")?;
    Ok((
        compensation,
        json!({"action": "claim", "input": index, "principal": principal.to_string(),
        "deposit_height": deposit.number(), "prepare_height": prepare.header.number(), "minimum_epoch": epoch_view(unlock),
        "requested_epoch": epoch_view(requested.normalize()), "compensation": compensation.to_string(), "claimable": gross.to_string()}),
    ))
}

pub(super) fn review(
    tx: &TransactionView,
    dao_code: &Byte32,
    cells: &BTreeMap<OutPoint, ResolvedCell>,
    origins: &BTreeMap<Byte32, Origin>,
    headers: &[HeaderView],
    owner: &Script,
    hrp: &str,
) -> Result<Review> {
    let dao = |ty: &Script| ty.hash_type() == ScriptHashType::Type.into() && ty.code_hash() == *dao_code;
    let mut review = Review::default();
    let mut prepared = BTreeSet::new();
    for (index, input) in tx.inputs().into_iter().enumerate() {
        let point = input.previous_output();
        let cell = cells.get(&point).context("A transaction Cell is spent or unavailable")?;
        let Some(ty) = cell.output.type_().to_opt().filter(&dao) else { continue };
        ensure!(ty.args().raw_data().is_empty(), "Invalid Nervos DAO Type arguments");
        let owned = cell.output.lock() == *owner;
        let stored_height = number(&cell.data)?;
        if stored_height != 0 {
            let (compensation, mut action) = claim(tx, headers, origins, index, &input, cell, stored_height)?;
            action["wallet"] = json!(owned);
            review.compensation.insert(index, compensation);
            review.actions.push(action);
            continue;
        }

        let origin = origins.get(&point.tx_hash()).context("Missing Nervos DAO deposit origin")?;
        ensure!(
            origin.header.number() != 0 && headers.iter().any(|header| header.hash() == origin.header.hash()),
            "Include the Nervos DAO deposit block as a Header Dep"
        );
        let output = tx.output(index).context("Missing matching Nervos DAO preparation output")?;
        let data = tx.outputs_data().get(index).context("Missing Nervos DAO preparation data")?;
        ensure!(
            output.type_() == cell.output.type_()
                && output.capacity() == cell.output.capacity()
                && number(&data.raw_data())? == origin.header.number(),
            "Nervos DAO preparation must preserve the deposit principal and block number"
        );
        let lock = output.lock();
        let same_holder = lock == cell.output.lock();
        prepared.insert(index);
        review.actions.push(json!({"action": "prepare", "input": index, "output": index, "wallet": owned,
            "principal": u64::from(cell.output.capacity()).to_string(), "deposit_height": origin.header.number(),
            "holder_changed": !same_holder, "new_holder": if !same_holder { account::ckb_address(hrp, &lock).ok() } else { None }}));
    }
    for (index, (output, data)) in tx.outputs_with_data_iter().enumerate() {
        let Some(ty) = output.type_().to_opt().filter(&dao) else { continue };
        ensure!(ty.args().raw_data().is_empty(), "Invalid Nervos DAO Type arguments");
        if prepared.contains(&index) {
            continue;
        }
        ensure!(number(&data)? == 0, "A new Nervos DAO deposit must use eight zero bytes");
        review.actions.push(json!({"action": "deposit", "output": index, "wallet": output.lock() == *owner,
            "principal": u64::from(output.capacity()).to_string()}));
    }
    Ok(review)
}

#[cfg(test)]
mod tests {
    use super::{Epoch, minimum_epoch};

    #[test]
    fn minimum_claim_epoch_rolls_over_only_after_the_exact_fractional_boundary() {
        let deposit = Epoch::new(12, 1, 3);
        let first = Epoch::new(192, 1, 3);
        assert_eq!(minimum_epoch(deposit, Epoch::new(12, 2, 3)).unwrap(), first);
        assert_eq!(minimum_epoch(deposit, Epoch::new(192, 2, 6)).unwrap(), first);
        assert_eq!(minimum_epoch(deposit, Epoch::new(192, 3, 6)).unwrap(), Epoch::new(372, 1, 3));
        assert!(minimum_epoch(deposit, Epoch::new(12, 2, 6)).is_err());
    }
}
