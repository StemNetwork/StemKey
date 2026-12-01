//! Review and sign the same original STEM capped-token transaction.

use super::{
    xudt::{Coin, Funding, fund, select_token},
    *,
};

#[path = "../../../../contracts/src/capped_token_wire.rs"]
pub(super) mod wire;
use wire::{CONTROLLER, HOLDING, MAX_STATE_SIZE, Metadata, SEED_SIZE, Supply};

type Seed = [u8; SEED_SIZE];
type Live = (OutPoint, Cell);

pub(crate) mod swap;

impl AssetProgram {
    fn script(&self, role: u8, seed: &Seed) -> Script {
        account::script(&self.code_hash, ScriptHashType::Data, &wire::arguments(role, seed))
    }

    fn id(&self, seed: &Seed) -> String {
        hex(self.script(HOLDING, seed).calc_script_hash().as_slice())
    }
}

#[derive(Default)]
struct Position {
    controller: Option<Live>,
    holdings: Vec<Coin<Live>>,
}

impl Position {
    fn controller(&self) -> Result<&Live> {
        self.controller.as_ref().context("Supply controller is unavailable")
    }

    fn balance(&self) -> Result<u128> {
        self.holdings.iter().try_fold(0u128, |sum, cell| sum.checked_add(cell.units).context("Token balance overflow"))
    }
}

fn positions(funds: &Funds, program: &AssetProgram, owner: &Script) -> Result<BTreeMap<Seed, Position>> {
    let mut assets = BTreeMap::<_, Position>::new();
    let mut seen = HashSet::new();
    ensure!(funds.stem_cells.len() <= MAX_WALLET_CELLS, "Too many STEM cells");
    for raw in &funds.stem_cells {
        let (point, record) = record::decode_cell(&unhex(raw)?)?;
        ensure!(seen.insert(point.clone()), "Duplicate STEM Cell");
        let cell = record.cell;
        let script = {
            let mut types = cell.type_scripts();
            if types.len() != 1 {
                continue;
            }
            types.next().expect("one token Type")
        };
        if script.code_hash() != program.code_hash || script.hash_type() != ScriptHashType::Data.into() {
            continue;
        }
        let args = script.args().raw_data();
        let Some((role, seed)) = wire::identity(&args) else {
            continue;
        };
        if role == CONTROLLER {
            let entry = assets.entry(*seed).or_default();
            ensure!(entry.controller.replace((point, cell)).is_none(), "Multiple supply controllers for the same asset");
        } else if cell.lock() == *owner {
            let units = stem_bridge_wire::amount(&cell.data()).filter(|units| *units > 0).context("Malformed token Cell")?;
            assets.entry(*seed).or_default().holdings.push(Coin { capacity: cell.capacity(), units, item: (point, cell) });
        }
    }
    Ok(assets)
}

fn supply_json(program: &AssetProgram, seed: &Seed, supply: &Supply<'_>) -> Value {
    json!({"id": program.id(seed), "issuance_seed": issuance_seed(seed),
        "controller_type_hash": hex(program.script(CONTROLLER, seed).calc_script_hash().as_slice()),
        "name": supply.metadata.name, "symbol": supply.metadata.symbol, "uri": supply.metadata.uri,
        "decimals": supply.metadata.decimals, "cap": supply.metadata.cap.to_string(), "issued": supply.issued.to_string(),
        "burned": supply.burned.to_string(), "circulating": (supply.issued - supply.burned).to_string()})
}

pub(crate) fn catalog(body: Value) -> Result<Value> {
    let funds: Funds = serde_json::from_value(body)?;
    funds.profile.validate()?;
    let program = funds.profile.capped_token.as_ref().context("No capped-token deployment is configured")?;
    let owner = account::stem_lock(&funds.profile.stem.lock_code, funds.sender()?);
    let mut rows = Vec::new();
    for (seed, position) in positions(&funds, program, &owner)? {
        let (_, controller) = position.controller()?;
        let data = controller.data();
        let supply = Supply::decode(&data).context("Malformed token controller")?;
        let balance = position.balance()?;
        let controlled = controller.lock() == owner;
        if balance != 0 || controlled {
            let mut row = supply_json(program, &seed, &supply);
            row["balance"] = json!(balance.to_string());
            row["controlled"] = json!(controlled);
            rows.push(row);
        }
    }
    Ok(json!(rows))
}

#[derive(Clone, Copy, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
enum Operation {
    Create,
    Mint,
    Burn,
    Send,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Definition {
    name: String,
    symbol: String,
    uri: String,
    decimals: u8,
    cap: String,
}

fn state_cell(owner: &Script, ty: Script, capacity: u64, supply: &Supply<'_>) -> Result<Cell> {
    let mut bytes = [0; MAX_STATE_SIZE];
    let length = supply.encode(&mut bytes).context("Check the token name, symbol, decimals and cumulative cap")?;
    Cell::new(capacity, owner.clone(), vec![ty], Bytes::copy_from_slice(&bytes[..length]))
}

fn holding_cell(owner: &Script, ty: Script, capacity: u64, units: u128) -> Result<Cell> {
    Cell::new(capacity, owner.clone(), vec![ty], Bytes::copy_from_slice(&units.to_le_bytes()))
}

pub(crate) fn plan(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    plan_to(body, key, None)
}

fn plan_to(body: Value, key: Option<&WalletKey>, output_lock: Option<Script>) -> Result<Value> {
    let operation: Operation = serde_json::from_value(body["operation"].clone()).context("Unknown token action")?;
    let draft: Draft = serde_json::from_value(body.clone())?;
    let profile = &draft.funds.profile;
    profile.validate()?;
    let program = profile.capped_token.as_ref().context("No capped-token deployment is configured")?;
    let owner_args = draft.funds.sender()?;
    ensure!(key.is_none_or(|key| account::arguments(key) == owner_args), "Wallet owner changed");
    let owner = account::stem_lock(&profile.stem.lock_code, owner_args);
    let recipient = match output_lock {
        Some(lock) if operation == Operation::Send => lock,
        Some(_) => anyhow::bail!("Only a token transfer can use an Intent Lock"),
        None if operation == Operation::Send => stem_spaces::recipient(profile, draft.recipient.trim())?.0,
        None => owner.clone(),
    };
    let fee = amount(&draft.fee)?;
    ensure!(fee != 0, "Network fee must be positive");
    let units_text = body["units"].as_str().context("Enter the token amount")?;
    let plain = draft.funds.stem()?.into_iter().map(|item| Coin { capacity: item.1.capacity(), units: 0, item }).collect();
    let policy = draft.policy();
    let plain_min = policy.bond(plain_stem(0, owner.clone())?.as_slice().len())?;
    let holding_bond = policy.bond(holding_cell(&owner, program.script(HOLDING, &[0; SEED_SIZE]), 0, 1)?.as_slice().len())?;

    let mut outputs = Vec::new();
    let (seed, funding, asset_change, units, capacity, supply) = if operation == Operation::Create {
        let definition: Definition = serde_json::from_value(body["definition"].clone()).context("Enter the token definition")?;
        let units = fixed_amount(units_text, definition.decimals)?;
        let cap = fixed_amount(&definition.cap, definition.decimals)?;
        ensure!(units > 0 && units <= cap, "Initial issuance must be positive and within the cumulative cap");
        let state = Supply {
            metadata: Metadata {
                name: &definition.name,
                symbol: &definition.symbol,
                uri: &definition.uri,
                decimals: definition.decimals,
                cap,
            },
            issued: units,
            burned: 0,
        };
        let bond = policy.bond(state_cell(&owner, program.script(CONTROLLER, &[0; SEED_SIZE]), 0, &state)?.as_slice().len())?;
        let capacity = total([bond, holding_bond])?;
        let funding = fund(vec![], plain, total([capacity, fee])?, 0, plain_min)?;
        let seed: Seed = funding.inputs.first().context("Select an issuance seed Cell")?.0.as_slice().try_into()?;
        outputs.push(state_cell(&owner, program.script(CONTROLLER, &seed), bond, &state)?);
        outputs.push(holding_cell(&owner, program.script(HOLDING, &seed), holding_bond, units)?);
        let supply = supply_json(program, &seed, &state);
        (seed, funding, 0, units, capacity, supply)
    } else {
        let id = body["capped_id"].as_str().context("Select a capped token")?;
        let (seed, position) = positions(&draft.funds, program, &owner)?
            .into_iter()
            .find(|(seed, _)| program.id(seed) == id)
            .context("This token has no available Cells")?;
        let controller = position.controller()?.clone();
        let state_data = controller.1.data();
        let current = Supply::decode(&state_data).context("Malformed token controller")?;
        let units = fixed_amount(units_text, current.metadata.decimals)?;
        ensure!(units > 0, "Token amount must be positive");
        let (mut inputs, asset_change) =
            if operation == Operation::Mint { (vec![], 0) } else { select_token(position.holdings, units)? };
        let mut remaining = current;
        if operation != Operation::Send {
            ensure!(controller.1.lock() == owner, "This account does not control issuance");
            remaining = if operation == Operation::Mint {
                current.after(0, units).context("Mint exceeds the cumulative cap")?
            } else {
                current.after(total_units(&inputs)?, asset_change).context("Burn exceeds the circulating supply")?
            };
            let cap = controller.1.capacity();
            inputs.push(Coin { item: controller, capacity: cap, units: 0 });
            outputs.push(state_cell(&owner, program.script(CONTROLLER, &seed), cap, &remaining)?);
        }
        let ty = program.script(HOLDING, &seed);
        let capacity = if operation == Operation::Burn {
            0
        } else {
            policy.bond(holding_cell(&recipient, ty.clone(), 0, units)?.as_slice().len())?
        };
        if capacity != 0 {
            outputs.push(holding_cell(&recipient, ty, capacity, units)?);
        }
        if asset_change != 0 {
            outputs.push(holding_cell(&owner, program.script(HOLDING, &seed), holding_bond, asset_change)?);
        }
        let funding = fund(inputs, plain, total(outputs.iter().map(Cell::capacity).chain([fee]))?, 0, plain_min)?;
        (seed, funding, asset_change, units, capacity, supply_json(program, &seed, &remaining))
    };
    let Funding { inputs, plain_change, .. } = funding;
    if plain_change != 0 {
        outputs.push(plain_stem(plain_change, owner.clone())?);
    }
    let dep = OutPoint::from(program.dep.clone());
    let code = code_cell(body["capped_code"].as_str(), &dep, &program.code_hash)?;
    let change = total([plain_change, if asset_change == 0 { 0 } else { holding_bond }])?;
    let (id, _, inputs, transaction, _) = draft.stem_plan(&owner, inputs, outputs, vec![(dep, code)], None, None, change, key)?;
    Ok(json!({"id": id, "inputs": inputs, "transaction": transaction,
        "amount": capacity.to_string(), "fee": fee.to_string(), "change": change.to_string(), "supply": supply,
        "token": {"id": program.id(&seed), "symbol": supply["symbol"], "decimals": supply["decimals"],
            "amount": units.to_string(), "change": asset_change.to_string()}}))
}

fn total_units(inputs: &[Coin<Live>]) -> Result<u128> {
    inputs.iter().try_fold(0u128, |sum, input| sum.checked_add(input.units).context("Token amount overflow"))
}
