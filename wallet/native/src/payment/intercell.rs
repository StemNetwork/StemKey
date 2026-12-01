use stem_bridge_wire::intercell::{Delivery, MailboxPolicy, MailboxState, Message, RECEIVE_ACTION, record_key};
use stem_ledger::{
    block::Header,
    protocol::{
        Certificate,
        l1_reference::{L1Reference, L1ReferenceKind, encode_reference_set, l1_reference_digest},
    },
};
use stem_stake::{
    Attestation, Authority, Member,
    finality::NATIVE_HEADER_BYTES,
    intercell::{Inbox, consume, outbox_system_root},
    patricia::{Commitment, Namespace, decode_path},
};

use super::*;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct ReferenceAuthority {
    #[serde(deserialize_with = "hash")]
    generation: Byte32,
    guardians: Vec<Guardian>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Guardian {
    ed25519: H256,
    power: u64,
}

impl ReferenceAuthority {
    fn members(&self) -> Result<Vec<Member>> {
        self.guardians.iter().map(|entry| Ok(Member { key: entry.ed25519.as_bytes().try_into()?, power: entry.power })).collect()
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Vote {
    records: Vec<JsonBytes>,
    signer: u16,
    signature: JsonBytes,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Deployment {
    #[serde(deserialize_with = "hash")]
    code: Byte32,
    dep: JsonPoint,
    mailboxes: Vec<Mailbox>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Mailbox {
    #[serde(deserialize_with = "hash")]
    id: Byte32,
    label: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Inputs {
    mailbox_id: Option<String>,
    mailbox: Option<CkbCell>,
    votes: Option<Vec<Vote>>,
    delivery: Option<CkbDelivery>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct CkbDelivery {
    checkpoint: Value,
    id: H256,
    input_type: Option<JsonBytes>,
    successor_root: Option<H256>,
    #[serde(default)]
    consumed: Vec<H256>,
}

pub(super) fn validate(bridge: &Bridge) -> Result<()> {
    if let Some(code) = &bridge.intercell_mailbox_code {
        ensure!(*code != H256::default(), "Missing Intercell mailbox code");
        if let Some(config) = &bridge.intercell {
            ensure!(code.as_bytes() == config.code.as_slice(), "Intercell mailbox codes differ");
        }
    }
    if let Some(config) = &bridge.reference_authority {
        Authority::new(config.generation.unpack(), &config.members()?)?;
    }
    if let Some(config) = &bridge.intercell {
        ensure!(
            config.code != Byte32::default() && !OutPoint::from(config.dep.clone()).is_null() && config.mailboxes.len() <= 8,
            "Invalid Intercell mailbox deployment"
        );
        let mut ids = HashSet::new();
        for mailbox in &config.mailboxes {
            ensure!(
                mailbox.id != Byte32::default()
                    && ids.insert(&mailbox.id)
                    && !mailbox.label.trim().is_empty()
                    && mailbox.label.len() <= 64,
                "Missing or duplicate Intercell mailbox"
            );
        }
    }
    Ok(())
}

pub(super) fn mailbox_reference(profile: &Profile, votes: &[Vote]) -> Result<(L1Reference, Certificate)> {
    let config = profile
        .bridge
        .as_ref()
        .and_then(|bridge| bridge.reference_authority.as_ref())
        .context("Network profile has no CKB reference authority")?;
    let members = config.members()?;
    let authority = Authority::new(config.generation.unpack(), &members)?;
    ensure!(!votes.is_empty() && votes.len() <= members.len(), "Invalid guardian vote count");
    let records = &votes[0].records;
    ensure!(records.len() == 1, "Wallet delivery requires one historical mailbox reference");
    let observed = L1Reference::decode(records[0].as_bytes())?;
    ensure!(
        observed.kind == L1ReferenceKind::Historical && observed.genesis.as_slice() == profile.ckb.genesis.as_bytes(),
        "Guardians must attest a historical mailbox on this CKB network"
    );
    let body = encode_reference_set(&records.iter().map(JsonBytes::as_bytes).collect::<Vec<_>>())?;
    let mut signed = votes
        .iter()
        .map(|vote| {
            ensure!(vote.records == *records, "Guardians observed different custody mailboxes");
            Ok(Attestation { guardian: vote.signer, signature: vote.signature.as_bytes().try_into()? })
        })
        .collect::<Result<Vec<_>>>()?;
    signed.sort_unstable_by_key(|vote| vote.guardian);
    let digest = l1_reference_digest(&profile.stem.network, &authority.generation(), &body);
    authority.verify(digest.as_slice(), &signed)?;
    Ok((observed, Certificate::new(body, signed)?))
}

fn checkpoint(bridge: &Bridge) -> Result<(Byte32, Byte32)> {
    let script: Script = bridge.checkpoint_type.clone().into();
    let args = script.args().raw_data();
    Ok((script.code_hash(), Byte32::from_slice(args.get(..32).context("Missing checkpoint Type ID")?)?))
}

fn mailbox_script(profile: &Profile, bridge: &Bridge, config: &Deployment, id: &Byte32, owner: &Script) -> Result<Script> {
    let (checkpoint_code, checkpoint_id) = checkpoint(bridge)?;
    Ok(account::script(
        &config.code,
        ScriptHashType::Data2,
        &[
            id.as_slice(),
            profile.ckb.genesis.as_bytes(),
            profile.stem.network.as_slice(),
            owner.calc_script_hash().as_slice(),
            checkpoint_code.as_slice(),
            checkpoint_id.as_slice(),
        ]
        .concat(),
    ))
}

pub(crate) fn routes(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let Some(bridge) = profile.bridge.as_ref() else { return Ok(Value::Null) };
    let Some(config) = bridge.intercell.as_ref() else { return Ok(Value::Null) };
    let owner = JsonBytes::deserialize(&body["sender_args"])?;
    let lock = account::ckb_lock(owner.as_bytes().try_into()?);
    let boxes = config
        .mailboxes
        .iter()
        .map(|mailbox| {
            let kind = mailbox_script(&profile, bridge, config, &mailbox.id, &lock)?;
            Ok(json!({"id": hex(mailbox.id.as_slice()), "label": mailbox.label,
                "type_hash": hex(kind.calc_script_hash().as_slice()), "type": JsonScript::from(kind)}))
        })
        .collect::<Result<Vec<_>>>()?;
    Ok(json!({"code": hex(config.code.as_slice()), "dep": config.dep, "mailboxes": boxes,
        "can_import": bridge.reference_authority.is_some()}))
}

fn mailbox_policy(profile: &Profile, script: &Script) -> Result<MailboxPolicy> {
    let bridge = profile.bridge.as_ref().context("Intercell requires a bridged profile")?;
    let code = bridge
        .intercell_mailbox_code
        .as_ref()
        .map(Pack::pack)
        .or_else(|| bridge.intercell.as_ref().map(|config| config.code.clone()))
        .context("Import a network profile with the deployed Intercell mailbox code")?;
    let policy = MailboxPolicy::decode(&script.args().raw_data()).context("Invalid CKB mailbox Type")?;
    let (checkpoint_code, checkpoint_id) = checkpoint(bridge)?;
    ensure!(
        script.code_hash() == code
            && script.hash_type() == ScriptHashType::Data2.into()
            && policy.ckb_genesis == profile.ckb.genesis.as_bytes()
            && policy.stem_network == profile.stem.network.as_slice()
            && policy.checkpoint_code == checkpoint_code.as_slice()
            && policy.checkpoint_id == checkpoint_id.as_slice(),
        "CKB mailbox belongs to a different Intercell deployment"
    );
    Ok(policy)
}

pub(crate) fn destination(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let script: Script = JsonScript::deserialize(&body["type"])?.into();
    mailbox_policy(&profile, &script)?;
    Ok(json!({"hash": hex(script.calc_script_hash().as_slice()), "type": JsonScript::from(script)}))
}

pub(crate) fn consumed_message(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let script: Script = JsonScript::deserialize(&body["type"])?.into();
    let policy = mailbox_policy(&profile, &script)?;
    let raw: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let hash = H256::deserialize(&body["hash"])?;
    ensure!(raw.calc_tx_hash().as_slice() == hash.as_bytes(), "Mailbox history transaction hash differs");
    let output_index = usize::try_from(body["output_index"].as_u64().context("Missing mailbox output index")?)?;
    let input_index = usize::try_from(body["input_index"].as_u64().context("Missing mailbox input index")?)?;
    let tx = raw.into_view();
    let output = tx.output(output_index).context("Mailbox history output is missing")?;
    let data = tx.outputs_data().get(output_index).context("Mailbox history output data is missing")?.raw_data();
    let state = MailboxState::decode(&data).context("Invalid historical mailbox state")?;
    ensure!(
        output.type_().to_opt().as_ref() == Some(&script) && output.lock().calc_script_hash().as_slice() == policy.owner,
        "Mailbox history output belongs to a different Script"
    );
    if !state.outgoing.is_empty() {
        return Ok(json!({"id": null}));
    }
    let witness = tx.witnesses().get(input_index).context("Historical mailbox witness is missing")?;
    let witness = WitnessArgs::from_slice(&witness.raw_data())?;
    let evidence = witness.input_type().to_opt().context("Historical mailbox proof is missing")?.raw_data();
    let delivery = Delivery::decode(&evidence).context("Malformed historical mailbox proof")?;
    let message = Message::decode(delivery.record).context("Malformed historical mailbox message")?;
    ensure!(
        message.source == policy.stem_network
            && message.destination == policy.ckb_genesis
            && message.receiver == script.calc_script_hash().as_slice(),
        "Historical mailbox message belongs to a different destination"
    );
    Ok(json!({"id": hex(&message.id())}))
}

pub(crate) fn verify_delivery(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let mailbox: [u8; 32] = H256::deserialize(&body["mailbox"])?.into();
    let id: [u8; 32] = H256::deserialize(&body["message_id"])?.into();
    let record_hash = H256::deserialize(&body["record_hash"])?;
    let packed: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let tx = packed.into_view();
    let tx_hash = H256::deserialize(&body["tx_hash"])?;
    ensure!(tx.hash().as_slice() == tx_hash.as_bytes(), "CKB delivery transaction hash differs");

    let mut outputs = tx
        .outputs_with_data_iter()
        .filter(|(cell, _)| cell.type_().to_opt().is_some_and(|script| script.calc_script_hash().as_slice() == mailbox.as_slice()));
    let searching = body["search"].as_bool() == Some(true) && body["origins"].is_null();
    let Some((output, data)) = outputs.next() else {
        if searching {
            return Ok(json!({"inputs": []}));
        }
        anyhow::bail!("Delivery does not contain the recipient mailbox");
    };
    let script = output.type_().to_opt().expect("filtered by mailbox type");
    let policy = mailbox_policy(&profile, &script)?;
    let next = MailboxState::decode(&data).context("Invalid successor mailbox state")?;
    ensure!(
        outputs.next().is_none() && policy.owner == output.lock().calc_script_hash().as_slice(),
        "CKB mailbox successor differs"
    );
    if searching && !next.outgoing.is_empty() {
        return Ok(json!({"inputs": []}));
    }
    ensure!(next.outgoing.is_empty(), "CKB transaction does not deliver to the pinned mailbox");
    let candidates = tx
        .inputs()
        .into_iter()
        .enumerate()
        .filter_map(|(index, input)| {
            let witness = WitnessArgs::from_slice(&tx.witnesses().get(index)?.raw_data()).ok()?;
            let evidence = witness.input_type().to_opt()?.raw_data();
            let delivery = Delivery::decode(&evidence)?;
            let message = Message::decode(delivery.record)?;
            (message.id() == id
                && blake2b_256(delivery.record).as_slice() == record_hash.as_bytes()
                && message.source == policy.stem_network
                && message.destination == policy.ckb_genesis
                && message.receiver == mailbox)
                .then(|| (input.previous_output(), delivery.replay.to_vec()))
        })
        .collect::<Vec<_>>();
    if searching && candidates.is_empty() {
        return Ok(json!({"inputs": []}));
    }
    ensure!(!candidates.is_empty() && candidates.len() <= 8, "CKB delivery lacks a matching mailbox witness");
    if body["origins"].is_null() {
        let inputs: Vec<_> = candidates.iter().map(|(point, _)| JsonPoint::from(point.clone())).collect();
        return Ok(json!({"inputs": inputs}));
    }

    crate::proofs::ckb_inclusion(body, &tx)?;
    let origins = Vec::<JsonTx>::deserialize(&body["origins"])?;
    ensure!(origins.len() == candidates.len(), "Missing CKB delivery input transactions");
    for ((point, replay), origin) in candidates.into_iter().zip(origins) {
        let origin: ckb_types::packed::Transaction = origin.into();
        if origin.calc_tx_hash() != point.tx_hash() {
            continue;
        }
        let origin = origin.into_view();
        let index = usize::try_from(u32::from(point.index()))?;
        let Some(previous_output) = origin.output(index) else { continue };
        if previous_output.type_().to_opt().as_ref() != Some(&script) || previous_output.lock() != output.lock() {
            continue;
        }
        let previous_data = origin.outputs_data().get(index).context("Predecessor mailbox data is missing")?.raw_data();
        let previous = MailboxState::decode(&previous_data).context("Malformed predecessor mailbox")?;
        ensure!(
            previous.next_nonce == next.next_nonce
                && stem_stake::intercell::consume(&mailbox, &id, &previous.consumed, &replay)? == next.consumed,
            "CKB delivery does not match the mailbox replay root"
        );
        return Ok(json!({"matches": true}));
    }
    anyhow::bail!("The matching witness does not spend the recipient mailbox")
}

impl Draft {
    fn owned_ckb_mailbox(&self) -> Result<(&CkbCell, CellOutput, Script)> {
        let profile = &self.funds.profile;
        let bridge = profile.bridge.as_ref().context("Intercell requires a bridged profile")?;
        let config = bridge.intercell.as_ref().context("No CKB Intercell mailbox configured")?;
        let inputs = self.intercell_material.as_ref().context("Select a CKB Intercell mailbox")?;
        let id = unhex(inputs.mailbox_id.as_deref().context("Missing mailbox ID")?)?;
        let route = config.mailboxes.iter().find(|item| item.id.as_slice() == id).context("Mailbox is not configured")?;
        let owner = account::ckb_lock(self.funds.sender()?);
        let script = mailbox_script(profile, bridge, config, &route.id, &owner)?;
        let mailbox = inputs.mailbox.as_ref().context("Live CKB Intercell mailbox is unavailable")?;
        let output: CellOutput = mailbox.output.clone().into();
        ensure!(output.lock() == owner && output.type_().to_opt() == Some(script.clone()), "Mailbox is not owned by this wallet");
        Ok((mailbox, output, script))
    }

    pub(super) fn ckb_intercell(&self, fee: u64, key: Option<&WalletKey>) -> Result<Value> {
        let profile = &self.funds.profile;
        let (mailbox, output, script) = self.owned_ckb_mailbox()?;
        let state = MailboxState::decode(mailbox.output_data.as_bytes()).context("Malformed CKB mailbox state")?;
        let stem_receiver =
            account::stem_lock(&profile.stem.lock_code, account::parse_stem(&profile.stem.network, &self.recipient)?);
        let payload = self.payload.as_deref().context("Enter a message")?.as_bytes();
        ensure!(!payload.is_empty(), "Enter a message");
        let message = Message {
            source: profile.ckb.genesis.as_bytes().try_into()?,
            destination: profile.stem.network.unpack(),
            sender: script.calc_script_hash().unpack(),
            receiver: stem_receiver.calc_script_hash().unpack(),
            nonce: state.next_nonce,
            payload,
        };
        let record = [message.header().as_slice(), payload].concat();
        ensure!(Message::decode(&record).is_some(), "Intercell payload exceeds 4,096 bytes");
        let next = state.next_nonce.checked_add(1).context("CKB mailbox nonce exhausted")?;
        let data = Bytes::from([next.to_le_bytes().as_slice(), &state.consumed, &record].concat());
        let old_capacity: u64 = output.capacity().unpack();
        ensure!(
            old_capacity >= output.occupied_capacity(Capacity::bytes(mailbox.output_data.as_bytes().len())?)?.as_u64(),
            "CKB mailbox has insufficient existing capacity"
        );
        let capacity = old_capacity.max(output.occupied_capacity(Capacity::bytes(data.len())?)?.as_u64());
        let top_up = capacity - old_capacity;
        let plan = self.ckb_mailbox_plan(mailbox, output.as_builder().capacity(capacity).build(), data, fee, key, None)?;
        Ok(message_plan(plan, fee, &message, &record, top_up))
    }

    fn ckb_mailbox_plan(
        &self,
        mailbox: &CkbCell,
        output: CellOutput,
        data: Bytes,
        fee: u64,
        key: Option<&WalletKey>,
        delivery: Option<(JsonPoint, &[u8])>,
    ) -> Result<Plan> {
        let profile = &self.funds.profile;
        let config = profile.bridge.as_ref().and_then(|bridge| bridge.intercell.as_ref()).context("No CKB mailbox configured")?;
        let owner = output.lock();
        let top_up =
            u64::from(output.capacity()).checked_sub(mailbox.output.capacity.value()).context("Mailbox capacity changed")?;
        let (coins, change) = select(self.funds.ckb()?, |coin| coin.1, total([top_up, fee])?, ckb_min(owner.clone(), 0)?)?;
        let mut points = vec![mailbox.out_point.clone()];
        points.extend(coins.into_iter().map(|(point, _)| point.into()));
        let distinct: HashSet<_> = points.iter().map(|point| OutPoint::from(point.clone())).collect();
        ensure!(
            points.len() <= MAX_INPUTS && distinct.len() == points.len() && distinct.iter().all(|point| !point.is_null()),
            "Invalid mailbox funding inputs"
        );
        let mut tx = TransactionBuilder::default()
            .cell_dep(CellDep::new_builder().out_point(profile.ckb.secp_dep.clone()).dep_type(DepType::DepGroup).build())
            .cell_dep(CellDep::new_builder().out_point(config.dep.clone()).dep_type(DepType::Code).build())
            .inputs(points.iter().map(|point| CkbInput::new_builder().previous_output(point.clone()).build()))
            .output(output)
            .output_data(data.pack());
        if let Some((checkpoint, evidence)) = delivery {
            let checkpoint: OutPoint = checkpoint.into();
            ensure!(!distinct.contains(&checkpoint) && !checkpoint.is_null(), "Invalid CKB checkpoint dependency");
            let witness = WitnessArgs::new_builder().input_type(Some(Bytes::copy_from_slice(evidence)).pack()).build();
            tx = tx
                .cell_dep(CellDep::new_builder().out_point(checkpoint).dep_type(DepType::Code).build())
                .witness(witness.as_bytes().pack());
        }
        if change != 0 {
            tx = tx.output(CellOutput::new_builder().lock(owner).capacity(change).build()).output_data(Bytes::new().pack());
        }
        self.ckb_plan(tx.build(), fee, change, points, key)
    }

    pub(super) fn ckb_intercell_receive(&self, fee: u64, key: Option<&WalletKey>) -> Result<Value> {
        let profile = &self.funds.profile;
        let (mailbox, output, script) = self.owned_ckb_mailbox()?;
        let state = MailboxState::decode(mailbox.output_data.as_bytes()).context("Malformed CKB mailbox state")?;
        let material = self
            .intercell_material
            .as_ref()
            .and_then(|inputs| inputs.delivery.as_ref())
            .context("Enter a certified STEM message ID or delivery proof")?;
        let checkpoint = crate::proofs::verified_checkpoint(&material.checkpoint, profile)?;
        let point = JsonPoint::deserialize(&material.checkpoint["point"])?;
        let receiver = script.calc_script_hash().unpack();
        let id: [u8; 32] = material.id.clone().into();
        let witness = if let Some(witness) = &material.input_type {
            witness.as_bytes().to_vec()
        } else {
            let mut inbox = Inbox::new(receiver);
            ensure!(material.consumed.len() <= 2048, "Mailbox history exceeds the wallet limit. Import a delivery proof.");
            for id in &material.consumed {
                inbox.insert(id.clone().into()).context("Mailbox history repeats a message ID")?;
            }
            ensure!(inbox.root() == state.consumed, "Mailbox history differs from its live replay root. Import a delivery proof.");
            let request = json!({"profile": {"stem": {
                "host": profile.stem.host, "port": profile.stem.port, "https_rpc": profile.stem.https_rpc,
            }}});
            let result = crate::proofs::checkpoint_query(&request, "/stem/intercell/outbox", checkpoint.height(), &id)?;
            let record =
                JsonBytes::deserialize(&result["value"]["record"]).context("Message is absent from the checkpoint outbox proof")?;
            let path = JsonBytes::deserialize(&result["value"]["proof"])?;
            [
                &u32::try_from(record.as_bytes().len())?.to_le_bytes()[..],
                &u32::try_from(path.as_bytes().len())?.to_le_bytes(),
                &[0; 4],
                record.as_bytes(),
                path.as_bytes(),
                &inbox.path(&id),
            ]
            .concat()
        };
        let delivery = Delivery::decode(&witness).context("Invalid Intercell delivery witness")?;
        let message = Message::decode(delivery.record).context("Invalid Intercell delivery message")?;
        ensure!(
            message.id() == id
                && message.source == profile.stem.network.as_slice()
                && message.destination == profile.ckb.genesis.as_bytes()
                && message.receiver == receiver,
            "The certified message is for a different mailbox or network"
        );
        let root = outbox_system_root(&message.source, &checkpoint.header, delivery.history)?;
        let tree = Commitment::new(message.source, Namespace::System);
        ensure!(
            tree.verify(
                &root,
                &tree.record_key(&record_key(false, &id)),
                Some(&tree.value_hash(delivery.record)),
                decode_path(delivery.outbox)?.into_iter()
            ),
            "This outbox proof does not match the live CKB checkpoint. Connect to an archive replica or import a matching proof."
        );
        let next = consume(&receiver, &id, &state.consumed, delivery.replay)
            .context("Message already delivered or replay path differs from the current mailbox")?;
        if let Some(expected) = &material.successor_root {
            ensure!(expected.as_bytes() == &next, "Delivery proof advertises a different successor root");
        }
        let data = Bytes::from([state.next_nonce.to_le_bytes().as_slice(), &next].concat());
        let plan = self.ckb_mailbox_plan(mailbox, output, data, fee, key, Some((point, &witness)))?;
        let mut result = message_plan(plan, fee, &message, delivery.record, 0);
        let authenticated_header = delivery.history.get(..NATIVE_HEADER_BYTES).unwrap_or(&checkpoint.header);
        result["source_proof_height"] = json!(Header::decode(authenticated_header)?.context.height);
        result["source_checkpoint"] = json!(checkpoint.height());
        result["delivery_witness"] = json!(hex(&witness));
        Ok(result)
    }

    pub(super) fn stem_intercell_receive(&self, fee: u64, key: Option<&WalletKey>) -> Result<Value> {
        let profile = &self.funds.profile;
        let bridge = profile.bridge.as_ref().context("Intercell requires a bridged profile")?;
        let config = bridge.intercell.as_ref().context("No CKB Intercell mailbox configured")?;
        let votes = self
            .intercell_material
            .as_ref()
            .and_then(|material| material.votes.as_deref())
            .context("Import the guardians’ CKB reference votes")?;
        let (reference, certificate) = mailbox_reference(profile, votes)?;
        let script = reference.output.type_().to_opt().context("Certified reference has no Mailbox Type")?;
        let policy = MailboxPolicy::decode(&script.args().raw_data()).context("Malformed certified Mailbox Type")?;
        let state = MailboxState::decode(&reference.data).context("Malformed certified mailbox output")?;
        let message = Message::decode(state.outgoing).context("Certified mailbox has no outgoing message")?;
        let receiver = account::stem_lock(&profile.stem.lock_code, self.funds.sender()?);
        let (checkpoint_code, checkpoint_id) = checkpoint(bridge)?;
        ensure!(
            script.code_hash() == config.code
                && script.hash_type() == ScriptHashType::Data2.into()
                && policy.owner == reference.output.lock().calc_script_hash().as_slice()
                && policy.ckb_genesis == profile.ckb.genesis.as_bytes()
                && policy.stem_network == profile.stem.network.as_slice()
                && policy.checkpoint_code == checkpoint_code.as_slice()
                && policy.checkpoint_id == checkpoint_id.as_slice()
                && message.source == policy.ckb_genesis
                && message.destination == policy.stem_network
                && message.sender == script.calc_script_hash().as_slice()
                && message.receiver == receiver.calc_script_hash().as_slice(),
            "Certified CKB message is for a different STEM recipient or deployment"
        );
        let minimum = self.policy().bond(plain_stem(0, receiver.clone())?.as_slice().len())?;
        let (coins, extra) = select(self.funds.stem()?, |coin| coin.1.capacity(), total([fee, minimum])?, 1)?;
        let change = total([extra, minimum])?;
        let output = plain_stem(change, receiver.clone())?;
        let action = GroupMessage {
            group_index: 0,
            actions: vec![GroupAction { kind: RECEIVE_ACTION, data: Bytes::copy_from_slice(state.outgoing) }],
        };
        let plan = self.stem_plan(&receiver, coins, vec![output], vec![], Some(action), Some(certificate), change, key)?;
        Ok(message_plan(plan, fee, &message, state.outgoing, 0))
    }
}

fn message_plan(plan: Plan, fee: u64, message: &Message<'_>, record: &[u8], top_up: u64) -> Value {
    let (id, change, points, transaction, ckb_template) = plan;
    json!({
        "id": id, "amount": "0", "fee": fee.to_string(), "change": change.to_string(),
        "inputs": points, "transaction": transaction, "ckb_template": ckb_template,
        "message_id": hex(&message.id()), "message_hash": hex(&blake2b_256(record)),
        "intercell": {"sender": hex(&message.sender), "receiver": hex(&message.receiver),
            "payload": String::from_utf8_lossy(message.payload), "top_up": top_up.to_string()},
    })
}
