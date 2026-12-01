//! The policy prefix is committed by the vault Lock; proposal metadata follows it in the signed proof.

pub const MAX_MEMBERS: usize = 16;
pub const SEAL_BYTES: usize = 66;
const FIXED: usize = 78;
pub const MAX_POLICY: usize = FIXED + MAX_MEMBERS * 20;
pub const MAX_METADATA: usize = 512;
pub const MAX_PROOF: usize = MAX_POLICY + MAX_METADATA;

pub struct Policy<'a> {
    pub threshold: usize,
    pub unlock_ms: u64,
    pub bytes: &'a [u8],
    pub members: &'a [[u8; 20]],
}

impl<'a> Policy<'a> {
    pub fn decode(proof: &'a [u8]) -> Option<Self> {
        if proof.get(..4)? != b"SSV1" || proof.len() > MAX_PROOF {
            return None;
        }
        let threshold = usize::from(*proof.get(4)?);
        let count = usize::from(*proof.get(5)?);
        if threshold == 0 || threshold > count || count > MAX_MEMBERS {
            return None;
        }
        let bytes = proof.get(..FIXED + count * 20)?;
        if proof.len() - bytes.len() > MAX_METADATA || bytes[14..46] == [0; 32] || bytes[46..78] == [0; 32] {
            return None;
        }
        let (members, remainder) = bytes[FIXED..].as_chunks::<20>();
        if !remainder.is_empty() || members[0] == [0; 20] || !members.windows(2).all(|pair| pair[0] < pair[1]) {
            return None;
        }
        let unlock_ms = u64::from_le_bytes(bytes[6..14].try_into().ok()?);
        Some(Self { threshold, unlock_ms, bytes, members })
    }
}

#[allow(dead_code)]
pub fn write_policy(
    output: &mut [u8; MAX_POLICY],
    scope: &[u8; 32],
    namespace: &[u8; 32],
    threshold: u8,
    unlock_ms: u64,
    members: &[[u8; 20]],
) -> Option<usize> {
    if members.len() > MAX_MEMBERS {
        return None;
    }
    output[..4].copy_from_slice(b"SSV1");
    output[4] = threshold;
    output[5] = members.len() as u8;
    output[6..14].copy_from_slice(&unlock_ms.to_le_bytes());
    output[14..46].copy_from_slice(scope);
    output[46..78].copy_from_slice(namespace);
    let end = FIXED + members.len() * 20;
    for (slot, member) in output[FIXED..end].chunks_exact_mut(20).zip(members) {
        slot.copy_from_slice(member);
    }
    Policy::decode(&output[..end]).map(|policy| policy.bytes.len())
}
