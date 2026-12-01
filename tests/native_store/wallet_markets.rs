use std::path::Path;

use anyhow::ensure;
use ckb_jsonrpc_types::OutPoint as JsonPoint;
use ckb_types::{packed::Byte32, prelude::Builder};
use serde_json::{Value, json};
use stem_ledger::lineage::{self, LineageRef, Outcome};
use stem_stake::{Member, jolteon::CommitteeChange};

use super::{
    Bytes, Cell, Context, Entity, Fixture, OutPoint, Pack, Result, Retention, Store, TIME, Transaction, Unpack, contract,
    lineage::{DynamicLineage, fund_amm_market, reserve_data},
};

const PHRASE: &[u8] = b"abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const CKB: u64 = 100_000_000;

fn hex(raw: &[u8]) -> String {
    format!("0x{}", hex::encode(raw))
}

fn native_point(tag: u8) -> OutPoint {
    OutPoint::new([tag; 32].pack(), 0)
}

fn program(fixture: &Fixture, code: &Byte32) -> Result<Value> {
    let (dep, _) =
        fixture.spec.development_cells.iter().find(|(_, cell)| cell.data_hash() == code).context("market program dependency")?;
    Ok(json!({ "code": hex(code.as_slice()), "dep": JsonPoint::from(dep.clone()) }))
}

struct Wallet {
    profile: Value,
    sender: Value,
    address: String,
    args: [u8; 20],
}

impl Wallet {
    fn new(fixture: &Fixture, dynamic: &DynamicLineage, amm: bool) -> Result<Self> {
        let lock = dynamic.fee_cell.lock().code_hash();
        let lock_point = fixture.deps[0].out_point();
        let seal_key = ed25519_dalek::SigningKey::from_bytes(&[91; 32]);
        let committee = CommitteeChange {
            epoch: 0,
            activation_height: 1,
            members: vec![Member { key: *seal_key.verifying_key().as_bytes(), power: 1 }],
        }
        .encode();
        let mut venue = json!({
            "kind": if amm { "amm" } else { "clob" }, "name": "BASE/QUOTE",
            "base": "BASE", "quote": "QUOTE", "head": hex(dynamic.ids[0].as_slice()), "executor": program(fixture, &dynamic.executor)?,
        });
        if amm {
            let (_, pool) = fixture.spec.development_cells.iter().find(|(point, _)| *point == dynamic.anchors[0]).unwrap();
            venue["reserve"] = program(fixture, &pool.type_scripts().next().unwrap().code_hash())?;
            venue["position"] = json!(hex(dynamic.ids[1].as_slice()));
        }
        let profile = json!({
            "version": 1, "name": "STEM market fixture",
            "ckb": { "rpc": "https://ckb.invalid", "hrp": "ckt", "genesis": hex(&[1; 32]), "secp_dep": JsonPoint::from(native_point(3)) },
            "stem": {
                "host": "stem.invalid", "port": 4000, "network": hex(fixture.spec.network.as_slice()), "genesis": hex(&[4; 32]),
                "lock_dep": JsonPoint::from(lock_point), "lock_code": hex(fixture.lock.code_hash().as_slice()), "committee": hex(&committee),
            },
            "markets": { "marker": program(fixture, &dynamic.marker)?, "fee_lock": program(fixture, &lock)?, "venues": [venue] }
        });
        let account = stem_wallet_android::request("account", profile.clone(), PHRASE)?;
        let raw = account["args"].as_str().context("no wallet owner")?.trim_start_matches("0x");
        let args = hex::decode(raw)?.try_into().unwrap();
        Ok(Self { profile, sender: account["args"].clone(), address: account["stem"].as_str().unwrap().to_owned(), args })
    }

    fn market(&self, fixture: &Fixture, store: &Store, dynamic: &DynamicLineage, fee: OutPoint, form: Value) -> Result<Value> {
        let venue = &self.profile["markets"]["venues"][0];
        let mut context = Vec::new();
        for lineage in dynamic.ids.iter().take(if venue["kind"] == "amm" { 2 } else { 1 }) {
            let proof = store.prove_current_lineage(lineage)?;
            let reference = LineageRef::new(lineage.clone(), None)?;
            ensure!(proof.verify(store.network(), store.tip(), &reference, &dynamic.marker), "market fixture proof failed");
            let (head, cell, _) = proof.head.context("market Head")?;
            context.push(
                json!({ "record": hex(&head.encode()), "cell": hex(&stem_ledger::record::encode_cell(&head.out_point, &cell)) }),
            );
        }
        let mut request = json!({
            "profile": self.profile, "sender_args": self.sender, "market": venue["head"], "trade": form, "fee": "0.001",
            "context": {"height": store.tip().context.height, "heads": context},
            "stem_cells": [live(store, &fee)?], "bond_per_byte": fixture.spec.capacity.bond_per_byte,
            "state_overhead": fixture.spec.capacity.state_overhead,
        });
        let specs = stem_wallet_android::request("market_programs", request.clone(), &[])?;
        let dependencies = specs
            .as_array()
            .unwrap()
            .iter()
            .map(|spec| {
                let point: OutPoint = serde_json::from_value::<JsonPoint>(spec["dep"].clone())?.into();
                live(store, &point)
            })
            .collect::<Result<Vec<_>>>()?;
        request["dependencies"] = json!(dependencies);
        Ok(request)
    }

    fn fee_transfer(
        &self,
        fixture: &Fixture,
        store: &Store,
        kind: &str,
        points: &[OutPoint],
        per_cell: &str,
        count: usize,
    ) -> Result<Transaction> {
        let fee_dep: OutPoint = serde_json::from_value::<JsonPoint>(self.profile["markets"]["fee_lock"]["dep"].clone())?.into();
        let draft = json!({
            "profile": self.profile, "sender_args": self.sender, "kind": kind, "recipient": self.address,
            "amount": per_cell, "fee": "0.001", "fee_cells_count": count,
            "stem_cells": points.iter().map(|point| live(store, point)).collect::<Result<Vec<_>>>()?,
            "bond_per_byte": fixture.spec.capacity.bond_per_byte, "state_overhead": fixture.spec.capacity.state_overhead,
            "trade_fee_code": live(store, &fee_dep)?, "stem_code": live(store, &fixture.deps[0].out_point())?,
        });
        let review = stem_wallet_android::request("prepare", draft.clone(), &[])?;
        let signed = stem_wallet_android::request("sign", draft, PHRASE)?;
        assert_eq!(review["id"], signed["id"]);
        decode(&signed)
    }
}

fn live(store: &Store, point: &OutPoint) -> Result<String> {
    let (cell, _) = store.prove_cell(point)?;
    Ok(hex(&stem_ledger::record::encode_cell(point, &cell.context("required live fixture Cell")?)))
}

fn sign(draft: Value) -> Result<(Value, Transaction)> {
    let review = stem_wallet_android::request("market_prepare", draft.clone(), &[])?;
    let signed = stem_wallet_android::request("market_sign", draft, PHRASE)?;
    assert_eq!(review["id"], signed["id"]);
    Ok((review, decode(&signed)?))
}

fn decode(result: &Value) -> Result<Transaction> {
    let bytes = hex::decode(result["transaction"].as_str().context("missing signed transaction")?.trim_start_matches("0x"))?;
    Transaction::from_slice(&bytes)
}

fn execute(store: &mut Store, txs: &[Transaction], outcomes: &[Outcome]) -> Result<()> {
    let batch = store.prepare(txs, TIME, false)?;
    let observed = batch.receipts().iter().map(|receipt| Outcome::decode(&receipt.protocol_result)).collect::<Result<Vec<_>>>()?;
    assert_eq!(observed, outcomes);
    store.commit(batch)
}

fn initialize(fixture: &Fixture, dynamic: &DynamicLineage, store: &mut Store, count: usize) -> Result<()> {
    let registrations = (0..count).map(|index| dynamic.register(fixture, index)).collect::<Result<Vec<_>>>()?;
    store.commit(store.prepare(&registrations, TIME, false)?)
}

#[test]
fn wallet_amm_funds_fees_and_certifies_slippage_race() -> Result<()> {
    let mut fixture = Fixture::new()?;
    let dynamic = fund_amm_market(&mut fixture, 1, 1, 1, 850_000)?;
    let wallet = Wallet::new(&fixture, &dynamic, true)?;
    let lock = lineage::lock(&dynamic.fee_cell.lock().code_hash(), &wallet.args, false);
    let starter = native_point(90);
    let wallet_lock = fixture.lock.clone().as_builder().args(Bytes::copy_from_slice(&wallet.args)).build();
    fixture.spec.development_cells.push((starter.clone(), Cell::new(1_000 * CKB, wallet_lock.clone(), vec![], Bytes::new())?));
    let (_, inventory) = fixture.spec.development_cells.iter_mut().find(|(point, _)| point == &dynamic.anchors[1]).unwrap();
    *inventory = Cell::new(
        inventory.capacity(),
        inventory.lock(),
        inventory.type_scripts().collect(),
        reserve_data(850_000, 0, 1, lock.calc_script_hash().unpack()),
    )?;
    let temp = tempfile::tempdir()?;
    let mut store = Store::open(temp.path(), &fixture.spec, Retention::Archive)?;
    initialize(&fixture, &dynamic, &mut store, 2)?;
    let fund = wallet.fee_transfer(&fixture, &store, "market_fund", &[starter], "30", 2)?;
    assert_eq!(fund.outputs().take(2).map(|cell| cell.lock()).collect::<Vec<_>>(), vec![lock.clone(), lock]);
    store.commit(store.prepare(std::slice::from_ref(&fund), TIME, false)?)?;
    let fee = |index| OutPoint::new(fund.id(store.network()), index);
    let swap = |amount| json!({"operation": "swap", "sell_base": true, "amount": amount, "slippage_bps": 0});
    let (small, stale) = sign(wallet.market(&fixture, &store, &dynamic, fee(0), swap("100"))?)?;
    assert_eq!(small["terms"]["minimum"], "99");
    let (_, large) = sign(wallet.market(&fixture, &store, &dynamic, fee(1), swap("200000"))?)?;
    assert!(stale.lineage_command().unwrap().targets.iter().all(|target| target.reference.version().is_none()));
    execute(&mut store, &[large, stale.clone()], &[Outcome::Applied, Outcome::Rejected])?;
    let (_, trader, _) = store.prove_current_lineage(&dynamic.ids[1])?.head.unwrap();
    let data = trader.cell.data();
    assert_eq!(u128::from_le_bytes(data[..16].try_into()?), 650_000);
    assert_eq!(u128::from_le_bytes(data[16..32].try_into()?), 166_666);
    let refund = OutPoint::new(stale.id(store.network()), 0);
    let sweep = wallet.fee_transfer(&fixture, &store, "market_sweep", &[refund], "10", 1)?;
    assert_eq!(sweep.outputs().next().unwrap().lock(), wallet_lock);
    store.commit(store.prepare(&[sweep], TIME, false)?)?;
    Ok(())
}

#[test]
fn wallet_clob_places_and_cancels_a_partially_filled_limit_order() -> Result<()> {
    let mut fixture = Fixture::new()?;
    let mut dynamic = DynamicLineage::fund(&mut fixture, 1)?;
    let code = contract::native_contract(Path::new(env!("CARGO_MANIFEST_DIR")), "stem-lineage-clob")?;
    dynamic.executor = ckb_hash::blake2b_256(&code).pack();
    let (_, cell) = fixture.spec.development_cells.iter_mut().find(|(point, _)| point == &dynamic.executor_dep).unwrap();
    *cell = Cell::new(Cell::minimum_capacity(&fixture.lock, &[], code.len())?, fixture.lock.clone(), vec![], code)?;
    let wallet = Wallet::new(&fixture, &dynamic, false)?;
    let fee_lock = lineage::lock(&dynamic.fee_cell.lock().code_hash(), &wallet.args, false);
    let mut raw = Vec::new();
    raw.extend(2u64.to_le_bytes());
    raw.extend([0; 16]);
    raw.extend(fee_lock.calc_script_hash().as_slice());
    raw.extend([50; 32]);
    raw.extend([51; 32]);
    raw.extend([52; 32]);
    for (base, quote) in [(100u64, 10_000u64), (98, 10000), (100, 10000), (100, 10000)] {
        raw.extend(base.to_le_bytes());
        raw.extend(quote.to_le_bytes());
    }
    raw.extend(1u64.to_le_bytes());
    raw.extend(101u64.to_le_bytes());
    raw.extend(2u64.to_le_bytes());
    raw.extend([1, 1]);
    raw.resize(632, 0);
    let (_, anchor) = fixture.spec.development_cells.iter_mut().find(|(point, _)| point == &dynamic.anchors[0]).unwrap();
    *anchor = Cell::new(anchor.capacity(), anchor.lock(), vec![], raw.into())?;
    let point = dynamic.fee_points[0].clone();
    let (_, cell) = fixture.spec.development_cells.iter_mut().find(|(current, _)| *current == point).unwrap();
    *cell = Cell::new(30 * CKB, fee_lock, vec![], Bytes::new())?;
    let temp = tempfile::tempdir()?;
    let mut store = Store::open(temp.path(), &fixture.spec, Retention::Archive)?;
    initialize(&fixture, &dynamic, &mut store, 1)?;
    let other = wallet.market(&fixture, &store, &dynamic, point.clone(), json!({"operation":"cancel", "order":"1"}))?;
    assert!(stem_wallet_android::request("market_prepare", other, &[]).is_err());
    let (review, order) = sign(wallet.market(
        &fixture,
        &store,
        &dynamic,
        point,
        json!({"operation":"place", "ask":false, "price":"105", "size":"3"}),
    )?)?;
    assert_eq!(review["terms"]["filled"], "2");
    assert_eq!(review["terms"]["resting"], "1");
    execute(&mut store, std::slice::from_ref(&order), &[Outcome::Applied])?;
    let refund = OutPoint::new(order.id(store.network()), 0);
    let (_, cancel) = sign(wallet.market(&fixture, &store, &dynamic, refund, json!({"operation":"cancel", "order":"2"}))?)?;
    execute(&mut store, &[cancel], &[Outcome::Applied])?;
    let (head, cell, _) = store.prove_current_lineage(&dynamic.ids[0])?.head.unwrap();
    assert_eq!(head.version, 2);
    let raw = cell.cell.data();
    assert_eq!(u64::from_le_bytes(raw[8..16].try_into()?), 1);
    assert_eq!(u64::from_le_bytes(raw[152..160].try_into()?), 102);
    assert_eq!(u64::from_le_bytes(raw[160..168].try_into()?), 9798);
    assert!(raw[216..].iter().all(|byte| *byte == 0));
    Ok(())
}

#[test]
fn wallet_market_seed_registers_a_funded_devnet() -> Result<()> {
    use ckb_jsonrpc_types::JsonBytes;
    use std::{fs::OpenOptions, io::Write, os::unix::fs::OpenOptionsExt, process::Command};

    let mut fixture = Fixture::new()?;
    let workspace = Path::new(env!("CARGO_MANIFEST_DIR"));
    let contracts = std::env::var_os("STEM_TEST_CONTRACT_DIR")
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|| workspace.join("target/stem-contracts/riscv64imac-unknown-none-elf/release"));
    let out = tempfile::tempdir()?;
    let input = out.path().join("input.json");
    let key = out.path().join("operator");
    let generated = out.path().join("generated");
    let signing = ed25519_dalek::SigningKey::from_bytes(&[40; 32]);
    let public = *signing.verifying_key().as_bytes();
    let config = json!({
        "chain_id": fixture.spec.chain_id, "network_id": hex(fixture.spec.network.as_slice()),
        "genesis_time_ms": TIME, "development_validators": [{"ed25519": hex(&public), "power": 1}],
        "capacity": {"bond_per_byte": fixture.spec.capacity.bond_per_byte, "state_overhead": fixture.spec.capacity.state_overhead},
        "limits": {"transaction_count": 8, "transaction_bytes": 1048576, "transaction_cycles": 100000000,
            "block_cycles": 300000000, "cell_reads": 2048, "cell_read_bytes": 8388608,
            "cell_write_bytes": 1048576, "header_dep_age": 64},
    });
    std::fs::write(&input, serde_json::to_vec(&config)?)?;
    OpenOptions::new().write(true).create_new(true).mode(0o600).open(&key)?.write_all(&[42; 32])?;
    let mut command = Command::new("python3");
    command
        .arg(workspace.join("wallet/market_seed.py"))
        .args(["generate", "--stem", env!("CARGO_BIN_EXE_stem"), "--genesis"])
        .arg(&input)
        .arg("--operator-key")
        .arg(&key)
        .arg("--contracts")
        .arg(&contracts)
        .arg("--output")
        .arg(&generated)
        .args(["--operator-fee-cells", "4"]);
    for actor in 1..=4 {
        command.arg("--wallet-owner").arg(hex(&[actor; 20]));
    }
    let generated_result = command.output()?;
    ensure!(generated_result.status.success(), "generate market seed: {}", String::from_utf8_lossy(&generated_result.stderr));
    let spec: Value = serde_json::from_slice(&std::fs::read(generated.join("genesis.json"))?)?;
    fixture.spec.lineage_type =
        Some(Byte32::from_slice(&hex::decode(spec["lineage_type"].as_str().unwrap().trim_start_matches("0x"))?)?);
    fixture.spec.development_validators = vec![(public, 1)];
    fixture.spec.development_cells = spec["development_cells"]
        .as_array()
        .unwrap()
        .iter()
        .map(|row| {
            let point = serde_json::from_value::<JsonPoint>(row["out_point"].clone())?.into();
            let raw = serde_json::from_value::<JsonBytes>(row["cell"].clone())?;
            Ok((point, Cell::from_slice(raw.as_bytes())?))
        })
        .collect::<Result<_>>()?;
    let registrations: Vec<JsonBytes> = serde_json::from_slice(&std::fs::read(generated.join("registrations.json"))?)?;
    let registrations = registrations.iter().map(|raw| Transaction::from_slice(raw.as_bytes())).collect::<Result<Vec<_>>>()?;
    assert_eq!(registrations.len(), 6);
    let mut store = Store::open(&out.path().join("store"), &fixture.spec, Retention::Archive)?;
    store.commit(store.prepare(&registrations, TIME, false)?)?;
    let fee_points: Vec<JsonPoint> = serde_json::from_slice(&std::fs::read(generated.join("operator-fees.json"))?)?;
    assert_eq!(fee_points.len(), 4);
    let fee_program = std::fs::read(contracts.join("stem-lineage-lock"))?;
    let operator = ckb_crypto::secp::Privkey::from_slice(&[42; 32]);
    let public_hash = ckb_hash::blake2b_256(&operator.pubkey()?.serialize());
    let expected = lineage::lock(&ckb_hash::blake2b_256(&fee_program).pack(), public_hash[..20].try_into()?, false);
    for fee in fee_points {
        let (live, _) = store.prove_cell(&fee.into())?;
        let cell = live.context("missing operator trading fee allocation")?.cell;
        assert_eq!(cell.capacity(), 30 * CKB);
        assert_eq!(cell.lock(), expected);
        assert!(cell.data().is_empty() && cell.type_scripts().len() == 0);
    }
    for wallet in 1..=4 {
        let routes: Value = serde_json::from_slice(&std::fs::read(generated.join(format!("markets-{wallet}.json")))?)?;
        for id in [&routes["venues"][0]["head"], &routes["venues"][0]["position"], &routes["venues"][1]["head"]] {
            let bytes = hex::decode(id.as_str().unwrap().trim_start_matches("0x"))?;
            let id = Byte32::from_slice(&bytes)?;
            assert!(store.prove_current_lineage(&id)?.head.is_some());
        }
    }
    Ok(())
}
