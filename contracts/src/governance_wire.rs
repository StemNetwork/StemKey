//! Canonical state and transitions for STEM communities with asset-backed ballots.

extern crate alloc;

use alloc::{string::String, vec, vec::Vec};

pub type Hash = [u8; 32];
pub type Seed = [u8; 36];
pub const MAX_PROPOSALS: usize = 8;
pub const MAX_BALLOTS: usize = 64;
pub const MAX_ESCROW_CELLS: usize = 16;
pub const MAX_COLLECTIBLES: usize = 32;
pub const MAX_STATE: usize = 64 * 1024;
pub const MAX_ACTION: usize = 4 * 1024;
pub const MIN_DURATION_MS: u64 = 60_000;
pub const MAX_DURATION_MS: u64 = 90 * 24 * 60 * 60 * 1_000;
const MAX_START_AGE_MS: u64 = 120_000;
const STATE_MAGIC: &[u8] = b"STEMDAO1";
const ACTION_MAGIC: &[u8] = b"STEMVOTE1";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Role {
    State,
    StateLock,
    Treasury,
    Escrow { proposal: u64, owner: Hash },
}

pub fn arguments(seed: &Seed, role: Role) -> Vec<u8> {
    let tag = match role {
        Role::State => 0,
        Role::StateLock => 1,
        Role::Treasury => 2,
        Role::Escrow { .. } => 3,
    };
    let mut out = vec![tag];
    out.extend_from_slice(seed);
    if let Role::Escrow { proposal, owner } = role {
        out.extend_from_slice(&proposal.to_le_bytes());
        out.extend_from_slice(&owner);
    }
    out
}

pub fn identity(args: &[u8]) -> Option<(Seed, Role)> {
    let (&tag, rest) = args.split_first()?;
    let (seed, tail) = rest.split_first_chunk()?;
    let role = match (tag, tail) {
        (0, []) => Role::State,
        (1, []) => Role::StateLock,
        (2, []) => Role::Treasury,
        (3, rest) => {
            let (number, owner) = rest.split_first_chunk::<8>()?;
            let proposal = u64::from_le_bytes(*number);
            let owner = owner.try_into().ok()?;
            if proposal == 0 || owner == [0; 32] {
                return None;
            }
            Role::Escrow { proposal, owner }
        }
        _ => return None,
    };
    Some((*seed, role))
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Power {
    Capacity,
    Token(Hash),
    Collectibles(Vec<Hash>),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Asset {
    Capacity,
    Token(Hash),
    Collectible(Hash),
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Rules {
    pub power: Power,
    pub quorum: u128,
    pub proposal_power: u128,
    pub support_bps: u16,
    pub duration_ms: u64,
    pub unlock_at_ms: u64,
    pub proposal_bond: u64,
    pub vote_bond: u64,
}

impl Rules {
    pub fn valid(&self) -> bool {
        let max_power = match &self.power {
            Power::Capacity => u64::MAX as u128,
            Power::Token(hash) if *hash != [0; 32] => u128::MAX,
            Power::Collectibles(hashes)
                if (1..=MAX_COLLECTIBLES).contains(&hashes.len())
                    && hashes.iter().all(|hash| *hash != [0; 32])
                    && hashes.windows(2).all(|pair| pair[0] < pair[1]) =>
            {
                hashes.len() as u128
            }
            _ => return false,
        };
        (1..=max_power).contains(&self.quorum)
            && (1..=max_power).contains(&self.proposal_power)
            && (1..=10_000).contains(&self.support_bps)
            && (MIN_DURATION_MS..=MAX_DURATION_MS).contains(&self.duration_ms)
            && self.proposal_bond > 0
            && self.vote_bond > 0
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Charter {
    pub name: String,
    pub purpose: String,
    pub rules: Rules,
}

impl Charter {
    pub fn valid(&self) -> bool {
        heading(&self.name) && text(&self.purpose, 512, true) && self.rules.valid()
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Payment {
    pub lock_script: Vec<u8>,
    pub asset: Asset,
    pub amount: u128,
}

impl Payment {
    pub fn recipient(&self) -> Hash {
        ckb_hash::blake2b_256(&self.lock_script)
    }

    fn valid(&self) -> bool {
        (53..=512).contains(&self.lock_script.len())
            && match self.asset {
                Asset::Capacity => (1..=u64::MAX as u128).contains(&self.amount),
                Asset::Token(hash) => hash != [0; 32] && self.amount > 0,
                Asset::Collectible(hash) => hash != [0; 32] && self.amount == 1,
            }
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Decision {
    Resolution,
    Payment(Payment),
    RuleChange(Charter),
}

impl Decision {
    fn valid(&self) -> bool {
        match self {
            Self::Resolution => true,
            Self::Payment(payment) => payment.valid(),
            Self::RuleChange(charter) => charter.valid(),
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Choice {
    For,
    Against,
    Abstain,
}

impl Choice {
    fn index(self) -> usize {
        match self {
            Self::For => 0,
            Self::Against => 1,
            Self::Abstain => 2,
        }
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Stake {
    pub weight: u128,
    pub cells: Vec<Hash>,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Ord, PartialOrd)]
pub struct Coin {
    pub capacity: u64,
    pub type_hash: Option<Hash>,
    pub data_hash: Hash,
    pub token_units: Option<u128>,
}

impl Coin {
    pub fn weight(self, asset: Asset) -> Option<u128> {
        match asset {
            Asset::Capacity if self.type_hash.is_none() && self.data_hash == ckb_hash::blake2b_256([]) => {
                Some(u128::from(self.capacity))
            }
            Asset::Token(hash) if self.type_hash == Some(hash) => self.token_units.filter(|units| *units > 0),
            Asset::Collectible(hash) if self.type_hash == Some(hash) => Some(1),
            _ => None,
        }
    }
}

pub fn escrow_commitment(coin: &Coin) -> Hash {
    let mut hasher = ckb_hash::new_blake2b();
    hasher.update(b"STEM governance escrow Cell\0");
    hasher.update(&coin.capacity.to_le_bytes());
    match coin.type_hash {
        Some(hash) => {
            hasher.update(&[1]);
            hasher.update(&hash);
        }
        None => hasher.update(&[0]),
    }
    hasher.update(&coin.data_hash);
    let mut commitment = [0; 32];
    hasher.finalize(&mut commitment);
    commitment
}

pub fn escrow_commitments(coins: &[Coin]) -> Option<Vec<Hash>> {
    if !(1..=MAX_ESCROW_CELLS).contains(&coins.len()) {
        return None;
    }
    let mut sorted: Vec<_> = coins.iter().map(escrow_commitment).collect();
    sorted.sort_unstable();
    Some(sorted)
}

pub fn vote_stake(power: &Power, coins: &[Coin]) -> Option<Stake> {
    let cells = escrow_commitments(coins)?;
    let mut collectibles = Vec::new();
    let weight = coins.iter().try_fold(0u128, |total, coin| {
        let asset = match power {
            Power::Capacity => Asset::Capacity,
            Power::Token(hash) => Asset::Token(*hash),
            Power::Collectibles(eligible) => {
                let hash = coin.type_hash?;
                if eligible.binary_search(&hash).is_err() || collectibles.contains(&hash) {
                    return None;
                }
                collectibles.push(hash);
                Asset::Collectible(hash)
            }
        };
        total.checked_add(coin.weight(asset)?)
    })?;
    (weight > 0).then_some(Stake { weight, cells })
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Ballot {
    pub owner: Hash,
    pub choice: Choice,
    pub stake: Stake,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Proposal {
    pub id: u64,
    pub proposer: Hash,
    pub proposer_lock: Vec<u8>,
    pub title: String,
    pub details: String,
    pub decision: Decision,
    pub closes_ms: u64,
    pub rules: Rules,
    pub executed: bool,
    pub settled: [u128; 3],
    pub ballots: Vec<Ballot>,
}

impl Proposal {
    pub fn totals(&self) -> Option<[u128; 3]> {
        let mut totals = self.settled;
        for ballot in &self.ballots {
            let count = &mut totals[ballot.choice.index()];
            *count = count.checked_add(ballot.stake.weight)?;
        }
        totals.iter().try_fold(0u128, |sum, count| sum.checked_add(*count))?;
        Some(totals)
    }

    pub fn passed(&self) -> Option<bool> {
        let [yes, no, abstain] = self.totals()?;
        let cast = yes.checked_add(no)?;
        let bps = u128::from(self.rules.support_bps);
        let required = (cast / 10_000) * bps + ((cast % 10_000) * bps).div_ceil(10_000);
        Some(yes > 0 && cast + abstain >= self.rules.quorum && yes >= required)
    }

    fn add(&mut self, ballot: Ballot) -> Option<()> {
        if self.ballots.len() == MAX_BALLOTS || ballot.stake.weight == 0 || ballot.owner == [0; 32] {
            return None;
        }
        let index = self.ballots.binary_search_by_key(&ballot.owner, |entry| entry.owner).err()?;
        self.ballots.insert(index, ballot);
        self.totals()?;
        Some(())
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct State {
    pub charter: Charter,
    pub next_proposal: u64,
    pub proposals: Vec<Proposal>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Action {
    Propose { owner_lock: Vec<u8>, opens_ms: u64, title: String, details: String, decision: Decision },
    Vote { proposal: u64, owner: Hash, choice: Choice },
    Release { proposal: u64, owner: Hash },
    Execute { proposal: u64 },
    Archive { proposal: u64 },
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Effect {
    None,
    Deposit(u64),
    Refund { owner: Hash, bond: u64, escrow: Option<Vec<Hash>> },
    Pay(Payment),
}

impl Effect {
    pub fn capacity(&self, previous: u64) -> Option<u64> {
        match self {
            Self::Deposit(value) => previous.checked_add(*value),
            Self::Refund { bond, .. } => previous.checked_sub(*bond),
            Self::None | Self::Pay(_) => Some(previous),
        }
    }
}

impl State {
    pub fn initial(charter: Charter) -> Option<Self> {
        charter.valid().then_some(Self { charter, next_proposal: 1, proposals: Vec::new() })
    }

    pub fn proposal(&self, id: u64) -> Option<&Proposal> {
        self.proposals.iter().find(|entry| entry.id == id)
    }

    pub fn apply(&self, action: &Action, now_ms: u64, stake: Option<Stake>) -> Option<(Self, Effect)> {
        let mut next = self.clone();
        let effect = match action {
            Action::Propose { owner_lock, opens_ms, title, details, decision } => {
                let rules = &self.charter.rules;
                let owner = ckb_hash::blake2b_256(owner_lock);
                if !(53..=512).contains(&owner_lock.len())
                    || !heading(title)
                    || !text(details, 1_000, true)
                    || matches!(decision, Decision::Resolution | Decision::RuleChange(_)) && details.trim().is_empty()
                    || !decision.valid()
                    || now_ms.checked_sub(*opens_ms)? > MAX_START_AGE_MS.min(rules.duration_ms / 2)
                    || self.proposals.len() == MAX_PROPOSALS
                    || self.proposals.iter().any(|entry| entry.proposer == owner && now_ms < entry.closes_ms)
                {
                    return None;
                }
                let stake = stake.filter(|stake| stake.weight >= rules.proposal_power)?;
                let mut proposal = Proposal {
                    id: self.next_proposal,
                    proposer: owner,
                    proposer_lock: owner_lock.clone(),
                    title: title.clone(),
                    details: details.clone(),
                    decision: decision.clone(),
                    closes_ms: opens_ms.checked_add(rules.duration_ms)?,
                    rules: rules.clone(),
                    executed: false,
                    settled: [0; 3],
                    ballots: Vec::new(),
                };
                proposal.add(Ballot { owner, choice: Choice::For, stake })?;
                next.next_proposal = self.next_proposal.checked_add(1)?;
                next.proposals.push(proposal);
                Effect::Deposit(rules.proposal_bond.checked_add(rules.vote_bond)?)
            }
            Action::Vote { proposal, owner, choice } => {
                let row = next.proposals.iter_mut().find(|entry| entry.id == *proposal)?;
                if now_ms >= row.closes_ms {
                    return None;
                }
                row.add(Ballot { owner: *owner, choice: *choice, stake: stake? })?;
                Effect::Deposit(row.rules.vote_bond)
            }
            Action::Release { proposal, owner } => {
                let row = next.proposals.iter_mut().find(|entry| entry.id == *proposal)?;
                if now_ms < row.closes_ms || stake.is_some() {
                    return None;
                }
                let ballot = row.ballots.remove(row.ballots.binary_search_by_key(owner, |entry| entry.owner).ok()?);
                let total = &mut row.settled[ballot.choice.index()];
                *total = total.checked_add(ballot.stake.weight)?;
                Effect::Refund { owner: *owner, bond: row.rules.vote_bond, escrow: Some(ballot.stake.cells) }
            }
            Action::Execute { proposal } => {
                let row = next.proposals.iter_mut().find(|entry| entry.id == *proposal)?;
                let unlock = row.closes_ms.max(row.rules.unlock_at_ms).max(self.charter.rules.unlock_at_ms);
                if now_ms < unlock || row.executed || !row.passed()? || stake.is_some() {
                    return None;
                }
                row.executed = true;
                match &row.decision {
                    Decision::Resolution => Effect::None,
                    Decision::Payment(payment) => Effect::Pay(payment.clone()),
                    Decision::RuleChange(charter) => {
                        next.charter = charter.clone();
                        Effect::None
                    }
                }
            }
            Action::Archive { proposal } => {
                let index = next.proposals.iter().position(|entry| entry.id == *proposal)?;
                let row = &next.proposals[index];
                if now_ms < row.closes_ms || !row.ballots.is_empty() || !row.executed && row.passed()? || stake.is_some() {
                    return None;
                }
                let row = next.proposals.remove(index);
                Effect::Refund { owner: row.proposer, bond: row.rules.proposal_bond, escrow: None }
            }
        };
        Some((next, effect))
    }

    pub fn initial_state(&self) -> bool {
        self.next_proposal == 1 && self.proposals.is_empty() && self.charter.valid()
    }

    pub fn encode(&self) -> Option<Vec<u8>> {
        encode(STATE_MAGIC, self, MAX_STATE)
    }

    pub fn decode(raw: &[u8]) -> Option<Self> {
        decode(STATE_MAGIC, raw, MAX_STATE)
    }
}

impl Action {
    pub fn encode(&self) -> Option<Vec<u8>> {
        encode(ACTION_MAGIC, self, MAX_ACTION)
    }

    pub fn decode(raw: &[u8]) -> Option<Self> {
        decode(ACTION_MAGIC, raw, MAX_ACTION)
    }
}

fn text(value: &str, max: usize, multiline: bool) -> bool {
    value.len() <= max
        && !value.chars().any(|c| {
            c.is_control() && !(multiline && c == '\n')
                || matches!(c, '\u{061c}' | '\u{200e}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
}

fn heading(value: &str) -> bool {
    !value.is_empty() && value.trim() == value && text(value, 96, false)
}

struct Reader<'a>(&'a [u8]);

impl<'a> Reader<'a> {
    fn take(&mut self, size: usize) -> Option<&'a [u8]> {
        let (data, rest) = self.0.split_at_checked(size)?;
        self.0 = rest;
        Some(data)
    }

    fn read<T: Wire>(&mut self) -> Option<T> {
        T::read(self)
    }

    fn list<T: Wire>(&mut self, bound: usize) -> Option<Vec<T>> {
        let count = usize::from(self.read::<u8>()?);
        (count <= bound).then_some(())?;
        (0..count).map(|_| self.read()).collect()
    }
}

trait Wire: Sized {
    fn write(&self, out: &mut Vec<u8>) -> Option<()>;
    fn read(source: &mut Reader<'_>) -> Option<Self>;
}

macro_rules! number {
    ($kind:ty, $size:literal) => {
        impl Wire for $kind {
            fn write(&self, out: &mut Vec<u8>) -> Option<()> {
                out.extend_from_slice(&self.to_le_bytes());
                Some(())
            }
            fn read(source: &mut Reader<'_>) -> Option<Self> {
                Some(Self::from_le_bytes(source.take($size)?.try_into().ok()?))
            }
        }
    };
}

number!(u8, 1);
number!(u16, 2);
number!(u64, 8);
number!(u128, 16);

impl Wire for Hash {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        out.extend_from_slice(self);
        Some(())
    }

    fn read(source: &mut Reader<'_>) -> Option<Self> {
        source.take(32)?.try_into().ok()
    }
}

impl Wire for String {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        u16::try_from(self.len()).ok()?.write(out)?;
        out.extend_from_slice(self.as_bytes());
        Some(())
    }

    fn read(source: &mut Reader<'_>) -> Option<Self> {
        let length: u16 = source.read()?;
        String::from_utf8(source.take(length.into())?.to_vec()).ok()
    }
}

macro_rules! fields {
    ($name:ty, $($field:ident),+) => {
        impl Wire for $name {
            fn write(&self, out: &mut Vec<u8>) -> Option<()> {
                $(self.$field.write(out)?;)+
                Some(())
            }
            fn read(source: &mut Reader<'_>) -> Option<Self> {
                Some(Self { $($field: source.read()?,)+ })
            }
        }
    };
}

fields!(Rules, power, quorum, proposal_power, support_bps, duration_ms, unlock_at_ms, proposal_bond, vote_bond);
fields!(Charter, name, purpose, rules);
fields!(Ballot, owner, choice, stake);

impl Wire for Stake {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        self.weight.write(out)?;
        list(&self.cells, MAX_ESCROW_CELLS, out)
    }

    fn read(source: &mut Reader<'_>) -> Option<Self> {
        let value = Self { weight: source.read()?, cells: source.list(MAX_ESCROW_CELLS)? };
        (value.weight > 0 && !value.cells.is_empty() && value.cells.windows(2).all(|pair| pair[0] <= pair[1])).then_some(value)
    }
}

impl Wire for Payment {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        write_lock(&self.lock_script, out)?;
        self.asset.write(out)?;
        self.amount.write(out)
    }

    fn read(source: &mut Reader<'_>) -> Option<Self> {
        Some(Self { lock_script: read_lock(source)?, asset: source.read()?, amount: source.read()? })
    }
}

fn write_lock(raw: &[u8], out: &mut Vec<u8>) -> Option<()> {
    (53..=512).contains(&raw.len()).then_some(())?;
    (raw.len() as u16).write(out)?;
    out.extend_from_slice(raw);
    Some(())
}

fn read_lock(source: &mut Reader<'_>) -> Option<Vec<u8>> {
    let size = usize::from(source.read::<u16>()?);
    (53..=512).contains(&size).then_some(())?;
    Some(source.take(size)?.to_vec())
}

fn list<T: Wire>(items: &[T], bound: usize, out: &mut Vec<u8>) -> Option<()> {
    (items.len() <= bound).then_some(())?;
    u8::try_from(items.len()).ok()?.write(out)?;
    for item in items {
        item.write(out)?;
    }
    Some(())
}

impl Wire for Power {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        match self {
            Self::Capacity => 0u8.write(out),
            Self::Token(hash) => {
                1u8.write(out)?;
                hash.write(out)
            }
            Self::Collectibles(hashes) => {
                2u8.write(out)?;
                list(hashes, MAX_COLLECTIBLES, out)
            }
        }
    }
    fn read(source: &mut Reader<'_>) -> Option<Self> {
        Some(match source.read::<u8>()? {
            0 => Self::Capacity,
            1 => Self::Token(source.read()?),
            2 => Self::Collectibles(source.list(MAX_COLLECTIBLES)?),
            _ => return None,
        })
    }
}

impl Wire for Asset {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        match self {
            Self::Capacity => 0u8.write(out),
            Self::Token(hash) => {
                1u8.write(out)?;
                hash.write(out)
            }
            Self::Collectible(hash) => {
                2u8.write(out)?;
                hash.write(out)
            }
        }
    }
    fn read(source: &mut Reader<'_>) -> Option<Self> {
        Some(match source.read::<u8>()? {
            0 => Self::Capacity,
            1 => Self::Token(source.read()?),
            2 => Self::Collectible(source.read()?),
            _ => return None,
        })
    }
}

impl Wire for Choice {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        (self.index() as u8).write(out)
    }
    fn read(source: &mut Reader<'_>) -> Option<Self> {
        [Self::For, Self::Against, Self::Abstain].get(usize::from(source.read::<u8>()?)).copied()
    }
}

impl Wire for Decision {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        match self {
            Self::Resolution => 0u8.write(out),
            Self::Payment(payment) => {
                1u8.write(out)?;
                payment.write(out)
            }
            Self::RuleChange(charter) => {
                2u8.write(out)?;
                charter.write(out)
            }
        }
    }
    fn read(source: &mut Reader<'_>) -> Option<Self> {
        Some(match source.read::<u8>()? {
            0 => Self::Resolution,
            1 => Self::Payment(source.read()?),
            2 => Self::RuleChange(source.read()?),
            _ => return None,
        })
    }
}

impl Wire for Proposal {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        self.id.write(out)?;
        write_lock(&self.proposer_lock, out)?;
        self.title.write(out)?;
        self.details.write(out)?;
        self.decision.write(out)?;
        self.closes_ms.write(out)?;
        self.rules.write(out)?;
        u8::from(self.executed).write(out)?;
        for total in &self.settled {
            total.write(out)?;
        }
        list(&self.ballots, MAX_BALLOTS, out)
    }
    fn read(source: &mut Reader<'_>) -> Option<Self> {
        let id = source.read()?;
        let proposer_lock = read_lock(source)?;
        let proposal = Self {
            id,
            proposer: ckb_hash::blake2b_256(&proposer_lock),
            proposer_lock,
            title: source.read()?,
            details: source.read()?,
            decision: source.read()?,
            closes_ms: source.read()?,
            rules: source.read()?,
            executed: match source.read::<u8>()? {
                0 => false,
                1 => true,
                _ => return None,
            },
            settled: [source.read()?, source.read()?, source.read()?],
            ballots: source.list(MAX_BALLOTS)?,
        };
        (proposal.id > 0
            && proposal.proposer != [0; 32]
            && proposal.closes_ms > 0
            && heading(&proposal.title)
            && text(&proposal.details, 1_000, true)
            && proposal.decision.valid()
            && proposal.rules.valid()
            && proposal.ballots.windows(2).all(|pair| pair[0].owner < pair[1].owner)
            && proposal.ballots.iter().all(|ballot| ballot.owner != [0; 32] && ballot.stake.weight > 0)
            && proposal.totals().is_some())
        .then_some(proposal)
    }
}

impl Wire for State {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        self.charter.write(out)?;
        self.next_proposal.write(out)?;
        list(&self.proposals, MAX_PROPOSALS, out)
    }
    fn read(source: &mut Reader<'_>) -> Option<Self> {
        let state = Self { charter: source.read()?, next_proposal: source.read()?, proposals: source.list(MAX_PROPOSALS)? };
        (state.next_proposal > 0
            && state.charter.valid()
            && state.proposals.windows(2).all(|pair| pair[0].id < pair[1].id)
            && state.proposals.last().is_none_or(|last| last.id < state.next_proposal))
        .then_some(state)
    }
}

impl Wire for Action {
    fn write(&self, out: &mut Vec<u8>) -> Option<()> {
        match self {
            Self::Propose { owner_lock, opens_ms, title, details, decision } => {
                0u8.write(out)?;
                write_lock(owner_lock, out)?;
                opens_ms.write(out)?;
                title.write(out)?;
                details.write(out)?;
                decision.write(out)
            }
            Self::Vote { proposal, owner, choice } => {
                1u8.write(out)?;
                proposal.write(out)?;
                owner.write(out)?;
                choice.write(out)
            }
            Self::Release { proposal, owner } => {
                2u8.write(out)?;
                proposal.write(out)?;
                owner.write(out)
            }
            Self::Execute { proposal } => {
                3u8.write(out)?;
                proposal.write(out)
            }
            Self::Archive { proposal } => {
                4u8.write(out)?;
                proposal.write(out)
            }
        }
    }
    fn read(source: &mut Reader<'_>) -> Option<Self> {
        Some(match source.read::<u8>()? {
            0 => Self::Propose {
                owner_lock: read_lock(source)?,
                opens_ms: source.read()?,
                title: source.read()?,
                details: source.read()?,
                decision: source.read()?,
            },
            1 => Self::Vote { proposal: source.read()?, owner: source.read()?, choice: source.read()? },
            2 => Self::Release { proposal: source.read()?, owner: source.read()? },
            3 => Self::Execute { proposal: source.read()? },
            4 => Self::Archive { proposal: source.read()? },
            _ => return None,
        })
    }
}

fn encode<T: Wire>(magic: &[u8], value: &T, bound: usize) -> Option<Vec<u8>> {
    let mut raw = magic.to_vec();
    value.write(&mut raw)?;
    (raw.len() <= bound).then_some(raw)
}

fn decode<T: Wire>(magic: &[u8], raw: &[u8], bound: usize) -> Option<T> {
    (raw.len() <= bound).then_some(())?;
    let mut reader = Reader(raw.strip_prefix(magic)?);
    let value = reader.read()?;
    reader.0.is_empty().then_some(value)
}
