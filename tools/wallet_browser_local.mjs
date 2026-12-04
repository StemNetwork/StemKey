import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { pathToFileURL } from "node:url";
import { buildBrowser } from "../wallet/ccc/build-browser.mjs";
import { ckbPermission, ckbRawHash, createMessage, readProfile, verifyMessage, walletBytes, walletHex,
    walletRpcUrl } from "../wallet/ccc/browser-crypto.mjs";

const [chrome, directory, profileFile, paymentFile] = process.argv.slice(2);
const output = resolve(directory);
const extension = await buildBrowser(join(output, "extension"));
const downloads = join(output, "downloads");
await mkdir(downloads, { recursive: true });
const profile = JSON.parse(await readFile(profileFile));
const publicProfile = readProfile(profile);
const testPayment = paymentFile ? JSON.parse(await readFile(paymentFile)) : null;
if (testPayment) {
    const path = join(extension, "manifest.json");
    const manifest = JSON.parse(await readFile(path));
    if (testPayment.chain === "stem") {
        const url = walletRpcUrl(publicProfile.stem.rpc, "Stem");
        manifest.host_permissions = [`${url.protocol}//${url.hostname}/*`];
        if (publicProfile.ckb.rpc) manifest.host_permissions = [...new Set([...manifest.host_permissions, ckbPermission(publicProfile)])];
    } else {
        manifest.host_permissions = [ckbPermission(publicProfile)];
    }
    await writeFile(path, JSON.stringify(manifest));
}
const id = createHash("sha256").update(extension).digest("hex").slice(0, 32)
    .replace(/./g, digit => String.fromCharCode(97 + Number.parseInt(digit, 16)));
const home = `chrome-extension://${id}/index.html`;
const fixturePhrase = "abandon ".repeat(11) + "about";
const password = "synthetic browser test password";

async function until(label, check) {
    const end = Date.now() + 15_000;
    let last;
    while (Date.now() < end) {
        const result = await check().catch(error => { last = error; });
        if (result) return result;
        await sleep(125);
    }
    throw new Error(`Timed out waiting for ${label}.`, { cause: last });
}

const profileDir = join(output, "chrome");
const browser = spawn(chrome, ["--headless=new", "--no-sandbox", "--disable-gpu", "--no-first-run", "--no-default-browser-check",
    `--user-data-dir=${profileDir}`, `--load-extension=${extension}`, "--remote-debugging-port=0",
    "--force-device-scale-factor=1", "--window-size=1440,900", "about:blank"], { stdio: ["ignore", "ignore", "inherit"] });
const stop = () => browser.kill("SIGTERM");
process.once("SIGTERM", stop);

let socket;
try {
    const port = (await until("Chrome", () => readFile(join(profileDir, "DevToolsActivePort"), "utf8"))).split("\n")[0];
    const tab = await until("the Chrome tab", async () => (await (await fetch(`http://127.0.0.1:${port}/json/list`)).json())
        .find(target => target.type === "page"));
    socket = new WebSocket(tab.webSocketDebuggerUrl);
    await new Promise((resolve, reject) => {
        socket.addEventListener("open", resolve, { once: true });
        socket.addEventListener("error", reject, { once: true });
    });
    const calls = new Map();
    let sequence = 0;
    socket.addEventListener("message", event => {
        const reply = JSON.parse(event.data);
        const call = calls.get(reply.id);
        if (!call) return;
        calls.delete(reply.id);
        clearTimeout(call.timer);
        if (reply.error) call.reject(new Error(reply.error.message));
        else call.resolve(reply.result);
    });
    function cdp(method, params = {}) {
        const id = ++sequence;
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => { calls.delete(id); reject(new Error(`Chrome did not answer ${method}.`)); }, 8000);
            calls.set(id, { timer, resolve, reject });
            socket.send(JSON.stringify({ id, method, params }));
        });
    }
    async function evaluate(expression) {
        const reply = await cdp("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true, userGesture: true });
        if (reply.exceptionDetails) throw new Error(reply.exceptionDetails.exception?.description ?? reply.exceptionDetails.text);
        return reply.result.value;
    }
    async function refresh() {
        const result = await cdp("Page.navigate", { url: home });
        if (result.errorText) throw new Error(result.errorText);
        await until("extension page", () => evaluate(`location.href === ${JSON.stringify(home)} && document.readyState === 'complete'`));
    }
    const see = text => until(text, async () => {
        const page = await evaluate("document.querySelector('main')?.innerText ?? ''");
        if (!page.includes(text)) throw new Error(page.slice(0, 600));
        return true;
    });
    const seeBalance = (chain, amount) => until(`${chain} balance ${amount}`, () =>
        evaluate(`document.querySelector('[data-network="${chain}"] .wallet-ledger-amount')?.textContent.replace(/[^0-9.]/g, "") === ${JSON.stringify(amount)}`));
    async function click(text, within = "main") {
        const action = `(() => { const node = [...document.querySelectorAll(${JSON.stringify(within + " button")})].find(button => button.textContent === ${JSON.stringify(text)} && !button.disabled); if (!node) return false; node.click(); return true; })()`;
        await until(`button ${text}`, () => evaluate(action));
    }
    async function expand(label) {
        await until(label, () => evaluate(`(() => {
            const summary = [...document.querySelectorAll("main summary")].find(node => node.textContent === ${JSON.stringify(label)});
            if (!summary) return false;
            summary.parentElement.open = true;
            return true;
        })()`));
    }
    async function receiveAddress(chain) {
        if (!await evaluate('!!document.querySelector(".wallet-receive-network")')) await click("Receive");
        return evaluate(`(() => {
            const select = document.querySelector('[aria-label="Receive network"]');
            if (![...select.options].some(option => option.value === ${JSON.stringify(chain)})) return null;
            select.value = ${JSON.stringify(chain)};
            select.dispatchEvent(new Event("change"));
            return document.querySelector(".address-row code").textContent;
        })()`);
    }
    async function fill(selector, value) {
        const found = await evaluate(`(() => { const node = document.querySelector(${JSON.stringify(selector)}); if (!node) return false; node.value = ${JSON.stringify(value)}; return true; })()`);
        assert.equal(found, true, `missing field ${selector}`);
    }
    async function file(path) {
        const { root } = await cdp("DOM.getDocument");
        const { nodeId } = await cdp("DOM.querySelector", { nodeId: root.nodeId, selector: "main input[type=file]" });
        await cdp("DOM.setFileInputFiles", { nodeId, files: [resolve(path)] });
    }
    async function capture(name) {
        assert.deepEqual(await evaluate("([innerWidth, innerHeight, devicePixelRatio, visualViewport.scale])"), [1440, 900, 1, 1]);
        const picture = await cdp("Page.captureScreenshot", { format: "png" });
        await writeFile(join(output, `${name}.png`), Buffer.from(picture.data, "base64"));
    }
    async function unlock(value) {
        await fill("main input[type=password]", value);
        await click("Unlock wallet");
    }
    async function copied(selector, confirmation, expected) {
        await cdp("Page.bringToFront");
        const point = await evaluate(`(() => {
            const button = document.querySelector(${JSON.stringify(selector)});
            if (!button || button.disabled) return null;
            const write = navigator.clipboard.writeText;
            navigator.clipboard.writeText = function (value) {
                navigator.clipboard.writeText = write;
                window.copiedValue = value;
                return write.call(this, value).catch(error => { window.copyFailure = String(error); throw error; });
            };
            window.copyFailure = null;
            button.scrollIntoView({ block: "nearest", behavior: "instant" });
            const { x, y, width, height } = button.getBoundingClientRect();
            return { x: x + width / 2, y: y + height / 2, button: "left", clickCount: 1 };
        })()`);
        assert.ok(point, selector);
        await cdp("Input.dispatchMouseEvent", { type: "mousePressed", ...point });
        await cdp("Input.dispatchMouseEvent", { type: "mouseReleased", ...point });
        await until(confirmation, async () => {
            const failure = await evaluate("window.copyFailure");
            assert.equal(failure, null);
            return (await evaluate("document.querySelector('.copy-notice')?.textContent")) === confirmation;
        });
        assert.equal(await evaluate("window.copiedValue"), expected);
        assert.equal(await evaluate(`document.activeElement === document.querySelector(${JSON.stringify(selector)})`), true);
        assert.match(await evaluate("getComputedStyle(document.activeElement.querySelector('.wallet-glyph')).maskImage"), /\/check\.svg/);
    }
    const receiptIcon = async name => {
        const mask = await evaluate("getComputedStyle(document.querySelector('h1 .wallet-glyph')).maskImage");
        assert.ok(mask.includes(`/icons/${name}.svg`), mask);
    };

    await cdp("Emulation.setDeviceMetricsOverride", { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false });
    await cdp("Page.setDownloadBehavior", { behavior: "allow", downloadPath: downloads });
    await cdp("Network.enable");
    if (!testPayment) await cdp("Network.setBlockedURLs", { urls: ["http://*", "https://*"] });
    await refresh();
    await click("Connections", "#nav");
    await see("HTTPS relay address");
    const activeSubpage = () => evaluate(`[...document.querySelectorAll('.wallet-subnav [aria-current="page"]')]
        .map(node => [node.dataset.walletSubpage, getComputedStyle(node, '::before').height])`);
    assert.deepEqual(await activeSubpage(), [["devices", "2px"]]);
    assert.ok(await evaluate("document.querySelector('input[type=url]').getBoundingClientRect().height >= 48"));
    await click("Website connections");
    assert.deepEqual(await activeSubpage(), [["websites", "2px"]]);
    await click("Local wallet", "#nav");
    await click("Create wallet");
    await see("Save your recovery phrase");
    assert.equal(await evaluate("document.querySelectorAll('.phrase li').length"), 12);
    await click("‹ Local wallet");
    await click("Restore wallet");
    await fill("main textarea", fixturePhrase);
    await fill("main input[type=password]", password);
    await evaluate(`document.querySelectorAll('main input[type=password]')[1].value = ${JSON.stringify(password)}`);
    await click("Restore wallet");
    await see("Network disconnected");
    await click("Connect network");
    await click("Import network profile");
    await file(profileFile);
    await click("Review networks");
    await expand("Network identities");
    await see(profile.stem.genesis);
    await click("Save network profile");
    await expand("Wallet tools");
    await click("Add account");
    await fill("main input", "Studio account");
    await click("Add account");
    if (!testPayment) await see("Connect to see your balance");
    await capture("wallet");
    const stem = await receiveAddress("stem");
    const ckb = await receiveAddress("ckb");
    const receiveQrLabel = await evaluate('document.querySelector(".wallet-receive-code canvas").getAttribute("aria-label")');
    assert.equal(receiveQrLabel, "CKB receiving address QR code");
    const copyAddressButtons = await evaluate(`[...document.querySelectorAll(".address-row button")].map(button => {
        const { width, height } = button.getBoundingClientRect();
        return [button.textContent.trim(), width >= 48 && height >= 48];
    })`);
    assert.deepEqual(copyAddressButtons, [["Copy CKB address", true]]);
    await capture("receive");
    await copied(".wallet-receive-code .address-row button", "CKB address copied.", ckb);
    await click("‹ Local wallet");

    async function payments() {
        const readBook = () => evaluate("import(chrome.runtime.getURL('local-store.js')).then(module => module.load())");
        const rpc = async (method, ...params) => {
            const reply = await fetch(profile.ckb.rpc, { method: "POST", headers: { "content-type": "application/json" },
                body: JSON.stringify({ id: 1, jsonrpc: "2.0", method, params }) });
            const result = await reply.json();
            assert.equal(result.error, undefined, JSON.stringify(result.error));
            return result.result;
        };
        assert.equal(ckb, testPayment.address);
        await seeBalance("ckb", "1000");
        assert.equal(await evaluate("document.documentElement.scrollHeight === innerHeight"), true);
        await capture("balance");
        await click("Send CKB");
        await see("Studio account · Spendable balance · 1,000 CKB");
        assert.equal(await evaluate("document.querySelector('#ckb-amount').getAttribute('aria-describedby')"), "payment-source");
        await fill("#ckb-recipient", testPayment.recipientAddress);
        await fill("#ckb-amount", "650");
        await capture("payment-send");
        await fill("#ckb-amount", "1");
        await click("Review payment");
        await see("This address needs at least 61 CKB.");
        assert.deepEqual((await readBook()).ckbReceipts, []);
        await fill("#ckb-amount", "650");
        await click("Review payment");
        await see("Review CKB payment");
        await expand("Transaction details");
        await see("349.99 CKB");
        assert.deepEqual((await readBook()).ckbReceipts, []);
        const txid = await evaluate("document.querySelector('main details dl:last-of-type dd:last-child').textContent");
        assert.match(txid, /^0x[a-f0-9]{64}$/);
        await capture("payment-review");
        await evaluate(`(() => {
            const send = fetch;
            window.fetch = (url, config) => {
                const request = JSON.parse(config.body);
                if (request.method !== "send_transaction") return send(url, config);
                window.intercepted = request.params[0];
                return Promise.reject(new TypeError("simulated disconnection"));
            };
        })()`);
        await click("Sign and send");
        await see("Signed · submission unverified");
        await see("Cannot reach the configured CKB node.");
        await receiptIcon("warning");
        await capture("payment-retry");
        const [saved] = (await readBook()).ckbReceipts;
        assert.equal(saved.hash, txid);
        assert.equal(saved.state, "signed");
        assert.equal(ckbRawHash(saved.transaction), txid);
        assert.deepEqual(saved.transaction, await evaluate("window.intercepted"));
        assert.deepEqual(saved.transaction.inputs.map(input => input.previous_output), [
            { tx_hash: testPayment.funding, index: "0x0" }, { tx_hash: testPayment.funding, index: "0x1" }]);
        assert.equal(saved.transaction.witnesses.length, 2);
        const unsent = await rpc("get_transaction", txid);
        assert.ok(unsent == null || unsent.tx_status?.status === "unknown");
        await refresh();
        await see("Local wallet locked");
        await unlock(password);
        await click("Payment history");
        await click("View receipt");
        await see("Signed · submission unverified");
        await click("Retry same transaction");
        await see("Transaction submitted");
        await receiptIcon("paper-plane-tilt");
        await capture("payment-submitted");
        const included = await until("CKB confirmation", async () => {
            await rpc("generate_block");
            const transaction = await rpc("get_transaction", txid, "0x2");
            return transaction?.tx_status?.status === "committed" ? transaction.transaction : null;
        });
        const { hash, ...raw } = included;
        assert.equal(hash, txid);
        assert.deepEqual(raw, saved.transaction);
        assert.deepEqual(included.outputs, [
            { capacity: "0xf224d4a00", lock: testPayment.recipient, type: null },
            { capacity: "0x8261a5bc0", lock: testPayment.sender, type: null }]);
        await click("Refresh status");
        await see("Transaction confirmed");
        await receiptIcon("check-circle");
        await capture("payment-confirmed");
        await copied('button[aria-label="Copy transaction ID"]', "Transaction ID copied.", txid);
        await capture("payment-copied");
        assert.equal((await readBook()).ckbReceipts.length, 1);
        await click("‹ Payment history");
        await capture("payment-history");
        await click("‹ Local wallet");
        await until("updated indexer", async () => (
            (await rpc("get_indexer_tip"))?.block_number === await rpc("get_tip_block_number")));
        await click("Refresh balance");
        await seeBalance("ckb", "349.99");
        await refresh();
        await see("Local wallet locked");
        await unlock(password);
        await click("Payment history");
        await see("Transaction confirmed");
        await click("‹ Local wallet");
        const badProfile = join(output, "wrong-chain.json");
        await writeFile(badProfile, JSON.stringify({ ...profile, ckb: { ...profile.ckb, genesis: "0x" + "11".repeat(32) } }));
        await click("Network settings");
        await expand("Advanced network settings");
        await click("Import network profile");
        await file(badProfile);
        await click("Review networks");
        await click("Save network profile");
        await click("Retry balance");
        await see("The node does not match the CKB genesis in this profile.");
        await writeFile(join(output, "payment.json"), JSON.stringify({ txid, wallet: saved, chain: included }, null, 2) + "\n");
        console.log(`Chromium confirmed ${txid}, verified both inputs, exact retry, change, persisted receipt, and wrong-chain rejection.`);
    }

    async function stemPayments() {
        assert.equal(stem, testPayment.address);
        const stemCard = "main [data-network=stem]";
        const readBook = () => evaluate("import(chrome.runtime.getURL('local-store.js')).then(module => module.load())");
        await seeBalance("stem", "1000");
        if (publicProfile.ckb.rpc) {
            await seeBalance("ckb", "1000");
        }
        assert.equal(await evaluate("document.documentElement.scrollHeight === innerHeight"), true);
        await capture("balance");
        await click("Send Stem");
        await see("Studio account · Spendable balance · 1,000 CKB");
        assert.equal(await evaluate("document.querySelector('#stem-amount').getAttribute('aria-describedby')"), "payment-source");
        await fill("#stem-recipient", testPayment.recipientAddress);
        await fill("#stem-amount", "650");
        await capture("payment-send");
        await evaluate(`(() => {
            window.normalFetch = fetch;
            window.fetch = async (url, config) => {
                const response = await normalFetch(url, config);
                if (!config?.body || JSON.parse(config.body).method !== "stem_finality") return response;
                const packet = await response.json();
                const proof = packet.result.proof;
                packet.result.proof = (proof.startsWith("00") ? "ff" : "00") + proof.slice(2);
                return new Response(JSON.stringify(packet), { headers: { "content-type": "application/json" } });
            };
        })()`);
        await click("Review payment");
        await until("altered certificate rejected", () => evaluate("document.querySelector('[role=alert]')?.textContent"));
        assert.deepEqual((await readBook()).stemReceipts, []);
        await evaluate("void (window.fetch = normalFetch)");
        await click("Review payment");
        await see("Review Stem payment");
        await expand("Transaction details");
        await see("Certified input height");
        await see("349.99 CKB");
        await capture("payment-review");
        const txid = await evaluate("document.querySelector('main details dl:last-of-type dd:last-child').textContent");
        assert.match(txid, /^0x[a-f0-9]{64}$/);
        await evaluate(`void (window.fetch = async (url, config) => {
            const response = await normalFetch(url, config);
            if (!config?.body || JSON.parse(config.body).method !== "stem_cellProofs") return response;
            const packet = await response.json();
            const decode = hex => new TextDecoder().decode(Uint8Array.from(hex.match(/../g), byte => parseInt(byte, 16)));
            const rows = JSON.parse(decode(packet.result.value));
            const proof = rows[0].proof;
            rows[0].proof = proof.slice(0, 2) + (proof.slice(2, 4) === "00" ? "ff" : "00") + proof.slice(4);
            packet.result.value = [...new TextEncoder().encode(JSON.stringify(rows))].map(byte => byte.toString(16).padStart(2, '0')).join('');
            return new Response(JSON.stringify(packet), { headers: { "content-type": "application/json" } });
        })`);
        await click("Sign and send");
        await until("invalid approval proof rejected", () => evaluate("document.querySelector('[role=alert]')?.textContent"));
        assert.deepEqual((await readBook()).stemReceipts, []);
        await evaluate(`void (window.fetch = (url, config) => {
            if (!config?.body || JSON.parse(config.body).method !== "stem_submit") return normalFetch(url, config);
            window.intercepted = JSON.parse(config.body).params[0];
            return Promise.reject(new TypeError("simulated disconnection"));
        })`);
        await click("Sign and send");
        await see("Signed · submission unverified");
        const [signed] = (await readBook()).stemReceipts;
        assert.equal(signed.hash, txid);
        assert.equal(signed.transaction, await evaluate("window.intercepted"));
        assert.equal(signed.inputs.length, 2);
        await capture("payment-retry");
        await refresh();
        await see("Local wallet locked");
        await unlock(password);
        await click("Payment history", stemCard);
        await click("View receipt");
        await click("Retry same transaction");
        await see("Transaction submitted");
        await until("Stem execution proof", async () => {
            await click("Refresh status");
            await sleep(400);
            return evaluate("document.querySelector('h1').textContent === 'Transaction confirmed'");
        });
        await capture("payment-confirmed");
        const [confirmed] = (await readBook()).stemReceipts;
        assert.equal(confirmed.transaction, signed.transaction);
        assert.equal(confirmed.hash, txid);
        const sdk = await import(pathToFileURL(join(extension, "stem-sdk/stem_wasm.js")));
        await sdk.default({ module_or_path: await readFile(join(extension, "stem-sdk/stem_wasm_bg.wasm")) });
        const transaction = sdk.decodeTransaction(walletBytes(signed.transaction));
        try {
            assert.equal(walletHex(transaction.id(walletBytes(profile.stem.network))), txid);
            assert.equal(transaction.inputCount, 2);
            assert.equal(transaction.outputCount, 2);
            const payee = transaction.output(0);
            const change = transaction.output(1);
            try {
                assert.equal(payee.capacity, 65_000_000_000n);
                assert.equal(change.capacity, 34_999_000_000n);
                assert.equal(transaction.seal(0).length, 65);
            } finally { payee.free(); change.free(); }
        } finally { transaction.free(); }
        await click("‹ Payment history");
        await capture("payment-history");
        await click("‹ Local wallet");
        await click("Refresh balance", stemCard);
        await seeBalance("stem", "349.99");
        await refresh();
        await see("Local wallet locked");
        await unlock(password);
        await click("Payment history", stemCard);
        await see("Transaction confirmed");
        await writeFile(join(output, "payment.json"), JSON.stringify(confirmed, null, 2) + "\n");
        console.log(`Chromium certified STEM payment ${txid}, verified both inputs and execution, rejected altered proof data before review and signing, and restored the exact retry.`);
    }

    async function messages() {
        assert.equal(await evaluate("document.querySelectorAll('#nav button').length"), 3);
        await click("Approval inbox", "#nav");
        await click("Contract requests", ".wallet-subnav");
        await until("active contract requests", () =>
            evaluate('document.querySelector(".wallet-subnav [aria-current=page]")?.dataset.walletSubpage === "contracts"'));
        await click("Connections", "#nav");
        await click("Website connections", ".wallet-subnav");
        await until("active website connections", () =>
            evaluate('document.querySelector(".wallet-subnav [aria-current=page]")?.dataset.walletSubpage === "websites"'));
        await click("Local wallet", "#nav");
        await see("Studio account");
        const proofs = [];
        async function record(chain, claims) {
            await click("Sign message");
            await see("Message signed");
            if (chain === "stem") await capture("signed");
            const challenge = claims.nonce;
            await click("Save proof file");
            const path = join(downloads, `stem-message-${challenge.slice(-8)}.json`);
            const result = JSON.parse(await until(`${chain} proof download`, () => readFile(path, "utf8")));
            assert.deepEqual(result.claims, claims);
            assert.equal(verifyMessage(result, publicProfile).status, "current");
            proofs.push(result);
            await click("‹ Local wallet");
            return path;
        }

        await expand("Wallet tools");
        await click("Review a message");
        const literal = "Confirm receipt of the workshop invoice.\nReference STUDIO-204\nExact spacing:  two spaces.";
        await fill("main textarea", literal);
        await click("Review message");
        await see("Review message signature");
        assert.equal(await evaluate("document.querySelector('.literal').textContent"), literal);
        await capture("review");
        const challenge = await evaluate("[...document.querySelectorAll('dd')].at(-1).textContent");
        await click("Sign message");
        await see("Message signed");
        await click("Save proof file");
        const ckbPath = join(downloads, `stem-message-${challenge.slice(-8)}.json`);
        const ckbProof = JSON.parse(await until("CKB proof download", () => readFile(ckbPath, "utf8")));
        assert.equal(ckbProof.claims.message, literal);
        assert.equal(ckbProof.claims.address, ckb);
        assert.equal(verifyMessage(ckbProof, publicProfile).status, "current");
        await copied('button[title="Copy proof JSON"]', "Proof copied.", JSON.stringify(ckbProof));
        proofs.push(ckbProof);
        await click("‹ Local wallet");

        const request = { ...createMessage(publicProfile, "stem", stem, "Confirm the workshop handoff.\nSupply desk · 16:30"),
            origin: "https://studio.example" };
        await expand("Wallet tools");
        await click("Review a message");
        await fill("main section:nth-of-type(2) textarea", JSON.stringify(request));
        await click("Review imported request");
        await see("https://studio.example");
        await record("stem", request);

        await refresh();
        await see("Local wallet locked");
        await click("Verify a proof");
        await file(ckbPath);
        await click("Verify proof");
        await see("Valid signature");
        await capture("verify");
        await click("Verify another proof");
        await fill("main textarea", JSON.stringify({ ...ckbProof, claims: { ...ckbProof.claims, message: literal + "!" } }));
        await click("Verify proof");
        await see("Invalid message signature");
        await click("‹ Local wallet");
        await unlock("incorrect browser password");
        await see("Incorrect password or damaged wallet");
        await unlock(password);
        assert.equal(await receiveAddress("ckb"), ckb);
        assert.equal(await receiveAddress("stem"), stem);
        const saved = await evaluate("import(chrome.runtime.getURL('local-store.js')).then(module => module.load())");
        assert.equal(saved.accounts[1], "Studio account");
        assert.equal(saved.account, 1);
        assert.equal(saved.vault.format, "stem-wallet-browser-vault-v1");
        assert.equal(JSON.stringify(saved).includes(fixturePhrase), false);
        await evaluate("(() => { const now = Date.now; Date.now = () => now() + 301_000; try { window.dispatchEvent(new Event('pointerdown')); } finally { Date.now = now; } })()");
        await see("Local wallet locked");
        await unlock(password);
        await expand("Wallet tools");
        await click("Lock wallet");
        await see("Local wallet locked");
        await writeFile(join(output, "android-fixture.json"), JSON.stringify({ profile, proofs, account: 1 }));
        await cdp("Page.navigate", { url: "about:blank" });
        await cdp("Storage.clearDataForOrigin", { origin: new URL(home).origin, storageTypes: "indexeddb" });
        await refresh();
        await click("Create wallet");
        await see("Save your recovery phrase");
        await fill("main input[type=password]", password);
        await evaluate(`document.querySelectorAll('main input[type=password]')[1].value = ${JSON.stringify(password)};
            document.querySelector('main input[type=checkbox]').checked = true;`);
        await click("Create wallet");
        await see("Network disconnected");
        assert.equal(await evaluate("document.querySelector('.phrase') === null"), true);
        await refresh();
        await see("Local wallet locked");
        await unlock(password);
        await see("Network disconnected");
        console.log("Offline Chromium created and restored encrypted wallets and exported CKB and Stem message proofs.");
    }

    if (testPayment?.chain === "stem") await stemPayments();
    else if (testPayment) await payments();
    else await messages();
} finally {
    socket?.close();
    stop();
}
