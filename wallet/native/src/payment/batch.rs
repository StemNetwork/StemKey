//! A single transaction carrying several recipients and asset types on one ledger.

use super::{xudt::{Coin, PaymentToken}, *};
use std::collections::BTreeSet;
use stem_spaces::assets::{Kind as AssetKind, PaymentPosition, payment_positions};

pub(crate) mod consolidation;

const MAX_RECIPIENTS: usize = 8;
const MAX_ASSET_LINES: usize = 16;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct DraftPayment {
    recipients: Vec<Recipient>,
    #[serde(default)]
    code_cells: Vec<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Recipient {
    recipient: String,
    amount: String,
    #[serde(default)]
    assets: Vec<Line>,
    #[serde(default)]
    separate_capacity: bool,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Line {
    Token { id: String, amount: String },
    Spore { id: String },
    Capped { id: String, amount: String },
    Collectible { id: String },
}

impl Line {
    fn native(&self) -> Option<(AssetKind, &str)> {
        match self {
            Self::Capped { id, .. } => Some((AssetKind::Capped, id)),
            Self::Collectible { id } => Some((AssetKind::Collectible, id)),
            _ => None,
        }
    }
}

struct Output {
    lock: Script,
    ty: Option<Script>,
    data: Bytes,
    capacity: u64,
    asset: Value,
}

impl Output {
    fn plain(lock: Script, capacity: u64) -> Self {
        Self { lock, ty: None, data: Bytes::new(), capacity, asset: json!({"kind": "capacity"}) }
    }

    fn token(lock: Script, ty: Script, token: PaymentToken<'_>, units: u128) -> Self {
        Self {
            lock,
            ty: Some(ty),
            data: Bytes::copy_from_slice(&units.to_le_bytes()),
            capacity: 0,
            asset: token.summary(units),
        }
    }

    fn spore(lock: Script, ty: Script, route: &spore::Route, data: Bytes, capacity: u64) -> Self {
        Self {
            lock,
            ty: Some(ty),
            data,
            capacity,
            asset: json!({"kind": "spore", "id": hex(route.object_id.as_slice()), "label": route.label}),
        }
    }

    fn native_asset(lock: Script, position: &PaymentPosition, units: u128, capacity: u64) -> Self {
        let mut asset = position.summary.clone();
        let data = if position.kind.fungible() {
            asset["amount"] = json!(units.to_string());
            Bytes::copy_from_slice(&units.to_le_bytes())
        } else {
            Bytes::new()
        };
        Self { lock, ty: Some(position.ty.clone()), data, capacity, asset }
    }

    fn ckb(&self) -> CellOutput {
        xudt::ckb_output(self.lock.clone(), self.ty.clone(), self.capacity)
    }

    fn stem(&self) -> Result<Cell> {
        Cell::new(self.capacity, self.lock.clone(), self.ty.iter().cloned().collect(), self.data.clone())
    }

    fn summary(&self, index: usize) -> Value {
        let mut value = self.asset.clone();
        value["index"] = json!(index);
        value["capacity"] = json!(self.capacity.to_string());
        value
    }
}

struct Control {
    selected: Option<HashSet<OutPoint>>,
    exclude: bool,
    maximum: bool,
}

impl Control {
    fn read(funding: Option<&Funding>) -> Result<Self> {
        let Some(funding) = funding else { return Ok(Self { selected: None, exclude: false, maximum: false }) };
        let selected = funding
            .inputs
            .as_ref()
            .map(|inputs| -> Result<_> {
                ensure!((1..=MAX_INPUTS).contains(&inputs.len()), "Select one to {MAX_INPUTS} funding Cells");
                let points = inputs
                    .iter()
                    .map(|point| OutPoint::from_slice(&unhex(point)?).context("Invalid funding Cell outpoint"))
                    .collect::<Result<HashSet<_>>>()?;
                ensure!(points.len() == inputs.len(), "A Cell was selected more than once");
                Ok(points)
            })
            .transpose()?;
        ensure!(selected.is_some() || funding.maximum && !funding.exclude, "Select at least one funding Cell");
        Ok(Self { selected, exclude: funding.exclude, maximum: funding.maximum })
    }

    fn allows(&self, point: &OutPoint) -> bool {
        self.selected.as_ref().is_none_or(|points| points.contains(point) != self.exclude)
    }

    fn exact(&self) -> bool {
        self.selected.is_some() && !self.exclude
    }

    fn check_inputs(&self, points: &[OutPoint]) -> Result<()> {
        let actual: HashSet<_> = points.iter().cloned().collect();
        ensure!(points.len() <= MAX_INPUTS && actual.len() == points.len(), "Batch inputs are duplicated or exceed the input limit");
        if self.exact() {
            ensure!(self.selected.as_ref() == Some(&actual), "Some selected Cells are unavailable or unrelated to this payment");
        }
        Ok(())
    }
}

struct Ledger<'a> {
    draft: &'a Draft,
    on_ckb: bool,
    sender: Script,
    native_inputs: BTreeMap<OutPoint, Cell>,
    program_cells: BTreeMap<OutPoint, Cell>,
    ckb_deps: BTreeMap<OutPoint, CellDep>,
    stem_deps: BTreeMap<OutPoint, Cell>,
    native_references: BTreeSet<OutPoint>,
    transfers: Vec<Vec<u8>>,
}

fn unique_native_cells(records: &[String]) -> Result<BTreeMap<OutPoint, Cell>> {
    ensure!(records.len() <= MAX_WALLET_CELLS, "Too many STEM cells");
    let mut cells = BTreeMap::new();
    for raw in records {
        let (point, record) = record::decode_cell(&unhex(raw)?)?;
        ensure!(cells.insert(point, record.cell).is_none(), "Duplicate STEM Cell");
    }
    Ok(cells)
}

impl<'a> Ledger<'a> {
    fn new(draft: &'a Draft, code_cells: &[String]) -> Result<Self> {
        ensure!(code_cells.len() <= MAX_INPUTS, "Too many program Cells");
        let on_ckb = draft.kind.on_ckb();
        let profile = &draft.funds.profile;
        let owner = draft.funds.sender()?;
        let sender = if on_ckb { account::ckb_lock(owner) } else { account::stem_lock(&profile.stem.lock_code, owner) };
        let mut ledger = Self {
            draft,
            on_ckb,
            sender,
            native_inputs: BTreeMap::new(),
            program_cells: unique_native_cells(code_cells)?,
            ckb_deps: BTreeMap::new(),
            stem_deps: BTreeMap::new(),
            native_references: BTreeSet::new(),
            transfers: Vec::new(),
        };
        if on_ckb {
            let points: HashSet<OutPoint> = draft.funds.ckb_cells.iter().map(|cell| cell.out_point.clone().into()).collect();
            ensure!(points.len() == draft.funds.ckb_cells.len(), "Duplicate CKB Cell");
            ledger.add_ckb_dep(CellDep::new_builder().out_point(profile.ckb.secp_dep.clone()).dep_type(DepType::DepGroup).build())?;
        } else {
            ledger.native_inputs = unique_native_cells(&draft.funds.stem_cells)?;
        }
        Ok(ledger)
    }

    fn add_ckb_dep(&mut self, dep: CellDep) -> Result<()> {
        let known = self.ckb_deps.entry(dep.out_point()).or_insert_with(|| dep.clone());
        ensure!(*known == dep, "Conflicting types for a CKB dependency");
        Ok(())
    }

    fn add_stem_dep(&mut self, point: OutPoint, hash: &Byte32) -> Result<()> {
        ensure!(point != self.draft.funds.profile.stem.lock_dep.clone().into(), "Asset and wallet require distinct STEM dependencies");
        let code = self.program_cells.get(&point).context("STEM asset program is unavailable")?;
        ensure!(blake2b_256(code.data()) == hash.as_slice(), "STEM asset program differs from the profile");
        let existing = self.stem_deps.entry(point).or_insert_with(|| code.clone());
        ensure!(existing.as_slice() == code.as_slice(), "Conflicting STEM dependency data");
        Ok(())
    }

    fn native_positions(&self, batch: &DraftPayment) -> Result<BTreeMap<AssetKind, BTreeMap<String, PaymentPosition>>> {
        let mut selected = BTreeMap::<_, BTreeSet<_>>::new();
        for (kind, id) in batch.recipients.iter().flat_map(|row| &row.assets).filter_map(Line::native) {
            selected.entry(kind).or_default().insert(id);
        }
        ensure!(!self.on_ckb || selected.is_empty(), "Native STEM assets must be sent on STEM");
        selected
            .into_iter()
            .map(|(kind, ids)| {
                let holdings = payment_positions(&self.draft.funds.profile, kind, &self.sender, &self.draft.funds.stem_cells, &ids)?;
                ensure!(holdings.len() == ids.len(), "The selected native asset has no available holding");
                Ok((kind, holdings))
            })
            .collect()
    }

    fn add_native_dependencies(&mut self, position: &PaymentPosition) -> Result<()> {
        let program = position.kind.program(&self.draft.funds.profile)?;
        self.add_stem_dep(program.dep.clone().into(), &program.code_hash)?;
        let point = &position.point;
        ensure!(*point != self.draft.funds.profile.stem.lock_dep.clone().into(), "Asset metadata overlaps the STEM wallet dependency");
        let existing = self.stem_deps.entry(point.clone()).or_insert_with(|| position.reference.clone());
        ensure!(existing.as_slice() == position.reference.as_slice(), "Conflicting asset metadata dependency");
        self.native_references.insert(point.clone());
        Ok(())
    }

    fn recipient_lock(&self, address: &str) -> Result<Script> {
        let profile = &self.draft.funds.profile;
        if self.on_ckb { account::parse_ckb(&profile.ckb.hrp, address) } else { Ok(stem_spaces::recipient(profile, address)?.0) }
    }

    fn minimum(&self, output: &Output) -> Result<u64> {
        if self.on_ckb {
            Ok(output.ckb().occupied_capacity(Capacity::bytes(output.data.len())?)?.as_u64())
        } else {
            self.draft.policy().bond(output.stem()?.as_slice().len())
        }
    }

    fn token_inputs(&mut self, token: PaymentToken<'_>) -> Result<Vec<Coin<OutPoint>>> {
        self.add_token_dep(token)?;
        self.token_coins(token)
    }

    fn add_token_dep(&mut self, token: PaymentToken<'_>) -> Result<()> {
        match token {
            PaymentToken::Bridge(token) if self.on_ckb => self.add_ckb_dep(token.l1_dep.clone().into()),
            PaymentToken::Bridge(token) => self.add_stem_dep(token.wrapped_dep.clone().into(), &token.wrapped_code),
            PaymentToken::Ckb(token) => {
                ensure!(self.on_ckb, "Standalone CKB tokens must be sent on CKB");
                self.add_ckb_dep(CellDep::new_builder().out_point(token.dep.clone()).dep_type(DepType::Code).build())
            }
        }
    }

    fn token_coins(&self, token: PaymentToken<'_>) -> Result<Vec<Coin<OutPoint>>> {
        if self.on_ckb {
            xudt::ckb_tokens_by_type(&self.draft.funds.ckb_cells, &self.sender, &token.script(true))
        } else {
            let PaymentToken::Bridge(token) = token else { anyhow::bail!("Standalone CKB tokens must be sent on CKB") };
            Ok(xudt::stem_tokens(&self.draft.funds, token)?
                .into_iter()
                .map(|coin| Coin { item: coin.item.0, capacity: coin.capacity, units: coin.units })
                .collect())
        }
    }

    fn plain_inputs(&self) -> Result<Vec<Coin<OutPoint>>> {
        let cells = if self.on_ckb {
            self.draft.funds.ckb()?
        } else {
            self.draft.funds.stem()?.into_iter().map(|(point, cell)| (point, cell.capacity())).collect()
        };
        Ok(cells.into_iter().map(|(item, capacity)| Coin { item, capacity, units: 0 }).collect())
    }

    fn find_spore(&self, route: &spore::Route) -> Result<Option<(Coin<OutPoint>, Script, Bytes)>> {
        let scripts = route.scripts(&self.draft.funds.profile)?;
        let (point, ty, data, capacity) = if self.on_ckb {
            let mut matching = self.draft.funds.ckb_cells.iter().filter_map(|cell| {
                let output: CellOutput = cell.output.clone().into();
                (output.lock() == self.sender && output.type_().to_opt().as_ref() == Some(&scripts.original)).then_some((cell, output))
            });
            let Some((cell, output)) = matching.next() else { return Ok(None) };
            ensure!(matching.next().is_none(), "Spore has multiple candidate inputs");
            let point = cell.out_point.clone().into();
            let data = Bytes::copy_from_slice(cell.output_data.as_bytes());
            (point, scripts.original.clone(), data, output.capacity().unpack())
        } else {
            let mut matching = self.native_inputs.iter().filter(|(_, cell)| {
                cell.lock() == self.sender
                    && cell.type_scripts().len() == 1
                    && cell.type_scripts().next() == Some(scripts.native.clone())
            });
            let Some((point, cell)) = matching.next() else { return Ok(None) };
            ensure!(matching.next().is_none(), "Spore has multiple candidate inputs");
            (point.clone(), scripts.native, cell.data(), cell.capacity())
        };
        spore::Identity::read(route, &scripts.original, &data)?;
        Ok(Some((Coin { item: point, capacity, units: 0 }, ty, data)))
    }

    fn spore_candidate(&self, route: &spore::Route) -> Result<(Coin<OutPoint>, Script, Bytes)> {
        self.find_spore(route)?.context(if self.on_ckb {
            "Wallet does not own the original CKB Spore"
        } else {
            "Wallet does not own the mapped STEM Spore"
        })
    }

    fn spore(&mut self, route: &spore::Route, recipient: Script) -> Result<(Coin<OutPoint>, Output)> {
        let (coin, ty, data) = self.spore_candidate(route)?;
        let mut output = self.spore_output(route, recipient, ty, data, coin.capacity)?;
        let original = route.scripts(&self.draft.funds.profile)?.original;
        output.asset["spore"] = serde_json::to_value(spore::Identity::read(route, &original, &output.data)?)?;
        Ok((coin, output))
    }

    fn spore_output(&mut self, route: &spore::Route, recipient: Script, ty: Script, data: Bytes, capacity: u64) -> Result<Output> {
        if self.on_ckb {
            self.add_ckb_dep(CellDep::new_builder().out_point(route.spore_dep.clone()).dep_type(DepType::Code).build())?;
            self.transfers.push(spore::transfer_action(&ty, route.object_id.as_slice(), &self.sender, &recipient));
        } else {
            self.add_stem_dep(route.endpoint_dep.clone().into(), &route.endpoint_code)?;
        }
        let mut output = Output::spore(recipient, ty, route, data, capacity);
        output.capacity = capacity.max(self.minimum(&output)?);
        Ok(output)
    }

    fn plan(self, points: Vec<OutPoint>, outputs: Vec<Output>, fee: u64, change: u64, key: Option<&WalletKey>) -> Result<Plan> {
        if self.on_ckb {
            let mut builder = TransactionBuilder::default()
                .set_cell_deps(self.ckb_deps.into_values().collect())
                .set_inputs(points.iter().cloned().map(|point| CkbInput::new_builder().previous_output(point).build()).collect());
            for output in outputs {
                builder = builder.output(output.ckb()).output_data(output.data.pack());
            }
            if !self.transfers.is_empty() {
                let mut witnesses = vec![ckb_types::packed::Bytes::default(); points.len()];
                witnesses.push(Bytes::from(spore::cobuild_transfers(&self.transfers)).pack());
                builder = builder.set_witnesses(witnesses);
            }
            self.draft.ckb_plan(builder.build(), fee, change, points.into_iter().map(Into::into).collect(), key)
        } else {
            let cells = outputs
                .iter()
                .map(|out| {
                    let cell = out.stem()?;
                    self.draft.policy().verify(&cell)?;
                    Ok(cell)
                })
                .collect::<Result<_>>()?;
            let selected = points
                .into_iter()
                .map(|point| {
                    let cell = self.native_inputs.get(&point).context("Selected STEM Cell is unavailable")?;
                    Ok((point, cell.clone()))
                })
                .collect::<Result<_>>()?;
            self.draft.stem_plan(&self.sender, selected, cells, self.stem_deps.into_iter().collect(), None, None, change, key)
        }
    }
}

pub(crate) fn native_asset_catalog(body: Value) -> Result<Value> {
    let funds: Funds = Funds::deserialize(&body)?;
    funds.profile.validate()?;
    let lock = account::stem_lock(&funds.profile.stem.lock_code, funds.sender()?);
    stem_spaces::assets::payment_catalog(&funds.profile, &lock, &body)
}

pub(crate) fn funding_cells(body: Value) -> Result<Value> {
    let draft: Draft = serde_json::from_value(body)?;
    draft.funds.profile.validate()?;
    ensure!(draft.kind.batch(), "Select a payment chain");
    let batch = draft.batch.as_ref().context("Missing payment")?;
    ensure!(batch.code_cells.len() <= MAX_ASSET_LINES, "Too many program Cells");
    let ledger = Ledger::new(&draft, &batch.code_cells)?;
    let native = ledger.native_positions(batch)?;
    let row = |coin: Coin<OutPoint>, asset: Value| {
        json!({
            "out_point": JsonPoint::from(coin.item), "capacity": coin.capacity.to_string(), "asset": asset,
        })
    };
    let mut cells: Vec<_> = ledger.plain_inputs()?.into_iter().map(|coin| row(coin, Value::Null)).collect();
    let mut tokens = HashSet::new();
    let mut spores = HashSet::new();
    for item in batch.recipients.iter().flat_map(|recipient| &recipient.assets) {
        match item {
            Line::Token { id, .. } => {
                let token = PaymentToken::read(&draft.funds.profile, id, ledger.on_ckb)?;
                if tokens.insert(token.id()) {
                    cells.extend(ledger.token_coins(token)?.into_iter().map(|coin| {
                        let asset = token.summary(coin.units);
                        row(coin, asset)
                    }));
                }
            }
            Line::Spore { id } => {
                let route = spore::route(&draft.funds.profile, id)?;
                if spores.insert(route.object_id.clone()) {
                    let (coin, _, _) = ledger.spore_candidate(route)?;
                    cells.push(row(coin, json!({"kind": "spore", "id": hex(route.object_id.as_slice()), "label": route.label})));
                }
            }
            Line::Capped { .. } | Line::Collectible { .. } => {}
        }
    }
    for position in native.values().flat_map(BTreeMap::values) {
        cells.extend(position.holdings.iter().map(|coin| {
            let mut asset = position.summary.clone();
            asset["amount"] = json!(coin.units.to_string());
            row(Coin { item: coin.item.clone(), capacity: coin.capacity, units: coin.units }, asset)
        }));
    }
    Ok(json!({"cells": cells, "input_limit": MAX_INPUTS}))
}

fn choose_token(mut candidates: Vec<Coin<OutPoint>>, units: u128, control: &Control) -> Result<(Vec<Coin<OutPoint>>, u128)> {
    candidates.retain(|coin| control.allows(&coin.item));
    if !control.exact() {
        return xudt::select_token(candidates, units);
    }
    let sum = candidates.iter().map(|coin| coin.units).try_fold(0u128, |a, b| a.checked_add(b)).context("Token amount overflow")?;
    Ok((candidates, sum.checked_sub(units).context("Selected Cells do not cover the token amount")?))
}

impl Draft {
    pub(super) fn batch_payment(&self, batch: &DraftPayment, fee: u64, key: Option<&WalletKey>) -> Result<Value> {
        ensure!(fee > 0, "Network fee must be positive");
        ensure!((1..=MAX_RECIPIENTS).contains(&batch.recipients.len()), "Enter one to {MAX_RECIPIENTS} recipients");
        ensure!(batch.code_cells.len() <= MAX_ASSET_LINES, "Too many program Cells");
        ensure!(
            batch.recipients.iter().map(|recipient| recipient.assets.len()).sum::<usize>() <= MAX_ASSET_LINES,
            "A payment can include up to {MAX_ASSET_LINES} asset lines"
        );
        let control = Control::read(self.funding.as_ref())?;
        ensure!(!control.maximum || batch.recipients.len() == 1, "Maximum is available for a single recipient");
        let mut ledger = Ledger::new(self, &batch.code_cells)?;
        let native = ledger.native_positions(batch)?;
        let mut assigned_spores = HashSet::new();
        let mut assigned_collectibles = HashSet::new();
        let mut token_totals = BTreeMap::new();
        let mut capped_totals = BTreeMap::new();
        let mut assets_in = Vec::new();
        let mut recipients = Vec::new();
        for (index, row) in batch.recipients.iter().enumerate() {
            let mut build = || -> Result<_> {
                let address = row.recipient.trim();
                let lock = ledger.recipient_lock(address)?;
                let requested = amount(&row.amount)?;
                ensure!(requested == 0 || !control.maximum, "Leave the amount empty to send the maximum");
                let mut outputs = Vec::new();
                let mut tokens = HashSet::new();
                let mut capped = HashSet::new();
                for item in &row.assets {
                    match item {
                        Line::Token { id, amount } => {
                            let token = PaymentToken::read(&self.funds.profile, id, ledger.on_ckb)?;
                            ensure!(tokens.insert(token.id()), "This recipient already has this xUDT");
                            let units = fixed_amount(amount, token.decimals())?;
                            ensure!(units > 0, "xUDT amount must be positive");
                            let count = token_totals.entry(token.id()).or_insert((token, 0u128));
                            count.1 = count.1.checked_add(units).context("xUDT amount overflow")?;
                            let mut output = Output::token(lock.clone(), token.script(ledger.on_ckb), token, units);
                            output.capacity = ledger.minimum(&output)?;
                            outputs.push(output);
                        }
                        Line::Spore { id } => {
                            let route = spore::route(&self.funds.profile, id)?;
                            ensure!(assigned_spores.insert(route.object_id.clone()), "A Spore can only be sent once in a payment");
                            let (input, output) = ledger.spore(route, lock.clone())?;
                            ensure!(control.allows(&input.item), "The Spore's Cell is required for this recipient");
                            assets_in.push(input);
                            outputs.push(output);
                        }
                        Line::Capped { id, amount } => {
                            ensure!(capped.insert(id), "This recipient already has this capped token");
                            let position = &native[&AssetKind::Capped][id];
                            let units = fixed_amount(amount, u8::deserialize(&position.summary["decimals"])?)?;
                            ensure!(units > 0, "Token amount must be positive");
                            let count = capped_totals.entry(id).or_insert((position, 0u128));
                            count.1 = count.1.checked_add(units).context("Token amount overflow")?;
                            let mut output = Output::native_asset(lock.clone(), position, units, 0);
                            output.capacity = ledger.minimum(&output)?;
                            outputs.push(output);
                        }
                        Line::Collectible { id } => {
                            ensure!(assigned_collectibles.insert(id), "A collectible can only be sent once in a payment");
                            let position = &native[&AssetKind::Collectible][id];
                            let input = position.holdings.first().context("Collectible title is unavailable")?;
                            ensure!(control.allows(&input.item), "The collectible's title Cell is required");
                            ledger.add_native_dependencies(position)?;
                            let mut output = Output::native_asset(lock.clone(), position, 1, input.capacity);
                            output.capacity = output.capacity.max(ledger.minimum(&output)?);
                            assets_in.push(Coin { item: input.item.clone(), capacity: input.capacity, units: 1 });
                            outputs.push(output);
                        }
                    }
                }
                if outputs.is_empty() || row.separate_capacity {
                    ensure!(requested > 0 || control.maximum || !outputs.is_empty(), "Enter a capacity amount or add an asset");
                    let mut output = Output::plain(lock, requested);
                    let minimum = ledger.minimum(&output)?;
                    ensure!(control.maximum || requested >= minimum, "Minimum output capacity is {} CKB", display(minimum));
                    output.capacity = requested.max(minimum);
                    outputs.insert(0, output);
                } else if requested > 0 {
                    let minimum = total(outputs.iter().map(|out| out.capacity))?;
                    ensure!(requested >= minimum, "The assets require at least {} CKB of capacity", display(minimum));
                    outputs[0].capacity = total([outputs[0].capacity, requested - minimum])?;
                }
                Ok((address, outputs))
            };
            let (address, outputs) = build().map_err(|error| anyhow::anyhow!("Recipient {}: {error}", index + 1))?;
            recipients.push((address, outputs));
        }

        let mut token_change = Vec::new();
        for (token, required) in token_totals.into_values() {
            let (inputs, change) = choose_token(ledger.token_inputs(token)?, required, &control)
                .map_err(|error| anyhow::anyhow!("{}: {error}", token.symbol()))?;
            assets_in.extend(inputs);
            if change > 0 {
                let mut output = Output::token(ledger.sender.clone(), token.script(ledger.on_ckb), token, change);
                output.capacity = ledger.minimum(&output)?;
                token_change.push(output);
            }
        }
        for (position, required) in capped_totals.into_values() {
            ledger.add_native_dependencies(position)?;
            let (inputs, change) = choose_token(
                position
                    .holdings
                    .iter()
                    .map(|coin| Coin { item: coin.item.clone(), capacity: coin.capacity, units: coin.units })
                    .collect(),
                required,
                &control,
            )?;
            assets_in.extend(inputs);
            if change > 0 {
                let mut output = Output::native_asset(ledger.sender.clone(), position, change, 0);
                output.capacity = ledger.minimum(&output)?;
                token_change.push(output);
            }
        }
        let plain_min = ledger.minimum(&Output::plain(ledger.sender.clone(), 0))?;
        let mut plain = ledger.plain_inputs()?;
        plain.retain(|coin| control.allows(&coin.item));
        let sent = total(recipients.iter().flat_map(|(_, outputs)| outputs.iter().map(|out| out.capacity)))?;
        let target = total([sent, fee])?;
        let typed_min = total(token_change.iter().map(|out| out.capacity))?;

        let (points, plain_change, typed_change) = if control.exact() || control.maximum {
            ensure!(assets_in.len() <= MAX_INPUTS, "Too many asset input Cells");
            if !control.exact() {
                plain.sort_by(|a, b| b.capacity.cmp(&a.capacity).then_with(|| a.item.as_slice().cmp(b.item.as_slice())));
                plain.truncate(MAX_INPUTS - assets_in.len());
            }
            assets_in.extend(plain);
            let sum = total(assets_in.iter().map(|coin| coin.capacity))?;
            let remainder = sum
                .checked_sub(total([target, typed_min])?)
                .context("Funding Cells do not cover the outputs, fee and token change")?;
            let points = assets_in.into_iter().map(|coin| coin.item).collect();
            if control.maximum {
                let first = &mut recipients[0].1[0];
                first.capacity = total([first.capacity, remainder])?;
                (points, 0, typed_min)
            } else if remainder == 0 || remainder >= plain_min {
                (points, remainder, typed_min)
            } else {
                ensure!(typed_min > 0, "Selected Cells would leave change below the minimum Cell capacity");
                (points, 0, total([typed_min, remainder])?)
            }
        } else {
            let funded = xudt::fund(assets_in, plain, target, typed_min, plain_min)?;
            (funded.inputs, funded.plain_change, funded.typed_change)
        };
        control.check_inputs(&points)?;
        if let Some(first) = token_change.first_mut() {
            first.capacity = total([first.capacity, typed_change - typed_min])?;
        }
        let mut outputs = Vec::new();
        let mut summary = Vec::new();
        for (address, group) in recipients {
            let capacity = total(group.iter().map(|out| out.capacity))?;
            let lines = group.iter().enumerate().map(|(index, out)| out.summary(outputs.len() + index)).collect::<Vec<_>>();
            summary.push(json!({"recipient": address, "capacity": capacity.to_string(), "outputs": lines}));
            outputs.extend(group);
        }
        let sent = total(outputs.iter().map(|out| out.capacity))?;
        let changes = token_change.iter().enumerate().map(|(index, out)| out.summary(outputs.len() + index)).collect::<Vec<_>>();
        outputs.extend(token_change);
        if plain_change > 0 {
            outputs.push(Output::plain(ledger.sender.clone(), plain_change));
        }
        let change = total([plain_change, typed_change])?;
        let references = ledger.native_references.iter().cloned().map(JsonPoint::from).collect::<Vec<_>>();
        let (id, _, points, transaction, template) = ledger.plan(points, outputs, fee, change, key)?;
        let mut review = json!({"id": id, "amount": sent.to_string(), "fee": fee.to_string(), "change": change.to_string(),
            "inputs": points, "transaction": transaction, "ckb_template": template,
            "batch": {"recipients": summary, "token_change": changes}});
        if !references.is_empty() {
            review["batch"]["asset_references"] = json!(references);
        }
        Ok(review)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::payment::{capped::wire as capped, collectible::wire as collectible};
    use crate::tests::{PHRASE, live, point, profile};

    #[test]
    fn batch_transfers_native_holdings_and_binds_metadata_without_spending_it() -> Result<()> {
        let mut config = profile();
        let cap_program = b"capped test program";
        let art_program = b"collectible test program";
        let cap_hash: Byte32 = blake2b_256(cap_program).pack();
        let art_hash: Byte32 = blake2b_256(art_program).pack();
        config["capped_token"] = json!({"code_hash": hex(cap_hash.as_slice()), "dep": JsonPoint::from(point(68))});
        config["collectible"] = json!({"code_hash": hex(art_hash.as_slice()), "dep": JsonPoint::from(point(69))});
        let cfg = Profile::read(&config)?;
        let args = account::arguments(&account::key(PHRASE, 0)?);
        let owner = account::stem_lock(&cfg.stem.lock_code, args);
        let recipient = account::stem_address(&cfg.stem.network, account::arguments(&account::key(PHRASE, 1)?))?;
        let second = account::stem_address(&cfg.stem.network, account::arguments(&account::key(PHRASE, 2)?))?;
        let cap_type = |role| account::script(&cap_hash, ScriptHashType::Data, &capped::arguments(role, &[41; 36]));
        let editor = owner.calc_script_hash().unpack();
        let art_type = |role| account::script(&art_hash, ScriptHashType::Data, &collectible::arguments(role, &editor, &[42; 36]));
        let cap_id = hex(cap_type(capped::HOLDING).calc_script_hash().as_slice());
        let art_id = hex(art_type(collectible::TITLE).calc_script_hash().as_slice());
        let supply = capped::Supply {
            issued: 4000,
            burned: 0,
            metadata: capped::Metadata { name: "Studio credit", symbol: "STUDIO", uri: "", decimals: 2, cap: 5000 },
        };
        let art = collectible::State {
            editable: true,
            retired: false,
            revision: 2,
            metadata: collectible::Metadata {
                name: "Paper study",
                description: "",
                artwork_link: "",
                related_link: "",
                properties: &[],
                image: &[],
            },
        };
        let mut supply_bytes = [0; capped::MAX_STATE_SIZE];
        let supply_size = supply.encode(&mut supply_bytes).unwrap();
        let mut artwork_bytes = vec![0; collectible::MAX_STATE_SIZE];
        let artwork_size = art.encode(&mut artwork_bytes).unwrap();
        let record = |tag, capacity, types, data: &[u8]| -> Result<_> {
            Ok(live(&point(tag), &Cell::new(capacity, owner.clone(), types, Bytes::copy_from_slice(data))?))
        };
        let capped_rows = [
            record(71, 10_000_000_000, vec![cap_type(capped::HOLDING)], &4000u128.to_le_bytes())?,
            record(72, 10_000_000_000, vec![cap_type(capped::CONTROLLER)], &supply_bytes[..supply_size])?,
        ];
        let collectible_rows = [
            record(73, 12_000_000_000, vec![art_type(collectible::TITLE)], &[])?,
            record(74, 10_000_000_000, vec![art_type(collectible::CONTENT)], &artwork_bytes[..artwork_size])?,
        ];
        let native_assets = json!({"profile": config, "sender_args": hex(&args),
            "reserved": [], "capped_cells": capped_rows, "collectible_cells": collectible_rows});
        let catalog = native_asset_catalog(native_assets.clone())?;
        assert_eq!(catalog[0]["amount"], "4000");
        assert_eq!(catalog[1]["label"], "Paper study");
        let mut reserved = native_assets;
        reserved["reserved"] = json!([hex(point(72).as_slice()), hex(point(73).as_slice())]);
        assert_eq!(native_asset_catalog(reserved)?, json!([]));
        let plain = record(75, 100_000_000_000, vec![], &[])?;
        let body = json!({"profile": config, "sender_args": hex(&args), "kind": "stem_batch", "recipient": "", "amount": "0",
            "fee": "0.01", "bond_per_byte": 1000000, "state_overhead": 80,
            "stem_code": record(5, 1_000_000_000, vec![], b"test Lock ELF")?,
            "stem_cells": [plain, capped_rows[0], capped_rows[1], collectible_rows[0], collectible_rows[1]],
            "batch": {"recipients": [
                {"recipient": recipient, "amount": "0", "assets": [{"kind": "capped", "id": cap_id, "amount": "1.25"},
                    {"kind": "collectible", "id": art_id}]},
                {"recipient": second, "amount": "18", "assets": [{"kind": "capped", "id": cap_id, "amount": "2.5"}]}],
                "code_cells": [record(68, 1_000_000_000, vec![], cap_program)?, record(69, 1_000_000_000, vec![], art_program)?]}});
        let funding = funding_cells(body.clone())?;
        assert_eq!(funding["cells"].as_array().unwrap().len(), 3);
        let prepared = crate::request("prepare", body.clone(), &[])?;
        assert_eq!(prepared["batch"]["recipients"][0]["outputs"][0]["amount"], "125");
        assert_eq!(prepared["batch"]["recipients"][0]["outputs"][1]["capacity"], "12000000000");
        assert_eq!(prepared["batch"]["recipients"][1]["outputs"][0]["amount"], "250");
        assert_eq!(prepared["batch"]["token_change"][0]["amount"], "3625");
        let references = json!([JsonPoint::from(point(72)), JsonPoint::from(point(74))]);
        assert_eq!(prepared["batch"]["asset_references"], references);
        let signed = crate::request("sign", body.clone(), PHRASE)?;
        assert_eq!(signed["id"], prepared["id"]);
        assert_eq!(signed["funding_details"], prepared["funding_details"]);
        let details = signed["funding_details"]["inputs"].as_array().unwrap();
        assert_eq!(details.len(), 2);
        assert!(details.iter().all(|row| row["typed"] == true));
        let tx = Transaction::from_slice(&unhex(signed["transaction"].as_str().unwrap())?)?;
        assert_eq!(tx.cell_deps().len(), 5);
        assert_eq!(tx.inputs().len(), 2);
        assert_eq!(tx.witnesses().len(), 1);
        let mut exact = body.clone();
        exact["funding"] = json!({"inputs": [hex(point(71).as_slice()), hex(point(73).as_slice())]});
        assert_eq!(crate::request("prepare", exact, &[])?["id"], prepared["id"]);
        let mut excluded = body.clone();
        excluded["funding"] = json!({"exclude": true, "inputs": [hex(point(73).as_slice())]});
        assert!(crate::request("prepare", excluded, &[]).unwrap_err().to_string().contains("title Cell is required"));
        let mut duplicate = body.clone();
        duplicate["batch"]["recipients"][1]["assets"].as_array_mut().unwrap().push(json!({"kind": "collectible", "id": art_id}));
        assert!(crate::request("prepare", duplicate, &[]).unwrap_err().to_string().contains("only be sent once"));
        let mut missing_metadata = body.clone();
        missing_metadata["stem_cells"].as_array_mut().unwrap().remove(4);
        assert!(crate::request("prepare", missing_metadata, &[]).is_err());

        let mut combine = body;
        let batch = combine.as_object_mut().unwrap().remove("batch").unwrap();
        combine["kind"] = json!("stem_consolidate");
        combine["recipient"] = json!(account::stem_address(&cfg.stem.network, args)?);
        combine["consolidation_code"] = batch["code_cells"].clone();
        combine["stem_cells"][1] = json!(record(71, 10_000_000_000, vec![cap_type(capped::HOLDING)], &2500u128.to_le_bytes())?);
        combine["stem_cells"].as_array_mut().unwrap()
            .push(json!(record(76, 10_000_000_000, vec![cap_type(capped::HOLDING)], &1500u128.to_le_bytes())?));
        let selected = |tags: &[u8]| json!({"maximum": true, "inputs": tags.iter().map(|tag| hex(point(*tag).as_slice())).collect::<Vec<_>>()});
        combine["funding"] = selected(&[71, 73, 76]);
        let inventory = consolidation::funding_cells(combine.clone())?;
        assert_eq!(inventory["cells"].as_array().unwrap().len(), 3);
        assert_eq!(inventory["cells"][0]["asset"]["symbol"], "STUDIO");
        assert_eq!(inventory["cells"][2]["asset"]["label"], "Paper study");
        assert_eq!(inventory["programs"], json!([JsonPoint::from(point(68)), JsonPoint::from(point(69))]));
        assert_eq!(consolidation::native_requirements(combine.clone())?, json!(["capped", "collectible"]));
        let reviewed = crate::request("prepare", combine.clone(), &[])?;
        let summary = &reviewed["consolidation"];
        assert_eq!(summary["before"], 3);
        assert_eq!(summary["after"], 2);
        assert_eq!(summary["asset_references"], references);
        assert_eq!(&summary["input_cells"], &inventory["cells"]);
        assert_eq!(summary["outputs"][0]["amount"], "4000");
        assert_eq!(summary["outputs"][0]["type_hash"], cap_id);
        assert_eq!(summary["outputs"][1]["type_hash"], art_id);
        assert_eq!(summary["outputs"][1]["capacity"], "12000000000");
        let signed = crate::request("sign", combine.clone(), PHRASE)?;
        assert_eq!(signed["id"], reviewed["id"]);
        assert_eq!(&signed["consolidation"], summary);
        let transaction = Transaction::from_slice(&unhex(signed["transaction"].as_str().unwrap())?)?;
        assert_eq!(transaction.inputs().len(), 3);
        assert_eq!(transaction.cell_deps().len(), 5);
        let outputs = transaction.outputs().collect::<Vec<_>>();
        assert!(outputs.iter().all(|out| out.lock() == owner));
        assert_eq!(outputs[0].data().as_ref(), &4000u128.to_le_bytes());
        assert!(outputs[1].data().is_empty());
        assert_eq!(total(outputs.iter().map(Cell::capacity))?, 31_999_000_000);
        combine["funding"] = selected(&[73, 75]);
        let collectible = crate::request("prepare", combine.clone(), &[])?;
        assert_eq!(collectible["consolidation"]["outputs"][0]["id"], art_id);
        assert_eq!(collectible["consolidation"]["outputs"][0]["capacity"], "111999000000");
        combine["funding"] = selected(&[72, 75]);
        assert!(crate::request("prepare", combine, &[]).unwrap_err().to_string().contains("unsupported"));
        Ok(())
    }
}
