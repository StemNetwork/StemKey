import { base64, concat, digest, equal, hmac, hmacKey, now, parse, random, unbase64 } from "./protocol.js";
import { contractEnvelope, contractLimit, matchContractResult } from "./contracts.js";

export const codeLifetime = 600;
export const receiptLifetime = 86_400;
export const transferFrameLimit = 2 * contractLimit + 2048 + 28;
const framing = 28;
const headerSize = 41;
const inviteSize = headerSize + 32;
const tag = 3;
const text = new TextEncoder();

export async function newTransferCode(relay, time = now()) {
    const raw = new Uint8Array(inviteSize);
    raw[0] = tag;
    new DataView(raw.buffer).setBigUint64(1, BigInt(time + codeLifetime));
    raw.set(await digest(text.encode(relay)), 9);
    raw.set(random(32), headerSize);
    try { return "STX1." + base64(raw); }
    finally { raw.fill(0); }
}

export async function openTransferCode(relay, code, time = now()) {
    if (!/^STX1\.[A-Za-z0-9_-]{98}$/.test(code)) throw new Error("Enter a valid receiving code.");
    const raw = unbase64(code.slice(5));
    try {
        if (raw.length !== inviteSize || code !== "STX1." + base64(raw)) throw new Error("Enter a valid receiving code.");
        if (raw[0] !== tag) throw new Error("This code is for a different type of transfer.");
        const expires = Number(new DataView(raw.buffer).getBigUint64(1));
        if (expires <= time || expires > time + codeLifetime + 30) throw new Error("This receiving code has expired.");
        if (!equal(raw.subarray(9, headerSize), await digest(text.encode(relay)))) {
            throw new Error("Use the same relay as the receiving device.");
        }
        const header = raw.slice(0, headerSize);
        const salt = await hmacKey(await digest(header));
        const secret = new Uint8Array(await crypto.subtle.sign(hmac, salt, raw.subarray(headerSize)));
        try {
            const key = await hmacKey(secret);
            const expand = purpose => crypto.subtle.sign(hmac, key,
                concat(text.encode("Stem/transfer/1/" + purpose), new Uint8Array([1])));
            const [mailbox, payload, receipt] = await Promise.all([expand("mailbox"), expand("payload"), expand("receipt")]);
            try {
                return { relay, expires, mailbox: base64(new Uint8Array(mailbox)), header,
                    payloadKey: await crypto.subtle.importKey("raw", payload, "AES-GCM", false, ["encrypt", "decrypt"]),
                    receiptKey: await crypto.subtle.importKey("raw", receipt, hmac, false, ["sign", "verify"]) };
            } finally {
                new Uint8Array(payload).fill(0);
                new Uint8Array(receipt).fill(0);
            }
        } finally { secret.fill(0); }
    } finally { raw.fill(0); }
}

function cipher(channel, iv) {
    return { name: "AES-GCM", iv, additionalData: channel.header, tagLength: 128 };
}

export async function sealContractTransfer(channel, packet) {
    const bytes = text.encode(JSON.stringify(packet));
    try {
        if (channel.expires <= now() || bytes.length > transferFrameLimit - framing) {
            throw new Error("Transfer expired or the document is too large.");
        }
        const nonce = random(12);
        const encrypted = await crypto.subtle.encrypt(cipher(channel, nonce), channel.payloadKey, bytes);
        return concat(nonce, new Uint8Array(encrypted));
    } finally { bytes.fill(0); }
}

export async function openContractTransfer(channel, frame, { allowExpired = false } = {}) {
    if (frame.length <= framing || frame.length > transferFrameLimit || (!allowExpired && channel.expires <= now())) {
        throw new Error("The encrypted transfer could not be verified.");
    }
    let plaintext;
    try {
        plaintext = new Uint8Array(await crypto.subtle.decrypt(cipher(channel, frame.subarray(0, 12)),
            channel.payloadKey, frame.subarray(12)));
    } catch {
        throw new Error("The encrypted transfer could not be verified.");
    }
    try {
        const packet = contractEnvelope(parse(new TextDecoder("utf-8", { fatal: true }).decode(plaintext)), undefined, { allowExpired });
        await matchContractResult(packet);
        return packet;
    } finally { plaintext.fill(0); }
}

export async function transferReceipt(channel, frame) {
    return new Uint8Array(await crypto.subtle.sign(hmac, channel.receiptKey, await digest(frame)));
}

export async function verifiedTransferReceipt(channel, frame, proof) {
    return proof.length === 32 && crypto.subtle.verify(hmac, channel.receiptKey, proof, await digest(frame));
}
