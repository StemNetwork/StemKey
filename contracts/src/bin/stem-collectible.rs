//! Unique native title and independently held artwork state.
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

#[path = "../collectible_wire.rs"]
#[allow(dead_code)]
mod wire;
use wire::{CONTENT, MAX_STATE_SIZE, State, TITLE};

entry!(main);
default_alloc!();

fn main() -> i8 {
    if verify().is_some() { 0 } else { 88 }
}

fn locate(source: Source, hash: &[u8; 32]) -> Option<Option<usize>> {
    let mut found = None;
    for index in 0.. {
        match load_cell_capacity(index, source) {
            Err(SysError::IndexOutOfBound) => return Some(found),
            Err(_) => return None,
            Ok(_) if native_type::contains(source, index, hash)? => {
                if found.is_some() || !native_type::single_type(source, index)? {
                    return None;
                }
                found = Some(index);
            }
            Ok(_) => (),
        }
    }
    None
}

fn counterpart(script: &Script, role: u8, editor: &[u8; 32], seed: &[u8; 36]) -> [u8; 32] {
    let other = script.clone().as_builder().args(wire::arguments(role, editor, seed).as_slice().pack()).build();
    ckb_hash::blake2b_256(other.as_slice())
}

fn verify() -> Option<()> {
    let script = load_script().ok()?;
    if u8::from(script.hash_type()) != ScriptHashType::Data as u8 {
        return None;
    }
    let args = script.args().raw_data();
    let (role, editor, seed) = wire::identity(&args)?;
    let own = load_script_hash().ok()?;
    let (title, content) = if role == TITLE {
        (own, counterpart(&script, CONTENT, editor, seed))
    } else {
        (counterpart(&script, TITLE, editor, seed), own)
    };
    let title_in = locate(Source::Input, &title)?;
    let title_out = locate(Source::Output, &title)?;
    for (source, index) in [(Source::Input, title_in), (Source::Output, title_out)] {
        if let Some(index) = index {
            bounded_data(index, source, 0).ok()?;
        }
    }
    // A holder can transfer the title without consuming the artwork or the editor's permission.
    if role == TITLE && title_in.is_some() && title_out.is_some() {
        return Some(());
    }
    let prior = locate(Source::Input, &content)?;
    let current = locate(Source::Output, &content)??;
    if load_cell_lock_hash(current, Source::Output).ok()? != *editor {
        return None;
    }
    let after = bounded_data(current, Source::Output, MAX_STATE_SIZE).ok()?;
    let after = State::decode(&after)?;
    if let Some(prior) = prior {
        if load_cell_lock_hash(prior, Source::Input).ok()? != *editor {
            return None;
        }
        let before = bounded_data(prior, Source::Input, MAX_STATE_SIZE).ok()?;
        let before = State::decode(&before)?;
        if before.retired {
            return None;
        }
        if after.retired {
            return (title_in.is_some() && title_out.is_none() && after == State { retired: true, ..before }).then_some(());
        }
        (title_in.is_none()
            && title_out.is_none()
            && before.editable
            && after.editable
            && before.revision.checked_add(1)? == after.revision
            && before.metadata != after.metadata)
            .then_some(())
    } else {
        let first = load_input_out_point(0, Source::Input).ok()?;
        (first.as_slice() == seed
            && load_cell_lock_hash(0, Source::Input).ok()? == *editor
            && title_in.is_none()
            && title_out.is_some()
            && !after.retired
            && after.revision == 0)
            .then_some(())
    }
}
