use super::*;

#[derive(Clone, Deserialize, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum Motion {
    Payment { details: String },
    Resolution { details: String },
    Policy { details: String, next: Definition },
}

impl Motion {
    fn details(&self) -> &str {
        match self {
            Self::Payment { details } | Self::Resolution { details } | Self::Policy { details, .. } => details,
        }
    }

    pub(super) fn validate(&mut self, profile: &Profile, current: &Policy) -> Result<()> {
        ensure!(current.definition.council.is_some(), "Choose a council to record a motion");
        let details = match self {
            Self::Payment { details } | Self::Resolution { details } | Self::Policy { details, .. } => details,
        };
        *details = details.trim().to_owned();
        ensure!(
            details.chars().count() <= 1000 && !details.chars().any(|c| c.is_control() && c != '\n'),
            "Use up to 1,000 characters of motion details"
        );
        ensure!(matches!(self, Self::Payment { .. }) || !self.details().is_empty(), "Describe the decision being proposed");
        if let Self::Policy { next, .. } = self {
            let updated = Policy::new(profile, next.clone())?;
            ensure!(
                updated.definition.council.is_some()
                    && updated.definition.council != current.definition.council
                    && updated.lock != current.lock
                    && updated.definition.unlock_at == current.definition.unlock_at,
                "Updated council rules must identify a new vault with the same unlock time"
            );
            ensure!(
                updated.members != current.members || updated.definition.threshold != current.definition.threshold,
                "Change the signers or approval threshold"
            );
            *next = updated.definition;
        }
        Ok(())
    }

    pub(super) fn treasury(&self) -> bool {
        !matches!(self, Self::Payment { .. })
    }

    pub(super) fn rotation(&self) -> bool {
        matches!(self, Self::Policy { .. })
    }
}

pub(super) struct Treasury {
    pub(super) outputs: Vec<(CellOutput, Bytes)>,
    pub(super) deps: Vec<CellDep>,
    pub(super) witness: Option<ckb_types::packed::Bytes>,
    pub(super) summary: Value,
    pub(super) address: String,
    pub(super) retained: u64,
}

pub(super) fn points(policy: &Policy, motion: &Motion, cells: &[CkbCell], fee: u64) -> Result<Vec<OutPoint>> {
    let mut selected: Vec<OutPoint> = if motion.rotation() {
        ensure!(
            !cells.is_empty() && cells.len() <= MAX_PROPOSAL_INPUTS,
            "Changing rules requires one to {MAX_PROPOSAL_INPUTS} live Cells in the old vault"
        );
        cells
            .iter()
            .map(|cell| {
                let output: CellOutput = cell.output.clone().into();
                ensure!(output.lock() == policy.lock, "A selected Cell belongs to another vault");
                Ok(cell.out_point.clone().into())
            })
            .collect::<Result<_>>()?
    } else {
        let minimum = ckb_min(policy.lock.clone(), 0)?;
        let available = plain_ckb_cells(cells, &policy.lock)?;
        select(available, |cell| cell.1, total([minimum, fee])?, 0)?.0.into_iter().map(|(point, _)| point).collect()
    };
    selected.sort_unstable();
    ensure!(selected.windows(2).all(|pair| pair[0] != pair[1]), "Duplicate council Cell");
    Ok(selected)
}

pub(super) fn treasury(profile: &Profile, policy: &Policy, motion: &Motion, cells: &[CkbCell], fee: u64) -> Result<Treasury> {
    let updated = match motion {
        Motion::Policy { next, .. } => Some(Policy::new(profile, next.clone())?),
        Motion::Resolution { .. } => None,
        Motion::Payment { .. } => anyhow::bail!("Choose a treasury motion"),
    };
    let destination = updated.as_ref().unwrap_or(policy);
    let catalogue = assets::catalogue(profile).collect::<Result<Vec<_>>>()?;
    let mut deps = BTreeMap::new();
    let mut outputs = Vec::new();
    let mut transfers = Vec::new();
    let mut seen_spores = HashSet::new();
    let mut plain = 0;
    let mut carried = 0;
    for cell in cells {
        let output: CellOutput = cell.output.clone().into();
        ensure!(output.lock() == policy.lock, "A selected Cell belongs to another vault");
        let data = cell.output_data.as_bytes();
        let capacity = output.capacity().unpack();
        let Some(ty) = output.type_().to_opt() else {
            ensure!(data.is_empty(), "This vault has untyped data that must be moved separately");
            plain = total([plain, capacity])?;
            continue;
        };
        ensure!(updated.is_some(), "A resolution may only spend plain CKB");
        let mut matched = catalogue.iter().filter(|asset| *asset.ty() == ty);
        let asset = matched.next().context("This vault holds an unconfigured asset that must be moved separately")?;
        ensure!(matched.next().is_none(), "The asset Type is configured more than once");
        let dep = asset.dependency();
        ensure!(dep.out_point() != policy.dep.out_point(), "Asset and council require distinct dependencies");
        let known = deps.entry(dep.out_point()).or_insert_with(|| dep.clone());
        ensure!(*known == dep, "Conflicting Cell dependency types");
        match asset {
            assets::Asset::Token(_, _) => {
                xudt::token_units(data)?;
            }
            assets::Asset::Spore(route, _) => {
                ensure!(seen_spores.insert(ty.clone()), "Duplicate Spore transfer");
                spore::Identity::read(route, &ty, data)?;
                transfers.push(spore::transfer_action(&ty, route.object_id.as_slice(), &policy.lock, &destination.lock));
            }
        }
        let next = output.as_builder().lock(destination.lock.clone()).build();
        ensure!(capacity >= assets::occupied(&next, data.len())?, "A treasury asset needs additional carried capacity");
        carried = total([carried, capacity])?;
        outputs.push((next, Bytes::copy_from_slice(data)));
    }
    let minimum = ckb_min(destination.lock.clone(), 0)?;
    let remaining = plain
        .checked_sub(fee)
        .filter(|value| *value >= minimum)
        .with_context(|| format!("Keep at least {} CKB plus the fee in plain vault Cells", display(minimum)))?;
    outputs.insert(0, (xudt::ckb_output(destination.lock.clone(), None, remaining), Bytes::new()));
    let held = assets::balances(profile, &policy.lock, cells)?;
    let retained = total([remaining, carried])?;
    let summary = json!({
        "kind": if updated.is_some() { "policy" } else { "resolution" }, "details": motion.details(),
        "successor": updated.as_ref().map(Policy::view), "plain_capacity": remaining.to_string(),
        "carried_capacity": carried.to_string(), "assets": held,
    });
    let deps = std::iter::once(policy.dep.clone()).chain(deps.into_values()).collect();
    let witness = (!transfers.is_empty()).then(|| Bytes::from(spore::cobuild_transfers(&transfers)).pack());
    Ok(Treasury { outputs, deps, witness, summary, address: destination.address.clone(), retained })
}

pub(super) fn payment_summary(motion: Option<&Motion>) -> Value {
    motion.map(|motion| json!({"kind": "payment", "details": motion.details()})).unwrap_or(Value::Null)
}

#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(in crate::payment) enum Choice {
    Against,
    Abstain,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub(in crate::payment) struct Ballot {
    pub(in crate::payment) choice: Choice,
    signature: String,
}

impl Ballot {
    fn digest(genesis: &[u8], lock: &Script, proposal: &[u8; 32], choice: Choice) -> [u8; 32] {
        let choice = [if choice == Choice::Against { 0 } else { 1 }];
        let lock = lock.calc_script_hash();
        blake2b_256([b"STEM Council Ballot v1\0".as_slice(), genesis, lock.as_slice(), proposal, &choice].concat())
    }

    pub(in crate::payment) fn signer(&self, genesis: &[u8], lock: &Script, proposal: &[u8; 32]) -> Result<[u8; 20]> {
        let (_, signer) = read_signature(Self::digest(genesis, lock, proposal, self.choice), &self.signature)?;
        Ok(signer)
    }

    pub(in crate::payment) fn sign(genesis: &[u8], lock: &Script, proposal: &[u8; 32], choice: Choice, key: &WalletKey) -> Self {
        Self { choice, signature: hex(&account::sign(key, Self::digest(genesis, lock, proposal, choice))) }
    }
}
