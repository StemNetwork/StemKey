import { addresses, ckbLockAddress, ckbRpcUrl, createMessage, documentLimit, formatCkb, newPhrase, nowSeconds, parseCkbAddress, parseStemAddress, readDocument, readProfile, reviewMessage,
    sealVault, signMessage, unlockVault, verifyMessage, walletRpcUrl } from "./wallet-crypto.js";
import { accountReceipts, allowCkbAccess, checkCkbPayment, ckbBalance, reviewCkbPayment, submitCkbPayment } from "./ckb-payments.js";
import { allowStemAccess, checkStemPayment, reviewStemPayment, stemBalance, stemReceipts, submitStemPayment } from "./stem-payments.js";
import { hasStemSdk, recommendedProfile } from "./browser-build.js";
import { load, update } from "./local-store.js";
import { allowWalletNetworks, hasWalletRpcAccess } from "./rpc.js";
import { ckbRpc, requireCkbGenesis } from "./ckb-rpc.js";
import { stemNetwork, stemRpc } from "./stem-rpc.js";
import { walletQr } from "./wallet-qr.js";
import { card as section, caption as paragraph, element, field as labeledControl, heading as title, row, walletIcon } from "./dom.js";
import { walletLabel as t } from "./local-wallet-labels.js";

const heading = (label, subtitle) => title(t(label), subtitle);
const card = (label, ...children) => section(t(label), ...children);
const caption = label => paragraph(t(label));
const field = (label, control) => labeledControl(t(label), control);

const chains = { ckb: "CKB", stem: "Stem" };
const timeout = 5 * 60 * 1000;
const date = value => new Date(value * 1000).toLocaleString();
const ckbAmount = value => `${formatCkb(value)} CKB`;
const ledgerNumber = new Intl.NumberFormat(navigator.language, { maximumFractionDigits: 8 });
const paymentStates = {
    signed: { label: "Signed · submission unverified", icon: "warning" },
    submitted: { label: "Transaction submitted", icon: "paper-plane-tilt" },
    confirmed: { label: "Transaction confirmed", icon: "check-circle" },
    rejected: { label: "Transaction rejected", icon: "x-circle" },
};
const capacity = {
    ckb: { allow: allowCkbAccess, balance: ckbBalance, review: reviewCkbPayment, send: submitCkbPayment, check: checkCkbPayment,
        receipts: accountReceipts, title: "CKB", available: profile => profile.ckb.rpc && profile.ckb.secp_dep },
    stem: { allow: allowStemAccess, balance: stemBalance, review: reviewStemPayment, send: submitStemPayment, check: checkStemPayment,
        receipts: stemReceipts, title: "Stem", available: profile => hasStemSdk && profile.stem.rpc },
};
const password = (autocomplete = "current-password") => element("input", {
    type: "password", required: true, minLength: 12, maxLength: 1024, autocomplete,
});

async function fileText(file) {
    if (!file) throw new Error("Choose a wallet JSON file.");
    if (file.size > documentLimit) throw new Error("Wallet JSON must be at most 32 KiB.");
    return new TextDecoder("utf-8", { fatal: true }).decode(await file.arrayBuffer());
}

function download(proof) {
    const url = URL.createObjectURL(new Blob([JSON.stringify(proof, null, 2) + "\n"], { type: "application/json" }));
    const link = element("a", { href: url, download: `stem-message-${proof.claims.nonce.slice(-8)}.json` });
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 2000);
}

export function localWallet(root) {
    let visible = false;
    let book;
    let seed;
    let screen = "wallet";
    let creationPhrase;
    let reviewed;
    let proof;
    let verified;
    let pendingProfile;
    let balances = {};
    let balanceChecks = {};
    let balanceReveal = null;
    let paymentChain = "ckb";
    let receiveChain = "ckb";
    let paymentFields;
    let payment;
    let receiptId;
    let historyScrollTop = null;
    let timer;
    let lockAt = 0;
    let generation = 0;
    let working = false;
    let error = "";
    const copyNotice = element("p", { className: "copy-notice" });
    copyNotice.setAttribute("role", "status");

    function go(next, selectedReceipt = null) {
        creationPhrase = undefined;
        pendingProfile = reviewed = proof = verified = null;
        paymentFields = payment = null;
        receiptId = selectedReceipt;
        error = "";
        screen = next;
        draw();
    }

    function lock() {
        generation++;
        clearTimeout(timer);
        lockAt = 0;
        balances = {};
        balanceChecks = {};
        seed?.fill(0);
        seed = undefined;
        go("wallet");
    }

    function touch() {
        if (!seed) return;
        if (lockAt && Date.now() >= lockAt) { lock(); return; }
        clearTimeout(timer);
        lockAt = Date.now() + timeout;
        timer = setTimeout(lock, timeout);
    }

    window.addEventListener("pagehide", lock);
    addEventListener("pointerdown", touch);
    addEventListener("keydown", touch);
    document.addEventListener("visibilitychange", () => {
        if (seed && Date.now() >= lockAt) lock();
    });

    const button = (label, onclick, className = "", icon) => element("button", {
        type: "button", className: icon ? `${className} has-glyph` : className, onclick, disabled: working,
    }, icon ? walletIcon(icon) : null, t(label));
    const back = () => button("‹ Local wallet", () => go("wallet"), "text");
    const submit = label => element("button", { type: "submit", className: "primary", disabled: working }, t(label));

    function copyControl(label, confirmation, value, showLabel = false) {
        let glyph = walletIcon("copy");
        let reset;
        let copying = false;
        function setGlyph(name) {
            const next = walletIcon(name);
            glyph.replaceWith(next);
            glyph = next;
        }
        const control = element("button", { type: "button", className: showLabel ? "has-glyph" : "icon",
            title: t(label), disabled: working, onclick: async () => {
                if (copying || working) return;
                copying = true;
                copyNotice.textContent = "";
                try {
                    await navigator.clipboard.writeText(value);
                    if (!control.isConnected) return;
                    copyNotice.className = "copy-notice notice";
                    copyNotice.textContent = t(confirmation);
                    setGlyph("check");
                    clearTimeout(reset);
                    reset = setTimeout(() => setGlyph("copy"), 1400);
                } catch {
                    if (!control.isConnected) return;
                    copyNotice.className = "copy-notice error";
                    copyNotice.textContent = t("Could not copy to the clipboard.");
                } finally { copying = false; }
            },
        }, glyph, showLabel ? t(label) : null);
        if (!showLabel) control.setAttribute("aria-label", t(label));
        return control;
    }

    function form(action, ...children) {
        return element("form", { className: "stack", onsubmit: event => { event.preventDefault(); void run(action); } }, ...children);
    }

    async function run(action) {
        if (working) return;
        working = true;
        error = "";
        root.querySelectorAll("button").forEach(node => { node.disabled = true; });
        try { await action(); }
        catch (failure) { error = failure.message || "Unable to complete the wallet action."; }
        finally { working = false; draw(); }
    }

    function setSession(value, version) {
        if (version !== generation || !visible) { value.fill(0); return; }
        seed?.fill(0);
        seed = value;
        touch();
        go("wallet");
    }

    function paymentSeed() {
        const active = seed;
        return () => {
            if (!active || active !== seed || !visible || Date.now() >= lockAt) throw new Error("Unlock the wallet and review the payment again.");
            return active;
        };
    }

    function credentials(restoring) {
        const first = password("new-password");
        const confirm = password("new-password");
        const phrase = restoring ? element("textarea", { rows: 3, maxLength: 1024, required: true,
            autocomplete: "off", spellcheck: false, placeholder: "Enter your English BIP39 words" }) : null;
        const acknowledgment = restoring ? null : element("input", { type: "checkbox", required: true });
        return [back(), heading(restoring ? "Restore a local wallet" : "Create a local wallet"),
            restoring ? null : card("Save your recovery phrase", element("ol", { className: "phrase" },
                ...creationPhrase.split(" ").map(word => element("li", {}, word))),
                caption("Keep these words somewhere only you can access.")),
            card("Wallet access", form(async () => {
                const version = generation;
                const wordInput = phrase?.value ?? creationPhrase;
                const pass = first.value;
                if (pass !== confirm.value) throw new Error("Passwords must match.");
                first.value = confirm.value = "";
                if (phrase) phrase.value = "";
                const vault = await sealVault(wordInput, pass);
                book = await update(draft => {
                    if (draft.vault) throw new Error("A local wallet already exists. Reopen this page to unlock it.");
                    draft.vault = vault;
                });
                setSession(await unlockVault(vault, pass), version);
            }, phrase ? field("Recovery phrase", phrase) : null,
            acknowledgment ? element("label", { className: "check" }, acknowledgment, t("I saved my recovery phrase")) : null,
            field("Wallet password", first), field("Confirm wallet password", confirm),
            row(submit(restoring ? "Restore wallet" : "Create wallet"))))];
    }

    function refreshBalancesWithPermission() {
        if (!visible || !seed || screen !== "wallet" || !book?.profile || working) return;
        const snapshot = book;
        const active = paymentSeed();
        for (const [chain, service] of Object.entries(capacity)) {
            if (!service.available(snapshot.profile)) continue;
            const previous = balanceChecks[chain];
            if (previous?.profile === snapshot.profile && previous.account === snapshot.account) continue;
            const check = { profile: snapshot.profile, account: snapshot.account, state: "checking" };
            balanceChecks[chain] = check;
            const activeCheck = () => {
                active();
                return book === snapshot && balanceChecks[chain] === check;
            };
            void (async () => {
                try {
                    const allowed = await hasWalletRpcAccess(snapshot.profile[chain].rpc, service.title);
                    if (!activeCheck()) return;
                    if (!allowed) check.state = "permission";
                    else {
                        const result = await service.balance(snapshot, active);
                        if (!activeCheck()) return;
                        balances[chain] = { ...result, account: snapshot.account, profile: snapshot.profile };
                        check.state = "ready";
                    }
                } catch {
                    if (!visible || !seed || book !== snapshot || balanceChecks[chain] !== check) return;
                    check.state = "failed";
                }
                // Keep an open selector or focused button intact while its balance finishes.
                updateBalanceReadout(chain);
            })();
        }
    }

    function updateBalanceReadout(chain) {
        if (working || !visible) return;
        if (screen === "capacity-send" && chain === paymentChain) {
            const status = root.querySelector("#payment-source-balance");
            if (status) status.textContent = paymentBalanceText(chain);
        }
        if (screen !== "wallet") return;
        const node = root.querySelector(`[data-network="${chain}"]`);
        const focused = node?.contains(document.activeElement);
        if (node && !focused) node.replaceWith(capacityAccount(chain));
        else if (node) {
            const updated = capacityAccount(chain);
            node.querySelector(".balance-readout")?.replaceWith(updated.querySelector(".balance-readout"));
            document.activeElement.addEventListener("blur", () => {
                if (node.isConnected) updateBalanceReadout(chain);
            }, { once: true });
        }
    }

    function accountToolbar() {
        const select = element("select", {}, ...book.accounts.map((name, index) => element("option", { value: index }, name)));
        select.value = String(book.account);
        select.onchange = () => void run(async () => {
            const selected = Number(select.value);
            book = await update(draft => {
                if (!draft.accounts[selected]) throw new Error("This account is unavailable.");
                draft.account = selected;
            });
            balances = {};
        });
        select.setAttribute("aria-label", t("Select account"));
        return element("div", { className: "wallet-account-toolbar" }, select,
            element("p", { className: "label" }, book.profile?.name ?? t("Network disconnected")),
            book.profile ? button("Network settings", () => go("connect"), "text", "compass") : null);
    }

    function receivePage() {
        const viewAddresses = addresses(seed, book.account, book.profile);
        const receive = element("select", { className: "wallet-receive-network", ariaLabel: t("Receive network") },
            ...Object.keys(viewAddresses).map(chain => element("option", { value: chain }, chains[chain])));
        receive.value = receiveChain;
        const group = element("section", { className: "wallet-receive-code", ariaLabel: t("Receive address") });
        const address = element("div", { className: "address-row" });
        function showAddress() {
            const chain = receiveChain = receive.value;
            const value = viewAddresses[chain];
            const label = t("{chain} receiving address QR code").replace("{chain}", chains[chain]);
            address.replaceChildren(element("code", { className: "address" }, value),
                copyControl(`Copy ${chains[chain]} address`, `${chains[chain]} address copied.`, value, true));
            group.replaceChildren(walletQr(value, label), address);
        }
        receive.onchange = showAddress;
        showAddress();
        const backToAccount = button("‹ Local wallet", () => {
            go("wallet");
            root.querySelector("#wallet-receive-open")?.focus();
        }, "text");
        return [backToAccount, heading("Receive", `${book.accounts[book.account]} · ${book.profile.name}`),
            row(field("Receive network", receive)), group];
    }

    function accountPage() {
        const receive = button("Receive", () => {
            go("receive");
            root.querySelector(".wallet-receive-network")?.focus();
        }, "primary", "arrow-down-left");
        receive.id = "wallet-receive-open";
        const tools = (connected) => element("details", { className: "card" }, element("summary", {}, t("Wallet tools")),
            row(button("Add account", () => go("add-account"), "", "user-plus"),
                button("Lock wallet", lock, "", "lock-simple")),
            connected ? row(button("Review a message", () => go("message"), "", "clipboard-text"),
                button("Verify a proof", () => go("verify"), "", "seal-check")) : null);
        if (!book.profile) return [accountToolbar(),
            card("Balances", caption("Connect a network to check your balance and receive funds."),
                recommendedProfile ? element("p", { className: "label" }, t("Recommended network") + " · " + recommendedProfile.name) : null,
                row(button("Connect network", () => {
                    go("connect");
                    if (recommendedProfile) void connectRecommended();
                }, "primary", "compass"),
                recommendedProfile ? button("Network settings", () => go("connect"), "text") : null)),
            card("Receive", caption("Your receiving address appears here after you connect a network.")),
            tools(false)];
        const address = addresses(seed, book.account, book.profile)[receiveChain];
        const addressPreview = `${address.slice(0, 12)}…${address.slice(-8)}`;
        return [
            accountToolbar(),
            element("section", { className: "wallet-ledger" }, element("h2", {}, t("Spendable balance")),
                element("div", { className: "wallet-ledger-grid" },
                    hasStemSdk ? capacityAccount("stem") : null, capacityAccount("ckb"))),
            element("section", { className: "wallet-receive-preview row spread" },
                element("div", {}, element("p", { className: "label" }, `${t("Receive address")} · ${chains[receiveChain]}`),
                    element("code", { title: address }, addressPreview)),
                receive),
            tools(true)];

    }

    function wallet() {
        if (!book.vault) return [heading("Local wallet", t("Create or restore a signing wallet in this browser.")),
            card("Get started", row(button("Create wallet", () => {
                creationPhrase = newPhrase();
                screen = "create";
                error = "";
                draw();
            }, "primary", "plus"), button("Restore wallet", () => go("restore"), "", "archive")))];
        if (!seed) {
            const pass = password();
            return [heading("Local wallet locked"), card("Unlock wallet", form(async () => {
                const version = generation;
                const value = pass.value;
                pass.value = "";
                book = await load();
                setSession(await unlockVault(book.vault, value), version);
            }, field("Wallet password", pass), row(submit("Unlock wallet")))),
            book.profile ? card("Message proofs", button("Verify a proof", () => go("verify"), "", "seal-check")) : null];
        }
        return accountPage();
    }

    async function selectProfile(profile) {
        book = await update(draft => { draft.profile = profile; });
        balances = {};
        balanceChecks = {};
        receiveChain = "ckb";
        go("wallet");
    }

    const recommendedEndpoints = recommendedProfile ? [
        capacity.ckb.available(recommendedProfile) ? [recommendedProfile.ckb.rpc, "CKB"] : null,
        capacity.stem.available(recommendedProfile) ? [recommendedProfile.stem.rpc, "Stem"] : null,
    ].filter(Boolean) : [];

    function connectRecommended() {
        const status = root.querySelector("[data-network-connect-status]");
        if (status) status.textContent = t("Verifying network…");
        return run(async () => {
            const active = paymentSeed();
            const preset = recommendedProfile;
            await allowWalletNetworks(recommendedEndpoints, "wallet");
            await Promise.all(recommendedEndpoints.map(([, chain]) => chain === "CKB"
                ? requireCkbGenesis(ckbRpc(preset), preset)
                : stemNetwork(stemRpc(preset), preset)));
            active();
            await selectProfile(preset);
        });
    }

    function connectPage() {
        const preset = recommendedProfile;
        const current = book.profile;
        const status = element("p", { className: "network-connect-status label", role: "status" });
        status.dataset.networkConnectStatus = "";
        return [back(), heading(current ? "Network settings" : "Connect network", current?.name),
            preset ? card("Recommended network", element("p", {}, preset.name),
                element("p", { className: "label" }, recommendedEndpoints.map(([, chain]) => chain).join(" · ")),
                caption("Verify the network before using it for payments."),
                row(button("Connect recommended network", connectRecommended, "primary", "compass")), status) :
                card("CKB and Stem", caption("A trusted profile identifies the networks and nodes this wallet uses.")),
            element("details", { className: "card", open: !preset }, element("summary", {}, t("Advanced network settings")),
                caption("Use a profile supplied by your network operator for custom nodes."),
                row(button("Import network profile", () => go("profile"), preset ? "" : "primary", "file-arrow-up")))];
    }

    function profilePage() {
        const networkBack = button("‹ Network settings", () => go("connect"), "text");
        if (!pendingProfile) {
            const file = element("input", { type: "file", accept: ".json,application/json", required: true });
            return [networkBack, heading("Import network profile"), card("Network profile", form(async () => {
                pendingProfile = readProfile(readDocument(await fileText(file.files[0])));
            }, field("StemKey profile", file), row(submit("Review networks"))))];
        }
        const profile = pendingProfile;
        return [networkBack, heading("Review networks", profile.name), card("Network profile",
            element("dl", {},
                profile.ckb.rpc ? element("dt", {}, "CKB") : null,
                profile.ckb.rpc ? element("dd", {}, ckbRpcUrl(profile.ckb.rpc).origin) : null,
                profile.stem.rpc ? element("dt", {}, "Stem") : null,
                profile.stem.rpc ? element("dd", {}, walletRpcUrl(profile.stem.rpc, "Stem").origin) : null),
            element("details", {}, element("summary", {}, t("Network identities")), element("dl", {},
                element("dt", {}, "CKB"), element("dd", {}, profile.ckb.genesis),
                element("dt", {}, "Stem"), element("dd", {}, profile.stem.genesis))),
            button("Save network profile", () => run(() => selectProfile(profile)), "primary"))];

    }

    function addAccount() {
        const name = element("input", { required: true, maxLength: 32, autocomplete: "off" });
        return [back(), heading("Add account"), card("Account details", form(async () => {
            const label = name.value.trim();
            if (!label || /[\p{Cc}\p{Cf}]/u.test(label)) throw new Error("Enter a visible account name.");
            book = await update(draft => {
                if (draft.accounts.length >= 16) throw new Error("This wallet already has 16 accounts.");
                draft.accounts.push(label);
                draft.account = draft.accounts.length - 1;
            });
            balances = {};
            go("wallet");
        }, field("Account name", name), row(submit("Add account"))))];
    }

    function openPayment(chain, next) {
        paymentChain = chain;
        historyScrollTop = null;
        go(next);
    }

    function balanceState(chain) {
        const balance = balances[chain];
        const current = balance?.account === book.account && balance.profile === book.profile ? balance : null;
        const check = balanceChecks[chain];
        const state = check?.account === book.account && check.profile === book.profile ? check.state : null;
        const available = capacity[chain].available(book.profile);
        const checking = available && !current && (!state || state === "checking");
        const freshness = !available || state === "failed" ? t(current ? "Last checked balance" : "Balance unavailable") :
            state === "permission" ? t("Connect to see your balance") : checking ? t("Checking balance…") : "";
        const amount = current ? ledgerNumber.format(formatCkb(current.total)) : null;
        return { available, checking, state, freshness, amount };
    }

    function paymentBalanceText(chain) {
        const { amount, freshness } = balanceState(chain);
        return amount === null ? freshness : `${freshness || t("Spendable balance")} · ${amount} CKB`;
    }

    function capacityAccount(chain) {
        const service = capacity[chain];
        const { available, checking, state, freshness, amount } = balanceState(chain);
        const light = chain === "ckb" ? "nervos-symbol-light.svg" : "stem-mark-light.svg";
        const dark = chain === "ckb" ? "nervos-symbol-dark.svg" : "stem-mark.svg";
        const mark = element("picture", {},
            element("source", {media: "(prefers-color-scheme: light)", srcset: light}),
            element("img", {src: dark, width: 17, height: 17, alt: ""}));
        const status = element("p", { className: "label balance-readout-status", role: "status" }, freshness);
        const refresh = available ? button(amount !== null ? "Refresh balance" :
            state === "permission" ? "Connect network" : "Retry balance", async () => {
            const preserveFocus = refresh.matches(":focus-visible");
            status.textContent = t("Checking balance…");
            await run(async () => {
                const active = paymentSeed();
                const snapshot = book;
                const check = { profile: snapshot.profile, account: snapshot.account, state: "checking" };
                balanceChecks[chain] = check;
                try {
                    await service.allow(snapshot.profile);
                    const result = await service.balance(snapshot, active);
                    active();
                    if (book !== snapshot || balanceChecks[chain] !== check) return;
                    balances[chain] = { ...result, account: snapshot.account, profile: snapshot.profile };
                    check.state = "ready";
                } catch (error) {
                    check.state = "failed";
                    throw error;
                }
                balanceReveal = chain;
            });
            if (preserveFocus && screen === "wallet" && document.activeElement === document.body) {
                root.querySelector(`[data-network="${chain}"] [data-balance-refresh]`)?.focus({ preventScroll: true });
            }
        }, "text", "arrows-clockwise") : null;
        if (refresh) {
            refresh.dataset.balanceRefresh = "";
            refresh.disabled = working || checking;
            if (amount !== null) {
                const label = t("Refresh balance");
                refresh.title = `${label} · ${service.title}`;
                refresh.setAttribute("aria-label", refresh.title);
                refresh.lastChild.replaceWith(element("span", { className: "visually-hidden" }, label));
                refresh.classList.add("icon");
            }
        }
        const history = available || service.receipts(book).length ?
            button("Payment history", () => openPayment(chain, "capacity-history"), "text", "list-bullets") : null;
        const section = element("section", { className: "wallet-ledger-pane" },
            element("div", { className: "wallet-ledger-heading" },
                element("h3", { className: "network-heading", id: `balance-${chain}` }, mark, chains[chain]),
                amount !== null ? refresh : null),
            element("div", { className: balanceReveal === chain ? "balance-readout is-refreshed" : "balance-readout" },
                element("p", { className: "wallet-ledger-amount" },
                    amount !== null ? amount + " " : "—",
                    amount !== null ? element("span", { className: "wallet-ledger-unit" }, "CKB") : null),
                status),
            available ? element("div", { className: "wallet-ledger-actions" },
                button(`Send ${service.title}`, () => openPayment(chain, "capacity-send"), "primary", "arrow-up-right"),
                amount === null ? refresh : null, history) : row(caption(t("Balance checks are unavailable on {chain}.")
                    .replace("{chain}", chains[chain])), history));
        section.dataset.network = chain;
        section.setAttribute("aria-labelledby", `balance-${chain}`);
        return section;
    }

    function capacitySend() {
        const service = capacity[paymentChain];
        const common = { required: true, autocomplete: "off", spellcheck: false };
        const address = element("input", { ...common, id: `${paymentChain}-recipient`, maxLength: 1024, value: paymentFields?.address ?? "" });
        const amount = element("input", { ...common, id: `${paymentChain}-amount`, inputMode: "decimal", maxLength: 21, value: paymentFields?.amount ?? "" });
        const fee = element("input", { ...common, id: `${paymentChain}-fee`, inputMode: "decimal", maxLength: 21, value: paymentFields?.fee ?? "0.01" });
        amount.setAttribute("aria-describedby", "payment-source");
        return [back(), heading(`Send ${service.title}`), card(`${chains[paymentChain]} payment`, form(async () => {
            const active = paymentSeed();
            const snapshot = book;
            const fields = { address: address.value, amount: amount.value, fee: fee.value };
            paymentFields = fields;
            const alternate = paymentChain === "ckb" ? "stem" : "ckb";
            let matchesOtherNetwork = false;
            try {
                const parse = alternate === "ckb" ? parseCkbAddress : parseStemAddress;
                parse(snapshot.profile, fields.address);
                matchesOtherNetwork = true;
            } catch { /* The selected network validates its own address below. */ }
            if (matchesOtherNetwork) throw new Error(t("This is a {other} address. Use a {chain} address for this payment.")
                .replace("{other}", chains[alternate]).replace("{chain}", service.title));
            await service.allow(snapshot.profile);
            const plan = await service.review(snapshot, active, fields.address, fields.amount, fields.fee);
            active();
            payment = plan;
            screen = "capacity-review";
        }, field("Recipient address", address), element("div", { className: "payment-fields" },
            element("div", { className: "payment-source", id: "payment-source" },
                element("strong", {}, t("Pay from {chain} balance").replace("{chain}", service.title)),
                element("p", { className: "label" }, element("bdi", {}, book.accounts[book.account]), " · ",
                    element("span", { id: "payment-source-balance", role: "status" }, paymentBalanceText(paymentChain)))),
            field("Amount in CKB", amount)),
            element("details", {}, element("summary", {}, t("Payment options")), field("Network fee in CKB", fee)),
            row(submit("Review payment"))))];
    }

    function paymentDetails(item, copyTransaction = false) {
        const sender = item.sender?.address ?? (item.sender ? ckbLockAddress(book.profile, item.sender) : item.senderAddress);
        const facts = element("dl", { className: "proof-facts" },
            element("dt", {}, t("Network")), element("dd", {}, `${chains[paymentChain]} · ${book.profile.name}`),
            element("dt", {}, t("Recipient")), element("dd", {}, element("code", { className: "address" }, item.recipientAddress ?? item.recipient)),
            element("dt", {}, t("Network fee")), element("dd", {}, ckbAmount(item.fee)),
            element("dt", {}, t("Total debited")), element("dd", {}, ckbAmount(BigInt(item.amount) + BigInt(item.fee))));
        const details = element("dl", {},
            element("dt", {}, t("Change")), element("dd", {}, ckbAmount(item.change)),
            item.cells ? element("dt", {}, t("Funding Cells")) : null, item.cells ? element("dd", {}, String(item.cells.length)) : null,
            sender ? element("dt", {}, t("From")) : null,
            sender ? element("dd", {}, element("code", { className: "address" }, sender)) : null,
            item.height ? element("dt", {}, t("Certified input height")) : null,
            item.height ? element("dd", {}, String(item.height)) : null,
            item.block ? element("dt", {}, t("Confirmed in block")) : null,
            item.block ? element("dd", {}, BigInt(item.block).toString()) : null);
        const identity = element("dl", {}, element("dt", {}, t("Transaction ID")),
            element("dd", { className: copyTransaction ? "copy-fact" : "" },
                element("code", { className: "address" }, item.hash),
                copyTransaction ? copyControl("Copy transaction ID", "Transaction ID copied.", item.hash) : null));
        return element("div", {}, facts, copyTransaction ? identity : null,
            element("details", {}, element("summary", {}, t("Transaction details")), details, copyTransaction ? null : identity));
    }

    function capacityReview() {
        const service = capacity[paymentChain];
        const plan = payment;
        return [button("‹ Edit payment", () => { screen = "capacity-send"; error = ""; draw(); }, "text"),
            heading(`Review ${service.title} payment`, book.accounts[book.account]), card("Amount to send",
                element("p", { className: "payment-amount" }, ckbAmount(plan.amount)), paymentDetails(plan),
                row(button("Sign and send", () => run(async () => {
                    const active = paymentSeed();
                    try {
                        await service.allow(book.profile);
                        await service.send(book, active, plan);
                    } finally {
                        book = await load();
                        balances = {};
                        balanceChecks = {};
                        if (visible && seed && screen === "capacity-review" && service.receipts(book).some(item => item.hash === plan.hash)) {
                            receiptId = plan.hash;
                            screen = "capacity-receipt";
                        }
                    }
                }), "primary")))];
    }

    function capacityReceipt() {
        const service = capacity[paymentChain];
        const item = service.receipts(book).find(receipt => receipt.hash === receiptId);
        if (!item) return capacityHistory();
        const refresh = retry => run(async () => {
            try {
                await service.allow(book.profile);
                await service.check(book, item.hash, retry);
            } finally {
                book = await load();
                balances = {};
                balanceChecks = {};
            }
        });
        const available = service.available(book.profile);
        const status = paymentStates[item.state];
        const title = heading(status.label, book.accounts[book.account]);
        const headline = title.querySelector("h1");
        headline.classList.add("receipt-status", `receipt-status-${item.state}`);
        headline.prepend(walletIcon(status.icon));
        return [button("‹ Payment history", () => {
            go("capacity-history");
            const list = root.querySelector(".wallet-history-list");
            const restore = list && historyScrollTop !== null && list.scrollHeight > list.clientHeight;
            if (restore) list.scrollTop = historyScrollTop;
            list?.querySelector(`[data-receipt="${item.hash}"]`)?.focus({ preventScroll: Boolean(restore) });
        }, "text"),
            title,
            card("Payment receipt", element("p", { className: "payment-amount" }, ckbAmount(item.amount)),
                item.state === "signed" ? caption("Retry to send the same signed transaction.") : null,
                paymentDetails(item, true),
                available ? row(button("Refresh status", () => refresh(false)),
                    ["signed", "rejected"].includes(item.state) ? button("Retry same transaction", () => refresh(true), "primary") : null) : null)];
    }

    function capacityHistory() {
        const service = capacity[paymentChain];
        const items = service.receipts(book);
        const rows = items.map(item => {
            const open = button("View receipt", () => {
                historyScrollTop = open.closest(".wallet-history-list").scrollTop;
                go("capacity-receipt", item.hash);
            });
            open.dataset.receipt = item.hash;
            return element("article", { className: "row spread" }, element("div", {},
                element("strong", {}, ckbAmount(item.amount)), caption(`${t(paymentStates[item.state].label)} · ${date(item.created)}`)), open);
        });
        return [back(), heading(`${service.title} payment history`, book.accounts[book.account]),
            card(`${chains[paymentChain]} outgoing payments`, rows.length ? element("div", { className: "wallet-history-list list" }, ...rows) :
                caption("No payments sent from this account."))];
    }

    function documentForm(label, apply, action) {
        const file = element("input", { type: "file", accept: ".json,application/json" });
        const text = element("textarea", { rows: 3, maxLength: documentLimit, autocomplete: "off", spellcheck: false });
        return form(async () => {
            const source = file.files[0] ? await fileText(file.files[0]) : text.value;
            apply(readDocument(source));
        }, field("JSON file", file), field(label, text), row(submit(action)));
    }

    function messagePage() {
        const signer = addresses(seed, book.account, book.profile);
        const chain = element("select", {}, ...Object.entries(chains).map(([code, name]) => element("option", { value: code }, name)));
        const message = element("textarea", { rows: 4, maxLength: 4096, required: true, autocomplete: "off", spellcheck: false });
        const accept = input => {
            reviewed = reviewMessage(input, book.profile, signer);
            screen = "review";
        };
        return [back(), heading("Message proofs"), card("Write a message", form(async () => {
            accept(createMessage(book.profile, chain.value, signer[chain.value], message.value));
        }, field("Network", chain), field("Literal message", message), row(submit("Review message")))),
        card("Open a request", documentForm("Or paste request JSON", accept, "Review imported request"))];
    }

    function facts(value) {
        return element("dl", { className: "proof-facts" },
            element("dt", {}, "Network"), element("dd", {}, chains[value.chain]),
            element("dt", {}, "Signer"), element("dd", { className: "address" }, value.address),
            value.origin ? element("dt", {}, "Requester supplied") : null,
            value.origin ? element("dd", {}, value.origin) : null,
            element("dt", {}, "Valid until"), element("dd", {}, date(value.expires_at)),
            element("dt", {}, "Challenge"), element("dd", {}, value.nonce));
    }

    function messageResult() {
        const current = screen === "review" ? reviewed : proof.claims;
        const signing = screen === "review";
        return [back(), heading(signing ? "Review message signature" : "Message signed", book.accounts[book.account]),
            card("Exact message", element("pre", { className: "literal" }, current.message), facts(current),
                signing ? button("Sign message", () => run(async () => {
                    const activeSeed = seed;
                    const latest = await load();
                    if (!activeSeed || activeSeed !== seed || Date.now() >= lockAt || latest.account !== book.account ||
                        JSON.stringify(latest.profile) !== JSON.stringify(book.profile)) throw new Error("Wallet changed. Review the message again.");
                    proof = signMessage(current, book.profile, seed, book.account, nowSeconds());
                    screen = "signed";
                }), "primary", "signature") : row(button("Save proof file", () => download(proof), "primary", "download-simple"),
                    copyControl("Copy proof JSON", "Proof copied.", JSON.stringify(proof), true)))];
    }

    function verifyPage() {
        return [back(), heading("Verify a message proof", book.profile.name),
            verified ? card("Valid signature", caption({ current: "Proof is current.", expired: "Proof has expired.",
                future: "Proof is dated in the future." }[verified.status]), element("pre", { className: "literal" }, verified.claims.message),
            facts(verified.claims), button("Verify another proof", () => go("verify"))) :
            card("Message proof", documentForm("Or paste proof JSON", input => { verified = verifyMessage(input, book.profile); }, "Verify proof"))];
    }

    function draw() {
        if (!visible) return;
        const banner = error ? element("p", { className: "error" }, t(error)) : null;
        banner?.setAttribute("role", "alert");
        if (!book) {
            root.replaceChildren(banner ?? caption("Opening the local wallet…"));
            return;
        }
        const content = screen === "create" ? credentials(false) : screen === "restore" ? credentials(true) :
            screen === "connect" ? connectPage() : screen === "receive" ? receivePage() :
            screen === "profile" ? profilePage() : screen === "add-account" ? addAccount() : screen === "message" ? messagePage() :
                ["review", "signed"].includes(screen) ? messageResult() : screen === "verify" ? verifyPage() :
                    screen === "capacity-send" ? capacitySend() : screen === "capacity-review" ? capacityReview() :
                        screen === "capacity-history" ? capacityHistory() : screen === "capacity-receipt" ? capacityReceipt() : wallet();
        copyNotice.textContent = "";
        root.replaceChildren(...[banner, copyNotice, ...content].filter(Boolean));
        balanceReveal = null;
        refreshBalancesWithPermission();
    }

    return {
        async show() {
            visible = true;
            draw();
            try { book = await load(); }
            catch { error = "The local wallet could not be opened."; }
            draw();
        },
        hide() { visible = false; go("wallet"); },
    };
}
