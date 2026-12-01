//! Read and build transactions for a profile-pinned STEM community.

use super::{
    xudt::{self, Coin as Spendable},
    *,
};
use bech32::{Bech32m, Hrp, primitives::decode::CheckedHrpstring};
use stem_ledger::{ScriptGroupKind, derive_script_groups};

#[path = "../../../../contracts/src/governance_wire.rs"]
#[allow(dead_code)]
mod wire;
use wire::{Action, Asset, Charter, Choice, Decision, Effect, Hash, Payment, Power, Role, Rules, Seed, Stake, State};

const FORMAT: &str = "stem-community-1";
const ADDRESS_VERSION: u8 = 2;
type Live = (OutPoint, Cell);

struct Domain<'a> {
    profile: &'a Profile,
    program: &'a AssetProgram,
    seed: Seed,
}

impl<'a> Domain<'a> {
    fn new(profile: &'a Profile, seed: Seed) -> Result<Self> {
        let program = profile.governance.as_ref().context("This profile has no STEM governance deployment")?;
        Ok(Self { profile, program, seed })
    }

    fn read(profile: &'a Profile, raw: &Value) -> Result<Self> {
        let domain = Self::new(profile, read_hex(&raw["seed"], "Invalid community seed")?)?;
        ensure!(
            raw["format"] == FORMAT
                && read_hex::<32>(&raw["genesis"], "Invalid STEM genesis")?.as_slice() == profile.stem.genesis.as_slice()
                && read_hex::<32>(&raw["network"], "Invalid STEM network")?.as_slice() == profile.stem.network.as_slice()
                && read_hex::<32>(&raw["program"], "Invalid governance program")?.as_slice() == domain.program.code_hash.as_slice(),
            "This community belongs to a different network or deployment"
        );
        Ok(domain)
    }

    fn script(&self, role: Role) -> Script {
        account::script(&self.program.code_hash, ScriptHashType::Data, &wire::arguments(&self.seed, role))
    }

    fn scope(&self) -> Hash {
        blake2b_256(
            [
                b"Stem governance address\0".as_slice(),
                self.profile.stem.network.as_slice(),
                self.profile.stem.genesis.as_slice(),
                self.program.code_hash.as_slice(),
            ]
            .concat(),
        )
    }

    fn treasury_address(&self) -> Result<String> {
        Ok(bech32::encode::<Bech32m>(Hrp::parse("stem")?, &[&[ADDRESS_VERSION], self.scope().as_slice(), &self.seed].concat())?)
    }

    fn reference(&self) -> Value {
        json!({"format": FORMAT, "genesis": hex(self.profile.stem.genesis.as_slice()), "network": hex(self.profile.stem.network.as_slice()),
            "program": hex(self.program.code_hash.as_slice()), "seed": hex(&self.seed)})
    }

    fn view(&self) -> Result<Value> {
        Ok(json!({"community_id": script_id(&self.script(Role::State)), "community": self.reference(),
            "state_lock": script_id(&self.script(Role::StateLock)), "treasury_lock": script_id(&self.script(Role::Treasury)),
            "treasury_address": self.treasury_address()?}))
    }

    fn live_state(&self, raw: &Value) -> Result<(Live, State)> {
        let row = live(raw)?;
        ensure!(self.is_state(&row.1), "State Cell belongs to a different community");
        let state = State::decode(&row.1.data()).context("Invalid community state")?;
        Ok((row, state))
    }

    fn is_state(&self, cell: &Cell) -> bool {
        cell.lock() == self.script(Role::StateLock) && cell.type_scripts().eq(std::iter::once(self.script(Role::State)))
    }
}

pub(super) fn recipient(profile: &Profile, text: &str) -> Result<Option<(Script, String)>> {
    if text.len() < 117 {
        return Ok(None);
    }
    let payload = CheckedHrpstring::new::<Bech32m>(text).context("Invalid STEM community address")?;
    let raw: Vec<_> = payload.byte_iter().collect();
    if raw.first() != Some(&ADDRESS_VERSION) {
        return Ok(None);
    }
    ensure!(payload.hrp() == Hrp::parse("stem")? && raw.len() == 69, "Invalid STEM community address");
    let domain = Domain::new(profile, raw[33..].try_into()?)?;
    ensure!(raw[1..33] == domain.scope(), "Community address belongs to a different network or deployment");
    Ok(Some((domain.script(Role::Treasury), domain.treasury_address()?)))
}

pub(crate) fn location(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let domain = Domain::read(&profile, &body["community"])?;
    let mut location = domain.view()?;
    if !body["proposal"].is_null() {
        let proposal = body["proposal"].as_u64().filter(|id| *id > 0).context("Invalid proposal number")?;
        let owner = read_hex(&body["owner"], "Invalid ballot owner")?;
        location["escrow_lock"] = json!(script_id(&domain.script(Role::Escrow { proposal, owner })));
    }
    Ok(location)
}

pub(crate) fn inspect(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let domain = Domain::read(&profile, &body["community"])?;
    let raw = if let Some(cells) = body["state_cells"].as_array() {
        indexed_state(&domain, cells)?.0
    } else {
        &body["state_cell"]
    };
    let (row, state) = domain.live_state(raw)?;
    let now = body["network_time_ms"].as_u64().context("Missing STEM network time")?;
    let mut result = domain.view()?;
    result["state_point"] = json!(JsonPoint::from(row.0));
    result["state_cell"] = raw.clone();
    result["state_capacity"] = json!(row.1.capacity().to_string());
    result["charter"] = charter_view(&state.charter);
    result["proposals"] = json!(
        state
            .proposals
            .iter()
            .map(|proposal| proposal_view(&profile, &state.charter, proposal, now))
            .collect::<Result<Vec<_>>>()?
    );
    Ok(result)
}

fn indexed_state<'a>(domain: &Domain<'_>, cells: &'a [Value]) -> Result<(&'a Value, OutPoint)> {
    ensure!(cells.len() <= MAX_WALLET_CELLS, "Too many State Lock Cells");
    let mut found = None;
    for raw in cells {
        let (point, cell) = live(raw)?;
        if domain.is_state(&cell) {
            ensure!(found.replace((raw, point)).is_none(), "Multiple live Cells have the same community Type");
        }
    }
    found.context("The community State Cell is unavailable")
}

pub(crate) fn invitation(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let domain = Domain::read(&profile, &body["community"])?;
    let cells = body["state_cells"].as_array().context("Missing candidate community Cells")?;
    let (_, point) = indexed_state(&domain, cells)?;
    let (header, records) = crate::proofs::contract_cells(body, &profile, &[point.clone()].into_iter().collect())?;
    let record = records.get(&point).context("Missing certified community State Cell")?;
    ensure!(domain.is_state(&record.cell), "The certified State Cell belongs to a different community");
    let state = State::decode(&record.cell.data()).context("Invalid certified community state")?;
    let mut result = domain.view()?;
    result["charter"] = charter_view(&state.charter);
    result["height"] = json!(header.header().context.height);
    Ok(result)
}

pub(crate) fn holdings(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let lock = if body["community"].is_null() {
        account::stem_lock(&profile.stem.lock_code, read_hex(&body["sender_args"], "Missing STEM account")?)
    } else {
        Domain::read(&profile, &body["community"])?.script(Role::Treasury)
    };
    let rows = live_rows(&body["cells"])?;
    let capacity = total(
        rows.iter()
            .filter(|(_, cell)| cell.lock() == lock && cell.type_scripts().len() == 0 && cell.data().is_empty())
            .map(|(_, cell)| cell.capacity()),
    )?;
    Ok(json!({ "capacity": capacity.to_string(), "assets": stem_spaces::assets::balances(&profile, &lock, body)? }))
}

fn script_id(script: &Script) -> String {
    hex(script.calc_script_hash().as_slice())
}

fn read_hex<const N: usize>(raw: &Value, error: &'static str) -> Result<[u8; N]> {
    unhex(raw.as_str().context(error)?)?.try_into().ok().context(error)
}

fn live(raw: &Value) -> Result<Live> {
    let (point, record) = record::decode_cell(&unhex(raw.as_str().context("Missing STEM live Cell")?)?)?;
    Ok((point, record.cell))
}

fn live_rows(raw: &Value) -> Result<Vec<Live>> {
    let Some(list) = raw.as_array() else { return Ok(Vec::new()) };
    ensure!(list.len() <= MAX_WALLET_CELLS, "Too many governance Cells");
    let mut seen = HashSet::new();
    list.iter()
        .map(|raw| {
            let row = live(raw)?;
            ensure!(seen.insert(row.0.clone()), "Duplicate governance Cell");
            Ok(row)
        })
        .collect()
}

fn coin(cell: &Cell) -> Result<wire::Coin> {
    let mut types = cell.type_scripts();
    ensure!(types.len() <= 1, "Governance requires a single transferable asset Type per Cell");
    Ok(wire::Coin {
        capacity: cell.capacity(),
        type_hash: types.next().map(|ty| ty.calc_script_hash().unpack()),
        data_hash: cell.data_hash().unpack(),
        token_units: cell.data().as_ref().try_into().ok().map(u128::from_le_bytes),
    })
}

fn units(raw: &Value) -> Result<u128> {
    let units = raw.as_str().context("Missing asset quantity")?;
    ensure!(!units.is_empty() && units.bytes().all(|byte| byte.is_ascii_digit()), "Invalid asset quantity");
    Ok(units.parse()?)
}

fn read_rules(raw: &Value) -> Result<Rules> {
    let power = &raw["power"];
    let power = match power["kind"].as_str() {
        Some("capacity") => Power::Capacity,
        Some("token") => Power::Token(read_hex(&power["type_hash"], "Invalid voting token Type")?),
        Some("collectibles") => {
            let list = power["type_hashes"].as_array().context("Choose the participating collectibles")?;
            ensure!(list.len() <= wire::MAX_COLLECTIBLES, "Too many participating collectibles");
            let mut hashes = list.iter().map(|entry| read_hex(entry, "Invalid collectible Type")).collect::<Result<Vec<_>>>()?;
            hashes.sort_unstable();
            Power::Collectibles(hashes)
        }
        _ => anyhow::bail!("Choose a voting asset"),
    };
    let rules = Rules {
        power,
        quorum: units(&raw["quorum"])?,
        proposal_power: units(&raw["proposal_power"])?,
        support_bps: raw["support_bps"]
            .as_u64()
            .and_then(|value| u16::try_from(value).ok())
            .context("Invalid support threshold")?,
        duration_ms: raw["duration_ms"].as_u64().context("Enter a voting duration")?,
        unlock_at_ms: raw["unlock_at_ms"].as_u64().context("Invalid treasury unlock time")?,
        proposal_bond: u64::try_from(units(&raw["proposal_bond"])?)?,
        vote_bond: u64::try_from(units(&raw["vote_bond"])?)?,
    };
    ensure!(rules.valid(), "Invalid voting rules");
    Ok(rules)
}

fn charter(raw: &Value) -> Result<Charter> {
    let charter = Charter {
        name: raw["name"].as_str().context("Enter the community name")?.trim().to_owned(),
        purpose: raw["purpose"].as_str().unwrap_or_default().trim().to_owned(),
        rules: read_rules(&raw["rules"])?,
    };
    ensure!(charter.valid(), "Invalid community name or purpose");
    Ok(charter)
}

fn read_decision(profile: &Profile, raw: &Value) -> Result<Decision> {
    Ok(match raw["kind"].as_str() {
        Some("resolution") => Decision::Resolution,
        Some("rules") => Decision::RuleChange(charter(&raw["charter"])?),
        Some("payment") => {
            let (lock, _) = stem_spaces::recipient(profile, raw["recipient"].as_str().context("Enter a STEM recipient")?.trim())?;
            let asset = match raw["asset"]["kind"].as_str() {
                Some("capacity") => Asset::Capacity,
                Some("token") => Asset::Token(read_hex(&raw["asset"]["type_hash"], "Invalid payout token Type")?),
                Some("collectible") => Asset::Collectible(read_hex(&raw["asset"]["type_hash"], "Invalid payout collectible Type")?),
                _ => anyhow::bail!("Choose a treasury asset"),
            };
            Decision::Payment(Payment { lock_script: lock.as_slice().to_vec(), asset, amount: units(&raw["amount"])? })
        }
        _ => anyhow::bail!("Choose a proposal decision"),
    })
}

fn read_choice(raw: &Value) -> Result<Choice> {
    match raw.as_str() {
        Some("for") => Ok(Choice::For),
        Some("against") => Ok(Choice::Against),
        Some("abstain") => Ok(Choice::Abstain),
        _ => anyhow::bail!("Choose how to vote"),
    }
}

fn choice_name(value: Choice) -> &'static str {
    match value {
        Choice::For => "for",
        Choice::Against => "against",
        Choice::Abstain => "abstain",
    }
}

fn asset_view(asset: Asset) -> Value {
    match asset {
        Asset::Capacity => json!({"kind": "capacity"}),
        Asset::Token(hash) => json!({"kind": "token", "type_hash": hex(&hash)}),
        Asset::Collectible(hash) => json!({"kind": "collectible", "type_hash": hex(&hash)}),
    }
}

fn charter_view(charter: &Charter) -> Value {
    let rules = &charter.rules;
    let power = match &rules.power {
        Power::Capacity => asset_view(Asset::Capacity),
        Power::Token(hash) => asset_view(Asset::Token(*hash)),
        Power::Collectibles(hashes) => {
            json!({"kind": "collectibles", "type_hashes": hashes.iter().map(|hash| hex(hash)).collect::<Vec<_>>()})
        }
    };
    json!({"name": charter.name, "purpose": charter.purpose, "rules": {"power": power, "quorum": rules.quorum.to_string(),
        "proposal_power": rules.proposal_power.to_string(), "support_bps": rules.support_bps,
        "duration_ms": rules.duration_ms, "unlock_at_ms": rules.unlock_at_ms, "proposal_bond": rules.proposal_bond.to_string(),
        "vote_bond": rules.vote_bond.to_string()}})
}

fn decision_view(profile: &Profile, decision: &Decision) -> Result<Value> {
    Ok(match decision {
        Decision::Resolution => json!({"kind": "resolution"}),
        Decision::RuleChange(charter) => json!({"kind": "rules", "charter": charter_view(charter)}),
        Decision::Payment(payment) => {
            let lock = Script::from_slice(&payment.lock_script)?;
            let args = lock.args().raw_data();
            let address = if lock.code_hash() == profile.stem.lock_code
                && lock.hash_type() == ScriptHashType::Data.into()
                && args.len() == 20
            {
                account::stem_address(&profile.stem.network, args.as_ref().try_into()?)?
            } else {
                script_id(&lock)
            };
            json!({"kind": "payment", "recipient": address, "recipient_lock": script_id(&lock), "asset": asset_view(payment.asset),
                "amount": payment.amount.to_string()})
        }
    })
}

fn proposal_view(profile: &Profile, current: &Charter, row: &wire::Proposal, now: u64) -> Result<Value> {
    let totals = row.totals().context("Voting totals overflow")?;
    let closed = now >= row.closes_ms;
    let unlock = row.closes_ms.max(row.rules.unlock_at_ms).max(current.rules.unlock_at_ms);
    let passed = row.passed().context("Voting totals overflow")?;
    let ballots = row
        .ballots
        .iter()
        .map(|ballot| {
            json!({"owner": hex(&ballot.owner), "choice": choice_name(ballot.choice),
        "weight": ballot.stake.weight.to_string()})
        })
        .collect::<Vec<_>>();
    Ok(json!({"id": row.id, "title": row.title, "details": row.details, "proposer": hex(&row.proposer), "closes_ms": row.closes_ms,
        "unlock_at_ms": unlock, "closed": closed, "passed": passed, "executed": row.executed, "ballots": ballots,
        "can_execute": closed && passed && !row.executed && now >= unlock,
        "can_archive": closed && row.ballots.is_empty() && (row.executed || !passed),
        "totals": totals.map(|count| count.to_string()), "rules": charter_view(&Charter { rules: row.rules.clone(),
            name: current.name.clone(), purpose: current.purpose.clone() })["rules"], "decision": decision_view(profile, &row.decision)?}))
}

fn bond(policy: CapacityPolicy, cell: &Cell) -> Result<u64> {
    policy.bond(cell.as_slice().len())
}

fn moved(cell: &Cell, lock: &Script, capacity: u64) -> Result<Cell> {
    Cell::new(capacity, lock.clone(), cell.type_scripts().collect(), cell.data())
}

fn with_capacity(cell: &Cell, value: u64) -> Result<Cell> {
    moved(cell, &cell.lock(), value)
}

fn token_cell(policy: CapacityPolicy, lock: &Script, ty: &Script, units: u128) -> Result<Cell> {
    let cell = Cell::new(0, lock.clone(), vec![ty.clone()], Bytes::copy_from_slice(&units.to_le_bytes()))?;
    with_capacity(&cell, bond(policy, &cell)?)
}

fn token_move(
    policy: CapacityPolicy,
    rows: Vec<Live>,
    hash: Hash,
    units: u128,
    target: &Script,
    change: &Script,
) -> Result<(Vec<Live>, Vec<Cell>)> {
    let candidates = rows
        .into_iter()
        .filter_map(|row| {
            Some(Spendable { units: coin(&row.1).ok()?.weight(Asset::Token(hash))?, capacity: row.1.capacity(), item: row })
        })
        .collect();
    let (selected, remainder) = xudt::select_token(candidates, units)?;
    let ty = selected.first().and_then(|row| row.item.1.type_scripts().next()).context("No matching token Cells")?;
    let capacity = total(selected.iter().map(|row| row.capacity))?;
    let mut outputs = vec![token_cell(policy, target, &ty, units)?];
    if remainder != 0 {
        outputs.push(token_cell(policy, change, &ty, remainder)?);
    }
    let need = total(outputs.iter().map(Cell::capacity))?;
    if let Some(extra) = capacity.checked_sub(need).filter(|value| *value > 0) {
        let last = outputs.last_mut().unwrap();
        *last = with_capacity(last, total([last.capacity(), extra])?)?;
    }
    Ok((selected.into_iter().map(|coin| coin.item).collect(), outputs))
}

fn collectible_move(policy: CapacityPolicy, cell: &Cell, owner: &Script) -> Result<Cell> {
    let output = moved(cell, owner, cell.capacity())?;
    with_capacity(&output, output.capacity().max(bond(policy, &output)?))
}

fn stake_cells(
    policy: CapacityPolicy,
    power: &Power,
    quantity: u128,
    requested: &Value,
    rows: Vec<Live>,
    escrow: &Script,
    owner: &Script,
) -> Result<(Vec<Live>, Vec<Cell>, Stake)> {
    ensure!(quantity > 0, "Choose a positive voting weight");
    ensure!(requested.is_null() || matches!(power, Power::Collectibles(_)), "Collectible selections require collectible voting rules");
    let (inputs, outputs) = match power {
        Power::Capacity => (Vec::new(), vec![plain_stem(u64::try_from(quantity)?, escrow.clone())?]),
        Power::Token(hash) => token_move(policy, rows, *hash, quantity, escrow, owner)?,
        Power::Collectibles(eligible) => {
            let count = usize::try_from(quantity)?;
            ensure!(count <= wire::MAX_ESCROW_CELLS, "Too many collectibles for this ballot");
            let mut positions = BTreeMap::new();
            for row in rows {
                if let Ok(Some(hash)) = coin(&row.1).map(|cell| cell.type_hash) {
                    if eligible.binary_search(&hash).is_ok() {
                        positions.entry(hash).or_insert(row);
                    }
                }
            }
            let selected = if requested.is_null() {
                positions.into_values().take(count).collect::<Vec<_>>()
            } else {
                let types = requested.as_array().context("Invalid voting collectible selection")?;
                ensure!(types.len() == count, "Voting weight must match the selected collectibles");
                types.iter().map(|ty| {
                    let hash: Hash = read_hex(ty, "Invalid voting collectible Type")?;
                    positions.remove(&hash).context("A selected voting collectible is duplicated, ineligible, or no longer available")
                }).collect::<Result<Vec<_>>>()?
            };
            ensure!(selected.len() == count, "Insufficient eligible collectibles for this vote");
            let outputs = selected.iter().map(|(_, cell)| collectible_move(policy, cell, escrow)).collect::<Result<Vec<_>>>()?;
            (selected, outputs)
        }
    };
    let backing = outputs.iter().filter(|cell| cell.lock() == *escrow).map(coin).collect::<Result<Vec<_>>>()?;
    let stake = wire::vote_stake(power, &backing)
        .filter(|stake| stake.weight == quantity)
        .context("Voting assets do not match the requested weight")?;
    Ok((inputs, outputs, stake))
}

fn collect_refunds(rows: Vec<Live>, expected: &[Hash]) -> Result<Vec<Live>> {
    let mut by_hash = BTreeMap::<_, Vec<Live>>::new();
    for row in rows {
        if let Ok(coin) = coin(&row.1) {
            by_hash.entry(wire::escrow_commitment(&coin)).or_default().push(row);
        }
    }
    expected.iter().map(|hash| by_hash.get_mut(hash).and_then(Vec::pop).context("A voting escrow Cell is unavailable")).collect()
}

fn payout(policy: CapacityPolicy, payment: Payment, rows: Vec<Live>, treasury: &Script) -> Result<(Vec<Live>, Vec<Cell>)> {
    let owner = Script::from_slice(&payment.lock_script)?;
    ensure!(owner != *treasury, "Choose a recipient outside this treasury");
    match payment.asset {
        Asset::Capacity => {
            let value = u64::try_from(payment.amount)?;
            let rows = rows
                .into_iter()
                .filter(|(_, cell)| coin(cell).ok().and_then(|coin| coin.weight(Asset::Capacity)).is_some())
                .collect();
            let (inputs, change) = select(rows, |row| row.1.capacity(), value, bond(policy, &plain_stem(0, treasury.clone())?)?)?;
            let mut outputs = vec![plain_stem(value, owner)?];
            if change > 0 {
                outputs.push(plain_stem(change, treasury.clone())?);
            }
            Ok((inputs, outputs))
        }
        Asset::Token(hash) => token_move(policy, rows, hash, payment.amount, &owner, treasury),
        Asset::Collectible(hash) => {
            let row = rows
                .into_iter()
                .find(|row| coin(&row.1).ok().is_some_and(|coin| coin.type_hash == Some(hash)))
                .context("The collectible is missing from the treasury")?;
            let output = collectible_move(policy, &row.1, &owner)?;
            Ok((vec![row], vec![output]))
        }
    }
}

fn state_cell(domain: &Domain<'_>, value: &State, capacity: u64) -> Result<Cell> {
    Cell::new(
        capacity,
        domain.script(Role::StateLock),
        vec![domain.script(Role::State)],
        value.encode().context("The community state exceeds its size limit")?.into(),
    )
}

fn funding(
    funds: &Funds,
    policy: CapacityPolicy,
    owner: &Script,
    inputs: &mut Vec<Live>,
    outputs: &mut Vec<Cell>,
    fee: u64,
) -> Result<u64> {
    let minimum = bond(policy, &plain_stem(0, owner.clone())?)?;
    let required = total(outputs.iter().map(Cell::capacity).chain([fee]))?;
    let fixed = total(inputs.iter().map(|row| row.1.capacity()))?;
    let mut surplus = fixed.saturating_sub(required);
    let plain = funds.stem()?;
    if fixed < required {
        let (selected, change) = select(plain, |row| row.1.capacity(), required - fixed, minimum)?;
        surplus = change;
        inputs.extend(selected);
    } else if (0 < surplus && surplus < minimum) || !inputs.iter().any(|(_, cell)| cell.lock() == *owner) {
        let top_up = select(plain, |row| row.1.capacity(), minimum.saturating_sub(surplus).max(1), 0)?.0;
        surplus = total(top_up.iter().map(|row| row.1.capacity()).chain([surplus]))?;
        inputs.extend(top_up);
    }
    if surplus > 0 {
        outputs.push(plain_stem(surplus, owner.clone())?);
    }
    Ok(surplus)
}

fn encode_transaction(
    body: &Value,
    domain: &Domain<'_>,
    owner: &Script,
    inputs: Vec<Live>,
    outputs: Vec<Cell>,
    action: Option<&Action>,
    key: Option<&WalletKey>,
) -> Result<(String, Vec<JsonPoint>, Value)> {
    ensure!(inputs.len() <= MAX_INPUTS, "Too many governance inputs");
    let profile = domain.profile;
    let types = inputs
        .iter()
        .flat_map(|(_, cell)| cell.type_scripts())
        .chain(outputs.iter().flat_map(Cell::type_scripts))
        .map(|ty| {
            ensure!(ty.hash_type() == ScriptHashType::Data.into(), "Governance supports native data-hash asset programs");
            Ok(ty.code_hash())
        })
        .collect::<Result<std::collections::BTreeSet<_>>>()?;
    let aux = live_rows(&body["asset_code"])?;
    let lock_point: OutPoint = profile.stem.lock_dep.clone().into();
    let dao_point: OutPoint = domain.program.dep.clone().into();
    let mut deps = vec![
        (lock_point.clone(), code_cell(body["stem_code"].as_str(), &lock_point, &profile.stem.lock_code)?),
        (dao_point.clone(), code_cell(body["governance_code"].as_str(), &dao_point, &domain.program.code_hash)?),
    ];
    for code in types {
        if code == domain.program.code_hash {
            continue;
        }
        let row = aux
            .iter()
            .find(|(_, cell)| blake2b_256(cell.data()) == code.as_slice())
            .context("A selected asset program is unavailable")?;
        deps.push(row.clone());
    }
    let groups = derive_script_groups(inputs.iter().map(|row| &row.1), &outputs)?;
    let points = inputs.iter().map(|row| JsonPoint::from(row.0.clone())).collect();
    let mut tx = Transaction::new(
        deps.iter().map(|(point, _)| CellDep::new_builder().out_point(point.clone()).build()).collect(),
        vec![],
        inputs.iter().map(|row| CellInput::new(row.0.clone(), None)).collect(),
        outputs,
        vec![],
    )?;
    let mut witnesses = Vec::new();
    if let Some(action) = action {
        let ty = domain.script(Role::State);
        let index = groups
            .iter()
            .position(|group| group.kind == ScriptGroupKind::Type && group.script == ty)
            .context("Missing community Type group")?;
        witnesses.push(GroupWitness {
            group_index: u16::try_from(index)?,
            proof_data: action.encode().context("Governance action exceeds its size limit")?.into(),
            seal: Bytes::new(),
        });
        tx = tx.with_witnesses(witnesses.clone())?;
    }
    let id = hex(tx.id(&profile.stem.network).as_slice());
    if let Some(key) = key {
        let group = groups
            .iter()
            .position(|group| group.kind == ScriptGroupKind::Lock && group.script == *owner)
            .context("Missing governance fee payer")?;
        let index = u16::try_from(group)?;
        let mut context = BTreeMap::new();
        for (point, cell) in inputs.into_iter().chain(deps) {
            ensure!(context.insert(point, cell).is_none(), "Duplicate governance input or dependency");
        }
        let digest = tx.signing_digest(
            &profile.stem.network,
            index,
            owner,
            |point| context.get(point).cloned().context("The governance signing material is incomplete"),
            |_| anyhow::bail!("Unexpected Header Dep"),
        )?;
        witnesses.insert(
            0,
            GroupWitness {
                group_index: index,
                proof_data: Bytes::new(),
                seal: Bytes::copy_from_slice(&account::sign(key, digest.unpack())),
            },
        );
        tx = tx.with_witnesses(witnesses)?;
    }
    Ok((id, points, key.map(|_| json!(hex(tx.as_slice()))).unwrap_or(Value::Null)))
}

pub(crate) fn plan(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    let funds = Funds::deserialize(&body)?;
    let profile = &funds.profile;
    profile.validate()?;
    let owner_args = funds.sender()?;
    ensure!(key.is_none_or(|key| account::arguments(key) == owner_args), "Wallet owner changed");
    let owner = account::stem_lock(&profile.stem.lock_code, owner_args);
    let fee = amount(body["fee"].as_str().context("Enter the STEM fee")?)?;
    ensure!(fee > 0, "The network fee must be positive");
    let policy = CapacityPolicy {
        bond_per_byte: body["bond_per_byte"].as_u64().context("Missing STEM storage bond")?,
        state_overhead: body["state_overhead"].as_u64().context("Missing STEM storage overhead")?,
    };
    let operation = body["operation"].as_str().context("Choose a governance action")?;
    let now = body["network_time_ms"].as_u64().context("Missing STEM network time")?;
    let (domain, state, mut inputs, mut outputs, action, change) = if operation == "create" {
        let state = State::initial(charter(&body["charter"])?).context("Invalid community charter")?;
        let temporary = Domain::new(profile, [0; 36])?;
        let reserve = u64::try_from(units(&body["reserve"])?)?.max(bond(policy, &state_cell(&temporary, &state, 0)?)?);
        let minimum = bond(policy, &plain_stem(0, owner.clone())?)?;
        let (inputs, change) = select(funds.stem()?, |row| row.1.capacity(), total([reserve, fee])?, minimum)?;
        let domain = Domain::new(profile, inputs[0].0.as_slice().try_into()?)?;
        let mut outputs = vec![state_cell(&domain, &state, reserve)?];
        if change > 0 {
            outputs.push(plain_stem(change, owner.clone())?);
        }
        (domain, state, inputs, outputs, None, change)
    } else {
        let domain = Domain::read(profile, &body["community"])?;
        let (row, current) = domain.live_state(&body["state_cell"])?;
        let mut inputs = vec![row];
        let owner_hash = owner.calc_script_hash().unpack();
        let proposal = body["proposal"].as_u64().unwrap_or_default();
        let (action, escrow_power) = match operation {
            "propose" => (
                Action::Propose {
                    owner_lock: owner.as_slice().to_vec(),
                    opens_ms: now,
                    title: body["title"].as_str().context("Enter the proposal title")?.trim().to_owned(),
                    details: body["details"].as_str().unwrap_or_default().trim().to_owned(),
                    decision: read_decision(profile, &body["decision"])?,
                },
                Some((current.next_proposal, &current.charter.rules.power)),
            ),
            "vote" => (
                Action::Vote { proposal, owner: owner_hash, choice: read_choice(&body["choice"])? },
                Some((proposal, &current.proposal(proposal).context("The proposal was removed")?.rules.power)),
            ),
            "release" => (Action::Release { proposal, owner: owner_hash }, None),
            "execute" => (Action::Execute { proposal }, None),
            "archive" => (Action::Archive { proposal }, None),
            _ => anyhow::bail!("Unknown governance operation"),
        };
        let (stake, mut outputs) = if let Some((id, power)) = escrow_power {
            let lock = domain.script(Role::Escrow { proposal: id, owner: owner_hash });
            let owned = live_rows(&body["stake_cells"])?.into_iter().filter(|(_, cell)| cell.lock() == owner).collect();
            let (coins, outputs, stake) = stake_cells(policy, power, units(&body["stake_amount"])?, &body["stake_types"], owned, &lock, &owner)?;
            inputs.extend(coins);
            (Some(stake), outputs)
        } else {
            (None, Vec::new())
        };
        let (state, effect) =
            current.apply(&action, now, stake).context("The action does not satisfy the current voting rules or deadline")?;
        let value = effect.capacity(inputs[0].1.capacity()).context("Invalid community storage deposit")?;
        match effect {
            Effect::Refund { owner: recipient, bond: value, escrow } => {
                let refund = if recipient == owner_hash {
                    owner.clone()
                } else {
                    let origin = current.proposal(proposal).context("The proposal was removed")?;
                    let lock = Script::from_slice(&origin.proposer_lock)?;
                    ensure!(
                        lock.calc_script_hash().as_slice() == recipient,
                        "The refund does not match the recorded proposal owner"
                    );
                    lock
                };
                let cell = plain_stem(value, refund.clone())?;
                outputs.push(with_capacity(&cell, value.max(bond(policy, &cell)?))?);
                if let Some(expected) = escrow {
                    let lock = domain.script(Role::Escrow { proposal, owner: recipient });
                    let rows = live_rows(&body["escrow_cells"])?.into_iter().filter(|(_, cell)| cell.lock() == lock).collect();
                    let taken = collect_refunds(rows, &expected)?;
                    outputs
                        .extend(taken.iter().map(|(_, cell)| moved(cell, &refund, cell.capacity())).collect::<Result<Vec<_>>>()?);
                    inputs.extend(taken);
                }
            }
            Effect::Pay(payment) => {
                let treasury = domain.script(Role::Treasury);
                let rows = live_rows(&body["treasury_cells"])?.into_iter().filter(|(_, cell)| cell.lock() == treasury).collect();
                let (taken, payouts) = payout(policy, payment, rows, &treasury)?;
                outputs.extend(payouts);
                inputs.extend(taken);
            }
            _ => (),
        }
        outputs.insert(0, state_cell(&domain, &state, value)?);
        let change = funding(&funds, policy, &owner, &mut inputs, &mut outputs, fee)?;
        (domain, state, inputs, outputs, Some(action), change)
    };
    for cell in &outputs {
        policy.verify(cell)?;
    }
    let state_capacity = outputs[0].capacity();
    let next_proposal = action.as_ref().map(|action| match action {
        Action::Propose { .. } => state.next_proposal - 1,
        Action::Vote { proposal, .. }
        | Action::Release { proposal, .. }
        | Action::Execute { proposal }
        | Action::Archive { proposal } => *proposal,
    });
    let prior_capacity = inputs.first().filter(|_| action.is_some()).map(|row| row.1.capacity()).unwrap_or_default();
    let mut review = json!({"operation": operation, "proposal": next_proposal});
    if let Some(proposal_id) = next_proposal {
        let changed = state.proposal(proposal_id);
        let (saved, previous) = if changed.is_none() || matches!(operation, "release" | "execute") {
            let domain_state = domain.live_state(&body["state_cell"])?.1;
            (domain_state.proposal(proposal_id).cloned(), Some(domain_state))
        } else {
            (None, None)
        };
        let row = changed.or(saved.as_ref()).context("Missing reviewed proposal")?;
        review["title"] = json!(row.title);
        review["details"] = json!(row.details);
        review["decision"] = decision_view(profile, &row.decision)?;
        review["closes_ms"] = json!(row.closes_ms);
        review["unlock_at_ms"] = json!(
            row.closes_ms
                .max(row.rules.unlock_at_ms)
                .max(previous.as_ref().map_or(state.charter.rules.unlock_at_ms, |prior| prior.charter.rules.unlock_at_ms))
        );
        let owner: Hash = owner.calc_script_hash().unpack();
        let ballot = if operation == "release" { saved.as_ref().unwrap() } else { row };
        if matches!(operation, "propose" | "vote" | "release") {
            let ballot = ballot.ballots.iter().find(|ballot| ballot.owner == owner).context("Missing reviewed ballot")?;
            review["choice"] = json!(choice_name(ballot.choice));
            review["weight"] = json!(ballot.stake.weight.to_string());
            review["power"] = charter_view(&Charter {
                name: state.charter.name.clone(),
                purpose: state.charter.purpose.clone(),
                rules: row.rules.clone(),
            })["rules"]["power"]
                .clone();
            if matches!(row.rules.power, Power::Collectibles(_)) {
                let escrow = domain.script(Role::Escrow { proposal: proposal_id, owner });
                let mut types = if operation == "release" {
                    inputs.iter().map(|(_, cell)| cell).filter(|cell| cell.lock() == escrow).map(coin).collect::<Result<Vec<_>>>()?
                } else {
                    outputs.iter().filter(|cell| cell.lock() == escrow).map(coin).collect::<Result<Vec<_>>>()?
                }.into_iter().filter_map(|cell| cell.type_hash).collect::<Vec<_>>();
                types.sort_unstable();
                ensure!(types.len() as u128 == ballot.stake.weight, "Reviewed voting collectibles differ from the ballot");
                review["voting_collectibles"] = json!(types.iter().map(|hash| hex(hash)).collect::<Vec<_>>());
            }
        }
        if operation == "archive" {
            review["refund_lock"] = json!(hex(&row.proposer));
        }
    }
    let (id, points, transaction) = encode_transaction(
        &body,
        &domain,
        &owner,
        std::mem::take(&mut inputs),
        std::mem::take(&mut outputs),
        action.as_ref(),
        key,
    )?;
    let mut result = domain.view()?;
    result["id"] = json!(id);
    result["inputs"] = json!(points);
    result["transaction"] = transaction;
    result["operation"] = json!(operation);
    result["proposal"] = json!(next_proposal);
    result["fee"] = json!(fee.to_string());
    result["change"] = json!(change.to_string());
    result["state_capacity"] = json!(state_capacity.to_string());
    result["deposit_locked"] = json!(state_capacity.saturating_sub(prior_capacity).to_string());
    result["deposit_returned"] = json!(prior_capacity.saturating_sub(state_capacity).to_string());
    result["charter"] = charter_view(&state.charter);
    result["action_review"] = review;
    result["proposals"] =
        json!(state.proposals.iter().map(|row| proposal_view(profile, &state.charter, row, now)).collect::<Result<Vec<_>>>()?);
    Ok(result)
}
