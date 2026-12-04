import { walletRpcUrl } from "./wallet-crypto.js";

let requestId = 0;

async function payload(response, limit, network) {
    const reader = response.body.getReader();
    const decoder = new TextDecoder("utf-8", { fatal: true });
    let size = 0;
    let text = "";
    try {
        for (;;) {
            const { value, done } = await reader.read();
            if (done) break;
            size += value.length;
            if (size > limit) throw new Error(`The ${network} response is too large.`);
            text += decoder.decode(value, { stream: true });
        }
        return JSON.parse(text + decoder.decode());
    } finally { await reader.cancel().catch(() => {}); }
}

export function walletRpc(endpoint, network, limit = 4 * 1024 * 1024) {
    const url = walletRpcUrl(endpoint, network).href;
    return async (method, ...params) => {
        const id = ++requestId;
        const reply = await fetch(url, { method: "POST", headers: { "content-type": "application/json" },
            body: JSON.stringify({ id, jsonrpc: "2.0", method, params }), signal: AbortSignal.timeout(12_000),
            cache: "no-store", credentials: "omit", redirect: "error", referrerPolicy: "no-referrer" })
            .catch(() => { throw new Error(`Cannot reach the configured ${network} node.`); });
        if (!reply.ok) throw new Error(`${network} node returned HTTP ${reply.status}.`);
        const value = await payload(reply, limit, network);
        if (value?.id !== id || value.jsonrpc !== "2.0") throw new Error(`Invalid ${network} response.`);
        if (value.error) {
            const code = Number(value.error.code);
            const failure = new Error(`${network} node rejected ${method} (${code || "RPC error"}).`);
            failure.code = code;
            throw failure;
        }
        if (!Object.hasOwn(value, "result")) throw new Error(`Missing ${network} result.`);
        return value.result;
    };
}

function walletRpcPermission(endpoint, network) {
    const url = walletRpcUrl(endpoint, network);
    return { origins: [`${url.protocol}//${url.hostname}/*`] };
}

export function hasWalletRpcAccess(endpoint, network) {
    return chrome.permissions.contains(walletRpcPermission(endpoint, network));
}

export async function allowWalletRpc(endpoint, network) {
    await allowWalletNetworks([[endpoint, network]], network);
}

export async function allowWalletNetworks(endpoints, network) {
    const origins = [...new Set(endpoints.flatMap(([endpoint, name]) => walletRpcPermission(endpoint, name).origins))];
    const permission = { origins };
    if (!await chrome.permissions.request(permission)) throw new Error(`Allow access to the ${network} node to continue.`);
}
