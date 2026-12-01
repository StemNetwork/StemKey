import { ckbDigest, readCkbNumber, walletBytes, walletHex } from "./wallet-crypto.js";
import { walletRpc } from "./rpc.js";

const decoder = new TextDecoder("utf-8", { fatal: true });
const between = (value, lower, upper) => Number.isSafeInteger(value) && value >= lower && value <= upper;
const positiveHeight = height => between(height, 1, Number.MAX_SAFE_INTEGER);
const cachedHandoffs = new Map();
let wasm;

export function stemSdk() {
    wasm ??= import("./stem-sdk/stem_wasm.js").then(async sdk => { await sdk.default(); return sdk; });
    return wasm;
}

export const stemRpc = profile => walletRpc(profile.stem.rpc, "Stem", 24 * 1024 * 1024);

export function pointHex(point) {
    const encoded = new Uint8Array(36);
    encoded.set(walletBytes(point.tx_hash), 0);
    new DataView(encoded.buffer).setUint32(32, Number(readCkbNumber(point.index, 0xffffffffn)), true);
    return walletHex(encoded);
}

function readQuery(result) {
    if (!positiveHeight(result?.height) && result?.height !== 0) throw new Error("Invalid Stem query height.");
    return { height: result.height, value: JSON.parse(decoder.decode(walletBytes(result.value))) };
}

export async function stemNetwork(rpc, profile) {
    const reply = readQuery(await rpc("stem_network"));
    const { value } = reply;
    const expected = profile.stem;
    if (value.genesis !== expected.genesis || value.network !== expected.network) throw new Error("The node does not match the Stem genesis in this profile.");
    if (value.bond_per_byte !== expected.bond_per_byte || value.state_overhead !== expected.state_overhead) {
        throw new Error("The Stem storage bond differs from the profile.");
    }
    return reply.height;
}

async function finalized(sdk, rpc, profile, height) {
    const stem = profile.stem;
    const result = await rpc("stem_finality", height);
    if (!between(result?.epoch, 0, Number.MAX_SAFE_INTEGER) || typeof result.handoff !== "boolean") {
        throw new Error("The node returned an invalid Stem certificate.");
    }
    const anchor = `${stem.network}:${stem.genesis}:${stem.committee}`;
    if (!cachedHandoffs.has(anchor)) cachedHandoffs.set(anchor, new Map());
    const handoffs = cachedHandoffs.get(anchor);
    const verifier = new sdk.StemVerifier(walletBytes(stem.network), walletBytes(stem.genesis), walletBytes(stem.committee));
    try {
        let downloaded = 0;
        while (verifier.epoch < BigInt(result.epoch)) {
            const epoch = Number(verifier.epoch);
            let proof = handoffs.get(epoch);
            if (!proof) {
                if (++downloaded > 64) throw new Error("Verified 64 Stem committee changes. Refresh to continue.");
                proof = walletBytes((await rpc("stem_handoff", epoch)).proof);
            }
            verifier.acceptHandoff(proof).free();
            handoffs.set(epoch, proof);
        }
        const header = verifier.verifyFinality(walletBytes(result.proof), result.handoff);
        if (header.height !== BigInt(height)) {
            header.free();
            throw new Error("The Stem certificate is for a different height.");
        }
        return header;
    } finally { verifier.free(); }
}

export async function indexedStemCells(sdk, rpc, profile, lock, reserved) {
    await stemNetwork(rpc, profile);
    const stem = profile.stem;
    let reply;
    for (let attempt = 0; attempt < 3; attempt++) {
        try {
            reply = await rpc("stem_walletCells", stem.network, stem.genesis, ckbDigest(lock));
            break;
        } catch (failure) {
            if (failure.code !== -32003 || attempt === 2) throw failure;
            await new Promise(resolve => setTimeout(resolve, 150 * (attempt + 1)));
        }
    }
    if ((!positiveHeight(reply?.height) && reply?.height !== 0) || !Array.isArray(reply.cells) || reply.cells.length > 4096) {
        throw new Error("The node returned an invalid Stem Cell snapshot.");
    }
    const expected = walletHex(lock);
    const seen = new Set();
    const cells = [];
    for (const row of reply.cells) {
        const bytes = walletBytes(row);
        const point = walletHex(bytes.subarray(0, 36));
        if (seen.has(point)) throw new Error("The Stem node repeated a Cell outpoint.");
        seen.add(point);
        const cell = sdk.decodeLiveCell(bytes);
        try {
            if (!reserved.has(point) && cell.typeScriptCount === 0 && cell.data().length === 0 && walletHex(cell.lock()) === expected) {
                cells.push({ point, capacity: cell.capacity });
            }
        } finally { cell.free(); }
    }
    return { height: reply.height, cells };
}

export async function proveStemInputs(sdk, rpc, profile, selected, lock) {
    const code = pointHex(profile.stem.lock_dep);
    const points = [...selected.map(cell => cell.point), code];
    const records = new Map();
    let height = 0;
    for (let start = 0; start < points.length; start += 12) {
        const group = points.slice(start, start + 12);
        const reply = readQuery(await rpc("stem_cellProofs", group, height));
        if (!positiveHeight(reply.height) || (height && reply.height !== height) ||
            !Array.isArray(reply.value) || reply.value.length !== group.length) {
            throw new Error("The Stem state advanced during proof retrieval. Review the payment again.");
        }
        height = reply.height;
        for (const [index, proof] of reply.value.entries()) {
            if (!proof?.cell) throw new Error("A reviewed Stem input or wallet dependency is spent.");
            const record = walletBytes(proof.cell);
            if (group[index] !== walletHex(record.subarray(0, 36))) throw new Error("The node proved a different Stem Cell.");
            records.set(group[index], { record, proof: walletBytes(proof.proof) });
        }
    }
    const header = await finalized(sdk, rpc, profile, height);
    let context;
    try {
        context = new sdk.SigningContext(header);
        for (const { record, proof } of records.values()) context.addLiveCell(record, proof);
        const program = sdk.decodeLiveCell(records.get(code).record);
        try {
            if (ckbDigest(program.data()) !== profile.stem.lock_code) throw new Error("The proved Stem wallet lock differs from the profile.");
        } finally { program.free(); }
        const expectedLock = walletHex(lock);
        for (const review of selected) {
            const cell = sdk.decodeLiveCell(records.get(review.point).record);
            try {
                if (cell.capacity !== review.capacity || walletHex(cell.lock()) !== expectedLock ||
                    cell.data().length || cell.typeScriptCount) throw new Error("A reviewed Stem funding Cell changed.");
            } finally { cell.free(); }
        }
        return { height, context };
    } catch (failure) {
        context?.free();
        throw failure;
    } finally { header.free(); }
}

export async function locateStemExecution(sdk, rpc, profile, receipt) {
    const tip = await stemNetwork(rpc, profile);
    const from = receipt.nextHeight;
    if (tip < from) return { nextHeight: from };
    const last = Math.min(tip, from + 255);
    const stem = profile.stem;
    const reply = await rpc("stem_walletExecution", stem.network, stem.genesis, from, last, receipt.hash);
    if (!between(reply.scanned_through, from, last) || !Array.isArray(reply.positions) || reply.positions.length > 1) {
        throw new Error("The node returned an invalid Stem execution scan.");
    }
    const [position] = reply.positions;
    if (!position) return { nextHeight: reply.scanned_through + 1 };
    if (position.id !== receipt.hash || !between(position.height, from, reply.scanned_through) || !between(position.index, 0, 0xffffffff)) {
        throw new Error("The node reported a different Stem transaction.");
    }
    const proof = readQuery(await rpc("stem_executionProof", position.height, position.index));
    if (proof.height !== position.height) throw new Error("The Stem execution height differs.");
    const { transaction, receipt: rawReceipt, proof: path } = proof.value;
    const header = await finalized(sdk, rpc, profile, position.height);
    try {
        const execution = header.verifyExecution(walletBytes(transaction), walletBytes(rawReceipt), walletBytes(path));
        try {
            if (execution.position !== position.index || walletHex(execution.transactionId()) !== receipt.hash ||
                walletHex(walletBytes(transaction)) !== receipt.transaction || execution.fee !== BigInt(receipt.fee)) {
                throw new Error("The certified Stem execution differs from the signed payment.");
            }
            return { state: "confirmed", block: position.height, nextHeight: position.height + 1 };
        } finally { execution.free(); }
    } finally { header.free(); }
}
