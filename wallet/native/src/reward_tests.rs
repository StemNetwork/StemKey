use ckb_jsonrpc_types::{OutPoint as JsonPoint, Script as JsonScript};
use ckb_types::core::ScriptHashType;
use ed25519_dalek::{Signer, SigningKey};
use prost::Message;
use stem_ledger::{
    block::Header,
    patricia::{Namespace, Patricia},
    protocol::Operation,
};
use stem_stake::{
    Member, StakeData,
    delegation::DelegationTree,
    finality::NATIVE_HEADER_BYTES,
    jolteon::{Committee, FinalityProof, Point},
    l1::StakeCell,
    rewards::EpochRewards,
};

use super::*;
use crate::{
    request,
    tests::{PHRASE, point, xudt_fixture},
};

const CKB: u64 = 100_000_000;
const NETWORK: Hash32 = [2; 32];
const GENESIS: Hash32 = [4; 32];

#[test]
fn wallet_reward_plan_binds_balance_epochs_lane_and_claims_to_one_certificate() -> Result<()> {
    let key = SigningKey::from_bytes(&[67; 32]);
    let validator = key.verifying_key().to_bytes();
    let roster = CommitteeChange { epoch: 0, activation_height: 1, members: vec![Member { key: validator, power: 100 }] };
    let (mut profile, _, _) = xudt_fixture()?;
    profile["stem"]["committee"] = json!(hex(&roster.encode()));
    let checkpoint_args: Vec<_> = [[12; 32], NETWORK, [1; 32], GENESIS, stem_stake::jolteon::roster_id(&roster.encode())].concat();
    let checkpoint = account::script(&[11; 32].pack(), ScriptHashType::Data2, &checkpoint_args);
    profile["bridge"]["checkpoint_type"] = json!(JsonScript::from(checkpoint));
    let registry_args = [
        &[43; 32][..],
        &NETWORK,
        &[1; 32],
        &(100 * CKB).to_le_bytes(),
        &10u64.to_le_bytes(),
        &4u64.to_le_bytes(),
        &[11; 32],
        &[12; 32],
        b"wallet-rewards",
    ]
    .concat();
    let kind = account::script(&[44; 32].pack(), ScriptHashType::Data2, &registry_args);
    let registry_id: Hash32 = kind.calc_script_hash().unpack();
    profile["staking"] =
        json!({"registry_type": JsonScript::from(kind), "registry_dep": JsonPoint::from(point(45)), "rewards": true});
    let account = request("account", profile.clone(), PHRASE)?;
    let recipient = account::ckb_lock(account::arguments(&account::key(PHRASE, 0)?));
    let owner: Hash32 = recipient.calc_script_hash().unpack();
    let self_stake = StakeCell { owner, first_active_height: 1, first_inactive_height: 0, penalty: [0; 32] };
    let id = DelegationId { registry: registry_id, validator, owner, nonce: [46; 32] };
    let mut tree = DelegationTree::new(NETWORK, registry_id, validator);
    tree.insert(id, 100 * CKB)?;
    let registry = Registry::new(
        NETWORK,
        1,
        [47; 32],
        [0; 32],
        vec![StakeData {
            validator_pubkey: validator,
            bonded_amount: 100 * CKB,
            delegated_amount: 100 * CKB,
            delegation_root: tree.root(),
            commission_bps: 1000,
            unbonding_amount: 0,
            activation_epoch: 0,
            exit_epoch: None,
            fault_height: 0,
            fault_start_height: 0,
            first_active_height: 1,
            first_inactive_height: 0,
            stake_cell_hash: self_stake.commitment(),
        }],
    )?;
    let epoch = EpochRewards::start(&roster, registry_id, registry.commitment(), 0).close(10, 150 * CKB, 80 * CKB)?;
    let evidence = json!({
        "epoch":0, "registry":hex(&registry.encode()), "committee":hex(&roster.encode()),
        "validators":[{"validator":hex(&validator), "metadata":hex(&self_stake.encode())}],
        "delegations":[{"identity":hex(&id.encode()), "active":(100 * CKB).to_string()}],
    });
    let historical: HistoricalEpoch = serde_json::from_value(evidence.clone())?;
    let recovered = historical.owned_positions(&NETWORK, registry_id, &owner, &epoch.encode())?;
    assert_eq!(recovered.iter().map(RewardPosition::id).collect::<Vec<_>>(), vec![(0, validator), (1, id.commitment())]);
    assert!(historical.owned_positions(&NETWORK, registry_id, &[99; 32], &epoch.encode())?.is_empty());
    let mut forged = evidence;
    forged["delegations"][0]["active"] = json!((101 * CKB).to_string());
    let forged: HistoricalEpoch = serde_json::from_value(forged)?;
    assert!(forged.owned_positions(&NETWORK, registry_id, &owner, &epoch.encode()).is_err());
    let body = json!({
        "profile": profile, "sender_args": account["args"], "redeem": false,
        "epochs": [{
            "epoch": 0, "registry": hex(&registry.encode()), "committee": hex(&roster.encode()),
            "subjects": [
                {"kind": "delegation", "identity": hex(&id.encode()), "principal": 100 * CKB, "proof": hex(&tree.prove(&id.commitment()))},
                {"kind": "validator", "validator": hex(&validator), "metadata": hex(&self_stake.encode())},
            ],
        }],
    });
    let (profile, recipient) = super::recipient(&body)?;
    let lane_id = profile.lane_id(None)?;
    let lane = Lane { vault: point(48), next_nonce: 0, capacity: 500 * CKB, reserved_capacity: 0, units: 0, reserved_units: 0 };
    let lane_key = [b"bridge/lane/".as_slice(), &lane_id].concat();
    let epoch_key = epoch_key(0);
    let balance_key = reward_balance_key(&owner);
    let mut state = BTreeMap::from([(epoch_key, epoch.encode().to_vec()), (lane_key, lane.encode(0).to_vec())]);
    let epochs = || positions(&body["epochs"]);
    let names = RewardKeys::new(&owner, &epochs()?, None).names;
    let (certified, rows) = certified_state(&key, &roster, 10, &state, &names)?;
    let before = RewardKeys::new(&owner, &epochs()?, None).verify(&certified, &rows)?;
    let credit = build_plan(&body, &profile, recipient.clone(), epochs()?, None, Some(&before))?;
    assert_eq!(credit["amount"], (80 * CKB).to_string());
    let credit = Transaction::from_slice(&unhex(credit["transaction"].as_str().unwrap())?)?;
    let Some(Operation::RewardClaim(claimed)) = credit.operation() else { panic!("Expected reward accrual") };
    assert_eq!(claimed.payout, 0);
    assert_eq!(claimed.recipient, recipient);
    assert_eq!(claimed.epochs[0].positions.len(), 2);

    let mut tampered = rows.clone();
    tampered.as_array_mut().unwrap().swap(0, 1);
    assert!(RewardKeys::new(&owner, &epochs()?, None).verify(&certified, &tampered).is_err());
    state.insert(balance_key, (80 * CKB).to_le_bytes().to_vec());
    for position in &claimed.epochs[0].positions {
        let (kind, id) = position.id();
        state.insert(reward_claim_key(0, kind, &id), vec![49; 40]);
    }
    let (later, later_rows) = certified_state(&key, &roster, 11, &state, &names)?;
    assert!(RewardKeys::new(&owner, &epochs()?, None).verify(&later, &rows).is_err());
    let after = RewardKeys::new(&owner, &epochs()?, None).verify(&later, &later_rows)?;
    let replay = build_plan(&body, &profile, recipient.clone(), epochs()?, None, Some(&after))
        .expect_err("Accrued positions cannot be claimed again");
    assert!(replay.to_string().contains("already claimed"));

    let keys = RewardKeys::new(&owner, &[], Some(lane_id));
    let (_, payout_rows) = certified_state(&key, &roster, 11, &state, &keys.names)?;
    let payout_snapshot = keys.verify(&later, &payout_rows)?;
    let payout = build_plan(&body, &profile, recipient.clone(), vec![], Some(lane_id), Some(&payout_snapshot))?;
    assert_eq!(payout["recipient"], account["ckb"]);
    let payout = Transaction::from_slice(&unhex(payout["transaction"].as_str().unwrap())?)?;
    let Some(Operation::RewardClaim(paid)) = payout.operation() else { panic!("Expected reward payout") };
    assert_eq!(paid.payout, 80 * CKB);
    assert_eq!(paid.recipient, recipient);
    Ok(())
}

fn certified_state(
    key: &SigningKey,
    roster: &CommitteeChange,
    height: u64,
    state: &BTreeMap<Vec<u8>, Vec<u8>>,
    requested: &[Vec<u8>],
) -> Result<(VerifiedHeader, Value)> {
    let tree = Patricia::new(NETWORK.pack(), Namespace::System);
    let mut edit = tree.edit(tree.empty_root(), |_| Ok(None::<Vec<u8>>));
    for (name, bytes) in state {
        edit.set(tree.record_key(name), Some(tree.value_hash(bytes)))?;
    }
    let rows = requested
        .iter()
        .map(|name| -> Result<Value> {
            let (_, proof) = edit.prove(&tree.record_key(name))?;
            Ok(json!({"record": state.get(name).map(|bytes| hex(bytes)), "proof": hex(&proof.encode()?)}))
        })
        .collect::<Result<Vec<_>>>()?;
    let mut parent = [0; NATIVE_HEADER_BYTES];
    parent[..8].copy_from_slice(&height.to_le_bytes());
    parent[8..16].copy_from_slice(&height.to_le_bytes());
    parent[112..144].copy_from_slice(&edit.root());
    let parent_id: Hash32 = Header::decode(&parent)?.id(&NETWORK.pack()).unpack();
    let mut child = parent;
    child[..8].copy_from_slice(&(height + 1).to_le_bytes());
    child[8..16].copy_from_slice(&(height + 1).to_le_bytes());
    child[16..48].copy_from_slice(&parent_id);
    let committee = Committee::new(NETWORK, GENESIS, 0, &roster.members)?;
    let qc = |header, view| -> Result<Vec<u8>> {
        let point = Point { view, parent_view: view - 1, header };
        let vote = key.sign(&committee.vote_digest(point)).to_bytes();
        Ok(committee.assemble_quorum(point, &BTreeMap::from([(0, vote)]))?.encode())
    };
    let proof = FinalityProof {
        parent_header: parent.to_vec(),
        parent_qc: qc(parent_id, height)?,
        child_header: child.to_vec(),
        child_qc: qc(Header::decode(&child)?.id(&NETWORK.pack()).unpack(), height + 1)?,
    }
    .encode_to_vec();
    let verified = light::FinalityVerifier::new(NETWORK.pack(), GENESIS.pack(), &roster.members)?.verify(&proof, false)?;
    Ok((verified, json!(rows)))
}
