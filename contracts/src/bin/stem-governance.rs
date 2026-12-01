//! Validates the community registry, voting escrow, and treasury under one pinned code hash.
#![no_std]
#![no_main]

use alloc::vec::Vec;
use core::arch::asm;

use ckb_std::{
    ckb_constants::Source,
    ckb_types::{core::ScriptHashType, packed::Script, prelude::*},
    default_alloc, entry,
    error::SysError,
    high_level::{load_cell_capacity, load_cell_data_hash, load_cell_lock, load_cell_lock_hash, load_input_out_point, load_script},
};
use stem_contracts::{
    metatype::{bounded_data, cell_data_length},
    native_type,
};

#[path = "../governance_wire.rs"]
#[allow(dead_code)]
mod wire;
use wire::{
    Action, Asset, Coin, Decision, Effect, Hash, MAX_ACTION, MAX_ESCROW_CELLS, MAX_STATE, Payment, Power, Role, Seed, Stake, State,
};

entry!(main);
default_alloc!();

const LOAD_FIRST_TYPE_HASH: u64 = 2112;
const LOAD_SCRIPT_GROUP: u64 = 2114;
const LOAD_GROUP_PROOF: u64 = 2117;
const LOAD_BLOCK_CONTEXT: u64 = 2122;
const MAX_TRANSACTION_CELLS: usize = 256;

fn main() -> i8 {
    if verify().is_some() { 0 } else { 89 }
}

fn load(number: u64, data: &mut [u8], index: usize, source: u64) -> (u64, usize) {
    let mut length = data.len() as u64;
    let mut result = data.as_mut_ptr() as u64;
    unsafe {
        asm!(
            "ecall",
            inout("a0") result, in("a1") &mut length,
            in("a2") 0u64, in("a3") index as u64, in("a4") source, in("a5") 0u64, in("a7") number,
        );
    }
    (result, length as usize)
}

fn script_for(script: &Script, seed: &Seed, role: Role) -> Script {
    script.clone().as_builder().args(wire::arguments(seed, role).as_slice().pack()).build()
}

struct Domain {
    script: Script,
    seed: Seed,
    state_type: Hash,
    state_lock: Hash,
}

impl Domain {
    fn new(script: Script, seed: Seed) -> Self {
        let state_type = ckb_hash::blake2b_256(script_for(&script, &seed, Role::State).as_slice());
        let state_lock = ckb_hash::blake2b_256(script_for(&script, &seed, Role::StateLock).as_slice());
        Self { script, seed, state_type, state_lock }
    }

    fn role(&self, role: Role) -> Hash {
        ckb_hash::blake2b_256(script_for(&self.script, &self.seed, role).as_slice())
    }

    fn state_at(&self, source: Source) -> Option<()> {
        (load_cell_lock_hash(0, source).ok()? == self.state_lock
            && native_type::contains(source, 0, &self.state_type)?
            && native_type::single_type(source, 0)?)
        .then_some(())
    }

    fn inputs(&self, count: usize) -> Option<(Vec<usize>, Vec<(Role, usize)>)> {
        let mut treasury = Vec::new();
        let mut escrows = Vec::new();
        for index in 1..count {
            let lock = load_cell_lock(index, Source::Input).ok()?;
            if lock.code_hash() != self.script.code_hash() || lock.hash_type() != self.script.hash_type() {
                continue;
            }
            let Some((seed, role)) = wire::identity(&lock.args().raw_data()) else { continue };
            if seed == self.seed {
                match role {
                    Role::Treasury => treasury.push(index),
                    Role::Escrow { .. } => escrows.push((role, index)),
                    _ => return None,
                }
            }
        }
        Some((treasury, escrows))
    }
}

fn verify() -> Option<()> {
    let script = load_script().ok()?;
    if u8::from(script.hash_type()) != ScriptHashType::Data as u8 {
        return None;
    }
    let (seed, role) = wire::identity(&script.args().raw_data())?;
    let domain = Domain::new(script, seed);
    let mut group = [0; 9];
    if load(LOAD_SCRIPT_GROUP, &mut group, 0, 0) != (0, group.len()) {
        return None;
    }
    let inputs = u32::from_le_bytes(group[1..5].try_into().ok()?);
    let outputs = u32::from_le_bytes(group[5..].try_into().ok()?);
    match (role, group[0]) {
        (Role::State, 1) if inputs <= 1 && outputs == 1 => verify_state(&domain, inputs == 0),
        (Role::StateLock, 0) if inputs == 1 => domain.state_at(Source::Input),
        (Role::Treasury | Role::Escrow { .. }, 0) if inputs > 0 => domain.state_at(Source::Input),
        _ => None,
    }
}

fn verify_state(domain: &Domain, creation: bool) -> Option<()> {
    domain.state_at(Source::Output)?;
    let updated = read_state(Source::Output)?;
    if creation {
        let seed = load_input_out_point(0, Source::Input).ok()?;
        return (seed.as_slice() == domain.seed && updated.initial_state()).then_some(());
    }
    domain.state_at(Source::Input)?;
    let current = read_state(Source::Input)?;
    let mut proof = [0; MAX_ACTION];
    let (0, length) = load(LOAD_GROUP_PROOF, &mut proof, 0, 0) else { return None };
    let action = Action::decode(proof.get(..length)?)?;
    if let Action::Propose { decision: Decision::Payment(payment), .. } = &action {
        Script::from_slice(&payment.lock_script).ok()?;
    }
    let mut context = [0; 48];
    if load(LOAD_BLOCK_CONTEXT, &mut context, 0, 0) != (0, context.len()) {
        return None;
    }
    let now = u64::from_le_bytes(context[8..16].try_into().ok()?);
    let input_count = count(Source::Input)?;
    let output_count = count(Source::Output)?;
    let (treasury, escrows) = domain.inputs(input_count)?;
    let stake = match &action {
        Action::Propose { owner_lock, .. } => {
            Script::from_slice(owner_lock).ok()?;
            let owner = ckb_hash::blake2b_256(owner_lock);
            Some(verify_stake(domain, current.next_proposal, &owner, &current.charter.rules.power, input_count, output_count)?)
        }
        Action::Vote { proposal, owner, .. } => {
            Some(verify_stake(domain, *proposal, owner, &current.proposal(*proposal)?.rules.power, input_count, output_count)?)
        }
        _ => None,
    };
    let (expected, effect) = current.apply(&action, now, stake)?;
    if expected != updated
        || effect.capacity(load_cell_capacity(0, Source::Input).ok()?)? != load_cell_capacity(0, Source::Output).ok()?
    {
        return None;
    }
    if !matches!(effect, Effect::Pay(_)) && !treasury.is_empty()
        || !matches!(effect, Effect::Refund { escrow: Some(_), .. }) && !escrows.is_empty()
    {
        return None;
    }
    match effect {
        Effect::None | Effect::Deposit(_) => Some(()),
        Effect::Pay(payment) => verify_payout(domain, payment, &treasury, output_count),
        Effect::Refund { owner, bond, escrow } => verify_refund(&owner, bond, escrow, &action, &escrows),
    }
}

fn read_state(source: Source) -> Option<State> {
    State::decode(&bounded_data(0, source, MAX_STATE).ok()?)
}

fn count(source: Source) -> Option<usize> {
    for index in 0..=MAX_TRANSACTION_CELLS {
        match load_cell_capacity(index, source) {
            Err(SysError::IndexOutOfBound) => return Some(index),
            Ok(_) if index < MAX_TRANSACTION_CELLS => (),
            _ => return None,
        }
    }
    None
}

fn coin(index: usize, source: Source) -> Option<Coin> {
    let capacity = load_cell_capacity(index, source).ok()?;
    let mut hash = [0; 32];
    let type_hash = match load(LOAD_FIRST_TYPE_HASH, &mut hash, index, source as u64) {
        (0, 32) if native_type::single_type(source, index)? => Some(hash),
        (1, _) => None,
        _ => return None,
    };
    let data_hash = load_cell_data_hash(index, source).ok()?;
    let token_units = if type_hash.is_some() && cell_data_length(index, source).ok()? == 16 {
        Some(u128::from_le_bytes(bounded_data(index, source, 16).ok()?.as_slice().try_into().ok()?))
    } else {
        None
    };
    Some(Coin { capacity, type_hash, data_hash, token_units })
}

fn verify_stake(domain: &Domain, proposal: u64, owner: &Hash, power: &Power, inputs: usize, outputs: usize) -> Option<Stake> {
    if !(1..inputs).any(|index| load_cell_lock_hash(index, Source::Input).ok().as_ref() == Some(owner)) {
        return None;
    }
    let lock = domain.role(Role::Escrow { proposal, owner: *owner });
    let mut coins = Vec::new();
    for index in 1..outputs {
        if load_cell_lock_hash(index, Source::Output).ok()? == lock {
            if coins.len() == MAX_ESCROW_CELLS {
                return None;
            }
            coins.push(coin(index, Source::Output)?);
        }
    }
    wire::vote_stake(power, &coins)
}

fn verify_refund(owner: &Hash, bond: u64, commitment: Option<Vec<Hash>>, action: &Action, escrows: &[(Role, usize)]) -> Option<()> {
    if load_cell_lock_hash(1, Source::Output).ok()?.as_ref() != owner
        || coin(1, Source::Output)?.weight(Asset::Capacity)? < u128::from(bond)
    {
        return None;
    }
    let Some(commitment) = commitment else { return Some(()) };
    let Action::Release { proposal, owner } = action else { return None };
    let mut taken = Vec::new();
    let mut returned = Vec::new();
    for (position, (role, index)) in escrows.iter().enumerate() {
        let output = position + 2;
        if *role != (Role::Escrow { proposal: *proposal, owner: *owner })
            || load_cell_lock_hash(output, Source::Output).ok()? != *owner
            || position == MAX_ESCROW_CELLS
        {
            return None;
        }
        taken.push(coin(*index, Source::Input)?);
        returned.push(coin(output, Source::Output)?);
    }
    (wire::escrow_commitments(&taken)? == commitment && wire::escrow_commitments(&returned)? == commitment).then_some(())
}

fn verify_payout(domain: &Domain, payment: Payment, treasury: &[usize], outputs: usize) -> Option<()> {
    let lock = domain.role(Role::Treasury);
    let recipient = coin(1, Source::Output)?;
    Script::from_slice(&payment.lock_script).ok()?;
    let recipient_lock = payment.recipient();
    if recipient_lock == lock
        || load_cell_lock_hash(1, Source::Output).ok()? != recipient_lock
        || recipient.weight(payment.asset)? != payment.amount
        || treasury.is_empty()
    {
        return None;
    }
    let (input_units, input_capacity) = treasury.iter().try_fold((0u128, 0u64), |(units, capacity), index| {
        let cell = coin(*index, Source::Input)?;
        Some((units.checked_add(cell.weight(payment.asset)?)?, capacity.checked_add(cell.capacity)?))
    })?;
    let mut output_units = payment.amount;
    let mut output_capacity = recipient.capacity;
    for index in 2..outputs {
        if load_cell_lock_hash(index, Source::Output).ok()? == lock {
            let cell = coin(index, Source::Output)?;
            output_units = output_units.checked_add(cell.weight(payment.asset)?)?;
            output_capacity = output_capacity.checked_add(cell.capacity)?;
        }
    }
    if input_units != output_units || input_capacity > output_capacity {
        return None;
    }
    if matches!(payment.asset, Asset::Collectible(_))
        && (treasury.len() != 1 || coin(treasury[0], Source::Input)?.data_hash != recipient.data_hash)
    {
        return None;
    }
    Some(())
}
