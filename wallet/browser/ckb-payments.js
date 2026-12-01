import { ckbAccountLock, ckbLockAddress, ckbPaymentTemplate, ckbRawHash, chooseCkbCells, nowSeconds, outPointKey,
    parseCkbAddress, readCkbAmount, signCkbPayment } from "./wallet-crypto.js";
import { ckbReceiptState, ckbRpc, indexedCkbCells, requireCkbGenesis, verifyCkbInputs } from "./ckb-rpc.js";
import { load, update } from "./local-store.js";
import { allowWalletRpc } from "./rpc.js";

const sameScope = (left, right) => left.account === right.account &&
    JSON.stringify(left.profile) === JSON.stringify(right.profile);

const receiptsOnNetwork = book => book.ckbReceipts.filter(receipt => receipt.genesis === book.profile.ckb.genesis);
const reservedCells = book => new Set(receiptsOnNetwork(book).flatMap(receipt =>
    receipt.transaction.inputs.map(input => outPointKey(input.previous_output))));

export function accountReceipts(book) {
    return receiptsOnNetwork(book).filter(receipt => receipt.account === book.account);
}

export const allowCkbAccess = profile => allowWalletRpc(profile.ckb.rpc, "CKB");

export async function ckbBalance(book, seed) {
    const snapshot = await load();
    if (!sameScope(snapshot, book)) throw new Error("The signing account or network changed.");
    const sender = ckbAccountLock(seed(), book.account);
    const { height, cells } = await indexedCkbCells(ckbRpc(book.profile), book.profile, sender, reservedCells(snapshot));
    return { total: cells.reduce((sum, cell) => sum + cell.capacity, 0n), height };
}

export async function reviewCkbPayment(book, seed, address, amountText, feeText) {
    const amount = readCkbAmount(amountText);
    const fee = readCkbAmount(feeText);
    const recipient = parseCkbAddress(book.profile, address);
    const recipientAddress = ckbLockAddress(book.profile, recipient);
    const snapshot = await load();
    if (!sameScope(snapshot, book)) throw new Error("The signing account or network changed.");
    const sender = ckbAccountLock(seed(), book.account);
    const rpc = ckbRpc(book.profile);
    const { cells } = await indexedCkbCells(rpc, book.profile, sender, reservedCells(snapshot));
    const selected = chooseCkbCells(cells, sender, recipient, amount, fee);
    await verifyCkbInputs(rpc, book.profile, selected, sender);
    const { hash, change } = ckbPaymentTemplate(book.profile.ckb.secp_dep, selected, sender, recipient, amount, fee);
    return { cells: selected, hash, change, recipient, recipientAddress, sender, amount, fee };
}

function saveState(hash, state) {
    return update(draft => {
        const payment = draft.ckbReceipts.find(receipt => receipt.hash === hash && receipt.genesis === state.genesis);
        if (!payment) throw new Error("The stored CKB payment is unavailable.");
        payment.state = state.state;
        payment.block = state.block;
    });
}

async function broadcast(rpc, receipt) {
    const hash = await rpc("send_transaction", receipt.transaction, "passthrough");
    if (hash !== receipt.hash) throw new Error("The node returned an unexpected transaction ID.");
    await saveState(hash, { genesis: receipt.genesis, state: "submitted", block: null });
}

export function submitCkbPayment(book, seed, plan) {
    return navigator.locks.request("stem-wallet-ckb-payment", async () => {
        const snapshot = await load();
        if (!sameScope(snapshot, book)) throw new Error("The signing account or network changed. Review the payment again.");
        const rpc = ckbRpc(book.profile);
        await verifyCkbInputs(rpc, book.profile, plan.cells, plan.sender);
        let receipt;
        await update(draft => {
            if (!sameScope(draft, book)) throw new Error("The signing account or network changed. Review the payment again.");
            const reserved = reservedCells(draft);
            if (plan.cells.some(cell => reserved.has(outPointKey(cell.point)))) {
                throw new Error("A funding Cell is reserved by an earlier payment. Review the payment again.");
            }
            const transaction = signCkbPayment(plan, book.profile, seed(), book.account);
            receipt = { genesis: book.profile.ckb.genesis, account: book.account, hash: plan.hash,
                recipient: plan.recipientAddress, amount: String(plan.amount), fee: String(plan.fee), change: String(plan.change),
                state: "signed", block: null, created: nowSeconds(), transaction };
            draft.ckbReceipts.unshift(receipt);
        });
        await broadcast(rpc, receipt);
    });
}

export function checkCkbPayment(book, hash, retry) {
    return navigator.locks.request("stem-wallet-ckb-payment", async () => {
        const snapshot = await load();
        if (!sameScope(snapshot, book)) throw new Error("The signing account or network changed.");
        const receipt = accountReceipts(snapshot).find(item => item.hash === hash);
        if (!receipt || ckbRawHash(receipt.transaction) !== hash) throw new Error("The stored CKB payment is unavailable.");
        const rpc = ckbRpc(book.profile);
        await requireCkbGenesis(rpc, book.profile);
        const status = await ckbReceiptState(rpc, receipt);
        await saveState(hash, { genesis: receipt.genesis, ...status });
        if (retry && ["signed", "rejected"].includes(status.state)) await broadcast(rpc, receipt);
    });
}
