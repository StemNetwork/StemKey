use super::{polytype_attachment::build_contract, *};
use ckb_jsonrpc_types::OutPoint as JsonPoint;
use serde_json::{Value, json};
use stem_ledger::{ScriptGroupKind, derive_script_groups};
use stem_stake::{Member, jolteon::CommitteeChange};

#[path = "../../contracts/src/governance_wire.rs"]
#[allow(dead_code)]
mod wire;
use wire::{Action, Asset, Charter, Choice, Coin, Decision, Payment, Power, Role, Rules, State};

#[path = "../../contracts/src/capped_token_wire.rs"]
#[allow(dead_code)]
mod capped;
#[path = "../../contracts/src/collectible_wire.rs"]
#[allow(dead_code)]
mod title;

const CKB: u64 = 100_000_000;
const BOND: u64 = 10 * CKB;
type Row = (OutPoint, Cell);

struct TestCommunity {
    fixture: Fixture,
    treasury: Script,
    state_lock: Script,
    state_type: Script,
    seed: wire::Seed,
    accounts: Vec<(Script, Privkey, OutPoint)>,
}

impl TestCommunity {
    fn new() -> Result<Self> {
        let mut fixture = Fixture::new()?;
        let program = build_contract("--bin", "stem-governance")?;
        let dep = OutPoint::new([57; 32].pack(), 0);
        let code = blake2b_256(&program);
        let code_cell =
            Cell::new(Cell::minimum_capacity(&fixture.lock, &[], program.len())?, fixture.lock.clone(), vec![], program)?;
        fixture.spec.development_cells.push((dep.clone(), code_cell));
        fixture.deps.push(CellDep::new_builder().out_point(dep).build());
        let seed = fixture.spend.as_slice().try_into()?;
        let domain = |role| {
            Script::new_builder()
                .hash_type(ScriptHashType::Data)
                .code_hash(code)
                .args(Bytes::from(wire::arguments(&seed, role)))
                .build()
        };
        let mut accounts = vec![];
        for id in 1..=3 {
            let key = Privkey::from_slice(&[id; 32]);
            let args = blake2b_256(key.pubkey()?.serialize());
            let lock = fixture.lock.clone().as_builder().args(Bytes::copy_from_slice(&args[..20])).build();
            let point = OutPoint::new([id; 32].pack(), 0);
            fixture.spec.development_cells.push((point.clone(), Self::plain(500 * CKB, &lock)?));
            accounts.push((lock, key, point));
        }
        Ok(Self {
            fixture,
            treasury: domain(Role::Treasury),
            state_lock: domain(Role::StateLock),
            state_type: domain(Role::State),
            seed,
            accounts,
        })
    }

    fn plain(capacity: u64, lock: &Script) -> Result<Cell> {
        Cell::new(capacity, lock.clone(), vec![], Bytes::new())
    }

    fn state(&self, value: &State, capacity: u64) -> Result<Cell> {
        Cell::new(
            capacity,
            self.state_lock.clone(),
            vec![self.state_type.clone()],
            value.encode().context("encode community state")?.into(),
        )
    }

    fn escrow(&self, proposal: u64, owner: &Script) -> Script {
        self.state_type
            .clone()
            .as_builder()
            .args(Bytes::from(wire::arguments(&self.seed, Role::Escrow { proposal, owner: owner.calc_script_hash().unpack() })))
            .build()
    }

    fn genesis(&self, point: &OutPoint) -> Row {
        self.fixture.spec.development_cells.iter().find(|(key, _)| key == point).unwrap().clone()
    }

    fn tx(&self, inputs: &[Row], outputs: Vec<Cell>, action: Option<&Action>) -> Result<Transaction> {
        let groups = derive_script_groups(inputs.iter().map(|row| &row.1), &outputs)?;
        let tx = Transaction::new(
            self.fixture.deps.clone(),
            vec![],
            inputs.iter().map(|(point, _)| CellInput::new(point.clone(), None)).collect(),
            outputs,
            vec![],
        )?;
        let proof = action
            .map(|action| {
                let index = groups
                    .iter()
                    .position(|group| group.kind == ScriptGroupKind::Type && group.script == self.state_type)
                    .context("missing community Type group")?;
                Ok::<_, anyhow::Error>(GroupWitness {
                    group_index: index as u16,
                    seal: Bytes::new(),
                    proof_data: action.encode().context("encode vote command")?.into(),
                })
            })
            .transpose()?;
        let tx = tx.with_witnesses(proof.clone().into_iter().collect())?;
        let mut witnesses = Vec::new();
        for (index, group) in groups.iter().enumerate().filter(|(_, group)| group.kind == ScriptGroupKind::Lock) {
            let key = if group.script == self.fixture.lock {
                Some(&self.fixture.key)
            } else {
                self.accounts.iter().find(|(lock, _, _)| *lock == group.script).map(|(_, key, _)| key)
            };
            if let Some(key) = key {
                let digest = tx.signing_digest(
                    &self.fixture.spec.network,
                    index as u16,
                    &group.script,
                    |point| {
                        inputs
                            .iter()
                            .find(|(key, _)| key == point)
                            .map(|(_, cell)| cell.clone())
                            .or_else(|| {
                                self.fixture
                                    .spec
                                    .development_cells
                                    .iter()
                                    .find(|(key, _)| key == point)
                                    .map(|(_, cell)| cell.clone())
                            })
                            .context("missing signing material")
                    },
                    |_| anyhow::bail!("no header dependencies"),
                )?;
                witnesses.push(GroupWitness {
                    group_index: index as u16,
                    proof_data: Bytes::new(),
                    seal: Bytes::from(key.sign_recoverable(&digest.unpack())?.serialize()),
                });
            }
        }
        witnesses.extend(proof);
        tx.with_witnesses(witnesses)
    }

    fn spend(&self, inputs: &[Row], mut outputs: Vec<Cell>, payer: &Script, action: &Action) -> Result<Transaction> {
        let change = inputs.iter().map(|row| row.1.capacity()).sum::<u64>() - outputs.iter().map(Cell::capacity).sum::<u64>() - FEE;
        outputs.push(Self::plain(change, payer)?);
        self.tx(inputs, outputs, Some(action))
    }

    fn row(&self, tx: &Transaction, index: u32) -> Row {
        (OutPoint::new(tx.id(&self.fixture.spec.network), index), tx.outputs().nth(index as usize).unwrap())
    }
}

fn coin(cell: &Cell) -> Coin {
    Coin {
        capacity: cell.capacity(),
        type_hash: cell.type_scripts().next().map(|ty| ty.calc_script_hash().unpack()),
        data_hash: cell.data_hash().unpack(),
        token_units: cell.data().as_ref().try_into().ok().map(u128::from_le_bytes),
    }
}

fn rules(power: Power, quorum: u128, proposal_power: u128) -> Rules {
    Rules {
        power,
        quorum,
        proposal_power,
        support_bps: 6_000,
        duration_ms: 60_000,
        unlock_at_ms: TIME + 70_000,
        proposal_bond: BOND,
        vote_bond: BOND,
    }
}

fn charter(rules: Rules) -> Charter {
    Charter { name: "Studio collective".into(), purpose: "Fund shared experiments".into(), rules }
}

fn commit(store: &mut Store, tx: &Transaction, time: u64) -> Result<()> {
    store.commit(store.prepare(std::slice::from_ref(tx), time, false)?)?;
    Ok(())
}

fn rejected(store: &Store, tx: &Transaction) {
    let failure = match store.check(tx) {
        Ok(_) => panic!("invalid governance transaction entered the mempool"),
        Err(failure) => format!("{failure:#}"),
    };
    assert!(failure.contains("89"), "{failure}");
}

#[test]
fn governance_binds_weight_deadline_treasury_and_refunds_on_stem() -> Result<()> {
    let dao = TestCommunity::new()?;
    let owner = &dao.fixture.lock;
    let (opponent, _, payment_fund) = &dao.accounts[0];
    let (abstainer, _, abstain_fund) = &dao.accounts[1];
    let (beneficiary, _, _) = &dao.accounts[2];
    let initial = State::initial(charter(rules(Power::Capacity, 250 * u128::from(CKB), 100 * u128::from(CKB)))).unwrap();
    let directory = tempfile::tempdir()?;
    let mut store = Store::open(directory.path(), &dao.fixture.spec, Retention::Archive)?;
    let seed = dao.genesis(&dao.fixture.spend);
    let deposit = dao.tx(
        &[seed],
        vec![
            dao.state(&initial, 30 * CKB)?,
            TestCommunity::plain(300 * CKB, &dao.treasury)?,
            TestCommunity::plain(670 * CKB - FEE, owner)?,
        ],
        None,
    )?;
    commit(&mut store, &deposit, TIME + 1)?;
    let funds = dao.row(&deposit, 1);
    let unsafe_spend = dao.tx(std::slice::from_ref(&funds), vec![TestCommunity::plain(funds.1.capacity() - FEE, owner)?], None)?;
    rejected(&store, &unsafe_spend);

    let payment = Payment { lock_script: beneficiary.as_slice().to_vec(), asset: Asset::Capacity, amount: 200 * u128::from(CKB) };
    let owner_hash = owner.calc_script_hash().unpack();
    let propose = Action::Propose {
        owner_lock: owner.as_slice().to_vec(),
        opens_ms: TIME + 1,
        title: "Fund the studio".into(),
        details: "Reserve capacity for the print shop.".into(),
        decision: Decision::Payment(payment),
    };
    let backing = TestCommunity::plain(150 * CKB, &dao.escrow(1, owner))?;
    let stake = wire::vote_stake(&Power::Capacity, &[coin(&backing)]).unwrap();
    let (proposed, effect) = initial.apply(&propose, TIME + 1, Some(stake.clone())).unwrap();
    let propose_inputs = [dao.row(&deposit, 0), dao.row(&deposit, 2)];
    let proposed_capacity = effect.capacity(propose_inputs[0].1.capacity()).unwrap();
    let fake_stake = TestCommunity::plain(140 * CKB, &dao.escrow(1, owner))?;
    let fake = dao.spend(&propose_inputs, vec![dao.state(&proposed, proposed_capacity)?, fake_stake], owner, &propose)?;
    rejected(&store, &fake);
    let motion = dao.spend(&propose_inputs, vec![dao.state(&proposed, proposed_capacity)?, backing], owner, &propose)?;
    commit(&mut store, &motion, TIME + 2)?;
    let original_escrow = dao.row(&motion, 1);
    let duplicate = Action::Vote { proposal: 1, owner: owner_hash, choice: Choice::Against };
    assert!(proposed.apply(&duplicate, TIME + 2, Some(stake)).is_none());

    let vote = |current: &State, state: Row, lock: &Script, payer: &OutPoint, amount, choice, now| -> Result<_> {
        let action = Action::Vote { proposal: 1, owner: lock.calc_script_hash().unpack(), choice };
        let escrow = TestCommunity::plain(amount, &dao.escrow(1, lock))?;
        let stake = wire::vote_stake(&Power::Capacity, &[coin(&escrow)]).unwrap();
        let (next, effect) = current.apply(&action, now, Some(stake)).unwrap();
        let state_capacity = effect.capacity(state.1.capacity()).unwrap();
        let transaction =
            dao.spend(&[state, dao.genesis(payer)], vec![dao.state(&next, state_capacity)?, escrow], lock, &action)?;
        Ok((next, transaction))
    };
    let (contested, against) = vote(&proposed, dao.row(&motion, 0), opponent, payment_fund, 80 * CKB, Choice::Against, TIME + 2)?;
    assert_eq!(contested.proposal(1).unwrap().passed(), Some(false));
    commit(&mut store, &against, TIME + 3)?;
    let (tallied, abstain) = vote(&contested, dao.row(&against, 0), abstainer, abstain_fund, 50 * CKB, Choice::Abstain, TIME + 3)?;
    assert_eq!(tallied.proposal(1).unwrap().passed(), Some(true));
    commit(&mut store, &abstain, TIME + 4)?;
    let closed = tallied.proposal(1).unwrap().closes_ms;
    let unlock = tallied.charter.rules.unlock_at_ms;
    let execute = Action::Execute { proposal: 1 };
    let release = Action::Release { proposal: 1, owner: owner_hash };
    let (settled, refund) = tallied.apply(&release, closed, None).unwrap();
    assert_eq!(settled.proposal(1).unwrap().totals(), tallied.proposal(1).unwrap().totals());
    let release_inputs = [dao.row(&abstain, 0), original_escrow.clone(), dao.row(&motion, 2)];
    let refunded_capacity = refund.capacity(release_inputs[0].1.capacity()).unwrap();
    let settle = |refund_owner: &Script, returned| -> Result<_> {
        dao.spend(
            &release_inputs,
            vec![
                dao.state(&settled, refunded_capacity)?,
                TestCommunity::plain(BOND, refund_owner)?,
                TestCommunity::plain(returned, owner)?,
            ],
            owner,
            &release,
        )
    };
    rejected(&store, &settle(owner, 150 * CKB)?);
    store.commit(store.prepare(&[], closed, false)?)?;
    rejected(&store, &settle(beneficiary, 150 * CKB)?);
    rejected(&store, &settle(owner, 149 * CKB)?);
    let settled_tx = settle(owner, 150 * CKB)?;
    commit(&mut store, &settled_tx, closed + 1)?;
    assert!(store.prove_cell(&original_escrow.0)?.0.is_none());

    let (paid, _) = settled.apply(&execute, unlock, None).unwrap();
    let payout_inputs = [dao.row(&settled_tx, 0), funds.clone(), dao.row(&settled_tx, 3)];
    let payout = |target: &Script, returned| -> Result<_> {
        dao.spend(
            &payout_inputs,
            vec![
                dao.state(&paid, payout_inputs[0].1.capacity())?,
                TestCommunity::plain(200 * CKB, target)?,
                TestCommunity::plain(returned, &dao.treasury)?,
            ],
            owner,
            &execute,
        )
    };
    rejected(&store, &payout(beneficiary, 100 * CKB)?);
    store.commit(store.prepare(&[], unlock, false)?)?;
    rejected(&store, &payout(opponent, 100 * CKB)?);
    rejected(&store, &payout(beneficiary, 99 * CKB)?);
    let verified = payout(beneficiary, 100 * CKB)?;
    commit(&mut store, &verified, unlock + 1)?;
    assert_eq!(store.prove_cell(&dao.row(&verified, 1).0)?.0.unwrap().cell.lock(), *beneficiary);
    assert!(paid.apply(&execute, unlock + 1, None).is_none());

    let archive = Action::Archive { proposal: 1 };
    assert!(paid.apply(&archive, unlock + 1, None).is_none());
    let mut state = paid;
    let mut last = verified;
    for (voter, escrow_row) in [(opponent, dao.row(&against, 1)), (abstainer, dao.row(&abstain, 1))] {
        let release = Action::Release { proposal: 1, owner: voter.calc_script_hash().unpack() };
        let (next, effect) = state.apply(&release, unlock + 1, None).unwrap();
        let value = last.outputs().next().unwrap().capacity();
        let returned = TestCommunity::plain(escrow_row.1.capacity(), voter)?;
        let payer = dao.row(&last, last.outputs().len() as u32 - 1);
        last = dao.spend(
            &[dao.row(&last, 0), escrow_row, payer],
            vec![dao.state(&next, effect.capacity(value).unwrap())?, TestCommunity::plain(BOND, voter)?, returned],
            owner,
            &release,
        )?;
        let now = store.tip().context.timestamp_ms;
        commit(&mut store, &last, now + 1)?;
        state = next;
    }
    let (archived, effect) = state.apply(&archive, unlock + 1, None).unwrap();
    let capacity = effect.capacity(last.outputs().next().unwrap().capacity()).unwrap();
    assert_eq!(capacity, 30 * CKB);
    assert_eq!(archived.next_proposal, 2);
    assert!(archived.proposals.is_empty());
    let close = dao.spend(
        &[dao.row(&last, 0), dao.row(&last, 3)],
        vec![dao.state(&archived, capacity)?, TestCommunity::plain(BOND, owner)?],
        owner,
        &archive,
    )?;
    let now = store.tip().context.timestamp_ms;
    commit(&mut store, &close, now + 1)?;
    Ok(())
}

fn hex(bytes: &[u8]) -> String {
    format!("0x{}", hex::encode(bytes))
}

fn material(row: &Row) -> String {
    hex(&record::encode_cell(
        &row.0,
        &stem_ledger::LiveCell {
            cell: row.1.clone(),
            origin: stem_ledger::Origin { height: 0, timestamp_ms: 0, context_id: Default::default() },
        },
    ))
}

fn wallet_transaction(body: &Value, secret: &[u8]) -> Result<(Value, Transaction)> {
    let preview = stem_wallet_android::request("governance_prepare", body.clone(), &[])?;
    let signed = stem_wallet_android::request("governance_sign", body.clone(), secret)?;
    let raw = signed["transaction"].as_str().context("No signed governance transaction")?;
    let tx = Transaction::from_slice(&hex::decode(raw.trim_start_matches("0x"))?)?;
    assert_eq!(preview["id"], signed["id"]);
    assert_eq!(preview["community_id"], signed["community_id"]);
    assert_eq!(preview["inputs"], signed["inputs"]);
    Ok((preview, tx))
}

#[test]
fn governance_wallet_locks_pays_and_refunds_native_token_and_collectible_cells() -> Result<()> {
    const OWNER: &[u8] = b"abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
    const PAYEE: &[u8] = b"legal winner thank year wave sausage worth useful legal winner thank yellow";
    for collectible in [false, true] {
        let mut fixture = Fixture::new()?;
        fixture.spec.limits.transaction_cycles = 30_000_000;
        let lock_code_point = fixture.spec.development_cells[0].0.clone();
        let lock_code = fixture.spec.development_cells[0].clone();
        let deposit = |tag: u8, program: Bytes| -> Result<Row> {
            let point = OutPoint::new([tag; 32].pack(), 0);
            let capacity = Cell::minimum_capacity(&fixture.lock, &[], program.len())?;
            Ok((point, Cell::new(capacity, fixture.lock.clone(), vec![], program)?))
        };
        let governance = deposit(51, build_contract("--bin", "stem-governance")?)?;
        let program = deposit(52, build_contract("--bin", if collectible { "stem-collectible" } else { "stem-capped-token" })?)?;
        let governance_hash = governance.1.data_hash().clone();
        let asset_hash = program.1.data_hash().clone();
        let funding = OutPoint::new([53; 32].pack(), 0);
        let seed = funding.as_slice().try_into()?;
        let treasury = Script::new_builder()
            .hash_type(ScriptHashType::Data)
            .code_hash(governance_hash.clone())
            .args(Bytes::from(wire::arguments(seed, Role::Treasury)))
            .build();
        let committee =
            CommitteeChange { epoch: 0, activation_height: 1, members: vec![Member { key: [0x66; 32], power: 1 }] }.encode();
        let mut profile = json!({"version": 1, "name": "STEM community",
            "ckb": {"rpc": "https://ckb.invalid", "hrp": "ckt", "genesis": hex(&[1; 32]),
                "secp_dep": JsonPoint::from(OutPoint::new([60; 32].pack(), 0))},
            "stem": {"host": "stem.invalid", "port": 4000, "genesis": hex(&[4; 32]), "network": hex(fixture.spec.network.as_slice()),
                "committee": hex(&committee), "lock_code": hex(fixture.lock.code_hash().as_slice()), "lock_dep": JsonPoint::from(lock_code_point)},
            "governance": {"code_hash": hex(governance_hash.as_slice()), "dep": JsonPoint::from(governance.0.clone())}
        });
        let owner = stem_wallet_android::request("account", profile.clone(), OWNER)?;
        let payee = stem_wallet_android::request("account", profile.clone(), PAYEE)?;
        let owner_lock = fixture
            .lock
            .clone()
            .as_builder()
            .args(Bytes::from(hex::decode(owner["args"].as_str().unwrap().trim_start_matches("0x"))?))
            .build();
        let asset_type = |tag| {
            let asset_seed = [tag; 36];
            let args = if collectible {
                title::arguments(title::TITLE, &owner_lock.calc_script_hash().unpack(), &asset_seed).to_vec()
            } else {
                capped::arguments(capped::HOLDING, &asset_seed).to_vec()
            };
            Script::new_builder().hash_type(ScriptHashType::Data).code_hash(asset_hash.clone()).args(Bytes::from(args)).build()
        };
        let mut vote_type = asset_type(90);
        let mut spare_type = asset_type(92);
        if collectible && vote_type.calc_script_hash().as_slice() < spare_type.calc_script_hash().as_slice() {
            std::mem::swap(&mut vote_type, &mut spare_type);
        }
        let treasury_type = asset_type(if collectible { 91 } else { 90 });
        let asset_cell = |point: u8, lock: &Script, ty: Script, weight: u128| -> Result<Row> {
            let data = if collectible { Bytes::new() } else { Bytes::copy_from_slice(&weight.to_le_bytes()) };
            Ok((OutPoint::new([point; 32].pack(), 0), Cell::new(10 * CKB, lock.clone(), vec![ty], data)?))
        };
        let voting = asset_cell(54, &owner_lock, vote_type.clone(), 60)?;
        let spare = asset_cell(56, &owner_lock, spare_type.clone(), 1)?;
        let holdings = asset_cell(55, &treasury, treasury_type.clone(), 80)?;
        let plain = (funding, TestCommunity::plain(500 * CKB, &owner_lock)?);
        fixture.spec.development_cells.extend([
            plain.clone(),
            governance.clone(),
            program.clone(),
            voting.clone(),
            holdings.clone(),
        ]);
        if collectible {
            fixture.spec.development_cells.push(spare.clone());
        }
        let directory = tempfile::tempdir()?;
        let mut store = Store::open(directory.path(), &fixture.spec, Retention::Archive)?;
        profile["stem"]["genesis"] = json!(hex(store.genesis_id().as_slice()));
        let network = &fixture.spec.network;
        let output =
            |tx: &Transaction, index: u32| (OutPoint::new(tx.id(network), index), tx.outputs().nth(index as usize).unwrap());
        let power_hash = hex(vote_type.calc_script_hash().as_slice());
        let spare_hash = hex(spare_type.calc_script_hash().as_slice());
        let power = if collectible {
            json!({"kind": "collectibles", "type_hashes": [spare_hash, power_hash]})
        } else {
            json!({"kind": "token", "type_hash": power_hash})
        };
        let weight = if collectible { "1" } else { "25" };
        let mut body = json!({"profile": profile, "sender_args": owner["args"], "stem_code": material(&lock_code),
            "governance_code": material(&governance), "asset_code": [material(&program)], "stem_cells": [material(&plain)],
            "bond_per_byte": 1_000_000, "state_overhead": 80, "fee": "0.01", "reserve": (30 * CKB).to_string(),
            "operation": "create", "network_time_ms": TIME, "charter": {"name": "Studio community", "purpose": "A shared treasury",
                "rules": {"power": power, "quorum": weight, "proposal_power": weight, "support_bps": 6000,
                    "duration_ms": 60_000, "unlock_at_ms": TIME + 75_000, "proposal_bond": BOND.to_string(), "vote_bond": BOND.to_string()}}});
        let (preview, create) = wallet_transaction(&body, OWNER)?;
        commit(&mut store, &create, TIME + 1)?;
        let normalized = stem_wallet_android::request(
            "normalize_recipient",
            json!({"profile": profile, "chain": "stem", "address": preview["treasury_address"]}),
            &[],
        )?;
        assert_eq!(normalized, preview["treasury_address"]);
        body["operation"] = json!("propose");
        body["network_time_ms"] = json!(TIME + 1);
        body["community"] = preview["community"].clone();
        body["state_cell"] = json!(material(&output(&create, 0)));
        body["stem_cells"] = json!([material(&output(&create, 1))]);
        body["stake_cells"] = json!([material(&voting)]);
        body["stake_amount"] = json!(weight);
        body["title"] = json!("Send the studio asset");
        body["details"] = json!("A payment to the print shop.");
        let paid_units = if collectible { "1" } else { "40" };
        body["decision"] = json!({"kind": "payment", "recipient": payee["stem"],
            "asset": {"kind": if collectible {"collectible"} else {"token"}, "type_hash": hex(treasury_type.calc_script_hash().as_slice())},
            "amount": paid_units});
        if collectible {
            body["stake_cells"] = json!([material(&spare), material(&voting)]);
            let implicit = stem_wallet_android::request("governance_prepare", body.clone(), &[])?;
            assert_eq!(implicit["action_review"]["voting_collectibles"], json!([spare_hash]));
            body["stake_types"] = json!([hex(treasury_type.calc_script_hash().as_slice())]);
            assert!(stem_wallet_android::request("governance_prepare", body.clone(), &[]).is_err());
            body["stake_types"] = json!([power_hash, power_hash]);
            body["stake_amount"] = json!("2");
            assert!(stem_wallet_android::request("governance_prepare", body.clone(), &[]).is_err());
            body["stake_types"] = json!([power_hash]);
            body["stake_amount"] = json!(weight);
            let mut stale = body.clone();
            stale["stake_cells"] = json!([material(&spare)]);
            assert!(stem_wallet_android::request("governance_prepare", stale, &[]).is_err());
        }
        let (reviewed, proposed) = wallet_transaction(&body, OWNER)?;
        assert_eq!(reviewed["proposals"][0]["totals"][0], weight);
        if collectible {
            assert_eq!(reviewed["action_review"]["voting_collectibles"], json!([power_hash]));
        }
        commit(&mut store, &proposed, TIME + 2)?;
        assert!(store.prove_cell(&voting.0)?.0.is_none());
        if collectible {
            assert!(store.prove_cell(&spare.0)?.0.is_some());
        }
        let mut stage = body;
        stage["operation"] = json!("release");
        stage["proposal"] = json!(1);
        stage["state_cell"] = json!(material(&output(&proposed, 0)));
        stage["stem_cells"] = json!([material(&output(&proposed, proposed.outputs().len() as u32 - 1))]);
        stage["escrow_cells"] = json!([material(&output(&proposed, 1))]);
        assert!(stem_wallet_android::request("governance_prepare", stage.clone(), &[]).is_err());
        let ends = TIME + 60_001;
        store.commit(store.prepare(&[], ends, false)?)?;
        stage["network_time_ms"] = json!(ends);
        let (refunded_view, release) = wallet_transaction(&stage, OWNER)?;
        if collectible {
            assert_eq!(refunded_view["action_review"]["voting_collectibles"], json!([power_hash]));
        }
        assert!(refunded_view["proposals"][0]["ballots"].as_array().unwrap().is_empty());
        assert_eq!(refunded_view["proposals"][0]["totals"][0], weight);
        commit(&mut store, &release, ends + 1)?;
        let returned = output(&release, 2).1;
        assert_eq!(returned.lock(), owner_lock);
        assert_eq!(returned.capacity(), output(&proposed, 1).1.capacity());
        assert_eq!(returned.data(), output(&proposed, 1).1.data());
        assert_eq!(returned.type_scripts().next(), Some(vote_type));
        stage["operation"] = json!("execute");
        stage["state_cell"] = json!(material(&output(&release, 0)));
        stage["stem_cells"] = json!([material(&output(&release, 3))]);
        stage["treasury_cells"] = json!([material(&holdings)]);
        assert!(stem_wallet_android::request("governance_prepare", stage.clone(), &[]).is_err());
        let unlock = TIME + 75_000;
        store.commit(store.prepare(&[], unlock, false)?)?;
        stage["network_time_ms"] = json!(unlock);
        let (paid, execution) = wallet_transaction(&stage, OWNER)?;
        assert_eq!(paid["proposals"][0]["executed"], true);
        commit(&mut store, &execution, unlock + 1)?;
        let payout = output(&execution, 1).1;
        let expected = if collectible {
            Asset::Collectible(treasury_type.calc_script_hash().unpack())
        } else {
            Asset::Token(treasury_type.calc_script_hash().unpack())
        };
        assert_eq!(coin(&payout).weight(expected), Some(paid_units.parse()?));
        assert_eq!(hex(payout.lock().calc_script_hash().as_slice()), payee["stem_lock_hash"]);
        stage["operation"] = json!("archive");
        stage["state_cell"] = json!(material(&output(&execution, 0)));
        stage["stem_cells"] = json!([material(&output(&execution, execution.outputs().len() as u32 - 1))]);
        let (closed, archive) = wallet_transaction(&stage, OWNER)?;
        commit(&mut store, &archive, unlock + 2)?;
        assert_eq!(closed["state_capacity"], (30 * CKB).to_string());
        let identity = stem_wallet_android::request(
            "governance_location",
            json!({"profile": profile, "community": closed["community"]}),
            &[],
        )?;
        assert_eq!(identity["community_id"], closed["community_id"]);
        let opened = stem_wallet_android::request(
            "governance_inspect",
            json!({"profile": profile, "community": closed["community"],
            "state_cell": material(&output(&archive, 0)), "network_time_ms": unlock + 2}),
            &[],
        )?;
        assert_eq!(opened["proposals"], json!([]));
    }
    Ok(())
}

#[test]
fn governance_rule_changes_leave_existing_votes_under_their_snapshot() -> Result<()> {
    let dao = TestCommunity::new()?;
    let owner = &dao.fixture.lock;
    let proposer = &dao.accounts[0].0;
    let late_voter = &dao.accounts[1].0;
    let original = rules(Power::Capacity, 100 * u128::from(CKB), 80 * u128::from(CKB));
    let mut next_rules = original.clone();
    next_rules.quorum = 300 * u128::from(CKB);
    next_rules.proposal_power = 200 * u128::from(CKB);
    next_rules.power = Power::Token([12; 32]);
    next_rules.unlock_at_ms += 5_000;
    let start = State::initial(charter(original.clone())).unwrap();
    let change = Action::Propose {
        owner_lock: owner.as_slice().to_vec(),
        opens_ms: TIME,
        title: "Change the community charter".into(),
        details: "Use studio credits for future votes.".into(),
        decision: Decision::RuleChange(charter(next_rules.clone())),
    };
    let bond = |amount: u64| wire::vote_stake(&Power::Capacity, &[coin(&TestCommunity::plain(amount, owner).unwrap())]);
    let (first, _) = start.apply(&change, TIME, bond(100 * CKB)).unwrap();
    let second = Action::Propose {
        owner_lock: proposer.as_slice().to_vec(),
        opens_ms: TIME + 50_000,
        title: "Fund the school print lab".into(),
        details: "Support local print education.".into(),
        decision: Decision::Resolution,
    };
    let (pending, _) = first.apply(&second, TIME + 50_000, bond(80 * CKB)).unwrap();
    let (updated, _) = pending.apply(&Action::Execute { proposal: 1 }, original.unlock_at_ms, None).unwrap();
    assert_eq!(updated.charter.rules, next_rules);
    assert_eq!(updated.proposal(2).unwrap().rules, original);
    let vote = Action::Vote { proposal: 2, owner: late_voter.calc_script_hash().unpack(), choice: Choice::Abstain };
    let (voted, _) = updated.apply(&vote, TIME + 80_000, bond(25 * CKB)).unwrap();
    assert_eq!(voted.proposal(2).unwrap().passed(), Some(true));
    let bytes = voted.encode().unwrap();
    assert_eq!(State::decode(&bytes), Some(voted));
    assert!(State::decode(&[bytes.as_slice(), &[0]].concat()).is_none());
    Ok(())
}
