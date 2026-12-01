const text = new TextEncoder();
const decoder = new TextDecoder("utf-8", { fatal: true });
const ecdh = { name: "ECDH", namedCurve: "P-256" };
const hmac = { name: "HMAC", hash: "SHA-256" };
const inviteSize = 163;
const keySize = 91;
const prefix = "Stem/peer/1/";

export const proposalLimit = 1024 * 1024;
export const frameLimit = proposalLimit + 4096;
export const messageLifetime = 86_400;
export const now = () => Math.floor(Date.now() / 1000);
export const other = role => role === "inviter" ? "joiner" : "inviter";
export const toHex = bytes => Array.from(bytes, byte => byte.toString(16).padStart(2, "0")).join("");
export const messageId = () => toHex(random(16));
export const validId = id => typeof id === "string" && /^[0-9a-f]{32}$/.test(id);
export const equal = (a, b) => a.length === b.length && a.every((byte, index) => byte === b[index]);
const random = size => crypto.getRandomValues(new Uint8Array(size));
const digest = async bytes => new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
const hmacKey = bytes => crypto.subtle.importKey("raw", bytes, hmac, false, ["sign"]);

function combine(items) {
    const combined = new Uint8Array(items.reduce((size, item) => size + item.length, 0));
    let offset = 0;
    for (const item of items) {
        combined.set(item, offset);
        offset += item.length;
    }
    return combined;
}

const concat = (...items) => combine(items);

function base64(bytes) {
    return btoa(String.fromCharCode(...bytes)).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
}

function unbase64(code) {
    return Uint8Array.from(atob(code.replaceAll("-", "+").replaceAll("_", "/")), char => char.charCodeAt(0));
}

export { base64, unbase64, concat, digest, hmac, hmacKey, random };

async function expand(key, purpose) {
    const info = concat(text.encode(prefix + purpose), new Uint8Array([1]));
    return new Uint8Array(await crypto.subtle.sign(hmac, key, info));
}

export function relayOrigin(input) {
    const value = input.trim();
    const origin = URL.parse(value);
    const loopback = ["127.0.0.1", "localhost"].includes(origin?.hostname);
    if (value.length > 301 || !origin || !origin.hostname || origin.username || origin.password ||
        origin.pathname !== "/" || origin.href !== origin.origin + "/" || !/^https?:\/\/[^/?#]+\/?$/i.test(value) ||
        !(origin.protocol === "https:" || (origin.protocol === "http:" && loopback))) {
        throw new Error("Enter the HTTPS relay address without a path.");
    }
    return origin.origin;
}

export async function readInvite(code, relay, time = now()) {
    if (!/^STP1\.[A-Za-z0-9_-]{218}$/.test(code)) throw new Error("Check the pairing code.");
    const bytes = unbase64(code.slice(5));
    if (bytes.length !== inviteSize || base64(bytes) !== code.slice(5)) throw new Error("Check the pairing code.");
    const expires = Number(new DataView(bytes.buffer).getBigUint64(0));
    if (expires <= time || expires > time + 630) throw new Error("This pairing code has expired.");
    if (!equal(bytes.slice(40, 72), await digest(text.encode(relay)))) throw new Error("Use the same relay on both devices.");
    const mailbox = base64(await expand(await hmacKey(bytes.slice(8, 40)), "invite-mailbox"));
    return { bytes, expires, mailbox, publicKey: bytes.slice(72) };
}

export async function startPairing(relay) {
    const keys = await crypto.subtle.generateKey(ecdh, false, ["deriveBits"]);
    const expires = now() + 600;
    const timestamp = new Uint8Array(8);
    new DataView(timestamp.buffer).setBigUint64(0, BigInt(expires));
    const publicKey = new Uint8Array(await crypto.subtle.exportKey("spki", keys.publicKey));
    const bytes = concat(timestamp, random(32), await digest(text.encode(relay)), publicKey);
    return { role: "inviter", code: "STP1." + base64(bytes), expires, privateKey: keys.privateKey, reply: null, approved: false };
}

export async function joinPairing(code, relay) {
    const invite = await readInvite(code, relay);
    const keys = await crypto.subtle.generateKey(ecdh, false, ["deriveBits"]);
    const reply = new Uint8Array(await crypto.subtle.exportKey("spki", keys.publicKey));
    const pairing = { role: "joiner", code, expires: invite.expires, privateKey: keys.privateKey, reply, approved: false };
    await candidate(pairing, invite);
    return pairing;
}

export async function candidate(pairing, invite) {
    const reply = pairing.reply;
    if (!reply) return null;
    if (reply.length !== keySize || equal(reply, invite.publicKey)) throw new Error("Invalid peer pairing key.");
    const publicBytes = pairing.role === "inviter" ? reply : invite.publicKey;
    const publicKey = await crypto.subtle.importKey("spki", publicBytes, ecdh, true, []);
    if (!equal(publicBytes, new Uint8Array(await crypto.subtle.exportKey("spki", publicKey)))) {
        throw new Error("Invalid peer pairing key.");
    }
    const secret = new Uint8Array(await crypto.subtle.deriveBits({ ...ecdh, public: publicKey }, pairing.privateKey, 256));
    const salt = await hmacKey(await digest(concat(invite.bytes, reply)));
    const extract = new Uint8Array(await crypto.subtle.sign(hmac, salt, secret));
    secret.fill(0);
    const material = await hmacKey(extract);
    extract.fill(0);
    const comparison = toHex((await expand(material, "compare")).slice(0, 4)).toUpperCase();
    const root = await expand(material, "channel-root");
    const key = await hmacKey(root);
    root.fill(0);
    return {
        id: toHex((await expand(material, "identity")).slice(0, 16)),
        comparison: comparison.slice(0, 4) + " " + comparison.slice(4),
        role: pairing.role,
        key,
    };
}

export const approval = (peer, role) => expand(peer.key, "approval/" + role);
export const closure = (peer, role) => expand(peer.key, "closure/" + role);
export const mailbox = async (peer, role) => base64(await expand(peer.key, "mailbox/" + role));
export const websiteMailbox = async (peer, role) => base64(await expand(peer.key, "website-mailbox/" + role));

async function crypt(mode, peer, role, message, nonce, bytes, website) {
    const purpose = website ? "website-message/" : "message/";
    const domain = website ? "website/" : "";
    const raw = await expand(peer.key, purpose + role);
    const key = await crypto.subtle.importKey("raw", raw, "AES-GCM", false, [mode]);
    raw.fill(0);
    const context = text.encode(`${prefix}${domain}${peer.id}/${role}/${message.id}/${message.expires}`);
    const result = await crypto.subtle[mode]({ name: "AES-GCM", iv: nonce, additionalData: context }, key, bytes);
    return new Uint8Array(result);
}

export async function seal(peer, message, packet, reply) {
    return sealDocument(peer, message, { format: "stem-peer-space-1", proposal: packet, reply_to: reply ?? undefined });
}

export async function sealDocument(peer, message, document, website = false) {
    const plain = text.encode(JSON.stringify(document));
    if (plain.length > frameLimit - 28) throw new Error("This device request is too large to send.");
    const nonce = random(12);
    return concat(nonce, await crypt("encrypt", peer, other(peer.role), message, nonce, plain, website));
}

export async function open(peer, message, frame) {
    return openProposal(await openDocument(peer, message, frame));
}

export function openProposal(document) {
    if (document?.format !== "stem-peer-space-1" || (document.reply_to != null && !validId(document.reply_to))) {
        throw new Error("Unknown device request.");
    }
    return { proposal: proposal(document.proposal), reply: document.reply_to ?? null };
}

export async function openDocument(peer, message, frame, website = false) {
    if (!validId(message.id) || message.expires <= now() || frame.length < 29 || frame.length > frameLimit) {
        throw new Error("This device request is expired or invalid.");
    }
    const plain = await crypt("decrypt", peer, peer.role, message, frame.slice(0, 12), frame.slice(12), website);
    return parse(decoder.decode(plain));
}

export function parse(document) {
    return JSON.parse(document, (_, value, context) => {
        if (typeof value === "number" && Number.isInteger(value) && !Number.isSafeInteger(value) &&
            /^-?\d+$/.test(context?.source)) return JSON.rawJSON(context.source);
        return value;
    });
}

export function proposal(value) {
    const label = (text, size) => typeof text === "string" && text === text.trim() && text.length > 0 &&
        [...text].length <= size && !/\p{Cc}/u.test(text);
    if (!label(value?.title, 80) || !label(value.space?.name, 60) ||
        !Array.isArray(value.approvals) || !Number.isSafeInteger(value.approval_deadline) ||
        !["stem-space-proposal-1", "stem-native-space-proposal-1"].includes(value.format) ||
        text.encode(JSON.stringify(value)).length > proposalLimit) throw new Error("Choose a valid StemKey proposal file.");
    return value;
}

export function stableJson(value) {
    if (JSON.isRawJSON(value)) return value.rawJSON;
    if (Array.isArray(value)) return "[" + value.map(stableJson).join(",") + "]";
    if (value == null || typeof value !== "object") return JSON.stringify(value);
    return "{" + Object.keys(value).sort().map(key => JSON.stringify(key) + ":" + stableJson(value[key])).join(",") + "}";
}

export async function documentCommitment(value) {
    return toHex(await digest(text.encode(stableJson(value))));
}

export async function proposalCommitment(value) {
    const { approvals, ballots, ...body } = value;
    return documentCommitment(body);
}

export class Relay {
    constructor(origin) { this.origin = origin; }

    async request(path, mailbox, limit, body, expires, method = body ? "PUT" : "GET") {
        const headers = { Authorization: "Bearer " + mailbox };
        if (body) {
            headers["X-Expires-At"] = String(expires);
            headers["Content-Type"] = "application/octet-stream";
        }
        const response = await fetch(this.origin + path, {
            method, headers, body, cache: "no-store", credentials: "omit", redirect: "error",
            signal: AbortSignal.timeout(6000),
        });
        if (response.status === 204 && method !== "GET") return null;
        if (response.status === 404 && method === "GET") return null;
        if (response.status === 409) throw new Error("This request slot is already in use.");
        if (response.status !== 200 || method !== "GET") throw new Error(`The relay returned HTTP ${response.status}.`);
        const reader = response.body.getReader();
        const chunks = [];
        let size = 0;
        try {
            while (true) {
                const { done, value } = await reader.read();
                if (done) break;
                size += value.length;
                if (size > limit) throw new Error("Relay response is too large.");
                chunks.push(value);
            }
        } finally { await reader.cancel().catch(() => {}); }
        return combine(chunks);
    }

    pair(invite, slot, body) {
        return this.request("/v1/pair/" + slot, invite.mailbox, keySize, body, invite.expires);
    }

    async list(key) {
        const bytes = await this.request("/v1/device-inbox", key, 8192);
        const list = bytes ? parse(decoder.decode(bytes)) : [];
        if (!Array.isArray(list) || list.length > 64) throw new Error("Invalid relay inbox.");
        const time = now();
        return list.filter(item => validId(item?.id) && Number.isSafeInteger(item.expires) &&
            item.expires > time && item.expires <= time + messageLifetime + 30);
    }

    message(key, message, body) {
        return this.request("/v1/device-inbox/" + message.id, key, frameLimit, body, message.expires);
    }

    forget(key, proof, expires) { return this.request("/v1/device-inbox/closure", key, 32, proof, expires); }
    acknowledge(key, id) { return this.request("/v1/device-inbox/" + id, key, 0, undefined, undefined, "DELETE"); }
}
