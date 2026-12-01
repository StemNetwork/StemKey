use ckb_types::{
    core::{DepType, ScriptHashType, TransactionBuilder},
    packed::{CellDep, CellInput, WitnessArgs},
};
use ed25519_dalek::Signer;
use stem::native_store::{BridgeGenesis, LaneGenesis, RecipientLock, Retention, Store, lane_id};
use stem_bridge_wire::{
    intercell::{MailboxState, Message},
    spore::{CKB_SPORE_CODE, CellTransfer, TransferContent},
};
use stem_ledger::{
    Cell, Transaction,
    protocol::{
        BridgeMint, L1Anchor, Limits, MintObservation, VaultUpdate,
        l1_reference::{L1Reference, L1ReferenceKind, encode_reference_set, l1_reference_digest},
    },
    record,
};
use stem_stake::intercell::Inbox;

use super::{support::*, *};

const RECEIVER: &[u8] = b"legal winner thank year wave sausage worth useful legal winner thank yellow";

#[test]
#[ignore = "requires the released CKB Spore V2 binary"]
fn wallet_spore_preserves_the_original_across_ckb_and_stem() -> Result<()> {
    let mut ckb = Fixture::new()?;
    let mut stem = super::super::Fixture::new()?;
    stem.spec.network = NETWORK.pack();
    stem.spec.limits.cell_write_bytes = 512 * 1024;
    let genesis = Byte32::from_slice(&hex_bytes(&ckb.profile["ckb"]["genesis"])?)?;
    let spore =
        std::fs::read(std::env::var_os("STEM_WALLET_SPORE_V2").context("Set STEM_WALLET_SPORE_V2 to the published binary")?)?;
    assert_eq!(ckb_hash::blake2b_256(&spore), CKB_SPORE_CODE, "unexpected Spore V2 program");
    let mailbox_program = build_contract("--bin", "intercell-mailbox")?;
    let escrow_program = build_contract("--bin", "ckb-spore-escrow")?;
    let endpoint_program = build_contract("--bin", "stem-spore")?;
    let mailbox_code: Byte32 = ckb_hash::blake2b_256(&mailbox_program).pack();
    let escrow_code: Byte32 = ckb_hash::blake2b_256(&escrow_program).pack();
    let endpoint_code: Byte32 = ckb_hash::blake2b_256(&endpoint_program).pack();
    let deps = [code_cell(51, spore.into()), code_cell(52, mailbox_program), code_cell(53, escrow_program)];

    let fee_key = [79; 32];
    let publisher = CheckpointPublisher::new(&ckb, fee_key)?;
    let checkpoint_code = publisher.code;
    let checkpoint_id = publisher.id;
    let guardian = SigningKey::from_bytes(&[56; 32]);
    let authority: Byte32 = [57; 32].pack();
    let vault = script(
        [58; 32],
        ScriptHashType::Data2,
        &[&[59; 32][..], &checkpoint_code, &checkpoint_id, genesis.as_slice(), &NETWORK].concat(),
    );
    let prior = L1Anchor { height: 38, hash: [60; 32].pack() };
    let expected_vault = point(62);
    let limits = Limits { operations: 4, bytes: 128 * 1024, signatures: 4 };
    stem.spec.bridge = Some(BridgeGenesis {
        l1_genesis: genesis.clone(),
        confirmations: 1,
        anchor: prior.clone(),
        guardian_generation: authority.clone(),
        guardians: vec![Member { key: guardian.verifying_key().to_bytes(), power: 1 }],
        wrapped_code_hash: [63; 32].pack(),
        burn_code_hash: [64; 32].pack(),
        lanes: vec![LaneGenesis { vault_type: vault.clone(), vault: expected_vault.clone(), l1_type: None }],
        recipient_locks: vec![RecipientLock {
            code_hash: ckb.owner().code_hash(),
            hash_type: ScriptHashType::Type,
            args_len: 20,
        }],
        reserved_recipient_locks: vec![],
        mint_limits: limits,
        settlement_limits: limits,
        anchor_limits: limits,
        deposits_per_block: 4,
        intercell_mailbox_code: Some(mailbox_code.clone()),
        checkpoint_fee_fund_code: None,
        fee_funds: None,
    });
    let old_native_lock = stem.spec.development_cells.remove(0).1;
    stem.spec.development_cells.clear();
    stem.spec.development_validators = vec![(ckb.key(), 1)];
    let directory = tempfile::tempdir()?;
    let mut store = Store::open(directory.path(), &stem.spec, Retention::Archive)?;
    let checkpoint = publisher.kind(&ckb, &store)?;
    let object_id = [65; 32];
    ckb.profile.as_object_mut().unwrap().remove("staking");
    ckb.profile["stem"]["genesis"] = json!(hex(store.genesis_id().as_slice()));
    ckb.profile["stem"]["lock_code"] = json!(hex(stem.lock.code_hash().as_slice()));
    ckb.profile["bridge"] = json!({
        "vault_type": JsonScript::from(vault.clone()), "checkpoint_type": JsonScript::from(checkpoint.clone()),
        "confirmations": 1, "burn_code": hex(&[64; 32]),
        "reference_authority": {"generation": hex(authority.as_slice()),
            "guardians": [{"ed25519": hex(guardian.verifying_key().as_bytes()), "power": 1}]},
        "spores": [{"object_id": hex(&object_id), "label": "Wallet Spore", "mailbox_id": hex(&[66; 32]),
            "mailbox_code": hex(mailbox_code.as_slice()), "mailbox_dep": JsonPoint::from(deps[1].out_point.clone()),
            "escrow_code": hex(escrow_code.as_slice()), "escrow_dep": JsonPoint::from(deps[2].out_point.clone()),
            "endpoint_code": hex(endpoint_code.as_slice()), "endpoint_dep": JsonPoint::from(point(67)),
            "spore_dep": JsonPoint::from(deps[0].out_point.clone())}],
    });
    let route = stem_wallet_android::request("spores", ckb.profile.clone(), &[])?[0].clone();
    let first = stem_wallet_android::request("account", ckb.profile.clone(), PHRASE)?;
    let second = stem_wallet_android::request("account", ckb.profile.clone(), RECEIVER)?;
    let origin_type = json_script(&route["original_type"])?;
    let mailbox_type = json_script(&route["mailbox_type"])?;
    let escrow_lock = json_script(&route["escrow_lock"])?;
    let owner = |account: &Value| -> Result<Script> {
        Ok(script(stem.lock.code_hash().unpack(), ScriptHashType::Data, &hex_bytes(&account["args"])?))
    };
    let first_lock = owner(&first)?;
    let second_lock = owner(&second)?;
    let endpoint_args = [
        origin_type.calc_script_hash().as_slice(),
        genesis.as_slice(),
        mailbox_code.as_slice(),
        &[66; 32],
        escrow_code.as_slice(),
        &checkpoint_code,
        &checkpoint_id,
    ]
    .concat();
    let endpoint = script(endpoint_code.unpack(), ScriptHashType::Data, &endpoint_args);
    let object_type = script(endpoint_code.unpack(), ScriptHashType::Data, endpoint.calc_script_hash().as_slice());
    assert_eq!(route["native_type_hash"], hex(object_type.calc_script_hash().as_slice()));

    let code = Cell::new(50_000 * CKB, first_lock.clone(), vec![], endpoint_program)?;
    let bond = Cell::new(100 * CKB, endpoint, vec![], Bytes::new())?;
    let outputs = vec![old_native_lock, code, bond.clone(), plain(500, &first_lock)?, plain(500, &second_lock)?];
    let adopted = L1Anchor { height: 40, hash: [69; 32].pack() };
    let mint = BridgeMint { l1_genesis: genesis.clone(), deposits: vec![point(70)] };
    let observation = MintObservation {
        authority: authority.clone(),
        previous_anchor: prior,
        anchor: adopted.clone(),
        vault: VaultUpdate {
            lane: lane_id(&genesis, &vault.calc_script_hash(), None),
            input: expected_vault,
            output: point(71),
        },
        capacity: outputs.iter().map(Cell::capacity).sum(),
        units: 0,
    };
    let digest = Transaction::bridge_mint_signing_digest(&stem.spec.network, &mint, &observation, vec![], outputs.clone())?;
    let mint =
        Transaction::bridge_mint(mint, certificate(&guardian, digest.as_slice(), observation.encode())?, vec![], outputs)?;
    let boot = mint.id(&stem.spec.network);
    let funded = |index| OutPoint::new(boot.clone(), index);
    ckb.profile["stem"]["lock_dep"] = json!(JsonPoint::from(funded(0)));
    ckb.profile["bridge"]["spores"][0]["endpoint_dep"] = json!(JsonPoint::from(funded(1)));
    commit(&mut store, mint)?;

    let cluster_id = [72; 32];
    let content = vec![b'x'; 4800];
    let data = Bytes::from(molecule_table(&[
        &molecule_bytes(b"text/plain;immortal=true"),
        &molecule_bytes(&content),
        &molecule_bytes(&cluster_id),
    ]));
    let mailbox =
        ckb_cell(73, 1_000, escrow_lock.clone(), Some(mailbox_type.clone()), Bytes::from(vec![0; MailboxState::HEADER]));
    let original = ckb_cell(74, 6_000, ckb.owner(), Some(origin_type.clone()), data.clone());
    let funds = ckb.funds(75);
    let mut material = json!({
        "id": hex(&object_id), "ckb_object": wire(&original), "mailbox": wire(&mailbox),
        "bond": live(&store, &funded(2))?, "code": live(&store, &funded(1))?,
    });
    let deposit = json!({
        "profile": ckb.profile, "sender_args": first["args"], "kind": "spore_deposit", "recipient": first["stem"],
        "amount": "0", "fee": "0.001", "spore": material, "ckb_cells": [wire(&funds)],
    });
    let (signed, deposit) = ckb.sign(deposit)?;
    assert_eq!(signed["spore"]["cluster_id"], hex(&cluster_id));
    assert_eq!(signed["spore"]["content_hash"], hex(&ckb_hash::blake2b_256(&data)));
    ckb.execute_with(deposit.clone(), vec![mailbox, original, funds], deps.clone()).context("CKB Spore wallet deposit")?;
    let held_mailbox = successor(&deposit, 0);
    let held_original = successor(&deposit, 1);
    assert_eq!(held_original.cell_output.type_().to_opt(), Some(origin_type.clone()));
    assert_eq!(held_original.mem_cell_data.as_ref().unwrap(), &data);
    let mailbox_data = held_mailbox.mem_cell_data.as_ref().unwrap();
    let state = MailboxState::decode(mailbox_data).context("Malformed signed mailbox")?;
    let message = Message::decode(state.outgoing).context("Missing signed custody message")?;
    assert!(matches!(CellTransfer::decode(message.payload).unwrap().content, TransferContent::Committed { .. }));
    let reference = L1Reference {
        kind: L1ReferenceKind::Historical,
        genesis,
        out_point: held_mailbox.out_point.clone(),
        creation: L1Anchor { height: 39, hash: [76; 32].pack() },
        anchor: adopted,
        output: held_mailbox.cell_output.clone(),
        data: mailbox_data.clone(),
    }
    .encode();
    let set = encode_reference_set(&[reference.clone()])?;
    let digest = l1_reference_digest(&stem.spec.network, &authority.unpack(), &set);
    material["votes"] =
        json!([{"records": [hex(&reference)], "signer": 0, "signature": hex(&guardian.sign(digest.as_slice()).to_bytes())}]);
    material["ckb_object"] = wire(&held_original);
    material["mailbox"] = wire(&held_mailbox);
    let lock_dep = live(&store, &funded(0))?;
    let draft = |kind: &str, account: &Value, recipient: &Value, amount: &str, spore: &Value, coins: Vec<String>| {
        json!({
            "profile": ckb.profile, "sender_args": account["args"], "kind": kind, "recipient": recipient, "amount": amount, "fee": "0.001",
            "spore": spore, "stem_cells": coins, "stem_code": lock_dep, "bond_per_byte": stem.spec.capacity.bond_per_byte,
            "state_overhead": stem.spec.capacity.state_overhead,
        })
    };
    let import = draft("spore_import", &first, &first["stem"], "100", &material, vec![live(&store, &funded(3))?]);
    let (imported, transaction) = sign_stem(import, PHRASE)?;
    assert_eq!(imported["message_id"], signed["message_id"]);
    let import_id = commit(&mut store, transaction).context("STEM wallet import")?;
    let object = OutPoint::new(import_id.clone(), 1);
    let bond_point = OutPoint::new(import_id.clone(), 0);
    let change = OutPoint::new(import_id, 2);
    let (issued, path) = store.prove_cell(&object)?;
    let issued = issued.context("Mapped Spore is not live")?;
    assert_eq!(issued.cell.data(), data);
    assert_eq!(issued.cell.type_scripts().next(), Some(object_type.clone()));
    let tree = stem_ledger::patricia::Patricia::new(store.network().clone(), stem_ledger::patricia::Namespace::Cells);
    assert!(record::verify_cell(&tree, &store.tip().state.cell_root.unpack(), &object, Some(&issued), &path));

    material["native_object"] = json!(live(&store, &object)?);
    material["bond"] = json!(live(&store, &bond_point)?);
    let transfer = draft("spore_send", &first, &second["stem"], "0", &material, vec![live(&store, &change)?]);
    let (_, transaction) = sign_stem(transfer, PHRASE)?;
    let to_second = OutPoint::new(commit(&mut store, transaction).context("STEM wallet transfer")?, 0);
    let transferred = store.prove_cell(&to_second)?.0.context("Transferred Spore is unavailable")?;
    assert_eq!(transferred.cell.lock(), second_lock);
    assert_eq!(transferred.cell.data(), data);
    assert_eq!(transferred.cell.type_scripts().next(), Some(object_type));
    material["native_object"] = json!(live(&store, &to_second)?);
    let return_to = &second["ckb"];
    let return_draft = draft("spore_return", &second, return_to, "0", &material, vec![live(&store, &funded(4))?]);
    let (returned, transaction) = sign_stem(return_draft, RECEIVER)?;
    let return_id = commit(&mut store, transaction).context("STEM wallet return")?;
    let (burned, absence) = store.prove_cell(&to_second)?;
    assert!(burned.is_none());
    assert!(record::verify_cell(&tree, &store.tip().state.cell_root.unpack(), &to_second, None, &absence));
    let successor_bond =
        store.prove_cell(&OutPoint::new(return_id, 0))?.0.context("Return did not preserve the endpoint bond")?;
    assert_eq!(successor_bond.cell.as_slice(), bond.as_slice());

    let id: [u8; 32] = hex_bytes(&returned["message_id"])?.try_into().expect("32-byte message ID");
    let (record, proof) = store.prove_intercell(false, &id)?;
    let record = record.context("Missing return outbox record")?;
    assert!(Store::verify_intercell(store.network(), store.tip(), false, &id, Some(&record), &proof));
    let message = Message::decode(&record).unwrap();
    let recipient = json_script(&second["ckb_lock"])?;
    let mut inbox = Inbox::new(message.receiver);
    let replay = inbox.path(&id);
    inbox.insert(id)?;
    let path = proof.encode()?;
    let delivered =
        [&(record.len() as u32).to_le_bytes()[..], &(path.len() as u32).to_le_bytes(), &[0; 4], &record, &path, &replay]
            .concat();
    let checkpoint = publisher.publish(&ckb, &store, checkpoint)?;
    let fee_owner = relayer_lock(&ckb.owner(), &fee_key)?;
    let fee_input = ckb_cell(80, 10_000, fee_owner, None, Bytes::new());
    let inputs = vec![held_mailbox.clone(), held_original.clone(), fee_input.clone()];
    let release = TransactionBuilder::default()
        .cell_dep(CellDep::new_builder().out_point(ckb.secp_group.out_point.clone()).dep_type(DepType::DepGroup).build())
        .cell_deps(deps.iter().chain([&checkpoint]).map(|dep| CellDep::new_builder().out_point(dep.out_point.clone()).build()))
        .inputs(inputs.iter().map(|cell| CellInput::new_builder().previous_output(cell.out_point.clone()).build()))
        .output(held_mailbox.cell_output.clone())
        .output_data(Bytes::from([state.next_nonce.to_le_bytes().as_slice(), &inbox.root()].concat()).pack())
        .output(held_original.cell_output.clone().as_builder().lock(recipient.clone()).build())
        .output_data(data.clone().pack())
        .output(fee_input.cell_output.clone().as_builder().capacity(10_000 * CKB - FEE).build())
        .output_data(Bytes::new().pack())
        .witness(WitnessArgs::new_builder().input_type(Some(Bytes::from(delivered)).pack()).build().as_bytes().pack())
        .witness(packed::Bytes::default())
        .witness(packed::Bytes::default())
        .witness(Bytes::from(transfer_cobuild(&origin_type, &object_id, &escrow_lock, &recipient)).pack())
        .build();
    let release = sign_relay(release, 2, &fee_key)?;
    ckb.execute_with(release.clone(), inputs, deps.into_iter().chain([checkpoint])).context("CKB Spore release")?;
    let final_spore = successor(&release, 1);
    assert_eq!(final_spore.cell_output.lock(), recipient);
    assert_eq!(final_spore.cell_output.type_().to_opt(), Some(origin_type));
    assert_eq!(final_spore.cell_output.capacity(), held_original.cell_output.capacity());
    assert_eq!(final_spore.mem_cell_data.unwrap(), data);
    let mut evidence = json!({
        "profile": ckb.profile, "id": hex(&object_id), "message_id": returned["message_id"],
        "message_hash": returned["message_hash"], "recipient": return_to, "content_hash": returned["spore"]["content_hash"],
        "escrow_input": returned["escrow_input"], "escrow_transaction": JsonTx::from(deposit.data()),
        "transaction": JsonTx::from(release.data()), "tx_hash": hex(release.hash().as_slice()),
    });
    add_inclusion(&mut evidence, &release);
    assert_eq!(stem_wallet_android::request("spore_release", evidence, &[])?["matches"], true);
    Ok(())
}

fn molecule_table(fields: &[&[u8]]) -> Vec<u8> {
    let mut offset = 4 + 4 * fields.len();
    let size = offset + fields.iter().map(|field| field.len()).sum::<usize>();
    let mut data = (size as u32).to_le_bytes().to_vec();
    for field in fields {
        data.extend_from_slice(&(offset as u32).to_le_bytes());
        offset += field.len();
    }
    data.extend(fields.iter().flat_map(|field| field.iter().copied()));
    data
}

fn molecule_bytes(data: &[u8]) -> Vec<u8> {
    [&(data.len() as u32).to_le_bytes()[..], data].concat()
}

fn transfer_cobuild(kind: &Script, id: &[u8; 32], source: &Script, target: &Script) -> Vec<u8> {
    let info = hex::decode("23cde495cfd125019140ea933e76e3cbf16189483232ab5a05d88fb34d1023e1").unwrap();
    let from = [&0u32.to_le_bytes(), source.as_slice()].concat();
    let to = [&0u32.to_le_bytes(), target.as_slice()].concat();
    let detail = [&1u32.to_le_bytes(), molecule_table(&[id, &from, &to]).as_slice()].concat();
    let action = molecule_table(&[&info, kind.calc_script_hash().as_slice(), &molecule_bytes(&detail)]);
    let actions = molecule_table(&[&molecule_table(&[&action])]);
    [&0xff000001u32.to_le_bytes(), molecule_table(&[&molecule_bytes(&[]), &actions]).as_slice()].concat()
}
