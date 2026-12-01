//! Native STEM threshold vault proposals.

use bech32::{Bech32m, Hrp, primitives::decode::CheckedHrpstring};
use serde::Serialize;
use stem_ledger::Since;

use super::spaces::council::{Ballot, Choice};
use super::*;

pub(super) mod assets;
mod council;

#[path = "../../../../contracts/src/shared_vault_wire.rs"]
#[allow(dead_code)]
mod wire;

const DEFINITION: &str = "stem-native-space-1";
const PROPOSAL: &str = "stem-native-space-proposal-1";
const MAX_INPUTS: usize = 16;
const MAX_UNIX_TIME: u64 = 253_402_300_799;
const ADDRESS_VERSION: u8 = 1;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Deployment {
    #[serde(deserialize_with = "hash")]
    code_hash: Byte32,
    dep: JsonPoint,
    max_threshold: u8,
}

impl Deployment {
    pub(super) fn validate(&self, stem: &Stem) -> Result<()> {
        AssetProgram { code_hash: self.code_hash.clone(), dep: self.dep.clone() }.validate(stem)?;
        ensure!((1..=wire::MAX_MEMBERS).contains(&usize::from(self.max_threshold)), "Invalid STEM vault approval limit");
        Ok(())
    }
}

pub(crate) fn native_definition(value: &Value) -> bool {
    value["format"] == DEFINITION
}

pub(crate) fn native_proposal(value: &Value) -> bool {
    value["format"] == PROPOSAL
}

fn scope(profile: &Profile, program: &Deployment) -> [u8; 32] {
    blake2b_256(
        [
            b"Stem shared vault address\0".as_slice(),
            profile.stem.network.as_slice(),
            profile.stem.genesis.as_slice(),
            program.code_hash.as_slice(),
        ]
        .concat(),
    )
}

fn address(scope: &[u8; 32], policy: &[u8; 32]) -> Result<String> {
    Ok(bech32::encode::<Bech32m>(Hrp::parse("stem")?, &[&[ADDRESS_VERSION], &scope[..], &policy[..]].concat())?)
}

pub(crate) fn recipient(profile: &Profile, text: &str) -> Result<(Script, String)> {
    ensure!(text.len() <= 128, "Invalid STEM address length");
    if text.len() <= 100 {
        let owner = account::parse_stem(&profile.stem.network, text)?;
        return Ok((account::stem_lock(&profile.stem.lock_code, owner), account::stem_address(&profile.stem.network, owner)?));
    }
    if let Some(address) = super::governance::recipient(profile, text)? {
        return Ok(address);
    }
    let program = profile.shared_vault.as_ref().context("This profile has no STEM shared-vault deployment")?;
    let payload = CheckedHrpstring::new::<Bech32m>(text).context("Invalid STEM vault address checksum")?;
    let raw: Vec<_> = payload.byte_iter().collect();
    let domain = scope(profile, program);
    ensure!(
        payload.hrp() == Hrp::parse("stem")? && raw.len() == 65 && raw[0] == ADDRESS_VERSION && raw[1..33] == domain,
        "STEM vault address belongs to a different network or deployment"
    );
    let policy: &[u8; 32] = raw[33..].try_into()?;
    ensure!(*policy != [0; 32], "Invalid STEM vault lock");
    Ok((account::script(&program.code_hash, ScriptHashType::Data, policy), address(&domain, policy)?))
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Definition {
    format: String,
    genesis: H256,
    network: H256,
    program: H256,
    namespace: H256,
    name: String,
    members: Vec<String>,
    threshold: u8,
    unlock_at: u64,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    council: bool,
}

struct Policy {
    definition: Definition,
    keys: Vec<[u8; 20]>,
    encoded: Vec<u8>,
    lock: Script,
    dep: OutPoint,
    address: String,
}

impl Policy {
    fn read(profile: &Profile, mut definition: Definition) -> Result<Self> {
        let program = profile.shared_vault.as_ref().context("This profile has no STEM shared-vault deployment")?;
        ensure!(
            definition.format == DEFINITION
                && definition.genesis.as_bytes() == profile.stem.genesis.as_slice()
                && definition.network.as_bytes() == profile.stem.network.as_slice()
                && definition.program.as_bytes() == program.code_hash.as_slice(),
            "This vault belongs to a different STEM network or deployment"
        );
        definition.name = super::spaces::label(&definition.name, 60)?;
        ensure!(
            definition.threshold <= program.max_threshold,
            "This network supports up to {} vault approvals",
            program.max_threshold
        );
        ensure!((1..=wire::MAX_MEMBERS).contains(&definition.members.len()), "Choose one to {} signers", wire::MAX_MEMBERS);
        let mut keys = definition
            .members
            .iter()
            .map(|member| account::parse_stem(&profile.stem.network, member.trim()))
            .collect::<Result<Vec<_>>>()?;
        keys.sort_unstable();
        ensure!(definition.unlock_at <= MAX_UNIX_TIME, "Invalid unlock date");
        let domain = scope(profile, program);
        let mut namespace: [u8; 32] = definition.namespace.as_bytes().try_into()?;
        if definition.council {
            ensure!(namespace != [0; 32], "Invalid council namespace");
            namespace = blake2b_256([b"STEM council namespace\0".as_slice(), &namespace].concat());
        }
        let mut encoded = [0; wire::MAX_POLICY];
        let count = wire::write_policy(&mut encoded, &domain, &namespace, definition.threshold, definition.unlock_at * 1000, &keys)
            .context("Choose distinct STEM signers and a valid approval threshold")?;
        definition.members = keys.iter().map(|key| account::stem_address(&profile.stem.network, *key)).collect::<Result<_>>()?;
        let encoded = encoded[..count].to_vec();
        let lock_args = blake2b_256(&encoded);
        let lock = account::script(&program.code_hash, ScriptHashType::Data, &lock_args);
        Ok(Self { definition, keys, encoded, lock, dep: program.dep.clone().into(), address: address(&domain, &lock_args)? })
    }

    fn view(&self) -> Value {
        let id = hex(self.lock.calc_script_hash().as_slice());
        json!({ "id": id, "address": self.address, "definition": self.definition, "lock_hash": id,
            "dependency": JsonPoint::from(self.dep.clone()) })
    }

    fn records(&self, cells: &[String], allow_asset: bool) -> Result<Vec<assets::Row>> {
        let mut seen = HashSet::new();
        ensure!(cells.len() <= MAX_WALLET_CELLS, "Too many STEM wallet Cells");
        cells
            .iter()
            .map(|raw| {
                let (point, record) = record::decode_cell(&unhex(raw)?)?;
                ensure!(
                    seen.insert(point.clone())
                        && record.cell.lock() == self.lock
                        && (allow_asset || (record.cell.type_scripts().len() == 0 && record.cell.data().is_empty())),
                    "Invalid or unrelated vault input"
                );
                Ok((raw.clone(), point, record.cell))
            })
            .collect()
    }
}

pub(crate) fn policy(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    Ok(Policy::read(&profile, Definition::deserialize(&body["definition"])?)?.view())
}

// The spending execution proves the input OutPoints and the exact witnesses.
// Each OutPoint binds its origin's raw transaction and the indexed output Lock.
pub(crate) fn discover_spend(profile: &Profile, spend: &Transaction, supplied: &Value) -> Result<Value> {
    let program = profile.shared_vault.as_ref().context("This profile has no Stem shared-vault deployment")?;
    let domain = scope(profile, program);
    let points = spend.inputs().map(|input| input.previous_output).collect::<Vec<_>>();
    ensure!(!spend.has_lineage_command() && (1..=MAX_INPUTS).contains(&points.len()), "Unsupported Stem vault spend inputs");
    let mut candidates = BTreeMap::<Script, Policy>::new();
    for witness in spend.witnesses() {
        let Some(revealed) = wire::Policy::decode(&witness.proof_data) else { continue };
        if revealed.bytes[14..46] != domain || revealed.threshold > usize::from(program.max_threshold)
            || revealed.unlock_ms % 1000 != 0 || revealed.unlock_ms / 1000 > MAX_UNIX_TIME
            || witness.seal.len() != revealed.threshold * wire::SEAL_BYTES
        {
            continue;
        }
        let hash = hex(&blake2b_256(revealed.bytes));
        let candidate = match council::disclosed_definition(spend, witness.group_index, profile, revealed.bytes) {
            Some(mut council) => {
                council.definition.name = format!("Council {}", &hash[2..10]);
                council
            }
            None => Policy::read(profile, Definition {
                format: DEFINITION.to_owned(),
                genesis: profile.stem.genesis.unpack(),
                network: profile.stem.network.unpack(),
                program: program.code_hash.unpack(),
                namespace: H256::from_slice(&revealed.bytes[46..78])?,
                name: format!("Vault {}", &hash[2..10]),
                members: revealed.members.iter().map(|key| account::stem_address(&profile.stem.network, *key))
                    .collect::<Result<_>>()?,
                threshold: revealed.threshold as u8,
                unlock_at: revealed.unlock_ms / 1000,
                council: false,
            })?,
        };
        if candidate.encoded == revealed.bytes {
            candidates.entry(candidate.lock.clone()).and_modify(|prior| {
                if candidate.definition.council {
                    prior.definition = candidate.definition.clone();
                }
            }).or_insert(candidate);
        }
    }
    ensure!(!candidates.is_empty(), "No supported vault rules were disclosed");
    let ids = points.iter().map(OutPoint::tx_hash).collect::<std::collections::BTreeSet<_>>();
    let mut verified = BTreeMap::new();
    if !supplied.is_null() {
        let supplied = supplied.as_array().context("Invalid Stem vault origins")?;
        ensure!(supplied.len() <= ids.len(), "Too many Stem vault origins");
        for raw in supplied {
            let bytes = unhex(raw.as_str().context("Missing Stem vault input transaction")?)?;
            let tx = Transaction::from_slice(&bytes)?;
            let id = tx.id(&profile.stem.network);
            ensure!(ids.contains(&id) && !verified.contains_key(&id), "Vault input transaction differs from the certified OutPoint");
            verified.insert(id, tx);
        }
    }
    let mut found = BTreeMap::new();
    for point in points {
        let Some(origin) = verified.get(&point.tx_hash()) else { continue };
        // Conditional Lineage outputs are materialized during execution, outside the raw output list.
        if origin.has_lineage_command() {
            continue;
        }
        let index: u32 = point.index().unpack();
        let output = origin.outputs().nth(index as usize).context("Vault input output is missing")?;
        if let Some(policy) = candidates.get(&output.lock()) {
            found.insert(policy.lock.calc_script_hash(), policy.view());
        }
    }
    Ok(json!({"origins": ids.iter().map(|id| hex(id.as_slice())).collect::<Vec<_>>(),
        "spaces": found.values().collect::<Vec<_>>(), "candidate_count": candidates.len()}))
}

pub(crate) fn balance(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let policy = Policy::read(&profile, Definition::deserialize(&body["definition"])?)?;
    code_cell(body["code"].as_str(), &policy.dep, &profile.shared_vault.as_ref().unwrap().code_hash)?;
    let rows = Vec::<String>::deserialize(&body["cells"])?;
    let capacity = total(policy.records(&rows, false)?.iter().map(|(_, _, cell)| cell.capacity()))?;
    Ok(json!({ "capacity": capacity.to_string(), "assets": assets::balances(&profile, &policy.lock, body)? }))
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Packet {
    format: String,
    space: Definition,
    title: String,
    recipient: String,
    amount: String,
    fee: String,
    approval_deadline: u64,
    bond_per_byte: u64,
    state_overhead: u64,
    cells: Vec<String>,
    code: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    asset: Option<assets::Asset>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    motion: Option<council::Motion>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    from_height: Option<u64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    treasury_dependencies: Vec<String>,
    approvals: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    ballots: Vec<Ballot>,
}

impl Packet {
    fn capacities(&self) -> CapacityPolicy {
        CapacityPolicy { bond_per_byte: self.bond_per_byte, state_overhead: self.state_overhead }
    }

    fn proof(&self, policy: &Policy, display_commitment: Option<[u8; 32]>) -> Result<Bytes> {
        let mut metadata = serde_json::to_vec(&(
            PROPOSAL,
            &self.space.name,
            &self.title,
            self.approval_deadline,
            self.bond_per_byte,
            self.state_overhead,
        ))?;
        if let Some(commitment) = display_commitment {
            metadata.extend(commitment);
        }
        if self.motion.is_some() {
            metadata = blake2b_256(metadata).to_vec();
        }
        ensure!(metadata.len() <= wire::MAX_METADATA, "Proposal title requires too many bytes");
        Ok([policy.encoded.as_slice(), &metadata].concat().into())
    }
}

pub(crate) fn compose(body: Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let policy = Policy::read(&profile, Definition::deserialize(&body["definition"])?)?;
    let mut motion = Option::<council::Motion>::deserialize(&body["motion"])?;
    ensure!(policy.definition.council == motion.is_some(), "A council proposal requires a motion");
    let successor = motion.as_mut().map(|motion| motion.read(&profile, &policy)).transpose()?.flatten();
    let is_treasury = motion.as_ref().is_some_and(council::Motion::treasury);
    let (recipient_lock, recipient) = if is_treasury {
        let destination = successor.as_ref().unwrap_or(&policy);
        (destination.lock.clone(), destination.address.clone())
    } else {
        recipient(&profile, body["recipient"].as_str().context("Enter the recipient address")?.trim())?
    };
    let fee = amount(body["fee"].as_str().context("Enter the fee")?)?;
    let mut packet = Packet {
        format: PROPOSAL.into(),
        space: policy.definition.clone(),
        title: body["title"].as_str().context("Enter the proposal title")?.to_owned(),
        recipient,
        amount: String::new(),
        fee: fee.to_string(),
        approval_deadline: u64::deserialize(&body["approval_deadline"])?,
        bond_per_byte: u64::deserialize(&body["bond_per_byte"])?,
        state_overhead: u64::deserialize(&body["state_overhead"])?,
        cells: Vec::new(),
        code: String::deserialize(&body["code"])?,
        asset: None,
        motion,
        from_height: Option::<u64>::deserialize(&body["from_height"])?,
        treasury_dependencies: Vec::new(),
        approvals: Vec::new(),
        ballots: Vec::new(),
    };
    let candidates = policy.records(&Vec::<String>::deserialize(&body["cells"])?, successor.is_some())?;
    let (send, mut selected) = if is_treasury {
        ensure!(body["asset"].is_null(), "Choose either a treasury decision or an asset payout");
        if let Some(successor) = successor {
            ensure!((1..=MAX_INPUTS).contains(&candidates.len()), "A rule change can migrate up to {MAX_INPUTS} live Cells");
            let material = Vec::<String>::deserialize(&body["treasury_dependencies"])?;
            let migration = assets::migrate(&profile, &candidates, &successor.lock, &material)?;
            packet.treasury_dependencies = migration.dependencies.into_iter().map(|row| row.0).collect();
            (0, candidates)
        } else {
            let minimum = packet.capacities().bond(plain_stem(0, policy.lock.clone())?.as_slice().len())?;
            let (selected, _) = select(candidates, |(_, _, cell)| cell.capacity(), total([minimum, fee])?, 0)?;
            (0, selected)
        }
    } else if body["asset"].is_null() {
        let send = amount(body["amount"].as_str().context("Enter the amount")?)?;
        packet.capacities().verify(&plain_stem(send, recipient_lock)?)?;
        let minimum = packet.capacities().bond(plain_stem(0, policy.lock.clone())?.as_slice().len())?;
        let (selected, _) = select(candidates, |(_, _, cell)| cell.capacity(), total([send, fee])?, minimum)?;
        (send, selected)
    } else {
        let (asset, send, selected) = assets::Request::deserialize(&body["asset"])?.select(
            &profile,
            &body,
            &policy,
            &recipient_lock,
            candidates,
            packet.capacities(),
            fee,
        )?;
        packet.asset = Some(asset);
        (send, selected)
    };
    if is_treasury {
        selected.sort_unstable_by(|left, right| left.1.cmp(&right.1));
    }
    packet.amount = send.to_string();
    ensure!(selected.len() <= MAX_INPUTS, "A STEM vault proposal can spend up to {MAX_INPUTS} inputs");
    packet.cells = selected.into_iter().map(|(raw, _, _)| raw).collect();
    Ok(Verified::read(&profile, packet)?.view())
}

struct Verified {
    policy: Policy,
    packet: Packet,
    tx: Transaction,
    id: String,
    digest: [u8; 32],
    seals: BTreeMap<u8, [u8; 65]>,
    ballots: BTreeMap<u8, Ballot>,
    points: Vec<JsonPoint>,
    change: u64,
    asset: Option<Value>,
    motion: Option<Value>,
    amount: u64,
}

impl Verified {
    fn read(profile: &Profile, mut packet: Packet) -> Result<Self> {
        let policy = Policy::read(profile, packet.space.clone())?;
        packet.space = policy.definition.clone();
        packet.title = super::spaces::label(&packet.title, 80)?;
        ensure!(
            packet.format == PROPOSAL
                && packet.approval_deadline > packet.space.unlock_at
                && packet.approval_deadline <= MAX_UNIX_TIME,
            "Invalid STEM space proposal or approval deadline"
        );
        ensure!((1..=MAX_INPUTS).contains(&packet.cells.len()), "Invalid number of STEM vault inputs");
        ensure!(packet.motion.is_some() == policy.definition.council, "This proposal's council scope differs from the vault");
        ensure!(
            if policy.definition.council {
                packet.from_height.is_some_and(|height| height > 0)
            } else {
                packet.from_height.is_none()
            },
            "Invalid council creation height"
        );
        let destination = packet.motion.as_mut().map(|motion| motion.read(profile, &policy)).transpose()?.flatten();
        let is_treasury = packet.motion.as_ref().is_some_and(council::Motion::treasury);
        ensure!(destination.is_some() || packet.treasury_dependencies.is_empty(), "Unexpected treasury dependencies");
        let rows = policy.records(&packet.cells, packet.asset.is_some() || destination.is_some())?;
        let code_hash = &profile.shared_vault.as_ref().unwrap().code_hash;
        let code = code_cell(Some(&packet.code), &policy.dep, code_hash)?;
        let (recipient_lock, canonical) = recipient(profile, &packet.recipient)?;
        packet.recipient = canonical;
        let value: u64 = packet.amount.parse()?;
        let fee: u64 = packet.fee.parse()?;
        ensure!(
            fee > 0 && if is_treasury { value == 0 && packet.asset.is_none() } else { value > 0 },
            "Invalid proposal amount or network fee"
        );
        packet.amount = value.to_string();
        packet.fee = fee.to_string();
        let capacities = packet.capacities();
        let mut dependencies = vec![(policy.dep.clone(), code)];
        let mut motion = packet.motion.as_ref().map(council::Motion::summary);
        let mut approved_amount = value;
        let (outputs, change, asset, display_commitment) = if is_treasury {
            let new_policy = destination.as_ref().unwrap_or(&policy);
            ensure!(recipient_lock == new_policy.lock, "Treasury destination differs from the reviewed council");
            let capacity = total(rows.iter().filter(|row| assets::plain(&row.2)).map(|row| row.2.capacity()))?;
            let retained = capacity.checked_sub(fee).context("Plain council capacity must cover the network fee")?;
            let mut outputs = vec![plain_stem(retained, new_policy.lock.clone())?];
            let summary = motion.as_mut().unwrap();
            let mut carried = 0;
            summary["assets"] = json!([]);
            summary["successor"] = json!(destination.as_ref().map(Policy::view));
            if destination.is_some() {
                let migration = assets::migrate(profile, &rows, &new_policy.lock, &packet.treasury_dependencies)?;
                ensure!(
                    migration.dependencies.len() == packet.treasury_dependencies.len(),
                    "Unexpected unused treasury dependency"
                );
                packet.treasury_dependencies = migration.dependencies.iter().map(|(raw, _, _)| raw.clone()).collect();
                summary["dependencies"] =
                    json!(migration.dependencies.iter().map(|(_, point, _)| JsonPoint::from(point.clone())).collect::<Vec<_>>());
                dependencies.extend(migration.dependencies.into_iter().map(|(_, point, cell)| (point, cell)));
                summary["assets"] = json!(migration.assets);
                carried = migration.carried;
                outputs.extend(migration.outputs);
            }
            summary["plain_capacity"] = json!(retained.to_string());
            summary["carried_capacity"] = json!(carried.to_string());
            approved_amount = total([retained, carried])?;
            let commitment = blake2b_256(serde_json::to_vec(summary)?);
            (outputs, 0, None, Some(commitment))
        } else if let Some(asset) = &mut packet.asset {
            let payment = asset.payment(profile, &policy, recipient_lock, &rows, capacities, value, fee)?;
            let mut summary = payment.summary;
            summary["dependency"] = json!(JsonPoint::from(payment.dependencies[0].0.clone()));
            if let Some((point, _)) = payment.dependencies.get(1) {
                summary["reference"] = json!(JsonPoint::from(point.clone()));
            }
            dependencies.extend(payment.dependencies);
            (payment.outputs, payment.change, Some(summary), payment.display_commitment)
        } else {
            let funded = total(rows.iter().map(|(_, _, cell)| cell.capacity()))?;
            let change = funded.checked_sub(total([value, fee])?).context("STEM vault inputs do not cover the amount and fee")?;
            let mut outputs = vec![plain_stem(value, recipient_lock)?];
            if change != 0 {
                outputs.push(plain_stem(change, policy.lock.clone())?);
            }
            (outputs, change, None, None)
        };
        for output in &outputs {
            packet.capacities().verify(output)?;
        }
        let points = rows.iter().map(|(_, point, _)| JsonPoint::from(point.clone())).collect();
        let since = (packet.space.unlock_at != 0).then(|| Since::AbsoluteTime(packet.space.unlock_at * 1000));
        let inputs = rows.iter().map(|(_, point, _)| CellInput::new(point.clone(), since)).collect();
        let deps = dependencies
            .iter()
            .map(|(point, _)| CellDep::new_builder().out_point(point.clone()).dep_type(DepType::Code).build())
            .collect();
        let proof = packet.proof(&policy, display_commitment)?;
        let tx = Transaction::new(deps, vec![], inputs, outputs, vec![])?;
        let tx = if let Some(motion) = &packet.motion { tx.with_messages(vec![motion.action(&packet)?])? } else { tx };
        let tx = tx.with_witnesses(vec![GroupWitness { group_index: 0, proof_data: proof, seal: Bytes::new() }])?;
        let mut context: BTreeMap<_, _> = rows.into_iter().map(|(_, point, cell)| (point, cell)).collect();
        for (point, cell) in dependencies {
            ensure!(context.insert(point, cell).is_none(), "Duplicate vault input or dependency");
        }
        let digest = tx
            .signing_digest(
                &profile.stem.network,
                0,
                &policy.lock,
                |point| context.get(point).cloned().context("STEM vault signing context is incomplete"),
                |_| anyhow::bail!("Unexpected Header Dep"),
            )?
            .unpack();
        let id = hex(tx.id(&profile.stem.network).as_slice());
        let mut seals = BTreeMap::new();
        ensure!(packet.approvals.len() <= policy.keys.len(), "Too many approvals");
        for approval in &packet.approvals {
            let (signature, signer) = super::spaces::read_signature(digest, approval)?;
            let index = policy.keys.binary_search(&signer).ok().context("An approval does not belong to a vault signer")?;
            ensure!(seals.insert(index as u8, signature).is_none(), "Duplicate approval from the same signer");
        }
        ensure!(
            packet.ballots.is_empty() || policy.definition.council && packet.ballots.len() <= policy.keys.len(),
            "Invalid council ballot count"
        );
        let mut ballots = BTreeMap::new();
        for ballot in &packet.ballots {
            let signer = ballot.signer(policy.definition.genesis.as_bytes(), &policy.lock, &digest)?;
            let index = policy.keys.binary_search(&signer).ok().context("A ballot does not belong to a council member")? as u8;
            ensure!(
                !seals.contains_key(&index) && ballots.insert(index, ballot.clone()).is_none(),
                "A member has more than one recorded decision"
            );
        }
        Ok(Self { policy, packet, tx, id, digest, seals, ballots, points, change, asset, motion, amount: approved_amount })
    }

    fn from_body(body: &Value) -> Result<Self> {
        let profile = Profile::read(&body["profile"])?;
        Self::read(&profile, Packet::deserialize(&body["packet"])?)
    }

    fn view(mut self) -> Value {
        self.packet.approvals = self.seals.values().map(|seal| hex(seal)).collect();
        self.packet.ballots = self.ballots.values().cloned().collect();
        let members = self
            .policy
            .definition
            .members
            .iter()
            .enumerate()
            .map(|(index, address)| {
                let mut row = json!({ "address": address, "approved": self.seals.contains_key(&(index as u8)) });
                if let Some(ballot) = self.ballots.get(&(index as u8)) {
                    row["ballot"] = json!(ballot.choice);
                }
                row
            })
            .collect::<Vec<_>>();
        let mut result = json!({ "packet": self.packet, "space": self.policy.view(), "summary": {
            "id": hex(&self.digest), "tx_id": self.id, "title": self.packet.title, "recipient": self.packet.recipient,
            "amount": self.amount.to_string(), "fee": self.packet.fee, "change": self.change.to_string(),
            "members": members, "approved": self.seals.len(), "threshold": self.policy.definition.threshold,
            "ready": self.seals.len() >= usize::from(self.policy.definition.threshold), "unlock_at": self.policy.definition.unlock_at,
            "approval_deadline": self.packet.approval_deadline, "inputs": self.points,
        }});
        if let Some(asset) = self.asset {
            result["summary"]["asset"] = asset;
        }
        if let Some(motion) = self.motion {
            result["summary"]["motion"] = motion;
            result["summary"]["from_height"] = result["packet"]["from_height"].clone();
        }
        result
    }
}

pub(crate) fn inspect(body: &Value) -> Result<Value> {
    Ok(Verified::from_body(body)?.view())
}

pub(crate) fn approve(body: &Value, key: &WalletKey) -> Result<Value> {
    let mut verified = Verified::from_body(body)?;
    let index =
        verified.policy.keys.binary_search(&account::arguments(key)).ok().context("This account is not a vault signer")? as u8;
    ensure!(!verified.ballots.contains_key(&index), "This member already recorded a ballot");
    verified.seals.entry(index).or_insert_with(|| account::sign(key, verified.digest));
    Ok(verified.view())
}

pub(crate) fn ballot(body: &Value, key: &WalletKey) -> Result<Value> {
    let mut verified = Verified::from_body(body)?;
    ensure!(verified.policy.definition.council, "Choose a council proposal");
    let choice = Choice::deserialize(&body["choice"])?;
    let policy = &verified.policy;
    let index = policy.keys.binary_search(&account::arguments(key)).ok().context("This account is not a council member")? as u8;
    ensure!(!verified.seals.contains_key(&index), "This member already approved the proposal");
    let ballot = Ballot::sign(policy.definition.genesis.as_bytes(), &policy.lock, &verified.digest, choice, key);
    ensure!(verified.ballots.entry(index).or_insert(ballot).choice == choice, "This member already recorded a different ballot");
    Ok(verified.view())
}

pub(crate) fn merge(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let mut current = Verified::read(&profile, Packet::deserialize(&body["packet"])?)?;
    let other = Verified::read(&profile, Packet::deserialize(&body["other"])?)?;
    ensure!(current.digest == other.digest, "Approvals are for a different proposal");
    for (signer, signature) in other.seals {
        ensure!(!current.ballots.contains_key(&signer), "A member approved and also recorded a ballot");
        current.seals.entry(signer).or_insert(signature);
    }
    for (signer, ballot) in other.ballots {
        ensure!(!current.seals.contains_key(&signer), "A member approved and also recorded a ballot");
        let choice = ballot.choice;
        ensure!(current.ballots.entry(signer).or_insert(ballot).choice == choice, "A member submitted conflicting ballots");
    }
    Ok(current.view())
}

pub(crate) fn finalize(body: &Value) -> Result<Value> {
    let verified = Verified::from_body(body)?;
    let count = usize::from(verified.policy.definition.threshold);
    ensure!(verified.seals.len() >= count, "More approvals are required");
    let mut witness = verified.tx.witness(0).context("Missing STEM vault witness")?;
    let mut seal = Vec::with_capacity(count * wire::SEAL_BYTES);
    for (index, signature) in verified.seals.iter().take(count) {
        seal.push(*index);
        seal.extend(signature);
    }
    witness.seal = seal.into();
    let signed = hex(verified.tx.with_witnesses(vec![witness])?.as_slice());
    let mut view = verified.view();
    view["transaction"] = json!(signed);
    Ok(view)
}

pub(crate) fn confirm(profile: &Profile, packet: &Value, observed: &Transaction) -> Result<Value> {
    let verified = Verified::read(profile, Packet::deserialize(packet)?)?;
    ensure!(verified.policy.definition.council, "Choose a council proposal");
    let mut witness = observed.witness(0).context("Missing certified council approvals")?;
    ensure!(observed.witnesses().len() == 1, "Unexpected council witnesses");
    let seals = std::mem::take(&mut witness.seal);
    ensure!(
        observed.with_witnesses(vec![witness])?.as_slice() == verified.tx.as_slice(),
        "The certified motion differs from the reviewed council proposal"
    );
    let expected = usize::from(verified.policy.definition.threshold);
    ensure!(seals.len() == expected * wire::SEAL_BYTES, "Invalid number of certified approvals");
    let mut previous = None;
    for seal in seals.chunks_exact(wire::SEAL_BYTES) {
        let index = seal[0];
        ensure!(previous.is_none_or(|previous| previous < index), "Certified approvals are duplicated or out of order");
        let (_, recovered) = super::spaces::read_signature(verified.digest, &hex(&seal[1..]))?;
        ensure!(verified.policy.keys.get(usize::from(index)) == Some(&recovered), "A certified council approval is invalid");
        previous = Some(index);
    }
    Ok(json!({ "id": hex(&verified.digest), "tx_id": verified.id, "motion": verified.motion }))
}

#[cfg(test)]
mod tests {
    use crate::tests::{PHRASE, live, point, profile};

    use super::*;

    #[test]
    fn stem_council_certifies_the_motion_and_migrates_the_exact_mapped_holding() -> Result<()> {
        let (mut config, _, original) = crate::tests::xudt_fixture()?;
        let lock_elf = b"council lock program";
        let lock_dep = point(91);
        config["shared_vault"] =
            json!({"code_hash": hex(&blake2b_256(lock_elf)), "dep": JsonPoint::from(lock_dep.clone()), "max_threshold": 2});
        let profile = Profile::read(&config)?;
        let owner = account::key(PHRASE, 0)?;
        let coauthor = account::key(PHRASE, 1)?;
        let dissenter = account::key(PHRASE, 2)?;
        let member = |key| account::stem_address(&profile.stem.network, account::arguments(key));
        let definition = json!({"format": DEFINITION, "genesis": config["stem"]["genesis"], "network": config["stem"]["network"],
            "program": config["shared_vault"]["code_hash"], "namespace": hex(&[22; 32]), "name": "Studio",
            "members": [member(&owner)?, member(&coauthor)?, member(&dissenter)?], "threshold": 2, "unlock_at": 0, "council": true});
        let policy = Policy::read(&profile, Definition::deserialize(&definition)?)?;
        let mut ordinary = definition.clone();
        ordinary.as_object_mut().unwrap().remove("council");
        assert_ne!(Policy::read(&profile, Definition::deserialize(&ordinary)?)?.lock, policy.lock);
        let mut updated = definition.clone();
        updated["namespace"] = json!(hex(&[23; 32]));
        updated["members"] = json!([member(&coauthor)?]);
        updated["threshold"] = json!(1);
        let next = Policy::read(&profile, Definition::deserialize(&updated)?)?;
        let asset = profile.token(&hex(original.calc_script_hash().as_slice()))?;
        let ty = asset.wrapped();
        let cap = 6_000_000_000;
        let data = Bytes::copy_from_slice(&250_u128.to_le_bytes());
        let row = Cell::new(cap, policy.lock.clone(), vec![ty.clone()], data.clone())?;
        let dep = |point, bytes| -> Result<_> {
            Ok(live(point, &Cell::new(1_000_000_000, policy.lock.clone(), vec![], Bytes::copy_from_slice(bytes))?))
        };
        let placed = live(&point(92), &plain_stem(20_000_000_000, policy.lock.clone())?);
        let held = live(&point(93), &row);
        let mut request = json!({"profile": config, "definition": definition, "title": "Update signers", "fee": "0.01", "amount": "0",
            "approval_deadline": 1850000000, "from_height": 42, "bond_per_byte": 1000000, "state_overhead": 80,
            "code": dep(&lock_dep, lock_elf)?, "cells": [&held, &placed],
            "treasury_dependencies": [dep(&asset.wrapped_dep.clone().into(), b"wrapped program")?],
            "motion": {"kind": "policy", "details": "Appoint a new treasurer.", "next": updated}});
        let prepared = compose(request.clone())?;
        assert_eq!(prepared["summary"]["motion"]["assets"][0]["amount"], "250");
        assert_eq!(prepared["summary"]["motion"]["plain_capacity"], "19999000000");
        let body = |packet: &Value| json!({"profile": config, "packet": packet});
        let first = approve(&body(&prepared["packet"]), &owner)?;
        let against = ballot(&json!({"profile": config, "packet": first["packet"], "choice": "against"}), &dissenter)?;
        assert_eq!(against["summary"]["approved"], 1);
        assert!(finalize(&body(&against["packet"])).is_err());
        assert!(approve(&body(&against["packet"]), &dissenter).is_err());
        let second = approve(&body(&against["packet"]), &coauthor)?;
        let tx = finalize(&body(&second["packet"]))?;
        let tx = Transaction::from_slice(&unhex(tx["transaction"].as_str().unwrap())?)?;
        let outputs = tx.outputs().collect::<Vec<_>>();
        assert_eq!(outputs.len(), 2);
        assert_eq!(outputs[0].lock(), next.lock);
        assert_eq!(outputs[1].as_slice(), Cell::new(cap, next.lock, vec![ty], data)?.as_slice());
        let details = b"Appoint a new treasurer.";
        assert!(tx.messages().next().unwrap().actions[0].data.windows(details.len()).any(|bytes| bytes == details));
        assert_eq!(confirm(&profile, &prepared["packet"], &tx)?["id"], prepared["summary"]["id"]);
        let mut altered = second["packet"].clone();
        altered["motion"]["details"] = json!("Cancel the rule change");
        assert!(confirm(&profile, &altered, &tx).is_err());
        request["motion"] = json!({"kind": "resolution", "details": "Publish the annual report."});
        assert!(compose(request.clone()).is_err());
        request["cells"] = json!([placed]);
        let resolution = compose(request)?;
        assert_eq!(resolution["summary"]["motion"]["assets"], json!([]));
        assert_eq!(resolution["summary"]["motion"]["plain_capacity"], "19999000000");
        Ok(())
    }

    #[test]
    fn portable_stem_vault_binds_deployment_inputs_and_approved_terms() -> Result<()> {
        let mut config = profile();
        let code = b"test shared vault ELF";
        let dep = point(55);
        config["shared_vault"] =
            json!({"code_hash": hex(&blake2b_256(code)), "dep": JsonPoint::from(dep.clone()), "max_threshold": 2});
        let p = Profile::read(&config)?;
        let key0 = account::key(PHRASE, 0)?;
        let key1 = account::key(PHRASE, 1)?;
        let key2 = account::key(PHRASE, 2)?;
        let member = |key| account::stem_address(&p.stem.network, account::arguments(key));
        let unlock = 1_850_000_000;
        let mut definition = json!({"format": DEFINITION, "genesis": config["stem"]["genesis"], "network": config["stem"]["network"],
            "program": config["shared_vault"]["code_hash"], "namespace": hex(&[17; 32]), "name": "Test treasury",
            "members": [member(&key1)?, member(&key0)?], "threshold": 2, "unlock_at": unlock});
        let policy = Policy::read(&p, Definition::deserialize(&definition)?)?;
        assert_eq!(recipient(&p, &policy.address)?.0, policy.lock);
        let mut foreign = config.clone();
        foreign["stem"]["genesis"] = json!(hex(&[20; 32]));
        assert!(recipient(&Profile::read(&foreign)?, &policy.address).is_err());
        definition["threshold"] = json!(3);
        assert!(Policy::read(&p, Definition::deserialize(&definition)?).is_err());
        let cell = plain_stem(30_000_000_000, policy.lock.clone())?;
        let funding = Transaction::new(vec![], vec![], vec![CellInput::new(point(56), None)], vec![cell.clone()], vec![])?;
        let funding_id = funding.id(&p.stem.network);
        let raw = live(&OutPoint::new(funding_id.clone(), 0), &cell);
        let code = live(&dep, &Cell::new(1_000_000_000, policy.lock.clone(), vec![], Bytes::copy_from_slice(code))?);
        let prepared = compose(json!({"profile": config, "definition": policy.definition, "cells": [raw], "code": code,
            "title": "Payment", "amount": "155", "fee": "0.01", "recipient": member(&key2)?,
            "approval_deadline": unlock + 3600, "bond_per_byte": 1, "state_overhead": 80}))?;
        assert_eq!(prepared["summary"]["amount"], "15500000000");
        assert_eq!(prepared["summary"]["change"], "14499000000");
        let body = |packet: &Value| json!({"profile": config, "packet": packet});
        assert!(approve(&body(&prepared["packet"]), &key2).is_err());
        let first = approve(&body(&prepared["packet"]), &key0)?;
        assert!(finalize(&body(&first["packet"])).is_err());
        let second = approve(&body(&prepared["packet"]), &key1)?;
        let merged = merge(&json!({"profile": config, "packet": first["packet"], "other": second["packet"]}))?;
        assert_eq!(merged["summary"]["approved"], 2);
        let mut edited = merged["packet"].clone();
        edited["title"] = json!("Changed payment");
        assert!(inspect(&body(&edited)).is_err());
        let signed = Transaction::from_slice(&unhex(finalize(&body(&merged["packet"]))?["transaction"].as_str().unwrap())?)?;
        assert_eq!(signed.inputs().next().unwrap().since, Some(Since::AbsoluteTime(unlock * 1000)));
        let seal = signed.witness(0).unwrap().seal;
        assert_eq!((seal.len(), seal[0], seal[wire::SEAL_BYTES]), (2 * wire::SEAL_BYTES, 0, 1));
        let discovered = discover_spend(&p, &signed, &Value::Null)?;
        assert_eq!(discovered["origins"], json!([hex(funding_id.as_slice())]));
        assert_eq!(discovered["spaces"], json!([]));
        let recovered = discover_spend(&p, &signed, &json!([hex(funding.as_slice())]))?;
        assert_eq!(recovered["spaces"][0]["address"], policy.address);
        assert_eq!(recovered["spaces"][0]["definition"]["members"], json!(policy.definition.members));
        assert_eq!(recovered["spaces"][0]["definition"]["unlock_at"], unlock);
        let foreign_funding = Transaction::new(vec![], vec![], vec![CellInput::new(point(57), None)], vec![cell], vec![])?;
        assert!(discover_spend(&p, &signed, &json!([hex(foreign_funding.as_slice())])).is_err());
        Ok(())
    }
}
