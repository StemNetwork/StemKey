use super::*;

const COUNCIL_ACTION: u16 = 0x434f;
const MOTION_FORMAT: &str = "stem-council-motion-1";

pub(super) fn disclosed_definition(tx: &Transaction, group: u16, profile: &Profile, policy: &[u8]) -> Option<Policy> {
    tx.messages().filter(|message| message.group_index == group).flat_map(|message| message.actions).find_map(|action| {
        if action.kind != COUNCIL_ACTION {
            return None;
        }
        let (format, definition, _, _, _, _): (String, Definition, String, u64, Option<u64>, Motion) =
            serde_json::from_slice(&action.data).ok()?;
        if format != MOTION_FORMAT || !definition.council {
            return None;
        }
        let candidate = Policy::read(profile, definition).ok()?;
        (candidate.encoded == policy).then_some(candidate)
    })
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum Motion {
    Payment { details: String },
    Resolution { details: String },
    Policy { details: String, next: Definition },
}

impl Motion {
    pub(super) fn read(&mut self, profile: &Profile, current: &Policy) -> Result<Option<Policy>> {
        ensure!(current.definition.council, "Choose a council to record a motion");
        let details = match self {
            Self::Payment { details } | Self::Resolution { details } | Self::Policy { details, .. } => details,
        };
        *details = details.trim().to_owned();
        ensure!(
            details.chars().count() <= 1000 && !details.chars().any(|character| character.is_control() && character != '\n'),
            "Use up to 1,000 characters of motion details"
        );
        ensure!(!details.is_empty() || matches!(self, Self::Payment { .. }), "Describe the decision being proposed");

        if let Self::Policy { next, .. } = self {
            let successor = Policy::read(profile, next.clone())?;
            ensure!(
                successor.definition.council
                    && successor.definition.namespace != current.definition.namespace
                    && successor.definition.unlock_at == current.definition.unlock_at,
                "Updated council rules must identify a new vault with the same unlock time"
            );
            ensure!(
                successor.keys != current.keys || successor.definition.threshold != current.definition.threshold,
                "Change the signers or approval threshold"
            );
            *next = successor.definition.clone();
            return Ok(Some(successor));
        }
        Ok(None)
    }

    pub(super) fn treasury(&self) -> bool {
        !matches!(self, Self::Payment { .. })
    }

    pub(super) fn summary(&self) -> Value {
        match self {
            Self::Payment { details } => json!({ "kind": "payment", "details": details }),
            Self::Resolution { details } => json!({ "kind": "resolution", "details": details }),
            Self::Policy { details, .. } => json!({ "kind": "policy", "details": details }),
        }
    }

    pub(super) fn action(&self, packet: &Packet) -> Result<GroupMessage> {
        let data = serde_json::to_vec(&(
            MOTION_FORMAT,
            &packet.space,
            &packet.title,
            packet.approval_deadline,
            packet.from_height,
            self,
        ))?;
        Ok(GroupMessage { group_index: 0, actions: vec![GroupAction { kind: COUNCIL_ACTION, data: data.into() }] })
    }
}
