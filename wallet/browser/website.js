import { queueWebsite, releaseWebsiteTicket, websiteStatus } from "./devices.js";

const transport = "stem-wallet-browser/1";
const methods = new Set(["getCapabilities", "getNetwork", "connect", "accounts", "submitPayment", "submitSpaceApproval",
    "getCommunity", "submitGovernanceAction", "submitTransaction", "submitMessage", "getFundingCells",
    "requests", "request", "cancelRequest", "disconnect"]);
const record = value => value && typeof value === "object" && !Array.isArray(value);
const idFormat = /^[A-Za-z0-9_@.-]{1,64}$/;

export function websiteOrigin(input) {
    const url = URL.parse(input.trim());
    if (url?.protocol !== "https:" || url.username || url.password || url.hostname.endsWith(".") || url.origin.length > 301) {
        throw new Error("Enter a valid HTTPS website address.");
    }
    return url.origin;
}

function senderOrigin(sender) {
    if (sender.id || !sender.tab || sender.frameId !== 0 || typeof sender.url !== "string" ||
        typeof sender.origin !== "string") throw new Error("Open the website directly in Chrome.");
    const origin = websiteOrigin(sender.url);
    if (sender.origin !== origin) throw new Error("The website origin is unavailable.");
    return origin;
}

export async function receiveWebsite(message, sender) {
    if (!record(message) || message.protocol !== transport) throw new Error("Unknown wallet browser protocol.");
    const origin = senderOrigin(sender);
    if (message.action === "submit") {
        const call = message.call;
        if (!record(call) || typeof call.id !== "string" || !idFormat.test(call.id) || !methods.has(call.method) ||
            (call.params !== undefined && !record(call.params)) || Object.keys(call).some(key => !["id", "method", "params"].includes(key))) {
            throw new Error("Send a valid wallet request.");
        }
        if (new TextEncoder().encode(JSON.stringify(call)).length > 512 * 1024) throw new Error("Wallet request is too large.");
        return queueWebsite(origin, { id: call.id, method: call.method, params: call.params ?? {} });
    }
    if (typeof message.id !== "string" || !idFormat.test(message.id)) throw new Error("Use the exact website request ID.");
    if (message.action === "status") return websiteStatus(origin, message.id);
    if (message.action === "release") return releaseWebsiteTicket(origin, message.id);
    throw new Error("Unknown wallet browser action.");
}
