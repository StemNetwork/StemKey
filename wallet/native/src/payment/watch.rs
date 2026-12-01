//! Address lookups take only public addresses and Cell data.

use super::*;

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Chain {
    Ckb,
    Stem,
}

impl Chain {
    fn lock(self, profile: &Profile, address: &str) -> Result<Script> {
        match self {
            Self::Ckb => account::parse_ckb(&profile.ckb.hrp, address),
            Self::Stem => Ok(account::stem_lock(&profile.stem.lock_code, account::parse_stem(&profile.stem.network, address)?)),
        }
    }
}

pub(crate) fn normalize(body: &Value) -> Result<Value> {
    let chain: Chain = serde_json::from_value(body["chain"].clone())?;
    let address = body["address"].as_str().context("Missing public address")?.trim();
    let network = body["network"].as_str().context("Missing address network")?;
    let normalized = match chain {
        Chain::Ckb => account::ckb_address(network, &account::parse_ckb(network, address)?)?,
        Chain::Stem => {
            let network = Byte32::from_slice(&unhex(network)?)?;
            account::stem_address(&network, account::parse_stem(&network, address)?)?
        }
    };
    Ok(json!(normalized))
}

pub(crate) fn descriptor(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let chain: Chain = serde_json::from_value(body["chain"].clone())?;
    let address = body["address"].as_str().context("Missing public address")?;
    let lock = chain.lock(&profile, address)?;
    Ok(match chain {
        Chain::Ckb => json!({"ckb_lock": JsonScript::from(lock)}),
        Chain::Stem => json!({
            "stem_lock_hash": hex(lock.calc_script_hash().as_slice()),
            "args": hex(lock.args().raw_data().as_ref()),
        }),
    })
}

#[derive(Deserialize)]
struct Observation {
    profile: Profile,
    chain: Chain,
    address: String,
    asset_id: Option<String>,
    #[serde(default)]
    ckb_cells: Vec<CkbCell>,
    #[serde(default)]
    stem_cells: Vec<String>,
}

pub(crate) fn balance(body: Value) -> Result<Value> {
    let observation: Observation = serde_json::from_value(body)?;
    let lock = observation.chain.lock(&observation.profile, &observation.address)?;
    let units = match (observation.chain, observation.asset_id.as_deref()) {
        (Chain::Ckb, None) => total(plain_ckb_cells(&observation.ckb_cells, &lock)?.into_iter().map(|(_, capacity)| capacity))?.into(),
        (Chain::Stem, None) => {
            total(plain_stem_cells(&observation.stem_cells, &lock)?.into_iter().map(|(_, cell)| cell.capacity()))?.into()
        }
        (Chain::Ckb, Some(id)) => {
            let token = xudt::PaymentToken::read(&observation.profile, id, true)?;
            xudt::ckb_token_balance(&observation.ckb_cells, &lock, &token.script(true))?
        }
        (Chain::Stem, Some(id)) => {
            xudt::watched_stem_balance(&observation.stem_cells, &lock, observation.profile.token(id)?)?
        }
    };
    Ok(json!(units.to_string()))
}
