use ckb_jsonrpc_types::{CellOutput as JsonOutput, OutPoint as JsonPoint, Script as JsonScript, Transaction as JsonTx};
use ckb_types::{
    bytes::Bytes,
    core::ScriptHashType,
    packed::{Byte32, CellOutput, OutPoint, WitnessArgs},
    prelude::*,
};
use serde_json::{Value, json};
use stem_ledger::{Cell, LiveCell, Origin, Transaction, record};
use stem_stake::{Member, jolteon::CommitteeChange};

use crate::{account, payment::hex, request};

pub(crate) const PHRASE: &[u8] = b"abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";

pub(crate) fn point(tag: u8) -> OutPoint {
    OutPoint::new([tag; 32].pack(), 0)
}

pub(crate) fn profile() -> Value {
    let committee = CommitteeChange { epoch: 0, activation_height: 1, members: vec![Member { key: [0x66; 32], power: 1 }] }.encode();
    json!({
        "version": 1, "name": "Wallet fixture",
        "ckb": { "rpc": "https://ckb.invalid", "hrp": "ckt", "genesis": hex(&[1; 32]), "secp_dep": JsonPoint::from(point(3)) },
        "stem": {
            "host": "stem.invalid", "port": 4000, "network": hex(&[2;32]), "genesis": hex(&[4;32]),
            "lock_dep": JsonPoint::from(point(5)), "lock_code": hex(&ckb_hash::blake2b_256(b"test Lock ELF")),
            "committee": hex(&committee),
        }
    })
}

pub(crate) fn simple_cell(capacity: u64, args: [u8; 20]) -> Value {
    let output = CellOutput::new_builder().lock(account::ckb_lock(args)).capacity(capacity).build();
    json!({
        "out_point": JsonPoint::from(point(6)),
        "output": JsonOutput::from(output),
        "output_data": "0x",
    })
}

pub(crate) fn live(point: &OutPoint, cell: &Cell) -> String {
    hex(&record::encode_cell(
        point,
        &LiveCell { cell: cell.clone(), origin: Origin { height: 0, timestamp_ms: 0, context_id: Byte32::default() } },
    ))
}

#[test]
fn balance_inventory_includes_owned_asset_and_data_cells_once() -> anyhow::Result<()> {
    let config = profile();
    let account = request("account", config.clone(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let plain = simple_cell(12_000_000_000, args);
    let mut typed = simple_cell(34_000_000_000, args);
    typed["out_point"] = json!(JsonPoint::from(point(7)));
    typed["output"]["type"] = json!(JsonScript::from(account::ckb_lock([77; 20])));
    let mut data = simple_cell(20_000_000_000, args);
    data["out_point"] = json!(JsonPoint::from(point(8)));
    data["output_data"] = json!("0xfe");
    let foreign = simple_cell(90_000_000_000, [77; 20]);
    let mut ckb = json!({"profile": config, "sender_args": account["args"], "chain": "ckb",
        "ckb_cells": [plain, typed, data, foreign]});
    let rows = request("balance_inventory", ckb.clone(), &[])?;
    assert_eq!(rows["cells"].as_array().unwrap().len(), 3);
    assert_eq!(rows["cells"][0]["plain"], true);
    assert_eq!(rows["cells"][1]["capacity"], "34000000000");
    assert_eq!(rows["cells"][1]["plain"], false);
    assert_eq!(rows["cells"][2]["plain"], false);
    ckb["ckb_cells"][2]["out_point"] = json!(JsonPoint::from(point(7)));
    assert!(request("balance_inventory", ckb, &[]).is_err());

    let lock_code = ckb_hash::blake2b_256(b"test Lock ELF").pack();
    let lock = account::stem_lock(&lock_code, args);
    let ordinary = Cell::new(12_000_000_000, lock.clone(), vec![], Bytes::new())?;
    let asset = Cell::new(34_000_000_000, lock, vec![account::ckb_lock([77; 20])], Bytes::new())?;
    let other = Cell::new(90_000_000_000, account::stem_lock(&lock_code, [77; 20]), vec![], Bytes::new())?;
    let mut stem = json!({"profile": config, "sender_args": account["args"], "chain": "stem",
        "stem_cells": [live(&point(6), &ordinary), live(&point(7), &asset), live(&point(6), &other)]});
    let rows = request("balance_inventory", stem.clone(), &[])?;
    assert_eq!(rows["cells"].as_array().unwrap().len(), 2);
    assert_eq!(rows["cells"][0]["plain"], true);
    assert_eq!(rows["cells"][1]["capacity"], "34000000000");
    assert_eq!(rows["cells"][1]["plain"], false);
    stem["stem_cells"][1] = json!(live(&point(6), &asset));
    assert!(request("balance_inventory", stem, &[]).is_err());
    Ok(())
}

#[test]
fn one_bip39_owner_has_two_network_scoped_addresses() -> anyhow::Result<()> {
    let owner = request("account", profile(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let ckb = owner["ckb"].as_str().unwrap();
    let stem = owner["stem"].as_str().unwrap();
    assert_eq!(account::parse_ckb("ckt", ckb)?, account::ckb_lock(args));
    assert!(account::parse_ckb("ckb", ckb).is_err());
    assert_eq!(account::parse_stem(&[2; 32].pack(), stem)?, args);
    assert!(account::parse_stem(&[0; 32].pack(), stem).is_err());
    assert!(account::parse_ckb("ckt", stem).is_err());
    Ok(())
}

#[test]
fn watch_queries_match_the_exact_public_lock_without_a_signer() -> anyhow::Result<()> {
    let profile = profile();
    let lock = account::script(&[33; 32].pack(), ScriptHashType::Data1, &[5; 33]);
    let address = account::ckb_address("ckt", &lock)?;
    let output = CellOutput::new_builder().lock(lock.clone()).capacity(32_600_000_000u64).build();
    let matching = json!({"out_point": JsonPoint::from(point(3)), "output": JsonOutput::from(output), "output_data": "0x"});
    let mut body = json!({"profile": profile, "chain": "ckb", "address": address,
        "ckb_cells": [matching.clone(), simple_cell(99_000_000_000, [8; 20])]});
    assert_eq!(request("watch_address", body.clone(), &[])?["ckb_lock"], serde_json::to_value(JsonScript::from(lock))?);
    assert_eq!(request("watch_balance", body.clone(), &[])?, "32600000000");
    assert!(request("sign", body.clone(), &[]).is_err());
    body["ckb_cells"] = json!([matching.clone(), matching]);
    assert!(request("watch_balance", body.clone(), &[]).is_err());
    body["chain"] = json!("stem");
    assert!(request("watch_address", body, &[]).is_err());
    let owner = request("account", profile.clone(), PHRASE)?;
    let watched = request("watch_address", json!({"profile": profile, "chain": "stem", "address": owner["stem"]}), &[])?;
    assert_eq!(watched["args"], owner["args"]);
    assert_eq!(watched["stem_lock_hash"], owner["stem_lock_hash"]);
    Ok(())
}

#[test]
fn a_second_account_has_its_own_addresses_and_only_signs_its_own_inputs() -> anyhow::Result<()> {
    let config = profile();
    let first = request("account", config.clone(), PHRASE)?;
    let mut account_request = json!({"profile": config, "account_index": 0});
    assert_eq!(first, request("account", account_request.clone(), PHRASE)?);
    account_request["account_index"] = json!(1);
    let second = request("account", account_request.clone(), PHRASE)?;
    for field in ["args", "ckb", "stem"] {
        assert_ne!(first[field], second[field]);
    }
    for (index, signer) in [&first, &second].into_iter().enumerate() {
        let encoded = request("account_public_key", json!({"account_index": index}), PHRASE)?;
        let public = hex::decode(encoded.as_str().unwrap().trim_start_matches("0x"))?;
        assert_eq!(public.len(), 33);
        assert!(secp256k1::PublicKey::from_slice(&public).is_ok());
        assert_eq!(signer["args"], hex(&ckb_hash::blake2b_256(public)[..20]));
    }
    account_request["account_index"] = json!(1_u32 << 31);
    assert!(request("account", account_request, PHRASE).is_err());

    let args = account::arguments(&account::key(PHRASE, 1)?);
    let mut draft = json!({
        "profile": config, "sender_args": second["args"], "account_index": 1, "kind": "ckb",
        "recipient": first["ckb"], "amount": "100", "fee": "0.001",
        "ckb_cells": [simple_cell(20_000_000_000, args)],
    });
    let review = request("prepare", draft.clone(), &[])?;
    let transaction: ckb_types::packed::Transaction = serde_json::from_value::<JsonTx>(review["ckb_template"].clone())?.into();
    draft["ccc_transaction"] = json!(hex(transaction.as_slice()));
    assert_eq!(review["id"], request("sign", draft.clone(), PHRASE)?["id"]);
    draft["account_index"] = json!(0);
    assert_eq!(request("sign", draft, PHRASE).unwrap_err().to_string(), "Wallet owner changed");
    Ok(())
}

#[test]
fn ckb_requires_the_exact_assembled_template_and_never_spends_typed_capacity() -> anyhow::Result<()> {
    let profile = profile();
    let owner = request("account", profile.clone(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let mut typed = simple_cell(90_000_000_000, args);
    typed["output"]["type"] = json!(JsonScript::from(account::ckb_lock(args)));
    let mut draft = json!({
        "profile": profile, "sender_args": owner["args"], "kind": "ckb",
        "recipient": owner["ckb"], "amount": "100", "fee": "0.001",
        "ckb_cells": [simple_cell(20_000_000_000, args),typed],
    });
    assert_eq!(request("balance", draft.clone(), &[])?["ckb"], "20000000000");
    let reviewed = request("prepare", draft.clone(), &[])?;
    assert_eq!(reviewed["change"], "9999900000");
    let packed: ckb_types::packed::Transaction = serde_json::from_value::<JsonTx>(reviewed["ckb_template"].clone())?.into();
    assert!(request("sign", draft.clone(), PHRASE).is_err());
    draft["ccc_transaction"] = json!("0x00");
    assert!(request("sign", draft.clone(), PHRASE).is_err());
    draft["ccc_transaction"] = json!(hex(packed.as_slice()));
    let signed = request("sign", draft.clone(), PHRASE)?;
    assert_eq!(reviewed["id"], signed["id"]);
    let signed: ckb_types::packed::Transaction = serde_json::from_value::<JsonTx>(signed["transaction"].clone())?.into();
    let witness = WitnessArgs::from_slice(&signed.witnesses().get(0).unwrap().raw_data())?;
    let bytes = witness.lock().to_opt().unwrap().raw_data();
    assert_ne!(&bytes[..], &[0; 65]);
    draft["amount"] = json!("100.1");
    assert!(request("sign", draft, PHRASE).is_err());
    Ok(())
}

#[test]
fn ckb_funding_respects_exact_and_excluded_cells_and_rejects_dust() -> anyhow::Result<()> {
    let profile = profile();
    let owner = request("account", profile.clone(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let mut second = simple_cell(24_000_000_000, args);
    second["out_point"] = json!(JsonPoint::from(point(7)));
    let mut typed = simple_cell(90_000_000_000, args);
    typed["out_point"] = json!(JsonPoint::from(point(8)));
    typed["output"]["type"] = json!(JsonScript::from(account::ckb_lock(args)));
    let mut request_body = json!({"profile": profile, "sender_args": owner["args"], "kind": "ckb", "chain": "ckb",
        "recipient": owner["ckb"], "amount": "100", "fee": "0.01", "ckb_cells": [simple_cell(20_000_000_000, args), second, typed]});
    let listed = request("funding_cells", request_body.clone(), &[])?;
    assert_eq!(listed["input_limit"], 64);
    assert_eq!(listed["cells"].as_array().unwrap().len(), 2);

    let first_key = hex(point(6).as_slice());
    let second_key = hex(point(7).as_slice());
    request_body["funding"] = json!({"inputs": [first_key]});
    let exact = request("prepare", request_body.clone(), &[])?;
    assert_eq!(exact["inputs"], json!([JsonPoint::from(point(6))]));
    assert_eq!(exact["change"], "9999000000");
    assert_eq!(exact["funding_details"], json!({"selection": "exact", "maximum": false, "excluded": [],
        "inputs": [{"capacity": "20000000000", "typed": false}]}));
    request_body["amount"] = json!("170");
    assert!(request("prepare", request_body.clone(), &[]).unwrap_err().to_string().contains("below the minimum"));
    request_body["amount"] = json!("250");
    assert!(request("prepare", request_body.clone(), &[]).unwrap_err().to_string().contains("do not cover"));

    request_body["amount"] = json!("0");
    request_body["funding"] = json!({"maximum": true, "exclude": true, "inputs": [second_key]});
    let maximum = request("prepare", request_body.clone(), &[])?;
    assert_eq!(maximum["amount"], "19999000000");
    assert_eq!(maximum["inputs"], json!([JsonPoint::from(point(6))]));
    assert_eq!(maximum["change"], "0");
    assert_eq!(maximum["ckb_template"]["outputs"].as_array().unwrap().len(), 1);
    assert_eq!(maximum["funding_details"], json!({"selection": "exclude", "maximum": true, "excluded": [second_key],
        "inputs": [{"capacity": "20000000000", "typed": false}]}));
    request_body["funding"] = json!({"maximum": true});
    assert_eq!(request("prepare", request_body.clone(), &[])?["amount"], "43999000000");

    for unusable in [vec![&first_key, &first_key], vec![&hex(point(8).as_slice())], vec![&hex(point(9).as_slice())]] {
        request_body["funding"] = json!({"maximum": true, "inputs": unusable});
        assert!(request("prepare", request_body.clone(), &[]).is_err());
    }
    Ok(())
}

#[test]
fn stem_consolidation_signs_the_same_single_output_and_requires_its_own_lock() -> anyhow::Result<()> {
    let profile = profile();
    let owner = request("account", profile.clone(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let lock = account::stem_lock(&ckb_hash::blake2b_256(b"test Lock ELF").pack(), args);
    let first = Cell::new(15_000_000_000, lock.clone(), vec![], Bytes::new())?;
    let second = Cell::new(31_000_000_000, lock.clone(), vec![], Bytes::new())?;
    let unrelated = Cell::new(50_000_000_000, lock.clone(), vec![], Bytes::new())?;
    let dependency = Cell::new(100_000_000, lock.clone(), vec![], Bytes::from_static(b"test Lock ELF"))?;
    let mut draft = json!({"profile": profile, "sender_args": owner["args"], "kind": "stem_consolidate", "chain": "stem",
        "recipient": owner["stem"], "amount": "0", "fee": "0.01", "bond_per_byte": 100_000_000, "state_overhead": 0,
        "stem_cells": [live(&point(6), &first), live(&point(7), &second), live(&point(8), &unrelated)],
        "stem_code": live(&point(5), &dependency), "funding": {"maximum": true, "inputs": [hex(point(6).as_slice()), hex(point(7).as_slice())]}});
    assert_eq!(request("funding_cells", draft.clone(), &[])?["cells"].as_array().unwrap().len(), 3);
    let preview = request("prepare", draft.clone(), &[])?;
    let signed = request("sign", draft.clone(), PHRASE)?;
    assert_eq!(preview["id"], signed["id"]);
    assert_eq!(signed["inputs"], json!([JsonPoint::from(point(6)), JsonPoint::from(point(7))]));
    assert_eq!(signed["change"], "0");
    let bytes = super::payment::unhex(signed["transaction"].as_str().unwrap())?;
    let transaction = Transaction::from_slice(&bytes)?;
    let outputs: Vec<_> = transaction.outputs().collect();
    assert_eq!(outputs.len(), 1);
    assert_eq!(outputs[0].capacity(), 45_999_000_000);
    assert_eq!(outputs[0].lock(), lock);
    draft["funding"]["exclude"] = json!(true);
    assert!(request("prepare", draft.clone(), &[]).is_err());
    draft["funding"]["exclude"] = json!(false);
    let other_owner = request("account", json!({"profile": profile, "account_index": 1}), PHRASE)?;
    draft["recipient"] = other_owner["stem"].clone();
    assert!(request("prepare", draft, &[]).unwrap_err().to_string().contains("return to this wallet account"));
    Ok(())
}

#[test]
fn native_payment_and_withdrawal_use_distinct_lock_outputs_and_native_witness() -> anyhow::Result<()> {
    let mut profile = profile();
    let owner = request("account", profile.clone(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let code = ckb_hash::blake2b_256(b"test Lock ELF");
    let lock = account::stem_lock(&code.pack(), args);
    let input = Cell::new(40_000_000_000, lock.clone(), vec![], Bytes::new())?;
    let dependency = Cell::new(100_000_000, lock.clone(), vec![], Bytes::from_static(b"test Lock ELF"))?;
    let mut draft = json!({
        "profile": profile, "sender_args": owner["args"], "kind": "stem", "recipient": owner["stem"],
        "amount": "200", "fee": "0.001", "bond_per_byte": 100_000_000, "state_overhead": 0,
        "stem_cells": [live(&point(6), &input)], "stem_code": live(&point(5), &dependency),
    });
    let reviewed = request("prepare", draft.clone(), &[])?;
    let signed = request("sign", draft.clone(), PHRASE)?;
    let raw = super::payment::unhex(signed["transaction"].as_str().unwrap())?;
    let tx = Transaction::from_slice(&raw)?;
    assert_eq!(reviewed["id"], hex(tx.id(&[2; 32].pack()).as_slice()));
    assert_eq!(tx.outputs().next().unwrap().lock(), lock);
    assert_eq!(tx.witnesses().next().unwrap().seal.len(), 65);
    let checkpoint_code = [11; 32];
    let checkpoint_id = [12; 32];
    let committee = super::payment::unhex(profile["stem"]["committee"].as_str().unwrap())?;
    let roster = stem_stake::jolteon::roster_id(&committee);
    let vault = account::script(
        &[13; 32].pack(),
        ScriptHashType::Data2,
        &[[14; 32], checkpoint_code, checkpoint_id, [1; 32], [2; 32]].concat(),
    );
    let checkpoint =
        account::script(&checkpoint_code.pack(), ScriptHashType::Data2, &[checkpoint_id, [2; 32], [1; 32], [4; 32], roster].concat());
    profile["bridge"] = json!({
        "vault_type": JsonScript::from(vault), "checkpoint_type": JsonScript::from(checkpoint),
        "burn_code": hex(&[9; 32]), "confirmations": 2,
    });
    request("profile", profile.clone(), &[])?;
    draft["profile"] = profile;
    draft["kind"] = json!("withdraw");
    draft["recipient"] = owner["ckb"].clone();
    let signed = request("sign", draft, PHRASE)?;
    let raw = super::payment::unhex(signed["transaction"].as_str().unwrap())?;
    let tx = Transaction::from_slice(&raw)?;
    let output = tx.outputs().next().unwrap().lock();
    assert_eq!(output.code_hash(), [9; 32].pack());
    assert_eq!(&output.args().raw_data()[32..], account::ckb_lock(args).as_slice());
    Ok(())
}

#[test]
fn intercell_send_preserves_capacity_except_fee_and_binds_payload() -> anyhow::Result<()> {
    let mut profile = profile();
    let owner = request("account", profile.clone(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let code = ckb_hash::blake2b_256(b"test Lock ELF");
    let lock = account::stem_lock(&code.pack(), args);
    let input = Cell::new(20_000_000_000, lock.clone(), vec![], Bytes::new())?;
    let dependency = Cell::new(100_000_000, lock, vec![], Bytes::from_static(b"test Lock ELF"))?;
    let checkpoint_code = [11; 32];
    let checkpoint_id = [12; 32];
    let committee = super::payment::unhex(profile["stem"]["committee"].as_str().unwrap())?;
    let roster = stem_stake::jolteon::roster_id(&committee);
    let vault = account::script(
        &[13; 32].pack(),
        ScriptHashType::Data2,
        &[[14; 32], checkpoint_code, checkpoint_id, [1; 32], [2; 32]].concat(),
    );
    let checkpoint =
        account::script(&checkpoint_code.pack(), ScriptHashType::Data2, &[checkpoint_id, [2; 32], [1; 32], [4; 32], roster].concat());
    profile["bridge"] = json!({
        "vault_type": JsonScript::from(vault), "checkpoint_type": JsonScript::from(checkpoint),
        "burn_code": hex(&[9; 32]), "confirmations": 2,
    });
    let draft = json!({
        "profile": profile, "sender_args": owner["args"], "kind": "intercell", "recipient": hex(&[8; 32]),
        "amount": "0", "fee": "0.001", "bond_per_byte": 100_000_000, "state_overhead": 0,
        "stem_cells": [live(&point(6), &input)], "stem_code": live(&point(5), &dependency),
        "payload": "STEM to CKB", "message_nonce": 42,
    });
    let reviewed = request("prepare", draft.clone(), &[])?;
    let signed = request("sign", draft, PHRASE)?;
    let raw = super::payment::unhex(signed["transaction"].as_str().unwrap())?;
    let tx = Transaction::from_slice(&raw)?;
    let group = tx.messages().next().unwrap();
    assert_eq!(group.actions[0].kind, stem_bridge_wire::intercell::SEND_ACTION);
    let message = stem_bridge_wire::intercell::Message::decode(&group.actions[0].data).unwrap();
    assert_eq!(reviewed["message_id"], hex(&message.id()));
    assert_eq!(signed["message_hash"], hex(&ckb_hash::blake2b_256(&group.actions[0].data)));
    assert_eq!(message.payload, b"STEM to CKB");
    assert_eq!(message.receiver, [8; 32]);
    assert_eq!(message.nonce, 42);
    assert_eq!(tx.outputs().next().unwrap().capacity(), 19_999_900_000);
    Ok(())
}

#[test]
fn confirms_only_the_committed_ckb_witness_for_the_message_and_mailbox() -> anyhow::Result<()> {
    use ckb_types::{core::TransactionBuilder, packed::CellInput};
    use stem_bridge_wire::intercell::Message;
    use stem_stake::intercell::Inbox;

    let (mut profile, _, _) = xudt_fixture()?;
    let code = [31; 32];
    profile["bridge"]["intercell_mailbox_code"] = json!(hex(&code));
    let owner = account::ckb_lock(account::arguments(&account::key(PHRASE, 0)?));
    let policy = [
        &[32; 32][..], &[1; 32], &[2; 32], owner.calc_script_hash().as_slice(), &[11; 32], &[12; 32],
    ].concat();
    let mailbox = account::script(&code.pack(), ScriptHashType::Data2, &policy);
    let receiver = mailbox.calc_script_hash().unpack();
    let message = Message { source: [2; 32], destination: [1; 32], sender: [33; 32], receiver, nonce: 30, payload: b"delivered" };
    let id = message.id();
    let record = [&message.header()[..], message.payload].concat();
    let mut inbox = Inbox::new(receiver);
    let state = |root: [u8; 32]| Bytes::from([&7u64.to_le_bytes()[..], &root].concat()).pack();
    let script = JsonScript::from(mailbox.clone());
    let destination = request("intercell_destination", json!({"profile": profile, "type": script}), &[])?;
    assert_eq!(destination, json!({"hash": hex(&receiver), "type": script}));
    let default = json!({"profile": profile, "type": script});
    for (field, value) in [("hash_type", json!("data1")), ("code_hash", json!(hex(&[99; 32])))] {
        let mut wrong = default.clone();
        wrong["type"][field] = value;
        assert!(request("intercell_destination", wrong, &[]).is_err());
    }
    let mut wrong = default;
    let mut policy = policy.clone();
    policy[32] ^= 1;
    wrong["type"]["args"] = json!(hex(&policy));
    assert!(request("intercell_destination", wrong, &[]).is_err());

    let output = CellOutput::new_builder().lock(owner).type_(Some(mailbox).pack()).capacity(50_000_000_000u64).build();
    let origin = TransactionBuilder::default().output(output.clone()).output_data(state(inbox.root())).build();
    let replay = inbox.path(&id);
    inbox.insert(id)?;
    let witnesses = |message: &[u8]| {
        let raw = [&(message.len() as u32).to_le_bytes()[..], &[0u8; 8], message, &replay].concat();
        WitnessArgs::new_builder().input_type(Some(Bytes::from(raw)).pack()).build().as_bytes().pack()
    };
    let transaction = TransactionBuilder::default()
        .input(CellInput::new_builder().previous_output(OutPoint::new(origin.hash(), 0)).build())
        .output(output).output_data(state(inbox.root())).witness(witnesses(&record)).build();
    let request_body = json!({
        "profile": profile, "mailbox": hex(&receiver), "message_id": hex(&id),
        "record_hash": hex(&ckb_hash::blake2b_256(&record)), "transaction": JsonTx::from(transaction.data()),
        "tx_hash": hex(transaction.hash().as_slice()),
    });
    let inputs = request("intercell_delivery", request_body.clone(), &[])?;
    assert_eq!(inputs["inputs"][0], json!(JsonPoint::from(OutPoint::new(origin.hash(), 0))));
    let mut search = request_body.clone();
    search["search"] = json!(true);
    assert_eq!(request("intercell_delivery", search.clone(), &[])?, inputs);
    search["message_id"] = json!(hex(&[55; 32]));
    assert_eq!(request("intercell_delivery", search.clone(), &[])?, json!({"inputs": []}));
    search["mailbox"] = json!(hex(&[56; 32]));
    assert_eq!(request("intercell_delivery", search, &[])?, json!({"inputs": []}));
    let mut body = request_body;
    add_ckb_inclusion(&mut body, &transaction);
    body["origins"] = json!([JsonTx::from(origin.data())]);
    assert_eq!(request("intercell_delivery", body.clone(), &[])?["matches"], true);

    let mut false_origin = body.clone();
    false_origin["origins"] = json!([JsonTx::from(TransactionBuilder::default().build().data())]);
    assert!(request("intercell_delivery", false_origin, &[]).is_err());
    let mut forged_record = record.clone();
    *forged_record.last_mut().unwrap() ^= 1;
    let forged = transaction.as_advanced_builder().set_witnesses(vec![witnesses(&forged_record)]).build();
    assert_eq!(transaction.hash(), forged.hash());
    body["transaction"] = json!(JsonTx::from(forged.data()));
    assert!(request("intercell_delivery", body.clone(), &[]).is_err());
    body["record_hash"] = json!(hex(&ckb_hash::blake2b_256(&forged_record)));
    let error = request("intercell_delivery", body, &[]).expect_err("witness differs from the canonical leaf");
    assert!(error.to_string().contains("proof does not match"));
    Ok(())
}

#[test]
fn checkpoint_verifies_a_historical_deployed_output() -> anyhow::Result<()> {
    use ckb_types::core::TransactionBuilder;
    use stem_stake::{finality::NATIVE_HEADER_BYTES, settlement::ckb::Tip};

    let (profile, _, _) = xudt_fixture()?;
    let mut obsolete = profile.clone();
    obsolete["bridge"]["checkpoint_type"]["hash_type"] = json!("data1");
    assert!(request("profile", obsolete, &[]).is_err());
    let script = serde_json::from_value::<JsonScript>(profile["bridge"]["checkpoint_type"].clone())?;
    let script: ckb_types::packed::Script = script.into();
    let output = CellOutput::new_builder().type_(Some(script.clone()).pack()).lock(script).build();
    let mut header = [0; NATIVE_HEADER_BYTES];
    header[..8].copy_from_slice(&27u64.to_le_bytes());
    let tip = Tip { epoch_anchor: [41; 32], roster: [42; 32], header };
    let tx = TransactionBuilder::default().output(output).output_data(Bytes::from(tip.encode()).pack()).build();
    let mut body = json!({
        "profile": profile, "point": JsonPoint::from(OutPoint::new(tx.hash(), 0)), "transaction": JsonTx::from(tx.data()),
    });
    add_ckb_inclusion(&mut body, &tx);
    assert_eq!(request("checkpoint", body.clone(), &[])?["height"], 27);
    let mut standalone = body.clone();
    let bridge = standalone["profile"].as_object_mut().unwrap().remove("bridge").unwrap();
    standalone["profile"]["checkpoint"] = json!({
        "checkpoint_type": bridge["checkpoint_type"], "confirmations": bridge["confirmations"],
    });
    assert_eq!(request("checkpoint", standalone.clone(), &[])?["height"], 27);
    let mut wrong_genesis = standalone.clone();
    wrong_genesis["profile"]["ckb"]["genesis"] = json!(hex(&[99; 32]));
    assert!(request("checkpoint", wrong_genesis, &[]).is_err());
    standalone["profile"]["checkpoint"]["confirmations"] = json!(0);
    assert!(request("checkpoint", standalone, &[]).is_err());
    body["point"] = json!(JsonPoint::from(OutPoint::new(tx.hash(), 1)));
    assert!(request("checkpoint", body, &[]).is_err());
    Ok(())
}

pub(crate) fn add_ckb_inclusion(body: &mut Value, tx: &ckb_types::core::TransactionView) {
    use ckb_jsonrpc_types::{HeaderView as JsonHeader, MerkleProof, TransactionAndWitnessProof};
    use ckb_types::{core::{EpochNumberWithFraction, HeaderBuilder, TransactionBuilder}, utilities::merkle_root};

    let first = TransactionBuilder::default().build();
    let raw = merkle_root(&[first.hash(), tx.hash()]);
    let witness = merkle_root(&[first.witness_hash(), tx.witness_hash()]);
    let header = HeaderBuilder::default().number(100u64).epoch(EpochNumberWithFraction::new(100, 0, 1))
        .transactions_root(merkle_root(&[raw, witness])).build();
    let inclusion = TransactionAndWitnessProof {
        block_hash: header.hash().unpack(),
        transactions_proof: MerkleProof { indices: vec![2.into()], lemmas: vec![first.hash().unpack()] },
        witnesses_proof: MerkleProof { indices: vec![2.into()], lemmas: vec![first.witness_hash().unpack()] },
    };
    body["block"] = json!(hex(header.hash().as_slice()));
    body["header"] = json!(JsonHeader::from(header));
    body["inclusion"] = json!(inclusion);
}

#[test]
fn stake_origin_height_is_bound_to_the_exact_committed_output() -> anyhow::Result<()> {
    use ckb_jsonrpc_types::CellOutput as JsonOutput;
    use ckb_types::{core::TransactionBuilder, packed::{CellOutput, OutPoint}};

    let output = CellOutput::new_builder().capacity(9000u64).build();
    let data = Bytes::from_static(b"stake position");
    let tx = TransactionBuilder::default().output(output.clone()).output_data(data.pack()).build();
    let mut body = json!({
        "transaction": JsonTx::from(tx.data()),
        "position": {
            "out_point": JsonPoint::from(OutPoint::new(tx.hash(), 0)),
            "output": JsonOutput::from(output),
            "output_data": hex(&data),
        },
    });
    add_ckb_inclusion(&mut body, &tx);
    assert_eq!(request("stake_position_origin", body.clone(), &[])?["origin_height"], 100);

    let mut different_output = body.clone();
    different_output["position"]["output_data"] = json!("0x00");
    assert!(request("stake_position_origin", different_output, &[]).is_err());
    body["header"]["number"] = json!("0x63");
    assert!(request("stake_position_origin", body, &[]).is_err());
    Ok(())
}

pub(crate) fn xudt_fixture() -> anyhow::Result<(Value, ckb_types::packed::Script, ckb_types::packed::Script)> {
    let mut config = profile();
    let checkpoint_code = [11; 32];
    let checkpoint_id = [12; 32];
    let committee = super::payment::unhex(config["stem"]["committee"].as_str().unwrap())?;
    let roster = stem_stake::jolteon::roster_id(&committee);
    let vault = |tag: u8| {
        account::script(
            &[13; 32].pack(),
            ScriptHashType::Data2,
            &[[tag; 32], checkpoint_code, checkpoint_id, [1; 32], [2; 32]].concat(),
        )
    };
    let typed_vault = vault(15);
    let l1_type = account::script(&[16; 32].pack(), ScriptHashType::Data1, &[17; 32]);
    let checkpoint =
        account::script(&checkpoint_code.pack(), ScriptHashType::Data2, &[checkpoint_id, [2; 32], [1; 32], [4; 32], roster].concat());
    config["bridge"] = json!({
        "vault_type": JsonScript::from(vault(14)), "checkpoint_type": JsonScript::from(checkpoint),
        "burn_code": hex(&[9; 32]), "confirmations": 2, "tokens": [{
            "vault_type": JsonScript::from(typed_vault.clone()), "l1_type": JsonScript::from(l1_type.clone()),
            "l1_dep": {"out_point": JsonPoint::from(point(18)), "dep_type": "code"},
            "wrapped_dep": JsonPoint::from(point(19)), "wrapped_code": hex(&ckb_hash::blake2b_256(b"wrapped program")),
            "symbol": "TKN", "decimals": 2,
        }],
    });
    Ok((config, typed_vault, l1_type))
}

#[test]
fn xudt_deposit_preserves_units_and_checks_gate_and_original_type() -> anyhow::Result<()> {
    use ckb_jsonrpc_types::Transaction as JsonTx;
    use ckb_types::core::TransactionBuilder;
    use stem_bridge_wire::{Gate, amount, gate};

    let (profile, vault, l1_type) = xudt_fixture()?;
    let owner = request("account", profile.clone(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let asset_id = hex(l1_type.calc_script_hash().as_slice());
    let ckb = account::ckb_lock(args);
    let mut vault_state = vec![0; stem_bridge_wire::XUDT_VAULT_SIZE];
    vault_state[0] = 2;
    vault_state[146..178].fill(20);
    vault_state[178..210].copy_from_slice(l1_type.calc_script_hash().as_slice());
    let vault_tx = TransactionBuilder::default()
        .output(CellOutput::new_builder().lock(ckb.clone()).type_(Some(vault.clone()).pack()).capacity(100_000_000_000u64).build())
        .output_data(Bytes::from(vault_state).pack())
        .build();
    let vault_point = OutPoint::new(vault_tx.hash(), 0);
    let token_cell =
        CellOutput::new_builder().lock(ckb.clone()).type_(Some(l1_type.clone()).pack()).capacity(20_000_000_000u64).build();
    let mut draft = json!({
        "profile": profile, "sender_args": owner["args"], "kind": "deposit",
        "recipient": owner["stem"], "amount": "400", "fee": "0.001",
        "asset_id": asset_id, "token_amount": "100.23", "bond_per_byte": 100_000_000,
        "vault_point": JsonPoint::from(vault_point),
        "vault_tx": JsonTx::from(vault_tx.data()),
        "ckb_cells": [
            simple_cell(60_000_000_000, args),
            {"out_point": JsonPoint::from(point(7)), "output": JsonOutput::from(token_cell),
                "output_data": hex(&12345u128.to_le_bytes())},
        ],
    });
    let assets = request("assets", profile, &[])?;
    assert_eq!(assets[0]["id"], asset_id);
    assert_eq!(request("xudt_balances", draft.clone(), &[])?["ckb"], "12345");
    assert_eq!(request("watch_balance", json!({"profile": draft["profile"], "chain": "ckb", "address": owner["ckb"],
        "asset_id": asset_id, "ckb_cells": draft["ckb_cells"]}), &[])?, "12345");
    let review = request("prepare", draft.clone(), &[])?;
    assert_eq!(review["token"]["amount"], "10023");
    assert_eq!(review["token"]["change"], "2322");
    let tx: ckb_types::packed::Transaction = serde_json::from_value::<JsonTx>(review["ckb_template"].clone())?.into();
    let view = tx.clone().into_view();
    let outputs: Vec<_> = view.outputs_with_data_iter().collect();
    let lock = outputs[0].0.lock();
    assert_eq!(lock.code_hash().as_slice(), &[20; 32]);
    let gate_args = lock.args().raw_data();
    let (vault_hash, role) = gate(&gate_args).unwrap();
    assert_eq!(vault_hash, vault.calc_script_hash().as_slice());
    let Gate::Deposit { chain, recipient } = role else { panic!("deposit Gate expected") };
    assert_eq!(chain, &[2; 32]);
    let stem_recipient = account::stem_lock(&ckb_hash::blake2b_256(b"test Lock ELF").pack(), args);
    assert_eq!(recipient, stem_recipient.as_slice());
    assert_eq!(outputs[0].0.type_().to_opt(), Some(l1_type.clone()));
    assert_eq!(amount(&outputs[0].1), Some(10023));
    assert_eq!(outputs[1].0.lock(), ckb);
    assert_eq!(outputs[1].0.type_().to_opt(), Some(l1_type));
    assert_eq!(amount(&outputs[1].1), Some(2322));
    assert!(outputs[2].0.type_().is_none());
    assert_eq!(view.cell_deps().len(), 2);
    assert_eq!(outputs.iter().map(|(out, _)| u64::from(out.capacity())).sum::<u64>(), 79_999_900_000);
    draft["ccc_transaction"] = json!(hex(tx.as_slice()));
    assert_eq!(request("sign", draft.clone(), PHRASE)?["id"], review["id"]);
    draft["token_amount"] = json!("123.46");
    assert!(request("prepare", draft.clone(), &[]).is_err());
    draft["token_amount"] = json!("100.231");
    assert!(request("prepare", draft, &[]).is_err());
    Ok(())
}

#[test]
fn direct_xudt_transfers_conserve_units_and_calculate_carried_capacity() -> anyhow::Result<()> {
    let (profile, _, l1_type) = xudt_fixture()?;
    let wallet = request("account", profile.clone(), PHRASE)?;
    let sender = account::arguments(&account::key(PHRASE, 0)?);
    let recipient = [0x19; 20];
    let asset: [u8; 32] = l1_type.calc_script_hash().unpack();
    let l1_lock = account::ckb_lock(recipient);
    let original = CellOutput::new_builder().lock(account::ckb_lock(sender)).type_(Some(l1_type.clone()).pack())
        .capacity(22_000_000_000u64).build();
    let mut l1 = json!({"profile": profile, "kind": "ckb", "sender_args": wallet["args"],
        "recipient": account::ckb_address("ckt", &l1_lock)?, "amount": "0", "fee": "0.001",
        "asset_id": hex(&asset), "token_amount": "45.67",
        "ckb_cells": [simple_cell(60_000_000_000, sender), {
            "out_point": JsonPoint::from(point(7)), "output": JsonOutput::from(original),
            "output_data": hex(&12345u128.to_le_bytes()),
        }],
    });
    let preview = request("prepare", l1.clone(), &[])?;
    let packed: ckb_types::packed::Transaction = serde_json::from_value::<JsonTx>(preview["ckb_template"].clone())?.into();
    let tx = packed.clone().into_view();
    let outputs: Vec<_> = tx.outputs_with_data_iter().collect();
    assert_eq!(outputs[0].0.lock(), l1_lock);
    assert_eq!(outputs[0].0.type_().to_opt(), Some(l1_type.clone()));
    assert_eq!(stem_bridge_wire::amount(&outputs[0].1), Some(4567));
    assert_eq!(stem_bridge_wire::amount(&outputs[1].1), Some(7778));
    assert_eq!(outputs[0].0.occupied_capacity(ckb_types::core::Capacity::bytes(16)?)?.as_u64().to_string(), preview["amount"]);
    assert_eq!(outputs.iter().map(|(out, _)| u64::from(out.capacity())).sum::<u64>(), 81_999_900_000);
    l1["ccc_transaction"] = json!(hex(packed.as_slice()));
    assert_eq!(request("sign", l1.clone(), PHRASE)?["id"], preview["id"]);
    l1["token_amount"] = json!("123.451");
    assert!(request("prepare", l1, &[]).is_err());

    let lock_code = ckb_hash::blake2b_256(b"test Lock ELF").pack();
    let wrapped_code = ckb_hash::blake2b_256(b"wrapped program").pack();
    let own = account::stem_lock(&lock_code, sender);
    let target = account::stem_lock(&lock_code, recipient);
    let wrapped = account::script(&wrapped_code, ScriptHashType::Data, &asset);
    let typed = Cell::new(55_000_000_000, own.clone(), vec![wrapped.clone()], Bytes::copy_from_slice(&12345u128.to_le_bytes()))?;
    let plain = Cell::new(30_000_000_000, own.clone(), vec![], Bytes::new())?;
    let key_dep = Cell::new(10_000_000_000, own.clone(), vec![], Bytes::from_static(b"test Lock ELF"))?;
    let wrap_dep = Cell::new(10_000_000_000, own.clone(), vec![], Bytes::from_static(b"wrapped program"))?;
    let stem = json!({"profile": profile, "kind": "stem", "sender_args": wallet["args"],
        "recipient": account::stem_address(&[2; 32].pack(), recipient)?, "amount": "0", "fee": "0.001",
        "asset_id": hex(&asset), "token_amount": "45.67", "bond_per_byte": 100_000_000,
        "stem_cells": [live(&point(6), &typed), live(&point(7), &plain)],
        "stem_code": live(&point(5), &key_dep), "wrapped_cell": live(&point(19), &wrap_dep),
    });
    let preview = request("prepare", stem.clone(), &[])?;
    let signed = request("sign", stem, PHRASE)?;
    assert_eq!(signed["id"], preview["id"]);
    let bytes = super::payment::unhex(signed["transaction"].as_str().unwrap())?;
    let tx = Transaction::from_slice(&bytes)?;
    let outputs: Vec<_> = tx.outputs().collect();
    assert_eq!(outputs[0].lock(), target);
    assert_eq!(outputs[0].type_scripts().next(), Some(wrapped));
    assert_eq!(stem_bridge_wire::amount(&outputs[0].data()), Some(4567));
    assert_eq!(stem_bridge_wire::amount(&outputs[1].data()), Some(7778));
    assert_eq!(outputs[0].capacity().to_string(), preview["amount"]);
    let inputs: Vec<_> = preview["inputs"].as_array().unwrap().clone();
    let funded = if inputs.len() == 1 { 55_000_000_000 } else { 85_000_000_000 };
    assert_eq!(outputs.iter().map(Cell::capacity).sum::<u64>(), funded - 100_000);
    Ok(())
}

#[test]
fn standalone_ckb_tokens_preserve_units_and_require_the_configured_program() -> anyhow::Result<()> {
    let code = b"configured xUDT";
    let ty = account::script(&ckb_hash::blake2b_256(code).pack(), ScriptHashType::Data1, &[0x41; 32]);
    let id = hex(ty.calc_script_hash().as_slice());
    let dep = point(11);
    let mut config = profile();
    config["ckb"]["payment_tokens"] = json!([{
        "type": ckb_jsonrpc_types::Script::from(ty.clone()), "dep": JsonPoint::from(dep.clone()), "symbol": "DEMO", "decimals": 2,
    }]);
    let catalog = request("ckb_payment_tokens", config.clone(), &[])?;
    assert_eq!(catalog[0]["id"], id);
    let mut dep_request = json!({"profile": config, "asset_id": id, "cell": {"data": {"content": hex(code)}}});
    assert_eq!(request("check_ckb_payment_token_dependency", dep_request.clone(), &[])?, true);
    dep_request["cell"]["data"]["content"] = json!(hex(b"unrelated code"));
    assert!(request("check_ckb_payment_token_dependency", dep_request, &[]).is_err());

    let wallet = request("account", config.clone(), PHRASE)?;
    let sender = account::arguments(&account::key(PHRASE, 0)?);
    let recipient = account::ckb_address("ckt", &account::ckb_lock([0x12; 20]))?;
    let output = CellOutput::new_builder().lock(account::ckb_lock(sender)).type_(Some(ty.clone()).pack())
        .capacity(20_000_000_000u64).build();
    let cell = |tag, data: &[u8]| json!({"out_point": JsonPoint::from(point(tag)), "output": JsonOutput::from(output.clone()),
        "output_data": hex(data)});
    let mut body = json!({"profile": config, "kind": "ckb_batch", "sender_args": wallet["args"],
        "recipient": "", "amount": "0", "fee": "0.001", "asset_id": id,
        "batch": {"recipients": [{"recipient": recipient, "amount": "0",
            "assets": [{"kind": "token", "id": id, "amount": "45.67"}]}]},
        "ckb_cells": [simple_cell(60_000_000_000, sender), cell(7, &12345u128.to_le_bytes()), cell(8, &[1; 17])],
    });
    assert_eq!(request("ckb_payment_token_balance", body.clone(), &[])?, "12345");
    let mut watched = json!({"profile": body["profile"], "chain": "ckb", "address": wallet["ckb"],
        "asset_id": id, "ckb_cells": body["ckb_cells"]});
    assert_eq!(request("watch_balance", watched.clone(), &[])?, "12345");
    watched["address"] = json!(recipient);
    assert_eq!(request("watch_balance", watched, &[])?, "0");
    body.as_object_mut().unwrap().remove("asset_id");
    let funding = request("batch_funding_cells", body.clone(), &[])?;
    assert_eq!(funding["cells"].as_array().unwrap().len(), 2);
    let preview = request("prepare", body.clone(), &[])?;
    let packed: ckb_types::packed::Transaction = serde_json::from_value::<JsonTx>(preview["ckb_template"].clone())?.into();
    let transaction = packed.clone().into_view();
    assert!(transaction.cell_deps().into_iter().any(|cell| cell.out_point() == dep && cell.dep_type() == ckb_types::core::DepType::Code.into()));
    let token_outputs = transaction.outputs_with_data_iter().filter(|(cell, _)| cell.type_().to_opt() == Some(ty.clone()))
        .map(|(_, data)| stem_bridge_wire::amount(&data).unwrap()).collect::<Vec<_>>();
    assert_eq!(token_outputs, [4567, 7778]);
    body["ccc_transaction"] = json!(hex(packed.as_slice()));
    assert_eq!(request("sign", body.clone(), PHRASE)?["id"], preview["id"]);
    let mut stem = body.clone();
    stem["kind"] = json!("stem_batch");
    assert!(request("batch_funding_cells", stem, &[]).is_err());

    let mut maximum = body.clone();
    maximum.as_object_mut().unwrap().remove("ccc_transaction");
    maximum["funding"] = json!({"maximum": true});
    maximum["batch"]["recipients"][0]["separate_capacity"] = json!(true);
    let split = request("prepare", maximum.clone(), &[])?;
    let row = &split["batch"]["recipients"][0];
    assert_eq!(row["outputs"][0]["kind"], "capacity");
    assert_eq!(row["outputs"][0]["capacity"], "51599900000");
    assert_eq!(row["outputs"][1]["capacity"], "14200000000");
    assert_eq!(row["outputs"][1]["amount"], "4567");
    maximum.as_object_mut().unwrap().remove("funding");
    maximum["batch"]["recipients"][0]["amount"] = json!("1");
    assert!(request("prepare", maximum, &[]).unwrap_err().to_string().contains("Minimum output capacity"));

    let draft = body.as_object_mut().unwrap();
    draft.remove("ccc_transaction");
    draft.remove("batch");
    body["kind"] = json!("ckb_consolidate");
    body["recipient"] = wallet["ckb"].clone();
    body["ckb_cells"].as_array_mut().unwrap().push(cell(9, &5500u128.to_le_bytes()));
    let inventory = request("consolidation_cells", body.clone(), &[])?;
    assert_eq!(inventory["cells"].as_array().unwrap().len(), 3);
    body["funding"] = json!({"maximum": true, "inputs": [hex(point(7).as_slice()), hex(point(9).as_slice())]});
    let preview = request("prepare", body.clone(), &[])?;
    assert_eq!(preview["inputs"], json!([JsonPoint::from(point(7)), JsonPoint::from(point(9))]));
    assert_eq!(preview["consolidation"]["after"], 1);
    assert_eq!(preview["consolidation"]["outputs"][0]["type_hash"], id);
    let packed: ckb_types::packed::Transaction = serde_json::from_value::<JsonTx>(preview["ckb_template"].clone())?.into();
    let transaction = packed.clone().into_view();
    let (output, data) = transaction.outputs_with_data_iter().next().unwrap();
    assert_eq!(output.type_().to_opt(), Some(ty));
    assert_eq!(output.lock(), account::ckb_lock(sender));
    let capacity: u64 = output.capacity().unpack();
    assert_eq!(capacity, 39_999_900_000);
    assert_eq!(stem_bridge_wire::amount(&data), Some(17845));
    assert!(transaction.cell_deps().into_iter().any(|cell| cell.out_point() == dep && cell.dep_type() == ckb_types::core::DepType::Code.into()));
    body["ccc_transaction"] = json!(hex(packed.as_slice()));
    assert_eq!(request("sign", body, PHRASE)?["id"], preview["id"]);
    Ok(())
}

#[test]
fn xudt_withdrawal_preserves_units_and_redeems_the_original_lane() -> anyhow::Result<()> {
    let (profile, vault, l1_type) = xudt_fixture()?;
    let owner = request("account", profile.clone(), PHRASE)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let asset: [u8; 32] = l1_type.calc_script_hash().unpack();
    let wrapped_code = ckb_hash::blake2b_256(b"wrapped program");
    let wrapped = account::script(&wrapped_code.pack(), ScriptHashType::Data, &asset);
    let lock = account::stem_lock(&ckb_hash::blake2b_256(b"test Lock ELF").pack(), args);
    let typed = Cell::new(55_000_000_000, lock.clone(), vec![wrapped.clone()], Bytes::copy_from_slice(&12345u128.to_le_bytes()))?;
    let plain = Cell::new(30_000_000_000, lock.clone(), vec![], Bytes::new())?;
    // A Cell with another Type attached belongs to a different application.
    let second_type = account::script(&[16; 32].pack(), ScriptHashType::Data, &[17; 32]);
    let other =
        Cell::new(20_000_000_000, lock.clone(), vec![wrapped.clone(), second_type], Bytes::copy_from_slice(&999u128.to_le_bytes()))?;
    let key_dep = Cell::new(10_000_000_000, lock.clone(), vec![], Bytes::from_static(b"test Lock ELF"))?;
    let wrap_dep = Cell::new(10_000_000_000, lock.clone(), vec![], Bytes::from_static(b"wrapped program"))?;
    let mut draft = json!({
        "profile": profile, "sender_args": owner["args"], "kind": "withdraw",
        "recipient": owner["ckb"], "amount": "500", "fee": "0.001",
        "asset_id": hex(&asset), "token_amount": "100.23", "bond_per_byte": 100_000_000,
        "stem_cells": [live(&point(6), &typed), live(&point(7), &plain), live(&point(8), &other)],
        "stem_code": live(&point(5), &key_dep), "wrapped_cell": live(&point(19), &wrap_dep),
    });
    assert_eq!(request("xudt_balances", draft.clone(), &[])?["stem"], "12345");
    let mut watch = json!({"profile": draft["profile"], "chain": "stem", "address": owner["stem"],
        "asset_id": hex(&asset), "stem_cells": draft["stem_cells"]});
    assert_eq!(request("watch_balance", watch.clone(), &[])?, "12345");
    watch.as_object_mut().unwrap().remove("asset_id");
    assert_eq!(request("watch_balance", watch, &[])?, "30000000000");
    let review = request("prepare", draft.clone(), &[])?;
    let signed = request("sign", draft.clone(), PHRASE)?;
    assert_eq!(review["id"], signed["id"]);
    let raw = super::payment::unhex(signed["transaction"].as_str().unwrap())?;
    let tx = Transaction::from_slice(&raw)?;
    assert_eq!(tx.cell_deps().len(), 2);
    let outputs: Vec<_> = tx.outputs().collect();
    let burn = outputs[0].lock();
    let lane = stem_bridge_wire::lane_id(&[1; 32], &vault.calc_script_hash().unpack(), Some(&asset));
    assert_eq!(burn.code_hash().as_slice(), &[9; 32]);
    assert_eq!(burn.args().raw_data().as_ref(), &[lane.as_slice(), account::ckb_lock(args).as_slice()].concat());
    assert_eq!(outputs[0].type_scripts().next(), Some(wrapped.clone()));
    assert_eq!(outputs[1].type_scripts().next(), Some(wrapped));
    assert_eq!(outputs[1].lock(), lock);
    assert_eq!(stem_bridge_wire::amount(&outputs[0].data()), Some(10023));
    assert_eq!(stem_bridge_wire::amount(&outputs[1].data()), Some(2322));
    assert_eq!(outputs.iter().map(Cell::capacity).sum::<u64>(), 84_999_900_000);
    draft["wrapped_cell"] = json!(live(&point(19), &key_dep));
    assert!(request("prepare", draft, &[]).is_err());
    Ok(())
}
