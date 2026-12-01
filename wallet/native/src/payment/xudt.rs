//! Transfers using the standard 16-byte xUDT amount.

use ckb_jsonrpc_types::CellDep as JsonDep;
use serde::Serialize;

use super::*;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Token {
    pub(super) vault_type: JsonScript,
    pub(super) l1_type: JsonScript,
    pub(super) l1_dep: JsonDep,
    pub(super) payout_gate_dep: Option<JsonPoint>,
    pub(super) wrapped_dep: JsonPoint,
    #[serde(deserialize_with = "hash")]
    pub(super) wrapped_code: Byte32,
    pub(super) symbol: String,
    pub(super) decimals: u8,
}

impl Token {
    pub(super) fn id(&self) -> [u8; 32] {
        Script::from(self.l1_type.clone()).calc_script_hash().unpack()
    }

    pub(super) fn wrapped(&self) -> Script {
        account::script(&self.wrapped_code, ScriptHashType::Data, &self.id())
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct CkbToken {
    #[serde(rename = "type")]
    pub(super) ty: JsonScript,
    pub(super) dep: JsonPoint,
    symbol: String,
    decimals: u8,
}

impl CkbToken {
    fn id(&self) -> [u8; 32] {
        Script::from(self.ty.clone()).calc_script_hash().unpack()
    }

    fn read<'a>(profile: &'a Profile, id: &str) -> Result<&'a Self> {
        let id: [u8; 32] = unhex(id)?.try_into().ok().context("Invalid CKB token Type hash")?;
        profile.ckb.payment_tokens.iter().find(|token| token.id() == id).context("CKB token is not configured")
    }
}

pub(super) fn validate_ckb_tokens(profile: &Profile) -> Result<()> {
    let tokens = &profile.ckb.payment_tokens;
    if tokens.is_empty() {
        return Ok(());
    }
    ensure!(tokens.len() <= 16, "Too many standalone CKB tokens in the profile");
    let mut ids: HashSet<_> = profile.bridge.iter().flat_map(|bridge| &bridge.tokens).map(Token::id).collect();
    for route in profile.bridge.iter().flat_map(|bridge| &bridge.spores) {
        ids.insert(route.scripts(profile)?.original.calc_script_hash().unpack());
    }
    for token in tokens {
        let ty = Script::from(token.ty.clone());
        let args = ty.args().raw_data();
        ensure!(ty.code_hash() != Byte32::default() && (args.len() == 32 || (args.len() == 36 && args[32..] == [0; 4])),
            "Standalone CKB tokens require xUDT without extensions");
        ensure!(!OutPoint::from(token.dep.clone()).is_null() && token.dep != profile.ckb.secp_dep,
            "Standalone CKB token requires a distinct code Cell");
        ensure!(ids.insert(token.id()), "Duplicate xUDT Type");
        validate_display(&token.symbol, token.decimals)?;
    }
    Ok(())
}

fn validate_display(symbol: &str, decimals: u8) -> Result<()> {
    ensure!(decimals <= 38, "xUDT decimals must be at most 38");
    ensure!((1..=12).contains(&symbol.len()) && symbol.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'-'),
        "Invalid xUDT symbol");
    Ok(())
}

#[derive(Clone, Copy)]
pub(super) enum PaymentToken<'a> {
    Bridge(&'a Token),
    Ckb(&'a CkbToken),
}

impl<'a> PaymentToken<'a> {
    pub(super) fn read(profile: &'a Profile, id: &str, on_ckb: bool) -> Result<Self> {
        if on_ckb && let Ok(token) = CkbToken::read(profile, id) {
            return Ok(Self::Ckb(token));
        }
        profile.token(id).map(Self::Bridge)
    }

    pub(super) fn id(self) -> [u8; 32] {
        match self { Self::Bridge(token) => token.id(), Self::Ckb(token) => token.id() }
    }

    pub(super) fn symbol(self) -> &'a str {
        match self { Self::Bridge(token) => &token.symbol, Self::Ckb(token) => &token.symbol }
    }

    pub(super) fn decimals(self) -> u8 {
        match self { Self::Bridge(token) => token.decimals, Self::Ckb(token) => token.decimals }
    }

    pub(super) fn script(self, on_ckb: bool) -> Script {
        match self {
            Self::Bridge(token) if !on_ckb => token.wrapped(),
            Self::Bridge(token) => token.l1_type.clone().into(),
            Self::Ckb(token) => token.ty.clone().into(),
        }
    }

    pub(super) fn summary(self, units: u128) -> Value {
        json!({"kind": "token", "id": hex(&self.id()), "symbol": self.symbol(),
            "decimals": self.decimals(), "amount": units.to_string()})
    }
}

pub(crate) fn ckb_assets(body: &Value) -> Result<Value> {
    let profile = Profile::read(body)?;
    Ok(json!(profile.ckb.payment_tokens.iter().map(|token|
        json!({"id": hex(&token.id()), "symbol": token.symbol, "decimals": token.decimals,
            "type": token.ty, "dep": token.dep})).collect::<Vec<_>>()))
}

pub(crate) fn ckb_balance(body: Value) -> Result<Value> {
    let id = body["asset_id"].as_str().context("Missing CKB token identity")?.to_owned();
    let funds: Funds = serde_json::from_value(body)?;
    funds.profile.validate()?;
    let token = CkbToken::read(&funds.profile, &id)?;
    let units = ckb_token_balance(&funds.ckb_cells, &account::ckb_lock(funds.sender()?), &token.ty.clone().into())?;
    Ok(json!(units.to_string()))
}

pub(crate) fn check_ckb_dependency(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let token = CkbToken::read(&profile, body["asset_id"].as_str().context("Missing CKB token identity")?)?;
    let script = Script::from(token.ty.clone());
    let data = unhex(body["cell"]["data"]["content"].as_str().context("Missing CKB token program")?)?;
    ensure!(!data.is_empty(), "CKB token program is empty");
    let hash = if ScriptHashType::try_from(script.hash_type())? == ScriptHashType::Type {
        Script::from(JsonScript::deserialize(&body["cell"]["output"]["type"])?).calc_script_hash()
    } else {
        blake2b_256(data).pack()
    };
    ensure!(hash == script.code_hash(), "CKB token code differs from the profile");
    Ok(json!(true))
}

pub(super) fn validate(profile: &Profile, bridge: &Bridge) -> Result<()> {
    ensure!(bridge.tokens.len() <= 16, "Too many xUDT lanes in the profile");
    let mut types = HashSet::new();
    let mut vaults = HashSet::from([Script::from(bridge.vault_type.clone()).calc_script_hash()]);
    for token in &bridge.tokens {
        crate::proofs::bridge_policy(profile, bridge, &token.vault_type)?;
        ensure!(vaults.insert(Script::from(token.vault_type.clone()).calc_script_hash()), "Duplicate xUDT vault");
        let ty: Script = token.l1_type.clone().into();
        let args = ty.args().raw_data();
        ensure!(
            args.len() == 32 || (args.len() == 36 && args[32..] == [0; 4]),
            "xUDT extensions require a different bridge profile"
        );
        ensure!(types.insert(token.id()), "Duplicate xUDT Type");
        ensure!(token.wrapped_code != Byte32::default() && token.wrapped_code != bridge.burn_code, "Invalid wrapped xUDT code");
        validate_display(&token.symbol, token.decimals)?;
        let dep: CellDep = token.l1_dep.clone().into();
        ensure!(!dep.out_point().is_null() && !OutPoint::from(token.wrapped_dep.clone()).is_null(), "Missing xUDT dependency");
    }
    Ok(())
}

pub(crate) fn assets(profile: &Value) -> Result<Value> {
    let profile = Profile::read(profile)?;
    let tokens: Vec<_> = profile
        .bridge
        .iter()
        .flat_map(|bridge| &bridge.tokens)
        .map(|token| {
            json!({
                    "id": hex(&token.id()),
                    "symbol": token.symbol,
                    "decimals": token.decimals,
                    "l1_type": token.l1_type,
                    "vault_type": token.vault_type,
                    "wrapped_type_hash": hex(token.wrapped().calc_script_hash().as_slice()),
                    "wrapped_dep": token.wrapped_dep,
            "wrapped_code": hex(token.wrapped_code.as_slice()),
                })
        })
        .collect();
    Ok(json!(tokens))
}

#[derive(Serialize)]
struct Details<'a> {
    id: String,
    symbol: &'a str,
    decimals: u8,
    amount: String,
    change: String,
}

pub(super) struct Coin<T> {
    pub(super) item: T,
    pub(super) capacity: u64,
    pub(super) units: u128,
}

fn add_units(sum: u128, units: u128) -> Result<u128> {
    sum.checked_add(units).context("xUDT amount overflow")
}

pub(super) fn token_units(data: &[u8]) -> Result<u128> {
    stem_bridge_wire::amount(data).filter(|units| *units > 0).context("Expected a positive 16-byte xUDT amount")
}

pub(super) fn ckb_tokens(funds: &Funds, token: &Token) -> Result<Vec<Coin<OutPoint>>> {
    let owner = account::ckb_lock(funds.sender()?);
    ckb_tokens_for(&funds.ckb_cells, &owner, token)
}

pub(super) fn ckb_tokens_for(cells: &[CkbCell], owner: &Script, token: &Token) -> Result<Vec<Coin<OutPoint>>> {
    ckb_tokens_by_type(cells, owner, &token.l1_type.clone().into())
}

pub(super) fn ckb_tokens_by_type(cells: &[CkbCell], owner: &Script, ty: &Script) -> Result<Vec<Coin<OutPoint>>> {
    ensure!(cells.len() <= MAX_WALLET_CELLS, "Too many CKB cells");
    let mut seen = HashSet::new();
    let mut coins = Vec::new();
    for cell in cells {
        let output: CellOutput = cell.output.clone().into();
        if output.lock() != *owner || output.type_().to_opt().as_ref() != Some(ty) {
            continue;
        }
        let point: OutPoint = cell.out_point.clone().into();
        ensure!(seen.insert(point.clone()), "Duplicate xUDT Cell");
        if let Ok(units) = token_units(cell.output_data.as_bytes()) {
            coins.push(Coin { item: point, capacity: output.capacity().unpack(), units });
        }
    }
    Ok(coins)
}

pub(super) fn stem_tokens(funds: &Funds, token: &Token) -> Result<Vec<Coin<(OutPoint, Cell)>>> {
    let owner = account::stem_lock(&funds.profile.stem.lock_code, funds.sender()?);
    stem_tokens_for(&funds.stem_cells, &owner, token)
}

fn stem_tokens_for(cells: &[String], owner: &Script, token: &Token) -> Result<Vec<Coin<(OutPoint, Cell)>>> {
    let ty = token.wrapped();
    ensure!(cells.len() <= MAX_WALLET_CELLS, "Too many STEM cells");
    let mut seen = HashSet::new();
    let mut coins = Vec::new();
    for raw in cells {
        let (point, cell) = record::decode_cell(&unhex(raw)?)?;
        if cell.cell.lock() != *owner || cell.cell.type_scripts().len() != 1 || cell.cell.type_scripts().next() != Some(ty.clone())
        {
            continue;
        }
        ensure!(seen.insert(point.clone()), "Duplicate wrapped xUDT Cell");
        if let Ok(units) = token_units(&cell.cell.data()) {
            coins.push(Coin { item: (point, cell.cell.clone()), capacity: cell.cell.capacity(), units });
        }
    }
    Ok(coins)
}

pub(super) fn ckb_token_balance(cells: &[CkbCell], lock: &Script, ty: &Script) -> Result<u128> {
    ckb_tokens_by_type(cells, lock, ty)?.into_iter().map(|coin| coin.units).try_fold(0, add_units)
}

pub(super) fn watched_stem_balance(cells: &[String], lock: &Script, token: &Token) -> Result<u128> {
    stem_tokens_for(cells, lock, token)?.into_iter().map(|coin| coin.units).try_fold(0, add_units)
}

pub(crate) fn balances(body: Value) -> Result<Value> {
    let asset = body["asset_id"].as_str().context("Missing xUDT identity")?.to_owned();
    let funds: Funds = serde_json::from_value(body)?;
    let token = funds.profile.token(&asset)?;
    let ckb = ckb_tokens(&funds, token)?.into_iter().map(|c| c.units).try_fold(0u128, add_units)?;
    let stem = stem_tokens(&funds, token)?.into_iter().map(|c| c.units).try_fold(0u128, add_units)?;
    Ok(json!({"ckb": ckb.to_string(), "stem": stem.to_string()}))
}

/// Select token inputs first. Pay for their separate typed change before selecting plain capacity.
pub(super) fn select_token<T>(mut coins: Vec<Coin<T>>, amount: u128) -> Result<(Vec<Coin<T>>, u128)> {
    if let Some(index) = coins.iter().position(|coin| coin.units == amount) {
        return Ok((vec![coins.swap_remove(index)], 0));
    }
    coins.sort_by_key(|coin| std::cmp::Reverse(coin.units));
    let mut sum = 0u128;
    let mut selected = Vec::new();
    for coin in coins.into_iter().take(MAX_INPUTS) {
        sum = add_units(sum, coin.units)?;
        selected.push(coin);
        if sum >= amount {
            return Ok((selected, sum - amount));
        }
    }
    anyhow::bail!("Insufficient xUDT balance within the input limit")
}

pub(super) struct Funding<T> {
    pub(super) inputs: Vec<T>,
    pub(super) plain_change: u64,
    pub(super) typed_change: u64,
}

pub(super) fn fund<T>(
    token: Vec<Coin<T>>,
    mut plain: Vec<Coin<T>>,
    target: u64,
    typed_min: u64,
    plain_min: u64,
) -> Result<Funding<T>> {
    let mut sum = total(token.iter().map(|coin| coin.capacity))?;
    let mut inputs: Vec<_> = token.into_iter().map(|coin| coin.item).collect();
    ensure!(inputs.len() <= MAX_INPUTS, "Too many asset input Cells");
    let target = total([target, typed_min])?;
    plain.sort_by_key(|coin| std::cmp::Reverse(coin.capacity));
    for next in plain.into_iter().map(Some).chain([None]) {
        if let Some(change) = sum.checked_sub(target) {
            if change == 0 || change >= plain_min {
                return Ok(Funding { inputs, plain_change: change, typed_change: typed_min });
            }
            if typed_min != 0 {
                return Ok(Funding { inputs, plain_change: 0, typed_change: total([typed_min, change])? });
            }
        }
        let coin =
            next.filter(|_| inputs.len() < MAX_INPUTS).context("Insufficient CKB capacity for amount, fee and minimum change")?;
        sum = total([sum, coin.capacity])?;
        inputs.push(coin.item);
    }
    unreachable!()
}

pub(super) fn ckb_output(lock: Script, ty: Option<Script>, value: u64) -> CellOutput {
    CellOutput::new_builder().lock(lock).type_(ty.pack()).capacity(value).build()
}

fn ckb_typed_min(lock: Script, ty: &Script) -> Result<u64> {
    Ok(ckb_output(lock, Some(ty.clone()), 0).occupied_capacity(Capacity::bytes(16)?)?.as_u64())
}

fn stem_typed(value: u64, lock: Script, ty: Script, units: u128) -> Result<Cell> {
    Cell::new(value, lock, vec![ty], Bytes::copy_from_slice(&units.to_le_bytes()))
}

pub(super) fn standard_recipient(profile: &Profile, text: &str) -> Result<Script> {
    let lock = account::parse_ckb(&profile.ckb.hrp, text.trim())?;
    let args: [u8; 20] = lock.args().raw_data().as_ref().try_into().context("Use a standard CKB withdrawal address")?;
    ensure!(lock == account::ckb_lock(args), "Use a standard CKB withdrawal address");
    Ok(lock)
}

impl Draft {
    pub(super) fn xudt(&self, token: &Token, capacity: u64, fee: u64, key: Option<&WalletKey>) -> Result<Value> {
        ensure!(fee > 0, "Network fee must be positive");
        let units = fixed_amount(self.token_amount.as_deref().context("Enter xUDT amount")?, token.decimals)?;
        ensure!(units > 0, "xUDT amount must be positive");
        let profile = &self.funds.profile;
        let (plan, token_change, carried) = match self.kind {
            Kind::Ckb => {
                ensure!(capacity == 0, "Review calculates carried capacity for direct token transfers");
                let lock = account::parse_ckb(&profile.ckb.hrp, self.recipient.trim())?;
                let minimum = ckb_typed_min(lock.clone(), &token.l1_type.clone().into())?;
                let (plan, change) = self.ckb_xudt(token, lock, minimum, fee, units, key)?;
                (plan, change, minimum)
            }
            Kind::Stem => {
                ensure!(capacity == 0, "Review calculates carried capacity for direct token transfers");
                let lock = stem_spaces::recipient(profile, self.recipient.trim())?.0;
                let minimum = self.policy().bond(stem_typed(0, lock.clone(), token.wrapped(), units)?.as_slice().len())?;
                let (plan, change) = self.stem_xudt(token, lock, minimum, fee, units, key)?;
                (plan, change, minimum)
            }
            Kind::Deposit | Kind::Withdraw => {
                ensure!(capacity > 0, "Cell capacity must be positive");
                let (plan, change) = if matches!(self.kind, Kind::Deposit) {
                    self.deposit_xudt(token, capacity, fee, units, key)?
                } else {
                    self.withdraw_xudt(token, capacity, fee, units, key)?
                };
                (plan, change, capacity)
            }
            _ => anyhow::bail!("This operation cannot transfer xUDT"),
        };
        let (id, change, points, transaction, ckb_template) = plan;
        Ok(json!({
            "id": id, "amount": carried.to_string(), "fee": fee.to_string(), "change": change.to_string(),
            "inputs": points, "transaction": transaction, "ckb_template": ckb_template,
            "token": Details { id: hex(&token.id()), symbol: &token.symbol, decimals: token.decimals,
                amount: units.to_string(), change: token_change.to_string() },
        }))
    }

    fn deposit_xudt(&self, token: &Token, capacity: u64, fee: u64, units: u128, key: Option<&WalletKey>) -> Result<(Plan, u128)> {
        let profile = &self.funds.profile;
        let args = account::parse_stem(&profile.stem.network, self.recipient.trim())?;
        let recipient = account::stem_lock(&profile.stem.lock_code, args);
        self.policy().verify(&stem_typed(capacity, recipient.clone(), token.wrapped(), units)?)?;

        let vault: Script = token.vault_type.clone().into();
        let data = self.vault_data(&vault)?;
        let asset = stem_bridge_wire::vault_asset(&data).context("The CKB vault does not hold an xUDT lane")?;
        ensure!(asset.type_hash == token.id(), "The CKB vault holds a different xUDT");
        let mut gate_args = vault.calc_script_hash().as_slice().to_vec();
        gate_args.push(stem_bridge_wire::DEPOSIT);
        gate_args.extend_from_slice(profile.stem.network.as_slice());
        gate_args.extend_from_slice(recipient.as_slice());
        let gate = account::script(&asset.gate_code.pack(), ScriptHashType::Data1, &gate_args);

        let min = ckb_typed_min(gate.clone(), &token.l1_type.clone().into())?;
        ensure!(capacity >= min, "Deposit Cell requires at least {} CKB", display(min));
        self.ckb_xudt(token, gate, capacity, fee, units, key)
    }

    fn ckb_xudt(
        &self,
        token: &Token,
        recipient: Script,
        capacity: u64,
        fee: u64,
        units: u128,
        key: Option<&WalletKey>,
    ) -> Result<(Plan, u128)> {
        let profile = &self.funds.profile;
        let ty: Script = token.l1_type.clone().into();
        let sender = account::ckb_lock(self.funds.sender()?);
        let (selected, token_change) = select_token(ckb_tokens(&self.funds, token)?, units)?;
        let typed_min = if token_change == 0 { 0 } else { ckb_typed_min(sender.clone(), &ty)? };
        let plain = self.funds.ckb()?.into_iter().map(|(item, capacity)| Coin { item, capacity, units: 0 }).collect();
        let funding = fund(selected, plain, total([capacity, fee])?, typed_min, ckb_min(sender.clone(), 0)?)?;
        let standard = CellDep::new_builder().out_point(profile.ckb.secp_dep.clone()).dep_type(DepType::DepGroup).build();
        let token_dep: CellDep = token.l1_dep.clone().into();
        let mut builder = TransactionBuilder::default().cell_dep(standard.clone());
        if token_dep.as_slice() != standard.as_slice() {
            builder = builder.cell_dep(token_dep);
        }
        builder = builder
            .output(ckb_output(recipient, Some(ty.clone()), capacity))
            .output_data(Bytes::copy_from_slice(&units.to_le_bytes()).pack());
        if funding.typed_change != 0 {
            builder = builder
                .output(ckb_output(sender.clone(), Some(ty), funding.typed_change))
                .output_data(Bytes::copy_from_slice(&token_change.to_le_bytes()).pack());
        }
        if funding.plain_change != 0 {
            builder = builder.output(ckb_output(sender, None, funding.plain_change)).output_data(Bytes::new().pack());
        }
        let points = funding.inputs.iter().cloned().map(Into::into).collect();
        for point in funding.inputs {
            builder = builder.input(CkbInput::new_builder().previous_output(point).build());
        }
        let change = total([funding.plain_change, funding.typed_change])?;
        Ok((self.ckb_plan(builder.build(), fee, change, points, key)?, token_change))
    }

    fn withdraw_xudt(&self, token: &Token, capacity: u64, fee: u64, units: u128, key: Option<&WalletKey>) -> Result<(Plan, u128)> {
        let profile = &self.funds.profile;
        let bridge = profile.bridge.as_ref().context("This profile has no CKB bridge")?;
        let recipient = standard_recipient(profile, &self.recipient)?;
        let min = ckb_typed_min(recipient.clone(), &token.l1_type.clone().into())?;
        ensure!(capacity >= min, "CKB xUDT payout requires at least {} CKB", display(min));

        let mut burn_args = profile.lane_id(self.asset_id.as_deref())?.to_vec();
        burn_args.extend_from_slice(recipient.as_slice());
        let burn = account::script(&bridge.burn_code, ScriptHashType::Data, &burn_args);
        self.stem_xudt(token, burn, capacity, fee, units, key)
    }

    fn stem_xudt(
        &self,
        token: &Token,
        recipient: Script,
        capacity: u64,
        fee: u64,
        units: u128,
        key: Option<&WalletKey>,
    ) -> Result<(Plan, u128)> {
        let profile = &self.funds.profile;
        let ty = token.wrapped();
        let sender = account::stem_lock(&profile.stem.lock_code, self.funds.sender()?);
        let payout = stem_typed(capacity, recipient, ty.clone(), units)?;
        self.policy().verify(&payout)?;
        let (selected, token_change) = select_token(stem_tokens(&self.funds, token)?, units)?;
        let typed_min = if token_change == 0 {
            0
        } else {
            self.policy().bond(stem_typed(0, sender.clone(), ty.clone(), token_change)?.as_slice().len())?
        };
        let plain_min = self.policy().bond(plain_stem(0, sender.clone())?.as_slice().len())?;
        let plain = self.funds.stem()?.into_iter().map(|item| Coin { capacity: item.1.capacity(), item, units: 0 }).collect();
        let funding = fund(selected, plain, total([capacity, fee])?, typed_min, plain_min)?;
        let mut outputs = vec![payout];
        if funding.typed_change != 0 {
            outputs.push(stem_typed(funding.typed_change, sender.clone(), ty, token_change)?);
        }
        if funding.plain_change != 0 {
            outputs.push(plain_stem(funding.plain_change, sender.clone())?);
        }

        let dep: OutPoint = token.wrapped_dep.clone().into();
        ensure!(dep != OutPoint::from(profile.stem.lock_dep.clone()), "Wrapped code and Lock require distinct Cell Deps");
        let code = code_cell(self.wrapped_cell.as_deref(), &dep, &token.wrapped_code)?;
        let change = total([funding.plain_change, funding.typed_change])?;
        let plan = self.stem_plan(&sender, funding.inputs, outputs, vec![(dep, code)], None, None, change, key)?;
        Ok((plan, token_change))
    }
}
