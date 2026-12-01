use super::{polytype_attachment::build_contract, *};

#[path = "../../contracts/src/capped_token_wire.rs"]
mod wire;
use wire::{CONTROLLER, HOLDING, MAX_STATE_SIZE, Metadata, Supply, arguments};

#[test]
fn capped_tokens_execute_creation_mint_transfer_and_permanent_burn() -> Result<()> {
    let mut fixture = Fixture::new()?;
    let program = build_contract("--bin", "stem-capped-token")?;
    let code = blake2b_256(&program);
    let code_point = OutPoint::new([17; 32].pack(), 0);
    let code_cell = Cell::new(Cell::minimum_capacity(&fixture.lock, &[], program.len())?, fixture.lock.clone(), vec![], program)?;
    fixture.spec.development_cells.push((code_point.clone(), code_cell));
    fixture.deps.push(CellDep::new_builder().out_point(code_point).build());
    let foreign = fixture.lock.clone().as_builder().args(Bytes::from(vec![19; 20])).build();
    let seed = fixture.spend.as_slice().try_into()?;
    let ty = |role| {
        Script::new_builder()
            .code_hash(code)
            .hash_type(ScriptHashType::Data)
            .args(Bytes::copy_from_slice(&arguments(role, seed)))
            .build()
    };
    let (holding, controller) = (ty(HOLDING), ty(CONTROLLER));
    assert_eq!(wire::identity(&holding.args().raw_data()), Some((HOLDING, seed)));
    let definition =
        Metadata { name: "Studio credits", symbol: "STUDIO", uri: "https://studio.example/credits", decimals: 1, cap: 150 };
    let make = |inputs: &[(OutPoint, Cell)], states: &[(&Script, Supply)], balances: &[(&Script, u128)]| -> Result<Transaction> {
        let mut outputs = Vec::new();
        let fixed = 4_000_000_000;
        for (owner, state) in states {
            let mut raw = [0; MAX_STATE_SIZE];
            let len = state.encode(&mut raw).context("invalid test controller state")?;
            assert_eq!(Supply::decode(&raw[..len]), Some(*state));
            outputs.push(Cell::new(fixed, (*owner).clone(), vec![controller.clone()], Bytes::copy_from_slice(&raw[..len]))?);
        }
        for (owner, amount) in balances {
            outputs.push(Cell::new(fixed, (*owner).clone(), vec![holding.clone()], Bytes::copy_from_slice(&amount.to_le_bytes()))?);
        }
        let change = inputs.iter().map(|(_, cell)| cell.capacity()).sum::<u64>() - fixed * outputs.len() as u64 - FEE;
        outputs.push(Cell::new(change, fixture.lock.clone(), vec![], Bytes::new())?);
        fixture.seal(Transaction::new(
            fixture.deps.clone(),
            vec![],
            inputs.iter().map(|(point, _)| CellInput::new(point.clone(), None)).collect(),
            outputs,
            vec![],
        )?)
    };
    let outputs = |tx: &Transaction| {
        tx.outputs()
            .enumerate()
            .map(|(index, cell)| (OutPoint::new(tx.id(&fixture.spec.network), index as u32), cell))
            .collect::<Vec<_>>()
    };
    let directory = tempfile::tempdir()?;
    let mut store = Store::open(directory.path(), &fixture.spec, Retention::Archive)?;
    let initial = Supply { metadata: definition, issued: 100, burned: 0 };
    let seed_cell = fixture.spec.development_cells.iter().find(|(point, _)| *point == fixture.spend).unwrap();
    for (states, balances) in [
        (vec![], vec![(&fixture.lock, 100)]),
        (vec![(&fixture.lock, initial), (&fixture.lock, initial)], vec![(&fixture.lock, 100)]),
        (vec![(&fixture.lock, initial)], vec![(&fixture.lock, 99)]),
    ] {
        assert!(store.check(&make(std::slice::from_ref(seed_cell), &states, &balances)?).is_err());
    }
    let issue = make(std::slice::from_ref(seed_cell), &[(&fixture.lock, initial)], &[(&fixture.lock, 100)])?;
    store.commit(store.prepare(std::slice::from_ref(&issue), TIME + 1, false)?)?;
    let created = outputs(&issue);

    let minted = initial.after(0, 50).unwrap();
    let mint_inputs = [created[0].clone(), created[2].clone()];
    let changed_cap = Supply { metadata: Metadata { cap: 200, ..definition }, ..minted };
    assert!(store.check(&make(&mint_inputs, &[(&fixture.lock, changed_cap)], &[(&fixture.lock, 50)])?).is_err());
    assert!(store.check(&make(&mint_inputs, &[(&foreign, minted)], &[(&fixture.lock, 50)])?).is_err());
    let mint = make(&mint_inputs, &[(&fixture.lock, minted)], &[(&fixture.lock, 50)])?;
    store.commit(store.prepare(std::slice::from_ref(&mint), TIME + 2, false)?)?;
    let after_mint = outputs(&mint);

    let transfer_inputs = [created[1].clone(), after_mint[1].clone(), after_mint[2].clone()];
    assert!(store.check(&make(&transfer_inputs, &[], &[(&fixture.lock, 149)])?).is_err());
    let transfer = make(&transfer_inputs, &[], &[(&foreign, 30), (&fixture.lock, 120)])?;
    store.commit(store.prepare(std::slice::from_ref(&transfer), TIME + 3, false)?)?;
    let transferred = outputs(&transfer);

    let burned = minted.after(120, 100).unwrap();
    assert_eq!((burned.issued, burned.burned), (150, 20));
    let burn = make(
        &[after_mint[0].clone(), transferred[1].clone(), transferred[2].clone()],
        &[(&fixture.lock, burned)],
        &[(&fixture.lock, 100)],
    )?;
    store.commit(store.prepare(std::slice::from_ref(&burn), TIME + 4, false)?)?;
    let after_burn = outputs(&burn);
    assert!(burned.after(0, 1).is_none());
    let cap_unchanged = make(&[after_burn[0].clone(), after_burn[2].clone()], &[(&fixture.lock, burned)], &[(&fixture.lock, 1)])?;
    assert!(store.check(&cap_unchanged).is_err());
    let end = store.tip().context.height;
    assert_eq!(end, 4);
    assert!(store.prove_cell(&transferred[0].0)?.0.is_some());
    Ok(())
}
