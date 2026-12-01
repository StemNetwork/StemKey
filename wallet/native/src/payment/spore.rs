//! Wallet operations for the deployed CKB-origin Spore V2 Intercell route.

use serde::Serialize;
use stem_bridge_wire::{
    intercell::{Delivery, MailboxState, Message, RECEIVE_ACTION, SEND_ACTION},
    spore::{CKB_SPORE_CODE, CellTransfer, SporeData, return_nonce},
};
use stem_ledger::protocol::Certificate;
use stem_stake::settlement::ckb::Policy;

use super::intercell::{Vote, mailbox_reference};

use super::*;

const TRANSFER_INFO: [u8; 32] = [
    0x23, 0xcd, 0xe4, 0x95, 0xcf, 0xd1, 0x25, 0x01, 0x91, 0x40, 0xea, 0x93, 0x3e, 0x76, 0xe3, 0xcb, 0xf1, 0x61, 0x89, 0x48, 0x32,
    0x32, 0xab, 0x5a, 0x05, 0xd8, 0x8f, 0xb3, 0x4d, 0x10, 0x23, 0xe1,
];

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Route {
    #[serde(deserialize_with = "hash")]
    pub(super) object_id: Byte32,
    pub(super) label: String,
    #[serde(deserialize_with = "hash")]
    pub(super) endpoint_code: Byte32,
    pub(super) endpoint_dep: JsonPoint,
    #[serde(deserialize_with = "hash")]
    mailbox_code: Byte32,
    mailbox_dep: JsonPoint,
    #[serde(deserialize_with = "hash")]
    mailbox_id: Byte32,
    #[serde(deserialize_with = "hash")]
    escrow_code: Byte32,
    escrow_dep: JsonPoint,
    pub(super) spore_dep: JsonPoint,
}

pub(super) struct Scripts {
    pub(super) original: Script,
    pub(super) native: Script,
    bond: Script,
    mailbox: Script,
    escrow: Script,
}

impl Route {
    pub(super) fn scripts(&self, profile: &Profile) -> Result<Scripts> {
        let bridge = profile.bridge.as_ref().context("Spore requires an Intercell bridge profile")?;
        let checkpoint: Script = bridge.checkpoint_type.clone().into();
        let checkpoint_args = checkpoint.args().raw_data();
        Policy::decode(&checkpoint_args)?;
        let checkpoint_id = &checkpoint_args[..32];
        let checkpoint_code = checkpoint.code_hash();
        let original = account::script(&CKB_SPORE_CODE.pack(), ScriptHashType::Data1, self.object_id.as_slice());
        let original_hash = original.calc_script_hash();
        let bond = account::script(
            &self.endpoint_code,
            ScriptHashType::Data,
            &[
                original_hash.as_slice(),
                profile.ckb.genesis.as_bytes(),
                self.mailbox_code.as_slice(),
                self.mailbox_id.as_slice(),
                self.escrow_code.as_slice(),
                checkpoint_code.as_slice(),
                checkpoint_id,
            ]
            .concat(),
        );
        let endpoint_hash = bond.calc_script_hash();
        let escrow = account::script(
            &self.escrow_code,
            ScriptHashType::Data2,
            &[self.mailbox_id.as_slice(), endpoint_hash.as_slice(), original_hash.as_slice(), self.mailbox_code.as_slice()].concat(),
        );
        let escrow_hash = escrow.calc_script_hash();
        let mailbox = account::script(
            &self.mailbox_code,
            ScriptHashType::Data2,
            &[
                self.mailbox_id.as_slice(),
                profile.ckb.genesis.as_bytes(),
                profile.stem.network.as_slice(),
                escrow_hash.as_slice(),
                checkpoint_code.as_slice(),
                checkpoint_id,
            ]
            .concat(),
        );
        let native = account::script(&self.endpoint_code, ScriptHashType::Data, endpoint_hash.as_slice());
        Ok(Scripts { original, native, bond, mailbox, escrow })
    }
}

pub(super) fn validate(profile: &Profile, bridge: &Bridge) -> Result<()> {
    ensure!(bridge.spores.len() <= 16, "Too many Spore deployments in the profile");
    let mut objects = HashSet::new();
    let mut mailbox_ids = HashSet::new();
    for route in &bridge.spores {
        ensure!(
            [&route.object_id, &route.endpoint_code, &route.mailbox_code, &route.mailbox_id, &route.escrow_code]
                .iter()
                .all(|value| **value != Byte32::default()),
            "Spore route hashes must be configured"
        );
        ensure!(objects.insert(route.object_id.clone()) && mailbox_ids.insert(route.mailbox_id.clone()), "Duplicate Spore route");
        ensure!(!route.label.trim().is_empty() && route.label.len() <= 80, "Invalid Spore label");
        let deps = [&route.endpoint_dep, &route.escrow_dep, &route.mailbox_dep, &route.spore_dep];
        ensure!(deps.iter().all(|point| !OutPoint::from((*point).clone()).is_null()), "Missing Spore code dependency");
        ensure!(route.endpoint_dep != profile.stem.lock_dep, "Spore and wallet Lock require distinct STEM dependencies");
        route.scripts(profile)?;
    }
    Ok(())
}

pub(super) fn route<'a>(profile: &'a Profile, id: &str) -> Result<&'a Route> {
    let bytes = unhex(id)?;
    profile
        .bridge
        .as_ref()
        .context("Spore requires an Intercell bridge profile")?
        .spores
        .iter()
        .find(|route| route.object_id.as_slice() == bytes.as_slice())
        .context("Unknown Spore route")
}

pub(crate) fn assets(body: &Value) -> Result<Value> {
    let profile = Profile::read(body)?;
    let routes = profile
        .bridge
        .iter()
        .flat_map(|bridge| &bridge.spores)
        .map(|route| {
            let scripts = route.scripts(&profile)?;
            Ok(json!({
                "id": hex(route.object_id.as_slice()),
                "label": route.label,
                "original_type_hash": hex(scripts.original.calc_script_hash().as_slice()),
                "original_type": JsonScript::from(scripts.original),
                "native_type_hash": hex(scripts.native.calc_script_hash().as_slice()),
                "bond_lock_hash": hex(scripts.bond.calc_script_hash().as_slice()),
                "mailbox_type": JsonScript::from(scripts.mailbox),
                "endpoint_dep": route.endpoint_dep,
            "mailbox_code": hex(route.mailbox_code.as_slice()),
            "escrow_lock": JsonScript::from(scripts.escrow),
            }))
        })
        .collect::<Result<Vec<_>>>()?;
    Ok(json!(routes))
}

#[derive(Deserialize)]
pub(super) struct Inputs {
    id: String,
    ckb_object: Option<CkbCell>,
    mailbox: Option<CkbCell>,
    native_object: Option<String>,
    bond: Option<String>,
    code: Option<String>,
    votes: Option<Vec<Vote>>,
}

#[derive(Serialize)]
pub(super) struct Identity<'a> {
    note_id: String,
    label: &'a str,
    type_hash: String,
    content_hash: String,
    content_type: &'a str,
    content_size: usize,
    cluster_id: Option<String>,
}

impl<'a> Identity<'a> {
    pub(super) fn read(route: &'a Route, original: &Script, data: &'a [u8]) -> Result<Self> {
        let decoded = SporeData::from_cell(data).context("Unsupported Spore V2 content")?;
        Ok(Self {
            note_id: hex(route.object_id.as_slice()),
            label: &route.label,
            type_hash: hex(original.calc_script_hash().as_slice()),
            content_hash: hex(&blake2b_256(data)),
            content_type: std::str::from_utf8(decoded.content_type)?,
            content_size: decoded.content.len(),
            cluster_id: decoded.cluster_id.map(|id| hex(id)),
        })
    }
}

pub(crate) fn preview(body: &Value) -> Result<Value> {
    read_preview(body, false)
}

pub(crate) fn artwork(body: &Value) -> Result<Value> {
    read_preview(body, true)
}

fn read_preview(body: &Value, include_content: bool) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let route = route(&profile, body["id"].as_str().context("Missing Spore ID")?)?;
    let scripts = route.scripts(&profile)?;
    let data = if let Some(cell) = body["cell"].as_str() {
        let (_, cell) = record::decode_cell(&unhex(cell)?)?;
        ensure!(
            cell.cell.type_scripts().len() == 1 && cell.cell.type_scripts().next() == Some(scripts.native),
            "STEM Cell does not represent this Spore"
        );
        if let Some(lock_hash) = body["lock_hash"].as_str() {
            ensure!(cell.cell.lock().calc_script_hash().as_slice() == unhex(lock_hash)?.as_slice(),
                "STEM Cell does not belong to the watched address");
        }
        cell.cell.data().to_vec()
    } else if include_content {
        let cell = CkbCell::deserialize(&body["ckb_cell"])?;
        let output: CellOutput = cell.output.into();
        ensure!(output.type_().to_opt().as_ref() == Some(&scripts.original), "CKB Cell does not represent this Spore");
        cell.output_data.as_bytes().to_vec()
    } else {
        unhex(body["data"].as_str().context("Missing Spore data")?)?
    };
    let identity = Identity::read(route, &scripts.original, &data)?;
    if include_content {
        ensure!(body["content_hash"].as_str() == Some(identity.content_hash.as_str()), "Spore artwork changed while loading");
        let decoded = SporeData::from_cell(&data).context("Unsupported Spore V2 content")?;
        return Ok(json!({"mime": identity.content_type, "content": hex(decoded.content)}));
    }
    Ok(serde_json::to_value(identity)?)
}

struct Packet {
    id: [u8; 32],
    record: Vec<u8>,
}

fn message(profile: &Profile, scripts: &Scripts, recipient: &Script, data: &[u8], nonce: u64, outbound: bool) -> Result<Packet> {
    let network = profile.stem.network.unpack();
    let ckb: [u8; 32] = profile.ckb.genesis.as_bytes().try_into()?;
    let mailbox = scripts.mailbox.calc_script_hash().unpack();
    let endpoint = scripts.bond.calc_script_hash().unpack();
    let original: [u8; 32] = scripts.original.calc_script_hash().unpack();
    let recipient: [u8; 32] = recipient.calc_script_hash().unpack();
    let mut buffer = [0; stem_bridge_wire::intercell::MAX_PAYLOAD];
    let payload = CellTransfer::encode(&original, &recipient, data, &mut buffer).context("Invalid Spore transfer payload")?;
    let (source, destination, sender, receiver) =
        if outbound { (network, ckb, endpoint, mailbox) } else { (ckb, network, mailbox, endpoint) };
    ensure!(
        recipient != receiver && (!outbound || recipient.as_slice() != scripts.escrow.calc_script_hash().as_slice()),
        "Invalid Spore recipient"
    );
    let message = Message { source, destination, sender, receiver, nonce, payload };
    let id = message.id();
    let mut record = message.header().to_vec();
    record.extend_from_slice(payload);
    Ok(Packet { id, record })
}

impl Draft {
    pub(super) fn spore_transfer(&self, value: u64, fee: u64, key: Option<&WalletKey>) -> Result<Value> {
        ensure!(fee > 0, "Spore fee must be positive");
        let inputs = self.spore.as_ref().context("Select a Spore")?;
        let profile = &self.funds.profile;
        let route = route(profile, &inputs.id)?;
        let scripts = route.scripts(profile)?;
        let (plan, packet, identity_data, original_point) = if self.kind.on_ckb() {
            let object = inputs.ckb_object.as_ref().context("CKB Spore is unavailable")?;
            let (plan, packet) = self.spore_deposit(route, &scripts, inputs, object, fee, key)?;
            (plan, Some(packet), object.output_data.as_bytes().to_vec(), None)
        } else if matches!(self.kind, Kind::SporeImport) {
            let object = inputs.ckb_object.as_ref().context("Original CKB Spore is unavailable")?;
            let (plan, packet) = self.spore_import(route, &scripts, inputs, object, value, fee, key)?;
            (plan, Some(packet), object.output_data.as_bytes().to_vec(), None)
        } else {
            let object_encoded = unhex(inputs.native_object.as_deref().context("STEM Spore is unavailable")?)?;
            let (point, object) = record::decode_cell(&object_encoded)?;
            let returning = matches!(self.kind, Kind::SporeReturn);
            let (plan, packet, original) = self.spore_native(route, &scripts, inputs, point, &object.cell, fee, returning, key)?;
            (plan, packet, object.cell.data().to_vec(), original)
        };
        let info = Identity::read(route, &scripts.original, &identity_data)?;
        let (id, change, points, transaction, ckb_template) = plan;
        Ok(json!({
            "id": id, "amount": value.to_string(), "fee": fee.to_string(), "change": change.to_string(),
            "inputs": points, "transaction": transaction, "ckb_template": ckb_template,
            "message_id": packet.as_ref().map(|value| hex(&value.id)),
            "message_hash": packet.as_ref().map(|value| hex(&blake2b_256(&value.record))),
            "spore": info, "escrow_input": original_point,
        }))
    }

    fn spore_deposit(
        &self,
        route: &Route,
        scripts: &Scripts,
        inputs: &Inputs,
        object: &CkbCell,
        fee: u64,
        key: Option<&WalletKey>,
    ) -> Result<(Plan, Packet)> {
        let profile = &self.funds.profile;
        let sender = account::ckb_lock(self.funds.sender()?);
        let output: CellOutput = object.output.clone().into();
        ensure!(
            output.lock() == sender && output.type_().to_opt().as_ref() == Some(&scripts.original),
            "Wallet does not own the original CKB Spore"
        );
        let data = object.output_data.as_bytes();
        Identity::read(route, &scripts.original, data)?;
        let endpoint: OutPoint = route.endpoint_dep.clone().into();
        code_cell(inputs.code.as_deref(), &endpoint, &route.endpoint_code)?;
        read_bond(inputs, scripts)?;
        let mailbox = inputs.mailbox.as_ref().context("Live Spore mailbox is unavailable")?;
        let mailbox_output: CellOutput = mailbox.output.clone().into();
        ensure!(
            mailbox_output.lock() == scripts.escrow && mailbox_output.type_().to_opt().as_ref() == Some(&scripts.mailbox),
            "Mailbox differs from the Spore deployment"
        );
        let current = MailboxState::decode(mailbox.output_data.as_bytes()).context("Malformed Spore mailbox state")?;
        let args = account::parse_stem(&profile.stem.network, &self.recipient)?;
        let recipient = account::stem_lock(&profile.stem.lock_code, args);
        let packet = message(profile, scripts, &recipient, data, current.next_nonce, false)?;
        let next_nonce = current.next_nonce.checked_add(1).context("Spore mailbox nonce exhausted")?;
        let mailbox_data = Bytes::from([next_nonce.to_le_bytes().as_slice(), &current.consumed, &packet.record].concat());
        let escrow = output.as_builder().lock(scripts.escrow.clone()).build();
        for (out, raw) in [(&mailbox_output, mailbox_data.as_ref()), (&escrow, data)] {
            ensure!(
                u64::from(out.capacity()) >= out.occupied_capacity(Capacity::bytes(raw.len())?)?.as_u64(),
                "Spore or mailbox capacity does not cover the custody data"
            );
        }

        let (fees, change) = select(self.funds.ckb()?, |coin| coin.1, fee, ckb_min(sender.clone(), 0)?)?;
        let mut builder = TransactionBuilder::default()
            .cell_dep(CellDep::new_builder().out_point(profile.ckb.secp_dep.clone()).dep_type(DepType::DepGroup).build())
            .output(mailbox_output)
            .output_data(mailbox_data.pack())
            .output(escrow)
            .output_data(Bytes::copy_from_slice(data).pack());
        for point in [&route.spore_dep, &route.mailbox_dep, &route.escrow_dep] {
            builder = builder.cell_dep(CellDep::new_builder().out_point(point.clone()).dep_type(DepType::Code).build());
        }
        if change != 0 {
            builder = builder
                .output(CellOutput::new_builder().lock(sender.clone()).capacity(change).build())
                .output_data(Bytes::new().pack());
        }
        let points = [mailbox.out_point.clone(), object.out_point.clone()]
            .into_iter()
            .chain(fees.into_iter().map(|coin| coin.0.into()))
            .collect::<Vec<_>>();
        ensure!(
            points.len() <= MAX_INPUTS
                && points.iter().map(|point| OutPoint::from(point.clone())).collect::<HashSet<_>>().len() == points.len(),
            "Spore inputs are duplicated or exceed the input limit"
        );
        for point in &points {
            builder = builder.input(CkbInput::new_builder().previous_output(point.clone()).build());
        }
        let mut witnesses = vec![ckb_types::packed::Bytes::default(); points.len()];
        witnesses.push(Bytes::from(transfer_cobuild(&scripts.original, route.object_id.as_slice(), &sender, &scripts.escrow)).pack());
        let plan = self.ckb_group_plan(builder.set_witnesses(witnesses).build(), fee, change, points, 1, key)?;
        Ok((plan, packet))
    }

    fn spore_import(
        &self,
        route: &Route,
        scripts: &Scripts,
        inputs: &Inputs,
        object: &CkbCell,
        value: u64,
        fee: u64,
        key: Option<&WalletKey>,
    ) -> Result<(Plan, Packet)> {
        let profile = &self.funds.profile;
        let sender = account::stem_lock(&profile.stem.lock_code, self.funds.sender()?);
        let recipient = account::stem_lock(&profile.stem.lock_code, account::parse_stem(&profile.stem.network, &self.recipient)?);
        let wrapped =
            Cell::new(value, recipient.clone(), vec![scripts.native.clone()], Bytes::copy_from_slice(object.output_data.as_bytes()))?;
        self.policy().verify(&wrapped)?;
        let original: CellOutput = object.output.clone().into();
        ensure!(
            original.lock() == scripts.escrow && original.type_().to_opt().as_ref() == Some(&scripts.original),
            "The original Spore is not held in the pinned CKB escrow"
        );
        let mailbox = inputs.mailbox.as_ref().context("Live CKB custody mailbox is unavailable")?;
        let mailbox_output: CellOutput = mailbox.output.clone().into();
        ensure!(
            mailbox.out_point.tx_hash == object.out_point.tx_hash
                && mailbox_output.lock() == scripts.escrow
                && mailbox_output.type_().to_opt().as_ref() == Some(&scripts.mailbox),
            "Mailbox and original Spore must come from the same CKB custody transaction"
        );
        let state = MailboxState::decode(mailbox.output_data.as_bytes()).context("Malformed custody mailbox")?;
        let observed = Message::decode(state.outgoing).context("Mailbox has no Spore deposit")?;
        let packet = message(profile, scripts, &recipient, object.output_data.as_bytes(), observed.nonce, false)?;
        ensure!(state.outgoing == packet.record.as_slice(), "Deposit names a different STEM recipient or Spore content");
        let certificate = spore_reference(profile, inputs, mailbox, &mailbox_output)?;

        let (bond_point, bond) = read_bond(inputs, scripts)?;
        let endpoint: OutPoint = route.endpoint_dep.clone().into();
        let code = code_cell(inputs.code.as_deref(), &endpoint, &route.endpoint_code)?;
        let minimum = self.policy().bond(plain_stem(0, sender.clone())?.as_slice().len())?;
        let (mut funds, change) = select(self.funds.stem()?, |coin| coin.1.capacity(), total([value, fee])?, minimum)?;
        ensure!(funds.len() < MAX_INPUTS, "Spore import exceeds the input limit");
        funds.insert(0, (bond_point, bond.clone()));
        let mut outputs = vec![bond, wrapped];
        if change != 0 {
            outputs.push(plain_stem(change, sender.clone())?);
        }
        let group_index = u16::from(scripts.bond.as_slice() > sender.as_slice());
        let message = GroupMessage {
            group_index,
            actions: vec![GroupAction { kind: RECEIVE_ACTION, data: Bytes::copy_from_slice(&packet.record) }],
        };
        let plan = self.stem_plan(&sender, funds, outputs, vec![(endpoint, code)], Some(message), Some(certificate), change, key)?;
        Ok((plan, packet))
    }

    fn spore_native(
        &self,
        route: &Route,
        scripts: &Scripts,
        inputs: &Inputs,
        point: OutPoint,
        object: &Cell,
        fee: u64,
        returning: bool,
        key: Option<&WalletKey>,
    ) -> Result<(Plan, Option<Packet>, Option<JsonPoint>)> {
        let profile = &self.funds.profile;
        let sender = account::stem_lock(&profile.stem.lock_code, self.funds.sender()?);
        ensure!(
            object.lock() == sender
                && object.type_scripts().len() == 1
                && object.type_scripts().next() == Some(scripts.native.clone()),
            "Wallet does not own the mapped Spore"
        );
        Identity::read(route, &scripts.original, &object.data())?;
        let dep: OutPoint = route.endpoint_dep.clone().into();
        let code = code_cell(inputs.code.as_deref(), &dep, &route.endpoint_code)?;
        let mut selected = vec![(point, object.clone())];
        let mut outputs = Vec::new();
        let mut packet = None;
        let mut action = None;
        let mut original_point = None;
        let mut funding = 0;

        if returning {
            let ckb = inputs.ckb_object.as_ref().context("Original CKB Spore is unavailable")?;
            let out: CellOutput = ckb.output.clone().into();
            ensure!(
                out.lock() == scripts.escrow
                    && out.type_().to_opt().as_ref() == Some(&scripts.original)
                    && ckb.output_data.as_bytes() == object.data().as_ref(),
                "CKB escrow does not hold the matching original Spore"
            );
            let (bond_point, bond) = read_bond(inputs, scripts)?;
            let recipient = xudt::standard_recipient(profile, &self.recipient)?;
            let payout = out.as_builder().lock(recipient.clone()).build();
            ensure!(
                u64::from(payout.capacity()) >= payout.occupied_capacity(Capacity::bytes(object.data().len())?)?.as_u64(),
                "Original Spore has insufficient capacity for the CKB recipient"
            );
            let outbound =
                message(profile, scripts, &recipient, &object.data(), return_nonce(bond_point.as_slice().try_into()?), true)?;
            let group_index = u16::from(scripts.bond.as_slice() > sender.as_slice());
            action = Some(GroupMessage {
                group_index,
                actions: vec![GroupAction { kind: SEND_ACTION, data: Bytes::copy_from_slice(&outbound.record) }],
            });
            packet = Some(outbound);
            original_point = Some(ckb.out_point.clone());
            funding = object.capacity();
            selected.push((bond_point, bond.clone()));
            outputs.push(bond);
        } else {
            let args = account::parse_stem(&profile.stem.network, &self.recipient)?;
            let recipient = account::stem_lock(&profile.stem.lock_code, args);
            let output = Cell::new(object.capacity(), recipient, vec![scripts.native.clone()], object.data())?;
            self.policy().verify(&output)?;
            outputs.push(output);
        }

        let minimum = self.policy().bond(plain_stem(0, sender.clone())?.as_slice().len())?;
        let change = match funding.checked_sub(fee) {
            Some(0) => 0,
            Some(change) if change >= minimum => change,
            Some(_) => {
                let (fees, extra) = select(
                    self.funds.stem()?,
                    |coin| coin.1.capacity(),
                    fee.checked_add(minimum).context("Fee overflow")? - funding,
                    1,
                )?;
                selected.extend(fees);
                total([minimum, extra])?
            }
            None => {
                let (fees, change) = select(self.funds.stem()?, |coin| coin.1.capacity(), fee - funding, minimum)?;
                selected.extend(fees);
                change
            }
        };
        ensure!(
            selected.len() <= MAX_INPUTS && selected.iter().map(|coin| &coin.0).collect::<HashSet<_>>().len() == selected.len(),
            "Spore inputs are duplicated or exceed the input limit"
        );
        if change != 0 {
            outputs.push(plain_stem(change, sender.clone())?);
        }
        Ok((self.stem_plan(&sender, selected, outputs, vec![(dep, code)], action, None, change, key)?, packet, original_point))
    }
}

fn spore_reference(profile: &Profile, inputs: &Inputs, mailbox: &CkbCell, output: &CellOutput) -> Result<Certificate> {
    let votes = inputs.votes.as_deref().context("Import the guardians’ CKB reference votes")?;
    let (observed, certificate) = mailbox_reference(profile, votes)?;
    ensure!(
        observed.out_point == OutPoint::from(mailbox.out_point.clone())
            && observed.output.as_slice() == output.as_slice()
            && observed.data.as_ref() == mailbox.output_data.as_bytes(),
        "Guardian reference does not attest the original CKB custody mailbox"
    );
    Ok(certificate)
}

fn read_bond(inputs: &Inputs, scripts: &Scripts) -> Result<(OutPoint, Cell)> {
    let raw = unhex(inputs.bond.as_deref().context("STEM Spore endpoint bond is unavailable")?)?;
    let (point, bond) = record::decode_cell(&raw)?;
    ensure!(
        bond.cell.lock() == scripts.bond && bond.cell.type_scripts().len() == 0 && bond.cell.data().is_empty(),
        "STEM endpoint bond differs from the Spore deployment"
    );
    Ok((point, bond.cell))
}

fn molecule_table(fields: &[&[u8]]) -> Vec<u8> {
    let mut offset = 4 + 4 * fields.len();
    let total = offset + fields.iter().map(|field| field.len()).sum::<usize>();
    let mut bytes = Vec::with_capacity(total);
    bytes.extend_from_slice(&(total as u32).to_le_bytes());
    for field in fields {
        bytes.extend_from_slice(&(offset as u32).to_le_bytes());
        offset += field.len();
    }
    for field in fields {
        bytes.extend_from_slice(field);
    }
    bytes
}

fn molecule_bytes(data: &[u8]) -> Vec<u8> {
    [&(data.len() as u32).to_le_bytes(), data].concat()
}

fn transfer_cobuild(ty: &Script, id: &[u8], from: &Script, to: &Script) -> Vec<u8> {
    cobuild_transfers(&[transfer_action(ty, id, from, to)])
}

pub(super) fn transfer_action(ty: &Script, id: &[u8], from: &Script, to: &Script) -> Vec<u8> {
    let from = [&0u32.to_le_bytes(), from.as_slice()].concat();
    let to = [&0u32.to_le_bytes(), to.as_slice()].concat();
    let detail = [&1u32.to_le_bytes(), molecule_table(&[id, &from, &to]).as_slice()].concat();
    molecule_table(&[&TRANSFER_INFO, ty.calc_script_hash().as_slice(), &molecule_bytes(&detail)])
}

pub(super) fn cobuild_transfers(transfers: &[Vec<u8>]) -> Vec<u8> {
    let actions = molecule_table(&[&molecule_table(&transfers.iter().map(Vec::as_slice).collect::<Vec<_>>())]);
    [&0xff000001u32.to_le_bytes(), molecule_table(&[&molecule_bytes(&[]), &actions]).as_slice()].concat()
}

pub(crate) fn verify_release(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let route = route(&profile, body["id"].as_str().context("Missing Spore ID")?)?;
    let scripts = route.scripts(&profile)?;
    let expected_out: OutPoint = JsonPoint::deserialize(&body["escrow_input"])?.into();
    let tx: ckb_types::packed::Transaction = JsonTx::deserialize(&body["transaction"])?.into();
    let tx = tx.into_view();
    let id = body["tx_hash"].as_str().context("Missing CKB transaction hash")?;
    ensure!(tx.hash().as_slice() == unhex(id)?, "CKB release transaction hash differs");
    if !tx.inputs().into_iter().any(|input| input.previous_output() == expected_out) {
        return Ok(json!({ "matches": false }));
    }
    crate::proofs::ckb_inclusion(body, &tx)?;
    let message_id = unhex(body["message_id"].as_str().context("Missing Spore return message")?)?;
    let message_hash = unhex(body["message_hash"].as_str().context("Missing Spore return record hash")?)?;
    let recipient = xudt::standard_recipient(&profile, body["recipient"].as_str().context("Missing Spore recipient")?)?;
    let escrow_tx: ckb_types::packed::Transaction = JsonTx::deserialize(&body["escrow_transaction"])?.into();
    let escrow_tx = escrow_tx.into_view();
    ensure!(escrow_tx.hash() == expected_out.tx_hash(), "CKB escrow transaction hash differs");
    let original_index: u32 = expected_out.index().unpack();
    let original = escrow_tx.output(original_index as usize).context("Original Spore escrow output is missing")?;
    ensure!(
        original.lock() == scripts.escrow && original.type_().to_opt().as_ref() == Some(&scripts.original),
        "The CKB source Cell is not the pinned Spore escrow"
    );
    let mut mailbox_outputs = escrow_tx
        .outputs()
        .into_iter()
        .enumerate()
        .filter(|(_, cell)| cell.lock() == scripts.escrow && cell.type_().to_opt().as_ref() == Some(&scripts.mailbox));
    let (mailbox_index, mailbox_output) = mailbox_outputs.next().context("CKB escrow transaction has no Spore mailbox")?;
    ensure!(mailbox_outputs.next().is_none(), "CKB escrow transaction has ambiguous mailboxes");
    let mailbox = OutPoint::new(escrow_tx.hash(), u32::try_from(mailbox_index)?);
    let witness_index = tx
        .inputs()
        .into_iter()
        .position(|input| input.previous_output() == mailbox)
        .context("CKB release did not consume the mailbox from the original custody transaction")?;
    let witness = tx.witnesses().get(witness_index).context("CKB release has no Spore mailbox witness")?;
    let args = WitnessArgs::from_slice(&witness.raw_data())?;
    let raw = args.input_type().to_opt().context("CKB mailbox witness lacks a delivery")?.raw_data();
    let delivery = Delivery::decode(&raw).context("Invalid CKB Spore mailbox delivery")?;
    let verified_message = Message::decode(delivery.record).context("Invalid CKB Spore return message")?;
    ensure!(
        verified_message.id().as_slice() == message_id.as_slice()
            && blake2b_256(delivery.record).as_slice() == message_hash.as_slice()
            && verified_message.source == profile.stem.network.as_slice()
            && verified_message.destination == profile.ckb.genesis.as_bytes()
            && verified_message.sender == scripts.bond.calc_script_hash().as_slice()
            && verified_message.receiver == scripts.mailbox.calc_script_hash().as_slice(),
        "CKB release evidence contains a different Spore message"
    );
    ensure!(
        tx.outputs().into_iter().filter(|cell| cell.as_slice() == mailbox_output.as_slice()).count() == 1,
        "CKB release did not recreate the original mailbox"
    );
    let message = verified_message.payload;
    let transfer = CellTransfer::decode(message).context("Invalid Spore return content")?;
    ensure!(
        transfer.original_type.as_slice() == scripts.original.calc_script_hash().as_slice()
            && transfer.recipient.as_slice() == recipient.calc_script_hash().as_slice(),
        "CKB return message has a different Spore or recipient"
    );
    let mut outputs = tx.outputs_with_data_iter().filter(|(out, _)| out.type_().to_opt().as_ref() == Some(&scripts.original));
    let (output, data) = outputs.next().context("CKB release does not recreate the original Spore")?;
    let content_hash = unhex(body["content_hash"].as_str().context("Missing Spore content hash")?)?;
    let archived_data =
        escrow_tx.outputs_data().get(original_index as usize).context("CKB escrow has no original Spore data")?.raw_data();
    let digest = blake2b_256(&data);
    ensure!(
        outputs.next().is_none()
            && output.lock() == recipient
            && output.capacity() == original.capacity()
            && data == archived_data
            && digest.as_slice() == content_hash.as_slice()
            && transfer.content.matches(&data, || Some(digest)),
        "CKB payout differs from the original Spore or recipient"
    );
    Ok(json!({ "matches": true }))
}

#[cfg(test)]
#[path = "spore_tests.rs"]
mod tests;
