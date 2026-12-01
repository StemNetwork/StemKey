#![no_std]
#![no_main]

use core::arch::asm;

use ckb_hash::blake2b_256;
use ckb_std::{default_alloc, entry, high_level::load_script};

#[path = "../shared_vault_wire.rs"]
mod wire;
use wire::{MAX_MEMBERS, MAX_PROOF, Policy, SEAL_BYTES};

entry!(main);
default_alloc!();

const LOAD_GROUP_PROOF: u64 = 2117;
const LOAD_GROUP_SEAL: u64 = 2118;
const LOAD_GROUP_SIGNING_DIGEST: u64 = 2119;
const SECP256K1_RECOVER: u64 = 2121;
const LOAD_BLOCK_CONTEXT: u64 = 2122;

fn load(number: u64, data: &mut [u8]) -> Option<usize> {
    let mut length = data.len() as u64;
    let mut result = data.as_mut_ptr() as u64;
    unsafe {
        asm!(
            "ecall",
            inout("a0") result, in("a1") &mut length,
            in("a2") 0u64, in("a3") 0u64, in("a4") 0u64, in("a5") 0u64, in("a7") number,
        );
    }
    (result == 0 && length <= data.len() as u64).then_some(length as usize)
}

fn recover(seal: &[u8], digest: &[u8; 32]) -> Option<[u8; 20]> {
    let mut key = [0u8; 33];
    let mut result = seal.as_ptr() as u64;
    unsafe {
        asm!("ecall", inout("a0") result, in("a1") digest.as_ptr(), in("a2") key.as_mut_ptr(), in("a7") SECP256K1_RECOVER);
    }
    (result == 0).then(|| blake2b_256(&key)[..20].try_into().unwrap())
}

fn main() -> i8 {
    let Ok(script) = load_script() else { return 10 };
    let mut proof = [0; MAX_PROOF];
    let Some(length) = load(LOAD_GROUP_PROOF, &mut proof) else { return 11 };
    let Some(policy) = Policy::decode(&proof[..length]) else { return 12 };
    if script.args().raw_data().as_ref() != blake2b_256(policy.bytes) {
        return 13;
    }
    if policy.unlock_ms != 0 {
        let mut block = [0; 48];
        if load(LOAD_BLOCK_CONTEXT, &mut block) != Some(block.len())
            || u64::from_le_bytes(block[8..16].try_into().unwrap()) < policy.unlock_ms
        {
            return 14;
        }
    }
    let mut digest = [0; 32];
    if load(LOAD_GROUP_SIGNING_DIGEST, &mut digest) != Some(digest.len()) {
        return 15;
    }
    let mut seals = [0; MAX_MEMBERS * SEAL_BYTES];
    let expected = policy.threshold * SEAL_BYTES;
    if load(LOAD_GROUP_SEAL, &mut seals) != Some(expected) {
        return 16;
    }
    let mut first_allowed = 0;
    for seal in seals[..expected].chunks_exact(SEAL_BYTES) {
        let index = usize::from(seal[0]);
        if index < first_allowed || index >= policy.members.len() || Some(policy.members[index]) != recover(&seal[1..], &digest) {
            return 17;
        }
        first_allowed = index + 1;
    }
    0
}
