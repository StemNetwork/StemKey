import {
    Relay, approval, candidate, closure, documentCommitment, equal, frameLimit, joinPairing, mailbox, messageId,
    messageLifetime, now, openProposal, other, proposal, proposalCommitment, readInvite, seal, startPairing,
    openDocument, sealDocument, stableJson, toHex, websiteMailbox,
} from "./protocol.js";
import { contractEnvelope, matchContractResult, peerContractFormat, prepareContract } from "./contracts.js";

const blank = () => ({ relay: "", pairing: null, peers: [], outgoing: [], sent: [], saved: [], dismissed: [], closures: [],
    websites: [], websiteCalls: [] });
const keyFor = (peer, message) => peer + "/" + message.id;
const openBook = new Promise((resolve, reject) => {
    const request = indexedDB.open("stem-wallet-browser", 1);
    request.onupgradeneeded = () => request.result.createObjectStore("devices");
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
});

async function load() {
    const db = await openBook;
    return new Promise((resolve, reject) => {
        const request = db.transaction("devices").objectStore("devices").get("book");
        request.onsuccess = () => resolve({ ...blank(), ...request.result });
        request.onerror = () => reject(request.error);
    });
}

async function save(book) {
    const db = await openBook;
    return new Promise((resolve, reject) => {
        const changes = db.transaction("devices", "readwrite", { durability: "strict" });
        changes.oncomplete = resolve;
        changes.onabort = () => reject(changes.error ?? new Error("Unable to save paired devices."));
        changes.objectStore("devices").put(book, "book");
    });
}

const update = action => navigator.locks.request("stem-wallet-devices", async () => action(await load()));
const peerFor = (book, id) => {
    const peer = book.peers.find(item => item.id === id);
    if (!peer) throw new Error("This device is no longer paired.");
    return peer;
};

export function setRelay(origin) {
    return update(async book => {
        if (book.relay !== origin && (book.pairing || book.peers.length || book.closures.length)) {
            throw new Error("Finish pairing or remove existing devices before changing the relay.");
        }
        book.relay = origin;
        await save(book);
    });
}

export function begin(code) {
    return update(async book => {
        if (!book.relay || book.pairing || book.peers.length >= 16) throw new Error("This browser cannot start another pairing yet.");
        book.pairing = code ? await joinPairing(code, book.relay) : await startPairing(book.relay);
        await save(book);
    });
}

export function cancel() {
    return update(async book => {
        if (!book.pairing || book.pairing.approved) throw new Error("Waiting for the other device to confirm.");
        book.pairing = null;
        await save(book);
    });
}

export function confirm(comparison) {
    return update(async book => {
        const pending = book.pairing;
        if (!pending) throw new Error("There is no pending pairing.");
        const invite = await readInvite(pending.code, book.relay);
        const match = await candidate(pending, invite);
        if (match?.comparison !== comparison) throw new Error("Check the current comparison code.");
        pending.approved = true;
        await save(book);
    });
}

export function rename(id, name) {
    return update(async book => {
        if (!name || name.length > 40 || /[\p{Cc}\p{Cf}]/u.test(name)) throw new Error("Enter a device name of up to 40 characters.");
        peerFor(book, id).name = name;
        await save(book);
    });
}

function remove(book, id) {
    book.peers = book.peers.filter(peer => peer.id !== id);
    for (const field of ["outgoing", "sent", "saved", "dismissed", "websites", "websiteCalls"]) {
        book[field] = book[field].filter(row => row.peer !== id);
    }
}

export function forget(id) {
    return update(async book => {
        const peer = peerFor(book, id);
        const role = other(peer.role);
        book.closures.push({ mailbox: await mailbox(peer, role), proof: await closure(peer, role), expires: now() + 30 * messageLifetime });
        remove(book, id);
        await save(book);
    });
}

async function synchronize(book, relay) {
    const pending = book.pairing;
    if (!pending) return null;
    const invite = await readInvite(pending.code, book.relay);
    if (pending.role === "joiner") await relay.pair(invite, "join", pending.reply);
    else if (!pending.reply) {
        const reply = await relay.pair(invite, "join");
        if (!reply) return null;
        pending.reply = reply;
        await candidate(pending, invite);
        await save(book);
    }
    const match = await candidate(pending, invite);
    if (!pending.approved) return match.comparison;
    await relay.pair(invite, pending.role, await approval(match, pending.role));
    const proof = await relay.pair(invite, other(pending.role));
    if (!proof || !equal(proof, await approval(match, other(pending.role)))) return match.comparison;
    const label = "Device " + match.id.slice(-4).toUpperCase();
    book.peers.push({ id: match.id, key: match.key, role: match.role, name: label });
    book.pairing = null;
    await save(book);
    return null;
}

function forgetExpired(book, time) {
    let changed = false;
    if (book.pairing?.expires <= time) {
        book.pairing = null;
        changed = true;
    }
    for (const field of ["outgoing", "sent", "saved", "dismissed", "closures", "websiteCalls"]) {
        const alive = book[field].filter(entry => (entry.message?.expires ?? entry.expires) > time);
        if (alive.length !== book[field].length) {
            book[field] = alive;
            changed = true;
        }
    }
    return changed;
}

export function allowWebsite(origin, id) {
    return update(async book => {
        peerFor(book, id);
        const previous = book.websites.find(site => site.origin === origin);
        if (previous?.peer === id) return;
        if (previous) throw new Error("Remove this site before choosing another paired device.");
        if (book.websites.length >= 24) throw new Error("Remove a website before enabling another.");
        book.websites.push({ origin, peer: id });
        await save(book);
    });
}

export function removeWebsite(origin) {
    return update(async book => {
        book.websites = book.websites.filter(site => site.origin !== origin);
        book.websiteCalls = book.websiteCalls.filter(call => call.origin !== origin);
        await save(book);
    });
}

const websiteTicket = (book, origin, id, peer) =>
    book.websiteCalls.find(row => row.origin === origin && row.id === id && row.peer === peer.id);

async function websitePeer(book, origin, relay) {
    const access = book.websites.find(site => site.origin === origin);
    if (!access) throw new Error("Enable this website in the StemKey extension.");
    const peer = peerFor(book, access.peer);
    if (await closed(relay, peer)) {
        remove(book, peer.id);
        await save(book);
        throw new Error("The phone ended this pairing.");
    }
    return peer;
}

async function closed(relay, peer) {
    const proof = await relay.forget(await mailbox(peer, peer.role));
    return proof != null && equal(proof, await closure(peer, peer.role));
}

async function deliverWebsite(book, row, peer, relay) {
    if (!row.frame) return;
    await relay.message(await websiteMailbox(peer, other(peer.role)), row.message, row.frame);
    delete row.frame;
    await save(book);
}

export function queueWebsite(origin, call) {
    return update(async book => {
        if (forgetExpired(book, now())) await save(book);
        const relay = new Relay(book.relay);
        const access = book.websites.find(site => site.origin === origin);
        if (!access) throw new Error("Enable this website in the StemKey extension.");
        const peer = peerFor(book, access.peer);
        const digest = toHex(new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(JSON.stringify(call)))));
        const prior = websiteTicket(book, origin, call.id, peer);
        if (prior?.digest === digest) return { id: prior.id, state: prior.reply ? "ready" : "pending" };
        if (prior) throw new Error("Use a new ID for a different wallet request.");
        if (book.websiteCalls.length >= 48 || book.websiteCalls.filter(row => row.origin === origin).length >= 12) {
            throw new Error("Release completed website requests before sending another.");
        }
        const message = { id: messageId(), expires: now() + messageLifetime };
        const frame = await sealDocument(peer, message, { format: "stem-peer-website-call-1", origin, call }, true);
        const row = { id: call.id, origin, peer: peer.id, message, frame, digest };
        book.websiteCalls.push(row);
        await save(book);
        try {
            if (await websitePeer(book, origin, relay)) await deliverWebsite(book, row, peer, relay);
        } catch (error) {
            if (!(error instanceof TypeError) && error.name !== "TimeoutError") throw error;
        }
        return { id: row.id, state: "pending" };
    });
}

export function websiteStatus(origin, id) {
    return update(async book => {
        if (forgetExpired(book, now())) await save(book);
        const relay = new Relay(book.relay);
        const peer = await websitePeer(book, origin, relay);
        const row = websiteTicket(book, origin, id, peer);
        if (!row) throw new Error("Website request is unavailable.");
        await deliverWebsite(book, row, peer, relay);
        const key = await websiteMailbox(peer, peer.role);
        const frame = row.reply ?? await relay.message(key, row.message);
        if (!frame) return { id, state: "pending" };
        const document = await openDocument(peer, row.message, frame, true);
        const reply = document?.response;
        if (document?.format !== "stem-peer-website-reply-1" || document.origin !== origin || reply?.id !== id ||
            !(Object.hasOwn(reply, "result") !== (typeof reply.error === "string"))) {
            throw new Error("The phone returned an invalid website response.");
        }
        if (!row.reply) {
            row.reply = frame;
            await save(book);
        }
        if (!row.acknowledged) {
            await relay.acknowledge(key, row.message.id);
            row.acknowledged = true;
            await save(book);
        }
        return { id, state: "ready", response: reply };
    });
}

export function releaseWebsiteTicket(origin, id) {
    return update(async book => {
        const row = book.websiteCalls.find(call => call.origin === origin && call.id === id);
        if (!row?.reply) throw new Error("Website request is unavailable.");
        book.websiteCalls = book.websiteCalls.filter(call => call !== row);
        await save(book);
        return { id, state: "released" };
    });
}

async function received(book, row, frame, preview = false) {
    if (!frame || frame.length > frameLimit) throw new Error("This device request is no longer on the relay.");
    const document = await openDocument(peerFor(book, row.peer), row.message, frame);
    if (document?.format === peerContractFormat) {
        const contract = contractEnvelope(document, row.message);
        const result = contract.result != null;
        const commitment = result ? await documentCommitment(contract.document) : null;
        const matched = result && book.sent.some(entry => entry.kind === "contract" && !entry.result &&
            entry.peer === row.peer && entry.commitment === commitment && entry.message.expires > now());
        if (!preview) await matchContractResult(contract);
        return { kind: "contract", contract, matched };
    }
    const packet = { kind: "proposal", ...openProposal(document) };
    if (!packet.reply) return packet;
    const original = book.sent.find(entry => entry.peer === row.peer && entry.message.id === packet.reply && entry.message.expires > now());
    if (!original || original.commitment !== await proposalCommitment(packet.proposal)) {
        throw new Error("This reply does not match a proposal sent to this device.");
    }
    return packet;
}

async function readRow(book, row) {
    const peer = peerFor(book, row.peer);
    const stored = book.saved.find(item => keyFor(item.peer, item.message) === keyFor(row.peer, row.message));
    const frame = stored?.frame ?? await new Relay(book.relay).message(await mailbox(peer, peer.role), row.message);
    return { packet: await received(book, row, frame), frame };
}

export const review = row => update(async book => (await readRow(book, row)).packet);

export function keep(row) {
    return update(async book => {
        const key = keyFor(row.peer, row.message);
        if (book.saved.some(item => keyFor(item.peer, item.message) === key)) return;
        if (book.saved.length >= 12) throw new Error("Remove an item from Saved requests before saving another.");
        const { packet, frame } = await readRow(book, row);
        const details = packet.kind === "contract"
            ? { kind: "contract", title: packet.contract.document.request.title, result: packet.contract.result != null, matched: packet.matched }
            : { title: packet.proposal.title, reply: packet.reply };
        book.saved.push({ peer: row.peer, message: row.message, frame, ...details, acknowledged: false });
        await save(book);
    });
}

export function dismiss(row) {
    return update(async book => {
        peerFor(book, row.peer);
        const key = keyFor(row.peer, row.message);
        const stored = book.saved.find(item => keyFor(item.peer, item.message) === key);
        book.saved = book.saved.filter(item => item !== stored);
        if (!book.dismissed.some(item => keyFor(item.peer, item.message) === key)) {
            book.dismissed.push({ peer: row.peer, message: row.message, acknowledged: stored?.acknowledged ?? false });
        }
        await save(book);
    });
}

export function queue(id, document, original) {
    return update(async book => {
        const packet = proposal(document);
        const peer = peerFor(book, id);
        const commitment = await proposalCommitment(packet);
        const expires = Math.min(now() + messageLifetime, packet.approval_deadline, original?.message.expires ?? Infinity);
        if (expires <= now()) throw new Error("This proposal’s approval deadline has passed.");
        if (original) {
            const request = (await readRow(book, original)).packet;
            if (original.peer !== id || request.kind !== "proposal" || request.reply || commitment !== await proposalCommitment(request.proposal)) {
                throw new Error("Choose an approval file for this exact request.");
            }
            if (JSON.stringify(packet.approvals) === JSON.stringify(request.proposal.approvals) &&
                JSON.stringify(packet.ballots ?? []) === JSON.stringify(request.proposal.ballots ?? [])) {
                throw new Error("The approval file has no new approvals.");
            }
        }
        if (book.outgoing.length >= 8 || book.sent.length >= 64) throw new Error("Wait for existing deliveries to complete or expire.");
        const message = { id: messageId(), expires };
        const frame = await seal(peer, message, packet, original?.message.id);
        const row = { peer: id, message, title: packet.title };
        book.outgoing.push({ ...row, frame });
        if (!original) {
            book.sent.push({ ...row, commitment, delivered: false });
        } else if (![...book.saved, ...book.dismissed].some(item => keyFor(item.peer, item.message) === keyFor(original.peer, original.message))) {
            book.dismissed.push({ peer: id, message: original.message, acknowledged: false });
        }
        await save(book);
    });
}

export function queueContract(id, document, result, original) {
    return update(async book => {
        if (forgetExpired(book, now())) await save(book);
        const peer = peerFor(book, id);
        let boundExpiry;
        if (original) {
            const request = (await readRow(book, original)).packet;
            if (original.peer !== id || request.kind !== "contract" || request.contract.result ||
                result == null || stableJson(request.contract.document) !== stableJson(document)) {
                throw new Error("Choose a signature file for this exact request.");
            }
            boundExpiry = request.contract.expires;
        }
        const packet = prepareContract(document, result, boundExpiry);
        await matchContractResult(packet);
        const time = now();
        const expires = Math.min(time + messageLifetime, result == null ? packet.expires : Infinity, original?.message.expires ?? Infinity);
        if (expires <= time) throw new Error("This contract request has expired.");
        const digest = await documentCommitment(packet);
        if (book.outgoing.some(row => row.peer === id && row.digest === digest)) return;
        if (book.outgoing.length >= 8 || book.sent.length >= 64) throw new Error("Wait for existing deliveries to complete or expire.");
        const message = { id: messageId(), expires };
        const frame = await sealDocument(peer, message, packet);
        const row = { peer: id, message, kind: "contract", title: document.request.title, result: result != null };
        book.outgoing.push({ ...row, digest, frame });
        book.sent.push({ ...row, commitment: await documentCommitment(document), delivered: false });
        if (original && ![...book.saved, ...book.dismissed].some(item => keyFor(item.peer, item.message) === keyFor(id, original.message))) {
            book.dismissed.push({ peer: id, message: original.message, acknowledged: false });
        }
        await save(book);
    });
}

export function poll(previous = []) {
    return update(async book => {
        if (!book.relay) return { book, messages: [], comparison: null, status: "", notice: "" };
        if (forgetExpired(book, now())) await save(book);
        const relay = new Relay(book.relay);
        let status = "";
        let notice = "";
        let unreachable = false;
        async function attempt(action) {
            if (unreachable) return null;
            try { return await action(); }
            catch (error) {
                unreachable = error instanceof TypeError || error.name === "TimeoutError";
                status ||= unreachable ? "The relay could not be reached." : error.message;
                return null;
            }
        }
        const comparison = await attempt(() => synchronize(book, relay));
        for (const entry of [...book.closures]) await attempt(async () => {
            await relay.forget(entry.mailbox, entry.proof, entry.expires);
            book.closures = book.closures.filter(row => row !== entry);
            await save(book);
        });
        for (const delivery of [...book.outgoing]) await attempt(async () => {
            const peer = peerFor(book, delivery.peer);
            await relay.message(await mailbox(peer, other(peer.role)), delivery.message, delivery.frame);
            book.outgoing = book.outgoing.filter(row => row !== delivery);
            const sent = book.sent.find(row => row.message.id === delivery.message.id);
            if (sent) sent.delivered = true;
            await save(book);
        });
        const messages = new Map();
        const previousRows = new Map(previous.map(row => [keyFor(row.peer, row.message), row]));
        const hidden = new Set([...book.saved, ...book.dismissed].map(row => keyFor(row.peer, row.message)));
        let previewBudget = 6;
        for (const peer of [...book.peers]) {
            const latest = await attempt(async () => {
                const key = await mailbox(peer, peer.role);
                if (await closed(relay, peer)) {
                    remove(book, peer.id);
                    await save(book);
                    notice = `${peer.name} ended the pairing.`;
                    return [];
                }
                for (const call of book.websiteCalls.filter(row => row.peer === peer.id && row.frame)) {
                    await attempt(() => deliverWebsite(book, call, peer, relay));
                }
                const seen = [...book.saved, ...book.dismissed].filter(row => row.peer === peer.id && !row.acknowledged);
                for (const row of seen) await attempt(async () => {
                    await relay.acknowledge(key, row.message.id);
                    row.acknowledged = true;
                    await save(book);
                });
                return (await relay.list(key)).map(message => ({ peer: peer.id, message }));
            });
            const retained = latest ?? previous.filter(row => row.peer === peer.id);
            for (const row of retained) {
                const key = keyFor(row.peer, row.message);
                if (row.message.expires <= now() || hidden.has(key)) continue;
                const known = previousRows.get(key);
                if (known?.kind && known.message.expires === row.message.expires) {
                    messages.set(key, known);
                    continue;
                }
                if (!latest || previewBudget <= 0) {
                    messages.set(key, row);
                    continue;
                }
                previewBudget--;
                const frame = await attempt(async () => relay.message(await mailbox(peer, peer.role), row.message));
                if (!frame) {
                    messages.set(key, row);
                    continue;
                }
                let summary;
                try {
                    const packet = await received(book, row, frame, true);
                    summary = packet.kind === "contract"
                        ? { kind: "contract", title: packet.contract.document.request.title, chain: packet.contract.document.request.chain,
                            result: packet.contract.result != null, matched: packet.matched }
                        : { kind: "proposal" };
                } catch {
                    summary = { kind: "unknown" };
                }
                messages.set(key, { ...row, ...summary });
            }
        }
        return { book, messages: [...messages.values()].sort((a, b) => a.message.expires - b.message.expires), comparison, status, notice };
    });
}
