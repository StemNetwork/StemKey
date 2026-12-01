import { addresses, ckbAccountLock, ckbDigest, formatCkb, nowSeconds, parseStemAddress, readCkbAmount, signStemDigest,
    walletBytes, walletHex } from "./wallet-crypto.js";
import { indexedStemCells, locateStemExecution, pointHex, proveStemInputs, stemNetwork, stemRpc, stemSdk } from "./stem-rpc.js";
import { load, update } from "./local-store.js";
import { allowWalletRpc } from "./rpc.js";

const empty = new Uint8Array();
const maxCapacity = (1n << 64n) - 1n;
const sameScope = (left, right) => left.account === right.account && JSON.stringify(left.profile) === JSON.stringify(right.profile);
const networkReceipts = book => book.stemReceipts.filter(receipt =>
    receipt.genesis === book.profile.stem.genesis && receipt.network === book.profile.stem.network);
const reserved = book => new Set(networkReceipts(book).flatMap(receipt => receipt.inputs));

export const stemReceipts = book => networkReceipts(book).filter(receipt => receipt.account === book.account);
export const allowStemAccess = profile => allowWalletRpc(profile.stem.rpc, "Stem");

function packLock(sdk, profile, owner) {
    return sdk.packScript(walletBytes(profile.stem.lock_code), false, owner);
}

function senderFor(sdk, book, seed) {
    const owner = ckbAccountLock(seed, book.account).args;
    const address = addresses(seed, book.account, book.profile).stem;
    return { owner, address, lock: packLock(sdk, book.profile, walletBytes(owner)) };
}

export async function stemBalance(book, seed) {
    const snapshot = await load();
    if (!sameScope(book, snapshot)) throw new Error("The signing account or network changed.");
    const sdk = await stemSdk();
    const sender = senderFor(sdk, book, seed());
    const { height, cells } = await indexedStemCells(sdk, stemRpc(book.profile), book.profile, sender.lock, reserved(snapshot));
    return { total: cells.reduce((sum, cell) => sum + cell.capacity, 0n), height };
}

function nativeCell(sdk, capacity, lock) {
    const builder = new sdk.CellBuilder(capacity, lock, empty);
    try { return builder.build(); }
    finally { builder.free(); }
}

function minimum(sdk, profile, lock) {
    const cell = nativeCell(sdk, 0n, lock);
    try {
        return (BigInt(cell.encode().length) + BigInt(profile.stem.state_overhead)) * BigInt(profile.stem.bond_per_byte);
    } finally { cell.free(); }
}

function choose(cells, amount, fee, recipientBond, changeBond) {
    if (amount < recipientBond) throw new Error(`This Stem address needs at least ${formatCkb(recipientBond)} CKB.`);
    const target = amount + fee;
    if (target > maxCapacity) throw new Error("Amount and fee exceed the network limit.");
    const sorted = [...cells].sort((left, right) => left.capacity === right.capacity ? left.point.localeCompare(right.point) :
        left.capacity > right.capacity ? -1 : 1);
    const exact = sorted.find(cell => cell.capacity === target);
    if (exact) return { selected: [exact], change: 0n };
    const selected = [];
    let total = 0n;
    for (const cell of sorted) {
        if (selected.length === 128) throw new Error("This payment needs more than 128 Cells. Choose a smaller amount.");
        selected.push(cell);
        total += cell.capacity;
        if (total === target || total - target >= changeBond) return { selected, change: total - target };
    }
    throw new Error(total < target ? "Insufficient spendable Stem capacity for this amount and fee." :
        `Remaining Stem change is below ${formatCkb(changeBond)} CKB. Adjust the amount.`);
}

function draft(sdk, profile, plan) {
    const builder = new sdk.TransactionBuilder();
    try {
        builder.addCellDep(walletBytes(pointHex(profile.stem.lock_dep)), false);
        for (const { point } of plan.cells) builder.addInput(walletBytes(point));
        const payout = nativeCell(sdk, plan.amount, plan.recipientLock);
        try { builder.addOutput(payout); }
        finally { payout.free(); }
        if (plan.change > 0n) {
            const change = nativeCell(sdk, plan.change, plan.sender.lock);
            try { builder.addOutput(change); }
            finally { change.free(); }
        }
        return builder.build();
    } finally { builder.free(); }
}

export async function reviewStemPayment(book, seed, address, amountText, feeText) {
    const profile = book.profile;
    const recipient = parseStemAddress(profile, address);
    const amount = readCkbAmount(amountText);
    const fee = readCkbAmount(feeText);
    const snapshot = await load();
    if (!sameScope(book, snapshot)) throw new Error("The signing account or network changed.");
    const sdk = await stemSdk();
    const sender = senderFor(sdk, book, seed());
    const recipientLock = packLock(sdk, profile, recipient.owner);
    const rpc = stemRpc(profile);
    const { cells } = await indexedStemCells(sdk, rpc, profile, sender.lock, reserved(snapshot));
    const { selected, change } = choose(cells, amount, fee, minimum(sdk, profile, recipientLock), minimum(sdk, profile, sender.lock));
    const { height, context } = await proveStemInputs(sdk, rpc, profile, selected, sender.lock);
    const plan = { cells: selected, height, sender, recipientLock, recipientAddress: recipient.address, amount, fee, change };
    let transaction;
    try {
        transaction = draft(sdk, profile, plan);
        context.signingDigest(transaction, 0, sender.lock);
        return { ...plan, hash: walletHex(transaction.id(walletBytes(profile.stem.network))) };
    } finally { transaction?.free(); context.free(); }
}

function save(hash, previous, values) {
    return update(book => {
        const receipt = book.stemReceipts.find(item => item.hash === hash && item.genesis === previous.genesis && item.network === previous.network);
        if (!receipt) throw new Error("The stored Stem payment is unavailable.");
        Object.assign(receipt, values);
    });
}

async function broadcast(rpc, receipt) {
    const reply = await rpc("stem_submit", receipt.transaction);
    if (walletHex(walletBytes(reply.admitted)) !== ckbDigest(walletBytes(receipt.transaction))) {
        throw new Error("The node returned a different Stem submission digest.");
    }
    await save(receipt.hash, receipt, { state: "submitted" });
}

export function submitStemPayment(book, seed, plan) {
    return navigator.locks.request("stem-wallet-stem-payment", async () => {
        if (!sameScope(book, await load())) throw new Error("The signing account or network changed. Review the payment again.");
        const profile = book.profile;
        const sdk = await stemSdk();
        const rpc = stemRpc(profile);
        await stemNetwork(rpc, profile);
        const { height, context } = await proveStemInputs(sdk, rpc, profile, plan.cells, plan.sender.lock);
        let receipt;
        try {
            if (height < plan.height) throw new Error("The node returned Stem state older than the review.");
            await update(latest => {
                if (!sameScope(book, latest)) throw new Error("The signing account or network changed. Review the payment again.");
                const inputs = plan.cells.map(cell => cell.point);
                const used = reserved(latest);
                if (inputs.some(point => used.has(point))) throw new Error("A funding Cell is reserved by an earlier payment.");
                const transaction = draft(sdk, profile, plan);
                try {
                    if (walletHex(transaction.id(walletBytes(profile.stem.network))) !== plan.hash) throw new Error("The reviewed Stem payment changed.");
                    const digest = context.signingDigest(transaction, 0, plan.sender.lock);
                    const seal = signStemDigest(seed(), book.account, plan.sender.owner, digest);
                    const signed = transaction.withSeal(0, seal);
                    try {
                        receipt = { genesis: profile.stem.genesis, network: profile.stem.network, account: book.account,
                            hash: plan.hash, recipient: plan.recipientAddress, senderAddress: plan.sender.address,
                            amount: String(plan.amount), fee: String(plan.fee), change: String(plan.change), inputs,
                            state: "signed", block: null, created: nowSeconds(), nextHeight: height + 1, transaction: walletHex(signed.encode()) };
                    } finally { signed.free(); }
                } finally { transaction.free(); }
                latest.stemReceipts.unshift(receipt);
            });
        } finally { context.free(); }
        await broadcast(rpc, receipt);
    });
}

export function checkStemPayment(book, hash, retry) {
    return navigator.locks.request("stem-wallet-stem-payment", async () => {
        const snapshot = await load();
        if (!sameScope(book, snapshot)) throw new Error("The signing account or network changed.");
        const receipt = stemReceipts(snapshot).find(item => item.hash === hash);
        if (!receipt) throw new Error("The stored Stem payment is unavailable.");
        if (receipt.state === "confirmed") return;
        const sdk = await stemSdk();
        const transaction = sdk.decodeTransaction(walletBytes(receipt.transaction));
        try {
            if (walletHex(transaction.id(walletBytes(book.profile.stem.network))) !== hash) throw new Error("The stored Stem payment changed.");
        } finally { transaction.free(); }
        const rpc = stemRpc(book.profile);
        const progress = await locateStemExecution(sdk, rpc, book.profile, receipt);
        await save(hash, receipt, progress);
        if (retry && progress.state !== "confirmed" && receipt.state === "signed") await broadcast(rpc, receipt);
    });
}
