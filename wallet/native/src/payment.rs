use std::collections::{BTreeMap, HashSet};

use anyhow::{Context, Result, ensure};
use ckb_hash::{blake2b_256, new_blake2b};
use ckb_jsonrpc_types::{CellOutput as JsonOutput, JsonBytes, OutPoint as JsonPoint, Script as JsonScript, Transaction as JsonTx};
use ckb_types::{
    H256,
    bytes::Bytes,
    core::{Capacity, DepType, ScriptHashType, TransactionBuilder, TransactionView},
    packed::{Byte32, CellDep, CellInput as CkbInput, CellOutput, OutPoint, Script, WitnessArgs},
    prelude::*,
};
use serde::Deserialize;
use serde_json::{Value, json};
use stem_ledger::{CapacityPolicy, Cell, CellInput, GroupAction, GroupMessage, GroupWitness, Transaction, protocol::Lane, record};

use crate::account::{self, WalletKey};

pub(crate) mod intercell;
pub(crate) mod batch;
pub(crate) mod capped;
pub(crate) mod contract;
pub(crate) mod collectible;
pub(crate) mod governance;
pub(crate) mod markets;
pub(crate) mod spore;
pub(crate) mod spaces;
pub(crate) mod stem_spaces;
pub(crate) mod staking;
pub(crate) mod vault;
pub(crate) mod xudt;
pub(crate) mod watch;

const MAX_INPUTS: usize = 64;
const MAX_WALLET_CELLS: usize = 4096;

pub(crate) fn hex(bytes: &[u8]) -> String {
    format!("0x{}", hex::encode(bytes))
}

pub(crate) fn unhex(value: &str) -> Result<Vec<u8>> {
    Ok(hex::decode(value.strip_prefix("0x").unwrap_or(value))?)
}

fn issuance_seed(seed: &[u8; 36]) -> JsonPoint {
    OutPoint::from_slice(seed).expect("A fixed-width asset seed is an OutPoint").into()
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Profile {
    version: u8,
    name: String,
    pub(crate) ckb: Ckb,
    pub(crate) stem: Stem,
    pub(crate) bridge: Option<Bridge>,
    pub(crate) checkpoint: Option<Checkpoint>,
    pub(crate) staking: Option<staking::Deployment>,
    pub(crate) markets: Option<markets::Config>,
    pub(crate) capped_token: Option<AssetProgram>,
    pub(crate) intent_lock: Option<AssetProgram>,
    pub(crate) collectible: Option<AssetProgram>,
    pub(crate) shared_vault: Option<stem_spaces::Deployment>,
    pub(crate) governance: Option<AssetProgram>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct AssetProgram {
    #[serde(deserialize_with = "hash")]
    code_hash: Byte32,
    dep: JsonPoint,
}

impl AssetProgram {
    fn validate(&self, stem: &Stem) -> Result<()> {
        ensure!(self.code_hash != Byte32::default() && self.code_hash != stem.lock_code &&
            !OutPoint::from(self.dep.clone()).is_null() && self.dep != stem.lock_dep,
            "Invalid native asset dependency");
        Ok(())
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Ckb {
    pub(crate) hrp: String,
    rpc: String,
    pub(crate) genesis: H256,
    secp_dep: JsonPoint,
    light_client: Option<CkbLight>,
    #[serde(default)]
    payment_tokens: Vec<xudt::CkbToken>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct CkbLight {
    spec: String,
    sha256: String,
    peer: String,
    tunnel: String,
}

impl CkbLight {
    fn validate(&self) -> Result<()> {
        ensure!(self.spec.starts_with("https://") && self.spec.len() <= 1024 &&
            self.tunnel.starts_with("wss://") && self.tunnel.len() <= 1024 &&
            self.sha256.len() == 64 && self.sha256.bytes().all(|byte| byte.is_ascii_hexdigit() && !byte.is_ascii_uppercase()) &&
            (46..=64).contains(&self.peer.len()) && self.peer.bytes().all(|byte| byte.is_ascii_alphanumeric()),
            "Invalid CKB light client configuration");
        Ok(())
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Stem {
    host: Option<String>,
    port: Option<u16>,
    https_rpc: Option<String>,
    #[serde(deserialize_with = "hash")]
    pub(crate) network: Byte32,
    #[serde(deserialize_with = "hash")]
    pub(crate) lock_code: Byte32,
    lock_dep: JsonPoint,
    #[serde(deserialize_with = "hash")]
    pub(crate) genesis: Byte32,
    pub(crate) committee: JsonBytes,
    pub(crate) header_dep_age: Option<u64>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Bridge {
    pub(crate) checkpoint_type: JsonScript,
    pub(crate) confirmations: u64,
    pub(crate) vault_type: JsonScript,
    payout_vault_dep: Option<JsonPoint>,
    #[serde(deserialize_with = "hash")]
    burn_code: Byte32,
    #[serde(default)]
    tokens: Vec<xudt::Token>,
    #[serde(default)]
    spores: Vec<spore::Route>,
    reference_authority: Option<intercell::ReferenceAuthority>,
    intercell: Option<intercell::Deployment>,
    intercell_mailbox_code: Option<H256>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Checkpoint {
    pub(crate) checkpoint_type: JsonScript,
    pub(crate) confirmations: u64,
}

fn hash<'de, D: serde::Deserializer<'de>>(input: D) -> std::result::Result<Byte32, D::Error> {
    H256::deserialize(input).map(|hash| hash.pack())
}

impl Profile {
    pub(crate) fn read(body: &Value) -> Result<Self> {
        let profile = Self::deserialize(body)?;
        profile.validate()?;
        Ok(profile)
    }

    fn validate(&self) -> Result<()> {
        ensure!(self.version == 1 && !self.name.trim().is_empty() && self.name.len() <= 96, "Invalid network profile name or version");
        ensure!(matches!(self.ckb.hrp.as_str(), "ckb" | "ckt"), "CKB address prefix must be ckb or ckt");
        ensure!(
            self.ckb.rpc.len() <= 1024 && (self.ckb.rpc.starts_with("https://") || self.ckb.rpc.starts_with("http://")),
            "CKB RPC must be an HTTP(S) URL"
        );
        if let Some(light_client) = &self.ckb.light_client {
            light_client.validate()?;
        }
        match (&self.stem.host, self.stem.port, &self.stem.https_rpc) {
            (Some(host), Some(port), None) => ensure!(
                !host.is_empty() && host.len() <= 253 && port != 0
                    && host.bytes().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'-' | b':')),
                "Invalid STEM node host or port",
            ),
            (None, None, Some(rpc)) => ensure!(
                rpc.len() <= 1024 && rpc.starts_with("https://") && rpc.len() > "https://".len(),
                "Stem RPC must be an HTTPS URL",
            ),
            _ => anyhow::bail!("Provide one Stem endpoint: an HTTPS RPC URL or a host and port"),
        }
        ensure!(
            self.ckb.genesis != H256::default() && self.stem.network != Byte32::default() && self.stem.lock_code != Byte32::default(),
            "Network and Lock hashes must be configured"
        );
        crate::proofs::verifier(self)?;
        ensure!(self.stem.header_dep_age.is_none_or(|age| age > 0), "Invalid STEM Header Dep horizon");
        if let Some(bridge) = &self.bridge {
            crate::proofs::bridge_policy(self, bridge, &bridge.vault_type)?;
            xudt::validate(self, bridge)?;
            spore::validate(self, bridge)?;
            intercell::validate(bridge)?;
            ensure!(bridge.burn_code != Byte32::default() && bridge.burn_code != self.stem.lock_code, "Invalid bridge Burn Lock");
        }
        xudt::validate_ckb_tokens(self)?;
        if let Some(checkpoint) = &self.checkpoint {
            ensure!(self.bridge.is_none(), "Configure the checkpoint in the bridge or on its own");
            crate::proofs::checkpoint_policy(self, &checkpoint.checkpoint_type, checkpoint.confirmations)?;
        }
        if let Some(staking) = &self.staking {
            staking.validate(self)?;
        }
        if let Some(markets) = &self.markets {
            markets.validate()?;
        }
        for program in self.capped_token.iter().chain(&self.collectible).chain(&self.governance) {
            program.validate(&self.stem)?;
        }
        if let Some(intent) = &self.intent_lock {
            intent.validate(&self.stem)?;
            let capped = self.capped_token.as_ref().context("Token swaps require a capped-token deployment")?;
            ensure!(intent.dep != capped.dep && intent.code_hash != capped.code_hash, "Token swaps require a distinct Intent Lock");
        }
        if let Some(vault) = &self.shared_vault {
            vault.validate(&self.stem)?;
        }
        Ok(())
    }

    pub(crate) fn lane_id(&self, asset: Option<&str>) -> Result<[u8; 32]> {
        let bridge = self.bridge.as_ref().context("This profile has no CKB bridge")?;
        let token = asset.map(|id| self.token(id)).transpose()?;
        let vault: Script = token.map_or(&bridge.vault_type, |token| &token.vault_type).clone().into();
        Ok(stem_bridge_wire::lane_id(
            self.ckb.genesis.as_bytes().try_into()?,
            &vault.calc_script_hash().unpack(),
            token.map(xudt::Token::id).as_ref(),
        ))
    }

    fn token(&self, id: &str) -> Result<&xudt::Token> {
        let id: [u8; 32] = unhex(id)?.try_into().ok().context("Invalid L1 Type hash")?;
        self.bridge
            .as_ref()
            .context("This profile has no CKB bridge")?
            .tokens
            .iter()
            .find(|token| token.id() == id)
            .context("xUDT has no lane in this profile")
    }
}

pub(crate) fn route(body: &Value) -> Result<Value> {
    let profile = Profile::read(body)?;
    Ok(json!(hex(&profile.lane_id(None)?)))
}

pub(crate) fn vault_point(body: &Value) -> Result<Value> {
    let lane = unhex(body["record"].as_str().context("Missing native bridge lane record")?)?;
    let (lane, _) = Lane::decode(&lane)?;
    Ok(serde_json::to_value(JsonPoint::from(lane.vault))?)
}

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "snake_case")]
enum Kind {
    Ckb,
    Stem,
    CkbBatch,
    StemBatch,
    CkbConsolidate,
    StemConsolidate,
    Deposit,
    Withdraw,
    Intercell,
    IntercellCkb,
    IntercellReceive,
    IntercellCkbReceive,
    SporeDeposit,
    SporeReturn,
    SporeImport,
    SporeSend,
    StakeRegister,
    StakeIncrease,
    StakeExit,
    StakeWithdraw,
    Delegate,
    DelegateReduce,
    DelegateWithdraw,
    DelegateWithdrawRetired,
    MarketFund,
    MarketSweep,
}

impl Kind {
    fn on_ckb(self) -> bool {
        matches!(self, Self::Ckb | Self::CkbBatch | Self::CkbConsolidate | Self::Deposit | Self::SporeDeposit | Self::IntercellCkb | Self::IntercellCkbReceive)
            || self.staking()
    }

    fn consolidation(self) -> bool {
        matches!(self, Self::CkbConsolidate | Self::StemConsolidate)
    }

    fn batch(self) -> bool {
        matches!(self, Self::CkbBatch | Self::StemBatch)
    }

    fn staking(self) -> bool {
        matches!(
            self,
            Self::StakeRegister
                | Self::StakeIncrease
                | Self::StakeExit
                | Self::StakeWithdraw
                | Self::Delegate
                | Self::DelegateReduce
                | Self::DelegateWithdraw
                | Self::DelegateWithdrawRetired
        )
    }
}

#[derive(Deserialize)]
struct Funds {
    profile: Profile,
    sender_args: JsonBytes,
    #[serde(default)]
    ckb_cells: Vec<CkbCell>,
    #[serde(default)]
    stem_cells: Vec<String>,
}

impl Funds {
    fn sender(&self) -> Result<[u8; 20]> {
        self.sender_args.as_bytes().try_into().context("Invalid wallet owner")
    }

    fn ckb(&self) -> Result<Vec<(OutPoint, u64)>> {
        let lock = account::ckb_lock(self.sender()?);
        plain_ckb_cells(&self.ckb_cells, &lock)
    }

    fn stem(&self) -> Result<Vec<(OutPoint, Cell)>> {
        let lock = account::stem_lock(&self.profile.stem.lock_code, self.sender()?);
        self.stem_for(&lock)
    }

    fn stem_for(&self, lock: &Script) -> Result<Vec<(OutPoint, Cell)>> {
        plain_stem_cells(&self.stem_cells, lock)
    }
}

fn plain_ckb_cells(cells: &[CkbCell], lock: &Script) -> Result<Vec<(OutPoint, u64)>> {
    ensure!(cells.len() <= MAX_WALLET_CELLS, "Too many CKB cells");
    let mut seen = HashSet::new();
    let mut result = Vec::new();
    for cell in cells {
        let output: CellOutput = cell.output.clone().into();
        if output.lock() == *lock && output.type_().is_none() && cell.output_data.as_bytes().is_empty() {
            let point: OutPoint = cell.out_point.clone().into();
            ensure!(seen.insert(point.clone()), "Duplicate CKB cell");
            result.push((point, output.capacity().unpack()));
        }
    }
    Ok(result)
}

fn plain_stem_cells(cells: &[String], lock: &Script) -> Result<Vec<(OutPoint, Cell)>> {
    ensure!(cells.len() <= MAX_WALLET_CELLS, "Too many STEM cells");
    let mut seen = HashSet::new();
    let mut result = Vec::new();
    for raw in cells {
        let (point, record) = record::decode_cell(&unhex(raw)?)?;
        let cell = record.cell;
        if cell.lock() == *lock && cell.type_scripts().len() == 0 && cell.data().is_empty() {
            ensure!(seen.insert(point.clone()), "Duplicate STEM cell");
            result.push((point, cell));
        }
    }
    Ok(result)
}

#[derive(Clone, Deserialize)]
struct CkbCell {
    out_point: JsonPoint,
    output: JsonOutput,
    output_data: JsonBytes,
}

#[derive(Deserialize)]
struct Draft {
    #[serde(flatten)]
    funds: Funds,
    kind: Kind,
    recipient: String,
    amount: String,
    fee: String,
    #[serde(default)]
    bond_per_byte: u64,
    #[serde(default)]
    state_overhead: u64,
    vault_point: Option<JsonPoint>,
    vault_tx: Option<JsonTx>,
    stem_code: Option<String>,
    ccc_transaction: Option<JsonBytes>,
    payload: Option<String>,
    message_nonce: Option<u64>,
    asset_id: Option<String>,
    token_amount: Option<String>,
    wrapped_cell: Option<String>,
    spore: Option<spore::Inputs>,
    intercell_material: Option<intercell::Inputs>,
    staking: Option<staking::Inputs>,
    trade_fee_code: Option<String>,
    #[serde(default = "single_output")]
    fee_cells_count: u64,
    funding: Option<Funding>,
    batch: Option<batch::DraftPayment>,
    #[serde(default)]
    consolidation_code: Vec<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Funding {
    #[serde(default)]
    maximum: bool,
    #[serde(default)]
    exclude: bool,
    inputs: Option<Vec<String>>,
}

fn single_output() -> u64 {
    1
}

fn amount(text: &str) -> Result<u64> {
    u64::try_from(fixed_amount(text, 8)?).context("CKB amount is out of range")
}

fn fixed_amount(text: &str, decimals: u8) -> Result<u128> {
    let value = text.trim();
    let (integer, fraction) = value.split_once('.').unwrap_or((value, ""));
    ensure!(
        !integer.is_empty()
            && integer.bytes().all(|b| b.is_ascii_digit())
            && fraction.len() <= usize::from(decimals)
            && fraction.bytes().all(|b| b.is_ascii_digit()),
        "Use a decimal amount with up to {decimals} decimal places"
    );
    let whole: u128 = integer.parse().context("Amount is out of range")?;
    let decimal =
        if fraction.is_empty() { 0 } else { fraction.parse::<u128>()? * 10u128.pow(u32::from(decimals) - fraction.len() as u32) };
    whole.checked_mul(10u128.pow(u32::from(decimals))).and_then(|whole| whole.checked_add(decimal)).context("Amount is out of range")
}

fn total(values: impl IntoIterator<Item = u64>) -> Result<u64> {
    values.into_iter().try_fold(0u64, |sum, item| sum.checked_add(item).context("Capacity overflow"))
}

pub(crate) fn balance(body: Value) -> Result<Value> {
    let funds: Funds = serde_json::from_value(body)?;
    let ckb = total(funds.ckb()?.into_iter().map(|(_, capacity)| capacity))?;
    let stem = total(funds.stem()?.into_iter().map(|(_, cell)| cell.capacity()))?;
    Ok(json!({"ckb": ckb.to_string(), "stem": stem.to_string()}))
}

pub(crate) fn balance_inventory(body: Value) -> Result<Value> {
    let on_ckb = match body["chain"].as_str() {
        Some("ckb") => true,
        Some("stem") => false,
        _ => anyhow::bail!("Select a chain for balance details"),
    };
    let funds: Funds = serde_json::from_value(body)?;
    funds.profile.validate()?;
    let sender = funds.sender()?;
    let mut seen = HashSet::new();
    let mut rows = Vec::new();
    let mut add = |point: OutPoint, capacity: u64, plain: bool| -> Result<()> {
        ensure!(seen.insert(point.clone()), "Duplicate balance Cell");
        rows.push(json!({"out_point": JsonPoint::from(point), "capacity": capacity.to_string(), "plain": plain}));
        Ok(())
    };
    if on_ckb {
        ensure!(funds.ckb_cells.len() <= MAX_WALLET_CELLS, "Too many CKB cells");
        let lock = account::ckb_lock(sender);
        for row in funds.ckb_cells {
            let output: CellOutput = row.output.into();
            if output.lock() != lock {
                continue;
            }
            let plain = output.type_().is_none() && row.output_data.as_bytes().is_empty();
            add(row.out_point.into(), output.capacity().unpack(), plain)?;
        }
    } else {
        ensure!(funds.stem_cells.len() <= MAX_WALLET_CELLS, "Too many STEM cells");
        let lock = account::stem_lock(&funds.profile.stem.lock_code, sender);
        for raw in funds.stem_cells {
            let (point, record) = record::decode_cell(&unhex(&raw)?)?;
            let cell = record.cell;
            if cell.lock() != lock {
                continue;
            }
            add(point, cell.capacity(), cell.type_scripts().len() == 0 && cell.data().is_empty())?;
        }
    }
    Ok(json!({"cells": rows}))
}

pub(crate) fn funding_cells(body: Value) -> Result<Value> {
    let on_ckb = match body["chain"].as_str() {
        Some("ckb") => true,
        Some("stem") => false,
        _ => anyhow::bail!("Select a chain for funding Cells"),
    };
    let funds: Funds = serde_json::from_value(body)?;
    funds.profile.validate()?;
    let cells = if on_ckb { funds.ckb()? } else { funds.stem()?.into_iter().map(|(point, cell)| (point, cell.capacity())).collect() };
    let cells: Vec<_> = cells.into_iter().map(|(point, capacity)| {
        json!({"out_point": JsonPoint::from(point), "capacity": capacity.to_string()})
    }).collect();
    Ok(json!({"cells": cells, "input_limit": MAX_INPUTS}))
}

fn select<T>(mut cells: Vec<T>, capacity: impl Fn(&T) -> u64, target: u64, minimum_change: u64) -> Result<(Vec<T>, u64)> {
    if let Some(index) = cells.iter().position(|cell| capacity(cell) == target) {
        return Ok((vec![cells.swap_remove(index)], 0));
    }
    cells.sort_by_key(|cell| std::cmp::Reverse(capacity(cell)));
    let mut selected = Vec::new();
    let mut sum = 0u64;
    for cell in cells.into_iter().take(MAX_INPUTS) {
        sum = sum.checked_add(capacity(&cell)).context("Capacity overflow")?;
        selected.push(cell);
        if let Some(change) = sum.checked_sub(target) {
            if change == 0 || change >= minimum_change {
                return Ok((selected, change));
            }
        }
    }
    ensure!(sum >= target, "Insufficient spendable CKB capacity");
    anyhow::bail!("Change would be below the minimum Cell capacity. Adjust the amount or fee.")
}

struct PaymentFunding<T> {
    inputs: Vec<(OutPoint, T)>,
    change: u64,
    value: u64,
}

fn selected_cells<T>(
    cells: Vec<(OutPoint, T)>, inputs: &[String], exclude: bool,
) -> Result<Vec<(OutPoint, T)>> {
    ensure!((1..=MAX_INPUTS).contains(&inputs.len()), "Select one to {MAX_INPUTS} funding Cells");
    let mut points = HashSet::new();
    let mut selected = Vec::with_capacity(inputs.len());
    let mut available: BTreeMap<_, _> = cells.into_iter().collect();
    for input in inputs {
        let point = OutPoint::from_slice(&unhex(input)?).context("Invalid funding Cell outpoint")?;
        ensure!(points.insert(point.clone()), "A Cell was selected more than once");
        if let Some(cell) = available.remove(&point) {
            selected.push((point, cell));
        } else {
            ensure!(exclude, "A selected Cell is unavailable");
        }
    }
    Ok(if exclude { available.into_iter().collect() } else { selected })
}

pub(crate) fn payment(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    let draft: Draft = serde_json::from_value(body)?;
    draft.funds.profile.validate()?;
    let sender = draft.funds.sender()?;
    if let Some(key) = key {
        ensure!(account::arguments(key) == sender, "Wallet owner changed");
    }
    let value = amount(&draft.amount)?;
    let fee = amount(&draft.fee)?;
    ensure!((1..=16).contains(&draft.fee_cells_count), "Fund one to sixteen trading fee Cells at a time");
    ensure!(draft.fee_cells_count == 1 || matches!(draft.kind, Kind::MarketFund), "Only trading fee funding can split the amount");
    ensure!(draft.kind.batch() == draft.batch.is_some(), "Batch recipients require a batch payment");
    ensure!(draft.kind.consolidation() || draft.consolidation_code.is_empty(), "Unexpected consolidation dependencies");
    if draft.kind.consolidation() {
        ensure!(value == 0 && fee > 0 && draft.asset_id.is_none() && draft.spore.is_none() && draft.staking.is_none()
            && draft.intercell_material.is_none(), "Consolidation requires an exact Cell selection and a positive fee");
        return batch::consolidation::prepare(&draft, fee, key);
    }
    if let Some(batch) = &draft.batch {
        ensure!(value == 0 && draft.asset_id.is_none() && draft.spore.is_none() && draft.staking.is_none()
            && draft.intercell_material.is_none(), "Specify each recipient's assets in the batch");
        return draft.with_funding_details(draft.batch_payment(batch, fee, key)?);
    }
    let maximum = draft.maximum();
    if draft.funding.is_some() {
        ensure!(
            draft.asset_id.is_none() && matches!(draft.kind, Kind::Ckb | Kind::Stem),
            "Funding selection is available for native capacity only"
        );
        ensure!(!maximum || value == 0, "Leave the amount empty to send the maximum");
    }
    if draft.kind.staking() {
        ensure!(draft.asset_id.is_none() && draft.spore.is_none(), "Staking uses CKB capacity");
        return draft.stake(value, fee, key);
    }
    ensure!(draft.staking.is_none(), "Stake inputs require a staking operation");
    if matches!(draft.kind, Kind::SporeDeposit | Kind::SporeReturn | Kind::SporeSend | Kind::SporeImport) {
        ensure!(matches!(draft.kind, Kind::SporeImport) == (value > 0), "Enter native capacity only when importing a Spore");
        return draft.spore_transfer(value, fee, key);
    }
    ensure!(draft.spore.is_none(), "Spore inputs require a Spore operation");
    if matches!(draft.kind, Kind::IntercellCkb | Kind::IntercellReceive | Kind::IntercellCkbReceive) {
        ensure!(value == 0 && fee > 0 && draft.asset_id.is_none(), "Intercell messages carry a fee and no transfer amount");
        return match draft.kind {
            Kind::IntercellCkb => draft.ckb_intercell(fee, key),
            Kind::IntercellCkbReceive => draft.ckb_intercell_receive(fee, key),
            _ => draft.stem_intercell_receive(fee, key),
        };
    }
    ensure!(draft.intercell_material.is_none(), "Mailbox inputs require an Intercell operation");
    if let Some(asset) = draft.asset_id.as_deref() {
        let review = draft.xudt(draft.funds.profile.token(asset)?, value, fee, key)?;
        return if matches!(draft.kind, Kind::Ckb | Kind::Stem) { draft.with_funding_details(review) } else { Ok(review) };
    }
    ensure!(fee > 0 && (value > 0 || maximum || matches!(draft.kind, Kind::Intercell)), "Amount and fee must be positive");
    ensure!(!matches!(draft.kind, Kind::Intercell) || value == 0, "Intercell message cannot carry native capacity");
    let sent = value.checked_mul(draft.fee_cells_count).context("Capacity overflow")?;
    let target = total([sent, fee])?;
    let ((id, change, points, transaction, ckb_template), output_value) =
        if draft.kind.on_ckb() { draft.ckb(value, fee, target, key)? } else { draft.stem(value, fee, target, key)? };
    let sent = if maximum { output_value } else { sent };
    let message = draft.intercell(&account::stem_lock(&draft.funds.profile.stem.lock_code, sender))?;
    let review = json!({
        "id": id,
        "amount": sent.to_string(),
        "fee": fee.to_string(),
        "change": change.to_string(),
        "inputs": points,
        "transaction": transaction,
        "ckb_template": ckb_template,
        "message_id": message.as_ref().map(|(id, _)| hex(id)),
        "message_hash": message.map(|(_, group)| hex(&blake2b_256(&group.actions[0].data))),
    });
    if matches!(draft.kind, Kind::Ckb | Kind::Stem) { draft.with_funding_details(review) } else { Ok(review) }
}

type Plan = (String, u64, Vec<JsonPoint>, Value, Value);

fn ckb_min(lock: Script, data_len: usize) -> Result<u64> {
    Ok(CellOutput::new_builder().lock(lock).build().occupied_capacity(Capacity::bytes(data_len)?)?.as_u64())
}

fn plain_stem(capacity: u64, lock: Script) -> Result<Cell> {
    Cell::new(capacity, lock, vec![], Bytes::new())
}

impl Draft {
    fn with_funding_details(&self, mut review: Value) -> Result<Value> {
        let points = Vec::<JsonPoint>::deserialize(&review["inputs"])?;
        let wanted: HashSet<OutPoint> = points.iter().cloned().map(Into::into).collect();
        let mut values = BTreeMap::new();
        if self.kind.on_ckb() {
            for cell in &self.funds.ckb_cells {
                let point: OutPoint = cell.out_point.clone().into();
                if wanted.contains(&point) {
                    let output: CellOutput = cell.output.clone().into();
                    values.insert(point, (output.capacity().unpack(), output.type_().is_some()));
                }
            }
        } else {
            for raw in &self.funds.stem_cells {
                let prefix = raw.strip_prefix("0x").unwrap_or(raw).get(..72).context("Missing Stem Cell outpoint")?;
                let point = OutPoint::from_slice(&unhex(prefix)?)?;
                if wanted.contains(&point) {
                    let (_, record) = record::decode_cell(&unhex(raw)?)?;
                    values.insert(point, (record.cell.capacity(), record.cell.type_scripts().len() != 0));
                }
            }
        }
        let mut details = Vec::with_capacity(points.len());
        for point in points {
            let (capacity, typed): (u64, bool) = values.remove(&point.into()).context("Payment input capacity is unavailable")?;
            details.push(json!({"capacity": capacity.to_string(), "typed": typed}));
        }
        let mut excluded = Vec::new();
        let selection = match &self.funding {
            Some(funding) if funding.exclude => {
                for location in funding.inputs.as_deref().unwrap_or_default() {
                    let point = OutPoint::from_slice(&unhex(location)?)?;
                    ensure!(!wanted.contains(&point), "An excluded Cell appears in the payment");
                    excluded.push(hex(point.as_slice()));
                }
                "exclude"
            }
            Some(funding) if funding.inputs.is_some() => "exact",
            _ => "automatic",
        };
        review["funding_details"] = json!({
            "selection": selection, "maximum": self.maximum(), "inputs": details, "excluded": excluded,
        });
        Ok(review)
    }

    fn maximum(&self) -> bool {
        self.funding.as_ref().is_some_and(|funding| funding.maximum)
    }

    fn select_payment<T>(
        &self, mut cells: Vec<(OutPoint, T)>, capacity: impl Fn(&T) -> u64, value: u64, fee: u64, target: u64, minimum_change: u64,
    ) -> Result<PaymentFunding<T>> {
        let Some(funding) = &self.funding else {
            let (inputs, change) = select(cells, |(_, cell)| capacity(cell), target, minimum_change)?;
            return Ok(PaymentFunding { inputs, change, value });
        };
        let manual = funding.inputs.is_some() && !funding.exclude;
        if let Some(inputs) = &funding.inputs {
            cells = selected_cells(cells, inputs, funding.exclude)?;
        } else {
            ensure!(funding.maximum && !funding.exclude, "Select at least one funding Cell");
        }
        if funding.maximum {
            if !manual {
                cells.sort_by(|(a, a_cell), (b, b_cell)| capacity(b_cell).cmp(&capacity(a_cell)).then_with(|| a.as_slice().cmp(b.as_slice())));
                cells.truncate(MAX_INPUTS);
            }
            let sum = total(cells.iter().map(|(_, cell)| capacity(cell)))?;
            let value = sum.checked_sub(fee).context("Insufficient spendable CKB capacity")?;
            return Ok(PaymentFunding { inputs: cells, change: 0, value });
        }
        if funding.exclude {
            let (inputs, change) = select(cells, |(_, cell)| capacity(cell), target, minimum_change)?;
            return Ok(PaymentFunding { inputs, change, value });
        }
        let sum = total(cells.iter().map(|(_, cell)| capacity(cell)))?;
        let change = sum.checked_sub(target).context("Selected Cells do not cover the amount and fee")?;
        ensure!(change == 0 || change >= minimum_change, "Selected Cells would leave change below the minimum Cell capacity. Adjust the amount or selection.");
        Ok(PaymentFunding { inputs: cells, change, value })
    }

    fn ckb(&self, value: u64, fee: u64, target: u64, key: Option<&WalletKey>) -> Result<(Plan, u64)> {
        let profile = &self.funds.profile;
        let sender = account::ckb_lock(self.funds.sender()?);
        let (recipient, data) = if matches!(self.kind, Kind::Deposit) {
            let bridge = profile.bridge.as_ref().context("This profile has no CKB bridge")?;
            let args = account::parse_stem(&profile.stem.network, self.recipient.trim())?;
            let cell = plain_stem(value, account::stem_lock(&profile.stem.lock_code, args))?;
            self.policy().verify(&cell)?;
            let expected: Script = bridge.vault_type.clone().into();
            let data = self.vault_data(&expected)?;
            ensure!(data.len() == stem_bridge_wire::NATIVE_VAULT_SIZE, "Invalid native CKB vault state");
            let deposit_code = Byte32::from_slice(&data[10..42])?;
            ensure!(deposit_code != Byte32::default(), "Missing Deposit Lock");
            let lock = account::script(&deposit_code, ScriptHashType::Data1, expected.calc_script_hash().as_slice());
            let mut memo = b"STEM-PIN".to_vec();
            memo.extend_from_slice(profile.stem.network.as_slice());
            memo.extend_from_slice(cell.as_slice());
            (lock, Bytes::from(memo))
        } else {
            (account::parse_ckb(&profile.ckb.hrp, self.recipient.trim())?, Bytes::new())
        };
        let min = ckb_min(recipient.clone(), data.len())?;
        ensure!(value >= min || self.maximum(), "Minimum output capacity is {} CKB", display(min));
        let PaymentFunding { inputs, change, value } =
            self.select_payment(self.funds.ckb()?, |cell| *cell, value, fee, target, ckb_min(sender.clone(), 0)?)?;
        ensure!(value >= min, "Minimum output capacity is {} CKB", display(min));
        let mut builder = TransactionBuilder::default()
            .cell_dep(CellDep::new_builder().out_point(profile.ckb.secp_dep.clone()).dep_type(DepType::DepGroup).build())
            .output(CellOutput::new_builder().lock(recipient).capacity(value).build())
            .output_data(data.pack());
        let mut points = Vec::new();
        for (point, _) in inputs {
            points.push(point.clone().into());
            builder = builder.input(CkbInput::new_builder().previous_output(point).build());
        }
        if change != 0 {
            builder = builder.output(CellOutput::new_builder().lock(sender).capacity(change).build()).output_data(Bytes::new().pack());
        }
        Ok((self.ckb_plan(builder.build(), fee, change, points, key)?, value))
    }

    fn vault_data(&self, expected: &Script) -> Result<Bytes> {
        let point: OutPoint = self.vault_point.clone().context("Missing bridge vault")?.into();
        let packed: ckb_types::packed::Transaction = self.vault_tx.clone().context("Missing bridge vault transaction")?.into();
        let tx = packed.into_view();
        ensure!(tx.hash() == point.tx_hash(), "Bridge vault transaction hash differs");
        let index: u32 = point.index().unpack();
        let out = tx.output(index as usize).context("Bridge vault output is missing")?;
        ensure!(out.type_().to_opt().as_ref() == Some(expected), "Bridge vault Type differs from the profile");
        Ok(tx.outputs_data().get(index as usize).context("Bridge vault has no data")?.raw_data())
    }

    fn ckb_plan(&self, tx: TransactionView, fee: u64, change: u64, points: Vec<JsonPoint>, key: Option<&WalletKey>) -> Result<Plan> {
        self.ckb_group_plan(tx, fee, change, points, 0, key)
    }

    fn ckb_group_plan(
        &self,
        tx: TransactionView,
        fee: u64,
        change: u64,
        points: Vec<JsonPoint>,
        first: usize,
        key: Option<&WalletKey>,
    ) -> Result<Plan> {
        ckb_reviewed_plan(tx, fee, change, points, first, key, self.ccc_transaction.as_ref())
    }

    fn policy(&self) -> CapacityPolicy {
        CapacityPolicy { bond_per_byte: self.bond_per_byte, state_overhead: self.state_overhead }
    }

    fn intercell(&self, sender: &Script) -> Result<Option<([u8; 32], GroupMessage)>> {
        use stem_bridge_wire::intercell::{Message, SEND_ACTION};
        if !matches!(self.kind, Kind::Intercell) {
            return Ok(None);
        }
        let profile = &self.funds.profile;
        ensure!(profile.bridge.is_some(), "Intercell requires a bridged profile");
        let payload = self.payload.as_deref().context("Missing Intercell payload")?.as_bytes();
        ensure!(!payload.is_empty(), "Enter an Intercell message");
        let message = Message {
            source: profile.stem.network.unpack(),
            destination: profile.ckb.genesis.as_bytes().try_into()?,
            sender: sender.calc_script_hash().unpack(),
            receiver: unhex(self.recipient.trim())?.as_slice().try_into().context("Enter the complete CKB mailbox Type hash")?,
            nonce: self.message_nonce.context("Missing Intercell nonce")?,
            payload,
        };
        let mut raw = message.header().to_vec();
        raw.extend_from_slice(payload);
        ensure!(Message::decode(&raw).is_some(), "Invalid mailbox or Intercell payload exceeds 4,096 bytes");
        Ok(Some((message.id(), GroupMessage { group_index: 0, actions: vec![GroupAction { kind: SEND_ACTION, data: raw.into() }] })))
    }

    fn stem(&self, value: u64, fee: u64, target: u64, key: Option<&WalletKey>) -> Result<(Plan, u64)> {
        let profile = &self.funds.profile;
        let owner = self.funds.sender()?;
        let wallet_lock = account::stem_lock(&profile.stem.lock_code, owner);
        let mut deps = Vec::new();
        let markets = profile.markets.as_ref();
        let sender = if matches!(self.kind, Kind::MarketSweep) {
            let markets = markets.context("No trading fee Lock configured")?;
            deps.push(markets.fee_dep(self.trade_fee_code.as_deref())?);
            markets.lock(&owner)
        } else {
            wallet_lock.clone()
        };
        let intercell = self.intercell(&sender)?;
        let recipient = if intercell.is_some() {
            sender.clone()
        } else if matches!(self.kind, Kind::MarketFund) {
            let markets = markets.context("No trading fee Lock configured")?;
            markets.fee_dep(self.trade_fee_code.as_deref())?;
            markets.lock(&owner)
        } else if matches!(self.kind, Kind::MarketSweep) {
            wallet_lock
        } else if matches!(self.kind, Kind::Withdraw) {
            let bridge = profile.bridge.as_ref().context("This profile has no CKB bridge")?;
            let lock = account::parse_ckb(&profile.ckb.hrp, self.recipient.trim())?;
            let args: [u8; 20] = lock.args().raw_data().as_ref().try_into().context("Use a standard CKB address for withdrawal")?;
            ensure!(lock == account::ckb_lock(args), "Use a standard CKB address for withdrawal");
            let minimum = ckb_min(lock.clone(), 0)?;
            ensure!(value >= minimum, "CKB receipt requires at least {} CKB", display(minimum));
            let mut args = profile.lane_id(None)?.to_vec();
            args.extend_from_slice(lock.as_slice());
            account::script(&bridge.burn_code, ScriptHashType::Data, &args)
        } else {
            stem_spaces::recipient(profile, self.recipient.trim())?.0
        };
        let policy = self.policy();
        let minimum_change = policy.bond(plain_stem(0, sender.clone())?.as_slice().len())?;
        let PaymentFunding { inputs, change, value } = if intercell.is_some() {
            let (inputs, extra) =
                select(self.funds.stem_for(&sender)?, |cell| cell.1.capacity(), total([target, minimum_change])?, 1)?;
            PaymentFunding { inputs, change: total([extra, minimum_change])?, value }
        } else {
            let minimum = policy.bond(plain_stem(0, recipient.clone())?.as_slice().len())?;
            ensure!(value >= minimum || self.maximum(), "Minimum STEM output capacity is {} CKB", display(minimum));
            let funding = self.select_payment(self.funds.stem_for(&sender)?, Cell::capacity, value, fee, target, minimum_change)?;
            ensure!(funding.value >= minimum, "Minimum STEM output capacity is {} CKB", display(minimum));
            funding
        };
        let mut outputs = Vec::new();
        if intercell.is_none() {
            for _ in 0..self.fee_cells_count {
                outputs.push(plain_stem(value, recipient.clone())?);
            }
        }
        if change != 0 {
            outputs.push(plain_stem(change, sender.clone())?);
        }
        let message = intercell.map(|(_, message)| message);
        Ok((self.stem_plan(&sender, inputs, outputs, deps, message, None, change, key)?, value))
    }

    fn stem_plan(
        &self,
        sender: &Script,
        selected: Vec<(OutPoint, Cell)>,
        outputs: Vec<Cell>,
        mut deps: Vec<(OutPoint, Cell)>,
        message: Option<GroupMessage>,
        references: Option<stem_ledger::protocol::Certificate>,
        change: u64,
        key: Option<&WalletKey>,
    ) -> Result<Plan> {
        let profile = &self.funds.profile;
        let dep: OutPoint = profile.stem.lock_dep.clone().into();
        let code = code_cell(self.stem_code.as_deref(), &dep, &profile.stem.lock_code)?;
        deps.insert(0, (dep, code));
        let points = selected.iter().map(|(point, _)| point.clone().into()).collect();
        let inputs = selected.iter().map(|(point, _)| CellInput::new(point.clone(), None)).collect();
        let cell_deps =
            deps.iter().map(|(point, _)| CellDep::new_builder().out_point(point.clone()).dep_type(DepType::Code).build()).collect();
        let tx = Transaction::new(cell_deps, vec![], inputs, outputs, vec![])?;
        let tx = if let Some(message) = message { tx.with_messages(vec![message])? } else { tx };
        let tx = if let Some(certificate) = references { tx.with_l1_reference_certificate(certificate)? } else { tx };
        let id = hex(tx.id(&profile.stem.network).as_slice());
        let tx = if let Some(key) = key {
            let locks: std::collections::BTreeSet<_> = selected.iter().map(|(_, cell)| cell.lock().as_bytes()).collect();
            let group_index = locks.iter().position(|lock| *lock == sender.as_bytes()).context("STEM signer group missing")?;
            let group_index = u16::try_from(group_index)?;
            let mut context: BTreeMap<_, _> = selected.into_iter().collect();
            context.extend(deps);
            let digest = tx.signing_digest(
                &profile.stem.network,
                group_index,
                sender,
                |point| context.get(point).cloned().context("STEM signing context is incomplete"),
                |_| anyhow::bail!("Unexpected Header Dep"),
            )?;
            let seal = account::sign(key, digest.unpack());
            let signed =
                tx.with_witnesses(vec![GroupWitness { group_index, proof_data: Bytes::new(), seal: Bytes::copy_from_slice(&seal) }])?;
            json!(hex(signed.as_slice()))
        } else {
            Value::Null
        };
        Ok((id, change, points, tx, Value::Null))
    }
}

fn ckb_reviewed_plan(
    tx: TransactionView,
    fee: u64,
    change: u64,
    points: Vec<JsonPoint>,
    first: usize,
    key: Option<&WalletKey>,
    ccc_transaction: Option<&JsonBytes>,
) -> Result<Plan> {
    let template = sign_ckb(tx, first, None)?;
    let bytes = template.data().serialized_size_in_block() as u64;
    ensure!(fee >= bytes, "Fee is below 1,000 shannons per kB for this CKB transaction");
    let id = hex(template.hash().as_slice());
    if let Some(key) = key {
        let assembled = ccc_transaction.context("Missing CCC transaction")?;
        let tx = ckb_types::packed::Transaction::from_slice(assembled.as_bytes())?;
        ensure!(tx.as_slice() == template.data().as_slice(), "CCC transaction differs from the reviewed template");
        let tx = sign_ckb(tx.into_view(), first, Some(key))?;
        return Ok((id, change, points, serde_json::to_value(JsonTx::from(tx.data()))?, Value::Null));
    }
    Ok((id, change, points, Value::Null, serde_json::to_value(JsonTx::from(template.data()))?))
}

fn code_cell(raw: Option<&str>, dep: &OutPoint, hash: &Byte32) -> Result<Cell> {
    let raw = unhex(raw.context("STEM code Cell is missing")?)?;
    let (point, code) = record::decode_cell(&raw)?;
    ensure!(point == *dep && blake2b_256(code.cell.data()) == hash.as_slice(), "STEM code Cell differs from the profile");
    Ok(code.cell)
}

fn display(shannons: u64) -> String {
    let text = format!("{}.{:08}", shannons / 100_000_000, shannons % 100_000_000);
    text.trim_end_matches('0').trim_end_matches('.').to_owned()
}

fn sign_ckb(tx: TransactionView, first: usize, key: Option<&WalletKey>) -> Result<TransactionView> {
    ensure!(first < tx.inputs().len(), "CKB signer group is missing");
    let mut witnesses: Vec<_> = tx.witnesses().into_iter().collect();
    if witnesses.len() < tx.inputs().len() {
        witnesses.resize_with(tx.inputs().len(), Default::default);
    }
    let current = witnesses[first].raw_data();
    let args = if current.is_empty() { WitnessArgs::default() } else { WitnessArgs::from_slice(&current)? };
    let payload = |seal| args.clone().as_builder().lock(Some(Bytes::copy_from_slice(seal)).pack()).build();
    let zero = [0; 65];
    let blank = payload(&zero);
    let seal = if let Some(key) = key {
        let mut hash = new_blake2b();
        hash.update(tx.hash().as_slice());
        hash.update(&(blank.as_slice().len() as u64).to_le_bytes());
        hash.update(blank.as_slice());
        // All remaining inputs belong to the wallet. Extra witnesses are always covered.
        for witness in &witnesses[first + 1..] {
            let raw = witness.raw_data();
            hash.update(&(raw.len() as u64).to_le_bytes());
            hash.update(&raw);
        }
        let mut digest = [0; 32];
        hash.finalize(&mut digest);
        account::sign(key, digest)
    } else {
        zero
    };
    witnesses[first] = payload(&seal).as_bytes().pack();
    Ok(tx.as_advanced_builder().set_witnesses(witnesses).build())
}
