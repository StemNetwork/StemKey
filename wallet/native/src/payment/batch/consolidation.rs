use super::*;
use stem_spaces::assets::native_holding;

struct SporeCell<'a> {
    route: &'a spore::Route,
    coin: Coin<OutPoint>,
    ty: Script,
    data: Bytes,
}

struct Inventory<'a> {
    plain: Vec<Coin<OutPoint>>,
    tokens: Vec<(PaymentToken<'a>, Vec<Coin<OutPoint>>)>,
    spores: Vec<SporeCell<'a>>,
    native: Vec<PaymentPosition>,
}

impl<'a> Inventory<'a> {
    fn read(ledger: &Ledger<'a>, select: impl Fn(&OutPoint) -> bool, include_native: bool) -> Result<Self> {
        let plain = ledger.plain_inputs()?.into_iter().filter(|coin| select(&coin.item)).collect();
        let profile = &ledger.draft.funds.profile;
        let bridge_tokens = profile.bridge.iter().flat_map(|bridge| &bridge.tokens).map(PaymentToken::Bridge);
        let ckb_tokens = ledger.on_ckb.then_some(&profile.ckb.payment_tokens).into_iter().flatten().map(PaymentToken::Ckb);
        let mut tokens = Vec::new();
        for token in bridge_tokens.chain(ckb_tokens) {
            let coins: Vec<_> = ledger.token_coins(token)?.into_iter().filter(|coin| select(&coin.item)).collect();
            if !coins.is_empty() {
                tokens.push((token, coins));
            }
        }
        let mut spores = Vec::new();
        if let Some(bridge) = &profile.bridge {
            for route in &bridge.spores {
                if let Some((coin, ty, data)) = ledger.find_spore(route)?.filter(|(coin, _, _)| select(&coin.item)) {
                    spores.push(SporeCell { route, coin, ty, data });
                }
            }
        }
        let mut native = Vec::new();
        if include_native {
            for (kind, ids) in native_ids(ledger, &select) {
                let ids: BTreeSet<_> = ids.iter().map(String::as_str).collect();
                let holdings = payment_positions(profile, kind, &ledger.sender, &ledger.draft.funds.stem_cells, &ids)?;
                ensure!(holdings.len() == ids.len(), "The selected native asset has no available holding");
                native.extend(holdings.into_values().map(|mut position| {
                    position.holdings.retain(|coin| select(&coin.item));
                    position
                }));
            }
        }
        Ok(Self { plain, tokens, spores, native })
    }

    fn coins(&self) -> impl Iterator<Item = &Coin<OutPoint>> {
        self.plain.iter().chain(self.tokens.iter().flat_map(|(_, coins)| coins)).chain(self.spores.iter().map(|spore| &spore.coin))
            .chain(self.native.iter().flat_map(|position| &position.holdings))
    }

    fn input_rows(&self) -> Vec<Value> {
        let row = |coin: &Coin<OutPoint>, asset: Value| json!({
            "out_point": JsonPoint::from(coin.item.clone()), "capacity": coin.capacity.to_string(), "asset": asset,
        });
        let mut cells: Vec<_> = self.plain.iter().map(|coin| row(coin, Value::Null)).collect();
        for (token, coins) in &self.tokens {
            cells.extend(coins.iter().map(|coin| row(coin, token.summary(coin.units))));
        }
        for spore in &self.spores {
            cells.push(row(&spore.coin, json!({
                "kind": "spore", "id": hex(spore.route.object_id.as_slice()), "label": spore.route.label,
            })));
        }
        for position in &self.native {
            cells.extend(position.holdings.iter().map(|coin| {
                let mut asset = position.summary.clone();
                if position.kind.fungible() {
                    asset["amount"] = json!(coin.units.to_string());
                }
                let mut input = row(coin, asset);
                input["asset_reference"] = json!(JsonPoint::from(position.point.clone()));
                input
            }));
        }
        cells
    }
}

fn native_ids(ledger: &Ledger<'_>, select: impl Fn(&OutPoint) -> bool) -> BTreeMap<AssetKind, BTreeSet<String>> {
    let mut ids = BTreeMap::<_, BTreeSet<_>>::new();
    for (point, cell) in &ledger.native_inputs {
        if cell.lock() == ledger.sender && select(point) {
            if let Some((kind, ty)) = native_holding(&ledger.draft.funds.profile, cell) {
                ids.entry(kind).or_default().insert(hex(ty.calc_script_hash().as_slice()));
            }
        }
    }
    ids
}

pub(crate) fn native_requirements(body: Value) -> Result<Value> {
    let draft: Draft = serde_json::from_value(body)?;
    draft.funds.profile.validate()?;
    ensure!(draft.kind.consolidation(), "Select a chain for consolidation");
    let control = Control::read(draft.funding.as_ref())?;
    let ledger = Ledger::new(&draft, &[])?;
    Ok(json!(native_ids(&ledger, |point| control.allows(point)).into_keys().collect::<Vec<_>>()))
}

pub(crate) fn funding_cells(body: Value) -> Result<Value> {
    funding_inventory(body, false)
}

pub(crate) fn website_funding(body: Value) -> Result<Value> {
    funding_inventory(body, true)
}

fn funding_inventory(body: Value, website: bool) -> Result<Value> {
    let draft: Draft = serde_json::from_value(body)?;
    draft.funds.profile.validate()?;
    ensure!(draft.kind.consolidation(), "Select a chain for consolidation");
    let ledger = Ledger::new(&draft, &[])?;
    let control = Control::read(draft.funding.as_ref().filter(|_| !website))?;
    let inventory = Inventory::read(&ledger, |point| control.allows(point), !website)?;
    let mut cells = inventory.input_rows();
    let mut programs: BTreeSet<OutPoint> = BTreeSet::new();
    if !ledger.on_ckb {
        programs.extend(inventory.tokens.iter().filter_map(|(token, _)| match token {
            PaymentToken::Bridge(token) => Some(token.wrapped_dep.clone().into()),
            PaymentToken::Ckb(_) => None,
        }));
        for spore in &inventory.spores {
            programs.insert(spore.route.endpoint_dep.clone().into());
        }
        for position in &inventory.native {
            programs.insert(position.kind.program(&draft.funds.profile)?.dep.clone().into());
        }
    }
    if website && !ledger.on_ckb {
        for (point, cell) in &ledger.native_inputs {
            if let Some(asset) = native_asset(&draft.funds.profile, &ledger.sender, cell)? {
                cells.push(
                    json!({"out_point": JsonPoint::from(point.clone()), "capacity": cell.capacity().to_string(), "asset": asset}),
                );
            }
        }
    }
    Ok(json!({"cells": cells, "input_limit": MAX_INPUTS, "programs": programs.into_iter().map(JsonPoint::from).collect::<Vec<_>>()}))
}

fn native_asset(profile: &Profile, owner: &Script, cell: &Cell) -> Result<Option<Value>> {
    if cell.lock() != *owner {
        return Ok(None);
    }
    let Some((kind, ty)) = native_holding(profile, cell) else { return Ok(None) };
    let id = hex(ty.calc_script_hash().as_slice());
    let units = kind.units(cell)?;
    Ok(Some(if kind.fungible() { json!({"kind": "cappedToken", "id": id, "amount": units.to_string()}) }
        else { json!({"kind": "collectible", "id": id}) }))
}

pub(in crate::payment) fn prepare(draft: &Draft, fee: u64, key: Option<&WalletKey>) -> Result<Value> {
    let control = Control::read(draft.funding.as_ref())?;
    ensure!(
        control.maximum && control.exact() && control.selected.as_ref().is_some_and(|inputs| inputs.len() >= 2),
        "Select at least two Cells to combine"
    );
    let mut ledger = Ledger::new(draft, &draft.consolidation_code)?;
    let owner = ledger.recipient_lock(draft.recipient.trim())?;
    ensure!(owner == ledger.sender, "Combined Cells must return to this wallet account");
    let inventory = Inventory::read(&ledger, |point| control.allows(point), true)?;
    let points: Vec<_> = inventory.coins().map(|coin| coin.item.clone()).collect();
    ensure!(
        control.selected.as_ref().is_some_and(|selected| selected.len() == points.len())
            && points.iter().collect::<HashSet<_>>().len() == points.len(),
        "Some selected Cells are unavailable or unsupported for consolidation"
    );
    let capacity =
        total(inventory.coins().map(|coin| coin.capacity))?.checked_sub(fee).context("Selected Cells do not cover the network fee")?;
    let input_cells = inventory.input_rows();

    let mut outputs = Vec::new();
    for (token, coins) in inventory.tokens {
        let units = coins.iter().try_fold(0u128, |units, coin| units.checked_add(coin.units).context("xUDT amount overflow"))?;
        ledger.add_token_dep(token)?;
        let mut output = Output::token(owner.clone(), token.script(ledger.on_ckb), token, units);
        output.capacity = ledger.minimum(&output)?;
        outputs.push(output);
    }
    for spore in inventory.spores {
        outputs.push(ledger.spore_output(spore.route, owner.clone(), spore.ty, spore.data, 0)?);
    }
    for position in inventory.native {
        let units = position.holdings.iter().try_fold(0u128, |units, coin| units.checked_add(coin.units).context("Token amount overflow"))?;
        let preserved = if position.kind.fungible() { 0 } else { position.holdings[0].capacity };
        ledger.add_native_dependencies(&position)?;
        let mut output = Output::native_asset(owner.clone(), &position, units, preserved);
        output.capacity = preserved.max(ledger.minimum(&output)?);
        outputs.push(output);
    }
    if outputs.is_empty() {
        let mut output = Output::plain(owner, 0);
        output.capacity = ledger.minimum(&output)?;
        outputs.push(output);
    }
    ensure!(outputs.len() < points.len(), "These Cells cannot be combined into fewer Cells");
    let minimum = total(outputs.iter().map(|cell| cell.capacity))?;
    let remainder =
        capacity.checked_sub(minimum).context("Selected Cells do not cover minimum output capacity and the network fee")?;
    outputs[0].capacity = total([outputs[0].capacity, remainder])?;
    let output_cells: Vec<_> = outputs.iter().enumerate().map(|(index, output)| {
        let mut row = output.summary(index);
        if let Some(script) = &output.ty {
            row["type_hash"] = json!(hex(script.calc_script_hash().as_slice()));
        }
        row
    }).collect();
    let mut summary = json!({"before": points.len(), "after": outputs.len(), "input_cells": input_cells, "outputs": output_cells});
    if !ledger.native_references.is_empty() {
        summary["asset_references"] = json!(ledger.native_references.iter().cloned().map(JsonPoint::from).collect::<Vec<_>>());
    }
    let (id, _, points, transaction, template) = ledger.plan(points, outputs, fee, 0, key)?;
    Ok(json!({"id": id, "amount": capacity.to_string(), "fee": fee.to_string(), "change": "0",
        "inputs": points, "transaction": transaction, "ckb_template": template, "consolidation": summary}))
}
