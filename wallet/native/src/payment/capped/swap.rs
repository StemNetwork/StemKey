//! Atomic exchanges between two capped-token types using the deployed Stem Intent Lock.

use secp256k1::{Message, Secp256k1, ecdsa::{RecoverableSignature, RecoveryId}};
use stem_ledger::{
    ScriptGroupKind, derive_script_groups, intent::{Authorization, LOCK_ARGS_BYTES, SPONSOR_BYTES, Terms},
    intent_message_commitment,
};

use super::*;

const FORMAT: &str = "stem-capped-swap-v1";

#[derive(Deserialize, serde::Serialize)]
#[serde(deny_unknown_fields)]
struct Offer {
    format: String,
    genesis: JsonBytes,
    out_point: JsonPoint,
    wanted_seed: JsonPoint,
    wanted_units: String,
    proof_data: JsonBytes,
    seal: JsonBytes,
}

fn intent_lock(profile: &Profile) -> Result<&AssetProgram> {
    profile.intent_lock.as_ref().context("This network has no token swap deployment")
}

fn load_cell(body: &Value, field: &str, point: &OutPoint) -> Result<Cell> {
    let (actual, record) = record::decode_cell(&unhex(body[field].as_str().context("Swap Cell is unavailable")?)?)?;
    ensure!(&actual == point, "Node returned a different swap Cell");
    Ok(record.cell)
}

fn maker_owner(intent: &AssetProgram, cell: &Cell) -> Result<[u8; 20]> {
    let lock = cell.lock();
    let args = lock.args().raw_data();
    ensure!(lock.code_hash() == intent.code_hash && lock.hash_type() == ScriptHashType::Data.into()
        && args.len() == LOCK_ARGS_BYTES, "Offer must use this network's Intent Lock");
    Ok(args[..20].try_into()?)
}

fn holding(program: &AssetProgram, cell: &Cell) -> Result<(Script, Seed, u128)> {
    let mut types = cell.type_scripts();
    ensure!(types.len() == 1, "Swap Cell must have one capped-token Type");
    let ty = types.next().context("Swap Cell has no token Type")?;
    let args = ty.args().raw_data();
    let (role, seed) = wire::identity(&args).context("Invalid swap token Type")?;
    ensure!(role == HOLDING && ty == program.script(HOLDING, seed), "Unexpected swap token Type");
    let units = stem_bridge_wire::amount(&cell.data()).filter(|units| *units > 0).context("Swap token amount must be positive")?;
    Ok((ty, *seed, units))
}

fn supply_for(funds: &Funds, program: &AssetProgram, owner: &Script, seed: &Seed) -> Result<Value> {
    let assets = positions(funds, program, owner)?;
    let (_, cell) = assets.get(seed).context("Swap token metadata is unavailable")?.controller()?;
    let bytes = cell.data();
    let supply = Supply::decode(&bytes).context("Malformed swap token controller")?;
    Ok(supply_json(program, seed, &supply))
}

pub(crate) fn offer_lock_hash(body: Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let point: OutPoint = serde_json::from_value::<JsonPoint>(body["out_point"].clone())?.into();
    let offered = load_cell(&body, "offered_cell", &point)?;
    maker_owner(intent_lock(&profile)?, &offered)?;
    Ok(json!(hex(offered.lock().calc_script_hash().as_slice())))
}

fn dependency_cells(draft: &Draft, body: &Value, program: &AssetProgram, intent: &AssetProgram) -> Result<Vec<Live>> {
    let stem = &draft.funds.profile.stem;
    [
        (stem.lock_dep.clone().into(), &stem.lock_code, draft.stem_code.as_deref()),
        (program.dep.clone().into(), &program.code_hash, body["capped_code"].as_str()),
        (intent.dep.clone().into(), &intent.code_hash, body["intent_code"].as_str()),
    ].into_iter().map(|(point, digest, raw)| {
        let code = code_cell(raw, &point, digest)?;
        Ok((point, code))
    }).collect()
}

fn dependency_points(deps: &[Live]) -> Vec<CellDep> {
    deps.iter().map(|(point, _)| CellDep::new_builder().out_point(point.clone()).dep_type(DepType::Code).build()).collect()
}

fn authorization(
    profile: &Profile, tx: &Transaction, deps: &[Live], out_point: &OutPoint, cell: &Cell, terms: &Terms,
) -> Result<[u8; 32]> {
    let dependencies = tx.intent_dependency_commitment(&profile.stem.network, |point| {
        deps.iter().find(|(candidate, _)| candidate == point).map(|(_, cell)| cell.clone()).context("Missing swap code dependency")
    }, |_| anyhow::bail!("Unexpected swap Header Dep"))?;
    Ok(terms.signing_digest(&Authorization {
        network: profile.stem.network.unpack(),
        lock: cell.lock().calc_script_hash().unpack(),
        out_point: out_point.as_slice().try_into()?,
        input_cell: cell.content_hash().unpack(),
        dependencies: dependencies.unpack(),
        actions: intent_message_commitment(&[])?.unpack(),
    }))
}

pub(crate) fn quote(body: Value, key: &WalletKey) -> Result<Value> {
    let draft: Draft = serde_json::from_value(body.clone())?;
    let profile = &draft.funds.profile;
    profile.validate()?;
    let intent = intent_lock(profile)?;
    let program = profile.capped_token.as_ref().context("Capped tokens are unavailable")?;
    let out_point: JsonPoint = serde_json::from_value(body["out_point"].clone())?;
    let offered_point = OutPoint::from(out_point.clone());
    let offered = load_cell(&body, "offered_cell", &offered_point)?;
    let maker = maker_owner(intent, &offered)?;
    ensure!(account::arguments(key) == maker && draft.funds.sender()? == maker, "This wallet does not own the swap offer");
    let maker_lock = account::stem_lock(&profile.stem.lock_code, maker);
    let (_, offered_seed, _) = holding(program, &offered)?;
    let wanted_seed: JsonPoint = serde_json::from_value(body["wanted_seed"].clone())?;
    let wanted_point = OutPoint::from(wanted_seed.clone());
    let wanted = wanted_point.as_slice().try_into()?;
    ensure!(&offered_seed != wanted, "Choose two different tokens");
    let units = fixed_amount(body["wanted_units"].as_str().context("Enter the requested amount")?, 0)?;
    ensure!(units > 0, "Requested token amount must be positive");
    let delivery = holding_cell(&maker_lock, program.script(HOLDING, wanted), offered.capacity(), units)?;
    let deps = dependency_cells(&draft, &body, program, intent)?;
    let tx = Transaction::new(dependency_points(&deps), vec![], vec![CellInput::new(offered_point.clone(), None)], vec![delivery.clone()], vec![])?;
    let height = body["height"].as_u64().context("Missing swap offer height")?;
    let valid_before = body["valid_before"].as_u64().context("Missing swap expiry")?;
    let max_fee = amount(body["max_fee"].as_str().context("Missing swap fee limit")?)?;
    ensure!(max_fee != 0 && valid_before > height.saturating_add(1), "Swap expiry or fee limit is invalid");
    let terms = Terms { valid_before, max_fee, delivery: delivery.content_hash().unpack(), sponsorship: None };
    let digest = authorization(profile, &tx, &deps, &offered_point, &offered, &terms)?;
    let mut proof = [0; SPONSOR_BYTES];
    let used = terms.encode(&mut proof);
    Ok(serde_json::to_value(Offer {
        format: FORMAT.into(),
        genesis: JsonBytes::from_vec(profile.stem.genesis.as_slice().to_vec()),
        out_point, wanted_seed, wanted_units: units.to_string(),
        proof_data: JsonBytes::from_vec(proof[..used].to_vec()),
        seal: JsonBytes::from_vec(account::sign(key, digest).to_vec()),
    })?)
}

pub(crate) fn plan(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    match body["swap_operation"].as_str() {
        Some("lock") => lock_tokens(body, key),
        Some("fill") => fill(body, key),
        Some("cancel") => cancel(body, key),
        _ => anyhow::bail!("Unknown token swap action"),
    }
}

fn lock_tokens(mut body: Value, key: Option<&WalletKey>) -> Result<Value> {
    let funds: Funds = serde_json::from_value(body.clone())?;
    funds.profile.validate()?;
    let intent = intent_lock(&funds.profile)?;
    let program = funds.profile.capped_token.as_ref().context("Capped tokens are unavailable")?;
    let owner = funds.sender()?;
    let owner_lock = account::stem_lock(&funds.profile.stem.lock_code, owner);
    let wanted_seed: JsonPoint = serde_json::from_value(body["wanted_seed"].clone())?;
    let wanted_point = OutPoint::from(wanted_seed.clone());
    let wanted = supply_for(&funds, program, &owner_lock, wanted_point.as_slice().try_into()?)?;
    ensure!(body["capped_id"] != wanted["id"], "Choose two different tokens");
    let decimals = u8::try_from(wanted["decimals"].as_u64().context("Invalid swap token decimals")?)?;
    let units = fixed_amount(body["wanted_amount"].as_str().context("Enter the requested amount")?, decimals)?;
    ensure!(units > 0, "Requested token amount must be positive");
    let salt = unhex(body["offer_salt"].as_str().context("Missing swap offer identifier")?)?;
    ensure!(salt.len() == 32, "Invalid swap offer identifier");
    let mut args = Vec::from(owner);
    args.extend(salt);
    body["operation"] = json!("send");
    let mut quote = plan_to(body, key, Some(account::script(&intent.code_hash, ScriptHashType::Data, &args)))?;
    // The capped transfer places the new holding at output zero.
    quote["swap"] = json!({"operation":"lock", "out_point": {"tx_hash":quote["id"],"index":"0x0"}, "wanted_seed":wanted_seed,
        "pay":{"id":quote["token"]["id"],"symbol":quote["token"]["symbol"],"decimals":quote["token"]["decimals"],"units":quote["token"]["amount"]},
        "receive":{"id":wanted["id"],"symbol":wanted["symbol"],"decimals":decimals,"units":units.to_string()}
    });
    Ok(quote)
}

fn fill(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    let draft: Draft = serde_json::from_value(body.clone())?;
    let profile = &draft.funds.profile;
    profile.validate()?;
    let program = profile.capped_token.as_ref().context("Capped tokens are unavailable")?;
    let intent = intent_lock(profile)?;
    let offer: Offer = serde_json::from_value(body["offer"].clone()).context("Invalid token swap offer")?;
    ensure!(offer.format == FORMAT && offer.genesis.as_bytes() == profile.stem.genesis.as_slice(),
        "Swap offer belongs to another network or uses an unsupported format");
    let position = OutPoint::from(offer.out_point);
    let (offered, maker, bought_type, bought_seed, bought_units) = {
        let cell = load_cell(&body, "offered_cell", &position)?;
        let maker = maker_owner(intent, &cell)?;
        let (ty, seed, units) = holding(program, &cell)?;
        (cell, maker, ty, seed, units)
    };
    let taker = draft.funds.sender()?;
    ensure!(maker != taker, "Use another account to accept this swap offer");
    ensure!(key.is_none_or(|key| account::arguments(key) == taker), "Wallet owner changed");
    let maker_lock = account::stem_lock(&profile.stem.lock_code, maker);
    let taker_lock = account::stem_lock(&profile.stem.lock_code, taker);
    let wanted = OutPoint::from(offer.wanted_seed);
    let wanted_seed: Seed = wanted.as_slice().try_into()?;
    ensure!(bought_seed != wanted_seed, "Swap must exchange two different tokens");
    let wanted_type = program.script(HOLDING, &wanted_seed);
    let wanted_units = fixed_amount(&offer.wanted_units, 0)?;
    ensure!(wanted_units > 0, "Requested token amount must be positive");
    let height = body["height"].as_u64().context("Missing swap height")?;
    let fee = amount(&draft.fee)?;
    let terms = Terms::decode(offer.proof_data.as_bytes()).context("Invalid signed swap terms")?;
    ensure!(terms.sponsorship.is_none() && (1..=terms.max_fee).contains(&fee), "Fee exceeds the signed swap limit");
    ensure!(height.saturating_add(1) < terms.valid_before, "Swap offer has expired");

    let mut positions = positions(&draft.funds, program, &taker_lock)?;
    let wanted_position = positions.remove(&wanted_seed).context("No holdings for the requested token")?;
    let bought_supply = supply_for(&draft.funds, program, &taker_lock, &bought_seed)?;
    let wanted_supply = supply_for(&draft.funds, program, &taker_lock, &wanted_seed)?;
    let (mut required, token_change) = select_token(wanted_position.holdings, wanted_units)?;
    let payout = holding_cell(&maker_lock, wanted_type.clone(), offered.capacity(), wanted_units)?;
    ensure!(payout.content_hash().as_slice() == terms.delivery, "Payment differs from the maker's signed terms");
    required.insert(0, Coin { item: (position.clone(), offered.clone()), capacity: offered.capacity(), units: 0 });
    let policy = draft.policy();
    let token_bond = policy.bond(holding_cell(&taker_lock, bought_type.clone(), 0, bought_units)?.as_slice().len())?;
    let plain_bond = policy.bond(plain_stem(0, taker_lock.clone())?.as_slice().len())?;
    let mut outputs = vec![payout, holding_cell(&taker_lock, bought_type, token_bond, bought_units)?];
    if token_change != 0 {
        outputs.push(holding_cell(&taker_lock, wanted_type, token_bond, token_change)?);
    }
    let plain = draft.funds.stem()?.into_iter().map(|item| Coin { capacity: item.1.capacity(), units: 0, item }).collect();
    let Funding { inputs, plain_change, .. } = fund(required, plain, total(outputs.iter().map(Cell::capacity).chain([fee]))?, 0, plain_bond)?;
    ensure!(inputs.first().is_some_and(|(input, _)| *input == position), "Swap input and payment positions differ");
    if plain_change != 0 {
        outputs.push(plain_stem(plain_change, taker_lock.clone())?);
    }

    let deps = dependency_cells(&draft, &body, program, intent)?;
    let groups = derive_script_groups(inputs.iter().map(|(_, cell)| cell), outputs.iter())?;
    let intent_index = u16::try_from(groups.iter().position(|group| group.kind == ScriptGroupKind::Lock
        && group.script == offered.lock() && group.inputs == [0]).context("Swap input Lock is invalid")?)?;
    let taker_index = u16::try_from(groups.iter().position(|group| group.kind == ScriptGroupKind::Lock
        && group.script == taker_lock).context("Wallet Lock is missing from the swap")?)?;
    let points: Vec<JsonPoint> = inputs.iter().map(|(point, _)| point.clone().into()).collect();
    let transaction = Transaction::new(
        dependency_points(&deps), vec![], inputs.iter().map(|(point, _)| CellInput::new(point.clone(), None)).collect(), outputs, vec![],
    )?;
    let digest = authorization(profile, &transaction, &deps, &position, &offered, &terms)?;
    verify_maker(maker, digest, offer.seal.as_bytes())?;
    let id = hex(transaction.id(&profile.stem.network).as_slice());
    let signed = if let Some(key) = key {
        let context: BTreeMap<_, _> = inputs.into_iter().chain(deps).collect();
        let intent_proof = GroupWitness {
            group_index: intent_index,
            proof_data: offer.proof_data.into_bytes(),
            seal: offer.seal.into_bytes(),
        };
        let with_intent = transaction.with_witnesses(vec![intent_proof.clone()])?;
        let digest = with_intent.signing_digest(&profile.stem.network, taker_index, &taker_lock,
            |point| context.get(point).cloned().context("Swap signing context is missing an input"),
            |_| anyhow::bail!("Unexpected swap Header Dep"))?;
        let mut witnesses = vec![
            intent_proof,
            GroupWitness { group_index: taker_index, proof_data: Bytes::new(), seal: Bytes::copy_from_slice(&account::sign(key, digest.unpack())) },
        ];
        witnesses.sort_unstable_by_key(|witness| witness.group_index);
        json!(hex(transaction.with_witnesses(witnesses)?.as_slice()))
    } else { Value::Null };
    Ok(json!({
        "id": id, "transaction": signed, "inputs": points, "amount": token_bond.to_string(),
        "fee": fee.to_string(), "change": plain_change.to_string(),
        "swap": {"operation":"fill", "expires":terms.valid_before,
            "pay": {"id":wanted_supply["id"],"symbol":wanted_supply["symbol"],"decimals":wanted_supply["decimals"],"units":wanted_units.to_string()},
            "receive": {"id":bought_supply["id"],"symbol":bought_supply["symbol"],"decimals":bought_supply["decimals"],"units":bought_units.to_string()}
        }
    }))
}

fn verify_maker(maker: [u8; 20], digest: [u8; 32], seal: &[u8]) -> Result<()> {
    ensure!(seal.len() == 65, "Invalid swap offer signature");
    let signature = RecoverableSignature::from_compact(&seal[..64], RecoveryId::try_from(i32::from(seal[64]))?)?;
    let standard = signature.to_standard();
    let mut normalized = standard;
    normalized.normalize_s();
    ensure!(normalized == standard, "Invalid swap offer signature");
    let pubkey = Secp256k1::new().recover_ecdsa(&Message::from_digest(digest), &signature)?;
    ensure!(blake2b_256(pubkey.serialize())[..20] == maker, "The swap offer does not have the owner's signature");
    Ok(())
}

fn cancel(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    let draft: Draft = serde_json::from_value(body.clone())?;
    let profile = &draft.funds.profile;
    profile.validate()?;
    let program = profile.capped_token.as_ref().context("Capped tokens are unavailable")?;
    let intent = intent_lock(profile)?;
    let point: OutPoint = serde_json::from_value::<JsonPoint>(body["out_point"].clone())?.into();
    let offered = load_cell(&body, "offered_cell", &point)?;
    let maker = maker_owner(intent, &offered)?;
    ensure!(maker == draft.funds.sender()? && key.is_none_or(|key| account::arguments(key) == maker),
        "This wallet does not own the swap offer");
    let (ty, seed, units) = holding(program, &offered)?;
    let fee = amount(&draft.fee)?;
    ensure!(fee != 0, "Network fee must be positive");
    let capacity = offered.capacity().checked_sub(fee).context("Swap Cell cannot cover the cancellation fee")?;
    let maker_lock = account::stem_lock(&profile.stem.lock_code, maker);
    let output = holding_cell(&maker_lock, ty, capacity, units)?;
    ensure!(capacity >= draft.policy().bond(output.as_slice().len())?, "Cancellation fee exceeds the swap Cell's spendable Capacity");
    let maker_supply = supply_for(&draft.funds, program, &maker_lock, &seed)?;
    let deps = dependency_cells(&draft, &body, program, intent)?.into_iter().skip(1).collect();
    let sender = offered.lock();
    let (id, _, inputs, transaction, _) = draft.stem_plan(&sender, vec![(point, offered)], vec![output], deps, None, None, 0, key)?;
    Ok(json!({ "id": id, "transaction": transaction, "inputs": inputs, "amount": capacity.to_string(),
        "fee": fee.to_string(), "change": "0", "swap":{"operation":"cancel",
            "receive":{"id":maker_supply["id"],"symbol":maker_supply["symbol"],"decimals":maker_supply["decimals"],"units":units.to_string()}
        }
    }))
}
