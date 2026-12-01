use super::*;
use xudt::Coin;

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum Selection {
    Token { id: String, amount: String },
    Spore { id: String },
}

pub(super) enum Asset<'a> {
    Token(&'a xudt::Token, Script),
    Spore(&'a spore::Route, Script),
}

pub(super) fn catalogue(profile: &Profile) -> impl Iterator<Item = Result<Asset<'_>>> {
    profile.bridge.iter().flat_map(|bridge| {
        bridge
            .tokens
            .iter()
            .map(|token| Ok(Asset::Token(token, token.l1_type.clone().into())))
            .chain(bridge.spores.iter().map(|route| Ok(Asset::Spore(route, route.scripts(profile)?.original))))
    })
}

impl Asset<'_> {
    pub(super) fn ty(&self) -> &Script {
        match self {
            Self::Token(_, ty) | Self::Spore(_, ty) => ty,
        }
    }

    pub(super) fn dependency(&self) -> CellDep {
        match self {
            Self::Token(token, _) => token.l1_dep.clone().into(),
            Self::Spore(route, _) => CellDep::new_builder().out_point(route.spore_dep.clone()).dep_type(DepType::Code).build(),
        }
    }

    fn output(&self, lock: Script, data: Bytes, capacity: u64) -> Result<(CellOutput, Bytes)> {
        let minimum = occupied(&xudt::ckb_output(lock.clone(), Some(self.ty().clone()), 0), data.len())?;
        Ok((xudt::ckb_output(lock, Some(self.ty().clone()), capacity.max(minimum)), data))
    }

    fn spore_witness(&self, from: &Script, to: &Script) -> Option<ckb_types::packed::Bytes> {
        let Self::Spore(route, ty) = self else { return None };
        let action = spore::transfer_action(ty, route.object_id.as_slice(), from, to);
        Some(Bytes::from(spore::cobuild_transfers(&[action])).pack())
    }
}

fn spores<'a>(cells: &'a [CkbCell], owner: &Script, ty: &Script) -> impl Iterator<Item = (&'a CkbCell, CellOutput)> + use<'a> {
    let owner = owner.clone();
    let ty = ty.clone();
    cells.iter().filter_map(move |cell| {
        let output: CellOutput = cell.output.clone().into();
        (output.lock() == owner && output.type_().to_opt().as_ref() == Some(&ty)).then_some((cell, output))
    })
}

pub(super) fn balances(profile: &Profile, lock: &Script, cells: &[CkbCell]) -> Result<Value> {
    let mut rows = Vec::new();
    for asset in catalogue(profile) {
        match asset? {
            Asset::Token(token, _) => {
                let amount = xudt::ckb_token_balance(cells, lock, &token.l1_type.clone().into())?;
                if amount > 0 {
                    rows.push(json!({"kind": "token", "id": hex(&token.id()), "symbol": token.symbol,
                        "decimals": token.decimals, "amount": amount.to_string()}));
                }
            }
            Asset::Spore(route, ty) => {
                let mut matching = spores(cells, lock, &ty);
                if let Some((cell, _)) = matching.next() {
                    ensure!(matching.next().is_none(), "The space has multiple Cells for one Spore");
                    if spore::Identity::read(route, &ty, cell.output_data.as_bytes()).is_ok() {
                        rows.push(json!({"kind": "spore", "id": hex(route.object_id.as_slice()), "label": route.label}));
                    }
                }
            }
        }
    }
    Ok(json!(rows))
}

pub(super) fn occupied(output: &CellOutput, data_len: usize) -> Result<u64> {
    Ok(output.occupied_capacity(Capacity::bytes(data_len)?)?.as_u64())
}

pub(super) struct Funding {
    pub(super) points: Vec<OutPoint>,
    pub(super) outputs: Vec<(CellOutput, Bytes)>,
    pub(super) dependency: CellDep,
    pub(super) witness: Option<ckb_types::packed::Bytes>,
}

pub(super) fn fund(
    profile: &Profile,
    policy: &Policy,
    selection: Selection,
    cells: &[CkbCell],
    recipient: Script,
    carried: u64,
    fee: u64,
) -> Result<Funding> {
    let plain = plain_ckb_cells(cells, &policy.lock)?;
    let plain = plain.into_iter().map(|(item, capacity)| Coin { item, capacity, units: 0 }).collect();
    let (asset, inputs, data, change, original_capacity) = match selection {
        Selection::Token { id, amount } => {
            let token = profile.token(&id)?;
            let units = fixed_amount(&amount, token.decimals)?;
            ensure!(units > 0, "xUDT amount must be positive");
            let (inputs, change) = xudt::select_token(xudt::ckb_tokens_for(cells, &policy.lock, token)?, units)?;
            let asset = Asset::Token(token, token.l1_type.clone().into());
            let change = (change > 0).then(|| Bytes::copy_from_slice(&change.to_le_bytes()));
            (asset, inputs, Bytes::copy_from_slice(&units.to_le_bytes()), change, 0)
        }
        Selection::Spore { id } => {
            let route = spore::route(profile, &id)?;
            let ty = route.scripts(profile)?.original;
            let mut matching = spores(cells, &policy.lock, &ty);
            let (cell, output) = matching.next().context("This space does not hold the Spore")?;
            ensure!(matching.next().is_none(), "The space has multiple Cells for one Spore");
            let data = Bytes::copy_from_slice(cell.output_data.as_bytes());
            spore::Identity::read(route, &ty, &data)?;
            let capacity = output.capacity().unpack();
            let inputs = vec![Coin { item: cell.out_point.clone().into(), capacity, units: 0 }];
            (Asset::Spore(route, ty), inputs, data, None, capacity)
        }
    };
    let payout = asset.output(recipient.clone(), data, carried.max(original_capacity))?;
    let paid: u64 = payout.0.capacity().unpack();
    ensure!(carried == 0 || paid == carried, "Carried capacity must be at least {} CKB", display(paid));
    let typed_change = change.map(|data| asset.output(policy.lock.clone(), data, 0)).transpose()?;
    let minimum = typed_change.as_ref().map_or(0, |(output, _)| output.capacity().unpack());
    let funding = xudt::fund(inputs, plain, total([paid, fee])?, minimum, ckb_min(policy.lock.clone(), 0)?)?;
    let mut outputs = vec![payout];
    if let Some((output, data)) = typed_change {
        outputs.push((output.as_builder().capacity(funding.typed_change).build(), data));
    }
    if funding.plain_change > 0 {
        outputs.push((xudt::ckb_output(policy.lock.clone(), None, funding.plain_change), Bytes::new()));
    }
    Ok(Funding {
        points: funding.inputs,
        outputs,
        dependency: asset.dependency(),
        witness: asset.spore_witness(&policy.lock, &recipient),
    })
}

pub(super) struct Payout<'a> {
    asset: Option<Asset<'a>>,
    recipient: Script,
    data: Bytes,
    paid: u64,
    token_inputs: u128,
    spore_inputs: usize,
}

impl<'a> Payout<'a> {
    pub(super) fn new(profile: &'a Profile, payout: CellOutput, data: Bytes) -> Result<Self> {
        let asset = if let Some(ty) = payout.type_().to_opt() {
            let mut found = None;
            for asset in catalogue(profile) {
                let asset = asset?;
                if *asset.ty() == ty {
                    ensure!(found.is_none(), "The asset Type is configured more than once");
                    found = Some(asset);
                }
            }
            Some(found.context("The proposal uses an unconfigured asset Type")?)
        } else {
            ensure!(data.is_empty(), "A capacity payment cannot carry data");
            None
        };
        Ok(Self { asset, recipient: payout.lock(), data, paid: payout.capacity().unpack(), token_inputs: 0, spore_inputs: 0 })
    }

    pub(super) fn deps(&self, policy: &Policy) -> Vec<CellDep> {
        [Some(policy.dep.clone()), self.asset.as_ref().map(Asset::dependency)].into_iter().flatten().collect()
    }

    pub(super) fn witness(&self, policy: &Policy) -> Option<ckb_types::packed::Bytes> {
        self.asset.as_ref()?.spore_witness(&policy.lock, &self.recipient)
    }

    pub(super) fn input(&mut self, output: &CellOutput, data: &[u8]) -> Result<()> {
        let Some(ty) = output.type_().to_opt() else {
            ensure!(data.is_empty(), "An untyped space input carries unexpected data");
            return Ok(());
        };
        let asset = self.asset.as_ref().filter(|asset| *asset.ty() == ty).context("An input contains an unrelated asset")?;
        match asset {
            Asset::Token(_, _) => {
                self.token_inputs = self.token_inputs.checked_add(xudt::token_units(data)?).context("xUDT amount overflow")?;
            }
            Asset::Spore(_, _) => {
                let original: u64 = output.capacity().unpack();
                ensure!(
                    self.spore_inputs == 0 && data == self.data.as_ref() && self.paid >= original,
                    "The Spore input, content or carried capacity differs from the payout"
                );
                self.spore_inputs = 1;
            }
        }
        Ok(())
    }

    pub(super) fn review(self, tx: &TransactionView, policy: &Policy) -> Result<(u64, u64, Value)> {
        let mut changes = tx.outputs_with_data_iter().skip(1);
        let mut typed_capacity = 0;
        let info = match self.asset {
            Some(Asset::Token(token, ty)) => {
                let paid = xudt::token_units(&self.data)?;
                let remainder = self.token_inputs.checked_sub(paid).context("The payout exceeds the xUDT inputs")?;
                if remainder > 0 {
                    let (out, data) = changes.next().context("The proposal is missing its xUDT change")?;
                    ensure!(
                        out.lock() == policy.lock
                            && out.type_().to_opt().as_ref() == Some(&ty)
                            && xudt::token_units(&data)? == remainder,
                        "xUDT change must return to the space in full"
                    );
                    typed_capacity = out.capacity().unpack();
                }
                json!({"kind": "token", "id": hex(&token.id()), "symbol": token.symbol, "decimals": token.decimals,
                    "amount": paid.to_string(), "change": remainder.to_string(), "change_capacity": typed_capacity.to_string()})
            }
            Some(Asset::Spore(route, ty)) => {
                ensure!(self.spore_inputs == 1, "The proposal lacks the original Spore input");
                let mut info = serde_json::to_value(spore::Identity::read(route, &ty, &self.data)?)?;
                info["kind"] = json!("spore");
                info
            }
            None => Value::Null,
        };
        let change = if let Some((out, data)) = changes.next() {
            ensure!(
                out.lock() == policy.lock && out.type_().is_none() && data.is_empty() && changes.next().is_none(),
                "Plain change must return to the space"
            );
            out.capacity().unpack()
        } else {
            0
        };
        Ok((self.paid, total([change, typed_capacity])?, info))
    }
}
