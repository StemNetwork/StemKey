use std::collections::BTreeSet;

use super::*;
use crate::payment::{
    capped::wire as capped,
    collectible::wire as collectible,
    xudt::{Coin, fund, select_token, token_units},
};

pub(super) type Row = (String, OutPoint, Cell);

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub(in crate::payment) enum Kind {
    Capped,
    Collectible,
    Token,
    Spore,
}

impl Kind {
    pub(in crate::payment) fn fungible(self) -> bool {
        matches!(self, Self::Capped | Self::Token)
    }

    pub(in crate::payment) fn program(self, profile: &Profile) -> Result<&AssetProgram> {
        match self {
            Self::Capped => profile.capped_token.as_ref(),
            Self::Collectible => profile.collectible.as_ref(),
            Self::Token | Self::Spore => None,
        }
        .context("This network has no deployment for the selected asset")
    }

    fn mapped<'a>(self, profile: &'a Profile, id: &str) -> Result<Option<Mapped<'a>>> {
        match self {
            Self::Token => Ok(Some(Mapped::Token(profile.token(id)?))),
            Self::Spore => {
                let route = spore::route(profile, id)?;
                let scripts = route.scripts(profile)?;
                Ok(Some(Mapped::Spore { route, native: scripts.native, original: scripts.original }))
            }
            Self::Capped | Self::Collectible => Ok(None),
        }
    }

    fn reference_type(self, ty: &Script) -> Option<Script> {
        let args = ty.args().raw_data();
        let reference = match self {
            Self::Capped => {
                let (role, seed) = capped::identity(&args)?;
                (role == capped::HOLDING).then(|| capped::arguments(capped::CONTROLLER, seed).to_vec())?
            }
            Self::Collectible => {
                let (role, editor, seed) = collectible::identity(&args)?;
                (role == collectible::TITLE).then(|| collectible::arguments(collectible::CONTENT, editor, seed).to_vec())?
            }
            Self::Token | Self::Spore => return None,
        };
        Some(ty.clone().as_builder().args(reference.pack()).build())
    }

    pub(in crate::payment) fn units(self, cell: &Cell) -> Result<u128> {
        match self {
            Self::Capped => {
                let units = token_units(&cell.data())?;
                ensure!(units > 0, "Malformed capped-token holding");
                Ok(units)
            }
            Self::Token => token_units(&cell.data()),
            Self::Collectible => {
                ensure!(cell.data().is_empty(), "Malformed collectible title");
                Ok(1)
            }
            Self::Spore => Ok(1),
        }
    }

    fn metadata(self, cell: &Cell, reference_type: &Script) -> Result<Value> {
        ensure!(only_type(cell).as_ref() == Some(reference_type), "Asset metadata has a different Type");
        let data = cell.data();
        match self {
            Self::Capped => {
                let supply = capped::Supply::decode(&data).context("Malformed capped-token controller")?;
                Ok(
                    json!({ "kind": self, "label": supply.metadata.symbol, "symbol": supply.metadata.symbol, "name": supply.metadata.name,
                    "decimals": supply.metadata.decimals }),
                )
            }
            Self::Collectible => {
                let args = reference_type.args().raw_data();
                let (_, editor, _) = collectible::identity(&args).context("Invalid collectible content Type")?;
                ensure!(cell.lock().calc_script_hash().as_slice() == editor, "Collectible content editor changed");
                let content = collectible::State::decode(&data).context("Malformed collectible content")?;
                ensure!(!content.retired, "This collectible has been retired");
                Ok(json!({ "kind": self, "label": content.metadata.name }))
            }
            Self::Token | Self::Spore => anyhow::bail!("Mapped assets do not use a metadata Cell"),
        }
    }

    fn cell(self, lock: Script, ty: Script, capacity: u64, units: u128, source: &Cell) -> Result<Cell> {
        let raw = match self {
            Self::Capped | Self::Token => Bytes::copy_from_slice(&units.to_le_bytes()),
            Self::Collectible | Self::Spore => source.data(),
        };
        Cell::new(capacity, lock, vec![ty], raw)
    }
}

enum Mapped<'a> {
    Token(&'a xudt::Token),
    Spore { route: &'a spore::Route, native: Script, original: Script },
}

impl Mapped<'_> {
    fn ty(&self) -> Script {
        match self {
            Self::Token(token) => token.wrapped(),
            Self::Spore { native, .. } => native.clone(),
        }
    }

    fn dependency(&self) -> (OutPoint, &Byte32) {
        match self {
            Self::Token(token) => (token.wrapped_dep.clone().into(), &token.wrapped_code),
            Self::Spore { route, .. } => (route.endpoint_dep.clone().into(), &route.endpoint_code),
        }
    }

    fn metadata(&self, cell: &Cell) -> Result<Value> {
        let mut metadata = match self {
            Self::Token(token) => json!({ "kind": Kind::Token, "id": hex(&token.id()), "label": token.symbol,
                "symbol": token.symbol, "decimals": token.decimals }),
            Self::Spore { route, original, .. } => {
                let mut view = serde_json::to_value(spore::Identity::read(route, original, &cell.data())?)?;
                view["kind"] = json!(Kind::Spore);
                view["id"] = json!(hex(route.object_id.as_slice()));
                view
            }
        };
        metadata["native_type_hash"] = json!(hex(self.ty().calc_script_hash().as_slice()));
        Ok(metadata)
    }
}

fn only_type(cell: &Cell) -> Option<Script> {
    let mut types = cell.type_scripts();
    (types.len() == 1).then(|| types.next()).flatten()
}

fn belongs(ty: &Script, program: &AssetProgram) -> bool {
    ty.code_hash() == program.code_hash && ty.hash_type() == ScriptHashType::Data.into()
}

pub(in crate::payment) fn native_holding(profile: &Profile, cell: &Cell) -> Option<(Kind, Script)> {
    let ty = only_type(cell)?;
    [Kind::Capped, Kind::Collectible].into_iter().find(|kind| {
        kind.program(profile).is_ok_and(|program| belongs(&ty, program)) && kind.reference_type(&ty).is_some()
    }).map(|kind| (kind, ty))
}

pub(super) fn plain(cell: &Cell) -> bool {
    cell.type_scripts().len() == 0 && cell.data().is_empty()
}

fn row(raw: &str) -> Result<Row> {
    let (point, entry) = record::decode_cell(&unhex(raw)?)?;
    Ok((raw.to_owned(), point, entry.cell))
}

struct Position {
    ty: Script,
    reference: Option<Row>,
    holdings: Vec<Coin<Row>>,
}

fn mapped_position(mapped: &Mapped<'_>, kind: Kind, lock: &Script, snapshot: &[String]) -> Result<Option<Position>> {
    ensure!(snapshot.len() <= MAX_WALLET_CELLS, "Too many STEM asset Cells");
    let ty = mapped.ty();
    let mut holdings = Vec::new();
    let mut seen = HashSet::new();
    for raw in snapshot {
        let item = row(raw)?;
        let cell = &item.2;
        if cell.lock() == *lock && only_type(cell).as_ref() == Some(&ty) {
            ensure!(seen.insert(item.1.clone()), "Duplicate mapped asset Cell");
            holdings.push(Coin { capacity: cell.capacity(), units: kind.units(cell)?, item });
        }
    }
    ensure!(kind.fungible() || holdings.len() <= 1, "Multiple live Cells for the same mapped Spore");
    Ok((!holdings.is_empty()).then_some(Position { ty, reference: None, holdings }))
}

fn positions(
    profile: &Profile,
    kind: Kind,
    lock: &Script,
    snapshot: &[String],
    ids: Option<&BTreeSet<&str>>,
) -> Result<BTreeMap<String, Position>> {
    ensure!(snapshot.len() <= MAX_WALLET_CELLS, "Too many STEM asset Cells");
    let program = kind.program(profile)?;
    let mut holdings = BTreeMap::<Script, Vec<Coin<Row>>>::new();
    let mut references = BTreeMap::new();
    let mut seen = HashSet::new();
    for raw in snapshot {
        let item = row(raw)?;
        let (_, point, cell) = &item;
        ensure!(seen.insert(point.clone()), "Duplicate STEM asset Cell");
        let Some(ty) = only_type(cell).filter(|ty| belongs(ty, program)) else { continue };
        if kind.reference_type(&ty).is_some() {
            if cell.lock() == *lock {
                holdings.entry(ty).or_default().push(Coin { capacity: cell.capacity(), units: kind.units(cell)?, item });
            }
        } else {
            ensure!(references.insert(ty, item).is_none(), "Duplicate live asset metadata");
        }
    }
    holdings
        .into_iter()
        .map(|(ty, coins)| (hex(ty.calc_script_hash().as_slice()), ty, coins))
        .filter(|(id, _, _)| ids.is_none_or(|ids| ids.contains(id.as_str())))
        .map(|(id, ty, coins)| {
            if matches!(kind, Kind::Collectible) {
                ensure!(coins.len() == 1, "Multiple live titles for the same collectible");
            }
            let reference = references
                .remove(&kind.reference_type(&ty).context("Invalid asset holding Type")?)
                .context("The selected asset's metadata is unavailable")?;
            Ok((id, Position { ty, reference: Some(reference), holdings: coins }))
        })
        .collect()
}

pub(in crate::payment) struct PaymentPosition {
    pub kind: Kind,
    pub ty: Script,
    pub point: OutPoint,
    pub reference: Cell,
    pub holdings: Vec<Coin<OutPoint>>,
    pub summary: Value,
}

pub(in crate::payment) fn payment_positions(
    profile: &Profile,
    kind: Kind,
    lock: &Script,
    snapshot: &[String],
    ids: &BTreeSet<&str>,
) -> Result<BTreeMap<String, PaymentPosition>> {
    let positions = positions(profile, kind, lock, snapshot, Some(ids))?;
    positions
        .into_iter()
        .map(|(id, pos)| {
            let (_, point, reference) = pos.reference.context("The selected asset's metadata is unavailable")?;
            let reference_type = kind.reference_type(&pos.ty).context("Invalid asset holding Type")?;
            let mut summary = kind.metadata(&reference, &reference_type)?;
            summary["id"] = json!(id);
            let holdings =
                pos.holdings.into_iter().map(|coin| Coin { item: coin.item.1, capacity: coin.capacity, units: coin.units }).collect();
            Ok((id, PaymentPosition { kind, ty: pos.ty, point, reference, holdings, summary }))
        })
        .collect()
}

pub(in crate::payment) fn balances(profile: &Profile, lock: &Script, body: &Value) -> Result<Vec<Value>> {
    let mut assets = Vec::new();
    for (key, kind) in [("capped_cells", Kind::Capped), ("collectible_cells", Kind::Collectible)] {
        if body[key].is_null() {
            continue;
        }
        for (id, pos) in positions(profile, kind, lock, &Vec::<String>::deserialize(&body[key])?, None)? {
            let mut view = metadata(kind, None, &pos.ty, &pos.holdings[0].item.2, pos.reference.as_ref())?;
            view["id"] = json!(id);
            view["amount"] = json!(balance(&pos.holdings)?.to_string());
            assets.push(view);
        }
    }
    for (key, kind) in [("token_cells", Kind::Token), ("spore_cells", Kind::Spore)] {
        if body[key].is_null() {
            continue;
        }
        let snapshots = BTreeMap::<String, Vec<String>>::deserialize(&body[key])?;
        ensure!(snapshots.len() <= 16, "Too many bridge asset snapshots");
        for (id, snapshot) in snapshots {
            let mapped = kind.mapped(profile, &id)?.context("Missing bridge route")?;
            if let Some(pos) = mapped_position(&mapped, kind, lock, &snapshot)? {
                let mut view = mapped.metadata(&pos.holdings[0].item.2)?;
                view["amount"] = json!(balance(&pos.holdings)?.to_string());
                assets.push(view);
            }
        }
    }
    Ok(assets)
}

pub(in crate::payment) fn payment_catalog(profile: &Profile, lock: &Script, body: &Value) -> Result<Value> {
    let reserved = Vec::<String>::deserialize(&body["reserved"])?
        .into_iter()
        .map(|raw| OutPoint::from_slice(&unhex(&raw)?).context("Invalid reserved asset outpoint"))
        .collect::<Result<HashSet<_>>>()?;
    let mut assets = Vec::new();
    for (key, kind) in [("capped_cells", Kind::Capped), ("collectible_cells", Kind::Collectible)] {
        if body[key].is_null() {
            continue;
        }
        let snapshot = Vec::<String>::deserialize(&body[key])?;
        for (id, mut position) in positions(profile, kind, lock, &snapshot, None)? {
            let reference = position.reference.as_ref().context("Missing asset metadata Cell")?;
            if reserved.contains(&reference.1) {
                continue;
            }
            position.holdings.retain(|coin| !reserved.contains(&coin.item.1));
            let Some(source) = position.holdings.first() else { continue };
            let mut view = metadata(kind, None, &position.ty, &source.item.2, Some(reference))?;
            view["id"] = json!(id);
            view["amount"] = json!(balance(&position.holdings)?.to_string());
            assets.push(view);
        }
    }
    Ok(json!(assets))
}

fn balance(holdings: &[Coin<Row>]) -> Result<u128> {
    holdings.iter().try_fold(0u128, |sum, item| sum.checked_add(item.units).context("Token balance overflow"))
}

fn metadata(kind: Kind, mapped: Option<&Mapped<'_>>, ty: &Script, source: &Cell, reference: Option<&Row>) -> Result<Value> {
    if let Some(mapped) = mapped {
        ensure!(reference.is_none() && mapped.ty() == *ty, "Unexpected Type or metadata for mapped asset");
        return mapped.metadata(source);
    }
    let reference_type = kind.reference_type(ty).context("Only transferable asset holdings can be spent")?;
    let (_, _, cell) = reference.context("Missing asset metadata Cell")?;
    kind.metadata(cell, &reference_type)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Request {
    kind: Kind,
    id: String,
    #[serde(default)]
    amount: String,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Asset {
    kind: Kind,
    id: String,
    units: String,
    code: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    reference: Option<String>,
}

pub(super) struct Payment {
    pub outputs: Vec<Cell>,
    pub change: u64,
    pub dependencies: Vec<(OutPoint, Cell)>,
    pub display_commitment: Option<[u8; 32]>,
    pub summary: Value,
}

fn minimum(kind: Kind, ty: &Script, recipient: &Script, source: &Cell, capacity: CapacityPolicy) -> Result<u64> {
    capacity.bond(kind.cell(recipient.clone(), ty.clone(), 0, 1, source)?.as_slice().len())
}

impl Request {
    pub(super) fn select(
        self,
        profile: &Profile,
        body: &Value,
        policy: &Policy,
        recipient: &Script,
        plain: Vec<Row>,
        capacities: CapacityPolicy,
        fee: u64,
    ) -> Result<(Asset, u64, Vec<Row>)> {
        let snapshot = Vec::<String>::deserialize(&body["asset_cells"])?;
        let mapped = self.kind.mapped(profile, &self.id)?;
        let position = if let Some(mapped) = &mapped {
            mapped_position(mapped, self.kind, &policy.lock, &snapshot)?
        } else {
            positions(profile, self.kind, &policy.lock, &snapshot, None)?.remove(&self.id)
        }
        .context("This asset is not held by the vault")?;
        let source = &position.holdings[0].item.2;
        let metadata = metadata(self.kind, mapped.as_ref(), &position.ty, source, position.reference.as_ref())?;
        let to_bond = minimum(self.kind, &position.ty, recipient, source, capacities)?;
        let (inputs, units, change_bond, to_bond) = if self.kind.fungible() {
            let units = fixed_amount(&self.amount, u8::deserialize(&metadata["decimals"])?)?;
            ensure!(units != 0, "Token amount must be positive");
            let minimum_change = minimum(self.kind, &position.ty, &policy.lock, source, capacities)?;
            let (inputs, change) = select_token(position.holdings, units).context("The vault does not have enough of this token")?;
            (inputs, units, if change == 0 { 0 } else { minimum_change }, to_bond)
        } else {
            ensure!(self.amount.is_empty(), "A proposal transfers one collectible");
            let to_bond = to_bond.max(source.capacity());
            (position.holdings, 1, 0, to_bond)
        };
        let to = amount(body["amount"].as_str().context("Enter the carried capacity")?)?;
        let to = if to == 0 { to_bond } else { to };
        ensure!(to >= to_bond, "Carried capacity is below the required minimum");
        let plain_min = capacities.bond(plain_stem(0, policy.lock.clone())?.as_slice().len())?;
        let plain = plain.into_iter().map(|item| Coin { capacity: item.2.capacity(), units: 0, item }).collect();
        let funding = fund(inputs, plain, total([to, fee])?, change_bond, plain_min)?;
        Ok((
            Asset {
                kind: self.kind,
                id: self.id,
                units: units.to_string(),
                code: String::deserialize(&body["asset_code"])?,
                reference: position.reference.map(|row| row.0),
            },
            to,
            funding.inputs,
        ))
    }
}

impl Asset {
    pub(super) fn payment(
        &mut self,
        profile: &Profile,
        policy: &Policy,
        recipient: Script,
        rows: &[Row],
        capacities: CapacityPolicy,
        value: u64,
        fee: u64,
    ) -> Result<Payment> {
        let mut typed = rows.iter().filter(|(_, _, cell)| !plain(cell));
        let source = &typed.next().context("Missing asset holding")?.2;
        let ty = only_type(source).context("Unexpected asset Type in vault input")?;
        let mapped = self.kind.mapped(profile, &self.id)?;
        let (program_point, program_hash) = if let Some(mapped) = &mapped {
            mapped.dependency()
        } else {
            let program = self.kind.program(profile)?;
            ensure!(
                belongs(&ty, program) && hex(ty.calc_script_hash().as_slice()) == self.id,
                "Asset Type differs from the selected identity"
            );
            (program.dep.clone().into(), &program.code_hash)
        };
        let program_code = code_cell(Some(&self.code), &program_point, program_hash)?;
        // A resolved dependency binds native asset metadata. Bridge terms come from the reviewed profile.
        let reference = self.reference.as_deref().map(row).transpose()?;
        let mut summary = metadata(self.kind, mapped.as_ref(), &ty, source, reference.as_ref())?;
        let display_commitment = if mapped.is_some() {
            ensure!(summary["id"].as_str() == Some(&self.id), "Bridge asset identity is not canonical");
            Some(blake2b_256(serde_json::to_vec(&("STEM vault mapped asset", &summary))?))
        } else {
            None
        };
        let units: u128 = self.units.parse()?;
        ensure!(units != 0, "Asset amount must be positive");
        self.units = units.to_string();
        let funded = total(rows.iter().map(|(_, _, cell)| cell.capacity()))?;
        let mut held_units = self.kind.units(source)?;
        for (_, _, cell) in typed {
            ensure!(self.kind.fungible() && only_type(cell).as_ref() == Some(&ty), "Mixed or duplicate asset holdings");
            held_units = held_units.checked_add(self.kind.units(cell)?).context("Token balance overflow")?;
        }
        let unit_change = held_units.checked_sub(units).context("Vault inputs do not cover the reviewed asset amount")?;
        if !self.kind.fungible() {
            ensure!(units == 1 && value >= source.capacity(), "Collectible transfer must preserve its carried capacity");
        }
        let mut remaining = funded.checked_sub(total([value, fee])?).context("Vault inputs do not cover the capacity and fee")?;
        let mut outputs = vec![self.kind.cell(recipient, ty.clone(), value, units, source)?];
        let mut change_capacity = 0;
        if unit_change != 0 {
            change_capacity = minimum(self.kind, &ty, &policy.lock, source, capacities)?;
            remaining = remaining.checked_sub(change_capacity).context("Vault inputs do not cover the token change bond")?;
            let plain_min = capacities.bond(plain_stem(0, policy.lock.clone())?.as_slice().len())?;
            if remaining < plain_min {
                change_capacity = total([change_capacity, remaining])?;
                remaining = 0;
            }
            outputs.push(self.kind.cell(policy.lock.clone(), ty, change_capacity, unit_change, source)?);
        }
        if remaining != 0 {
            outputs.push(plain_stem(remaining, policy.lock.clone())?);
        }
        summary["id"] = json!(self.id);
        summary["amount"] = json!(self.units);
        summary["change"] = json!(unit_change.to_string());
        summary["change_capacity"] = json!(change_capacity.to_string());
        let mut dependencies = vec![(program_point, program_code)];
        if let Some((_, point, cell)) = reference {
            dependencies.push((point, cell));
        }
        Ok(Payment { outputs, change: total([remaining, change_capacity])?, dependencies, display_commitment, summary })
    }
}

pub(super) struct Migration {
    pub outputs: Vec<Cell>,
    pub dependencies: Vec<Row>,
    pub assets: Vec<Value>,
    pub carried: u64,
}

pub(super) fn migrate(profile: &Profile, rows: &[Row], destination: &Script, material: &[String]) -> Result<Migration> {
    ensure!(material.len() <= MAX_WALLET_CELLS, "Too many treasury dependencies");
    let mut candidates = BTreeMap::new();
    for raw in material {
        let item = row(raw)?;
        ensure!(candidates.insert(item.1.clone(), item).is_none(), "Duplicate treasury dependency");
    }
    let mut mapped = BTreeMap::new();
    if let Some(bridge) = &profile.bridge {
        for token in &bridge.tokens {
            ensure!(mapped.insert(token.wrapped(), (Kind::Token, Mapped::Token(token))).is_none(), "Duplicate mapped Type");
        }
        for route in &bridge.spores {
            let scripts = route.scripts(profile)?;
            ensure!(
                mapped
                    .insert(
                        scripts.native.clone(),
                        (Kind::Spore, Mapped::Spore { route, native: scripts.native, original: scripts.original })
                    )
                    .is_none(),
                "Duplicate mapped Type"
            );
        }
    }
    let mut migration = Migration { outputs: vec![], dependencies: vec![], assets: vec![], carried: 0 };
    let mut groups = BTreeMap::<Script, (Kind, Value, u128)>::new();
    let mut used = BTreeSet::new();
    for (_, _, cell) in rows.iter().filter(|(_, _, cell)| !plain(cell)) {
        let ty = only_type(cell).context("This vault holds a Cell whose Type cannot be moved by this wallet")?;
        if !groups.contains_key(&ty) {
            let (kind, mapped, dependency, hash, reference) = if let Some((kind, mapped)) = mapped.get(&ty) {
                let (dep, hash) = mapped.dependency();
                (*kind, Some(mapped), dep, hash, None)
            } else {
                let (kind, program, reference_ty) = [Kind::Capped, Kind::Collectible]
                    .into_iter()
                    .find_map(|kind| {
                        let program = kind.program(profile).ok()?;
                        if !belongs(&ty, program) {
                            return None;
                        }
                        Some((kind, program, kind.reference_type(&ty)?))
                    })
                    .context("This vault holds an asset without a supported treasury transfer")?;
                let mut matches = candidates.values().filter(|row| only_type(&row.2).as_ref() == Some(&reference_ty));
                let reference = matches.next().context("A treasury asset's metadata is unavailable")?;
                ensure!(matches.next().is_none(), "Multiple metadata Cells match a treasury asset");
                used.insert(reference.1.clone());
                (kind, None, program.dep.clone().into(), &program.code_hash, Some(reference))
            };
            let code = candidates.get(&dependency).context("A treasury asset program is unavailable")?;
            ensure!(blake2b_256(code.2.data()) == hash.as_slice(), "A treasury asset program differs from the profile");
            used.insert(dependency);
            let mut details = metadata(kind, mapped, &ty, cell, reference)?;
            if mapped.is_none() {
                details["id"] = json!(hex(ty.calc_script_hash().as_slice()));
            }
            groups.insert(ty.clone(), (kind, details, 0));
        }
        let (kind, _, units) = groups.get_mut(&ty).unwrap();
        ensure!(kind.fungible() || *units == 0, "Duplicate collectible in the treasury");
        *units = units.checked_add(kind.units(cell)?).context("Treasury token balance overflow")?;
        migration.carried = total([migration.carried, cell.capacity()])?;
        migration.outputs.push(Cell::new(cell.capacity(), destination.clone(), vec![ty], cell.data())?);
    }
    migration.dependencies = used.into_iter().map(|point| candidates.remove(&point).unwrap()).collect();
    migration.assets = groups
        .into_values()
        .map(|(_, mut details, units)| {
            details["amount"] = json!(units.to_string());
            details
        })
        .collect();
    Ok(migration)
}

#[cfg(test)]
mod tests {
    use crate::tests::{PHRASE, live, point, profile};

    use super::*;

    #[test]
    fn mapped_token_approval_binds_the_configured_units_and_identity() -> Result<()> {
        let (mut config, _, original) = crate::tests::xudt_fixture()?;
        let lock_code = b"vault program";
        let lock_dep = point(82);
        config["shared_vault"] =
            json!({ "code_hash": hex(&blake2b_256(lock_code)), "dep": JsonPoint::from(lock_dep.clone()), "max_threshold": 1 });
        let local = Profile::read(&config)?;
        let key = account::key(PHRASE, 0)?;
        let member = account::stem_address(&local.stem.network, account::arguments(&key))?;
        let definition = json!({ "format": DEFINITION, "genesis": config["stem"]["genesis"], "network": config["stem"]["network"],
            "program": config["shared_vault"]["code_hash"], "namespace": hex(&[22; 32]), "name": "Wrapped treasury",
            "members": [&member], "threshold": 1, "unlock_at": 0 });
        let lock = Policy::read(&local, Definition::deserialize(&definition)?)?.lock;
        let id = hex(original.calc_script_hash().as_slice());
        let token = local.token(&id)?;
        let wrapped = token.wrapped();
        let holding = Cell::new(15_000_000_000, lock.clone(), vec![wrapped.clone()], Bytes::copy_from_slice(&2000u128.to_le_bytes()))?;
        let code =
            |dep, data| -> Result<_> { Ok(live(dep, &Cell::new(1_000_000_000, lock.clone(), vec![], Bytes::copy_from_slice(data))?)) };
        let draft =
            compose(json!({ "profile": config, "definition": definition, "cells": [], "asset_cells": [live(&point(83), &holding)],
            "code": code(&lock_dep, lock_code)?, "asset_code": code(&token.wrapped_dep.clone().into(), b"wrapped program")?,
            "title": "Payment", "amount": "0", "approval_deadline": 1850000000, "recipient": member, "fee": "0.01",
            "bond_per_byte": 1000000, "state_overhead": 80, "asset": { "kind": "token", "id": id, "amount": "5.25" } }))?;
        assert_eq!(draft["summary"]["asset"]["amount"], "525");
        assert_eq!(draft["summary"]["asset"]["change"], "1475");
        assert_eq!(draft["summary"]["asset"]["native_type_hash"], hex(wrapped.calc_script_hash().as_slice()));
        assert!(draft["packet"]["asset"].get("reference").is_none());
        let signed = approve(&json!({ "profile": config, "packet": draft["packet"] }), &key)?;
        let tx = finalize(&json!({ "profile": config, "packet": signed["packet"] }))?;
        let tx = Transaction::from_slice(&unhex(tx["transaction"].as_str().unwrap())?)?;
        assert_eq!(tx.cell_deps().len(), 2);
        assert_eq!(token_units(&tx.outputs().nth(1).unwrap().data())?, 1475);
        config["bridge"]["tokens"][0]["decimals"] = json!(3);
        assert!(inspect(&json!({ "profile": config, "packet": signed["packet"] })).is_err());
        Ok(())
    }

    #[test]
    fn token_vault_approval_commits_metadata_amount_and_change() -> Result<()> {
        let mut config = profile();
        let lock_elf = b"vault executable";
        let token_elf = b"token executable";
        let lock_dep = point(72);
        let token_dep = point(73);
        config["shared_vault"] =
            json!({ "code_hash": hex(&blake2b_256(lock_elf)), "dep": JsonPoint::from(lock_dep.clone()), "max_threshold": 1 });
        config["capped_token"] = json!({ "code_hash": hex(&blake2b_256(token_elf)), "dep": JsonPoint::from(token_dep.clone()) });
        let profile = Profile::read(&config)?;
        let key = account::key(PHRASE, 0)?;
        let address = account::stem_address(&profile.stem.network, account::arguments(&key))?;
        let definition = json!({ "format": DEFINITION, "genesis": config["stem"]["genesis"], "network": config["stem"]["network"],
            "program": config["shared_vault"]["code_hash"], "namespace": hex(&[22; 32]), "name": "Studio",
            "members": [&address], "threshold": 1, "unlock_at": 0 });
        let policy = Policy::read(&profile, Definition::deserialize(&definition)?)?;
        let lock = policy.lock.clone();
        let program = profile.capped_token.as_ref().unwrap();
        let ty =
            account::script(&program.code_hash, ScriptHashType::Data, &capped::arguments(capped::HOLDING, &[12; capped::SEED_SIZE]));
        let id = hex(ty.calc_script_hash().as_slice());
        let owner = account::stem_lock(&profile.stem.lock_code, account::arguments(&key));
        let holding = live(
            &point(74),
            &Cell::new(15_000_000_000, lock.clone(), vec![ty.clone()], Bytes::copy_from_slice(&10000u128.to_le_bytes()))?,
        );
        let capacity = live(&point(75), &plain_stem(25_000_000_000, lock.clone())?);
        let code = |dep, bytes: &[u8]| {
            Ok::<_, anyhow::Error>(live(dep, &Cell::new(1_000_000_000, owner.clone(), vec![], Bytes::copy_from_slice(bytes))?))
        };
        let metadata = |symbol| -> Result<String> {
            let supply = capped::Supply {
                issued: 10000,
                burned: 0,
                metadata: capped::Metadata { name: "Studio", symbol, decimals: 2, uri: "", cap: 15000 },
            };
            let mut data = [0; capped::MAX_STATE_SIZE];
            let len = supply.encode(&mut data).context("Test supply")?;
            let state_type = Kind::Capped.reference_type(&ty).unwrap();
            let cell = Cell::new(2_000_000_000, owner.clone(), vec![state_type], Bytes::copy_from_slice(&data[..len]))?;
            Ok(live(&point(76), &cell))
        };
        let request = json!({ "profile": config, "definition": definition, "cells": [&capacity], "asset_cells": [&holding, &metadata("STUDIO")?],
            "code": code(&lock_dep, lock_elf)?, "asset_code": code(&token_dep, token_elf)?, "title": "Payment", "amount": "0",
            "approval_deadline": 1850000000, "recipient": address, "fee": "0.01", "bond_per_byte": 1000000, "state_overhead": 80,
            "asset": { "kind": "capped", "id": id, "amount": "25.5" } });
        let prepared = compose(request)?;
        assert_eq!(prepared["summary"]["asset"]["amount"], "2550");
        assert_eq!(prepared["summary"]["asset"]["change"], "7450");
        let body = |packet: &Value| json!({ "profile": config, "packet": packet });
        let signed = approve(&body(&prepared["packet"]), &key)?;
        let finalized = finalize(&body(&signed["packet"]))?;
        let transaction = Transaction::from_slice(&unhex(finalized["transaction"].as_str().unwrap())?)?;
        assert_eq!(transaction.cell_deps().len(), 3);
        let outputs: Vec<_> = transaction.outputs().collect();
        assert_eq!(outputs[0].lock(), owner);
        assert_eq!(outputs[1].lock(), lock);
        assert_eq!(Kind::Capped.units(&outputs[0])?, 2550);
        assert_eq!(Kind::Capped.units(&outputs[1])?, 7450);
        assert_eq!(total(outputs.iter().map(Cell::capacity))?, 14_999_000_000);

        let mut changed = signed["packet"].clone();
        changed["asset"]["reference"] = json!(metadata("OTHER")?);
        assert!(inspect(&body(&changed)).is_err());
        changed = signed["packet"].clone();
        changed["asset"]["units"] = json!("2551");
        assert!(inspect(&body(&changed)).is_err());
        changed = signed["packet"].clone();
        changed.as_object_mut().unwrap().remove("asset");
        assert!(inspect(&body(&changed)).is_err());
        Ok(())
    }
}
