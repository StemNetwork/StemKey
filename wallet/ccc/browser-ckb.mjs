import { WitnessArgs, hexFrom } from "@ckb-ccc/core";
import { buildTransaction } from "./transaction.mjs";

const shannons = 100_000_000n;
const maximum = (1n << 64n) - 1n;
export const ckbHashPattern = /^0x[0-9a-f]{64}$/;
export const rpcNumber = value => `0x${value.toString(16)}`;

export function readCkbNumber(value, max = maximum) {
    if (typeof value !== "string" || !/^0x(?:0|[1-9a-f][0-9a-f]{0,15})$/.test(value) || BigInt(value) > max) {
        throw new Error("The node returned an invalid CKB number.");
    }
    return BigInt(value);
}

export function readCkbAmount(text) {
    if (typeof text !== "string" || !/^\d{1,12}(?:\.\d{1,8})?$/.test(text.trim())) {
        throw new Error("Use a CKB amount with up to eight decimal places.");
    }
    const [whole, fraction = ""] = text.trim().split(".");
    const result = BigInt(whole) * shannons + BigInt(fraction.padEnd(8, "0"));
    if (result <= 0n || result > maximum) throw new Error("Enter a positive CKB amount within the network limit.");
    return result;
}

export function formatCkb(value) {
    const amount = BigInt(value);
    const decimals = String(amount % shannons).padStart(8, "0").replace(/0+$/, "");
    return String(amount / shannons) + (decimals ? `.${decimals}` : "");
}

export function ckbOutPoint(value) {
    if (!value || !ckbHashPattern.test(value.tx_hash)) throw new Error("The node returned an invalid Cell outpoint.");
    return { tx_hash: value.tx_hash, index: rpcNumber(readCkbNumber(value.index, 0xffffffffn)) };
}

export const outPointKey = point => `${point.tx_hash}:${point.index}`;
export const sameCkbLock = (left, right) => left?.code_hash === right?.code_hash && left?.hash_type === right?.hash_type && left?.args === right?.args;
export const plainCkbCell = (output, data, lock) => output?.type == null && data === "0x" && sameCkbLock(output?.lock, lock);
export const ckbRawHash = transaction => buildTransaction({ ...transaction, witnesses: [] }).hash;

export function walletRpcUrl(value, network) {
    let parsed;
    if (typeof value === "string" && value.length <= 1024) {
        try { parsed = new URL(value); } catch { /* Invalid endpoint. */ }
    }
    if (!parsed || parsed.username || parsed.password || parsed.hash ||
        (parsed.protocol !== "https:" && !(parsed.protocol === "http:" && ["127.0.0.1", "localhost"].includes(parsed.hostname)))) {
        throw new Error(`Use an HTTPS ${network} endpoint or a local development node.`);
    }
    return parsed;
}

export const ckbRpcUrl = value => walletRpcUrl(value, "CKB");

export function ckbPermission(profile) {
    const url = ckbRpcUrl(profile.ckb.rpc);
    return `${url.protocol}//${url.hostname}/*`;
}

const minimumOutput = lock => (41n + BigInt((lock.args.length - 2) / 2)) * shannons;

export function chooseCkbCells(cells, sender, recipient, amount, fee) {
    const target = amount + fee;
    if (amount < minimumOutput(recipient)) {
        throw new Error(`This address needs at least ${formatCkb(minimumOutput(recipient))} CKB.`);
    }
    if (target > maximum) throw new Error("Amount and fee exceed the network limit.");
    const sorted = [...cells].sort((a, b) => a.capacity === b.capacity ? outPointKey(a.point).localeCompare(outPointKey(b.point)) :
        a.capacity > b.capacity ? -1 : 1);
    const exact = sorted.find(cell => cell.capacity === target);
    if (exact) return [exact];
    const selected = [];
    let total = 0n;
    for (const cell of sorted) {
        if (selected.length >= 128) throw new Error("This payment needs more than 128 Cells. Choose a smaller amount.");
        selected.push(cell);
        total += cell.capacity;
        if (total >= target && (total === target || total - target >= minimumOutput(sender))) return selected;
    }
    throw new Error(total < target ? "Insufficient spendable CKB for this amount and fee." :
        `Remaining change is below ${formatCkb(minimumOutput(sender))} CKB. Adjust the amount.`);
}

const witness = signature => hexFrom(WitnessArgs.from({ lock: signature }).toBytes());

export function ckbPaymentTemplate(dependency, selected, sender, recipient, amount, fee) {
    const inputs = selected.map(cell => ({ previous_output: ckbOutPoint(cell.point), since: "0x0" }));
    const total = selected.reduce((sum, cell) => sum + cell.capacity, 0n);
    if (inputs.length === 0 || inputs.length > 128 || new Set(inputs.map(input => outPointKey(input.previous_output))).size !== inputs.length ||
        total > maximum || amount < minimumOutput(recipient) || fee <= 0n) throw new Error("Invalid CKB payment inputs or outputs.");
    const change = total - amount - fee;
    if (change !== 0n && change < minimumOutput(sender)) throw new Error("The reviewed change is below its minimum capacity.");
    const outputs = [{ capacity: rpcNumber(amount), lock: recipient, type: null }];
    if (change > 0n) outputs.push({ capacity: rpcNumber(change), lock: sender, type: null });
    const transaction = { version: "0x0", cell_deps: [{ out_point: ckbOutPoint(dependency), dep_type: "dep_group" }],
        header_deps: [], inputs, outputs, outputs_data: outputs.map(() => "0x"),
        witnesses: [witness("0x" + "00".repeat(65)), ...inputs.slice(1).map(() => "0x")] };
    const encoded = buildTransaction(transaction);
    if (fee < BigInt((encoded.molecule.length - 2) / 2 + 4)) throw new Error("The fee is below 1,000 shannons per kB for this transaction.");
    return { transaction, hash: encoded.hash, total, change };
}

export function ckbSigned(payment, signature) {
    return { ...payment.transaction, witnesses: [witness(signature), ...payment.transaction.witnesses.slice(1)] };
}

function epoch(value) {
    const encoded = readCkbNumber(value, (1n << 56n) - 1n);
    const number = encoded & 0xffffffn;
    const index = (encoded >> 24n) & 0xffffn;
    const length = encoded >> 40n;
    if (length === 0n && index === 0n) return { number, index, length: 1n };
    if (index >= length) throw new Error("The node returned an invalid CKB epoch.");
    return { number, index, length };
}

export function matureCkbCellbase(at, origin, maturity) {
    const tip = epoch(at);
    const start = epoch(origin);
    const wait = epoch(maturity);
    const next = tip.index + 1n < tip.length ? { ...tip, index: tip.index + 1n } : { number: tip.number + 1n, index: 0n, length: 1n };
    const units = value => value.number * value.length + value.index;
    return units(next) * start.length * wait.length >=
        (units(start) * wait.length + units(wait) * start.length) * next.length;
}
