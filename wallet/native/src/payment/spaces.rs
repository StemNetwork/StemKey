//! Portable treasury proposals for the Nervos L1 genesis multisig lock.

use secp256k1::{
    Message, Secp256k1,
    ecdsa::{RecoverableSignature, RecoveryId},
};
use serde::Serialize;

use super::*;

mod assets;
pub(super) mod council;

const MULTISIG: &str = "5c5069eb0857efc65e1bca0c07df34c31663b3622fd3876c876320fc9634e2a8";
const ABSOLUTE_TIMESTAMP: u64 = 0x4000_0000_0000_0000;
const MAX_UNIX_TIME: u64 = 253_402_300_799;
const MAX_MEMBERS: usize = 16;
const MAX_PROPOSAL_INPUTS: usize = 16;
const POLICY_FORMAT: &str = "stem-space-1";
const PACKET_FORMAT: &str = "stem-space-proposal-1";
const MAX_DISCLOSED_VAULTS: usize = 16;

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Definition {
    format: String,
    genesis: H256,
    name: String,
    members: Vec<String>,
    threshold: u8,
    unlock_at: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    council: Option<H256>,
}

struct Policy {
    definition: Definition,
    members: Vec<[u8; 20]>,
    prefix: Vec<u8>,
    lock: Script,
    dep: CellDep,
    address: String,
    id: String,
    since: u64,
}

pub(super) fn label(value: &str, limit: usize) -> Result<String> {
    let trimmed = value.trim();
    ensure!(
        !trimmed.is_empty() && trimmed.chars().count() <= limit && !trimmed.chars().any(char::is_control),
        "Use a name or title of up to {limit} characters"
    );
    Ok(trimmed.to_owned())
}

impl Policy {
    fn new(profile: &Profile, mut definition: Definition) -> Result<Self> {
        ensure!(
            definition.format == POLICY_FORMAT && definition.genesis == profile.ckb.genesis,
            "This space belongs to a different Nervos L1 network or format"
        );
        definition.name = label(&definition.name, 60)?;
        ensure!(
            (1..=MAX_MEMBERS).contains(&definition.members.len())
                && (1..=definition.members.len()).contains(&(definition.threshold as usize)),
            "Use one to {MAX_MEMBERS} signers and a valid approval threshold"
        );
        ensure!(definition.unlock_at <= MAX_UNIX_TIME, "Invalid unlock date");
        let mut members = Vec::new();
        for entry in &definition.members {
            let lock = account::parse_ckb(&profile.ckb.hrp, entry.trim())?;
            let args: [u8; 20] = lock.args().raw_data().as_ref().try_into().context("Use a standard CKB signer address")?;
            ensure!(account::ckb_lock(args) == lock, "Use a standard CKB signer address");
            ensure!(!members.contains(&args), "Signers must be unique");
            members.push(args);
        }
        members.sort_unstable();
        definition.members =
            members.iter().map(|args| account::ckb_address(&profile.ckb.hrp, &account::ckb_lock(*args))).collect::<Result<_>>()?;
        let mut prefix = vec![0, 0, definition.threshold, (members.len() + usize::from(definition.council.is_some())) as u8];
        for member in &members {
            prefix.extend(member);
        }
        if let Some(namespace) = &definition.council {
            ensure!(*namespace != H256::default(), "Choose a nonzero council namespace");
            // The domain hash distinguishes otherwise identical councils. It has no signing key in the policy.
            let marker =
                blake2b_256([b"STEM Council Lock v1\0".as_slice(), definition.genesis.as_bytes(), namespace.as_bytes()].concat());
            let marker: [u8; 20] = marker[..20].try_into().unwrap();
            ensure!(!members.contains(&marker), "A council signer conflicts with the namespace");
            prefix.extend(marker);
        }
        let since = if definition.unlock_at == 0 { 0 } else { ABSOLUTE_TIMESTAMP | definition.unlock_at };
        let mut args = blake2b_256(&prefix)[..20].to_vec();
        if since != 0 {
            args.extend(since.to_le_bytes());
        }
        let lock = account::script(&Byte32::from_slice(&unhex(MULTISIG)?)?, ScriptHashType::Type, &args);
        let address = account::ckb_address(&profile.ckb.hrp, &lock)?;
        let id = hex(lock.calc_script_hash().as_slice());
        let standard: OutPoint = profile.ckb.secp_dep.clone().into();
        let index: u32 = standard.index().unpack();
        ensure!(index == 0 && !standard.is_null(), "This profile does not identify the genesis Lock dependencies");
        let dep = CellDep::new_builder().out_point(OutPoint::new(standard.tx_hash(), 1)).dep_type(DepType::DepGroup).build();
        Ok(Self { definition, members, prefix, lock, dep, address, id, since })
    }

    fn view(&self) -> Value {
        json!({"id": self.id, "address": self.address, "definition": self.definition,
            "lock": JsonScript::from(self.lock.clone()), "dependency": JsonPoint::from(self.dep.out_point())})
    }

    fn witness(&self, signatures: impl IntoIterator<Item = [u8; 65]>) -> ckb_types::packed::Bytes {
        let mut data = self.prefix.clone();
        for seal in signatures {
            data.extend(seal);
        }
        WitnessArgs::new_builder().lock(Some(Bytes::from(data)).pack()).build().as_bytes().pack()
    }
}

#[derive(Deserialize)]
struct ContextInput {
    profile: Profile,
    definition: Definition,
}

pub(crate) fn policy(body: &Value) -> Result<Value> {
    let ContextInput { profile, definition } = ContextInput::deserialize(body)?;
    profile.validate()?;
    Ok(Policy::new(&profile, definition)?.view())
}

fn revealed_rules(witness: &Bytes) -> Option<(u8, Vec<[u8; 20]>)> {
    let witness = WitnessArgs::from_slice(witness).ok()?;
    let lock = witness.lock().to_opt()?.raw_data();
    let &[0, 0, threshold, count] = lock.get(..4)? else { return None };
    let count = usize::from(count);
    if !(1..=MAX_MEMBERS).contains(&count) || !(1..=count).contains(&usize::from(threshold)) {
        return None;
    }
    let end = 4 + count * 20;
    if lock.len() != end + usize::from(threshold) * 65 {
        return None;
    }
    let members: Vec<[u8; 20]> = lock[4..end].chunks_exact(20).map(|chunk| chunk.try_into().unwrap()).collect();
    members.windows(2).all(|pair| pair[0] < pair[1]).then_some((threshold, members))
}

fn disclosed_policy(profile: &Profile, spent: Script, threshold: u8, members: Vec<[u8; 20]>) -> Result<Option<Policy>> {
    if spent.code_hash().as_slice() != unhex(MULTISIG)? || spent.hash_type() != ScriptHashType::Type.into() {
        return Ok(None);
    }
    let args = spent.args().raw_data();
    let unlock_at = match args.len() {
        20 => 0,
        28 => {
            let since = u64::from_le_bytes(args[20..].try_into()?);
            let seconds = since & !ABSOLUTE_TIMESTAMP;
            if seconds == 0 || seconds > MAX_UNIX_TIME || since != (ABSOLUTE_TIMESTAMP | seconds) {
                return Ok(None);
            }
            seconds
        }
        _ => return Ok(None),
    };
    let id = hex(spent.calc_script_hash().as_slice());
    let policy = Policy::new(
        profile,
        Definition {
            format: POLICY_FORMAT.to_owned(),
            genesis: profile.ckb.genesis.clone(),
            name: format!("Vault {}", &id[2..10]),
            members: members.iter().map(|args| account::ckb_address(&profile.ckb.hrp, &account::ckb_lock(*args)))
                .collect::<Result<_>>()?,
            threshold,
            unlock_at,
            council: None,
        },
    )?;
    Ok((policy.lock == spent).then_some(policy))
}

/// The committed spend authenticates the input OutPoints, including each
/// origin transaction ID. The origin's raw hash authenticates its output
/// locks. The witness proof binds the disclosed rules to the confirmed spend.
pub(crate) fn discover_spend(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let spent: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let spent = spent.into_view();
    let id: H256 = H256::deserialize(&body["tx_id"])?;
    ensure!(spent.hash().as_slice() == id.as_bytes(), "The vault proof belongs to a different transaction");
    crate::proofs::ckb_inclusion(body, &spent)?;
    let candidates: Vec<_> = spent.inputs().into_iter().zip(spent.witnesses()).filter_map(|(input, witness)| {
        let (threshold, members) = revealed_rules(&witness.raw_data())?;
        Some((input.previous_output(), threshold, members))
    }).collect();
    ensure!((1..=MAX_DISCLOSED_VAULTS).contains(&candidates.len()), "No supported vault rules were disclosed");
    let mut hashes: Vec<_> = candidates.iter().map(|(point, _, _)| point.tx_hash()).collect();
    hashes.sort_unstable();
    hashes.dedup();
    if body["origins"].is_null() {
        return Ok(json!({"origins": hashes.iter().map(|hash| hex(hash.as_slice())).collect::<Vec<_>>()}));
    }
    let origins = body["origins"].as_array().context("Missing vault input transactions")?;
    ensure!(origins.len() == hashes.len(), "Incomplete vault input transactions");
    let mut outputs = BTreeMap::new();
    for origin in origins {
        let origin: ckb_types::packed::Transaction = JsonTx::deserialize(origin)?.into();
        let origin = origin.into_view();
        ensure!(
            hashes.binary_search(&origin.hash()).is_ok() && outputs.insert(origin.hash(), origin.outputs()).is_none(),
            "Vault input transaction differs from the committed OutPoint"
        );
    }
    let mut spaces = BTreeMap::new();
    for (point, threshold, members) in candidates {
        let index: u32 = point.index().unpack();
        let output = outputs.get(&point.tx_hash()).and_then(|cells| cells.get(index as usize))
            .context("Vault input output is missing")?;
        if let Some(policy) = disclosed_policy(&profile, output.lock(), threshold, members)? {
            spaces.entry(policy.id.clone()).or_insert_with(|| policy.view());
        }
    }
    ensure!(!spaces.is_empty(), "No supported vault Lock matches the disclosed rules");
    Ok(json!({"spaces": spaces.into_values().collect::<Vec<_>>() }))
}

pub(crate) fn balance(body: &Value) -> Result<Value> {
    let ContextInput { profile, definition } = ContextInput::deserialize(body)?;
    profile.validate()?;
    let policy = Policy::new(&profile, definition)?;
    let cells = Vec::<CkbCell>::deserialize(&body["cells"])?;
    let plain = total(plain_ckb_cells(&cells, &policy.lock)?.into_iter().map(|(_, capacity)| capacity))?;
    Ok(json!({"capacity": plain.to_string(), "assets": assets::balances(&profile, &policy.lock, &cells)?}))
}

pub(crate) fn dependency_points(body: &Value) -> Result<Value> {
    let data = unhex(body["data"].as_str().context("Missing multisig group data")?)?;
    let points = ckb_types::packed::OutPointVec::from_slice(&data)?;
    ensure!((1..=8).contains(&points.len()), "Invalid genesis multisig dependency group");
    Ok(json!(points.into_iter().map(JsonPoint::from).collect::<Vec<_>>()))
}

pub(crate) fn dependency_program(body: &Value) -> Result<Value> {
    let ty = Script::from(JsonScript::deserialize(&body["type"])?);
    Ok(json!(ty.calc_script_hash().as_slice() == unhex(MULTISIG)?))
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Packet {
    format: String,
    space: Definition,
    title: String,
    approval_deadline: u64,
    transaction: JsonTx,
    origins: Vec<JsonTx>,
    approvals: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    motion: Option<council::Motion>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    ballots: Vec<council::Ballot>,
}

impl Packet {
    fn metadata(&self) -> Result<ckb_types::packed::Bytes> {
        let context = (PACKET_FORMAT, &self.space.genesis, &self.space.name, &self.title, self.approval_deadline);
        let data = match &self.motion {
            Some(motion) => serde_json::to_vec(&(context, motion))?,
            None => serde_json::to_vec(&context)?,
        };
        Ok(Bytes::from(data).pack())
    }
}

#[derive(Deserialize)]
struct Compose {
    #[serde(flatten)]
    context: ContextInput,
    title: String,
    #[serde(default)]
    recipient: String,
    #[serde(default)]
    amount: String,
    asset: Option<assets::Selection>,
    motion: Option<council::Motion>,
    fee: String,
    approval_deadline: u64,
    cells: Vec<CkbCell>,
}

pub(crate) fn compose(body: Value) -> Result<Value> {
    let mut data: Compose = serde_json::from_value(body)?;
    let profile = data.context.profile;
    profile.validate()?;
    let policy = Policy::new(&profile, data.context.definition)?;
    if let Some(motion) = &mut data.motion {
        motion.validate(&profile, &policy)?;
    }
    let fee = amount(&data.fee)?;
    ensure!(
        (1..=MAX_UNIX_TIME).contains(&data.approval_deadline) && data.approval_deadline > policy.definition.unlock_at,
        "Choose an approval deadline after unlocking"
    );
    ensure!(fee > 0, "Network fee must be positive");
    let mut builder = TransactionBuilder::default();
    let value = if data.amount.is_empty() { 0 } else { amount(&data.amount)? };
    let (points, asset_witness) = if let Some(motion) = data.motion.as_ref().filter(|motion| motion.treasury()) {
        ensure!(
            data.recipient.trim().is_empty() && value == 0 && data.asset.is_none(),
            "A treasury motion has no separate recipient"
        );
        let points = council::points(&policy, motion, &data.cells, fee)?;
        ensure!(points.len() <= MAX_PROPOSAL_INPUTS, "A portable proposal can spend up to {MAX_PROPOSAL_INPUTS} inputs");
        let by_point: BTreeMap<OutPoint, CkbCell> =
            data.cells.into_iter().map(|cell| (cell.out_point.clone().into(), cell)).collect();
        let cells: Vec<_> = points.iter().map(|point| &by_point[point]).cloned().collect();
        let funded = council::treasury(&profile, &policy, motion, &cells, fee)?;
        builder = builder.set_cell_deps(funded.deps);
        for (output, data) in funded.outputs {
            builder = builder.output(output).output_data(data.pack());
        }
        (points, funded.witness)
    } else if let Some(asset) = data.asset {
        let recipient = account::parse_ckb(&profile.ckb.hrp, data.recipient.trim())?;
        let funded = assets::fund(&profile, &policy, asset, &data.cells, recipient, value, fee)?;
        ensure!(funded.dependency.out_point() != policy.dep.out_point(), "Asset and space require distinct code dependencies");
        builder = builder.cell_dep(policy.dep.clone()).cell_dep(funded.dependency);
        for (output, data) in funded.outputs {
            builder = builder.output(output).output_data(data.pack());
        }
        (funded.points, funded.witness)
    } else {
        let recipient = account::parse_ckb(&profile.ckb.hrp, data.recipient.trim())?;
        let minimum = ckb_min(recipient.clone(), 0)?;
        ensure!(value >= minimum, "Minimum recipient capacity is {} CKB", display(minimum));
        let cells = plain_ckb_cells(&data.cells, &policy.lock)?;
        let (selected, change) = select(cells, |cell| cell.1, total([value, fee])?, ckb_min(policy.lock.clone(), 0)?)?;
        builder =
            builder.cell_dep(policy.dep.clone()).output(xudt::ckb_output(recipient, None, value)).output_data(Bytes::new().pack());
        if change > 0 {
            builder = builder.output(xudt::ckb_output(policy.lock.clone(), None, change)).output_data(Bytes::new().pack());
        }
        (selected.into_iter().map(|(point, _)| point).collect(), None)
    };
    ensure!(points.len() <= MAX_PROPOSAL_INPUTS, "A portable proposal can spend up to {MAX_PROPOSAL_INPUTS} inputs");
    for point in &points {
        builder = builder.input(CkbInput::new_builder().previous_output(point.clone()).since(policy.since).build());
    }
    let mut packet = Packet {
        format: PACKET_FORMAT.to_owned(),
        space: policy.definition.clone(),
        title: label(&data.title, 80)?,
        approval_deadline: data.approval_deadline,
        transaction: JsonTx::from(builder.build().data()),
        origins: vec![],
        approvals: vec![],
        motion: data.motion,
        ballots: vec![],
    };
    let packed: ckb_types::packed::Transaction = packet.transaction.into();
    packet.transaction = JsonTx::from(packed.clone());
    let mut witnesses = vec![ckb_types::packed::Bytes::default(); points.len()];
    witnesses[0] = policy.witness(std::iter::repeat_n([0; 65], policy.definition.threshold as usize));
    witnesses.push(packet.metadata()?);
    witnesses.extend(asset_witness);
    let tx = packed.into_view().as_advanced_builder().set_witnesses(witnesses).build();
    ensure!(fee >= tx.data().serialized_size_in_block() as u64, "Fee is below 1,000 shannons per kB for this proposal");
    packet.transaction = JsonTx::from(tx.data());
    Ok(json!({"packet": packet, "inputs": points.into_iter().map(JsonPoint::from).collect::<Vec<_>>()}))
}

struct Verified {
    policy: Policy,
    packet: Packet,
    tx: TransactionView,
    digest: [u8; 32],
    seals: BTreeMap<[u8; 20], [u8; 65]>,
    ballots: BTreeMap<[u8; 20], council::Ballot>,
    recipient: String,
    amount: u64,
    fee: u64,
    change: u64,
    asset: Value,
    motion: Value,
}

impl Verified {
    fn read(profile: &Profile, mut packet: Packet) -> Result<Self> {
        ensure!(packet.format == PACKET_FORMAT, "Choose a STEM space proposal");
        packet.title = label(&packet.title, 80)?;
        let policy = Policy::new(profile, packet.space.clone())?;
        packet.space = policy.definition.clone();
        if let Some(motion) = &mut packet.motion {
            motion.validate(profile, &policy)?;
        }
        let treasury_motion = packet.motion.as_ref().filter(|motion| motion.treasury());
        ensure!(
            packet.approval_deadline > packet.space.unlock_at && packet.approval_deadline <= MAX_UNIX_TIME,
            "Invalid approval deadline"
        );
        let packed: ckb_types::packed::Transaction = packet.transaction.clone().into();
        let tx = packed.into_view();
        let inputs = tx.inputs();
        ensure!(
            (1..=MAX_PROPOSAL_INPUTS).contains(&inputs.len()) && packet.origins.len() <= inputs.len(),
            "Invalid proposal inputs or origins"
        );
        let outputs = tx.outputs();
        let output_limit = if treasury_motion.is_some() { MAX_PROPOSAL_INPUTS } else { 3 };
        ensure!(
            (1..=output_limit).contains(&outputs.len()) && tx.outputs_data().len() == outputs.len(),
            "Invalid proposal output count"
        );
        for (out, data) in tx.outputs_with_data_iter() {
            ensure!(u64::from(out.capacity()) >= assets::occupied(&out, data.len())?, "Insufficient capacity on a proposal output");
        }
        ensure!(tx.version() == 0 && tx.header_deps().is_empty(), "Proposal uses an unsupported version or header dependencies");
        let mut origins = BTreeMap::new();
        for origin in &packet.origins {
            let packed: ckb_types::packed::Transaction = origin.clone().into();
            let view = packed.into_view();
            ensure!(origins.insert(view.hash(), view).is_none(), "Duplicate input origin");
        }
        let mut used_origins = HashSet::new();
        let mut input_points = HashSet::new();
        let mut resolved = Vec::new();
        for input in tx.inputs() {
            let point = input.previous_output();
            ensure!(
                input_points.insert(point.clone()) && u64::from(input.since()) == policy.since,
                "Duplicate input or incorrect time lock"
            );
            let hash = point.tx_hash();
            let origin = origins.get(&hash).context("An input origin does not match the transaction hash")?;
            used_origins.insert(hash);
            let index = u32::from(point.index()) as usize;
            let out = origin.output(index).context("Missing output in an input origin")?;
            ensure!(out.lock() == policy.lock, "Input belongs to a different space");
            let data = origin.outputs_data().get(index).context("Missing input data in a transaction origin")?;
            resolved.push(CkbCell {
                out_point: point.into(),
                output: out.into(),
                output_data: JsonBytes::from_bytes(data.raw_data()),
            });
        }
        ensure!(used_origins.len() == origins.len(), "Proposal contains unrelated input origins");
        let funded = total(resolved.iter().map(|cell| cell.output.capacity.value()))?;
        let paid_out = total(outputs.into_iter().map(|output| output.capacity().unpack()))?;
        let fee = funded.checked_sub(paid_out).context("Inputs do not cover the outputs")?;
        let (recipient, amount, change, asset, motion, asset_witness) = if let Some(motion) = treasury_motion {
            let expected = council::treasury(profile, &policy, motion, &resolved, fee)?;
            ensure!(
                tx.cell_deps().into_iter().eq(expected.deps) && tx.outputs_with_data_iter().eq(expected.outputs),
                "A treasury motion must preserve the reviewed funds and assets at the approved address"
            );
            (expected.address, expected.retained, 0, Value::Null, expected.summary, expected.witness)
        } else {
            let first = tx.output(0).unwrap();
            let recipient = account::ckb_address(&profile.ckb.hrp, &first.lock())?;
            let mut payout = assets::Payout::new(profile, first, tx.outputs_data().get(0).unwrap().raw_data())?;
            ensure!(tx.cell_deps().into_iter().eq(payout.deps(&policy)), "Proposal uses different Locks or dependencies");
            for cell in resolved {
                payout.input(&cell.output.into(), cell.output_data.as_bytes())?;
            }
            let witness = payout.witness(&policy);
            let (amount, change, asset) = payout.review(&tx, &policy)?;
            (recipient, amount, change, asset, council::payment_summary(packet.motion.as_ref()), witness)
        };
        ensure!(fee >= tx.data().serialized_size_in_block() as u64, "Fee is below 1,000 shannons per kB for this proposal");
        let witnesses = tx.witnesses();
        ensure!(
            witnesses.len() == inputs.len() + 1 + usize::from(asset_witness.is_some())
                && witnesses.get(inputs.len()) == Some(packet.metadata()?)
                && witnesses.get(inputs.len() + 1) == asset_witness
                && witnesses.get(0) == Some(policy.witness(std::iter::repeat_n([0; 65], policy.definition.threshold as usize)))
                && (1..inputs.len()).all(|index| witnesses.get(index).is_some_and(|w| w.is_empty())),
            "Proposal witness or metadata differs from the reviewed transaction"
        );
        let mut hasher = new_blake2b();
        hasher.update(tx.hash().as_slice());
        for witness in witnesses {
            let raw = witness.raw_data();
            hasher.update(&(raw.len() as u64).to_le_bytes());
            hasher.update(&raw);
        }
        let mut digest = [0; 32];
        hasher.finalize(&mut digest);
        ensure!(packet.approvals.len() <= policy.members.len(), "Too many approvals");
        let mut seals = BTreeMap::new();
        for seal in &packet.approvals {
            let (raw, signer) = read_signature(digest, seal)?;
            ensure!(policy.members.contains(&signer), "An approval does not belong to a member of this space");
            ensure!(seals.insert(signer, raw).is_none(), "Duplicate approval from the same signer");
        }
        ensure!(
            packet.ballots.is_empty() || policy.definition.council.is_some() && packet.ballots.len() <= policy.members.len(),
            "Invalid council ballot count"
        );
        let mut ballots = BTreeMap::new();
        for ballot in &packet.ballots {
            let member = ballot.signer(policy.definition.genesis.as_bytes(), &policy.lock, &digest)?;
            ensure!(
                policy.members.contains(&member)
                    && !seals.contains_key(&member)
                    && ballots.insert(member, ballot.clone()).is_none(),
                "A member has more than one recorded decision"
            );
        }
        Ok(Self { policy, packet, tx, digest, seals, ballots, recipient, amount, fee, change, asset, motion })
    }

    fn from_body(body: &Value) -> Result<Self> {
        let profile = Profile::read(&body["profile"])?;
        Self::read(&profile, Packet::deserialize(&body["packet"])?)
    }

    fn view(mut self) -> Value {
        self.packet.approvals = self.seals.values().map(|seal| hex(seal)).collect();
        self.packet.ballots = self.ballots.values().cloned().collect();
        let ready = self.seals.len() >= self.policy.definition.threshold as usize;
        let members: Vec<_> = self
            .policy
            .members
            .iter()
            .zip(&self.policy.definition.members)
            .map(|(key, address)| {
                json!({"address": address, "approved": self.seals.contains_key(key),
                "ballot": self.ballots.get(key).map(|ballot| ballot.choice)})
            })
            .collect();
        let points: Vec<_> = self.tx.inputs().into_iter().map(|input| JsonPoint::from(input.previous_output())).collect();
        json!({"packet": self.packet, "space": self.policy.view(), "summary": {
            "id": hex(&self.digest), "tx_id": hex(self.tx.hash().as_slice()), "title": self.packet.title, "recipient": self.recipient,
            "amount": self.amount.to_string(), "fee": self.fee.to_string(), "change": self.change.to_string(), "asset": self.asset,
            "motion": self.motion,
            "members": members, "approved": self.seals.len(), "threshold": self.policy.definition.threshold, "ready": ready,
            "unlock_at": self.policy.definition.unlock_at, "approval_deadline": self.packet.approval_deadline, "inputs": points,
        }})
    }
}

fn recover_member(digest: [u8; 32], raw: &[u8; 65]) -> Result<[u8; 20]> {
    let signature = RecoverableSignature::from_compact(&raw[..64], RecoveryId::try_from(i32::from(raw[64]))?)?;
    let key = Secp256k1::verification_only().recover_ecdsa(&Message::from_digest(digest), &signature)?;
    Ok(blake2b_256(key.serialize())[..20].try_into().unwrap())
}

pub(super) fn read_signature(digest: [u8; 32], seal: &str) -> Result<([u8; 65], [u8; 20])> {
    let raw: [u8; 65] = unhex(seal)?.try_into().ok().context("Invalid council signature")?;
    Ok((raw, recover_member(digest, &raw)?))
}

pub(crate) fn inspect(body: &Value) -> Result<Value> {
    Ok(Verified::from_body(body)?.view())
}

pub(crate) fn approve(body: &Value, key: &WalletKey) -> Result<Value> {
    let mut verified = Verified::from_body(body)?;
    let owner = account::arguments(key);
    ensure!(verified.policy.members.contains(&owner), "This account is not a signer in this space");
    ensure!(!verified.ballots.contains_key(&owner), "This member already recorded a ballot");
    let digest = verified.digest;
    verified.seals.entry(owner).or_insert_with(|| account::sign(key, digest));
    Ok(verified.view())
}

pub(crate) fn ballot(body: &Value, key: &WalletKey) -> Result<Value> {
    let mut verified = Verified::from_body(body)?;
    let choice = council::Choice::deserialize(&body["choice"])?;
    let owner = account::arguments(key);
    ensure!(
        verified.policy.definition.council.is_some() && verified.policy.members.contains(&owner),
        "This account is not a member of the council"
    );
    ensure!(!verified.seals.contains_key(&owner), "This member already approved the proposal");
    let ballot =
        council::Ballot::sign(verified.policy.definition.genesis.as_bytes(), &verified.policy.lock, &verified.digest, choice, key);
    let stored = verified.ballots.entry(owner).or_insert(ballot);
    ensure!(stored.choice == choice, "This member already recorded a different ballot");
    Ok(verified.view())
}

pub(crate) fn merge(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let mut current = Verified::read(&profile, Packet::deserialize(&body["packet"])?)?;
    let other = Verified::read(&profile, Packet::deserialize(&body["other"])?)?;
    ensure!(current.digest == other.digest, "Approvals are for a different proposal");
    for (member, signature) in other.seals {
        ensure!(!current.ballots.contains_key(&member), "A member approved and also recorded a ballot");
        current.seals.entry(member).or_insert(signature);
    }
    for (member, ballot) in other.ballots {
        ensure!(!current.seals.contains_key(&member), "A member approved and also recorded a ballot");
        let choice = ballot.choice;
        ensure!(current.ballots.entry(member).or_insert(ballot).choice == choice, "A member submitted conflicting ballots");
    }
    Ok(current.view())
}

pub(crate) fn confirm(body: &Value) -> Result<Value> {
    let verified = Verified::from_body(body)?;
    ensure!(verified.policy.definition.council.is_some(), "Choose a council proposal");
    let observed: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let observed = observed.into_view();
    let witnesses = observed.witnesses();
    ensure!(
        observed.hash() == verified.tx.hash()
            && witnesses.len() == verified.tx.witnesses().len()
            && witnesses.into_iter().skip(1).eq(verified.tx.witnesses().into_iter().skip(1)),
        "The on-chain decision differs from this proposal"
    );
    let count = usize::from(verified.policy.definition.threshold);
    let first = observed.witnesses().get(0).context("Missing on-chain council witness")?;
    let witness = WitnessArgs::from_slice(&first.raw_data())?;
    ensure!(witness.input_type().is_none() && witness.output_type().is_none(), "Unexpected council witness fields");
    let lock = witness.lock().to_opt().context("Missing on-chain approvals")?.raw_data();
    let prefix = &verified.policy.prefix;
    let signatures = lock.strip_prefix(prefix.as_slice()).context("The on-chain council rules differ")?;
    ensure!(signatures.len() == count * 65, "Invalid number of on-chain approvals");
    let mut members = HashSet::new();
    for raw in signatures.chunks_exact(65) {
        let member = recover_member(verified.digest, raw.try_into().unwrap())?;
        ensure!(verified.policy.members.contains(&member) && members.insert(member), "An on-chain approval is invalid");
    }
    crate::proofs::ckb_inclusion(body, &observed)?;
    Ok(json!({"id": hex(&verified.digest), "tx_id": hex(verified.tx.hash().as_slice()), "motion": verified.motion}))
}

pub(crate) fn finalize(body: &Value) -> Result<Value> {
    let verified = Verified::from_body(body)?;
    let count = verified.policy.definition.threshold as usize;
    ensure!(verified.seals.len() >= count, "More approvals are required");
    let mut witnesses: Vec<_> = verified.tx.witnesses().into_iter().collect();
    witnesses[0] = verified.policy.witness(verified.seals.values().take(count).copied());
    let tx = verified.tx.as_advanced_builder().set_witnesses(witnesses).build();
    let mut result = verified.view();
    result["transaction"] = serde_json::to_value(JsonTx::from(tx.data()))?;
    Ok(result)
}

#[cfg(test)]
mod tests {
    use crate::{
        request,
        tests::{PHRASE, add_ckb_inclusion, point, xudt_fixture},
    };

    use super::*;

    #[test]
    fn proposals_rebuild_amounts_verify_members_and_bind_the_lock_and_metadata() -> Result<()> {
        let (config, _, _) = xudt_fixture()?;
        let profile = Profile::read(&config)?;
        let key0 = account::key(PHRASE, 0)?;
        let key1 = account::key(PHRASE, 1)?;
        let key2 = account::key(PHRASE, 2)?;
        let member = |key| account::ckb_address(&profile.ckb.hrp, &account::ckb_lock(account::arguments(key)));
        let recipient = member(&key2)?;
        let unlock = 1_900_000_000;
        let definition = json!({"format": POLICY_FORMAT, "genesis": config["ckb"]["genesis"], "name": "Shared fund",
            "members": [member(&key1)?, member(&key0)?], "threshold": 2, "unlock_at": unlock});
        let space = policy(&json!({"profile": config, "definition": definition}))?;
        let lock: Script = JsonScript::deserialize(&space["lock"])?.into();
        assert_eq!(lock.args().raw_data().len(), 28);
        let output = CellOutput::new_builder().lock(lock).capacity(30_000_000_000u64).build();
        let origin = TransactionBuilder::default()
            .input(CkbInput::new_builder().previous_output(point(50)).build())
            .output(output.clone())
            .output_data(Bytes::new().pack())
            .build();
        let points = OutPoint::new(origin.hash(), 0);
        let composed = compose(json!({"profile": config, "definition": definition, "title": "Pay supplier",
            "recipient": recipient, "amount": "155", "fee": "0.01", "approval_deadline": unlock + 3600,
            "cells": [{"out_point": JsonPoint::from(points), "output": JsonOutput::from(output), "output_data": "0x"}]}))?;
        let mut packet = composed["packet"].clone();
        packet["origins"] = json!([JsonTx::from(origin.data())]);
        let body = |packet: Value| json!({"profile": config, "packet": packet});
        let unsigned = inspect(&body(packet.clone()))?;
        assert_eq!(unsigned["summary"]["amount"], "15500000000");
        assert_eq!(unsigned["summary"]["change"], "14499000000");
        assert_eq!(unsigned["summary"]["fee"], "1000000");
        assert_eq!(unsigned["summary"]["approved"], 0);
        assert!(approve(&body(packet.clone()), &key2).is_err());

        let first = approve(&body(packet.clone()), &key0)?;
        let second = approve(&body(packet.clone()), &key1)?;
        assert_eq!(first["summary"]["approved"], 1);
        assert!(finalize(&body(first["packet"].clone())).is_err());
        let merged = merge(&json!({"profile": config, "packet": first["packet"], "other": second["packet"]}))?;
        assert_eq!(merged["summary"]["approved"], 2);
        let signed = finalize(&body(merged["packet"].clone()))?;
        let packed: ckb_types::packed::Transaction = JsonTx::deserialize(&signed["transaction"])?.into();
        let tx = packed.into_view();
        assert_eq!(hex(tx.hash().as_slice()), unsigned["summary"]["tx_id"]);
        assert_eq!(u64::from(tx.inputs().get(0).unwrap().since()), ABSOLUTE_TIMESTAMP | unlock);
        let witness = WitnessArgs::from_slice(&tx.witnesses().get(0).unwrap().raw_data())?;
        assert_eq!(witness.lock().to_opt().unwrap().len(), 4 + 2 * 20 + 2 * 65);

        let mut discovery = json!({"profile": config, "transaction": signed["transaction"],
            "tx_id": unsigned["summary"]["tx_id"]});
        add_ckb_inclusion(&mut discovery, &tx);
        assert_eq!(discover_spend(&discovery)?["origins"], json!([hex(origin.hash().as_slice())]));
        discovery["origins"] = packet["origins"].clone();
        let identified = discover_spend(&discovery)?["spaces"][0].clone();
        assert_eq!(identified["id"], space["id"]);
        assert_eq!(identified["address"], space["address"]);
        assert_eq!(identified["definition"]["members"], space["definition"]["members"]);
        assert_eq!(identified["definition"]["threshold"], 2);
        assert_eq!(identified["definition"]["unlock_at"], unlock);

        let mut swapped_witness = discovery.clone();
        swapped_witness["transaction"]["witnesses"][0] = json!("0x");
        assert!(discover_spend(&swapped_witness).is_err());
        discovery["origins"][0]["outputs"][0]["capacity"] = json!("0xfeed");
        assert!(discover_spend(&discovery).is_err());

        let mut edited = first["packet"].clone();
        edited["title"] = json!("Other supplier");
        assert!(inspect(&body(edited)).is_err());
        let mut false_origin = packet.clone();
        false_origin["origins"][0]["outputs"][0]["capacity"] = json!("0xfeed");
        assert!(inspect(&body(false_origin)).unwrap_err().to_string().contains("origin does not match"));
        let mut foreign = config.clone();
        foreign["ckb"]["genesis"] = json!(hex(&[31; 32]));
        assert!(request("space_inspect", json!({"profile": foreign, "packet": packet}), &[]).is_err());
        let mut forged = second["packet"].clone();
        forged["approvals"][0] = json!(hex(&[0; 65]));
        assert!(inspect(&body(forged)).is_err());
        Ok(())
    }

    #[test]
    fn treasury_token_review_conserves_units_and_returns_both_kinds_of_change() -> Result<()> {
        let (config, _, ty) = xudt_fixture()?;
        let profile = Profile::read(&config)?;
        let member = |index| {
            let key = account::key(PHRASE, index)?;
            account::ckb_address(&profile.ckb.hrp, &account::ckb_lock(account::arguments(&key)))
        };
        let unlock = 1_900_000_000;
        let definition = json!({"format": POLICY_FORMAT, "genesis": config["ckb"]["genesis"], "name": "Studio treasury",
            "members": [member(0)?, member(1)?], "threshold": 2, "unlock_at": unlock});
        let policy_view = policy(&json!({"profile": config, "definition": definition}))?;
        let lock: Script = JsonScript::deserialize(&policy_view["lock"])?.into();
        let outputs =
            [xudt::ckb_output(lock.clone(), Some(ty.clone()), 15_000_000_000), xudt::ckb_output(lock, None, 40_000_000_000)];
        let amounts = [Bytes::copy_from_slice(&25000u128.to_le_bytes()), Bytes::new()];
        let origin = TransactionBuilder::default()
            .input(CkbInput::new_builder().previous_output(point(50)).build())
            .set_outputs(outputs.to_vec())
            .set_outputs_data(amounts.iter().map(|data| data.pack()).collect())
            .build();
        let cells: Vec<_> = outputs
            .iter()
            .zip(&amounts)
            .enumerate()
            .map(|(index, (output, data))| {
                json!({
                    "out_point": JsonPoint::from(OutPoint::new(origin.hash(), index as u32)),
                    "output": JsonOutput::from(output.clone()), "output_data": hex(data),
                })
            })
            .collect();
        let available = balance(&json!({"profile": config, "definition": definition, "cells": cells}))?;
        assert_eq!(available["capacity"], "40000000000");
        assert_eq!(available["assets"][0]["amount"], "25000");
        let asset_id = hex(ty.calc_script_hash().as_slice());
        let recipient = member(2)?;
        let draft =
            compose(json!({"profile": config, "definition": definition, "title": "Studio payment", "recipient": recipient,
            "cells": cells, "amount": "0", "fee": "0.01", "approval_deadline": unlock + 3600,
            "asset": {"kind": "token", "id": asset_id, "amount": "125.25"}}))?;
        let mut packet = draft["packet"].clone();
        packet["origins"] = json!([JsonTx::from(origin.data())]);
        let body = |packet: Value| json!({"profile": config, "packet": packet});
        let exact = inspect(&body(packet.clone()))?;
        let asset = &exact["summary"]["asset"];
        assert_eq!(asset["id"], asset_id);
        assert_eq!(asset["amount"], "12525");
        assert_eq!(asset["change"], "12475");
        assert_eq!(exact["summary"]["fee"], "1000000");
        assert_eq!(packet["transaction"]["outputs"][1]["lock"], policy_view["lock"]);
        assert_eq!(packet["transaction"]["outputs"][2]["lock"], policy_view["lock"]);

        let mut smaller_change = packet.clone();
        smaller_change["transaction"]["outputs_data"][1] = json!(hex(&12474u128.to_le_bytes()));
        assert!(inspect(&body(smaller_change)).unwrap_err().to_string().contains("in full"));
        let mut diverted_change = packet.clone();
        diverted_change["transaction"]["outputs"][1]["lock"] = packet["transaction"]["outputs"][0]["lock"].clone();
        assert!(inspect(&body(diverted_change)).unwrap_err().to_string().contains("return to the space"));
        let mut extra_dependency = packet.clone();
        extra_dependency["transaction"]["cell_deps"].as_array_mut().unwrap().reverse();
        assert!(inspect(&body(extra_dependency)).unwrap_err().to_string().contains("dependencies"));

        let first = approve(&body(packet.clone()), &account::key(PHRASE, 0)?)?;
        let signed = approve(&body(first["packet"].clone()), &account::key(PHRASE, 1)?)?;
        let finalized = finalize(&body(signed["packet"].clone()))?;
        assert_eq!(finalized["summary"]["asset"], *asset);
        let tx: ckb_types::packed::Transaction = JsonTx::deserialize(&finalized["transaction"])?.into();
        assert!(tx.raw().inputs().into_iter().all(|input| u64::from(input.since()) == ABSOLUTE_TIMESTAMP | unlock));
        let mut altered = signed["packet"].clone();
        altered["transaction"]["outputs_data"][0] = json!(hex(&12524u128.to_le_bytes()));
        altered["transaction"]["outputs_data"][1] = json!(hex(&12476u128.to_le_bytes()));
        assert!(finalize(&body(altered)).is_err());
        Ok(())
    }

    #[test]
    fn council_ballots_bind_the_decision_and_rotation_keeps_the_original_treasury() -> Result<()> {
        let (config, _, ty) = xudt_fixture()?;
        let profile = Profile::read(&config)?;
        let keys = (0..3).map(|index| account::key(PHRASE, index)).collect::<Result<Vec<_>>>()?;
        let members = keys
            .iter()
            .map(|key| account::ckb_address(&profile.ckb.hrp, &account::ckb_lock(account::arguments(key))))
            .collect::<Result<Vec<_>>>()?;
        let definition = json!({"format": POLICY_FORMAT, "genesis": config["ckb"]["genesis"], "name": "Studio council",
            "members": members, "threshold": 2, "unlock_at": 0, "council": hex(&[31; 32])});
        let view = policy(&json!({"profile": config, "definition": definition}))?;
        let mut distinct = definition.clone();
        distinct["council"] = json!(hex(&[32; 32]));
        let different = policy(&json!({"profile": config, "definition": distinct}))?;
        assert_ne!(view["address"], different["address"]);
        assert_eq!(view["definition"]["members"], different["definition"]["members"]);
        let lock: Script = JsonScript::deserialize(&view["lock"])?.into();
        let outputs =
            [xudt::ckb_output(lock.clone(), None, 50_000_000_000), xudt::ckb_output(lock, Some(ty.clone()), 15_000_000_000)];
        let data = [Bytes::new(), Bytes::copy_from_slice(&250u128.to_le_bytes())];
        let origin = TransactionBuilder::default()
            .input(CkbInput::new_builder().previous_output(point(50)).build())
            .set_outputs(outputs.to_vec())
            .set_outputs_data(data.iter().map(|data| data.pack()).collect())
            .build();
        let cells: Vec<_> = outputs
            .iter()
            .zip(&data)
            .enumerate()
            .map(|(index, (output, data))| {
                json!({
                    "out_point": JsonPoint::from(OutPoint::new(origin.hash(), index as u32)),
                    "output": JsonOutput::from(output.clone()), "output_data": hex(data),
                })
            })
            .collect();
        let prepare = |motion: Value| -> Result<Value> {
            let mut draft = compose(json!({"profile": config, "definition": definition, "cells": cells,
                "title": "Spring exhibition", "fee": "0.01", "approval_deadline": 1_900_000_000, "motion": motion}))?["packet"]
                .clone();
            draft["origins"] = json!([JsonTx::from(origin.data())]);
            Ok(draft)
        };
        let body = |packet: Value| json!({"profile": config, "packet": packet});
        let resolution = prepare(json!({"kind": "resolution", "details": "Open the studio"}))?;
        let abstention = ballot(&json!({"profile": config, "packet": resolution, "choice": "abstain"}), &keys[2])?;
        assert_eq!(abstention["summary"]["approved"], 0);
        assert_eq!(abstention["summary"]["motion"]["plain_capacity"], "49999000000");
        assert_eq!(abstention["summary"]["inputs"].as_array().unwrap().len(), 1);
        assert!(approve(&body(abstention["packet"].clone()), &keys[2]).is_err());
        let mut mistaken_seal = resolution.clone();
        mistaken_seal["approvals"] = json!([abstention["packet"]["ballots"][0]["signature"]]);
        assert!(inspect(&body(mistaken_seal)).is_err());
        let other = ballot(&json!({"profile": config, "packet": resolution, "choice": "against"}), &keys[2])?;
        assert!(merge(&json!({"profile": config, "packet": abstention["packet"], "other": other["packet"]})).is_err());
        let mut edited = abstention["packet"].clone();
        edited["motion"]["details"] = json!("Close the studio");
        assert!(inspect(&body(edited)).is_err());

        let mut next = distinct;
        next["threshold"] = json!(1);
        next["members"] = json!([members[1]]);
        let proposed = prepare(json!({"kind": "policy", "details": "Appoint the new committee", "next": next}))?;
        let first = approve(&body(proposed.clone()), &keys[0])?;
        assert!(finalize(&body(first["packet"].clone())).is_err());
        let second = approve(&body(first["packet"].clone()), &keys[1])?;
        let signed = finalize(&body(second["packet"].clone()))?;
        let moved = &signed["summary"]["motion"];
        assert_eq!(moved["successor"]["definition"]["threshold"], 1);
        assert_eq!(moved["assets"][0]["amount"], "250");
        assert_eq!(moved["carried_capacity"], "15000000000");
        let mut wrong = proposed.clone();
        wrong["transaction"]["outputs_data"][1] = json!(hex(&249u128.to_le_bytes()));
        assert!(inspect(&body(wrong)).unwrap_err().to_string().contains("preserve"));
        let mut stolen = proposed;
        stolen["transaction"]["outputs"][1]["lock"] = view["lock"].clone();
        assert!(inspect(&body(stolen)).unwrap_err().to_string().contains("preserve"));
        Ok(())
    }
}
