use ed25519_dalek::{Signer, SigningKey};
use stem_bridge_wire::spore::{CONTENT_COMMITMENT_TAG, TransferContent};
use stem_ledger::protocol::{
    L1Anchor,
    l1_reference::{L1Reference, L1ReferenceKind, encode_reference_set, l1_reference_digest},
};
use stem_stake::Attestation;

use crate::{
    request,
    tests::{PHRASE, live, point, simple_cell, xudt_fixture},
};

use super::*;

const BOND_CAPACITY: u64 = 100_000_000_000;
const SPORE_CAPACITY: u64 = 600_000_000_000;
const NEW_OWNER: [u8; 20] = [70; 20];

fn fixture() -> Result<(Value, Profile, Value, Vec<u8>)> {
    let (mut config, _, _) = xudt_fixture()?;
    let code = blake2b_256(b"test Spore endpoint");
    config["bridge"]["spores"] = json!([{
        "object_id": hex(&[33; 32]), "label": "Cross-chain Spore", "endpoint_code": hex(&code),
        "endpoint_dep": JsonPoint::from(point(31)), "mailbox_code": hex(&[35; 32]),
        "mailbox_dep": JsonPoint::from(point(32)), "mailbox_id": hex(&[36; 32]),
        "escrow_code": hex(&[37; 32]), "escrow_dep": JsonPoint::from(point(33)), "spore_dep": JsonPoint::from(point(34)),
    }]);
    let profile = Profile::read(&config)?;
    let owner = request("account", config.clone(), PHRASE)?;
    let data = molecule_table(&[
        &molecule_bytes(b"text/plain;immortal=true"),
        &molecule_bytes(&vec![b'x'; 4600]),
        &molecule_bytes(&[38; 32]),
    ]);
    Ok((config, profile, owner, data))
}

fn ckb_output(capacity: u64, lock: Script, ty: Script) -> CellOutput {
    CellOutput::new_builder().capacity(capacity).lock(lock).type_(Some(ty).pack()).build()
}

fn ckb_material(point: OutPoint, output: CellOutput, data: &[u8]) -> Value {
    json!({ "out_point": JsonPoint::from(point), "output": JsonOutput::from(output), "output_data": hex(data) })
}

fn set_signing_context(draft: &mut Value, profile: &Profile, route: &Route, scripts: &Scripts, owner: &Script) -> Result<()> {
    let code = Cell::new(BOND_CAPACITY, owner.clone(), vec![], Bytes::from_static(b"test Spore endpoint"))?;
    let lock = Cell::new(BOND_CAPACITY, owner.clone(), vec![], Bytes::from_static(b"test Lock ELF"))?;
    let bond = plain_stem(BOND_CAPACITY, scripts.bond.clone())?;
    draft["spore"]["code"] = json!(live(&route.endpoint_dep.clone().into(), &code));
    draft["spore"]["bond"] = json!(live(&point(42), &bond));
    draft["stem_code"] = json!(live(&profile.stem.lock_dep.clone().into(), &lock));
    Ok(())
}

#[test]
fn artwork_matches_the_reviewed_spore_type_and_content_on_either_ledger() -> Result<()> {
    let (config, profile, _, data) = fixture()?;
    let route = &profile.bridge.as_ref().unwrap().spores[0];
    let scripts = route.scripts(&profile)?;
    let identity = Identity::read(route, &scripts.original, &data)?;
    let mut body = json!({"profile": config, "id": identity.note_id, "content_hash": identity.content_hash,
        "ckb_cell": ckb_material(point(12), ckb_output(SPORE_CAPACITY, account::ckb_lock(NEW_OWNER), scripts.original.clone()), &data)});
    let ckb = request("spore_artwork", body.clone(), &[])?;
    assert_eq!(ckb["mime"], "text/plain;immortal=true");
    assert_eq!(ckb["content"], hex(&vec![b'x'; 4600]));
    let mapped = Cell::new(SPORE_CAPACITY, account::stem_lock(&profile.stem.lock_code, NEW_OWNER),
        vec![scripts.native], Bytes::from(data))?;
    body["cell"] = json!(live(&point(13), &mapped));
    assert_eq!(request("spore_artwork", body.clone(), &[])?, ckb);
    body["content_hash"] = json!(hex(&[0; 32]));
    assert!(request("spore_artwork", body.clone(), &[]).unwrap_err().to_string().contains("changed while loading"));
    body.as_object_mut().unwrap().remove("cell");
    body["ckb_cell"]["output"]["type"]["args"] = json!(hex(&[3; 32]));
    assert!(request("spore_artwork", body, &[]).unwrap_err().to_string().contains("does not represent this Spore"));
    Ok(())
}

#[test]
fn mixed_payments_preserve_capacity_tokens_and_spores_on_both_ledgers() -> Result<()> {
    let (config, profile, owner, data) = fixture()?;
    let bridge = profile.bridge.as_ref().unwrap();
    let route = &bridge.spores[0];
    let token = &bridge.tokens[0];
    let scripts = route.scripts(&profile)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let ckb = account::ckb_lock(args);
    let stem = account::stem_lock(&profile.stem.lock_code, args);
    let id = hex(&token.id());
    let spore = json!({"kind": "spore", "id": hex(route.object_id.as_slice())});
    let plain = 100_000_000_000;
    let capacity = 30_000_000_000;
    let units = 12345u128;
    for on_ckb in [true, false] {
        let chain = if on_ckb { "ckb" } else { "stem" };
        let first = if on_ckb { account::ckb_address("ckt", &account::ckb_lock(NEW_OWNER))? }
            else { account::stem_address(&profile.stem.network, NEW_OWNER)? };
        let second = owner[chain].as_str().unwrap();
        let mut draft = json!({"profile": config, "sender_args": owner["args"], "kind": format!("{chain}_batch"),
            "recipient": "", "amount": "0", "fee": "0.01", "bond_per_byte": 1_000_000,
            "batch": {"recipients": [
                {"recipient": first, "amount": "250", "assets": [{"kind": "token", "id": id, "amount": "45.67"}]},
                {"recipient": second, "amount": "0", "assets": [{"kind": "token", "id": id, "amount": "25"}, spore]},
                {"recipient": first, "amount": "80"},
            ]}, "funding": {"inputs": [hex(point(6).as_slice()), hex(point(7).as_slice()), hex(point(8).as_slice())]},
        });
        if on_ckb {
            draft["ckb_cells"] = json!([
                simple_cell(plain, args),
                ckb_material(point(7), ckb_output(capacity, ckb.clone(), token.l1_type.clone().into()), &units.to_le_bytes()),
                ckb_material(point(8), ckb_output(SPORE_CAPACITY, ckb.clone(), scripts.original.clone()), &data),
            ]);
        } else {
            let plain = plain_stem(plain, stem.clone())?;
            let typed = Cell::new(capacity, stem.clone(), vec![token.wrapped()], Bytes::copy_from_slice(&units.to_le_bytes()))?;
            let held = Cell::new(SPORE_CAPACITY, stem.clone(), vec![scripts.native.clone()], Bytes::copy_from_slice(&data))?;
            let code = |raw: &'static [u8]| Cell::new(BOND_CAPACITY, stem.clone(), vec![], Bytes::from_static(raw));
            draft["stem_cells"] = json!([live(&point(6), &plain), live(&point(7), &typed), live(&point(8), &held)]);
            draft["stem_code"] = json!(live(&point(5), &code(b"test Lock ELF")?));
            draft["batch"]["code_cells"] = json!([live(&point(19), &code(b"wrapped program")?), live(&point(31), &code(b"test Spore endpoint")?)]);
        }
        let inventory = request("batch_funding_cells", draft.clone(), &[])?;
        assert_eq!(inventory["cells"].as_array().unwrap().len(), 3);
        let reviewed = request("prepare", draft.clone(), &[])?;
        assert_eq!(reviewed["batch"]["recipients"][0]["capacity"], "25000000000");
        assert_eq!(reviewed["batch"]["recipients"][0]["outputs"][0]["amount"], "4567");
        assert_eq!(reviewed["batch"]["recipients"][1]["outputs"][0]["amount"], "2500");
        assert_eq!(reviewed["batch"]["recipients"][1]["outputs"][1]["kind"], "spore");
        let identity = &reviewed["batch"]["recipients"][1]["outputs"][1]["spore"];
        assert_eq!(identity["note_id"], spore["id"]);
        assert_eq!(identity["type_hash"], hex(scripts.original.calc_script_hash().as_slice()));
        assert_eq!(identity["content_hash"], hex(&blake2b_256(&data)));
        assert_eq!(reviewed["batch"]["token_change"][0]["amount"], "5278");
        let expected_total = plain + capacity + SPORE_CAPACITY - 1_000_000;
        if on_ckb {
            let packed: ckb_types::packed::Transaction = JsonTx::deserialize(&reviewed["ckb_template"])?.into();
            let tx = packed.clone().into_view();
            assert_eq!(tx.witnesses().len(), 4);
            let witness = tx.witnesses().get(3).unwrap().raw_data();
            assert_eq!(witness.as_ref(), transfer_cobuild(&scripts.original, route.object_id.as_slice(), &ckb, &ckb));
            let outputs: Vec<_> = tx.outputs_with_data_iter().collect();
            assert_eq!(outputs[2].0.type_().to_opt(), Some(scripts.original.clone()));
            assert_eq!(outputs[2].1.as_ref(), data);
            assert_eq!(outputs.iter().map(|(out, _)| u64::from(out.capacity())).sum::<u64>(), expected_total);
            draft["ccc_transaction"] = json!(hex(packed.as_slice()));
        }
        let signed = request("sign", draft.clone(), PHRASE)?;
        assert_eq!(signed["id"], reviewed["id"]);
        assert_eq!(signed["batch"], reviewed["batch"]);
        if !on_ckb {
            let tx = Transaction::from_slice(&unhex(signed["transaction"].as_str().unwrap())?)?;
            let outputs: Vec<_> = tx.outputs().collect();
            assert_eq!(outputs[2].type_scripts().next(), Some(scripts.native.clone()));
            assert_eq!(outputs[2].data().as_ref(), data);
            assert_eq!(outputs.iter().map(Cell::capacity).sum::<u64>(), expected_total);
        }

        let mut separate = draft.clone();
        separate.as_object_mut().unwrap().remove("ccc_transaction");
        separate["batch"]["recipients"][0]["separate_capacity"] = json!(true);
        let split = request("prepare", separate.clone(), &[])?;
        let split_row = &split["batch"]["recipients"][0];
        assert_eq!(split_row["outputs"][0]["kind"], "capacity");
        assert_eq!(split_row["outputs"][0]["capacity"], "25000000000");
        assert_eq!(split_row["outputs"][1]["kind"], "token");
        assert_eq!(split_row["outputs"][1]["amount"], "4567");
        if on_ckb {
            let packed: ckb_types::packed::Transaction = JsonTx::deserialize(&split["ckb_template"])?.into();
            let tx = packed.clone().into_view();
            let outputs: Vec<_> = tx.outputs_with_data_iter().collect();
            assert!(outputs[0].0.type_().to_opt().is_none() && outputs[0].1.is_empty());
            assert_eq!(outputs[0].0.lock(), outputs[1].0.lock());
            assert_eq!(outputs.iter().map(|(out, _)| u64::from(out.capacity())).sum::<u64>(), expected_total);
            separate["ccc_transaction"] = json!(hex(packed.as_slice()));
        }
        let split_signed = request("sign", separate, PHRASE)?;
        assert_eq!(split_signed["id"], split["id"]);
        if !on_ckb {
            let tx = Transaction::from_slice(&unhex(split_signed["transaction"].as_str().unwrap())?)?;
            let outputs: Vec<_> = tx.outputs().collect();
            assert!(outputs[0].type_scripts().next().is_none() && outputs[0].data().is_empty());
            assert_eq!(outputs[0].lock(), outputs[1].lock());
            assert_eq!(outputs.iter().map(Cell::capacity).sum::<u64>(), expected_total);
        }

        let mut denied = draft.clone();
        denied["funding"] = json!({"exclude": true, "inputs": [hex(point(8).as_slice())]});
        assert!(request("prepare", denied, &[]).unwrap_err().to_string().contains("Spore's Cell is required"));
        let mut duplicated = draft.clone();
        duplicated["batch"]["recipients"][0]["amount"] = json!("0");
        duplicated["batch"]["recipients"][0]["assets"].as_array_mut().unwrap().push(spore.clone());
        assert!(request("prepare", duplicated, &[]).unwrap_err().to_string().contains("only be sent once"));
        let mut maximum = draft;
        maximum["funding"] = json!({"maximum": true});
        maximum["batch"]["recipients"].as_array_mut().unwrap().truncate(1);
        maximum["batch"]["recipients"][0]["amount"] = json!("0");
        let max = request("prepare", maximum, &[])?;
        assert_eq!(max["inputs"].as_array().unwrap().len(), 2);
        assert_eq!(max["amount"].as_str().unwrap().parse::<u64>()? + max["change"].as_str().unwrap().parse::<u64>()?,
            plain + capacity - 1_000_000);
    }
    Ok(())
}

#[test]
fn consolidation_keeps_all_typed_assets_and_only_deducts_the_fee() -> Result<()> {
    let (config, profile, account, data) = fixture()?;
    let bridge = profile.bridge.as_ref().unwrap();
    let route = &bridge.spores[0];
    let scripts = route.scripts(&profile)?;
    let token = &bridge.tokens[0];
    let units = [12345u128, 123u128];
    let args = super::account::arguments(&super::account::key(PHRASE, 0)?);
    let typed_cap = 30_000_000_000;
    let plain_cap = 100_000_000_000;
    let points: Vec<_> = (6..=9).map(|id| hex(point(id).as_slice())).collect();
    let expected_total = plain_cap + 2 * typed_cap + SPORE_CAPACITY - 1_000_000;
    for on_ckb in [true, false] {
        let chain = if on_ckb { "ckb" } else { "stem" };
        let sender = if on_ckb { super::account::ckb_lock(args) }
            else { super::account::stem_lock(&profile.stem.lock_code, args) };
        let mut draft = json!({"profile": config, "kind": format!("{chain}_consolidate"), "sender_args": account["args"],
            "recipient": account[chain], "amount": "0", "fee": "0.01", "bond_per_byte": 1_000_000,
            "funding": {"maximum": true, "inputs": points}});
        if on_ckb {
            let ty: Script = token.l1_type.clone().into();
            draft["ckb_cells"] = json!([
                simple_cell(plain_cap, args),
                ckb_material(point(7), ckb_output(typed_cap, sender.clone(), ty.clone()), &units[0].to_le_bytes()),
                ckb_material(point(8), ckb_output(typed_cap, sender.clone(), ty), &units[1].to_le_bytes()),
                ckb_material(point(9), ckb_output(SPORE_CAPACITY, sender.clone(), scripts.original.clone()), &data),
            ]);
        } else {
            let typed = |units: u128| Cell::new(typed_cap, sender.clone(), vec![token.wrapped()], Bytes::copy_from_slice(&units.to_le_bytes()));
            let held = Cell::new(SPORE_CAPACITY, sender.clone(), vec![scripts.native.clone()], Bytes::copy_from_slice(&data))?;
            let code = |raw: &'static [u8]| Cell::new(BOND_CAPACITY, sender.clone(), vec![], Bytes::from_static(raw));
            draft["stem_cells"] = json!([live(&point(6), &plain_stem(plain_cap, sender.clone())?),
                live(&point(7), &typed(units[0])?), live(&point(8), &typed(units[1])?), live(&point(9), &held)]);
            draft["stem_code"] = json!(live(&point(5), &code(b"test Lock ELF")?));
            draft["consolidation_code"] = json!([live(&point(19), &code(b"wrapped program")?), live(&point(31), &code(b"test Spore endpoint")?)]);
        }
        let inventory = request("consolidation_cells", draft.clone(), &[])?;
        assert_eq!(inventory["cells"].as_array().unwrap().len(), 4);
        assert_eq!(inventory["programs"].as_array().unwrap().len(), if on_ckb { 0 } else { 2 });
        let reviewed = request("prepare", draft.clone(), &[])?;
        assert_eq!(reviewed["amount"], expected_total.to_string());
        let summary = &reviewed["consolidation"];
        assert_eq!(summary["before"], 4);
        assert_eq!(summary["after"], 2);
        let input_cells = summary["input_cells"].as_array().unwrap();
        assert_eq!(input_cells.iter().map(|cell| &cell["out_point"]).collect::<Vec<_>>(),
            reviewed["inputs"].as_array().unwrap().iter().collect::<Vec<_>>());
        assert_eq!(input_cells, inventory["cells"].as_array().unwrap());
        assert_eq!(input_cells[0]["capacity"], plain_cap.to_string());
        assert_eq!(input_cells[1]["asset"]["amount"], "12345");
        assert_eq!(input_cells[2]["asset"]["amount"], "123");
        assert_eq!(input_cells[3]["asset"]["id"], hex(route.object_id.as_slice()));
        assert_eq!(summary["outputs"][0]["amount"], "12468");
        assert_eq!(summary["outputs"][1]["id"], hex(route.object_id.as_slice()));
        let token_type: Script = if on_ckb { token.l1_type.clone().into() } else { token.wrapped() };
        assert_eq!(summary["outputs"][0]["type_hash"], hex(token_type.calc_script_hash().as_slice()));
        let output_capacity: u64 = summary["outputs"].as_array().unwrap().iter()
            .map(|output| output["capacity"].as_str().unwrap().parse::<u64>().unwrap()).sum();
        assert_eq!(output_capacity, expected_total);
        if on_ckb {
            let packed: ckb_types::packed::Transaction = JsonTx::deserialize(&reviewed["ckb_template"])?.into();
            let transaction = packed.clone().into_view();
            let outputs: Vec<_> = transaction.outputs_with_data_iter().collect();
            assert!(outputs.iter().all(|(output, _)| output.lock() == sender));
            assert_eq!(outputs[0].1.as_ref(), 12468u128.to_le_bytes());
            assert_eq!(outputs[1].0.type_().to_opt(), Some(scripts.original.clone()));
            assert_eq!(outputs[1].1.as_ref(), data);
            assert_eq!(transaction.witnesses().get(4).unwrap().raw_data().as_ref(),
                transfer_cobuild(&scripts.original, route.object_id.as_slice(), &sender, &sender));
            draft["ccc_transaction"] = json!(hex(packed.as_slice()));
        }
        let signed = request("sign", draft.clone(), PHRASE)?;
        assert_eq!(signed["id"], reviewed["id"]);
        assert_eq!(&signed["consolidation"], summary);
        if !on_ckb {
            let transaction = Transaction::from_slice(&unhex(signed["transaction"].as_str().unwrap())?)?;
            let outputs: Vec<_> = transaction.outputs().collect();
            assert!(outputs.iter().all(|output| output.lock() == sender));
            assert_eq!(outputs[0].data().as_ref(), 12468u128.to_le_bytes());
            assert_eq!(outputs[1].type_scripts().next(), Some(scripts.native.clone()));
            assert_eq!(outputs[1].data().as_ref(), data);
            assert_eq!(outputs.iter().map(Cell::capacity).sum::<u64>(), expected_total);
        }

        draft["funding"]["inputs"] = json!([points[1], points[3]]);
        assert!(request("prepare", draft.clone(), &[]).unwrap_err().to_string().contains("fewer Cells"));
        draft["funding"]["inputs"] = json!([points[0], hex(point(99).as_slice())]);
        assert!(request("prepare", draft, &[]).unwrap_err().to_string().contains("unavailable or unsupported"));
    }
    Ok(())
}

#[test]
fn deposit_seals_original_spore_and_committed_content_in_mailbox() -> Result<()> {
    let (config, profile, owner, data) = fixture()?;
    let route = &profile.bridge.as_ref().unwrap().spores[0];
    let scripts = route.scripts(&profile)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let mailbox = ckb_output(BOND_CAPACITY, scripts.escrow.clone(), scripts.mailbox.clone());
    let original = ckb_output(SPORE_CAPACITY, account::ckb_lock(args), scripts.original.clone());
    let native_owner = account::stem_lock(&profile.stem.lock_code, args);
    let mut draft = json!({
        "profile": config, "sender_args": owner["args"], "kind": "spore_deposit",
        "recipient": owner["stem"], "amount": "0", "fee": "0.001", "bond_per_byte": 1_000_000,
        "ckb_cells": [simple_cell(20_000_000_000, args)],
        "spore": {
            "id": hex(route.object_id.as_slice()),
            "ckb_object": ckb_material(point(43), original, &data),
            "mailbox": ckb_material(point(44), mailbox.clone(), &[0; MailboxState::HEADER]),
        },
    });
    set_signing_context(&mut draft, &profile, route, &scripts, &native_owner)?;
    let review = request("prepare", draft.clone(), &[])?;
    assert_eq!(review["spore"]["cluster_id"], hex(&[38; 32]));
    assert_eq!(review["spore"]["content_hash"], hex(&blake2b_256(&data)));
    let tx: ckb_types::packed::Transaction = JsonTx::deserialize(&review["ckb_template"])?.into();
    draft["ccc_transaction"] = json!(hex(tx.as_slice()));
    let signed = request("sign", draft.clone(), PHRASE)?;
    assert_eq!(signed["id"], review["id"]);
    let signed: ckb_types::packed::Transaction = JsonTx::deserialize(&signed["transaction"])?.into();
    let signed = signed.into_view();
    let outputs: Vec<_> = signed.outputs_with_data_iter().collect();
    assert_eq!(outputs[0].0.as_slice(), mailbox.as_slice());
    assert_eq!(outputs[1].0.lock(), scripts.escrow);
    assert_eq!(outputs[1].0.type_().to_opt(), Some(scripts.original.clone()));
    assert_eq!(u64::from(outputs[1].0.capacity()), SPORE_CAPACITY);
    assert_eq!(outputs[1].1.as_ref(), data);
    let state = MailboxState::decode(&outputs[0].1).unwrap();
    assert_eq!(state.next_nonce, 1);
    let msg = Message::decode(state.outgoing).unwrap();
    assert_eq!(review["message_id"], hex(&msg.id()));
    assert_eq!(review["message_hash"], hex(&blake2b_256(state.outgoing)));
    assert_eq!(&msg.payload[64..68], CONTENT_COMMITMENT_TAG);
    let transfer = CellTransfer::decode(msg.payload).unwrap();
    assert_eq!(transfer.recipient.as_slice(), native_owner.calc_script_hash().as_slice());
    assert!(matches!(transfer.content, TransferContent::Committed { .. }));
    assert!(signed.witnesses().get(0).unwrap().raw_data().is_empty());
    let wallet_input = signed.witnesses().get(1).unwrap().raw_data();
    let seal = WitnessArgs::from_slice(&wallet_input)?.lock().to_opt().unwrap().raw_data();
    assert_eq!(seal.len(), 65);

    // Recover the signer using the CKB group digest, including the extra CoBuild witness.
    let blank = WitnessArgs::new_builder().lock(Some(Bytes::from(vec![0; 65])).pack()).build();
    let mut hash = new_blake2b();
    hash.update(signed.hash().as_slice());
    hash.update(&(blank.as_slice().len() as u64).to_le_bytes());
    hash.update(blank.as_slice());
    for witness in signed.witnesses().into_iter().skip(2) {
        let raw = witness.raw_data();
        hash.update(&(raw.len() as u64).to_le_bytes());
        hash.update(&raw);
    }
    let mut digest = [0; 32];
    hash.finalize(&mut digest);
    let signature = secp256k1::ecdsa::RecoverableSignature::from_compact(&seal[..64], i32::from(seal[64]).try_into()?)?;
    let public = secp256k1::Secp256k1::verification_only().recover_ecdsa(&secp256k1::Message::from_digest(digest), &signature)?;
    assert_eq!(blake2b_256(public.serialize())[..20], args);
    assert_eq!(&signed.witnesses().get(3).unwrap().raw_data()[..4], &0xff000001u32.to_le_bytes());

    draft["spore"].as_object_mut().unwrap().remove("bond");
    assert!(request("sign", draft, PHRASE).is_err());
    Ok(())
}

#[test]
fn return_keeps_the_bond_and_checks_the_original_ckb_release() -> Result<()> {
    let (config, profile, owner, data) = fixture()?;
    let route = &profile.bridge.as_ref().unwrap().spores[0];
    let scripts = route.scripts(&profile)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let native_owner = account::stem_lock(&profile.stem.lock_code, args);
    let ckb_recipient = account::ckb_lock(NEW_OWNER);
    let recipient = account::ckb_address(&profile.ckb.hrp, &ckb_recipient)?;
    let object = Cell::new(20_000_000_000, native_owner.clone(), vec![scripts.native.clone()], Bytes::copy_from_slice(&data))?;
    let mailbox = ckb_output(BOND_CAPACITY, scripts.escrow.clone(), scripts.mailbox.clone());
    let original = ckb_output(SPORE_CAPACITY, scripts.escrow.clone(), scripts.original.clone());
    let origin = TransactionBuilder::default()
        .output(mailbox.clone())
        .output_data(Bytes::from(vec![0; 40]).pack())
        .output(original.clone())
        .output_data(Bytes::copy_from_slice(&data).pack())
        .build();
    let escrow = OutPoint::new(origin.hash(), 1);
    let mut draft = json!({
        "profile": config, "sender_args": owner["args"], "kind": "spore_return",
        "recipient": recipient, "amount": "0", "fee": "0.001", "bond_per_byte": 1_000_000,
        "spore": {
            "id": hex(route.object_id.as_slice()), "native_object": live(&point(45), &object),
            "ckb_object": ckb_material(escrow.clone(), original.clone(), &data),
        },
    });
    set_signing_context(&mut draft, &profile, route, &scripts, &native_owner)?;
    let review = request("prepare", draft.clone(), &[])?;
    let signed = request("sign", draft.clone(), PHRASE)?;
    assert_eq!(review["id"], signed["id"]);
    let native = Transaction::from_slice(&unhex(signed["transaction"].as_str().unwrap())?)?;
    let group = native.messages().next().unwrap();
    assert_eq!(group.group_index, u16::from(scripts.bond.as_slice() > native_owner.as_slice()));
    assert_eq!(native.witnesses().next().unwrap().group_index, 1 - group.group_index);
    assert_eq!(native.outputs().next().unwrap().capacity(), BOND_CAPACITY);
    assert!(!native.outputs().any(|cell| cell.type_scripts().len() != 0));
    let msg = Message::decode(&group.actions[0].data).unwrap();
    assert_eq!(msg.nonce, return_nonce(point(42).as_slice().try_into()?));
    assert_eq!(review["message_id"], hex(&msg.id()));

    // Exercise the observer's binding to the actual mailbox witness and original escrow input.
    let mut delivery = (group.actions[0].data.len() as u32).to_le_bytes().to_vec();
    delivery.extend_from_slice(&[0; 8]);
    delivery.extend_from_slice(&group.actions[0].data);
    let witness = WitnessArgs::new_builder().input_type(Some(Bytes::from(delivery)).pack()).build();
    let released = original.as_builder().lock(ckb_recipient.clone()).build();
    let payout = |content: &[u8], mailbox_witness: bool| {
        let witnesses = if mailbox_witness {
            vec![witness.as_bytes().pack(), ckb_types::packed::Bytes::default()]
        } else {
            vec![ckb_types::packed::Bytes::default(), witness.as_bytes().pack()]
        };
        TransactionBuilder::default()
            .input(CkbInput::new_builder().previous_output(OutPoint::new(origin.hash(), 0)).build())
            .input(CkbInput::new_builder().previous_output(escrow.clone()).build())
            .output(mailbox.clone())
            .output_data(Bytes::from(vec![0; 40]).pack())
            .output(released.clone())
            .output_data(Bytes::copy_from_slice(content).pack())
            .set_witnesses(witnesses)
            .build()
    };
    let evidence = |tx: TransactionView| {
        let mut body = json!({
            "profile": config, "id": hex(route.object_id.as_slice()), "escrow_input": JsonPoint::from(escrow.clone()),
            "message_id": review["message_id"], "message_hash": review["message_hash"], "recipient": recipient,
            "content_hash": review["spore"]["content_hash"],
            "tx_hash": hex(tx.hash().as_slice()), "transaction": JsonTx::from(tx.data()), "escrow_transaction": JsonTx::from(origin.data()),
        });
        crate::tests::add_ckb_inclusion(&mut body, &tx);
        body
    };
    assert_eq!(request("spore_release", evidence(payout(&data, true)), &[])?["matches"], true);
    assert!(request("spore_release", evidence(payout(&data, false)), &[]).is_err());
    let mut wrong_witness = evidence(payout(&data, true));
    wrong_witness["transaction"] = json!(JsonTx::from(payout(&data, false).data()));
    assert!(request("spore_release", wrong_witness, &[]).is_err());
    let mut wrong = data;
    let last = wrong.len() - 1;
    wrong[last] ^= 1;
    assert!(request("spore_release", evidence(payout(&wrong, true)), &[]).is_err());
    draft["spore"]["ckb_object"]["output_data"] = json!(hex(&wrong));
    assert!(request("prepare", draft, &[]).is_err());
    Ok(())
}

#[test]
fn import_binds_guardian_certificate_to_the_live_mailbox_and_recipient() -> Result<()> {
    let (mut config, _, owner, data) = fixture()?;
    let guardian = SigningKey::from_bytes(&[58; 32]);
    let generation = [59; 32];
    config["bridge"]["reference_authority"] = json!({
        "generation": hex(&generation),
        "guardians": [{"ed25519": hex(guardian.verifying_key().as_bytes()), "power": 1}],
    });
    let profile = Profile::read(&config)?;
    let route = &profile.bridge.as_ref().unwrap().spores[0];
    let scripts = route.scripts(&profile)?;
    let args = account::arguments(&account::key(PHRASE, 0)?);
    let funder = account::stem_lock(&profile.stem.lock_code, args);
    let recipient = account::stem_lock(&profile.stem.lock_code, NEW_OWNER);
    let mailbox = ckb_output(BOND_CAPACITY, scripts.escrow.clone(), scripts.mailbox.clone());
    let original = ckb_output(SPORE_CAPACITY, scripts.escrow.clone(), scripts.original.clone());
    let packet = message(&profile, &scripts, &recipient, &data, 0, false)?;
    let mut mailbox_data = vec![0; MailboxState::HEADER];
    mailbox_data[..8].copy_from_slice(&1u64.to_le_bytes());
    mailbox_data.extend_from_slice(&packet.record);
    let genesis = Byte32::from_slice(profile.ckb.genesis.as_bytes())?;
    let anchor = L1Anchor { height: 4, hash: blake2b_256(b"CKB anchor").pack() };
    let reference = L1Reference {
        kind: L1ReferenceKind::Historical,
        genesis,
        out_point: point(46),
        creation: anchor.clone(),
        anchor,
        output: mailbox.clone(),
        data: Bytes::from(mailbox_data.clone()),
    };
    let record = reference.encode();
    let body = encode_reference_set(&[&record])?;
    let digest = l1_reference_digest(&profile.stem.network, &generation, &body);
    let signature = guardian.sign(digest.as_slice()).to_bytes();
    let funds = plain_stem(SPORE_CAPACITY * 2, funder.clone())?;
    let mut draft = json!({
        "profile": config, "sender_args": owner["args"], "kind": "spore_import",
        "recipient": account::stem_address(&profile.stem.network, NEW_OWNER)?, "amount": "6000", "fee": "0.001",
        "bond_per_byte": 1_000_000, "stem_cells": [live(&point(47), &funds)],
        "spore": {
            "id": hex(route.object_id.as_slice()),
            "ckb_object": ckb_material(OutPoint::new(reference.out_point.tx_hash(), 1), original, &data),
            "mailbox": ckb_material(reference.out_point, mailbox, &mailbox_data),
            "votes": [{"records": [hex(&record)], "signer": 0, "signature": hex(&signature)}],
        },
    });
    set_signing_context(&mut draft, &profile, route, &scripts, &funder)?;
    let review = request("prepare", draft.clone(), &[])?;
    let signed = request("sign", draft.clone(), PHRASE)?;
    assert_eq!(review["id"], signed["id"]);
    let native = Transaction::from_slice(&unhex(signed["transaction"].as_str().unwrap())?)?;
    let certificate = native.l1_reference_certificate().context("Missing CKB reference certificate")?;
    assert_eq!(certificate.body(), body);
    assert_eq!(certificate.attestations().collect::<Vec<_>>(), vec![Attestation { guardian: 0, signature }]);
    let group = native.messages().next().unwrap();
    assert_eq!(group.group_index, u16::from(scripts.bond.as_slice() > funder.as_slice()));
    assert_eq!(group.actions[0].kind, RECEIVE_ACTION);
    assert_eq!(group.actions[0].data.as_ref(), packet.record.as_slice());
    let outputs: Vec<_> = native.outputs().collect();
    assert_eq!(outputs[0].capacity(), BOND_CAPACITY);
    assert_eq!(outputs[1].capacity(), SPORE_CAPACITY);
    assert_eq!(outputs[1].lock(), recipient);
    assert_eq!(outputs[1].type_scripts().next(), Some(scripts.native));
    assert_eq!(outputs[1].data().as_ref(), data);

    let mut altered = draft.clone();
    altered["recipient"] = owner["stem"].clone();
    assert!(request("prepare", altered, &[]).is_err());
    draft["spore"]["votes"][0]["signature"] = json!(hex(&[0; 64]));
    assert!(request("prepare", draft, &[]).is_err());
    Ok(())
}
