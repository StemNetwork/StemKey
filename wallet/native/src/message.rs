//! Versioned, literal account proofs use a digest domain separate from transactions.

use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::{Context, Result, ensure};
use ckb_hash::{blake2b_256, new_blake2b};
use ckb_types::prelude::Entity;
use rand::{RngCore, rngs::OsRng};
use secp256k1::{
    Message, Secp256k1,
    ecdsa::{RecoverableSignature, RecoveryId},
};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};

use crate::{
    account,
    payment::{Profile, hex, unhex},
};

const REQUEST: &str = "stem-wallet-message-request-v1";
const PROOF: &str = "stem-wallet-message-proof-v1";
const PROOF_LIFETIME: u64 = 300;
const LAST_SUPPORTED_SECOND: u64 = 253_402_300_799; // 9999-12-31T23:59:59Z
const DOCUMENT_BYTES: usize = 32_768;
const MESSAGE_BYTES: usize = 4096;

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
enum Chain {
    Ckb,
    Stem,
}

impl Chain {
    fn tag(self) -> u8 {
        match self {
            Self::Ckb => 1,
            Self::Stem => 2,
        }
    }

    fn genesis(self, profile: &Profile) -> &[u8] {
        match self {
            Self::Ckb => profile.ckb.genesis.as_bytes(),
            Self::Stem => profile.stem.genesis.as_slice(),
        }
    }

    fn address(self, profile: &Profile, owner: [u8; 20]) -> Result<String> {
        match self {
            Self::Ckb => account::ckb_address(&profile.ckb.hrp, &account::ckb_lock(owner)),
            Self::Stem => account::stem_address(&profile.stem.network, owner),
        }
    }
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Claims {
    format: String,
    chain: Chain,
    genesis: String,
    address: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    origin: Option<String>,
    nonce: String,
    issued_at: u64,
    expires_at: u64,
    message: String,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Proof {
    format: String,
    claims: Claims,
    signature: String,
}

fn read_document<T: DeserializeOwned>(body: &Value, field: &str) -> Result<T> {
    let text = body[field].as_str().context("Missing message document")?;
    ensure!(text.len() <= DOCUMENT_BYTES, "Message document exceeds 32 KiB");
    serde_json::from_str(text).context("Invalid message document")
}

fn clock() -> Result<u64> {
    Ok(SystemTime::now().duration_since(UNIX_EPOCH).context("Set the correct date and time on this device")?.as_secs())
}

impl Claims {
    fn validate(&self, profile: &Profile) -> Result<()> {
        ensure!(self.format == REQUEST, "Unknown message request format");
        ensure!(self.genesis == hex(self.chain.genesis(profile)), "Message belongs to a different network genesis");
        ensure!(
            !self.address.is_empty() && self.address.len() <= 100 && self.address.bytes().all(|byte| byte.is_ascii_alphanumeric()),
            "Invalid message address"
        );
        if let Some(origin) = &self.origin {
            let authority = origin.strip_prefix("https://").context("Message requester must use an HTTPS origin")?;
            ensure!(
                !authority.is_empty()
                    && authority.len() <= 259
                    && authority.bytes().all(|byte| byte.is_ascii_alphanumeric() || b".:-[]".contains(&byte)),
                "Invalid message requester origin"
            );
        }
        ensure!(
            (16..=128).contains(&self.nonce.len())
                && self.nonce.bytes().all(|byte| byte.is_ascii_alphanumeric() || b"_-".contains(&byte)),
            "Invalid message challenge"
        );
        ensure!(
            self.issued_at > 0
                && self.expires_at <= LAST_SUPPORTED_SECOND
                && self.expires_at > self.issued_at
                && self.expires_at - self.issued_at <= PROOF_LIFETIME,
            "Message validity must be between 1 and 300 seconds"
        );
        ensure!(!self.message.trim().is_empty() && self.message.len() <= MESSAGE_BYTES, "Enter a message of up to 4,096 UTF-8 bytes");
        ensure!(
            !self.message.chars().any(|character| {
                (character.is_control() && !matches!(character, '\n' | '\r' | '\t'))
                    || matches!(character, '\u{061c}' | '\u{200e}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
            }),
            "Message includes unsupported control characters"
        );
        Ok(())
    }

    fn require_address(&self, profile: &Profile, owner: [u8; 20]) -> Result<()> {
        ensure!(self.address == self.chain.address(profile, owner)?, "The message address does not match the signer");
        Ok(())
    }

    fn time_status(&self, now: u64) -> &'static str {
        if now < self.issued_at {
            "future"
        } else if now >= self.expires_at {
            "expired"
        } else {
            "current"
        }
    }

    fn require_current(&self, now: u64) -> Result<()> {
        ensure!(now >= self.issued_at, "This message request is not active yet");
        ensure!(now < self.expires_at, "This message request has expired");
        Ok(())
    }

    fn digest(&self, profile: &Profile) -> [u8; 32] {
        let mut hash = new_blake2b();
        hash.update(b"STEM Wallet\0Literal Message Proof\0v1\0");
        hash.update(&[self.chain.tag()]);
        hash.update(self.chain.genesis(profile));
        hash.update(&self.issued_at.to_le_bytes());
        hash.update(&self.expires_at.to_le_bytes());
        for value in [&self.address, self.origin.as_deref().unwrap_or_default(), &self.nonce, &self.message] {
            hash.update(&(value.len() as u32).to_le_bytes());
            hash.update(value.as_bytes());
        }
        let mut digest = [0; 32];
        hash.finalize(&mut digest);
        digest
    }
}

pub(crate) fn review(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let owner = unhex(body["sender_args"].as_str().context("Missing signing account")?)?
        .try_into()
        .map_err(|_| anyhow::anyhow!("Invalid signing account"))?;
    let now = clock()?;
    let claims: Claims = if body.get("request").is_some() {
        read_document(body, "request")?
    } else {
        let chain: Chain = serde_json::from_value(body["chain"].clone()).context("Unknown message network")?;
        let mut nonce = [0; 16];
        OsRng.try_fill_bytes(&mut nonce).context("Secure randomness is unavailable")?;
        Claims {
            format: REQUEST.into(),
            chain,
            genesis: hex(chain.genesis(&profile)),
            address: chain.address(&profile, owner)?,
            origin: None,
            nonce: hex::encode(nonce),
            issued_at: now,
            expires_at: now + PROOF_LIFETIME,
            message: body["message"].as_str().context("Missing message")?.to_owned(),
        }
    };
    claims.validate(&profile)?;
    claims.require_address(&profile, owner)?;
    claims.require_current(now)?;
    Ok(serde_json::to_value(claims)?)
}

pub(crate) fn sign(body: &Value, key: &account::WalletKey) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let claims: Claims = read_document(body, "request")?;
    claims.validate(&profile)?;
    claims.require_address(&profile, account::arguments(key))?;
    claims.require_current(clock()?)?;
    let signature = hex(&account::sign(key, claims.digest(&profile)));
    Ok(serde_json::to_value(Proof { format: PROOF.into(), claims, signature })?)
}

pub(crate) fn verify(body: &Value) -> Result<Value> {
    let profile = Profile::read(&body["profile"])?;
    let proof: Proof = read_document(body, "proof")?;
    ensure!(proof.format == PROOF, "Unknown message proof format");
    let claims = proof.claims;
    claims.validate(&profile)?;
    ensure!(proof.signature.len() == 132 && proof.signature.starts_with("0x"), "Invalid message signature");
    let seal = unhex(&proof.signature)?;
    let signature = RecoverableSignature::from_compact(&seal[..64], RecoveryId::try_from(i32::from(seal[64]))?)?;
    let standard = signature.to_standard();
    let mut normalized = standard;
    normalized.normalize_s();
    ensure!(standard == normalized, "Invalid message signature");
    let public = Secp256k1::verification_only().recover_ecdsa(&Message::from_digest(claims.digest(&profile)), &signature)?;
    claims.require_address(&profile, blake2b_256(public.serialize())[..20].try_into()?).context("Invalid message signature")?;
    Ok(json!({"claims": claims, "status": claims.time_status(clock()?)}))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        request,
        tests::{PHRASE, profile},
    };

    #[test]
    fn message_proof_binds_literal_text_account_chain_and_challenge() -> Result<()> {
        let config = profile();
        let owner = request("account", json!({"profile": config, "account_index": 1}), PHRASE)?;
        let message = "  Review the exhibition\n藏品  ";
        for chain in ["ckb", "stem"] {
            let mut review = request(
                "message_review",
                json!({"profile": config, "chain": chain,
                "sender_args": owner["args"], "message": message}),
                &[],
            )?;
            assert_eq!(review["address"], owner[chain]);
            assert_eq!(review["message"], message);
            review["origin"] = json!("https://studio.example");
            let mut input = json!({"profile": config, "request": review.to_string(), "account_index": 1});
            let proof = request("message_sign", input.clone(), PHRASE)?;
            assert!(request("message_sign", input.clone(), &[]).is_err());
            input["account_index"] = json!(0);
            assert!(request("message_sign", input, PHRASE).is_err());
            let verify =
                |candidate: &Value| request("message_verify", json!({"profile": config, "proof": candidate.to_string()}), &[]);
            assert_eq!(verify(&proof)?, json!({"claims": review, "status": "current"}));
            for (field, replacement) in [
                ("message", json!(message.trim())),
                ("chain", json!(if chain == "ckb" { "stem" } else { "ckb" })),
                ("origin", json!("https://other.example")),
                ("nonce", json!("another_unique_nonce")),
                ("address", request("account", config.clone(), PHRASE)?[chain].clone()),
                ("genesis", json!(hex(&[0; 32]))),
                ("issued_at", json!(review["issued_at"].as_u64().unwrap() + 1)),
                ("expires_at", json!(review["expires_at"].as_u64().unwrap() - 1)),
            ] {
                let mut changed = proof.clone();
                changed["claims"][field] = replacement;
                assert!(verify(&changed).is_err(), "{field}");
            }
        }
        Ok(())
    }

    #[test]
    fn expired_requests_cannot_be_signed_and_expired_proofs_still_identify_the_signer() -> Result<()> {
        let raw_profile = profile();
        let config = Profile::read(&raw_profile)?;
        let key = account::key(PHRASE, 0)?;
        let claims = Claims {
            format: REQUEST.into(),
            chain: Chain::Stem,
            genesis: hex(Chain::Stem.genesis(&config)),
            address: Chain::Stem.address(&config, account::arguments(&key))?,
            origin: None,
            nonce: "another_unique_nonce".into(),
            issued_at: 100,
            expires_at: 200,
            message: "Challenge".into(),
        };
        let mut input = json!({"profile": raw_profile, "request": serde_json::to_string(&claims)?,
            "sender_args": hex(&account::arguments(&key))});
        assert!(request("message_review", input.clone(), &[]).is_err());
        assert!(request("message_sign", input.clone(), PHRASE).is_err());
        let mut proof = Proof { format: PROOF.into(), signature: hex(&account::sign(&key, claims.digest(&config))), claims };
        input["proof"] = json!(serde_json::to_string(&proof)?);
        assert_eq!(request("message_verify", input.clone(), &[])?["status"], "expired");
        proof.signature.replace_range(130.., "ff");
        input["proof"] = json!(serde_json::to_string(&proof)?);
        assert!(request("message_verify", input, &[]).is_err());
        Ok(())
    }
}
