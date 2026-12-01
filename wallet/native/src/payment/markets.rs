use serde::Serialize;
use stem_ledger::lineage::{self, Command, Head, LineageProof, LineageRef, Target};

use super::*;
use crate::proofs;

const ACCOUNTS: usize = 4;
const ORDER_SLOTS: usize = 16;
const BALANCES_AT: usize = 24 + ACCOUNTS * 32;
const ORDERS_AT: usize = BALANCES_AT + ACCOUNTS * 16;
const BOOK_SIZE: usize = ORDERS_AT + ORDER_SLOTS * 26;

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Program {
    code: H256,
    dep: JsonPoint,
}

impl Program {
    fn validate(&self) -> Result<()> {
        ensure!(self.code != H256::default() && !OutPoint::from(self.dep.clone()).is_null(), "Missing market code or dependency");
        Ok(())
    }

    fn hash(&self) -> Byte32 {
        self.code.pack()
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Config {
    marker: Program,
    fee_lock: Program,
    venues: Vec<Venue>,
}

#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(rename_all = "snake_case")]
enum MarketKind {
    Amm,
    Clob,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Venue {
    name: String,
    base: String,
    quote: String,
    kind: MarketKind,
    head: H256,
    executor: Program,
    position: Option<H256>,
    reserve: Option<Program>,
}

impl Config {
    pub(super) fn validate(&self) -> Result<()> {
        self.marker.validate()?;
        self.fee_lock.validate()?;
        ensure!(self.marker.dep != self.fee_lock.dep, "Market Lock and marker must be distinct");
        ensure!((1..=16).contains(&self.venues.len()), "Configure one to sixteen markets");
        let mut ids = HashSet::new();
        for venue in &self.venues {
            venue.executor.validate()?;
            ensure!(venue.head != H256::default() && ids.insert(&venue.head), "Missing or duplicate market Head");
            ensure!(!venue.name.trim().is_empty() && venue.name.len() <= 72, "Invalid market name");
            ensure!(
                [&venue.base, &venue.quote].iter().all(|symbol| (1..=12).contains(&symbol.len())
                    && symbol.bytes().all(|value| value.is_ascii_alphanumeric() || value == b'-'))
                    && venue.base != venue.quote,
                "Invalid market asset symbols"
            );
            if venue.kind == MarketKind::Amm {
                venue.reserve.as_ref().context("AMM requires a reserve code dependency")?.validate()?;
                ensure!(
                    venue.position.as_ref().is_none_or(|position| *position != H256::default() && *position != venue.head),
                    "Invalid AMM wallet position"
                );
            } else {
                ensure!(venue.position.is_none() && venue.reserve.is_none(), "CLOB participants are recorded in the order book");
            }
            venue.programs(self)?;
        }
        Ok(())
    }

    pub(super) fn lock(&self, owner: &[u8; 20]) -> Script {
        lineage::lock(&self.fee_lock.hash(), owner, false)
    }

    pub(super) fn fee_dep(&self, raw: Option<&str>) -> Result<(OutPoint, Cell)> {
        let point: OutPoint = self.fee_lock.dep.clone().into();
        let cell = code_cell(raw, &point, &self.fee_lock.hash())?;
        Ok((point, cell))
    }
}

impl Venue {
    fn programs<'a>(&'a self, config: &'a Config) -> Result<Vec<&'a Program>> {
        let programs: Vec<_> = [&config.marker, &config.fee_lock, &self.executor].into_iter().chain(self.reserve.iter()).collect();
        let mut seen = HashSet::new();
        ensure!(programs.iter().all(|program| seen.insert(OutPoint::from(program.dep.clone()))), "Market dependencies overlap");
        Ok(programs)
    }

    fn ids(&self) -> Vec<Byte32> {
        std::iter::once(self.head.pack()).chain(self.position.iter().map(Pack::pack)).collect()
    }
}

fn deployment(profile: &Profile) -> Result<&Config> {
    profile.markets.as_ref().context("No STEM markets in this network profile")
}

fn venue<'a>(config: &'a Config, id: &str) -> Result<&'a Venue> {
    let id = unhex(id)?;
    config.venues.iter().find(|market| market.head.as_bytes() == id).context("Unknown STEM market")
}

fn metadata(venue: &Venue) -> Value {
    json!({"id": venue.head, "name": venue.name, "base": venue.base, "quote": venue.quote, "kind": venue.kind})
}

pub(crate) fn routes(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let Some(config) = &profile.markets else { return Ok(Value::Null) };
    let owner = JsonBytes::deserialize(&body["sender_args"])?;
    let lock = config.lock(&owner.as_bytes().try_into()?);
    Ok(json!({
        "marker_code": config.marker.code, "fee_lock_hash": hex(lock.calc_script_hash().as_slice()),
        "fee_lock_dep": config.fee_lock.dep, "venues": config.venues.iter().map(metadata).collect::<Vec<_>>()
    }))
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct QuoteContext {
    height: u64,
    heads: Vec<QuoteHead>,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct QuoteHead {
    record: JsonBytes,
    cell: JsonBytes,
}

fn optional_bytes(row: &Value, key: &str) -> Result<Option<Vec<u8>>> {
    row[key].as_str().map(unhex).transpose()
}

pub(crate) fn snapshot(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let config = deployment(&profile)?;
    let market = venue(config, body["market"].as_str().context("Select a market")?)?;
    let owner = JsonBytes::deserialize(&body["sender_args"])?;
    let payer = config.lock(&owner.as_bytes().try_into()?).calc_script_hash().unpack();
    let ids = market.ids();
    let query: Vec<_> = ids.iter().flat_map(|id| id.as_slice().iter().copied()).collect();
    let reply = proofs::query(body, "/stem/wallet-market-heads", 0, &query)?;
    let height = reply["height"].as_u64().context("Missing market checkpoint height")?;
    let rows = reply["value"].as_array().context("Missing market proofs")?;
    ensure!(rows.len() == ids.len(), "Market proof count differs");
    let header = proofs::certified(body, &profile, height)?;
    let mut heads = Vec::new();
    for (index, (id, row)) in ids.into_iter().zip(rows).enumerate() {
        let reference = LineageRef::new(id, None)?;
        let record = optional_bytes(row, "record")?;
        let cell = optional_bytes(row, "cell")?;
        let cell_path = optional_bytes(row, "cell_proof")?;
        let proof = optional_bytes(row, "proof")?.context("Missing market SystemRoot proof")?;
        let proof = LineageProof::decode(record.as_deref(), &proof, cell.as_deref(), cell_path.as_deref())?;
        ensure!(
            proof.verify(&profile.stem.network, header.header(), &reference, &config.marker.hash()),
            "Market state differs from the certified Header"
        );
        match (record, cell) {
            (Some(record), Some(cell)) => {
                heads.push(QuoteHead { record: JsonBytes::from_vec(record), cell: JsonBytes::from_vec(cell) })
            }
            _ if index > 0 => (),
            _ => anyhow::bail!("Market has no live Head"),
        }
    }
    let context = QuoteContext { height, heads };
    let heads = checked_heads(&context, config, market)?;
    let state = match market.kind {
        MarketKind::Amm => {
            let reserve = Reserve::read(&heads[0].1)?;
            ensure!(reserve.owner == [0; 32] && !reserve.trader, "Invalid AMM pool reserve");
            let position = heads.get(1).map(|(_, cell)| Reserve::read(cell)).transpose()?;
            let personal = position.filter(|position| position.trader && position.owner == payer);
            json!({
                "can_trade": personal.is_some(), "pool": reserve.amounts.map(|amount| amount.to_string()),
                "inventory": personal.map(|position| position.amounts.map(|amount| amount.to_string()))
            })
        }
        MarketKind::Clob => Book::read(&heads[0].1)?.snapshot(&payer),
    };
    Ok(json!({ "height": height, "state": state, "context": context }))
}

fn checked_heads(context: &QuoteContext, config: &Config, market: &Venue) -> Result<Vec<(Head, Cell)>> {
    let ids = market.ids();
    ensure!(context.height != 0 && (1..=ids.len()).contains(&context.heads.len()), "Invalid market quote context");
    context
        .heads
        .iter()
        .zip(ids)
        .map(|(material, id)| {
            let head = Head::decode(material.record.as_bytes())?;
            let (point, live) = record::decode_cell(material.cell.as_bytes())?;
            ensure!(
                head.out_point == point
                    && head.executor == market.executor.hash()
                    && lineage::matches_head(&live, &config.marker.hash(), &id),
                "Market Head identity or Executor changed"
            );
            let lock = live.cell.lock();
            let role = lock.args().raw_data();
            ensure!(
                lock.code_hash() == config.fee_lock.hash()
                    && lock.hash_type() == ScriptHashType::Data.into()
                    && role.len() == 21
                    && role[0] == 1,
                "Market Head Lock differs from this deployment"
            );
            if let Some(program) = &market.reserve {
                let types: HashSet<_> = live.cell.type_scripts().collect();
                let required = [
                    lineage::marker(&config.marker.hash(), &id),
                    account::script(&program.hash(), ScriptHashType::Data, &[0]),
                    account::script(&program.hash(), ScriptHashType::Data, &[1]),
                ];
                ensure!(
                    types.len() == 3 && required.iter().all(|kind| types.contains(kind)),
                    "AMM Reserve Types differ from this deployment"
                );
            } else {
                ensure!(live.cell.type_scripts().len() == 1, "Unexpected Types on CLOB Head");
            }
            Ok((head, live.cell))
        })
        .collect()
}

struct Reserve {
    amounts: [u128; 2],
    trader: bool,
    owner: [u8; 32],
}

impl Reserve {
    fn read(cell: &Cell) -> Result<Self> {
        let data = cell.data();
        ensure!(data.len() == 65 && data[32] <= 1, "Malformed AMM reserve");
        Ok(Self {
            amounts: [u128::from_le_bytes(data[..16].try_into()?), u128::from_le_bytes(data[16..32].try_into()?)],
            trader: data[32] == 1,
            owner: data[33..].try_into()?,
        })
    }
}

#[derive(Clone, Copy)]
struct Order {
    id: u64,
    price: u64,
    size: u64,
    owner: usize,
    ask: bool,
}

struct Book {
    actors: [[u8; 32]; ACCOUNTS],
    inventory: [[u64; 2]; ACCOUNTS],
    next_id: u64,
    fills: u64,
    traded: u64,
    orders: Vec<Order>,
}

fn number(raw: &[u8]) -> u64 {
    u64::from_le_bytes(raw.try_into().expect("checked CLOB field width"))
}

impl Book {
    fn read(cell: &Cell) -> Result<Self> {
        let raw = cell.data();
        ensure!(raw.len() == BOOK_SIZE, "Malformed CLOB state");
        let mut actors = [[0; 32]; ACCOUNTS];
        let mut unique = HashSet::new();
        for (actor, bytes) in actors.iter_mut().zip(raw[24..BALANCES_AT].chunks_exact(32)) {
            *actor = bytes.try_into()?;
            ensure!(unique.insert(*actor), "Duplicate CLOB participant");
        }
        let mut inventory = [[0; 2]; ACCOUNTS];
        for (balance, bytes) in inventory.iter_mut().zip(raw[BALANCES_AT..ORDERS_AT].chunks_exact(16)) {
            *balance = [number(&bytes[..8]), number(&bytes[8..])];
        }
        let next_id = number(&raw[..8]);
        ensure!(next_id != 0, "Invalid CLOB next order ID");
        let mut orders = Vec::new();
        let mut ids = HashSet::new();
        for slot in raw[ORDERS_AT..].chunks_exact(26) {
            let id = number(&slot[..8]);
            if id != 0 {
                let (price, size, owner, side) = (number(&slot[8..16]), number(&slot[16..24]), usize::from(slot[24]), slot[25]);
                ensure!(
                    id < next_id && ids.insert(id) && price != 0 && size != 0 && owner < ACCOUNTS && side <= 1,
                    "Invalid CLOB order"
                );
                orders.push(Order { id, price, size, owner, ask: side == 1 });
            }
        }
        orders.sort_unstable_by_key(|order| (order.ask, if order.ask { order.price } else { u64::MAX - order.price }, order.id));
        Ok(Self { actors, inventory, next_id, fills: number(&raw[8..16]), traded: number(&raw[16..24]), orders })
    }

    fn actor(&self, payer: &[u8; 32]) -> Option<usize> {
        self.actors.iter().position(|actor| actor == payer)
    }

    fn snapshot(&self, payer: &[u8; 32]) -> Value {
        let actor = self.actor(payer);
        let orders: Vec<_> = self
            .orders
            .iter()
            .map(|order| {
                json!({
                    "id": order.id.to_string(), "price": order.price.to_string(), "size": order.size.to_string(),
                    "ask": order.ask, "mine": actor == Some(order.owner),
                })
            })
            .collect();
        json!({
            "can_trade": actor.is_some(), "inventory": actor.map(|index| self.inventory[index].map(|amount| amount.to_string())),
            "fills": self.fills.to_string(), "traded": self.traded.to_string(), "orders": orders,
        })
    }

    fn preview(&self, actor: usize, ask: bool, price: u64, size: u64) -> Result<(u64, u64)> {
        ensure!(price > 0 && size > 0, "Order price and size must be positive");
        let collateral = if ask { size } else { price.checked_mul(size).context("Order notional exceeds the CLOB range")? };
        ensure!(self.inventory[actor][usize::from(!ask)] >= collateral, "Insufficient CLOB collateral");
        self.next_id.checked_add(1).context("CLOB order IDs are exhausted")?;
        let mut left = size;
        let mut freed = 0;
        let mut notional = 0u64;
        for maker in
            self.orders.iter().filter(|maker| maker.ask != ask && if ask { maker.price >= price } else { maker.price <= price })
        {
            if left == 0 {
                break;
            }
            ensure!(maker.owner != actor, "The order would cross your own resting order");
            let fill = left.min(maker.size);
            notional = notional
                .checked_add(fill.checked_mul(maker.price).context("Fill notional exceeds the CLOB range")?)
                .context("Fill notional exceeds the CLOB range")?;
            freed += usize::from(fill == maker.size);
            left -= fill;
        }
        ensure!(left == 0 || self.orders.len() - freed < ORDER_SLOTS, "The CLOB has no free order slots");
        Ok((size - left, notional))
    }
}

const EXECUTOR_CYCLES: u64 = 600_000;
const VALIDATION_CYCLES: u64 = 5_000_000;
const QUOTE_WINDOW: u64 = 128;

#[derive(Deserialize)]
#[serde(tag = "operation", rename_all = "snake_case", deny_unknown_fields)]
enum Trade {
    Swap { sell_base: bool, amount: String, slippage_bps: u16 },
    Place { ask: bool, size: String, price: String },
    Cancel { order: String },
}

#[derive(Deserialize)]
struct TradeDraft {
    #[serde(flatten)]
    funds: Funds,
    market: String,
    context: QuoteContext,
    trade: Trade,
    fee: String,
    dependencies: Vec<String>,
    bond_per_byte: u64,
    state_overhead: u64,
}

fn atoms(value: &str) -> Result<u128> {
    let value = value.trim();
    ensure!(!value.is_empty() && value.bytes().all(|byte| byte.is_ascii_digit()), "Enter a whole number of asset atoms");
    let amount = value.parse().context("Market amount is out of range")?;
    ensure!(amount > 0, "Market amounts must be positive");
    Ok(amount)
}

fn swap_quote(reserve: &[u128; 2], sell: usize, amount: u128) -> Result<u128> {
    ensure!(!reserve.contains(&0), "AMM pool has no liquidity");
    let denominator = reserve[sell].checked_add(amount).context("AMM reserve overflow")?;
    let expected = amount.checked_mul(reserve[1 - sell]).context("AMM quote multiplication overflow")? / denominator;
    ensure!(expected > 0, "Swap amount produces zero output");
    Ok(expected)
}

fn terms(trade: Trade, market: &Venue, heads: &[(Head, Cell)], payer: &[u8; 32]) -> Result<(Bytes, Value)> {
    match trade {
        Trade::Swap { sell_base, amount, slippage_bps } => {
            ensure!(market.kind == MarketKind::Amm && slippage_bps <= 5_000, "Choose an AMM with a slippage limit of 0–5,000 bps");
            let pool = Reserve::read(&heads[0].1)?;
            let position = Reserve::read(&heads.get(1).context("This wallet has no funded AMM position")?.1)?;
            ensure!(
                !pool.trader && pool.owner == [0; 32] && position.trader && position.owner == *payer,
                "AMM position is not controlled by this wallet"
            );
            let sell = usize::from(!sell_base);
            let amount = atoms(&amount)?;
            ensure!(position.amounts[sell] >= amount, "Insufficient AMM position inventory");
            let expected = swap_quote(&pool.amounts, sell, amount)?;
            position.amounts[1 - sell].checked_add(expected).context("AMM position would overflow")?;
            let retained = u128::from(10_000 - slippage_bps);
            let minimum = ((expected / 10_000) * retained + ((expected % 10_000) * retained).div_ceil(10_000)).max(1);
            let payload = [&amount.to_le_bytes()[..], &minimum.to_le_bytes(), &[sell as u8]].concat();
            let (sold, bought) = if sell_base { (&market.base, &market.quote) } else { (&market.quote, &market.base) };
            Ok((
                Bytes::from(payload),
                json!({
                    "operation": "swap", "sold": sold, "bought": bought, "amount": amount.to_string(),
                    "expected": expected.to_string(), "minimum": minimum.to_string(), "slippage_bps": slippage_bps,
                }),
            ))
        }
        Trade::Place { ask, size, price } => {
            ensure!(market.kind == MarketKind::Clob, "Choose an order book for a limit order");
            let book = Book::read(&heads[0].1)?;
            let actor = book.actor(payer).context("This wallet is not a funded participant in the CLOB")?;
            let size = u64::try_from(atoms(&size)?)?;
            let price = u64::try_from(atoms(&price)?)?;
            let (filled, notional) = book.preview(actor, ask, price, size)?;
            let payload = [&[0, u8::from(ask)][..], &price.to_le_bytes(), &size.to_le_bytes()].concat();
            Ok((
                Bytes::from(payload),
                json!({
                    "operation": "place", "ask": ask, "size": size.to_string(), "price": price.to_string(),
                    "filled": filled.to_string(), "resting": (size - filled).to_string(), "notional": notional.to_string(),
                    "collateral": if ask { size.to_string() } else { (price * size).to_string() },
                }),
            ))
        }
        Trade::Cancel { order } => {
            ensure!(market.kind == MarketKind::Clob, "Choose an order book to cancel an order");
            let book = Book::read(&heads[0].1)?;
            let actor = book.actor(payer).context("This wallet does not participate in the CLOB")?;
            let id = u64::try_from(atoms(&order)?)?;
            let order = book
                .orders
                .iter()
                .find(|order| order.id == id && order.owner == actor)
                .context("This wallet does not have that resting order")?;
            let payload = [&[1, 0][..], &id.to_le_bytes(), &[0; 8]].concat();
            Ok((
                Bytes::from(payload),
                json!({
                    "operation": "cancel", "order": id.to_string(), "ask": order.ask,
                    "price": order.price.to_string(), "size": order.size.to_string(),
                }),
            ))
        }
    }
}

fn dependencies(programs: &[&Program], encoded: &[String]) -> Result<Vec<CellDep>> {
    ensure!(programs.len() == encoded.len(), "Market code dependencies are incomplete");
    programs
        .iter()
        .zip(encoded)
        .map(|(program, raw)| {
            let point: OutPoint = program.dep.clone().into();
            code_cell(Some(raw), &point, &program.hash())?;
            Ok(CellDep::new_builder().out_point(point).dep_type(DepType::Code).build())
        })
        .collect()
}

pub(crate) fn programs(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let config = deployment(&profile)?;
    let market = venue(config, body["market"].as_str().context("Select a market")?)?;
    Ok(json!(market.programs(config)?))
}

pub(crate) fn fee_balance(body: Value) -> Result<Value> {
    let funds = Funds::deserialize(body)?;
    let config = deployment(&funds.profile)?;
    let cells = funds.stem_for(&config.lock(&funds.sender()?))?;
    Ok(json!({ "balance": total(cells.iter().map(|(_, cell)| cell.capacity()))?.to_string() }))
}

pub(crate) fn trade(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    let draft = TradeDraft::deserialize(body)?;
    let profile = &draft.funds.profile;
    profile.validate()?;
    let config = deployment(profile)?;
    let market = venue(config, &draft.market)?;
    let owner = draft.funds.sender()?;
    if let Some(key) = key {
        ensure!(account::arguments(key) == owner, "Wallet owner changed");
    }
    let fee_lock = config.lock(&owner);
    let heads = checked_heads(&draft.context, config, market)?;
    let (payload, terms) = terms(draft.trade, market, &heads, &fee_lock.calc_script_hash().unpack())?;
    let fee = amount(&draft.fee)?;
    ensure!(fee > 0, "Trading fee must be positive");
    let policy = CapacityPolicy { bond_per_byte: draft.bond_per_byte, state_overhead: draft.state_overhead };
    let minimum = policy.bond(plain_stem(0, fee_lock.clone())?.as_slice().len())?;
    let required = total([minimum, fee])?;
    let (point, cell) = draft
        .funds
        .stem_for(&fee_lock)?
        .into_iter()
        .filter(|(_, cell)| cell.capacity() >= required)
        .min_by_key(|(point, cell)| (cell.capacity(), point.clone()))
        .context("Fund a trading fee Cell large enough for the fee and its remaining storage bond")?;
    let expires = total([draft.context.height, QUOTE_WINDOW])?;
    let ids = market.ids();
    let mut targets = heads
        .iter()
        .zip(ids)
        .map(|((_, cell), id)| {
            Ok(Target { reference: LineageRef::new(id, None)?, latest_bounds: None, min_capacity: cell.capacity() })
        })
        .collect::<Result<Vec<_>>>()?;
    targets.sort_unstable_by(|a, b| a.reference.id().cmp(b.reference.id()));
    let tx = Transaction::new_lineage_command(
        dependencies(&market.programs(config)?, &draft.dependencies)?,
        point.clone(),
        expires,
        Command {
            targets,
            executor: market.executor.hash(),
            executor_dep: market.executor.dep.clone().into(),
            executor_cycles: EXECUTOR_CYCLES,
            validation_cycles: VALIDATION_CYCLES,
            fee,
            payload,
        },
    )?;
    let id = tx.id(&profile.stem.network);
    let transaction = if let Some(key) = key {
        let digest = tx.lineage_signing_digest(&profile.stem.network, &cell)?;
        let seal = account::sign(key, digest.unpack());
        let tx =
            tx.with_witnesses(vec![GroupWitness { group_index: 0, proof_data: Bytes::new(), seal: Bytes::copy_from_slice(&seal) }])?;
        Some(hex(tx.as_slice()))
    } else {
        None
    };
    Ok(json!({
        "id": hex(id.as_slice()), "transaction": transaction, "inputs": [JsonPoint::from(point)],
        "fee": fee.to_string(), "change": (cell.capacity() - fee).to_string(),
        "market": metadata(market), "terms": terms, "height": draft.context.height, "expires": expires,
    }))
}
