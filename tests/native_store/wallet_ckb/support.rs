use std::collections::BTreeMap;

use ckb_types::{
    core::{DepType, ScriptHashType, TransactionBuilder},
    packed::{CellDep, CellInput, WitnessArgs},
};
use ed25519_dalek::Signer;
use prost::Message;
use stem::native_store::Store;
use stem_ledger::{Cell, Transaction, block::Header, protocol::Certificate, record};
use stem_stake::{
    Attestation,
    history::{self, Frontier},
    jolteon::{Committee, CommitteeChange, FinalityProof, Point},
    settlement::ckb::{self, Advance, Policy, Tip},
};

use super::*;

pub(super) struct CheckpointPublisher {
    program: CellMeta,
    seed: CellMeta,
    fee_key: [u8; 32],
    pub code: [u8; 32],
    pub id: [u8; 32],
}

pub(super) struct PublishedCheckpoint {
    pub cell: CellMeta,
    pub transaction: TransactionView,
    fee: CellMeta,
}

pub(super) struct CheckpointAdvance<'a> {
    pub height: u64,
    pub committee: &'a CommitteeChange,
    pub proof: Vec<u8>,
    pub terminal: bool,
}

impl CheckpointPublisher {
    pub fn new(ckb: &Fixture, fee_key: [u8; 32]) -> Result<Self> {
        let program = build_contract("--bin", "jolteon-checkpoint")?;
        let code = ckb_hash::blake2b_256(&program);
        let seed = ckb_cell(240, 5_000, relayer_lock(&ckb.owner(), &fee_key)?, None, Bytes::new());
        let input = CellInput::new_builder().previous_output(seed.out_point.clone()).build();
        let id = ckb_hash::blake2b_256([input.as_slice(), &0u64.to_le_bytes()].concat());
        Ok(Self { program: code_cell(241, program), seed, fee_key, code, id })
    }

    pub fn kind(&self, ckb: &Fixture, store: &Store) -> Result<Script> {
        let genesis = hex_bytes(&ckb.profile["ckb"]["genesis"])?;
        let roster = stem_stake::jolteon::roster_id(&hex_bytes(&ckb.profile["stem"]["committee"])?);
        let args = [self.id.as_slice(), store.network().as_slice(), &genesis, store.genesis_id().as_slice(), &roster].concat();
        Ok(script(self.code, ScriptHashType::Data2, &args))
    }

    pub fn publish(&self, ckb: &Fixture, store: &Store, kind: Script) -> Result<CellMeta> {
        Ok(self.publish_with_transaction(ckb, store, kind)?.cell)
    }

    pub fn publish_with_transaction(&self, ckb: &Fixture, store: &Store, kind: Script) -> Result<PublishedCheckpoint> {
        let policy = Policy::decode(&kind.args().raw_data())?;
        let decoded = CommitteeChange::decode(&hex_bytes(&ckb.profile["stem"]["committee"])?)?;
        let committee = Committee::new(policy.network, policy.genesis, 0, &decoded.members)?;
        let height = store.tip().context.height;
        let proof = certify_height(store, height, 0, &committee, &ckb.validator)?;
        let verified =
            stem_ledger::light::FinalityVerifier::new(store.network().clone(), store.genesis_id().clone(), &decoded.members)?
                .verify(&proof, false)?;
        assert_eq!(verified.header(), store.tip());
        let advance = CheckpointAdvance { height, committee: &decoded, proof, terminal: false };
        self.advance(ckb, store, kind, None, advance)
    }

    pub fn advance(
        &self,
        ckb: &Fixture,
        store: &Store,
        kind: Script,
        previous: Option<&PublishedCheckpoint>,
        advance: CheckpointAdvance<'_>,
    ) -> Result<PublishedCheckpoint> {
        let policy = Policy::decode(&kind.args().raw_data())?;
        let prior = previous.map(|checkpoint| Tip::decode(checkpoint.cell.mem_cell_data.as_deref().unwrap())).transpose()?;
        let start = prior.as_ref().map_or(0, Tip::height);
        let height = advance.height;
        anyhow::ensure!(height > start, "Test checkpoint must advance");
        let mut frontier = Frontier::empty(policy.network);
        let mut nodes = BTreeMap::new();
        for at in 0..height {
            let historical = store.header(at)?.context("Missing checkpoint history header")?;
            frontier.append_indexed(at, &historical.id(store.network()).unpack(), |start, level, node| {
                nodes.insert((start, level), node);
            })?;
        }
        let node = |start, level| nodes.get(&(start, level)).copied().context("Missing checkpoint history subtree");
        let previous_frontier = Frontier::from_index(policy.network, start, node)?.encode();
        let suffix = history::extension(start + 1, height, node)?.into_iter().flatten().collect();
        let genesis_header =
            if prior.is_none() { store.header(0)?.context("Missing genesis Header")?.encode().to_vec() } else { vec![] };
        let payload = Advance {
            roster: advance.committee.encode(),
            genesis_header,
            previous_frontier,
            suffix,
            proof: advance.proof,
            terminal: advance.terminal,
        }
        .encode_to_vec();
        let tip = ckb::verify(&policy, prior.as_ref(), &payload)?;
        let expected = store.header(height)?.context("Missing checkpoint Header")?;
        assert_eq!(tip.header.as_slice(), expected.encode().as_ref());
        let lock = kind.clone().as_builder().args(kind.calc_script_hash().as_slice().pack()).build();
        let output = CellOutput::new_builder().capacity(1_000 * CKB).lock(lock).type_(Some(kind).pack()).build();
        let fee = previous.map_or(&self.seed, |checkpoint| &checkpoint.fee);
        let change_capacity = u64::from(fee.cell_output.capacity()) - FEE - if previous.is_none() { 1_000 * CKB } else { 0 };
        let change = fee.cell_output.clone().as_builder().capacity(change_capacity).build();
        let witness = WitnessArgs::new_builder().input_type(Some(Bytes::from(payload)).pack()).build();
        let inputs: Vec<_> = previous.map(|checkpoint| &checkpoint.cell).into_iter().chain([fee]).cloned().collect();
        let tx = TransactionBuilder::default()
            .cell_dep(CellDep::new_builder().out_point(ckb.secp_group.out_point.clone()).dep_type(DepType::DepGroup).build())
            .cell_dep(CellDep::new_builder().out_point(self.program.out_point.clone()).build())
            .inputs(inputs.iter().map(|cell| CellInput::new_builder().previous_output(cell.out_point.clone()).build()))
            .output(output)
            .output_data(Bytes::from(tip.encode()).pack())
            .output(change)
            .output_data(Bytes::new().pack())
            .witness(witness.as_bytes().pack())
            .build();
        let tx = sign_relay(tx, inputs.len() - 1, &self.fee_key)?;
        ckb.execute_with(tx.clone(), inputs, [self.program.clone()]).context("CKB checkpoint publication")?;
        let published = successor(&tx, 0);
        let mut evidence = json!({
            "profile": ckb.profile, "point": JsonPoint::from(published.out_point.clone()), "transaction": JsonTx::from(tx.data()),
        });
        add_inclusion(&mut evidence, &tx);
        assert_eq!(stem_wallet_android::request("checkpoint", evidence, &[])?["height"], height);
        Ok(PublishedCheckpoint { cell: published, fee: successor(&tx, 1), transaction: tx })
    }
}

pub(super) fn committee_vote(committee: &Committee, signer: &SigningKey, point: Point) -> Result<Vec<u8>> {
    let vote = signer.sign(&committee.vote_digest(point)).to_bytes();
    Ok(committee.assemble_quorum(point, &BTreeMap::from([(0, vote)]))?.encode())
}

pub(super) fn certify_height(
    store: &Store,
    height: u64,
    boundary: u64,
    committee: &Committee,
    signer: &SigningKey,
) -> Result<Vec<u8>> {
    let parent = store.header(height)?.context("Missing finalized Header")?;
    let child = match store.header(height + 1)? {
        Some(child) => child,
        None => store.prepare(&[], parent.context.timestamp_ms + 1, false)?.header().clone(),
    };
    let quorum = |header: &Header, view: u64| {
        committee_vote(committee, signer, Point { view, parent_view: view - 1, header: header.id(store.network()).unpack() })
    };
    let view = height - boundary;
    Ok(FinalityProof {
        parent_header: parent.encode().to_vec(),
        parent_qc: quorum(&parent, view)?,
        child_header: child.encode().to_vec(),
        child_qc: quorum(&child, view + 1)?,
    }
    .encode_to_vec())
}

pub(super) fn point(tag: u8) -> OutPoint {
    OutPoint::new([tag; 32].pack(), 0)
}

pub(super) fn script(code: [u8; 32], hash_type: ScriptHashType, args: &[u8]) -> Script {
    Script::new_builder().code_hash(code).hash_type(hash_type).args(Bytes::copy_from_slice(args)).build()
}

pub(super) fn json_script(value: &Value) -> Result<Script> {
    Ok(serde_json::from_value::<JsonScript>(value.clone())?.into())
}

pub(super) fn hex_bytes(value: &Value) -> Result<Vec<u8>> {
    Ok(hex::decode(value.as_str().context("Missing hex data")?.trim_start_matches("0x"))?)
}

pub(super) fn code_cell(tag: u8, code: Bytes) -> CellMeta {
    CellMetaBuilder::from_cell_output(CellOutput::default(), code).out_point(point(tag)).build()
}

pub(super) fn ckb_cell(tag: u8, capacity: u64, lock: Script, kind: Option<Script>, data: Bytes) -> CellMeta {
    let output = CellOutput::new_builder().capacity(capacity * CKB).lock(lock).type_(kind.pack()).build();
    CellMetaBuilder::from_cell_output(output, data).out_point(point(tag)).build()
}

pub(super) fn plain(capacity: u64, lock: &Script) -> Result<Cell> {
    Cell::new(capacity * CKB, lock.clone(), vec![], Bytes::new())
}

pub(super) fn live(store: &Store, point: &OutPoint) -> Result<String> {
    let cell = store.prove_cell(point)?.0.context("Missing Live Cell for wallet")?;
    Ok(hex(&record::encode_cell(point, &cell)))
}

pub(super) fn certificate(key: &SigningKey, digest: &[u8], observation: Bytes) -> Result<Certificate> {
    Certificate::new(observation, vec![Attestation { guardian: 0, signature: key.sign(digest).to_bytes() }])
}

pub(super) fn commit(store: &mut Store, tx: Transaction) -> Result<Byte32> {
    let id = tx.id(store.network());
    let block = store.prepare(&[tx], super::super::TIME, false)?;
    store.commit(block)?;
    Ok(id)
}

pub(super) fn sign_stem(draft: Value, phrase: &[u8]) -> Result<(Value, Transaction)> {
    let reviewed = stem_wallet_android::request("prepare", draft.clone(), &[])?;
    let signed = stem_wallet_android::request("sign", draft, phrase)?;
    assert_eq!(signed["id"], reviewed["id"]);
    let transaction = Transaction::from_slice(&hex_bytes(&signed["transaction"])?)?;
    Ok((signed, transaction))
}

pub(super) fn relayer_lock(template: &Script, key: &[u8; 32]) -> Result<Script> {
    let public = ckb_crypto::secp::Privkey::from_slice(key).pubkey()?.serialize();
    let args = ckb_hash::blake2b_256(&public);
    Ok(template.clone().as_builder().args(Bytes::copy_from_slice(&args[..20])).build())
}

pub(super) fn sign_relay(tx: TransactionView, index: usize, key: &[u8; 32]) -> Result<TransactionView> {
    let directory = tempfile::tempdir()?;
    let key_file = directory.path().join("relay.key");
    let input = directory.path().join("tx.json");
    let groups = directory.path().join("groups.json");
    OpenOptions::new().write(true).create_new(true).mode(0o600).open(&key_file)?.write_all(key)?;
    std::fs::write(&input, serde_json::to_vec(&JsonTx::from(tx.data()))?)?;
    std::fs::write(&groups, serde_json::to_vec(&json!([{"inputs": [index], "keys": [key_file]}]))?)?;
    let signed = Command::new(env!("CARGO_BIN_EXE_stem"))
        .args(["ckb-wallet", "sign", "--transaction"])
        .arg(&input)
        .arg("--groups")
        .arg(&groups)
        .output()?;
    anyhow::ensure!(signed.status.success(), "relayer signer: {}", String::from_utf8_lossy(&signed.stderr));
    let signed: Value = serde_json::from_slice(&signed.stdout)?;
    let tx: packed::Transaction = serde_json::from_value::<JsonTx>(signed["json"].clone())?.into();
    Ok(tx.into_view())
}

pub(super) fn add_inclusion(body: &mut Value, tx: &TransactionView) {
    use ckb_jsonrpc_types::{HeaderView as JsonHeader, MerkleProof, TransactionAndWitnessProof};
    use ckb_types::utilities::merkle_root;

    let cellbase = TransactionBuilder::default().build();
    let raw = merkle_root(&[cellbase.hash(), tx.hash()]);
    let witness = merkle_root(&[cellbase.witness_hash(), tx.witness_hash()]);
    let header = HeaderBuilder::default()
        .number(45u64)
        .epoch(EpochNumberWithFraction::new(45, 0, 1))
        .transactions_root(merkle_root(&[raw, witness]))
        .build();
    body["block"] = json!(hex(header.hash().as_slice()));
    body["header"] = json!(JsonHeader::from(header.clone()));
    body["inclusion"] = json!(TransactionAndWitnessProof {
        block_hash: header.hash().unpack(),
        transactions_proof: MerkleProof { indices: vec![2.into()], lemmas: vec![cellbase.hash().unpack()] },
        witnesses_proof: MerkleProof { indices: vec![2.into()], lemmas: vec![cellbase.witness_hash().unpack()] },
    });
}
