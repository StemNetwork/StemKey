import { ckbHashPattern, ckbOutPoint, ckbRawHash, matureCkbCellbase, outPointKey, plainCkbCell, readCkbNumber,
    rpcNumber } from "./wallet-crypto.js";
import { walletRpc } from "./rpc.js";

const zeroHash = "0x" + "0".repeat(64);
export const ckbRpc = profile => walletRpc(profile.ckb.rpc, "CKB");

export async function requireCkbGenesis(rpc, profile) {
    if (await rpc("get_block_hash", "0x0") !== profile.ckb.genesis) throw new Error("The node does not match the CKB genesis in this profile.");
}

async function canonical(rpc, hash, number) {
    if (!ckbHashPattern.test(hash) || await rpc("get_block_hash", rpcNumber(readCkbNumber(number))) !== hash) {
        throw new Error("The CKB chain changed. Refresh and review again.");
    }
}

async function maturityFor(rpc, profile) {
    const [tip, consensus] = await Promise.all([rpc("get_tip_header"), rpc("get_consensus")]);
    if (!tip?.epoch || consensus?.genesis_hash !== profile.ckb.genesis) throw new Error("Unable to determine CKB Cell maturity.");
    return { tip: tip.epoch, maturity: consensus.cellbase_maturity };
}

export async function indexedCkbCells(rpc, profile, lock, reserved) {
    await requireCkbGenesis(rpc, profile);
    const checkpoint = await rpc("get_indexer_tip");
    if (!checkpoint) throw new Error("The CKB indexer is catching up.");
    await canonical(rpc, checkpoint.block_hash, checkpoint.block_number);
    const search = { script: lock, script_type: "lock", script_search_mode: "exact", with_data: true,
        filter: { script_len_range: ["0x0", "0x1"], output_data_len_range: ["0x0", "0x1"],
            block_range: ["0x0", rpcNumber(readCkbNumber(checkpoint.block_number) + 1n)] } };
    const cells = [];
    const seen = new Set();
    let cursor;
    for (let page = 0; page <= 32; page++) {
        const response = await rpc("get_cells", search, "asc", "0x80", ...(cursor ? [cursor] : []));
        if (!Array.isArray(response?.objects) || response.objects.length > 128) throw new Error("Invalid CKB index page.");
        if (page === 32 && response.objects.length > 0) throw new Error("This account has more than 4,096 plain CKB Cells.");
        for (const row of response.objects) {
            const point = ckbOutPoint(row.out_point);
            const key = outPointKey(point);
            if (seen.has(key)) throw new Error("The indexer returned a repeated CKB Cell.");
            seen.add(key);
            const height = readCkbNumber(row.block_number);
            if (height > readCkbNumber(checkpoint.block_number)) throw new Error("The indexer returned a Cell beyond the checkpoint.");
            if (!reserved.has(key) && plainCkbCell(row.output, row.output_data, lock)) {
                cells.push({ point, capacity: readCkbNumber(row.output.capacity), height, cellbase: readCkbNumber(row.tx_index) === 0n });
            }
        }
        if (response.objects.length < 128) break;
        if (typeof response.last_cursor !== "string" || !response.last_cursor || response.last_cursor === cursor) {
            throw new Error("The CKB indexer did not advance.");
        }
        cursor = response.last_cursor;
    }
    const origins = [...new Set(cells.filter(cell => cell.cellbase && cell.height > 0n).map(cell => cell.height))]
        .sort((a, b) => a === b ? 0 : a < b ? -1 : 1);
    let firstImmature;
    if (origins.length) {
        const { tip, maturity } = await maturityFor(rpc, profile);
        let start = 0;
        let end = origins.length;
        while (start < end) {
            const middle = Math.floor((start + end) / 2);
            const header = await rpc("get_header_by_number", rpcNumber(origins[middle]));
            if (!header) throw new Error("Unable to locate the funding Cell's block.");
            if (matureCkbCellbase(tip, header.epoch, maturity)) start = middle + 1;
            else end = middle;
        }
        firstImmature = origins[start];
    }
    const final = await rpc("get_indexer_tip");
    if (final?.block_hash !== checkpoint.block_hash) throw new Error("The CKB index advanced. Refresh and try again.");
    await canonical(rpc, checkpoint.block_hash, checkpoint.block_number);
    return { height: readCkbNumber(checkpoint.block_number), cells: cells.filter(cell => !cell.cellbase || firstImmature === undefined ||
        cell.height < firstImmature) };
}

export async function verifyCkbInputs(rpc, profile, selected, lock) {
    await requireCkbGenesis(rpc, profile);
    const origins = new Map();
    let maturity;
    const origin = hash => {
        if (!origins.has(hash)) origins.set(hash, (async () => {
            const row = await rpc("get_transaction", hash, "0x2");
            const status = row?.tx_status;
            if (status?.status !== "committed" || !row.transaction || ckbRawHash(row.transaction) !== hash) {
                throw new Error("Unable to authenticate the funding Cell's original transaction.");
            }
            const header = await rpc("get_header", status.block_hash);
            if (!header || header.hash !== status.block_hash) throw new Error("The funding Cell's block is unavailable.");
            await canonical(rpc, header.hash, header.number);
            const first = row.transaction.inputs[0]?.previous_output;
            if (header.number !== "0x0" && first?.tx_hash === zeroHash && first.index === "0xffffffff") {
                maturity ??= maturityFor(rpc, profile);
                const { tip, maturity: wait } = await maturity;
                if (!matureCkbCellbase(tip, header.epoch, wait)) throw new Error("A funding Cell is still maturing.");
            }
            return row.transaction;
        })());
        return origins.get(hash);
    };
    for (let offset = 0; offset < selected.length; offset += 4) {
        await Promise.all(selected.slice(offset, offset + 4).map(async cell => {
            const [source, live] = await Promise.all([origin(cell.point.tx_hash), rpc("get_live_cell", cell.point, true, true)]);
            const index = Number(readCkbNumber(cell.point.index, 0xffffffffn));
            const original = source.outputs[index];
            const output = live?.cell?.output;
            if (live?.status !== "live" || !plainCkbCell(output, live.cell.data?.content, lock) ||
                !plainCkbCell(original, source.outputs_data[index], lock) || readCkbNumber(original.capacity) !== cell.capacity ||
                readCkbNumber(output.capacity) !== cell.capacity) throw new Error("A reviewed funding Cell changed or was spent. Review the payment again.");
        }));
    }
}

export async function ckbReceiptState(rpc, receipt) {
    const value = await rpc("get_transaction", receipt.hash, "0x2");
    const status = value?.tx_status;
    if (status?.status === "committed") {
        if (!value.transaction || ckbRawHash(value.transaction) !== receipt.hash) throw new Error("The node returned a different CKB transaction.");
        const header = await rpc("get_header", status.block_hash);
        if (!header || header.hash !== status.block_hash) throw new Error("The confirmation block is unavailable.");
        await canonical(rpc, header.hash, header.number);
        return { state: "confirmed", block: header.number };
    }
    if (["pending", "proposed"].includes(status?.status)) return { state: "submitted", block: null };
    if (status?.status === "rejected") return { state: "rejected", block: null };
    return { state: "signed", block: null };
}
