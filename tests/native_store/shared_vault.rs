use super::{polytype_attachment::build_contract, *};

#[path = "../../contracts/src/shared_vault_wire.rs"]
#[allow(dead_code)]
mod wire;

#[test]
fn stem_vault_lock_enforces_both_threshold_and_parent_time() -> Result<()> {
    let mut fixture = Fixture::new()?;
    let program = build_contract("--bin", "stem-shared-vault")?;
    let dep = OutPoint::new([97; 32].pack(), 0);
    let unlock = TIME + 1_000;
    let mut keys = [31, 32]
        .into_iter()
        .map(|seed| {
            let key = Privkey::from_slice(&[seed; 32]);
            let args: [u8; 20] = blake2b_256(key.pubkey()?.serialize())[..20].try_into().unwrap();
            Ok((args, key))
        })
        .collect::<Result<Vec<_>>>()?;
    keys.sort_unstable_by_key(|(args, _)| *args);
    let members = keys.iter().map(|(args, _)| *args).collect::<Vec<_>>();
    let mut policy = [0; wire::MAX_POLICY];
    let length = wire::write_policy(&mut policy, &[11; 32], &[12; 32], 2, unlock, &members).context("Invalid test policy")?;
    let lock = Script::new_builder()
        .code_hash(blake2b_256(&program))
        .hash_type(ScriptHashType::Data)
        .args(Bytes::copy_from_slice(&blake2b_256(&policy[..length])))
        .build();
    let script = Cell::new(Cell::minimum_capacity(&fixture.lock, &[], program.len())?, fixture.lock.clone(), vec![], program)?;
    let source = OutPoint::new([98; 32].pack(), 0);
    let output = Cell::new(FUND, lock.clone(), Vec::new(), Bytes::new())?;
    fixture.spec.development_cells.extend([(dep.clone(), script), (source.clone(), output)]);
    let proof = Bytes::from([&policy[..length], b"exact proposal"].concat());
    let make = |since, signers: &[u8]| -> Result<Transaction> {
        let tx = Transaction::new(
            vec![CellDep::new_builder().out_point(dep.clone()).build()],
            vec![],
            vec![CellInput::new(source.clone(), since)],
            vec![Cell::new(FUND - FEE, fixture.lock.clone(), vec![], Bytes::new())?],
            vec![],
        )?
        .with_witnesses(vec![GroupWitness { group_index: 0, proof_data: proof.clone(), seal: Bytes::new() }])?;
        let digest = tx.signing_digest(
            &fixture.spec.network,
            0,
            &lock,
            |point| {
                fixture
                    .spec
                    .development_cells
                    .iter()
                    .find(|(at, _)| at == point)
                    .map(|(_, cell)| cell.clone())
                    .context("Missing test Cell")
            },
            |_| anyhow::bail!("Unexpected header"),
        )?;
        let mut seals = Vec::new();
        for index in signers {
            seals.push(*index);
            seals.extend(keys[usize::from(*index)].1.sign_recoverable(&digest.unpack())?.serialize());
        }
        tx.with_witnesses(vec![GroupWitness { group_index: 0, proof_data: proof.clone(), seal: seals.into() }])
    };
    let root = tempfile::tempdir()?;
    let mut store = Store::open(root.path(), &fixture.spec, Retention::Archive)?;
    let signed = make(Some(Since::AbsoluteTime(unlock)), &[0, 1])?;
    assert!(format!("{:#}", store.check(&signed).unwrap_err()).contains("Since lock is immature"));
    let omitting_since = make(None, &[0, 1])?;
    assert!(store.prepare(&[omitting_since], unlock, false).is_err());
    store.commit(store.prepare(&[], unlock, false)?)?;
    assert!(store.check(&make(Some(Since::AbsoluteTime(unlock)), &[0])?).is_err());
    assert!(store.check(&make(Some(Since::AbsoluteTime(unlock)), &[0, 0])?).is_err());
    assert!(store.check(&make(Some(Since::AbsoluteTime(unlock)), &[1, 0])?).is_err());
    let mut witness = signed.witness(0).unwrap();
    witness.proof_data = [&policy[..length], b"edited proposal"].concat().into();
    assert!(store.check(&signed.with_witnesses(vec![witness])?).is_err());
    store.commit(store.prepare(std::slice::from_ref(&signed), unlock + 1, false)?)?;
    assert!(store.prove_cell(&source)?.0.is_none());
    let point = OutPoint::new(signed.id(&fixture.spec.network), 0);
    assert_eq!(store.prove_cell(&point)?.0.unwrap().cell.capacity(), FUND - FEE);
    Ok(())
}
