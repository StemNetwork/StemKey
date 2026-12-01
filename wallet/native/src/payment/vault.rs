use stem_bridge_wire::{ESCROW, NATIVE_VAULT_SIZE, PAYOUT_UNITS_OFFSET, Withdrawal, XUDT_VAULT_SIZE, amount as token_amount};
use stem_ledger::{
    block::Header,
    patricia::{Namespace, Patricia, Proof},
};

use super::*;

#[derive(Deserialize)]
struct CodeCell {
    point: JsonPoint,
    code: JsonBytes,
}

impl CodeCell {
    fn dependency(self, hash: &[u8], configured: Option<&JsonPoint>) -> Result<CellDep> {
        ensure!(
            !OutPoint::from(self.point.clone()).is_null()
                && configured.is_none_or(|point| point == &self.point)
                && blake2b_256(self.code.as_bytes()) == hash,
            "Live code Cell differs from the Vault configuration"
        );
        Ok(CellDep::new_builder().out_point(self.point).dep_type(DepType::Code).build())
    }
}

struct Vault<'a> {
    output: CellOutput,
    data: &'a [u8],
    token: Option<&'a xudt::Token>,
    gate: Option<stem_bridge_wire::Asset>,
}

impl<'a> Vault<'a> {
    fn read(profile: &'a Profile, cell: &'a CkbCell, asset: Option<&str>) -> Result<Self> {
        let bridge = profile.bridge.as_ref().context("No bridge configured")?;
        let token = asset.map(|id| profile.token(id)).transpose()?;
        let kind: Script = token.map_or(&bridge.vault_type, |token| &token.vault_type).clone().into();
        let output: CellOutput = cell.output.clone().into();
        let lock = output.lock();
        let args = lock.args().raw_data();
        ensure!(
            output.type_().to_opt().as_ref() == Some(&kind)
                && lock.code_hash() == kind.code_hash()
                && lock.hash_type() == kind.hash_type()
                && args.len() == 52
                && args.starts_with(kind.calc_script_hash().as_slice())
                && args[32..] != [0; 20],
            "Live Vault Cell differs from the configured lane"
        );
        let data = cell.output_data.as_bytes();
        let gate = if let Some(token) = token {
            let gate = stem_bridge_wire::vault_asset(data).context("Missing Vault xUDT configuration")?;
            ensure!(gate.type_hash == token.id(), "Vault belongs to another xUDT");
            Some(gate)
        } else {
            ensure!(data.len() == NATIVE_VAULT_SIZE && data[0] == 1, "Malformed native Vault state");
            None
        };
        Ok(Self { output, data, token, gate })
    }

    fn escrow_lock(&self) -> Option<Script> {
        self.gate.as_ref().map(|gate| {
            let vault = self.output.type_().to_opt().expect("validated vault Type");
            let args = [vault.calc_script_hash().as_slice(), &[ESCROW]].concat();
            account::script(&gate.gate_code.pack(), ScriptHashType::Data1, &args)
        })
    }
}

pub(crate) fn payout_route(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let bridge = profile.bridge.as_ref().context("No bridge configured")?;
    let cell = CkbCell::deserialize(&body["vault"])?;
    let vault = Vault::read(&profile, &cell, body["asset_id"].as_str())?;
    Ok(json!({
        "vault_code": hex(vault.output.lock().code_hash().as_slice()), "vault_dep": bridge.payout_vault_dep,
        "escrow": vault.gate.as_ref().map(|gate| json!({
            "gate_code": hex(&gate.gate_code), "gate_dep": vault.token.and_then(|token| token.payout_gate_dep.as_ref()),
            "lock": vault.escrow_lock().map(JsonScript::from),
        })),
    }))
}

#[derive(Deserialize)]
struct Payout {
    #[serde(flatten)]
    funds: Funds,
    fee: String,
    asset_id: Option<String>,
    withdrawal_ticket: JsonBytes,
    checkpoint: Value,
    vault: CkbCell,
    vault_code: CodeCell,
    gate_code: Option<CodeCell>,
    #[serde(default)]
    escrow: Vec<CkbCell>,
    withdrawal_witness: Option<JsonBytes>,
    ccc_transaction: Option<JsonBytes>,
}

fn payout_witness(profile: &Profile, body: &Value, payout: &Payout, ticket: &Withdrawal<'_>, header: &Header) -> Result<Vec<u8>> {
    let expected = payout.withdrawal_ticket.as_bytes();
    let witness = if let Some(witness) = &payout.withdrawal_witness {
        witness.as_bytes().to_vec()
    } else {
        let input = [ticket.lane.as_slice(), &ticket.nonce.to_le_bytes()].concat();
        let reply = crate::proofs::checkpoint_query(body, "/stem/bridge-withdrawal", header.context.height, &input)?;
        let record = JsonBytes::deserialize(&reply["value"]["record"]).context("Withdrawal is absent from the checkpoint proof")?;
        let path = JsonBytes::deserialize(&reply["value"]["proof"])?;
        ensure!(record.as_bytes() == expected, "Queued withdrawal differs from the certified receipt");
        [&u32::try_from(expected.len())?.to_le_bytes()[..], expected, path.as_bytes()].concat()
    };
    let (length, bytes) = witness.split_first_chunk::<4>().context("Malformed Vault payout witness")?;
    let (record, path) = bytes.split_at_checked(u32::from_le_bytes(*length) as usize).context("Malformed Vault payout witness")?;
    ensure!(record == expected, "Payout witness belongs to a different withdrawal");
    let tree = Patricia::new(profile.stem.network.clone(), Namespace::System);
    ensure!(
        tree.verify(
            &header.state.system_root.unpack(),
            &tree.record_key(&stem_bridge_wire::pending_key(&ticket.lane, ticket.nonce)),
            Some(&tree.value_hash(record)),
            &Proof::decode(path)?
        ),
        "This withdrawal proof does not match the live CKB checkpoint. Connect to an archive replica or import a matching witness."
    );
    Ok(witness)
}

pub(crate) fn payout(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    let payout = Payout::deserialize(&body)?;
    let profile = &payout.funds.profile;
    profile.validate()?;
    let bridge = profile.bridge.as_ref().context("No bridge configured")?;
    let sender = payout.funds.sender()?;
    if let Some(key) = key {
        ensure!(account::arguments(key) == sender, "Wallet owner changed");
    }
    let owner = account::ckb_lock(sender);
    let fee = amount(&payout.fee)?;
    ensure!(fee > 0, "Enter a positive CKB payout fee");
    let lane = profile.lane_id(payout.asset_id.as_deref())?;
    let network = profile.stem.network.unpack();
    let ticket =
        Withdrawal::decode(&network, payout.withdrawal_ticket.as_bytes()).context("Malformed certified withdrawal ticket")?;
    ensure!(ticket.lane == lane, "Withdrawal belongs to a different payout lane");
    let vault = Vault::read(profile, &payout.vault, payout.asset_id.as_deref())?;
    let nonce = u64::from_le_bytes(vault.data[2..10].try_into()?);
    ensure!(nonce == ticket.nonce, "CKB Vault is at nonce {nonce}. This withdrawal requires nonce {}.", ticket.nonce);
    let checkpoint = crate::proofs::verified_checkpoint(&payout.checkpoint, profile)?;
    let checkpoint_point = JsonPoint::deserialize(&payout.checkpoint["point"])?;
    let header = Header::decode(&checkpoint.header)?;
    let witness = payout_witness(profile, &body, &payout, &ticket, &header)?;
    let recipient = Script::from_slice(ticket.recipient)?;
    ensure!((ticket.units != 0) == vault.token.is_some(), "Withdrawal asset differs from the CKB Vault");
    let original: Option<Script> = vault.token.map(|token| token.l1_type.clone().into());
    let paid = CellOutput::new_builder().lock(recipient.clone()).type_(original.clone().pack()).capacity(ticket.capacity).build();
    let paid_data = original.as_ref().map_or_else(Bytes::new, |_| Bytes::copy_from_slice(&ticket.units.to_le_bytes()));
    ensure!(
        ticket.capacity >= paid.occupied_capacity(Capacity::bytes(paid_data.len())?)?.as_u64(),
        "CKB beneficiary Cell is below occupied capacity"
    );
    let after = u64::from(vault.output.capacity()).checked_sub(ticket.capacity).context("CKB Vault has insufficient capacity")?;
    ensure!(
        after >= vault.output.occupied_capacity(Capacity::bytes(vault.data.len())?)?.as_u64(),
        "CKB Vault would fall below occupied capacity"
    );
    let mut data = vault.data.to_vec();
    data[1] = 1;
    data[2..10].copy_from_slice(&nonce.checked_add(1).context("Vault nonce exhausted")?.to_le_bytes());
    data[74..82].copy_from_slice(&ticket.capacity.to_le_bytes());
    data[82..114].copy_from_slice(recipient.calc_script_hash().as_slice());
    data[114..146].copy_from_slice(&ticket.id);
    let mut points = vec![payout.vault.out_point.clone()];
    let mut deps = vec![CellDep::new_builder().out_point(profile.ckb.secp_dep.clone()).dep_type(DepType::DepGroup).build()];
    deps.push(payout.vault_code.dependency(vault.output.lock().code_hash().as_slice(), bridge.payout_vault_dep.as_ref())?);
    deps.push(CellDep::new_builder().out_point(checkpoint_point).dep_type(DepType::Code).build());
    if let (Some(token), Some(gate)) = (vault.token, vault.gate.as_ref()) {
        data[PAYOUT_UNITS_OFFSET..].copy_from_slice(&ticket.units.to_le_bytes());
        let gate_code = payout.gate_code.context("Missing xUDT gate dependency")?;
        deps.push(gate_code.dependency(&gate.gate_code, token.payout_gate_dep.as_ref())?);
        let token_dep: CellDep = token.l1_dep.clone().into();
        if !deps.contains(&token_dep) {
            deps.push(token_dep);
        }
    } else {
        ensure!(payout.escrow.is_empty() && payout.gate_code.is_none(), "Native CKB payout has no token escrow");
    }
    let mut builder = TransactionBuilder::default()
        .cell_deps(deps)
        .output(paid)
        .output_data(paid_data.pack())
        .output(vault.output.clone().as_builder().capacity(after).build())
        .output_data(Bytes::from(data).pack());
    if let Some(lock) = vault.escrow_lock() {
        ensure!(payout.escrow.len() <= MAX_WALLET_CELLS, "Too many xUDT escrow Cells");
        let mut remaining = ticket.units;
        let mut candidates = vec![];
        for cell in &payout.escrow {
            let output: CellOutput = cell.output.clone().into();
            ensure!(output.lock() == lock && output.type_().to_opt() == original, "xUDT escrow Cell belongs to another lane");
            let units = token_amount(cell.output_data.as_bytes()).context("Invalid xUDT escrow amount")?;
            if units != 0 {
                candidates.push((cell, output, units));
            }
        }
        candidates.sort_unstable_by_key(|(_, _, units)| std::cmp::Reverse(*units));
        for (cell, output, units) in candidates {
            if remaining == 0 {
                break;
            }
            let paid = units.min(remaining);
            remaining -= paid;
            points.push(cell.out_point.clone());
            builder = builder.output(output).output_data(Bytes::copy_from_slice(&(units - paid).to_le_bytes()).pack());
        }
        ensure!(remaining == 0, "CKB escrow has insufficient original xUDT");
    }
    let first_wallet = points.len();
    let (coins, change) = select(payout.funds.ckb()?, |coin| coin.1, fee, ckb_min(owner.clone(), 0)?)?;
    points.extend(coins.into_iter().map(|coin| JsonPoint::from(coin.0)));
    let distinct: HashSet<_> = points.iter().map(|point| OutPoint::from(point.clone())).collect();
    ensure!(
        points.len() <= MAX_INPUTS && distinct.len() == points.len() && distinct.iter().all(|p| !p.is_null()),
        "Invalid Vault payout inputs"
    );
    if change != 0 {
        builder = builder.output(CellOutput::new_builder().lock(owner).capacity(change).build()).output_data(Bytes::new().pack());
    }
    let args = WitnessArgs::new_builder().input_type(Some(Bytes::copy_from_slice(&witness)).pack()).build();
    let tx = builder
        .inputs(points.iter().map(|point| CkbInput::new_builder().previous_output(point.clone()).build()))
        .witness(args.as_bytes().pack())
        .build();
    let (id, change, points, transaction, template) =
        ckb_reviewed_plan(tx, fee, change, points, first_wallet, key, payout.ccc_transaction.as_ref())?;
    Ok(json!({
        "id": id, "amount": ticket.capacity.to_string(), "fee": fee.to_string(), "change": change.to_string(), "inputs": points,
        "transaction": transaction, "ckb_template": template, "withdrawal_witness": hex(&witness), "height": checkpoint.height(),
        "recipient": account::ckb_address(&profile.ckb.hrp, &recipient)?,
    }))
}

pub(crate) fn verify_release(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let bridge = profile.bridge.as_ref().context("No bridge configured")?;
    let asset = body["asset_id"].as_str();
    let token = asset.map(|id| profile.token(id)).transpose()?;
    let lane = profile.lane_id(asset)?;
    let ticket = JsonBytes::deserialize(&body["withdrawal_ticket"])?;
    let ticket =
        Withdrawal::decode(&profile.stem.network.unpack(), ticket.as_bytes()).context("Malformed certified withdrawal ticket")?;
    ensure!(ticket.lane == lane, "Withdrawal ticket belongs to a different lane");
    let next_nonce = ticket.nonce.checked_add(1).context("Withdrawal nonce exhausted")?;
    let vault: Script = token.map_or(&bridge.vault_type, |token| &token.vault_type).clone().into();
    let view: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let tx = view.into_view();
    let point: OutPoint = JsonPoint::deserialize(&body["point"])?.into();
    ensure!(point.tx_hash() == tx.hash(), "CKB vault payout transaction hash differs");
    let index = usize::try_from(u32::from(point.index()))?;
    let selected = tx.output(index).context("CKB Vault output index is missing")?;
    let data = tx.outputs_data().get(index).context("CKB Vault data is missing")?.raw_data();
    let no_match = json!({"candidate": false, "verified": false});
    let (version, length) = if token.is_some() { (2, XUDT_VAULT_SIZE) } else { (1, NATIVE_VAULT_SIZE) };
    if selected.type_().to_opt().as_ref() != Some(&vault)
        || data.len() != length
        || data[..2] != [version, 1]
        || data[114..146] != ticket.id
    {
        return Ok(no_match);
    }
    let recipient = Script::from_slice(ticket.recipient)?;
    let paid = tx.output(0).context("CKB Vault beneficiary is missing")?;
    let paid_data = tx.outputs_data().get(0).context("CKB Vault beneficiary data is missing")?.raw_data();
    let original: Option<Script> = token.map(|token| token.l1_type.clone().into());
    let units_match = if let Some(token) = token {
        ticket.units != 0
            && token_amount(&data[PAYOUT_UNITS_OFFSET..]) == Some(ticket.units)
            && token_amount(&paid_data) == Some(ticket.units)
            && stem_bridge_wire::vault_asset(&data).is_some_and(|configured| configured.type_hash == token.id())
    } else {
        ticket.units == 0 && paid_data.is_empty()
    };
    ensure!(
        index != 0
            && data[2..10] == next_nonce.to_le_bytes()
            && data[74..82] == ticket.capacity.to_le_bytes()
            && &data[82..114] == recipient.calc_script_hash().as_slice()
            && paid.lock() == recipient
            && u64::from(paid.capacity()) == ticket.capacity
            && paid.type_().to_opt() == original
            && units_match,
        "CKB payout differs from the certified withdrawal"
    );
    let has_proof = !body["inclusion"].is_null();
    if has_proof {
        crate::proofs::ckb_inclusion(body, &tx)?;
    }
    Ok(json!({"candidate": true, "verified": has_proof}))
}
