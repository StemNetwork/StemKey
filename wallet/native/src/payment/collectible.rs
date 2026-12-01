//! Wallet plans for the two live Cells of a native STEM collectible.

use super::{
    xudt::{Coin, fund},
    *,
};

#[path = "../../../../contracts/src/collectible_wire.rs"]
pub(super) mod wire;
use wire::{CONTENT, MAX_IMAGE_SIZE, MAX_STATE_SIZE, Metadata, State, TITLE};

type Live = (OutPoint, Cell);

#[derive(Clone, Copy, Eq, Ord, PartialEq, PartialOrd)]
struct Identity {
    editor: [u8; 32],
    seed: [u8; 36],
}

impl Identity {
    fn ty(self, program: &AssetProgram, role: u8) -> Script {
        account::script(&program.code_hash, ScriptHashType::Data, &wire::arguments(role, &self.editor, &self.seed))
    }

    fn id(self, program: &AssetProgram) -> String {
        hex(self.ty(program, TITLE).calc_script_hash().as_slice())
    }
}

#[derive(Default)]
struct Position {
    title: Option<Live>,
    content: Option<Live>,
}

impl Position {
    fn content(&self) -> Result<&Live> {
        self.content.as_ref().context("Collectible content is unavailable")
    }
}

fn positions(funds: &Funds, program: &AssetProgram) -> Result<BTreeMap<Identity, Position>> {
    let mut entries = BTreeMap::<_, Position>::new();
    let mut seen = HashSet::new();
    ensure!(funds.stem_cells.len() <= MAX_WALLET_CELLS, "Too many STEM Cells");
    for raw in &funds.stem_cells {
        let (point, record) = record::decode_cell(&unhex(raw)?)?;
        ensure!(seen.insert(point.clone()), "Duplicate STEM Cell");
        let cell = record.cell;
        let ty = {
            let mut types = cell.type_scripts();
            if types.len() != 1 {
                continue;
            }
            types.next().expect("one collectible Type")
        };
        if ty.code_hash() != program.code_hash || ty.hash_type() != ScriptHashType::Data.into() {
            continue;
        }
        let args = ty.args().raw_data();
        let Some((role, editor, seed)) = wire::identity(&args) else {
            continue;
        };
        let position = entries.entry(Identity { editor: *editor, seed: *seed }).or_default();
        let slot = if role == TITLE {
            ensure!(cell.data().is_empty(), "Malformed collectible title");
            &mut position.title
        } else {
            ensure!(cell.lock().calc_script_hash().as_slice() == editor, "Collectible editor differs from its Type");
            &mut position.content
        };
        ensure!(slot.replace((point, cell)).is_none(), "Duplicate live collectible role");
    }
    Ok(entries)
}

fn state_json(identity: Identity, program: &AssetProgram, state: &State<'_>, raw: &[u8]) -> Value {
    let data = state.metadata;
    let mut raw_properties = data.properties;
    let mut properties = Vec::new();
    while let Some((name, value, tail)) = wire::property(raw_properties) {
        properties.push(json!({"name": name, "value": value}));
        raw_properties = tail;
    }
    json!({"id": identity.id(program), "issuance_seed": issuance_seed(&identity.seed),
        "content_type_hash": hex(identity.ty(program, CONTENT).calc_script_hash().as_slice()),
        "editor": hex(&identity.editor), "name": data.name,
        "description": data.description, "artwork_link": data.artwork_link, "related_link": data.related_link,
        "properties": properties, "image_size": data.image.len(), "editable": state.editable, "retired": state.retired,
        "revision": state.revision.to_string(), "state_hash": hex(&blake2b_256(raw))})
}

pub(crate) fn catalog(body: Value) -> Result<Value> {
    let funds: Funds = serde_json::from_value(body)?;
    funds.profile.validate()?;
    let program = funds.profile.collectible.as_ref().context("No collectible program is configured")?;
    let owner = account::stem_lock(&funds.profile.stem.lock_code, funds.sender()?);
    let mut rows = Vec::new();
    for (identity, position) in positions(&funds, program)? {
        let (_, content) = position.content()?;
        let held = position.title.as_ref().is_some_and(|(_, title)| title.lock() == owner);
        let controls = content.lock() == owner;
        if !held && !controls {
            continue;
        }
        let raw = content.data();
        let state = State::decode(&raw).context("Malformed collectible content")?;
        ensure!(state.retired == position.title.is_none(), "Collectible title and content disagree");
        let mut row = state_json(identity, program, &state, &raw);
        row["held"] = json!(held);
        row["controls"] = json!(controls);
        if !state.metadata.image.is_empty() {
            row["image"] = json!(hex(state.metadata.image));
        }
        rows.push(row);
    }
    Ok(json!(rows))
}

#[derive(Deserialize, Clone, Copy, PartialEq)]
#[serde(rename_all = "snake_case")]
enum Operation {
    Create,
    Edit,
    Send,
    Burn,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Property {
    name: String,
    value: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Definition {
    name: String,
    description: String,
    artwork_link: String,
    related_link: String,
    properties: Vec<Property>,
    image: Option<String>,
}

impl Definition {
    fn encode(&self, revision: u64, editable: bool, retained_image: &[u8]) -> Result<Vec<u8>> {
        ensure!(self.properties.len() <= 16, "Enter at most 16 properties");
        let mut properties = Vec::new();
        for entry in &self.properties {
            ensure!(entry.name.len() <= 64 && entry.value.len() <= 128, "A property is too long");
            properties.extend([entry.name.len() as u8, entry.value.len() as u8]);
            properties.extend(entry.name.as_bytes());
            properties.extend(entry.value.as_bytes());
        }
        let replaced = self
            .image
            .as_deref()
            .map(|text| {
                ensure!(text.len() <= MAX_IMAGE_SIZE * 2 + 2, "Embedded artwork may be at most 32 KiB");
                unhex(text)
            })
            .transpose()?;
        let state = State {
            revision,
            editable,
            retired: false,
            metadata: Metadata {
                name: &self.name,
                description: &self.description,
                artwork_link: &self.artwork_link,
                related_link: &self.related_link,
                properties: &properties,
                image: replaced.as_deref().unwrap_or(retained_image),
            },
        };
        encode_state(&state)
    }
}

fn encode_state(state: &State<'_>) -> Result<Vec<u8>> {
    let mut output = vec![0; MAX_STATE_SIZE];
    let len = state.encode(&mut output).context("Check the artwork, name, links and unique property names")?;
    output.truncate(len);
    Ok(output)
}

fn typed_cell(lock: Script, ty: Script, raw: &[u8], capacity: u64) -> Result<Cell> {
    Cell::new(capacity, lock, vec![ty], Bytes::copy_from_slice(raw))
}

pub(crate) fn plan(body: Value, key: Option<&WalletKey>) -> Result<Value> {
    let operation: Operation = serde_json::from_value(body["operation"].clone()).context("Unknown collectible action")?;
    let draft: Draft = serde_json::from_value(body.clone())?;
    let profile = &draft.funds.profile;
    profile.validate()?;
    let program = profile.collectible.as_ref().context("No collectible program is configured")?;
    let args = draft.funds.sender()?;
    ensure!(key.is_none_or(|key| account::arguments(key) == args), "Wallet owner changed");
    let sender = account::stem_lock(&profile.stem.lock_code, args);
    let fee = amount(&draft.fee)?;
    ensure!(fee > 0, "Network fee must be positive");
    let policy = draft.policy();
    let plain_min = policy.bond(plain_stem(0, sender.clone())?.as_slice().len())?;
    let plain = draft.funds.stem()?.into_iter().map(|item| coin(item)).collect();
    let mut selected = Vec::new();
    let mut outputs = Vec::new();
    let mut bond = 0;
    let mut released = 0;
    let mut previous = None;
    let mut previous_artwork = None;
    let parse_definition = || serde_json::from_value::<Definition>(body["definition"].clone()).context("Missing collectible content");

    let (identity, raw, funding) = if operation == Operation::Create {
        let raw = parse_definition()?.encode(0, body["editable"].as_bool().context("Choose the editing permission")?, &[])?;
        let mut identity = Identity { editor: sender.calc_script_hash().unpack(), seed: [0; 36] };
        let title_bond = policy.bond(typed_cell(sender.clone(), identity.ty(program, TITLE), &[], 0)?.as_slice().len())?;
        let content_bond = policy.bond(typed_cell(sender.clone(), identity.ty(program, CONTENT), &raw, 0)?.as_slice().len())?;
        bond = total([title_bond, content_bond])?;
        let funding = fund(selected, plain, total([fee, bond])?, 0, plain_min)?;
        identity.seed = funding.inputs.first().context("Select a creation seed Cell")?.0.as_slice().try_into()?;
        outputs.push(typed_cell(sender.clone(), identity.ty(program, TITLE), &[], title_bond)?);
        outputs.push(typed_cell(sender.clone(), identity.ty(program, CONTENT), &raw, content_bond)?);
        (identity, raw, funding)
    } else {
        let id = body["collectible_id"].as_str().context("Select a collectible")?;
        let (identity, position) = positions(&draft.funds, program)?
            .into_iter()
            .find(|(identity, _)| identity.id(program) == id)
            .context("Collectible Cells are unavailable")?;
        let content = position.content()?.clone();
        let before = content.1.data();
        let state = State::decode(&before).context("Malformed collectible content")?;
        ensure!(!state.retired && position.title.is_some(), "The collectible has been retired");
        let mut updated = before.to_vec();
        let spend_title = matches!(operation, Operation::Send | Operation::Burn);
        if spend_title {
            let title = position.title.unwrap();
            ensure!(title.1.lock() == sender, "This account does not hold the collectible title");
            if operation == Operation::Send {
                let recipient = stem_spaces::recipient(profile, draft.recipient.trim())?.0;
                let ty = identity.ty(program, TITLE);
                let minimum = policy.bond(typed_cell(recipient.clone(), ty.clone(), &[], 0)?.as_slice().len())?;
                bond = title.1.capacity().max(minimum);
                outputs.push(typed_cell(recipient, ty, &[], bond)?);
            } else {
                released = title.1.capacity();
            }
            selected.push(coin(title));
        }
        if operation != Operation::Send {
            ensure!(content.1.lock() == sender, "This account does not control collectible content");
            ensure!(
                body["expected_state"].as_str() == Some(&hex(&blake2b_256(&before))),
                "Collectible content changed. Reopen it before reviewing."
            );
            updated = if operation == Operation::Edit {
                ensure!(state.editable, "This collectible has fixed content");
                let next = parse_definition()?.encode(
                    state.revision.checked_add(1).context("Revision limit reached")?,
                    true,
                    state.metadata.image,
                )?;
                let updated = State::decode(&next).context("Invalid updated content")?;
                ensure!(updated.metadata != state.metadata, "Change at least one collectible field");
                let image_changed = updated.metadata.image != state.metadata.image;
                previous = Some((state_json(identity, program, &state, &before), image_changed));
                if key.is_none() && image_changed && !state.metadata.image.is_empty() {
                    previous_artwork = Some(hex(state.metadata.image));
                }
                next
            } else {
                encode_state(&State { retired: true, ..state })?
            };
            let ty = identity.ty(program, CONTENT);
            let current_cap = content.1.capacity();
            let required = policy.bond(typed_cell(sender.clone(), ty.clone(), &updated, 0)?.as_slice().len())?;
            bond = required.saturating_sub(current_cap);
            outputs.push(typed_cell(sender.clone(), ty, &updated, current_cap.max(required))?);
            selected.push(coin(content));
        }
        let target = total(outputs.iter().map(Cell::capacity).chain([fee]))?;
        let funding = fund(selected, plain, target, 0, plain_min)?;
        (identity, updated, funding)
    };
    if funding.plain_change != 0 {
        outputs.push(plain_stem(funding.plain_change, sender.clone())?);
    }
    let state = State::decode(&raw).context("Malformed collectible content")?;
    let mut collectible = state_json(identity, program, &state, &raw);
    collectible["released"] = json!(released.to_string());
    if let Some((previous, image_changed)) = previous {
        collectible["previous"] = previous;
        collectible["image_changed"] = json!(image_changed);
    }
    let dep = OutPoint::from(program.dep.clone());
    let code = code_cell(body["collectible_code"].as_str(), &dep, &program.code_hash)?;
    let (id, change, points, transaction, _) =
        draft.stem_plan(&sender, funding.inputs, outputs, vec![(dep, code)], None, None, funding.plain_change, key)?;
    Ok(json!({"id": id, "amount": bond.to_string(), "fee": fee.to_string(), "change": change.to_string(), "inputs": points,
        "transaction": transaction, "collectible": collectible, "artwork": key.is_none().then(|| hex(state.metadata.image)),
        "previous_artwork": previous_artwork}))
}

fn coin(item: Live) -> Coin<Live> {
    Coin { capacity: item.1.capacity(), item, units: 0 }
}
