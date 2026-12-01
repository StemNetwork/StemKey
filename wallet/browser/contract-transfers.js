import { Relay, documentCommitment, now, relayOrigin } from "./protocol.js";
import { matchContractResult, prepareContract } from "./contracts.js";
import {
    newTransferCode, openContractTransfer, openTransferCode, receiptLifetime, sealContractTransfer, transferFrameLimit,
    transferReceipt, verifiedTransferReceipt,
} from "./contract-transfer-wire.js";

const openBook = new Promise((resolve, reject) => {
    const request = indexedDB.open("stem-wallet-contract-transfers", 1);
    request.onupgradeneeded = () => request.result.createObjectStore("transfers");
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
});

async function load() {
    const db = await openBook;
    return new Promise((resolve, reject) => {
        const request = db.transaction("transfers").objectStore("transfers").get("book");
        request.onsuccess = () => resolve(request.result ?? { inbox: null, sent: [], saved: [], receipts: [] });
        request.onerror = () => reject(request.error);
    });
}

async function save(book) {
    const db = await openBook;
    return new Promise((resolve, reject) => {
        const changes = db.transaction("transfers", "readwrite", { durability: "strict" });
        changes.oncomplete = resolve;
        changes.onabort = () => reject(changes.error ?? new Error("Unable to save the contract transfer."));
        changes.objectStore("transfers").put(book, "book");
    });
}

const update = edit => navigator.locks.request("stem-wallet-contract-transfers", async () => edit(await load()));
const framePath = "/v1/transfer/payload";
const receiptPath = "/v1/transfer/receipt";
const deadline = channel => channel.expires + receiptLifetime;
const sendUntil = row => Math.min(row.channel.expires, row.detail.result ? Infinity : row.detail.expires);
const metadata = packet => ({ title: packet.document.request.title, chain: packet.document.request.chain,
    result: packet.result != null, expires: packet.expires });

function snapshot(book, status = "") {
    const inbox = book.inbox && { relay: book.inbox.channel.relay, code: book.inbox.code,
        expires: book.inbox.channel.expires, ready: Boolean(book.inbox.frame) };
    const sent = book.sent.map(row => ({ id: row.id, ...row.detail, until: sendUntil(row),
        receiptUntil: deadline(row.channel), uploaded: row.uploaded, received: row.received }));
    return { inbox, sent, saved: book.saved.map(({ id, detail }) => ({ id, ...detail })), status, time: now() };
}

export async function allowRelay(value) {
    const relay = relayOrigin(value);
    const url = new URL(relay);
    if (!await chrome.permissions.request({ origins: [url.protocol + "//" + url.hostname + "/*"] })) {
        throw new Error("Allow access to this relay to continue.");
    }
    return relay;
}

export function createCode(relay) {
    return update(async book => {
        if (book.inbox?.channel.expires > now()) throw new Error("Cancel the current receiving code first.");
        const code = await newTransferCode(relay);
        book.inbox = { code, channel: await openTransferCode(relay, code), frame: null };
        await save(book);
    });
}

export function cancelCode() {
    return update(async book => { book.inbox = null; await save(book); });
}

export function checkTransfer() {
    return update(async book => {
        const inbox = book.inbox;
        if (!inbox || inbox.channel.expires <= now()) throw new Error("This receiving code has expired.");
        const { channel } = inbox;
        const frame = inbox.frame ?? await new Relay(channel.relay).request(framePath, channel.mailbox, transferFrameLimit);
        if (!frame) return null;
        const packet = await openContractTransfer(channel, frame);
        const commitment = packet.result ? await documentCommitment(packet.document) : null;
        const matched = commitment != null && book.sent.some(row => !row.detail.result && row.commitment === commitment);
        if (!inbox.frame) {
            inbox.frame = frame;
            await save(book);
        }
        return { packet, id: channel.mailbox, matched };
    });
}

export function acceptTransfer(id) {
    return update(async book => {
        const inbox = book.inbox;
        if (!inbox?.frame || inbox.channel.mailbox !== id) throw new Error("Review the received contract again.");
        if (book.saved.length >= 12) throw new Error("Remove a saved transfer before accepting another.");
        if (book.receipts.length >= 24) throw new Error("Wait for earlier transfer receipts to be delivered.");
        const { channel, frame } = inbox;
        const packet = await openContractTransfer(channel, frame);
        const proof = await transferReceipt(channel, frame);
        const commitment = packet.result ? await documentCommitment(packet.document) : null;
        const matched = commitment != null && book.sent.some(row => !row.detail.result && row.commitment === commitment);
        book.saved.push({ id, channel, frame, detail: metadata(packet), matched });
        book.receipts.push({ relay: channel.relay, id, proof, deadline: deadline(channel) });
        book.inbox = null;
        await save(book);
        return { packet, id, matched };
    });
}

export async function readSaved(id) {
    const item = (await load()).saved.find(row => row.id === id);
    if (!item) throw new Error("This contract transfer is unavailable.");
    return { packet: await openContractTransfer(item.channel, item.frame, { allowExpired: true }), id, matched: item.matched };
}

export function removeSaved(id) {
    return update(async book => {
        book.saved = book.saved.filter(row => row.id !== id);
        await save(book);
    });
}

export function queueTransfer(relay, code, document, result, boundExpiry) {
    return update(async book => {
        const channel = await openTransferCode(relay, code);
        const packet = prepareContract(document, result, boundExpiry);
        await matchContractResult(packet);
        const content = await documentCommitment({ document, result });
        const existing = book.sent.find(row => row.id === channel.mailbox);
        if (existing) {
            if (existing.content !== content) throw new Error("This receiving code already carries a transfer.");
            return existing.id;
        }
        if (book.sent.length >= 24) throw new Error("Clear an earlier contract delivery before starting another.");
        book.sent.push({ id: channel.mailbox, channel, frame: await sealContractTransfer(channel, packet),
            detail: metadata(packet), content, commitment: result == null ? await documentCommitment(document) : null,
            uploaded: false, received: false });
        await save(book);
        return channel.mailbox;
    });
}

export function removeSent(id) {
    return update(async book => {
        const row = book.sent.find(item => item.id === id);
        if (!row || !row.received && sendUntil(row) > now()) return;
        book.sent = book.sent.filter(item => item !== row);
        await save(book);
    });
}

export async function relayInUse(origin) {
    const permissionKey = value => { const url = new URL(value); return url.protocol + "//" + url.hostname; };
    const { inbox, sent, receipts } = await load();
    return [inbox?.channel, ...sent.filter(row => row.frame && !row.received).map(row => row.channel), ...receipts]
        .some(channel => channel && permissionKey(channel.relay) === permissionKey(origin));
}

export function poll() {
    return update(async book => {
        const time = now();
        const expired = book.sent.filter(row => row.frame && deadline(row.channel) <= time);
        const receipts = book.receipts.filter(row => row.deadline > time);
        const codeExpired = book.inbox?.channel.expires <= time;
        if (expired.length || receipts.length !== book.receipts.length || codeExpired) {
            if (codeExpired) book.inbox = null;
            for (const row of expired) { row.frame = null; row.channel = { relay: row.channel.relay, expires: row.channel.expires }; }
            book.receipts = receipts;
            await save(book);
        }

        let status = "";
        const offline = new Set();
        async function attempt(origin, operation) {
            if (offline.has(origin)) return;
            try { await operation(new Relay(origin)); }
            catch (failure) {
                const unreachable = failure instanceof TypeError || failure.name === "TimeoutError";
                if (unreachable) offline.add(origin);
                status ||= unreachable ? "The relay could not be reached." : failure.message;
            }
        }

        for (const row of book.receipts) await attempt(row.relay, async relay => {
            await relay.request(receiptPath, row.id, 32, row.proof, row.deadline);
            book.receipts = book.receipts.filter(item => item !== row);
            await save(book);
        });
        for (const row of book.sent.filter(item => item.frame && !item.received)) await attempt(row.channel.relay, async relay => {
            const channel = row.channel;
            const proof = await relay.request(receiptPath, row.id, 32);
            if (proof) {
                if (!await verifiedTransferReceipt(channel, row.frame, proof)) throw new Error("The transfer receipt could not be verified.");
                row.uploaded = row.received = true;
                row.frame = null;
                row.channel = { relay: channel.relay, expires: channel.expires };
                await save(book);
            } else if (!row.uploaded && now() < sendUntil(row)) {
                await relay.request(framePath, row.id, transferFrameLimit, row.frame, channel.expires);
                row.uploaded = true;
                await save(book);
            }
        });
        return snapshot(book, status);
    });
}
