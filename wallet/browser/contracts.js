import { messageLifetime, now } from "./protocol.js";

export const peerContractFormat = "stem-peer-contract-1";
export const contractFileFormat = "stem-wallet-contract-request-v1";
export const contractResultFormat = "stem-wallet-contract/1";
export const contractLimit = 512 * 1024;
const hash = /^0x[0-9a-f]{64}$/;
const wire = /^0x(?:[0-9a-f]{2})+$/;
const text = new TextEncoder();

function fields(value, required, optional = []) {
    return value !== null && typeof value === "object" && !Array.isArray(value) &&
        required.every(key => Object.hasOwn(value, key)) && Object.keys(value).every(key => required.includes(key) || optional.includes(key));
}

function size(value) {
    return text.encode(JSON.stringify(value)).length;
}

function transaction(value, chain) {
    if (chain === "stem") return typeof value === "string" && value.length <= 240 * 1024 * 2 + 2 && wire.test(value);
    const vectors = ["cell_deps", "header_deps", "inputs", "outputs", "outputs_data", "witnesses"];
    return fields(value, ["version", ...vectors]) && typeof value.version === "string" &&
        vectors.every(key => Array.isArray(value[key])) && value.inputs.length > 0 && value.outputs.length > 0 &&
        value.outputs.length === value.outputs_data.length;
}

export function contractDocument(value) {
    const request = value?.request;
    if (!fields(value, ["format", "request"], ["signer"]) || value.format !== contractFileFormat ||
        !fields(request, ["chain", "genesis", "transaction"], ["title", "expiresAt", "headers"]) ||
        !["ckb", "stem"].includes(request.chain) || typeof request.genesis !== "string" || !hash.test(request.genesis) ||
        !transaction(request.transaction, request.chain) ||
        (Object.hasOwn(request, "title") && (typeof request.title !== "string" || !request.title.length ||
            request.title !== request.title.trim() || request.title.length > 96 || /[\p{Cc}\p{Cf}]/u.test(request.title))) ||
        (Object.hasOwn(request, "expiresAt") && (!Number.isSafeInteger(request.expiresAt) || request.expiresAt <= 0)) ||
        (Object.hasOwn(request, "headers") && (request.chain !== "stem" || !Array.isArray(request.headers) || request.headers.length > 8 ||
            !request.headers.every(header => fields(header, ["hash", "height"]) && typeof header.hash === "string" && hash.test(header.hash) &&
                Number.isSafeInteger(header.height) && header.height > 0))) ||
        (Object.hasOwn(value, "signer") && (typeof value.signer !== "string" || !/^[a-z0-9]{1,1024}$/.test(value.signer))) ||
        size(value) > contractLimit) throw new Error("Choose a valid StemKey contract request file.");
    return value;
}

export function contractResult(value, request) {
    if (!fields(value, ["protocol", "chain", "genesis", "txId", "transaction", "signedGroup", "broadcast"], ["signedGroups"]) ||
        value.protocol !== contractResultFormat || value.chain !== request.chain || value.genesis !== request.genesis ||
        typeof value.txId !== "string" || !hash.test(value.txId) || value.broadcast !== false ||
        !Number.isSafeInteger(value.signedGroup) || value.signedGroup < 0 ||
        (Object.hasOwn(value, "signedGroups") && (!Array.isArray(value.signedGroups) || !value.signedGroups.includes(value.signedGroup) ||
            !value.signedGroups.every((group, index) => Number.isSafeInteger(group) && group >= 0 &&
                (index === 0 || group > value.signedGroups[index - 1])))) ||
        !transaction(value.transaction, request.chain) || size(value) > contractLimit) {
        throw new Error("Choose a signature file for this contract and network.");
    }
    return value;
}

export function contractEnvelope(value, message, { allowExpired = false } = {}) {
    if (!fields(value, ["format", "document", "expires"], ["result"]) || value.format !== peerContractFormat ||
        !Number.isSafeInteger(value.expires) || value.expires <= 0 || value.expires > now() + 604_800) {
        throw new Error("Invalid contract request expiry or format.");
    }
    const document = contractDocument(value.document);
    if ((Object.hasOwn(document.request, "expiresAt") && document.request.expiresAt !== value.expires) ||
        (!Object.hasOwn(value, "result") && ((!allowExpired && value.expires <= now()) || (message && message.expires > value.expires)))) {
        throw new Error("Invalid contract request expiry or format.");
    }
    if (Object.hasOwn(value, "result")) contractResult(value.result, document.request);
    return value;
}

export function prepareContract(document, result, boundExpiry) {
    contractDocument(document);
    const expires = boundExpiry ?? document.request.expiresAt ?? now() + messageLifetime;
    return contractEnvelope({ format: peerContractFormat, document, expires, ...(result == null ? {} : { result }) });
}

export async function matchContractResult(envelope) {
    if (envelope.result?.chain !== "ckb") return;
    const { ckbRawHash } = await import("./wallet-crypto.js");
    const { transaction, txId } = envelope.result;
    if (ckbRawHash(envelope.document.request.transaction) !== txId || ckbRawHash(transaction) !== txId) {
        throw new Error("The signature file changes the transaction or its ID.");
    }
}
