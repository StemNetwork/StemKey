//! Wire format for the STEM capped fungible token and its supply controller.

pub const HOLDING: u8 = 1;
pub const CONTROLLER: u8 = 2;
pub const ARGS_SIZE: usize = 41;
pub const SEED_SIZE: usize = 36;
const HEADER_SIZE: usize = 56;
pub const MAX_STATE_SIZE: usize = HEADER_SIZE + 48 + 12 + 200;

pub fn arguments(role: u8, seed: &[u8; SEED_SIZE]) -> [u8; ARGS_SIZE] {
    let mut bytes = [0; ARGS_SIZE];
    bytes[..4].copy_from_slice(b"SCT1");
    bytes[4] = role;
    bytes[5..].copy_from_slice(seed);
    bytes
}

pub fn identity(args: &[u8]) -> Option<(u8, &[u8; SEED_SIZE])> {
    let args = args.strip_prefix(b"SCT1")?;
    let (&role, seed) = args.split_first()?;
    matches!(role, HOLDING | CONTROLLER).then_some((role, seed.try_into().ok()?))
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Metadata<'a> {
    pub name: &'a str,
    pub symbol: &'a str,
    pub uri: &'a str,
    pub decimals: u8,
    pub cap: u128,
}

impl Metadata<'_> {
    fn valid(&self) -> bool {
        self.cap > 0
            && self.decimals <= 38
            && (1..=48).contains(&self.name.len())
            && self.name.trim() == self.name
            && !self.name.chars().any(char::is_control)
            && (1..=12).contains(&self.symbol.len())
            && self.symbol.bytes().all(|byte| byte.is_ascii_uppercase() || byte.is_ascii_digit() || byte == b'-')
            && (self.uri.is_empty()
                || (self.uri.len() <= 200
                    && self.uri.starts_with("https://")
                    && self.uri.len() > 8
                    && self.uri.bytes().all(|byte| byte.is_ascii_graphic())))
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Supply<'a> {
    pub metadata: Metadata<'a>,
    pub issued: u128,
    pub burned: u128,
}

impl<'a> Supply<'a> {
    pub fn decode(bytes: &'a [u8]) -> Option<Self> {
        if !bytes.starts_with(b"SCS1") || !(HEADER_SIZE..=MAX_STATE_SIZE).contains(&bytes.len()) {
            return None;
        }
        let [decimals, name_len, symbol_len, uri_len] = <[u8; 4]>::try_from(&bytes[4..8]).ok()?;
        let (name, rest) = bytes[HEADER_SIZE..].split_at_checked(name_len.into())?;
        let (symbol, uri) = rest.split_at_checked(symbol_len.into())?;
        if uri.len() != usize::from(uri_len) {
            return None;
        }
        let supply = Self {
            metadata: Metadata {
                name: core::str::from_utf8(name).ok()?,
                symbol: core::str::from_utf8(symbol).ok()?,
                uri: core::str::from_utf8(uri).ok()?,
                decimals,
                cap: u128::from_le_bytes(bytes[8..24].try_into().ok()?),
            },
            issued: u128::from_le_bytes(bytes[24..40].try_into().ok()?),
            burned: u128::from_le_bytes(bytes[40..56].try_into().ok()?),
        };
        supply.valid().then_some(supply)
    }

    pub fn encode(&self, out: &mut [u8; MAX_STATE_SIZE]) -> Option<usize> {
        if !self.valid() {
            return None;
        }
        let info = self.metadata;
        out[..4].copy_from_slice(b"SCS1");
        out[4..8].copy_from_slice(&[info.decimals, info.name.len() as u8, info.symbol.len() as u8, info.uri.len() as u8]);
        out[8..24].copy_from_slice(&info.cap.to_le_bytes());
        out[24..40].copy_from_slice(&self.issued.to_le_bytes());
        out[40..56].copy_from_slice(&self.burned.to_le_bytes());
        let mut offset = HEADER_SIZE;
        for value in [info.name, info.symbol, info.uri] {
            out[offset..offset + value.len()].copy_from_slice(value.as_bytes());
            offset += value.len();
        }
        Some(offset)
    }

    fn valid(&self) -> bool {
        self.metadata.valid() && self.burned <= self.issued && self.issued > 0 && self.issued <= self.metadata.cap
    }

    pub fn after(&self, input: u128, output: u128) -> Option<Self> {
        if input > self.issued.checked_sub(self.burned)? {
            return None;
        }
        let supply = match output.cmp(&input) {
            core::cmp::Ordering::Greater => Self { issued: self.issued.checked_add(output - input)?, ..*self },
            core::cmp::Ordering::Less => Self { burned: self.burned.checked_add(input - output)?, ..*self },
            core::cmp::Ordering::Equal => return None,
        };
        supply.valid().then_some(supply)
    }
}
