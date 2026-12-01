use std::collections::BTreeSet;

use anyhow::{Context, Result, ensure};
use bytes::Bytes;
use stem_ledger::protocol::{reward_balance_key, reward_claim_key};
use stem_stake::rewards::{CURRENT_EPOCH, epoch_key};

use crate::native_store::Store;

impl Store {
    /// Return the wallet's ordered reward proofs against the current committed SystemRoot.
    pub fn wallet_reward_proofs(&self, data: &[u8]) -> Result<Bytes> {
        let names = names(data)?;
        Ok(serde_json::to_vec(&reward_rows(self, &names)?)?.into())
    }

    /// Include the current epoch and the eight preceding closed-epoch slots.
    pub fn wallet_reward_epochs(&self, before: Option<u64>) -> Result<Bytes> {
        let mut current = reward_rows(self, &[CURRENT_EPOCH.to_vec()])?;
        let record = current[0]["record"].as_str().context("Missing current reward epoch")?;
        let epoch = stem_ledger::stake_proof::decode_epoch_rewards(&hex::decode(record)?)?;
        let end = before.unwrap_or(epoch.epoch).min(epoch.epoch);
        let keys = (end.saturating_sub(8)..end).map(epoch_key).collect::<Vec<_>>();
        let rows = reward_rows(self, &keys)?;
        Ok(serde_json::to_vec(&serde_json::json!({"current": current.remove(0), "closed": rows}))?.into())
    }
}

fn reward_rows(store: &Store, names: &[Vec<u8>]) -> Result<Vec<serde_json::Value>> {
    let records = store.prove_system_records(names)?;
    records
        .into_iter()
        .map(|(record, proof)| {
            Ok(serde_json::json!({
                "record": record.map(hex::encode),
                "proof": hex::encode(proof.encode()?),
            }))
        })
        .collect()
}

// Owner, epoch count, lane flag, optional lane, epoch numbers, then (epoch, kind, id) claims.
fn names(data: &[u8]) -> Result<Vec<Vec<u8>>> {
    let (header, rest) = data.split_first_chunk::<34>().context("Missing wallet reward request header")?;
    let owner: &[u8; 32] = header[..32].try_into()?;
    let count = usize::from(header[32]);
    ensure!(count <= 8 && header[33] <= 1, "Invalid wallet reward request");
    let (lane, rest) = rest.split_at_checked(32 * usize::from(header[33])).context("Missing wallet reward lane")?;
    let (epochs, claims) = rest.split_at_checked(8 * count).context("Missing wallet reward epochs")?;
    let (claims, trailing) = claims.as_chunks::<41>();
    ensure!(trailing.is_empty() && claims.len() <= 32, "Invalid wallet reward positions");
    let mut names = vec![reward_balance_key(owner)];
    let mut unique_epochs = BTreeSet::new();
    for epoch in epochs.as_chunks::<8>().0 {
        let epoch = u64::from_le_bytes(*epoch);
        ensure!(unique_epochs.insert(epoch), "Duplicate wallet reward epoch");
        names.push(epoch_key(epoch));
    }
    let mut unique_claims = BTreeSet::new();
    for claim in claims {
        let epoch = u64::from_le_bytes(claim[..8].try_into()?);
        ensure!(unique_epochs.contains(&epoch) && claim[8] <= 1 && unique_claims.insert(claim), "Invalid wallet reward position");
        names.push(reward_claim_key(epoch, claim[8], claim[9..].try_into()?));
    }
    if !lane.is_empty() {
        names.push([b"bridge/lane/".as_slice(), lane].concat());
    }
    Ok(names)
}

#[cfg(test)]
mod tests {
    use super::*;
    use ckb_types::{
        core::ScriptHashType,
        packed::{OutPoint, Script},
        prelude::*,
    };
    use stem_ledger::{
        CapacityPolicy,
        light::verify_system_record,
        patricia::Proof,
        protocol::{Lane, Limits as Budget},
    };
    use stem_stake::Member;

    use crate::native_store::{BridgeGenesis, LaneGenesis, Limits, RecipientLock, Retention, Spec, lane_id};

    #[test]
    fn wallet_reward_proof_request_is_bounded_and_preserves_key_order() -> Result<()> {
        let owner = [5; 32];
        let lane = [6; 32];
        let position = [7; 32];
        let request = [&owner[..], &[1, 1], &lane, &14u64.to_le_bytes(), &14u64.to_le_bytes(), &[1], &position].concat();
        assert_eq!(
            names(&request)?,
            [
                reward_balance_key(&owner),
                epoch_key(14),
                reward_claim_key(14, 1, &position),
                [b"bridge/lane/".as_slice(), &lane].concat(),
            ]
        );
        let mut malformed = request.clone();
        malformed[74] = 13;
        assert!(names(&malformed).is_err());
        malformed = request.clone();
        malformed.push(0);
        assert!(names(&malformed).is_err());
        let duplicate = [&request, &request[74..]].concat();
        assert!(names(&duplicate).is_err());
        Ok(())
    }

    #[test]
    fn wallet_reward_batch_proves_presence_and_absence_at_the_same_store_tip() -> Result<()> {
        let genesis = [8; 32].pack();
        let network = [9; 32].pack();
        let vault = Script::new_builder()
            .code_hash([10; 32])
            .hash_type(ScriptHashType::Data2)
            .args(Bytes::from([&[11; 32][..], &[12; 32], &[13; 32], genesis.as_slice(), network.as_slice()].concat()))
            .build();
        let point = OutPoint::new([14; 32].pack(), 0);
        let lane = lane_id(&genesis, &vault.calc_script_hash(), None);
        let budget = Budget { operations: 4, bytes: 64 * 1024, signatures: 4 };
        let spec = Spec {
            vm_crypto_v1: false,
            chain_id: "wallet-reward-query".into(),
            development_validators: vec![],
            stake: None,
            lineage_type: None,
            keeper: None,
            network,
            genesis_time_ms: 1000,
            development_cells: vec![],
            capacity: CapacityPolicy { bond_per_byte: 1_000_000, state_overhead: 80 },
            fees: Default::default(),
            limits: Limits {
                transaction_count: 8,
                transaction_bytes: 1024 * 1024,
                transaction_cycles: 100_000_000,
                block_cycles: 300_000_000,
                cell_reads: 64,
                cell_read_bytes: 8 * 1024 * 1024,
                cell_write_bytes: 32 * 1024,
                header_dep_age: 2,
            },
            bridge: Some(BridgeGenesis {
                l1_genesis: genesis,
                confirmations: 1,
                anchor: stem_ledger::protocol::L1Anchor { height: 1, hash: [15; 32].pack() },
                guardian_generation: [16; 32].pack(),
                guardians: vec![Member {
                    key: ed25519_dalek::SigningKey::from_bytes(&[17; 32]).verifying_key().to_bytes(),
                    power: 1,
                }],
                wrapped_code_hash: [18; 32].pack(),
                burn_code_hash: [19; 32].pack(),
                lanes: vec![LaneGenesis { vault_type: vault, vault: point.clone(), l1_type: None }],
                recipient_locks: vec![RecipientLock { code_hash: [20; 32].pack(), hash_type: ScriptHashType::Type, args_len: 20 }],
                reserved_recipient_locks: vec![],
                mint_limits: budget,
                settlement_limits: budget,
                anchor_limits: budget,
                deposits_per_block: 4,
                intercell_mailbox_code: None,
                checkpoint_fee_fund_code: None,
                fee_funds: None,
            }),
        };
        let directory = tempfile::tempdir()?;
        let mut store = Store::open(directory.path(), &spec, Retention::Archive)?;
        store.commit(store.prepare(&[], 1001, false)?)?;
        let input = [&[21; 32][..], &[1, 1], lane.as_slice(), &1u64.to_le_bytes(), &1u64.to_le_bytes(), &[0], &[22; 32]].concat();
        let (height, reply) = super::super::query(&store, "/stem/wallet-rewards", &input, 0, true)?;
        assert_eq!(height, 1);
        let rows: Vec<serde_json::Value> = serde_json::from_slice(&reply)?;
        assert_eq!(rows.len(), 4);
        for (name, row) in names(&input)?.iter().zip(&rows) {
            let record = row["record"].as_str().map(hex::decode).transpose()?;
            let proof = Proof::decode(&hex::decode(row["proof"].as_str().unwrap())?)?;
            assert!(verify_system_record(store.network(), store.tip(), name, record.as_deref(), &proof));
        }
        assert!(rows[..3].iter().all(|row| row["record"].is_null()));
        let (proved, _) = Lane::decode(&hex::decode(rows[3]["record"].as_str().unwrap())?)?;
        assert_eq!(proved.vault, point);
        Ok(())
    }
}
