import * as devices from "./devices.js";
import { parse, proposal, proposalLimit, relayOrigin } from "./protocol.js";
import { contractDocument, contractLimit } from "./contracts.js";
import { contractDate, contractError, contractLabel as t, contractLanguage } from "./contract-labels.js";
import { websiteOrigin } from "./website.js";
import { card, caption, detailOpener, element, field, heading, row, walletIcon } from "./dom.js";
import { walletPageMotion } from "./wallet-motion.js";
import * as contractTransfers from "./contract-transfers.js";
import { contractTransferDesk } from "./contract-transfer-ui.js";

const main = document.querySelector("#main");
const nav = document.querySelector("#nav");
document.documentElement.lang = contractLanguage;
const links = [["local", t("localWallet"), "wallet"], ["inbox", t("approvalInbox"), "tray"],
    ["devices", t("manageConnections"), "devices"]];
const relatedPages = {
    inbox: [["inbox", t("spaceApprovals")], ["contracts", t("title")]],
    devices: [["devices", t("pairedDevices")], ["websites", t("websiteConnections")]],
};
const sectionFor = destination => destination === "contracts" ? "inbox" : destination === "websites" ? "devices" : destination;
const currentTab = destination => navigation.get(sectionFor(destination)).tab;
nav.setAttribute("aria-label", t("walletTools"));
const navigation = new Map(links.map(([id, label, icon]) => {
    const glyph = walletIcon(icon);
    const tab = element("button", { type: "button", className: "wallet-nav-item", onclick: () => navigate(id) }, glyph, label);
    return [id, { tab, glyph, icon }];
}));
nav.replaceChildren(...Array.from(navigation.values(), ({ tab }) => tab));
const pageMotion = walletPageMotion(main);
const lastPage = sessionStorage.getItem("stem-wallet-page");
let view;
let page = lastPage && navigation.has(sectionFor(lastPage)) ? lastPage : "local";
let renderedPage;
let pageVisit = 0;
let renderedDetail = null;
let returnToList;
let wallet;
let walletLoad;
let current;
let error = "";
let notice = "";
let processing = false;
let refreshing = false;
let renderKey = "";

const date = value => new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" }).format(value * 1000);
const readable = value => value.replace(/\p{Bidi_Control}/gu, "\uFFFD");

function button(label, onclick, className = "", disabled = false, icon) {
    return element("button", { type: "button", className: icon ? `${className} has-glyph` : className,
        disabled: disabled || processing, onclick }, icon ? walletIcon(icon) : null, label);
}

function form(operation, ...children) {
    return element("form", { className: "stack", onsubmit: event => {
        event.preventDefault();
        void action(operation);
    } }, ...children);
}

function submit(label, icon) {
    return element("div", {}, element("button", { className: icon ? "primary has-glyph" : "primary",
        disabled: processing, type: "submit" }, icon ? walletIcon(icon) : null, label));
}

async function action(operation, success = "") {
    if (processing) return;
    processing = true;
    error = "";
    try {
        await operation();
        if (success) notice = success;
        await refresh(true);
    } catch (failure) {
        const message = failure.message || t("actionFailed");
        error = page === "contracts" ? contractError(message) : message;
    } finally {
        processing = false;
        draw(true);
    }
}

async function refresh(force = false) {
    if (refreshing && !force) return;
    refreshing = true;
    try {
        const [paired, oneTime] = await Promise.allSettled([devices.poll(view?.messages), contractTransfers.poll()]);
        if (oneTime.status === "fulfilled") transferDesk.setView(oneTime.value);
        else if (page === "contracts") error = contractError(oneTime.reason.message || t("transferSaveFailure"));
        if (paired.status === "rejected") throw paired.reason;
        view = paired.value;
        if (view.endedPeer) notice = t("pairingEnded").replace("{name}", () => view.endedPeer);
        if (current && (!view.book.peers.some(peer => peer.id === current.row.peer) ||
            current.row.message.expires <= Math.floor(Date.now() / 1000))) current = null;
        draw(force);
    } catch (failure) {
        error = failure.message || t("devicesFailed");
        draw(true);
    } finally { refreshing = false; }
}

function alert() {
    const message = error || (page === "contracts" && transferDesk.active ? contractError(transferDesk.status) : view?.status);
    if (message) {
        const node = element("p", { className: "error" }, contractError(message));
        node.setAttribute("role", "alert");
        return node;
    }
    if (notice) {
        const node = element("p", { className: "notice" }, notice);
        node.setAttribute("role", "status");
        return node;
    }
    return null;
}

function relayForm(alias) {
    const address = element("input", { type: "url", required: true, maxLength: 301, value: alias, autocomplete: "off" });
    return form(async () => {
        const origin = relayOrigin(address.value);
        const url = new URL(origin);
        const granted = await chrome.permissions.request({ origins: [`${url.protocol}//${url.hostname}/*`] });
        if (!granted) throw new Error(t("relayPermission"));
        await devices.setRelay(origin);
        if (alias && alias !== origin) {
            const prior = new URL(alias);
            if ((prior.protocol !== url.protocol || prior.hostname !== url.hostname) && !await contractTransfers.relayInUse(alias)) {
                await chrome.permissions.remove({ origins: [`${prior.protocol}//${prior.hostname}/*`] });
            }
        }
    }, field(t("transferRelay"), address), submit(t("saveRelay")));
}

function pendingPairing(pending) {
    const comparison = view.comparison;
    const cancel = pending.approved ? null : button(t("cancelPairing"), () => action(devices.cancel), "text");
    if (comparison) return card(t("confirmBoth"),
        element("p", { className: "code" }, comparison),
        caption(t("compareCodes")),
        pending.approved ? caption(t("waitingPhoneConfirm")) :
            row(button(t("codesMatch"), () => action(() => devices.confirm(comparison)), "primary", false, "check"), cancel));
    if (pending.role === "joiner") return card(t("waitingPhone"), caption(t("openOnPhone")), cancel);
    const code = element("textarea", { rows: 3, value: pending.code, readOnly: true, spellcheck: false });
    return card(t("pairPhone"), caption(t("enterOnPhone")),
        field(t("pairingCode"), code), row(button(t("copyPairingCode"), () => action(() => navigator.clipboard.writeText(pending.code), t("pairingCopied")), "", false, "copy"), cancel));
}

function pairedDevices(book) {
    return card(t("connectedDevices"), element("div", { className: "list" }, ...book.peers.map(peer => {
        const name = element("input", { maxLength: 40, value: peer.name, required: true });
        const rename = element("details", {}, element("summary", {}, t("rename")), form(
            () => devices.rename(peer.id, name.value.trim()), field(t("deviceName"), name), submit(t("saveName"))));
        const forget = element("details", {}, element("summary", {}, t("forget")), caption(t("removalHint")),
            button(t("forgetDevice"), () => action(() => devices.forget(peer.id), t("removedPairing")), "destructive", false, "trash"));
        return element("article", { className: "stack" }, element("strong", {}, peer.name), row(rename, forget));
    })));
}

function devicesPage() {
    const { book } = view;
    const pairing = book.pairing;
    const code = element("textarea", { rows: 2, required: true, maxLength: 230, spellcheck: false, autocomplete: "off" });
    const content = [heading(t("pairedDevices"), book.relay ? t("phoneConnections") : t("connectToExchange"))];
    if (!book.relay) {
        content.push(card(t("relaySection"), caption(t("sameRelayHint")), relayForm("")));
        return content;
    }
    if (pairing) content.push(pendingPairing(pairing));
    else {
        const join = form(() => devices.begin(code.value.trim()), field(t("codeFromPhone"), code), submit(t("joinDevice")));
        content.push(card(t("pair"), caption(t("createCodeHint")),
            row(button(t("createCode"), () => action(() => devices.begin()), "primary", false, "link-simple")), join));
    }
    if (book.peers.length) content.push(pairedDevices(book));
    const relay = element("details", {}, element("summary", {}, t("relaySection")), caption(book.relay),
        (!pairing && !book.peers.length && !book.closures.length) ? relayForm(book.relay) : null);
    content.push(element("section", { className: "card stack" }, relay));
    return content;
}

async function fileProposal(input) {
    const file = input.files.item(0);
    if (!file || file.size > proposalLimit) throw new Error(t("proposalTooLarge"));
    return proposal(parse(await file.text()));
}

const fileField = (required = true) => element("input", { type: "file", accept: "application/json,.json", required });
const transferDesk = contractTransferDesk({ button, action, form, submit, download, fileField, readContractFile,
    redraw: () => { error = notice = ""; draw(true); }, defaultRelay: () => view?.book.relay ?? "" });

function download(packet, filename = "stem-space-proposal.json") {
    const artifact = new Blob([JSON.stringify(packet)], { type: "application/json" });
    const url = URL.createObjectURL(artifact);
    const link = element("a", { href: url, download: filename });
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function showRequest(row) {
    return action(async () => {
        const packet = await devices.review(row);
        if (packet.kind === "contract" && page !== "contracts") navigate("contracts");
        if (packet.kind === "contract") notice = "";
        current = { row, packet };
    });
}

function requestPage() {
    const { row: item, packet: { proposal, reply } } = current;
    const peer = view.book.peers.find(peer => peer.id === item.peer);
    const existing = view.book.saved.some(saved => saved.peer === item.peer && saved.message.id === item.message.id);
    const file = fileField();
    return [
        row(button(t("backInbox"), () => { current = null; error = ""; draw(true); }, "text")),
        heading(readable(proposal.title), t(reply ? "approvalFrom" : "proposalFrom").replace("{name}", () => peer.name)),
        card(t("request"), element("dl", {},
            element("dt", {}, t("space")), element("dd", {}, readable(proposal.space.name)),
            element("dt", {}, t("network")), element("dd", {}, proposal.format === "stem-native-space-proposal-1" ? "Stem" : "CKB"),
            element("dt", {}, t("expires")), element("dd", {}, date(item.message.expires))),
        caption(t("reviewProposal")),
        row(button(t("downloadProposal"), () => download(proposal), "primary", false, "download-simple"),
            existing ? null : button(t("save"), () => action(() => devices.keep(item), t("savedNotice")), "", false, "archive"),
            button(existing ? t("remove") : t("dismiss"), () => action(async () => {
                await devices.dismiss(item);
                current = null;
            }), "text"))),
        reply ? null : card(t("returnApproval"), form(async () => {
            await devices.queue(peer.id, await fileProposal(file), item);
            current = null;
            notice = t("approvalQueued");
        }, field(t("approvalFile"), file), submit(t("sendApproval")))),
    ];
}

function inboxPage() {
    if (current) return requestPage();
    const { book } = view;
    const messages = view.messages.filter(item => item.kind !== "contract");
    const saved = book.saved.filter(item => item.kind !== "contract");
    const sent = book.sent.filter(item => item.kind !== "contract");
    const peerName = id => book.peers.find(peer => peer.id === id)?.name;
    const file = fileField();
    const peer = element("select", {}, ...book.peers.map(item => element("option", { value: item.id }, item.name)));
    const list = (rows, display) => element("div", { className: "list" }, ...rows.map(display));
    const messageRow = (item, label) => element("article", { className: "row spread" },
        element("div", {}, element("strong", {}, readable(label)), element("div", { className: "label" }, t("expires") + " " + date(item.message.expires))),
        detailOpener(item.message.id, button(t("open"), () => showRequest(item), "", false, "clipboard-text")));
    return [
        heading(t("approvalInbox"), t("exchangeHint")),
        card(t("paired"), messages.length ? list(messages, item => messageRow(item, peerName(item.peer))) : caption(t("noRequests"))),
        saved.length ? card(t("saved"), list(saved, item => messageRow(item, item.title))) : null,
        book.peers.length ? card(t("sendProposal"), form(async () => {
            await devices.queue(peer.value, await fileProposal(file));
        }, field(t("device"), peer), field(t("proposalFile"), file), submit(t("submitProposal")))) :
            card(t("pair"), button(t("openDevices"), () => navigate("devices"), "primary")),
        sent.length ? card(t("sent"), list(sent, item => element("article", { className: "row spread" },
            element("div", {}, element("strong", {}, readable(item.title)), element("div", { className: "label" }, peerName(item.peer))),
            element("span", { className: "eyebrow" }, item.delivered ? t("delivered") : t("queued"))))) : null,
    ];
}

async function readContractFile(input) {
    const file = input.files.item(0);
    if (!file || file.size > contractLimit) throw new Error(t("requestTooLarge"));
    return parse(await file.text());
}

function contractDetail() {
    const { row: item, packet: { contract, matched } } = current;
    const peer = view.book.peers.find(peer => peer.id === item.peer);
    const request = contract.document.request;
    const result = contract.result;
    const existing = view.book.saved.some(saved => saved.peer === item.peer && saved.message.id === item.message.id);
    const file = fileField();
    const fact = (label, value) => [element("dt", {}, label), element("dd", {}, value)];
    return [
        row(button(t("back"), () => { current = null; error = notice = ""; draw(true); }, "text")),
        heading(readable(request.title ?? t("incoming")), t("from") + " " + peer.name),
        card(t(result ? "signatures" : "incoming"), element("dl", {},
            ...fact(t("network"), request.chain === "stem" ? "Stem" : "CKB"),
            ...fact(t("expires"), contractDate(item.message.expires)),
            ...(result ? fact(t("txid"), result.txId) : contract.document.signer ? fact(t("requestedSigner"), contract.document.signer) : [])),
        matched ? caption(t("resultMatches")) : null,
        caption(t(result ? "verifyInWallet" : "reviewInWallet")),
        row(result ? button(t("downloadSignatures"), () => download(result, "stem-contract-signatures.json"), "primary", false, "download-simple") : null,
            button(t("downloadRequest"), () => download(contract.document, "stem-contract-request.json"), result ? "" : "primary", false, "download-simple"),
            button(t(result ? "transferSend" : "transferReturn"), () => transferDesk.send(contract), "", false, "arrow-up-right"),
            existing ? null : button(t("save"), () => action(() => devices.keep(item), t("savedNotice")), "", false, "archive"),
            button(t(existing ? "remove" : "dismiss"), () => action(async () => {
                await devices.dismiss(item);
                current = null;
            }), "text"))),
        result ? null : card(t("returnSignatures"), form(async () => {
            await devices.queueContract(peer.id, contract.document, await readContractFile(file), item);
            current = null;
            notice = t("queuedNotice");
        }, field(t("signatureFile"), file), submit(t("sendSignatures")))),
    ];
}

function contractsPage() {
    if (transferDesk.active) return transferDesk.page();
    if (current) return contractDetail();
    const { book } = view;
    const incoming = view.messages.filter(item => item.kind === "contract");
    const saved = book.saved.filter(item => item.kind === "contract");
    const sent = book.sent.filter(item => item.kind === "contract");
    const peerName = item => book.peers.find(peer => peer.id === item.peer)?.name ?? "";
    const request = fileField();
    const signatures = fileField(false);
    const peer = element("select", {}, ...book.peers.map(item => element("option", { value: item.id }, item.name)));
    const contractRow = item => element("article", { className: "row spread" },
        element("div", {}, element("strong", {}, readable(item.title ?? t(item.result ? "signatures" : "incoming"))),
            element("div", { className: "label" }, t(item.result ? "signatures" : "incoming") + " · " + t("from") + " " + peerName(item)),
            element("div", { className: "label" }, t("expires") + " " + contractDate(item.message.expires))),
        row(detailOpener(item.message.id, button(t("open"), () => showRequest(item), "", false, "clipboard-text")),
            button(t("dismiss"), () => action(() => devices.dismiss(item)), "text")));
    const list = (rows, display) => element("div", { className: "list" }, ...rows.map(display));
    return [
        heading(t("title")),
        transferDesk.actions(),
        card(t("paired"), incoming.length ? list(incoming, contractRow) : caption(t("empty"))),
        ...transferDesk.lists(),
        saved.length ? card(t("saved"), list(saved, contractRow)) : null,
        book.peers.length ? card(t("send"), form(async () => {
            const document = contractDocument(await readContractFile(request));
            const result = signatures.files.length ? await readContractFile(signatures) : null;
            await devices.queueContract(peer.value, document, result);
            notice = t("queuedNotice");
        }, field(t("device"), peer), field(t("requestFile"), request), field(t("optionalSignatureFile"), signatures), submit(t("sendRequest")))) :
            card(t("pair"), button(t("openDevices"), () => navigate("devices"), "primary")),
        sent.length ? card(t("sent"), list(sent, item => element("article", { className: "row spread" },
            element("div", {}, element("strong", {}, readable(item.title ?? t(item.result ? "signatures" : "incoming"))),
                element("div", { className: "label" }, peerName(item))),
            element("span", { className: "eyebrow" }, t(item.delivered ? "delivered" : "queued"))))) : null,
    ];
}

function websitesPage() {
    const { book } = view;
    const address = element("input", { type: "url", required: true, maxLength: 4096, autocomplete: "off" });
    const phone = element("select", {}, ...book.peers.map(peer => element("option", { value: peer.id }, peer.name)));
    return [
        heading(t("websiteConnections"), t("chooseWebsites")),
        book.peers.length ? card(t("allowSiteForm"), form(async () => {
            await devices.allowWebsite(websiteOrigin(address.value), phone.value);
        }, field(t("siteAddress"), address), field(t("pairedWallet"), phone), submit(t("allowSite")))) :
            card(t("pair"), button(t("openDevices"), () => navigate("devices"), "primary")),
        book.websites.length ? card(t("allowedSites"), element("div", { className: "list" }, ...book.websites.map(site =>
            element("article", { className: "row spread" },
                element("div", {}, element("strong", {}, site.origin),
                    element("div", { className: "label" }, book.peers.find(peer => peer.id === site.peer)?.name)),
                element("details", {}, element("summary", {}, t("removeSite")), caption(t("confirmRemoval")),
                    button(t("removeSite"), () => action(() => devices.removeWebsite(site.origin), t("removedSite")),
                        "destructive", false, "link-break")))))) : null,
        element("details", { className: "card" }, element("summary", {}, t("developerDetails")),
            field(t("extensionId"), element("input", { readOnly: true, value: chrome.runtime.id }))),
    ];
}

function navigate(destination) {
    if (destination === page) return;
    const focusFollows = main.contains(document.activeElement);
    if (page === "local") wallet?.hide();
    page = destination;
    sessionStorage.setItem("stem-wallet-page", page);
    current = null;
    transferDesk.close();
    error = notice = "";
    draw(true);
    if (focusFollows) {
        const target = main.querySelector('[data-wallet-subpage][aria-current="page"]') ?? currentTab(destination);
        target.focus({ preventScroll: true });
    }
}

function draw(force = false) {
    const pageChanged = renderedPage !== page;
    if (pageChanged) {
        renderedPage = page;
        const visit = ++pageVisit;
        renderedDetail = null;
        returnToList = null;
        pageMotion.settle();
        for (const [id, { tab, glyph, icon }] of navigation) {
            const current = sectionFor(page) === id;
            if (current) tab.setAttribute("aria-current", "page");
            else tab.removeAttribute("aria-current");
            glyph.style.setProperty("--glyph", `url("icons/${icon}${current ? "-fill" : ""}.svg")`);
        }
        if (page === "local") {
            main.replaceChildren(caption(t("openingWallet")));
            walletLoad ??= import("./local-wallet.js").then(module => module.localWallet(main));
            walletLoad.then(local => {
                if (pageVisit !== visit) return;
                wallet = local;
                return wallet.show();
            }).catch(() => {
                if (pageVisit === visit) main.replaceChildren(heading(t("localWallet")),
                    caption(t("installExtension")));
            });
        } else if (!view) main.replaceChildren(caption(t("loadingDevices")));
    }
    if (page === "local") return;
    if (!view) {
        if (error) main.replaceChildren(alert());
        return;
    }
    if (!force && (processing || document.activeElement?.matches("input, textarea, select") ||
        [...main.querySelectorAll('input[type="file"]')].some(input => input.files.length) || main.querySelector("details[open]"))) return;
    const { book, comparison, messages, status } = view;
    const key = JSON.stringify([book.relay, book.pairing?.code, book.pairing?.approved, comparison,
        book.peers.map(peer => [peer.id, peer.name]), book.closures.length,
        book.websites,
        book.saved.map(item => item.message.id), book.sent.map(item => [item.message.id, item.delivered]),
        messages, status, page, current?.row, page === "contracts" ? transferDesk.renderState : null, error, notice, processing]);
    if (!force && key === renderKey) return;
    renderKey = key;
    const content = page === "inbox" ? inboxPage() : page === "contracts" ? contractsPage() :
        page === "devices" ? devicesPage() : websitesPage();
    content.splice(1, 0, alert());
    const detail = (page === "contracts" ? transferDesk.detailKey : null) ?? current?.row.message.id ?? null;
    if (detail != null && renderedDetail == null && !pageChanged) {
        const opener = document.activeElement;
        returnToList = { x: scrollX, y: scrollY, key: opener?.matches(":focus-visible") ? opener.dataset.detailOpener : null };
    }
    const related = relatedPages[sectionFor(page)];
    const subnavigation = related && !detail && !transferDesk.active ? element("nav", { className: "wallet-subnav" },
        ...related.map(([destination, label]) => {
            const button = element("button", { type: "button", onclick: () => navigate(destination) }, label);
            button.dataset.walletSubpage = destination;
            if (page === destination) button.setAttribute("aria-current", "page");
            return button;
        })) : null;
    if (subnavigation) subnavigation.setAttribute("aria-label", currentTab(page).textContent);
    main.replaceChildren(...[subnavigation, ...content].filter(Boolean));
    if (detail !== renderedDetail) {
        renderedDetail = detail;
        if (detail != null) pageMotion.enterDetail();
        else {
            pageMotion.settle();
            if (returnToList) {
                const { x, y, key } = returnToList;
                returnToList = null;
                window.scrollTo(x, y);
                if (key) {
                    const opener = main.querySelector(`[data-detail-opener="${CSS.escape(key)}"]`);
                    (opener ?? currentTab(page)).focus({ preventScroll: true });
                }
            }
        }
    }
}

draw();
void refresh();
setInterval(() => void refresh(), 2500);
