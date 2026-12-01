use anyhow::{Context, Result, ensure};
use bech32::{Bech32, Bech32m, Hrp, primitives::decode::CheckedHrpstring};
use bip39::Mnemonic;
use ckb_hash::blake2b_256;
use ckb_types::{
    core::ScriptHashType,
    packed::{Byte32, Script},
    prelude::*,
};
use hmac::{Hmac, Mac};
use rand::{RngCore, rngs::OsRng};
use secp256k1::{Message, PublicKey, Scalar, Secp256k1, SecretKey};
use sha2::Sha512;
use zeroize::{Zeroize, Zeroizing};

const SIGHASH: [u8; 32] = [
    0x9b, 0xd7, 0xe0, 0x6f, 0x3e, 0xcf, 0x4b, 0xe0, 0xf2, 0xfc, 0xd2, 0x18, 0x8b, 0x23, 0xf1, 0xb9, 0xfc, 0xc8, 0x8e, 0x5d, 0x4b,
    0x65, 0xa8, 0x63, 0x7b, 0x17, 0x72, 0x3b, 0xbd, 0xa3, 0xcc, 0xe8,
];

pub(crate) fn generate() -> Result<String> {
    let mut entropy = Zeroizing::new([0u8; 16]);
    OsRng.try_fill_bytes(entropy.as_mut()).context("Secure randomness is unavailable")?;
    Ok(Mnemonic::from_entropy(entropy.as_ref())?.to_string())
}

pub(crate) fn mnemonic(phrase: &str) -> Result<Mnemonic> {
    Mnemonic::parse(phrase.trim()).map_err(|_| anyhow::anyhow!("Invalid BIP39 recovery phrase"))
}

pub(crate) struct WalletKey(SecretKey);

impl Drop for WalletKey {
    fn drop(&mut self) {
        self.0.non_secure_erase();
    }
}

pub(crate) fn key(phrase: &[u8], account: u32) -> Result<WalletKey> {
    const HARDENED: u32 = 1 << 31;
    ensure!(account < HARDENED, "Invalid CKB account index");
    // BIP44 CKB account, external address 0. STEM reuses its Blake160 owner.
    let path = [44 | HARDENED, 309 | HARDENED, account | HARDENED, 0, 0];
    let seed = Zeroizing::new(mnemonic(std::str::from_utf8(phrase)?)?.to_seed(""));
    let mut hmac = Hmac::<Sha512>::new_from_slice(b"Bitcoin seed")?;
    hmac.update(seed.as_ref());
    let mut digest = hmac.finalize().into_bytes();
    let mut key = WalletKey(SecretKey::from_byte_array(digest[..32].try_into()?)?);
    let secp = Secp256k1::new();
    for index in path {
        let mut hmac = Hmac::<Sha512>::new_from_slice(&digest[32..])?;
        if index >= HARDENED {
            hmac.update(&[0]);
            hmac.update(Zeroizing::new(key.0.secret_bytes()).as_ref());
        } else {
            hmac.update(&PublicKey::from_secret_key(&secp, &key.0).serialize());
        }
        hmac.update(&index.to_be_bytes());
        digest.as_mut_slice().zeroize();
        digest = hmac.finalize().into_bytes();
        let scalar = Scalar::from_be_bytes(digest[..32].try_into()?).context("Invalid BIP32 derivation")?;
        ensure!(scalar != Scalar::ZERO, "Invalid BIP32 derivation");
        key = WalletKey(key.0.add_tweak(&scalar)?);
    }
    digest.as_mut_slice().zeroize();
    Ok(key)
}

pub(crate) fn public_key(key: &WalletKey) -> [u8; 33] {
    PublicKey::from_secret_key(&Secp256k1::new(), &key.0).serialize()
}

pub(crate) fn arguments(key: &WalletKey) -> [u8; 20] {
    blake2b_256(public_key(key))[..20].try_into().expect("Blake160")
}

pub(crate) fn sign(key: &WalletKey, digest: [u8; 32]) -> [u8; 65] {
    let signature = Secp256k1::new().sign_ecdsa_recoverable(&Message::from_digest(digest), &key.0);
    let (id, compact) = signature.serialize_compact();
    let mut seal = [0; 65];
    seal[..64].copy_from_slice(&compact);
    seal[64] = i32::from(id) as u8;
    seal
}

pub(crate) fn script(code: &Byte32, kind: ScriptHashType, args: &[u8]) -> Script {
    Script::new_builder().code_hash(code.clone()).hash_type(kind).args(args.pack()).build()
}

pub(crate) fn ckb_lock(args: [u8; 20]) -> Script {
    script(&SIGHASH.pack(), ScriptHashType::Type, &args)
}

pub(crate) fn stem_lock(code: &Byte32, args: [u8; 20]) -> Script {
    script(code, ScriptHashType::Data, &args)
}

pub(crate) fn ckb_address(hrp: &str, lock: &Script) -> Result<String> {
    let mut payload = vec![0];
    payload.extend_from_slice(lock.code_hash().as_slice());
    payload.push(lock.hash_type().as_slice()[0]);
    payload.extend_from_slice(&lock.args().raw_data());
    Ok(bech32::encode::<Bech32m>(Hrp::parse(hrp)?, &payload)?)
}

pub(crate) fn parse_ckb(hrp: &str, address: &str) -> Result<Script> {
    ensure!(address.len() <= 1024, "CKB address exceeds the wallet limit");
    if let Ok(decoded) = CheckedHrpstring::new::<Bech32m>(address) {
        ensure!(decoded.hrp() == Hrp::parse(hrp)?, "CKB address belongs to a different network");
        let data: Vec<u8> = decoded.byte_iter().collect();
        ensure!(data.len() >= 34 && data[0] == 0, "Invalid CKB address payload");
        let kind = ScriptHashType::try_from(data[33])?;
        return Ok(script(&Byte32::from_slice(&data[1..33])?, kind, &data[34..]));
    }
    let decoded = CheckedHrpstring::new::<Bech32>(address).context("Invalid CKB address checksum")?;
    ensure!(decoded.hrp() == Hrp::parse(hrp)?, "CKB address belongs to a different network");
    let data: Vec<u8> = decoded.byte_iter().collect();
    match data.as_slice() {
        [1, 0, args @ ..] if args.len() == 20 => Ok(ckb_lock(args.try_into()?)),
        [kind @ (2 | 4), rest @ ..] if rest.len() >= 32 => {
            let kind = if *kind == 2 { ScriptHashType::Data } else { ScriptHashType::Type };
            Ok(script(&Byte32::from_slice(&rest[..32])?, kind, &rest[32..]))
        }
        _ => anyhow::bail!("Unsupported legacy CKB address"),
    }
}

pub(crate) fn stem_address(network: &Byte32, args: [u8; 20]) -> Result<String> {
    let mut payload = network.as_slice().to_vec();
    payload.extend_from_slice(&args);
    Ok(bech32::encode::<Bech32m>(Hrp::parse("stem")?, &payload)?)
}

pub(crate) fn parse_stem(network: &Byte32, address: &str) -> Result<[u8; 20]> {
    ensure!(address.len() <= 100, "Invalid STEM address length");
    let decoded = CheckedHrpstring::new::<Bech32m>(address).context("Invalid STEM address checksum")?;
    let data: Vec<u8> = decoded.byte_iter().collect();
    ensure!(decoded.hrp() == Hrp::parse("stem")? && data.len() == 52, "Invalid STEM address payload");
    ensure!(&data[..32] == network.as_slice(), "STEM address belongs to a different network");
    Ok(data[32..].try_into()?)
}
