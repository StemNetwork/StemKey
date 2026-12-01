use stem_stake::{
    Hash32, Registry, StakeData,
    delegation::{DelegationTree, PrincipalChange},
    l1::{
        self, BOND_DELEGATION, ChangeContext, DelegationAction, DelegationBond, DelegationId, Policy, REDUCE_DELEGATION,
        RELATIVE_BLOCKS, StakeCell, WITHDRAW_DELEGATION, WITHDRAW_REDUCTION,
    },
    retirement::{self, RetirementTree},
};

use super::*;

const ROTATE_GUARDIANS: u8 = 7;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Deployment {
    registry_type: JsonScript,
    registry_dep: JsonPoint,
    #[serde(default)]
    pub(crate) rewards: bool,
}

impl Deployment {
    pub(crate) fn registry_id(&self) -> Hash32 {
        let registry: Script = self.registry_type.clone().into();
        registry.calc_script_hash().unpack()
    }

    pub(super) fn validate(&self, profile: &Profile) -> Result<()> {
        ensure!(!self.rewards || profile.bridge.is_some(), "Stake rewards require a native bridge lane");
        let registry: Script = self.registry_type.clone().into();
        let args = registry.args().raw_data();
        let policy = Policy::decode(registry.calc_script_hash().unpack(), &args)?;
        ensure!(
            registry.hash_type() == ScriptHashType::Data2.into()
                && registry.code_hash() != Byte32::default()
                && args[..32] != [0; 32]
                && !OutPoint::from(self.registry_dep.clone()).is_null()
                && policy.network_id == profile.stem.network.as_slice()
                && policy.ckb_genesis == profile.ckb.genesis.as_bytes(),
            "Stake Registry belongs to another deployment"
        );
        if let Some(bridge) = &profile.bridge {
            let checkpoint: Script = bridge.checkpoint_type.clone().into();
            ensure!(
                policy.checkpoint.code_hash == checkpoint.code_hash().as_slice()
                    && checkpoint.args().raw_data().starts_with(&policy.checkpoint.type_id),
                "Stake Registry and bridge use different CKB checkpoints"
            );
        }
        Ok(())
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Inputs {
    registry: CkbCell,
    position: Option<CkbCell>,
    validator_stake: Option<CkbCell>,
    identity: Option<JsonBytes>,
    epoch: Option<u64>,
    commission_bps: Option<u16>,
    signature: Option<JsonBytes>,
    registry_proof: Option<JsonBytes>,
    delegations: Option<Vec<DelegationPrincipal>>,
    origin_height: Option<u64>,
    origin_hash: Option<H256>,
    tip_height: Option<u64>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct DelegationPrincipal {
    identity: JsonBytes,
    active: String,
}

struct Scripts {
    registry: Script,
    lock: Script,
    stake: Script,
}

impl Scripts {
    fn new(deployment: &Deployment, validator: &Hash32) -> Self {
        let registry: Script = deployment.registry_type.clone().into();
        let id: Hash32 = registry.calc_script_hash().unpack();
        let lock = with_args(&registry, &[id.as_slice(), &[0]].concat());
        let stake = with_args(&registry, &[id.as_slice(), validator.as_slice()].concat());
        Self { registry, lock, stake }
    }

    fn id(&self) -> Hash32 {
        self.registry.calc_script_hash().unpack()
    }

    fn delegation_lock(&self) -> Script {
        with_args(&self.registry, &[])
    }

    fn delegation(&self, id: DelegationId) -> Script {
        with_args(&self.registry, &id.commitment())
    }
}

fn with_args(script: &Script, args: &[u8]) -> Script {
    script.clone().as_builder().args(args.pack()).build()
}

fn epoch(inputs: &Inputs) -> Result<u64> {
    inputs.epoch.context("Enter the target epoch")
}

fn key(value: &str) -> Result<Hash32> {
    let key: Hash32 =
        unhex(value.trim())?.try_into().map_err(|_| anyhow::anyhow!("Enter a 32-byte Ed25519 validator public key"))?;
    ensure!(key != [0; 32], "Validator public key is missing");
    Ok(key)
}

pub(crate) fn routes(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let deployment = profile.staking.as_ref().context("This profile has no Stake Registry")?;
    let validator = body["validator"].as_str().map(key).transpose()?;
    let scripts = Scripts::new(deployment, &validator.unwrap_or_default());
    let args = scripts.registry.args().raw_data();
    let policy = Policy::decode(scripts.id(), &args)?;
    let identity =
        body["identity"].as_str().map(|value| -> Result<_> { Ok(DelegationId::decode(&unhex(value.trim())?)?) }).transpose()?;
    if let Some(id) = identity {
        ensure!(
            id.registry == policy.registry_id && Some(id.validator) == validator,
            "Delegation identity belongs to another validator or network"
        );
    }
    Ok(json!({
        "registry_id": hex(&policy.registry_id), "registry_type": deployment.registry_type,
        "unbonding_blocks": policy.unbonding_blocks, "minimum_bond": policy.minimum_bond.to_string(),
        "delegation_lock": JsonScript::from(scripts.delegation_lock()),
        "delegation_data_length": DelegationBond::SIZE,
        "validator_lock": JsonScript::from(scripts.lock.clone()),
        "validator_data_length": 24 + StakeCell::SIZE,
        "validator_type": validator.map(|_| JsonScript::from(scripts.stake.clone())),
        "delegation_type": identity.map(|id| JsonScript::from(scripts.delegation(id))),
    }))
}

pub(crate) fn observed_ckb_owner(profile: &Profile, body: &Value) -> Result<Script> {
    if let Some(address) = body["watch_address"].as_str() {
        return account::parse_ckb(&profile.ckb.hrp, address);
    }
    let args = JsonBytes::deserialize(&body["sender_args"])?;
    Ok(account::ckb_lock(args.as_bytes().try_into()?))
}

fn position_transaction(body: &Value) -> Result<(TransactionView, CellOutput, Bytes)> {
    let position = CkbCell::deserialize(&body["position"])?;
    let point: OutPoint = position.out_point.clone().into();
    let packed: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let tx = packed.into_view();
    ensure!(point.tx_hash() == tx.hash(), "Staking Cell origin hash differs");
    let index = usize::try_from(u32::from(point.index()))?;
    let output = tx.output(index).context("Staking Cell origin output is missing")?;
    let data = tx.outputs_data().get(index).context("Staking Cell origin data is missing")?.raw_data();
    ensure!(
        output == CellOutput::from(position.output) && data.as_ref() == position.output_data.as_bytes(),
        "Indexed staking Cell differs from the committed transaction"
    );
    Ok((tx, output, data))
}

pub(crate) fn position_origin(body: &Value) -> Result<Value> {
    let (tx, _, _) = position_transaction(body)?;
    Ok(json!({"origin_height": crate::proofs::ckb_inclusion(body, &tx)?}))
}

pub(crate) fn delegation_position(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let deployment = profile.staking.as_ref().context("This profile has no Stake Registry")?;
    let scripts = Scripts::new(deployment, &[0; 32]);
    let (tx, output, data) = position_transaction(body)?;
    let Some(kind) = output.type_().to_opt() else { return Ok(Value::Null) };
    if kind.code_hash() != scripts.registry.code_hash()
        || kind.hash_type() != scripts.registry.hash_type()
        || kind.args().raw_data().len() != 32
        || output.lock() != scripts.delegation_lock()
        || !tx.outputs().into_iter().any(|out| out.type_().to_opt().as_ref() == Some(&scripts.registry))
    {
        return Ok(Value::Null);
    }
    let mut identities = tx.witnesses().into_iter().take(tx.inputs().len()).filter_map(|raw| {
        let witness = WitnessArgs::from_slice(&raw.raw_data()).ok()?;
        let frame = witness.input_type().to_opt()?.raw_data();
        let (operation, bytes) = frame.split_first()?;
        if !(BOND_DELEGATION..=l1::CONFIRM_DELEGATION).contains(operation) {
            return None;
        }
        let id = DelegationId::decode(bytes.get(..DelegationId::SIZE)?).ok()?;
        (id.registry == scripts.id() && kind == scripts.delegation(id)).then_some(id)
    });
    let id = identities.next().context("Delegation Cell is missing its Registry witness")?;
    ensure!(identities.all(|other| other == id), "Ambiguous delegation identity");
    let bond = DelegationBond::decode(&data)?;
    ensure!(u64::from(output.capacity()) == total([occupied(&output, &data)?, bond.total()?])?, "Invalid delegation principal");
    let owner = observed_ckb_owner(&profile, body)?.calc_script_hash();
    let origin = if body["inclusion"].is_null() { None } else { Some(crate::proofs::ckb_inclusion(body, &tx)?) };
    Ok(json!({
        "identity": hex(&id.encode()), "validator": hex(&id.validator), "owned": id.owner == owner.as_slice(),
        "verified": origin.is_some(), "origin_height": origin,
        "active": bond.active.to_string(), "pending": bond.pending.to_string(), "activated_at": bond.first_active_height,
        "cutoff": bond.cutoff_height,
    }))
}

pub(crate) fn reward_registry_event(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let deployment = profile.staking.as_ref().context("This profile has no Stake Registry")?;
    let scripts = Scripts::new(deployment, &[0; 32]);
    let point: OutPoint = JsonPoint::deserialize(&body["point"])?.into();
    let raw: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let tx = raw.into_view();
    ensure!(tx.hash() == point.tx_hash(), "Historical Stake Registry transaction hash differs");
    let output_index = usize::try_from(u32::from(point.index()))?;
    let registry_cell = tx.output(output_index).context("Historical Stake Registry output is missing")?;
    ensure!(
        registry_cell.lock() == scripts.lock && registry_cell.type_().to_opt().as_ref() == Some(&scripts.registry),
        "Historical Stake Registry belongs to another deployment"
    );
    let data = tx.outputs_data().get(output_index).context("Historical Stake Registry data is missing")?.raw_data();
    let registry = Registry::decode(&data)?;
    ensure!(registry.network_id() == profile.stem.network.as_slice(), "Stake Registry network differs");
    let mut delegation = None;
    let mut validator = None;
    let mut removed_validator = None;
    if let Some(input) = body["input_index"].as_u64() {
        let witness = tx.witnesses().get(usize::try_from(input)?).context("Historical Registry witness is missing")?;
        let args = WitnessArgs::from_slice(&witness.raw_data())?;
        let frame = args.input_type().to_opt().context("Historical Registry action is missing")?.raw_data();
        let (&operation, payload) = frame.split_first().context("Malformed historical Registry action")?;
        if (BOND_DELEGATION..=l1::CONFIRM_DELEGATION).contains(&operation) {
            let id = DelegationId::decode(payload.get(..DelegationId::SIZE).context("Missing historical delegation identity")?)?;
            ensure!(id.registry == scripts.id(), "Historical delegation belongs to a different Registry");
            let kind = scripts.delegation(id);
            let mut positions = tx.outputs_with_data_iter().filter(|(output, _)| output.type_().to_opt().as_ref() == Some(&kind));
            let mut principal = 0;
            if let Some((output, data)) = positions.next() {
                let bond = DelegationBond::decode(&data)?;
                ensure!(
                    output.lock() == scripts.delegation_lock()
                        && u64::from(output.capacity()) == total([occupied(&output, &data)?, bond.total()?])?,
                    "Historical delegation Cell differs"
                );
                principal = bond.active;
            }
            ensure!(positions.next().is_none(), "Duplicate historical delegation output");
            delegation = Some(json!({"identity": hex(&id.encode()), "active": principal.to_string()}));
        } else if operation != ROTATE_GUARDIANS {
            let key: Hash32 = payload.get(..32).context("Missing historical validator key")?.try_into()?;
            if let Some(record) = registry.record(&key) {
                let scripts = Scripts::new(deployment, &key);
                let mut stakes =
                    tx.outputs_with_data_iter().filter(|(output, _)| output.type_().to_opt().as_ref() == Some(&scripts.stake));
                let (output, data) = stakes.next().context("Historical validator Stake Cell is missing")?;
                ensure!(
                    stakes.next().is_none()
                        && output.lock() == scripts.lock
                        && u64::from(output.capacity()) == total([occupied(&output, &data)?, record.bonded_amount])?,
                    "Historical validator Stake Cell differs"
                );
                let metadata = StakeCell::verify_record(&record, &data)?;
                validator = Some(json!({"validator": hex(&key), "metadata": hex(&metadata.encode())}));
            } else {
                removed_validator = Some(hex(&key));
            }
        }
    } else {
        ensure!(registry.sequence() == 0 && registry.records().is_empty(), "Historical Registry does not start at creation");
    }
    Ok(json!({"sequence": registry.sequence(), "registry": hex(&data), "registry_commitment": hex(&registry.commitment()),
        "delegation": delegation, "validator": validator, "removed_validator": removed_validator}))
}

fn checked_output(cell: &CkbCell, lock: &Script, kind: &Script) -> Result<CellOutput> {
    let output: CellOutput = cell.output.clone().into();
    ensure!(
        &output.lock() == lock && output.type_().to_opt().as_ref() == Some(kind),
        "Live staking Cell does not match the deployment and position"
    );
    ensure!(
        u64::from(output.capacity()) >= occupied(&output, cell.output_data.as_bytes())?,
        "Staking Cell has insufficient occupied capacity"
    );
    Ok(output)
}

fn occupied(output: &CellOutput, data: &[u8]) -> Result<u64> {
    Ok(output.occupied_capacity(Capacity::bytes(data.len())?)?.as_u64())
}

fn bond_output(lock: Script, kind: Script, amount: u64, data: Vec<u8>) -> Result<(CellOutput, Vec<u8>)> {
    let output = CellOutput::new_builder().lock(lock).type_(Some(kind).pack()).build();
    let capacity = total([occupied(&output, &data)?, amount])?;
    Ok((output.as_builder().capacity(capacity).build(), data))
}

fn registry_update(old: &Registry, validator: Hash32, next: Option<StakeData>, root: Hash32) -> Result<Registry> {
    let mut records: Vec<_> = old.records().iter().copied().filter(|record| record.validator_pubkey != validator).collect();
    records.extend(next);
    records.sort_unstable_by_key(|record| record.validator_pubkey);
    Ok(Registry::new(old.network_id(), total([old.sequence(), 1])?, old.guardian_generation(), root, records)?)
}

fn retirement_proof(inputs: &Inputs, registry: &Registry, validator: &Hash32) -> Result<Vec<u8>> {
    if let Some(proof) = &inputs.registry_proof {
        return Ok(proof.as_bytes().to_vec());
    }
    ensure!(registry.retired_root() == retirement::EMPTY, "Enter the validator retirement absence proof");
    Ok(RetirementTree::new(registry.network_id()).prove_absence(validator)?)
}

fn read_stake(cell: &CkbCell, record: &StakeData, scripts: &Scripts) -> Result<(StakeCell, u64)> {
    let output = checked_output(cell, &scripts.lock, &scripts.stake)?;
    let capacity: u64 = output.capacity().unpack();
    let data = cell.output_data.as_bytes();
    ensure!(capacity == total([occupied(&output, data)?, record.bonded_amount])?, "Stake Cell capacity differs from the Registry");
    Ok((StakeCell::verify_record(record, data)?, capacity))
}

fn validator_body(record: &StakeData, cell: StakeCell) -> Vec<u8> {
    [
        record.bonded_amount.to_le_bytes().as_slice(),
        &record.activation_epoch.to_le_bytes(),
        &record.exit_epoch.unwrap_or_default().to_le_bytes(),
        &cell.encode(),
    ]
    .concat()
}

fn maturity(inputs: &Inputs, delay: u64) -> Result<u64> {
    let created = inputs.origin_height.context("Missing CKB position confirmation height")?;
    let height = total([created, delay])?;
    ensure!(inputs.tip_height.is_some_and(|tip| tip >= height), "Position is locked until CKB block {height}");
    Ok(height)
}

fn delegation_id(inputs: &Inputs, registry: Hash32, validator: Hash32, owner: Hash32) -> DelegationId {
    let first = CkbInput::new_builder().previous_output(inputs.registry.out_point.clone()).build();
    let mut hasher = new_blake2b();
    hasher.update(first.as_slice());
    hasher.update(&1u64.to_le_bytes());
    let mut nonce = [0; 32];
    hasher.finalize(&mut nonce);
    DelegationId { registry, validator, owner, nonce }
}

struct Transition {
    registry: Registry,
    payload: Vec<u8>,
    position: Option<(CellOutput, Vec<u8>)>,
    since: u64,
    prior_capacity: u64,
    returned: u64,
    challenge: Option<Hash32>,
    identity: Option<DelegationId>,
    stake_dep: Option<(JsonPoint, H256)>,
}

impl Draft {
    pub(super) fn stake(&self, value: u64, fee: u64, key: Option<&WalletKey>) -> Result<Value> {
        ensure!(fee > 0, "Staking fee must be positive");
        let inputs = self.staking.as_ref().context("Missing staking inputs")?;
        let profile = &self.funds.profile;
        let deployment = profile.staking.as_ref().context("This profile has no Stake Registry")?;
        let sender = account::ckb_lock(self.funds.sender()?);
        let owner_address = account::ckb_address(&profile.ckb.hrp, &sender)?;
        let validator = self::key(&self.recipient)?;
        let scripts = Scripts::new(deployment, &validator);
        let args = scripts.registry.args().raw_data();
        let policy = Policy::decode(scripts.id(), &args)?;
        let registry_output = checked_output(&inputs.registry, &scripts.lock, &scripts.registry)?;
        let old_registry = Registry::decode(inputs.registry.output_data.as_bytes())?;
        ensure!(old_registry.network_id() == policy.network_id, "Stake Registry belongs to another network");
        ensure!(inputs.registry_proof.as_ref().is_none_or(|proof| proof.as_bytes().len() <= 8256), "Stake proof is too large");
        let owner = sender.calc_script_hash().unpack();
        if matches!(self.kind, Kind::Delegate)
            && inputs.registry_proof.is_none()
            && inputs.delegations.is_none()
            && old_registry.record(&validator).is_some_and(|record| record.delegation_root != [0; 32])
        {
            ensure!(key.is_none(), "Add the active principal absence proof before submitting");
            let position = delegation_id(inputs, policy.registry_id, validator, owner);
            return Ok(json!({ "delegation_identity": hex(&position.encode()), "registry_sequence": old_registry.sequence() }));
        }
        let stage = match self.kind {
            Kind::StakeRegister | Kind::StakeIncrease | Kind::StakeExit | Kind::StakeWithdraw => {
                self.validator_transition(value, inputs, &scripts, &policy, &old_registry, validator, owner)?
            }
            _ => self.delegation_transition(value, inputs, &scripts, &policy, &old_registry, validator, owner)?,
        };
        if let Some(digest) = stage.challenge {
            ensure!(key.is_none(), "Sign the validator challenge before submitting the transaction");
            let (_, data) = stage.position.as_ref().context("Missing reviewed validator Stake Cell")?;
            return Ok(json!({
                "validator_digest": hex(&digest), "registry_sequence": old_registry.sequence(),
                "registration_request": {
                    "registry_type": deployment.registry_type, "validator": hex(&validator),
                    "before": hex(&old_registry.encode()), "after": hex(&stage.registry.encode()),
                    "metadata": hex(&data[24..]), "retirement_proof": hex(&stage.payload[33..]),
                },
            }));
        }
        let registry_data = stage.registry.encode();
        let old_capacity: u64 = registry_output.capacity().unpack();
        let new_capacity = old_capacity.max(occupied(&registry_output, &registry_data)?);
        let position_capacity = stage.position.as_ref().map_or(0, |(output, _)| u64::from(output.capacity()));
        ensure!(stage.returned == stage.prior_capacity.saturating_sub(position_capacity), "Staking capacity would be lost");
        let target = total([fee, new_capacity - old_capacity, position_capacity.saturating_sub(stage.prior_capacity)])?;
        let minimum = ckb_min(sender.clone(), 0)?;
        let top_up = if stage.returned == 0 { 0 } else { minimum.saturating_sub(stage.returned) };
        let required_change = if stage.returned == 0 { minimum } else { 0 };
        let (coins, remaining) = select(self.funds.ckb()?, |coin| coin.1, total([target, top_up])?, required_change)?;
        let change = total([remaining, top_up])?;
        let wallet_output = total([change, stage.returned])?;
        let mut builder = TransactionBuilder::default()
            .cell_dep(CellDep::new_builder().out_point(profile.ckb.secp_dep.clone()).dep_type(DepType::DepGroup).build())
            .cell_dep(CellDep::new_builder().out_point(deployment.registry_dep.clone()).dep_type(DepType::Code).build())
            .output(registry_output.as_builder().capacity(new_capacity).build())
            .output_data(Bytes::from(registry_data).pack());
        if let Some((position, data)) = stage.position {
            builder = builder.output(position).output_data(Bytes::from(data).pack());
        }
        if wallet_output > 0 {
            builder = builder
                .output(CellOutput::new_builder().lock(sender).capacity(wallet_output).build())
                .output_data(Bytes::new().pack());
        }
        if let Some((stake, header)) = stage.stake_dep {
            builder =
                builder.cell_dep(CellDep::new_builder().out_point(stake).dep_type(DepType::Code).build()).header_dep(header.pack());
        }
        let mut points = vec![inputs.registry.out_point.clone()];
        if let Some(position) = &inputs.position {
            points.push(position.out_point.clone());
        }
        let first_wallet = points.len();
        points.extend(coins.into_iter().map(|coin| JsonPoint::from(coin.0)));
        ensure!(
            points.len() <= MAX_INPUTS
                && points.iter().map(|point| OutPoint::from(point.clone())).collect::<HashSet<_>>().len() == points.len(),
            "Stake inputs are duplicated or exceed the input limit"
        );
        for (index, point) in points.iter().enumerate() {
            builder = builder.input(
                CkbInput::new_builder()
                    .previous_output(point.clone())
                    .since(if index == 1 && first_wallet == 2 { stage.since } else { 0 })
                    .build(),
            );
        }
        let witness = WitnessArgs::new_builder().input_type(Some(Bytes::from(stage.payload)).pack()).build();
        let (id, _, points, tx, template) =
            self.ckb_group_plan(builder.witness(witness.as_bytes().pack()).build(), fee, change, points, first_wallet, key)?;
        Ok(json!({
            "id": id, "amount": value.to_string(), "fee": fee.to_string(), "change": change.to_string(),
            "inputs": points, "transaction": tx, "ckb_template": template,
            "stake": { "validator": hex(&validator), "registry_id": hex(&policy.registry_id), "owner_address": owner_address,
                "registry_sequence": stage.registry.sequence(), "epoch": inputs.epoch,
                "commission_bps": inputs.commission_bps, "identity": stage.identity.map(|id| hex(&id.encode())),
                "returned": stage.returned.to_string(), "registry_top_up": (new_capacity - old_capacity).to_string(),
                "locked_capacity": position_capacity.saturating_sub(stage.prior_capacity).to_string() }
        }))
    }

    fn validator_transition(
        &self,
        value: u64,
        inputs: &Inputs,
        scripts: &Scripts,
        policy: &Policy<'_>,
        old: &Registry,
        validator: Hash32,
        owner: Hash32,
    ) -> Result<Transition> {
        ensure!(inputs.identity.is_none() && inputs.validator_stake.is_none(), "Unexpected delegation inputs");
        let before = old.record(&validator);
        let mut position = None;
        let mut prior_capacity = 0;
        let mut since = 0;
        let mut returned = 0;
        let mut root = old.retired_root();
        let mut challenge = None;
        let mut payload = Vec::new();
        let (registry, previous, successor, operation) = if matches!(self.kind, Kind::StakeRegister) {
            ensure!(before.is_none() && inputs.position.is_none(), "Validator is already registered");
            let cell = StakeCell { owner, first_active_height: 0, first_inactive_height: 0, penalty: [0; 32] };
            let record = StakeData {
                validator_pubkey: validator,
                bonded_amount: value,
                delegated_amount: 0,
                unbonding_amount: 0,
                delegation_root: [0; 32],
                commission_bps: inputs.commission_bps.unwrap_or_default(),
                activation_epoch: epoch(inputs)?,
                exit_epoch: None,
                fault_height: 0,
                fault_start_height: 0,
                first_active_height: 0,
                first_inactive_height: 0,
                stake_cell_hash: cell.commitment(),
            };
            ensure!(value >= policy.minimum_bond, "Minimum validator bond is {} CKB", display(policy.minimum_bond));
            ensure!(
                record.activation_epoch.checked_mul(policy.blocks_per_epoch).is_some_and(|height| height < i64::MAX as u64),
                "Activation epoch is out of range"
            );
            let path = retirement_proof(inputs, old, &validator)?;
            retirement::insert(&policy.network_id, &validator, &root, &path)?;
            let registry = registry_update(old, validator, Some(record), root)?;
            if let Some(signature) = &inputs.signature {
                ensure!(signature.as_bytes().len() == 64, "Validator signature must be 64 bytes");
                payload.extend_from_slice(signature.as_bytes());
            } else {
                challenge = Some(l1::transition_digest(b"Stem CKB Stake registration\0", policy, old, &registry));
            }
            payload.extend_from_slice(&path);
            (registry, None, Some((record, cell)), 0)
        } else {
            let before = before.context("Validator is not registered")?;
            let cell = inputs.position.as_ref().context("Live validator Stake Cell is unavailable")?;
            let (cell, capacity) = read_stake(cell, &before, scripts)?;
            ensure!(cell.owner == owner, "This wallet does not own the Stake Cell");
            prior_capacity = capacity;
            let (after, operation) = match self.kind {
                Kind::StakeIncrease => {
                    ensure!(value > 0, "Enter the additional CKB bond");
                    (Some(StakeData { bonded_amount: total([before.bonded_amount, value])?, ..before }), 1)
                }
                Kind::StakeExit => {
                    ensure!(value == 0, "An exit request has no transfer amount");
                    (Some(StakeData { exit_epoch: Some(epoch(inputs)?), ..before }), 2)
                }
                Kind::StakeWithdraw => {
                    ensure!(value == 0, "The withdrawal returns the entire eligible bond");
                    maturity(inputs, policy.unbonding_blocks)?;
                    since = RELATIVE_BLOCKS | policy.unbonding_blocks;
                    payload = retirement_proof(inputs, old, &validator)?;
                    root = retirement::insert(&policy.network_id, &validator, &root, &payload)?;
                    returned = capacity;
                    (None, 5)
                }
                _ => unreachable!(),
            };
            (registry_update(old, validator, after, root)?, Some((before, cell)), after.map(|record| (record, cell)), operation)
        };
        if challenge.is_none() {
            let action = match operation {
                0 => l1::Action::Register(
                    payload.get(..64).context("Validator signature must be 64 bytes")?.try_into()?,
                    &payload[64..],
                ),
                1 => l1::Action::Increase,
                2 => l1::Action::RequestExit,
                5 => l1::Action::Withdraw(&payload),
                _ => unreachable!(),
            };
            ChangeContext {
                policy,
                old_registry: old,
                new_registry: &registry,
                validator,
                old: previous,
                new: successor,
                owner_authorized: true,
                since,
                fee: 0,
            }
            .verify(action)?;
        }
        if let Some((record, cell)) = successor {
            position = Some(bond_output(
                scripts.lock.clone(),
                scripts.stake.clone(),
                record.bonded_amount,
                validator_body(&record, cell),
            )?);
        }
        let payload = [&[operation], validator.as_slice(), &payload].concat();
        Ok(Transition { registry, payload, position, since, prior_capacity, returned, challenge, identity: None, stake_dep: None })
    }

    fn delegation_transition(
        &self,
        value: u64,
        inputs: &Inputs,
        scripts: &Scripts,
        policy: &Policy<'_>,
        old: &Registry,
        validator: Hash32,
        owner: Hash32,
    ) -> Result<Transition> {
        let before = old.record(&validator).context("Validator is not registered")?;
        let creating = matches!(self.kind, Kind::Delegate);
        let (id, bond, prior_capacity) = if creating {
            ensure!(inputs.position.is_none() && inputs.identity.is_none(), "A new delegation must use a new position");
            let id = delegation_id(inputs, policy.registry_id, validator, owner);
            (id, DelegationBond::default(), 0)
        } else {
            let id = DelegationId::decode(inputs.identity.as_ref().context("Enter the delegation identity")?.as_bytes())?;
            ensure!(
                id.registry == policy.registry_id && id.validator == validator && id.owner == owner,
                "This wallet does not own the selected delegation"
            );
            let live = inputs.position.as_ref().context("Live delegation Cell is unavailable")?;
            let output = checked_output(live, &scripts.delegation_lock(), &scripts.delegation(id))?;
            let data = live.output_data.as_bytes();
            let bond = DelegationBond::decode(data)?;
            let capacity: u64 = output.capacity().unpack();
            ensure!(
                capacity == total([occupied(&output, data)?, bond.total()?])?,
                "Delegation Cell capacity differs from its principal"
            );
            (id, bond, capacity)
        };
        let sequence = total([old.sequence(), 1])?;
        let mut since = 0;
        let mut stake_dep = None;
        let (operation, action, after) = match self.kind {
            Kind::Delegate => (
                BOND_DELEGATION,
                DelegationAction::Bond { amount: value, owner_authorized: true },
                DelegationBond { active: value, creation_sequence: sequence, ..DelegationBond::default() },
            ),
            Kind::DelegateReduce => {
                ensure!(bond.pending == 0 && bond.first_active_height != 0, "Delegation must be active with no pending reduction");
                let active = bond.active.checked_sub(value).context("Reduction exceeds active principal")?;
                (
                    REDUCE_DELEGATION,
                    DelegationAction::Reduce { amount: value, owner_authorized: true },
                    DelegationBond { active, pending: value, requested_sequence: sequence, ..bond },
                )
            }
            Kind::DelegateWithdraw => {
                ensure!(
                    value == 0 && bond.pending != 0 && bond.cutoff_height != 0,
                    "The reduction must be checkpointed before withdrawal"
                );
                maturity(inputs, policy.unbonding_blocks)?;
                since = RELATIVE_BLOCKS | policy.unbonding_blocks;
                (
                    WITHDRAW_REDUCTION,
                    DelegationAction::WithdrawReduction {
                        amount: bond.pending,
                        start: bond.first_active_height,
                        cutoff: bond.cutoff_height,
                        since,
                    },
                    DelegationBond {
                        active: bond.active,
                        first_active_height: bond.first_active_height,
                        ..DelegationBond::default()
                    },
                )
            }
            Kind::DelegateWithdrawRetired => {
                ensure!(value == 0 && bond.pending == 0, "Finish the pending reduction before closing the position");
                let retired = inputs.validator_stake.as_ref().context("Retired validator Stake Cell is unavailable")?;
                read_stake(retired, &before, scripts)?;
                since = maturity(inputs, policy.unbonding_blocks)?;
                let height = inputs.origin_height.context("Missing CKB retirement block height")?;
                stake_dep =
                    Some((retired.out_point.clone(), inputs.origin_hash.clone().context("Missing CKB retirement block hash")?));
                (
                    WITHDRAW_DELEGATION,
                    DelegationAction::Withdraw {
                        amount: bond.active,
                        start: bond.first_active_height,
                        retired_block: height,
                        since,
                    },
                    DelegationBond::default(),
                )
            }
            _ => unreachable!(),
        };
        let path = if let Some(proof) = &inputs.registry_proof {
            proof.as_bytes().to_vec()
        } else if bond.active == after.active {
            Vec::new()
        } else {
            let mut tree = DelegationTree::new(policy.network_id, policy.registry_id, validator);
            if let Some(positions) = &inputs.delegations {
                ensure!(positions.len() <= 4096, "Too many live delegation positions");
                for position in positions {
                    let identity = DelegationId::decode(position.identity.as_bytes())?;
                    let active = position.active.parse::<u64>().context("Invalid active delegation principal")?;
                    if active != 0 {
                        tree.insert(identity, active)?;
                    }
                }
            } else if bond.active != 0 {
                tree.insert(id, bond.active)?;
            }
            ensure!(
                tree.root() == before.delegation_root,
                "Delegations differ from the live Registry. Retry or enter a current principal proof."
            );
            tree.prove(&id.commitment())
        };
        let principal = PrincipalChange { id, before: bond.active, after: after.active, proof: &path };
        let delegated_amount =
            total([before.delegated_amount.checked_sub(bond.active).context("Invalid active principal")?, after.active])?;
        let unbonding_amount =
            total([before.unbonding_amount.checked_sub(bond.pending).context("Invalid unbonding principal")?, after.pending])?;
        let next = StakeData {
            delegated_amount,
            unbonding_amount,
            delegation_root: principal.apply(&policy.network_id, &before.delegation_root)?,
            ..before
        };
        let registry = registry_update(old, validator, Some(next), old.retired_root())?;
        l1::verify_delegation(policy, old, &registry, &validator, action, principal)?;
        let position = if after.total()? != 0 {
            DelegationBond::decode(&after.encode())?;
            Some(bond_output(scripts.delegation_lock(), scripts.delegation(id), after.total()?, after.encode().to_vec())?)
        } else {
            None
        };
        let remaining = position.as_ref().map_or(0, |(cell, _)| u64::from(cell.capacity()));
        let payload = [&[operation], id.encode().as_slice(), &u16::try_from(path.len())?.to_le_bytes(), &path].concat();
        Ok(Transition {
            registry,
            payload,
            position,
            since,
            prior_capacity,
            returned: prior_capacity.saturating_sub(remaining),
            challenge: None,
            identity: Some(id),
            stake_dep,
        })
    }
}

pub(crate) fn summary(body: Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let deployment = profile.staking.as_ref().context("This profile has no Stake Registry")?;
    let scripts = Scripts::new(deployment, &[0; 32]);
    let registry_cell = CkbCell::deserialize(&body["registry"])?;
    checked_output(&registry_cell, &scripts.lock, &scripts.registry)?;
    let registry = Registry::decode(registry_cell.output_data.as_bytes())?;
    ensure!(registry.network_id() == profile.stem.network.as_slice(), "Registry network differs from the profile");
    let mut owned = HashSet::new();
    let mut retired = BTreeMap::new();
    if !body["validator_positions"].is_null() {
        let owner = observed_ckb_owner(&profile, &body)?.calc_script_hash();
        let positions = Vec::<CkbCell>::deserialize(&body["validator_positions"])?;
        ensure!(positions.len() <= 4096, "Too many Stake Cells");
        for position in positions {
            let output: CellOutput = position.output.clone().into();
            let Some(kind) = output.type_().to_opt() else { continue };
            let args = kind.args().raw_data();
            if args.len() != 64
                || args[..32] != scripts.id()
                || kind.code_hash() != scripts.registry.code_hash()
                || kind.hash_type() != scripts.registry.hash_type()
            {
                continue;
            }
            let validator = args[32..].try_into()?;
            let Some(record) = registry.record(&validator) else { continue };
            let position_scripts = Scripts::new(deployment, &validator);
            let (cell, _) = read_stake(&position, &record, &position_scripts)?;
            if cell.owner == owner.as_slice() {
                owned.insert(validator);
            }
            if record.first_inactive_height > 0 {
                ensure!(retired.insert(validator, position.out_point).is_none(), "Multiple retired Stake Cells for one validator");
            }
        }
    }
    Ok(json!({
        "sequence": registry.sequence(),
        "validators": registry.records().iter().map(|validator| json!({
            "key": hex(&validator.validator_pubkey), "bonded": validator.bonded_amount.to_string(),
            "owned": owned.contains(&validator.validator_pubkey),
            "retirement_cell": retired.get(&validator.validator_pubkey),
            "delegated": validator.delegated_amount.to_string(), "unbonding": validator.unbonding_amount.to_string(),
            "delegation_root": hex(&validator.delegation_root),
            "activation_epoch": validator.activation_epoch, "exit_epoch": validator.exit_epoch,
            "active_height": validator.first_active_height, "retired_height": validator.first_inactive_height,
            "frozen": validator.frozen(), "fault_start_height": validator.fault_start_height,
            "fault_height": validator.fault_height, "commission_bps": validator.commission_bps,
        })).collect::<Vec<_>>(),
    }))
}
