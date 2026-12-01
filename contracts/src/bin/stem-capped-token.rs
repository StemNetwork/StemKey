//! A one-time controller governs gross issuance and permanently records burns.

#![no_std]
#![no_main]

use ckb_std::{
    ckb_constants::Source,
    ckb_types::{core::ScriptHashType, packed::Script, prelude::*},
    default_alloc, entry,
    error::SysError,
    high_level::{load_cell_capacity, load_cell_lock_hash, load_input_out_point, load_script, load_script_hash},
};
use stem_contracts::{metatype::bounded_data, native_type};

#[path = "../capped_token_wire.rs"]
#[allow(dead_code)]
mod wire;
use wire::{CONTROLLER, HOLDING, MAX_STATE_SIZE, SEED_SIZE, Supply};

entry!(main);
default_alloc!();

fn main() -> i8 {
    if verify().is_some() { 0 } else { 87 }
}

fn token_sum(source: Source, asset: &[u8; 32]) -> Option<u128> {
    let mut total = 0u128;
    for index in 0.. {
        match cell_member(source, index, asset)? {
            Match::End => return Some(total),
            Match::Other => (),
            Match::Asset => {
                let data = bounded_data(index, source, 16).ok()?;
                let units = u128::from_le_bytes(data.as_slice().try_into().ok()?);
                if units == 0 {
                    return None;
                }
                total = total.checked_add(units)?;
            }
        }
    }
    None
}

enum Match {
    End,
    Other,
    Asset,
}

fn cell_member(source: Source, index: usize, hash: &[u8; 32]) -> Option<Match> {
    match load_cell_capacity(index, source) {
        Err(SysError::IndexOutOfBound) => Some(Match::End),
        Err(_) => None,
        Ok(_) if native_type::contains(source, index, hash)? => native_type::single_type(source, index)?.then_some(Match::Asset),
        Ok(_) => Some(Match::Other),
    }
}

fn controller(source: Source, hash: &[u8; 32]) -> Option<Option<usize>> {
    let mut found = None;
    for index in 0.. {
        match cell_member(source, index, hash)? {
            Match::End => return Some(found),
            Match::Other => (),
            Match::Asset if found.is_none() => found = Some(index),
            Match::Asset => return None,
        }
    }
    None
}

fn other_script(script: &Script, role: u8, seed: &[u8; SEED_SIZE]) -> [u8; 32] {
    let other = Script::new_builder()
        .code_hash(script.code_hash())
        .hash_type(script.hash_type())
        .args(wire::arguments(role, seed).as_slice().pack())
        .build();
    ckb_hash::blake2b_256(other.as_slice())
}

fn verify() -> Option<()> {
    let script = load_script().ok()?;
    if u8::from(script.hash_type()) != ScriptHashType::Data as u8 {
        return None;
    }
    let args = script.args().raw_data();
    let (role, seed) = wire::identity(&args)?;
    let own = load_script_hash().ok()?;
    let (asset, state) =
        if role == HOLDING { (own, other_script(&script, CONTROLLER, seed)) } else { (other_script(&script, HOLDING, seed), own) };
    let input_source = if role == HOLDING { Source::GroupInput } else { Source::Input };
    let output_source = if role == HOLDING { Source::GroupOutput } else { Source::Output };
    let input = token_sum(input_source, &asset)?;
    let output = token_sum(output_source, &asset)?;
    if input == output {
        return (role == HOLDING).then_some(());
    }
    let prior = controller(Source::Input, &state)?;
    let next = controller(Source::Output, &state)??;
    let updated = bounded_data(next, Source::Output, MAX_STATE_SIZE).ok()?;
    let updated = Supply::decode(&updated)?;
    if let Some(prior) = prior {
        let old = bounded_data(prior, Source::Input, MAX_STATE_SIZE).ok()?;
        let old = Supply::decode(&old)?;
        let owner = load_cell_lock_hash(prior, Source::Input).ok()?;
        if owner != load_cell_lock_hash(next, Source::Output).ok()? {
            return None;
        }
        (old.after(input, output)? == updated).then_some(())
    } else {
        let source = load_input_out_point(0, Source::Input).ok()?;
        (source.as_slice() == seed && input == 0 && updated.issued == output && updated.burned == 0).then_some(())
    }
}
