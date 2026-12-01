import { HDKey } from "@scure/bip32";
import { generateMnemonic, mnemonicToEntropy, entropyToMnemonic, mnemonicToSeedSync } from "@scure/bip39";
import { wordlist } from "@scure/bip39/wordlists/english.js";
import { bech32, bech32m } from "@scure/base";
import { secp256k1 } from "@noble/curves/secp256k1.js";
import { blake2b } from "@noble/hashes/blake2.js";
import { bytesToHex, concatBytes, hexToBytes } from "@noble/hashes/utils.js";
import { ckbOutPoint, ckbPaymentTemplate, ckbRpcUrl, ckbSigned, walletRpcUrl } from "./browser-ckb.mjs";

export { ckbOutPoint, ckbHashPattern, ckbPermission, chooseCkbCells, ckbPaymentTemplate, ckbRawHash, ckbRpcUrl,
    formatCkb, matureCkbCellbase, outPointKey, plainCkbCell, readCkbAmount, readCkbNumber, rpcNumber, walletRpcUrl } from "./browser-ckb.mjs";

const utf8 = new TextEncoder();
const requestFormat = "stem-wallet-message-request-v1";
const proofFormat = "stem-wallet-message-proof-v1";
const vaultFormat = "stem-wallet-browser-vault-v1";
const domain = utf8.encode(vaultFormat);
const sighash = hexToBytes("9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8");
const hash = /^0x[0-9a-f]{64}$/;
const zeroHash = "0x" + "0".repeat(64);
const settings = { dkLen: 32, personalization: utf8.encode("ckb-default-hash") };
export const documentLimit = 32_768;
export const nowSeconds = () => Math.floor(Date.now() / 1000);

function requireFields(value, required, optional = []) {
    if (!value || typeof value !== "object" || Array.isArray(value) || required.some(key => !Object.hasOwn(value, key)) ||
        Object.keys(value).some(key => !required.includes(key) && !optional.includes(key))) throw new Error("Invalid wallet document fields.");
}

function decodeHex(value, bytes) {
    if (typeof value !== "string" || !/^0x[0-9a-f]+$/.test(value) || value.length !== 2 + bytes * 2) {
        throw new Error("Invalid wallet data encoding.");
    }
    return hexToBytes(value.slice(2));
}

const prefixed = value => "0x" + bytesToHex(value);
export const walletHex = prefixed;
export const walletBytes = value => hexToBytes(value.startsWith("0x") ? value.slice(2) : value);
export const ckbDigest = value => prefixed(blake2b(value, settings));

function stemNetwork(value) {
    const stem = { genesis: value.genesis, network: value.network };
    if (value.rpc === undefined) return stem;
    const rpc = walletRpcUrl(value.rpc, "Stem").href;
    const bond = value.bond_per_byte;
    const overhead = value.state_overhead;
    if (typeof value.committee !== "string" || !/^0x(?:[0-9a-f]{2})+$/.test(value.committee) || value.committee.length > 24_000 ||
        typeof value.lock_code !== "string" || !hash.test(value.lock_code) || value.lock_code === zeroHash ||
        !Number.isSafeInteger(bond) || bond < 1 || !Number.isSafeInteger(overhead) || overhead < 0) {
        throw new Error("The Stem payment profile needs the genesis committee, wallet lock and storage bond.");
    }
    return { ...stem, rpc, committee: value.committee, lock_code: value.lock_code, lock_dep: ckbOutPoint(value.lock_dep),
        bond_per_byte: bond, state_overhead: overhead };
}

export function readProfile(value) {
    if (value?.version !== 1 || typeof value.name !== "string" || !value.name.trim() || utf8.encode(value.name).length > 96 ||
        /[\p{Cc}\p{Cf}]/u.test(value.name) || !["ckb", "ckt"].includes(value.ckb?.hrp) ||
        ![value.ckb?.genesis, value.stem?.genesis, value.stem?.network].every(item => hash.test(item) && item !== zeroHash)) {
        throw new Error("Choose a valid StemKey network profile.");
    }
    const ckb = { hrp: value.ckb.hrp, genesis: value.ckb.genesis };
    if (value.ckb.rpc && value.ckb.secp_dep) {
        try {
            const rpc = ckbRpcUrl(value.ckb.rpc).href;
            ckb.secp_dep = ckbOutPoint(value.ckb.secp_dep);
            ckb.rpc = rpc;
        } catch { /* The public profile can still be used for offline proofs. */ }
    }
    return { version: 1, name: value.name, ckb, stem: stemNetwork(value.stem) };
}

export function readDocument(text) {
    if (typeof text !== "string" || utf8.encode(text).length > documentLimit) throw new Error("Wallet JSON must be at most 32 KiB.");
    try { return JSON.parse(text); } catch { throw new Error("Choose a valid wallet JSON document."); }
}

export const newPhrase = () => generateMnemonic(wordlist, 128);

function passwordKey(password, salt, usage) {
    if (typeof password !== "string" || password.length < 12 || password.length > 1024) {
        throw new Error("Use a password of at least 12 characters.");
    }
    const bytes = utf8.encode(password);
    return crypto.subtle.importKey("raw", bytes, "PBKDF2", false, ["deriveKey"]).finally(() => bytes.fill(0)).then(key =>
        crypto.subtle.deriveKey({ name: "PBKDF2", salt, iterations: 600_000, hash: "SHA-256" }, key,
            { name: "AES-GCM", length: 256 }, false, [usage]));
}

export async function sealVault(phrase, password) {
    let entropy;
    try { entropy = mnemonicToEntropy(phrase.trim().split(/\s+/u).join(" "), wordlist); }
    catch { throw new Error("Enter a valid English BIP39 recovery phrase."); }
    try {
        const salt = crypto.getRandomValues(new Uint8Array(16));
        const iv = crypto.getRandomValues(new Uint8Array(12));
        const key = await passwordKey(password, salt, "encrypt");
        const body = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: domain }, key, entropy));
        return { format: vaultFormat, salt: prefixed(salt), iv: prefixed(iv), body: prefixed(body) };
    } finally { entropy.fill(0); }
}

export async function unlockVault(vault, password) {
    requireFields(vault, ["format", "salt", "iv", "body"]);
    if (vault.format !== vaultFormat || typeof vault.body !== "string" || ![66, 74, 82, 90, 98].includes(vault.body.length)) {
        throw new Error("The local wallet file is damaged.");
    }
    const salt = decodeHex(vault.salt, 16);
    const iv = decodeHex(vault.iv, 12);
    const body = decodeHex(vault.body, (vault.body.length - 2) / 2);
    const key = await passwordKey(password, salt, "decrypt");
    let entropy;
    try {
        entropy = new Uint8Array(await crypto.subtle.decrypt({ name: "AES-GCM", iv, additionalData: domain }, key, body));
        return mnemonicToSeedSync(entropyToMnemonic(entropy, wordlist));
    } catch { throw new Error("Incorrect password or damaged wallet."); }
    finally { entropy?.fill(0); }
}

function withAccount(seed, index, use) {
    if (!(seed instanceof Uint8Array) || seed.length !== 64 || !Number.isInteger(index) || index < 0 || index >= 0x80000000) {
        throw new Error("Unlock a signing account first.");
    }
    const root = HDKey.fromMasterSeed(seed);
    let account;
    try {
        account = root.derive(`m/44'/309'/${index}'/0/0`);
        if (!account.privateKey || !account.publicKey) throw new Error("Unable to derive this account.");
        return use(account.privateKey, blake2b(account.publicKey, settings).subarray(0, 20));
    } finally {
        account?.wipePrivateData();
        root.wipePrivateData();
    }
}

const lockTypes = { 0: "data", 1: "type", 2: "data1", 4: "data2" };

function standardLock(owner) {
    return { code_hash: prefixed(sighash), hash_type: "type", args: prefixed(owner) };
}

export function ckbLockAddress(profile, lock) {
    const type = Object.keys(lockTypes).find(key => lockTypes[key] === lock.hash_type);
    if (type === undefined) throw new Error("Unsupported CKB Lock type.");
    const payload = concatBytes(Uint8Array.of(0), decodeHex(lock.code_hash, 32), Uint8Array.of(Number(type)), hexToBytes(lock.args.slice(2)));
    return bech32m.encode(profile.ckb.hrp, bech32m.toWords(payload), 1024);
}

export function parseCkbAddress(profile, text) {
    const value = text.trim();
    let data;
    let prefix;
    let modern = false;
    try {
        const decoded = bech32m.decode(value, 1024);
        prefix = decoded.prefix;
        data = bech32m.fromWords(decoded.words);
        modern = true;
    } catch {
        try {
            const decoded = bech32.decode(value, 1024);
            prefix = decoded.prefix;
            data = bech32.fromWords(decoded.words);
        } catch { throw new Error("Enter a valid CKB recipient address."); }
    }
    if (prefix !== profile.ckb.hrp) throw new Error("The recipient is on a different CKB network.");
    if (modern && data.length >= 34 && data[0] === 0 && Object.hasOwn(lockTypes, data[33])) {
        return { code_hash: prefixed(data.subarray(1, 33)), hash_type: lockTypes[data[33]], args: prefixed(data.subarray(34)) };
    }
    if (!modern && data.length === 22 && data[0] === 1 && data[1] === 0) return standardLock(data.subarray(2));
    if (!modern && data.length >= 33 && [2, 4].includes(data[0])) {
        return { code_hash: prefixed(data.subarray(1, 33)), hash_type: data[0] === 2 ? "data" : "type", args: prefixed(data.subarray(33)) };
    }
    throw new Error("Unsupported CKB recipient address.");
}

export function ckbAccountLock(seed, index) {
    return withAccount(seed, index, (_, owner) => standardLock(owner));
}

function address(profile, chain, owner) {
    if (chain === "stem") {
        return bech32m.encode("stem", bech32m.toWords(concatBytes(decodeHex(profile.stem.network, 32), owner)), 100);
    }
    if (chain === "ckb") return ckbLockAddress(profile, standardLock(owner));
    throw new Error("Choose a wallet network.");
}

export function addresses(seed, index, profile) {
    return withAccount(seed, index, (_, owner) => ({ ckb: address(profile, "ckb", owner), stem: address(profile, "stem", owner) }));
}

export function parseStemAddress(profile, text) {
    let prefix;
    let payload;
    try {
        const decoded = bech32m.decode(text.trim(), 100);
        prefix = decoded.prefix;
        payload = bech32m.fromWords(decoded.words);
    } catch { throw new Error("Enter a valid personal Stem address."); }
    if (prefix !== "stem" || payload.length !== 52) throw new Error("Enter a valid personal Stem address.");
    if (prefixed(payload.subarray(0, 32)) !== profile.stem.network) throw new Error("The recipient is on a different Stem network.");
    const owner = payload.subarray(32);
    return { owner, address: address(profile, "stem", owner) };
}

function signRecoverable(digest, key) {
    const recovered = secp256k1.sign(digest, key, { prehash: false, lowS: true, format: "recovered" });
    return concatBytes(recovered.subarray(1), recovered.subarray(0, 1));
}

export function signStemDigest(seed, account, owner, digest) {
    return withAccount(seed, account, (key, derived) => {
        if (prefixed(derived) !== owner || digest.length !== 32) throw new Error("The reviewed Stem signer changed.");
        return signRecoverable(digest, key);
    });
}

function claimsFor(value, profile) {
    requireFields(value, ["format", "chain", "genesis", "address", "nonce", "issued_at", "expires_at", "message"], ["origin"]);
    const { format, chain, genesis, address, origin, nonce, issued_at, expires_at, message } = value;
    if (format !== requestFormat || !["ckb", "stem"].includes(chain) || genesis !== profile[chain].genesis) {
        throw new Error("This message uses a different network genesis.");
    }
    if (typeof address !== "string" || !/^[a-zA-Z0-9]{1,100}$/.test(address) ||
        typeof nonce !== "string" || !/^[a-zA-Z0-9_-]{16,128}$/.test(nonce)) throw new Error("Invalid signer address or message challenge.");
    if (Object.hasOwn(value, "origin")) {
        let site;
        if (typeof origin === "string") {
            try { site = new URL(origin); } catch { /* Invalid requester origin. */ }
        }
        if (site?.protocol !== "https:" || site.origin !== origin || !/^https:\/\/[a-zA-Z0-9.:[\]-]{1,259}$/.test(origin)) {
            throw new Error("Use a canonical HTTPS requester origin.");
        }
    }
    if (!Number.isSafeInteger(issued_at) || !Number.isSafeInteger(expires_at) || issued_at <= 0 || expires_at > 253402300799 ||
        expires_at <= issued_at || expires_at - issued_at > 300) throw new Error("Message validity must be between 1 and 300 seconds.");
    if (typeof message !== "string" || !message.trim() || utf8.encode(message).length > 4096) {
        throw new Error("Enter a message of up to 4,096 UTF-8 bytes.");
    }
    if (/[\p{Cc}\p{Cs}\p{Bidi_Control}]/u.test(message.replace(/[\t\n\r]/g, ""))) {
        throw new Error("Message includes unsupported control characters.");
    }
    return { format, chain, genesis, address, ...(origin === undefined ? {} : { origin }), nonce, issued_at, expires_at, message };
}

function integer(value, size) {
    const bytes = new Uint8Array(size);
    const view = new DataView(bytes.buffer);
    if (size === 8) view.setBigUint64(0, BigInt(value), true);
    else view.setUint32(0, value, true);
    return bytes;
}

export function signCkbPayment(plan, profile, seed, account) {
    return withAccount(seed, account, (privateKey, owner) => {
        const exact = ckbPaymentTemplate(profile.ckb.secp_dep, plan.cells, standardLock(owner), plan.recipient, plan.amount, plan.fee);
        if (exact.hash !== plan.hash) throw new Error("The reviewed payment changed. Review it again.");
        const hash = blake2b.create(settings);
        hash.update(decodeHex(exact.hash, 32));
        for (const witness of exact.transaction.witnesses) {
            const bytes = hexToBytes(witness.slice(2));
            hash.update(integer(bytes.length, 8));
            hash.update(bytes);
        }
        return ckbSigned(exact, prefixed(signRecoverable(hash.digest(), privateKey)));
    });
}

function digest(value) {
    const hash = blake2b.create(settings);
    // This signing domain is byte-for-byte compatible with the Android wallet.
    hash.update(utf8.encode("STEM Wallet\0Literal Message Proof\0v1\0"));
    hash.update(Uint8Array.of(value.chain === "ckb" ? 1 : 2));
    hash.update(decodeHex(value.genesis, 32));
    hash.update(integer(value.issued_at, 8));
    hash.update(integer(value.expires_at, 8));
    for (const text of [value.address, value.origin ?? "", value.nonce, value.message]) {
        const bytes = utf8.encode(text);
        hash.update(integer(bytes.length, 4));
        hash.update(bytes);
    }
    return hash.digest();
}

function current(claims, now) {
    if (now < claims.issued_at) throw new Error("This message request is not active yet.");
    if (now >= claims.expires_at) throw new Error("This message request has expired.");
}

export function createMessage(profile, chain, signer, message, now = nowSeconds()) {
    return claimsFor({ format: requestFormat, chain, genesis: profile[chain]?.genesis, address: signer,
        nonce: bytesToHex(crypto.getRandomValues(new Uint8Array(16))), issued_at: now, expires_at: now + 300, message }, profile);
}

export function reviewMessage(input, profile, signers, now = nowSeconds()) {
    const claims = claimsFor(input, profile);
    if (signers[claims.chain] !== claims.address) throw new Error("Choose the account named in this message request.");
    current(claims, now);
    return claims;
}

export function signMessage(input, profile, seed, account, now = nowSeconds()) {
    const claims = claimsFor(input, profile);
    current(claims, now);
    return withAccount(seed, account, (key, owner) => {
        if (claims.address !== address(profile, claims.chain, owner)) throw new Error("The message address does not match this signer.");
        const signed = secp256k1.sign(digest(claims), key, { prehash: false, lowS: true, format: "recovered" });
        return { format: proofFormat, claims, signature: prefixed(concatBytes(signed.subarray(1), signed.subarray(0, 1))) };
    });
}

export function verifyMessage(input, profile, now = nowSeconds()) {
    requireFields(input, ["format", "claims", "signature"]);
    if (input.format !== proofFormat) throw new Error("Unknown message proof format.");
    const claims = claimsFor(input.claims, profile);
    try {
        const seal = decodeHex(input.signature, 65);
        const recovered = concatBytes(seal.subarray(64), seal.subarray(0, 64));
        if (secp256k1.Signature.fromBytes(recovered, "recovered").hasHighS()) throw new Error();
        const publicKey = secp256k1.recoverPublicKey(recovered, digest(claims), { prehash: false });
        const owner = blake2b(publicKey, settings).subarray(0, 20);
        if (address(profile, claims.chain, owner) !== claims.address) throw new Error();
    } catch { throw new Error("Invalid message signature."); }
    return { claims, status: now < claims.issued_at ? "future" : now >= claims.expires_at ? "expired" : "current" };
}
