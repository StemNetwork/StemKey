import * as transfers from "./contract-transfers.js";
import { contractDate, contractLabel as t } from "./contract-labels.js";
import { card, caption, detailOpener, element, field, heading, row } from "./dom.js";
import qrcode from "./transfer-qr.js";

function qrImage(code) {
    const qr = qrcode(0, "M");
    qr.addData(code);
    qr.make();
    const modules = qr.getModuleCount();
    const pixels = 5;
    const quiet = 4;
    const size = (modules + 2 * quiet) * pixels;
    const canvas = element("canvas", { className: "transfer-qr", width: size, height: size });
    canvas.setAttribute("role", "img");
    canvas.setAttribute("aria-label", t("transferQr"));
    const drawing = canvas.getContext("2d");
    drawing.fillStyle = "#fff";
    drawing.fillRect(0, 0, size, size);
    drawing.fillStyle = "#000";
    for (let y = 0; y < modules; y++) {
        for (let x = 0; x < modules; x++) {
            if (qr.isDark(y, x)) drawing.fillRect((x + quiet) * pixels, (y + quiet) * pixels, pixels, pixels);
        }
    }
    return canvas;
}

function labelFor(row) {
    return (row.title ?? t(row.result ? "signatures" : "incoming")).replace(/\p{Bidi_Control}/gu, "\uFFFD");
}

function statusFor(row, time) {
    if (row.received) return t("transferReceived");
    if (row.uploaded && row.receiptUntil <= time) return t("transferUnconfirmed");
    if (row.until <= time) return t(row.uploaded ? "transferExpiredReceipt" : "transferExpired");
    return t(row.uploaded ? "transferUploaded" : "transferQueued");
}

export function contractTransferDesk({ button, action, form, submit, download, fileField, readContractFile, redraw, defaultRelay }) {
    let mode = null;
    let view = { inbox: null, saved: [], sent: [], status: "", time: 0 };
    let review;
    let activeSent;
    let fields;

    function show(next) {
        mode = next;
        redraw();
    }

    const input = (properties = {}) => element("input", { required: true, autocomplete: "off", ...properties });
    const relayField = () => input({ type: "url", value: defaultRelay(), maxLength: 301 });

    function receive() {
        fields = { relay: relayField() };
        show("receive");
    }

    function send(packet) {
        fields = { packet, relay: relayField(), code: input({ type: "text", maxLength: 103, spellcheck: false }),
            request: packet ? null : fileField(), signature: packet?.result ? null : fileField(Boolean(packet)) };
        show("send");
    }

    function openSaved(id) {
        void action(async () => {
            review = await transfers.readSaved(id);
            show("saved");
        });
    }

    function close() {
        mode = null;
        review = fields = activeSent = undefined;
    }

    function back() {
        const parent = mode === "review" ? "receive" : null;
        if (parent) {
            review = undefined;
            show(parent);
        } else {
            close();
            redraw();
        }
    }

    const backlink = () => button(t("back"), back, "text");

    function receivePage() {
        const inbox = view.inbox;
        const title = heading(t("transferReceive"));
        if (!inbox) return [title, backlink(), caption(t("transferReceiveHelp")), form(async () => {
            const relay = await transfers.allowRelay(fields.relay.value);
            await transfers.createCode(relay);
        }, field(t("transferRelay"), fields.relay), submit(t("transferCreate"), "qr-code"))];
        const check = async () => {
            const found = await transfers.checkTransfer();
            if (found) {
                review = found;
                show("review");
            } else fields.waiting = true;
        };
        const actions = row(button(t(inbox.ready ? "transferReview" : "transferCheck"), () => action(check), "primary", false,
            inbox.ready ? "clipboard-text" : "arrows-clockwise"),
            button(t("transferCancel"), () => action(async () => { await transfers.cancelCode(); fields.waiting = false; }), "text"));
        if (inbox.ready) return [title, backlink(), actions];
        const code = input({ type: "text", readOnly: true, value: inbox.code, spellcheck: false, className: "transfer-code" });
        return [title, backlink(),
            element("div", { className: "transfer-invitation" }, qrImage(inbox.code),
                element("div", { className: "stack" }, caption(t("transferQrHelp")),
                    field(t("transferRelay"), element("code", {}, inbox.relay)), field(t("transferCode"), code),
                    row(button(t("transferCopy"), () => action(() => navigator.clipboard.writeText(inbox.code), t("transferCopied")),
                        "", false, "copy")))),
            fields.waiting ? caption(t("transferWaiting")) : null, actions];
    }

    function reviewPage() {
        const { packet, id, matched } = review;
        const { document, result } = packet;
        const saved = mode === "saved";
        const expired = !saved && (!view.inbox || view.inbox.expires <= view.time);
        const facts = element("dl", { className: "transfer-facts" },
            element("dt", {}, t("network")), element("dd", {}, document.request.chain === "stem" ? "Stem" : "CKB"),
            element("dt", {}, t("expires")), element("dd", {}, contractDate(packet.expires)),
            result ? element("dt", {}, t("txid")) : document.signer ? element("dt", {}, t("requestedSigner")) : null,
            result ? element("dd", {}, result.txId) : document.signer ? element("dd", {}, document.signer) : null);
        return [
            heading(t(result ? "signatures" : "transferReview"), labelFor({ ...document.request, result })), backlink(),
            facts, matched ? caption(t("transferRecorded")) : null,
            caption(t(expired ? "expiredCode" : result ? "verifyInWallet" : "reviewInWallet")),
            saved ? row(
                result ? button(t("downloadSignatures"), () => download(result, "stem-contract-signatures.json"), "primary", false, "download-simple") : null,
                button(t("downloadRequest"), () => download(document, "stem-contract-request.json"), result ? "" : "primary", false, "download-simple"),
                button(t(result ? "transferSend" : "transferReturn"), () => send(packet), "", false, "arrow-up-right"),
                button(t("transferRemove"), () => action(async () => { await transfers.removeSaved(id); close(); }), "text")) :
                row(button(t(result ? "transferSaveSignatures" : "transferSave"), () => action(async () => {
                    review = await transfers.acceptTransfer(id);
                    show("saved");
                }), "primary", expired, "archive")),
        ];
    }

    function sendPage() {
        const { packet, relay, code, request, signature } = fields;
        return [
            heading(t("transferSend"), packet ? labelFor({ ...packet.document.request, result: packet.result }) : null), backlink(),
            caption(t("transferSendHelp")),
            form(async () => {
                const origin = await transfers.allowRelay(relay.value);
                const document = packet?.document ?? await readContractFile(request);
                const result = packet?.result ?? (signature?.files.length ? await readContractFile(signature) : null);
                activeSent = await transfers.queueTransfer(origin, code.value.trim(), document, result, packet?.expires);
                code.value = "";
                show("sent");
            }, field(t("transferRelay"), relay), field(t("transferCode"), code),
            request ? field(t("requestFile"), request) : null,
            signature ? field(t(packet ? "signatureFile" : "optionalSignatureFile"), signature) : null,
            submit(t("transferEncrypt"))),
        ];
    }

    function sentPage() {
        const item = view.sent.find(row => row.id === activeSent);
        const content = [heading(t("transferSentList"), item ? labelFor(item) : null), backlink()];
        if (!item) return content;
        const status = element("p", { className: "transfer-status" }, statusFor(item, view.time));
        status.setAttribute("role", "status");
        return [...content, status, (item.received || item.until <= view.time) ? row(
            button(t("transferDone"), back, "primary"),
            button(t("transferClear"), () => action(async () => { await transfers.removeSent(item.id); close(); }), "text")) : null];
    }

    function list(headingLabel, items, describe, openLabel, open) {
        if (!items.length) return null;
        return card(t(headingLabel), element("div", { className: "list" }, ...items.map(item =>
            element("article", { className: "row spread" },
                element("div", {}, element("strong", {}, labelFor(item)), element("div", { className: "label" }, describe(item))),
                detailOpener(`${headingLabel}:${item.id}`, button(t(openLabel), () => open(item.id), "", false, "clipboard-text"))))));
    }

    return {
        get active() { return mode != null; },
        get detailKey() { return mode == null ? null : JSON.stringify([mode, review?.id, activeSent]); },
        get status() { return view.status; },
        get renderState() {
            return [mode, view.inbox, view.saved, view.sent.map(row => [row.id, statusFor(row, view.time)]), view.status, review?.id];
        },
        setView(next) { view = next; },
        close,
        send,
        actions: () => row(detailOpener("transfer-receive", button(t("transferReceive"), receive, "primary", false, "arrow-down-left")),
            detailOpener("transfer-send", button(t("transferSend"), () => send(), "", false, "arrow-up-right"))),
        lists: () => [
            list("transferSavedList", view.saved, item => t(item.result ? "signatures" : "incoming"), "transferOpenSaved", openSaved),
            list("transferSentList", view.sent, item => statusFor(item, view.time), "open", id => { activeSent = id; show("sent"); }),
        ],
        page: () => mode === "receive" ? receivePage() : mode === "send" ? sendPage() : mode === "sent" ? sentPage() : reviewPage(),
    };
}
