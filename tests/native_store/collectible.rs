use super::{polytype_attachment::build_contract, *};

#[path = "../../contracts/src/collectible_wire.rs"]
mod wire;
use wire::{CONTENT, MAX_STATE_SIZE, Metadata, State, TITLE, arguments};

#[test]
fn collectible_metadata_roundtrips_links_and_unique_properties() -> Result<()> {
    let state = State {
        revision: 0,
        editable: true,
        retired: false,
        metadata: Metadata {
            name: "Northern Light · 北极光",
            description: "First edition\nCobalt and mint",
            artwork_link: "ipfs://example",
            related_link: "https://studio.example/credits",
            properties: b"\x07\x04Edition2026\x05\x06ColorCobalt",
            image: &[],
        },
    };
    let mut raw = [0; MAX_STATE_SIZE];
    let len = state.encode(&mut raw).context("Fixture metadata is invalid")?;
    assert_eq!(State::decode(&raw[..len]), Some(state));
    assert!(State::decode(&raw[..len - 1]).is_none());
    let invalid = State { metadata: Metadata { properties: b"\x07\x04Edition2026\x07\x04edition2027", ..state.metadata }, ..state };
    assert!(invalid.encode(&mut raw).is_none());
    Ok(())
}

#[test]
fn native_collectible_editor_survives_transfer_and_burn_retains_final_artwork() -> Result<()> {
    let mut fixture = Fixture::new()?;
    let program = build_contract("--bin", "stem-collectible")?;
    let hash = blake2b_256(&program);
    let dep = OutPoint::new([96; 32].pack(), 0);
    let cell = Cell::new(Cell::minimum_capacity(&fixture.lock, &[], program.len())?, fixture.lock.clone(), vec![], program)?;
    fixture.spec.development_cells.push((dep.clone(), cell));
    fixture.deps.push(CellDep::new_builder().out_point(dep).build());
    let alt = Privkey::from_slice(&[77; 32]);
    let recipient =
        fixture.lock.clone().as_builder().args(Bytes::copy_from_slice(&blake2b_256(alt.pubkey()?.serialize())[..20])).build();
    let editor = fixture.lock.calc_script_hash().unpack();
    let scripts = |seed: &OutPoint| {
        let make = |role| {
            Script::new_builder()
                .code_hash(hash)
                .hash_type(ScriptHashType::Data)
                .args(Bytes::copy_from_slice(&arguments(role, &editor, seed.as_slice().try_into().unwrap())))
                .build()
        };
        (make(TITLE), make(CONTENT))
    };
    let (title, artwork) = scripts(&fixture.spend);
    assert!(wire::identity(&title.args().raw_data()).is_some());
    let initial = State {
        revision: 0,
        editable: true,
        retired: false,
        metadata: Metadata {
            name: "Northern Light",
            description: "First edition",
            artwork_link: "ipfs://example",
            related_link: "",
            properties: &[],
            image: &[],
        },
    };
    let typed = |owner: &Script, ty: &Script, cap, data| Cell::new(cap, owner.clone(), vec![ty.clone()], data);
    let state_cell = |owner: &Script, ty: &Script, data: State<'_>| {
        let mut raw = [0; MAX_STATE_SIZE];
        let len = data.encode(&mut raw).context("Malformed fixture state")?;
        assert_eq!(State::decode(&raw[..len]), Some(data));
        typed(owner, ty, 4_000_000_000, Bytes::copy_from_slice(&raw[..len]))
    };
    let sign = |key: &Privkey, lock: &Script, inputs: &[(OutPoint, Cell)], outputs: Vec<Cell>| -> Result<Transaction> {
        let tx = Transaction::new(
            fixture.deps.clone(),
            vec![],
            inputs.iter().map(|(point, _)| CellInput::new(point.clone(), None)).collect(),
            outputs,
            vec![],
        )?;
        let digest = tx.signing_digest(
            &fixture.spec.network,
            0,
            lock,
            |point| {
                inputs
                    .iter()
                    .chain(&fixture.spec.development_cells)
                    .find(|(candidate, _)| candidate == point)
                    .map(|(_, cell)| cell.clone())
                    .context("Missing fixture Cell")
            },
            |_| anyhow::bail!("No Header Dep expected"),
        )?;
        tx.with_witnesses(vec![GroupWitness {
            group_index: 0,
            proof_data: Bytes::new(),
            seal: Bytes::from(key.sign_recoverable(&digest.unpack())?.serialize()),
        }])
    };
    let make = |inputs: &[(OutPoint, Cell)], mut outputs: Vec<Cell>| -> Result<Transaction> {
        let change =
            inputs.iter().map(|(_, cell)| cell.capacity()).sum::<u64>() - outputs.iter().map(Cell::capacity).sum::<u64>() - FEE;
        outputs.push(Cell::new(change, fixture.lock.clone(), vec![], Bytes::new())?);
        sign(&fixture.key, &fixture.lock, inputs, outputs)
    };
    let outputs = |tx: &Transaction| {
        tx.outputs().enumerate().map(|(i, cell)| (OutPoint::new(tx.id(&fixture.spec.network), i as u32), cell)).collect::<Vec<_>>()
    };
    let temporary = tempfile::tempdir()?;
    let mut store = Store::open(temporary.path(), &fixture.spec, Retention::Archive)?;
    let first = fixture.spec.development_cells.iter().find(|(key, _)| *key == fixture.spend).unwrap().clone();
    let seed = std::slice::from_ref(&first);
    let title_cell = typed(&fixture.lock, &title, 4_000_000_000, Bytes::new())?;
    assert!(store.check(&make(seed, vec![title_cell.clone()])?).is_err());
    let create = make(seed, vec![title_cell.clone(), state_cell(&fixture.lock, &artwork, initial)?])?;
    store.commit(store.prepare(std::slice::from_ref(&create), TIME + 1, false)?)?;
    let created = outputs(&create);
    let send = sign(&fixture.key, &fixture.lock, &created[..1], vec![typed(&recipient, &title, 4_000_000_000 - FEE, Bytes::new())?])?;
    store.commit(store.prepare(std::slice::from_ref(&send), TIME + 2, false)?)?;
    let sent = outputs(&send);

    let changed = State { revision: 1, metadata: Metadata { name: "Northern Light II", ..initial.metadata }, ..initial };
    let edit_inputs = [created[1].clone(), created[2].clone()];
    assert!(store.check(&make(&edit_inputs, vec![state_cell(&recipient, &artwork, changed)?])?).is_err());
    let skipped = State { revision: 2, ..changed };
    assert!(store.check(&make(&edit_inputs, vec![state_cell(&fixture.lock, &artwork, skipped)?])?).is_err());
    let edit = make(&edit_inputs, vec![state_cell(&fixture.lock, &artwork, changed)?])?;
    store.commit(store.prepare(std::slice::from_ref(&edit), TIME + 3, false)?)?;
    assert!(store.prove_cell(&sent[0].0)?.0.is_some());
    let edited = outputs(&edit);
    let ret = sign(&alt, &recipient, &sent, vec![typed(&fixture.lock, &title, 4_000_000_000 - 2 * FEE, Bytes::new())?])?;
    store.commit(store.prepare(std::slice::from_ref(&ret), TIME + 4, false)?)?;
    let returned = outputs(&ret);
    assert!(store.check(&make(&returned, vec![])?).is_err());
    let retire = State { retired: true, ..changed };
    let burn = make(&[returned[0].clone(), edited[0].clone()], vec![state_cell(&fixture.lock, &artwork, retire)?])?;
    store.commit(store.prepare(std::slice::from_ref(&burn), TIME + 5, false)?)?;
    let burned = outputs(&burn);
    assert!(store.prove_cell(&returned[0].0)?.0.is_none());
    let data = store.prove_cell(&burned[0].0)?.0.context("Missing retired state")?.cell.data();
    assert_eq!(State::decode(&data), Some(retire));
    assert!(store.check(&make(&burned, vec![state_cell(&fixture.lock, &artwork, skipped)?])?).is_err());

    let next = std::slice::from_ref(&edited[1]);
    let (fixed_title, fixed_art) = scripts(&edited[1].0);
    let create_fixed = make(
        next,
        vec![
            typed(&fixture.lock, &fixed_title, 4_000_000_000, Bytes::new())?,
            state_cell(&fixture.lock, &fixed_art, State { editable: false, ..initial })?,
        ],
    )?;
    store.commit(store.prepare(std::slice::from_ref(&create_fixed), TIME + 6, false)?)?;
    let fixed = outputs(&create_fixed);
    assert!(store.check(&make(&fixed[1..], vec![state_cell(&fixture.lock, &fixed_art, changed)?])?).is_err());
    Ok(())
}
