import { spawn, spawnSync } from "node:child_process";
import { createHash, X509Certificate } from "node:crypto";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { buildBrowser } from "../wallet/ccc/build-browser.mjs";

const [chrome, serial, relay, output, firstSite, otherSite, certificate, scenario] = process.argv.slice(2);
const extension = join(output, "fixture-extension");
const chromeProfile = join(output, "chrome");
const downloads = join(output, "downloads");
const app = "org.stem.wallet.dev.acceptance";

async function wait(label, run, timeout = 55_000) {
    const end = Date.now() + timeout;
    let last;
    while (Date.now() < end) {
        const result = await run().catch(error => { last = error; return null; });
        if (result) return result;
        await sleep(220);
    }
    throw new Error("Timed out waiting for " + label, { cause: last });
}

function readDevice(file) {
    const result = spawnSync("adb", ["-s", serial, "shell", "-T", "run-as", app, "cat", "files/browser-peer-" + file],
        { encoding: "utf8", maxBuffer: 2 * 1024 * 1024, timeout: 3500 });
    return result.status === 0 ? result.stdout : null;
}

function signal(name, contents = "{}") {
    const destination = "files/wallet-devnet-browser-peer-" + name + ".json";
    const cmd = `run-as ${app} sh -c 'cat > ${destination}.tmp && mv ${destination}.tmp ${destination}'`;
    const result = spawnSync("adb", ["-s", serial, "shell", "-T", cmd], { input: contents, encoding: "utf8", timeout: 5000 });
    if (result.status !== 0) throw new Error("Unable to write Android test response " + name);
}

async function recoverMessageOwner(proof) {
    const [{ secp256k1 }, { blake2b }] = await Promise.all([
        import("../wallet/ccc/node_modules/@noble/curves/secp256k1.js"),
        import("../wallet/ccc/node_modules/@noble/hashes/blake2.js"),
    ]);
    const claims = proof.claims;
    const settings = { dkLen: 32, personalization: Buffer.from("ckb-default-hash") };
    const digest = blake2b.create(settings);
    digest.update(Buffer.from("STEM Wallet\0Literal Message Proof\0v1\0"));
    digest.update(Uint8Array.of(claims.chain === "ckb" ? 1 : 2));
    digest.update(Buffer.from(claims.genesis.slice(2), "hex"));
    const validity = Buffer.alloc(16);
    validity.writeBigUInt64LE(BigInt(claims.issued_at), 0);
    validity.writeBigUInt64LE(BigInt(claims.expires_at), 8);
    digest.update(validity);
    for (const field of ["address", "origin", "nonce", "message"]) {
        const data = Buffer.from(claims[field], "utf8");
        const length = Buffer.alloc(4);
        length.writeUInt32LE(data.length);
        digest.update(length);
        digest.update(data);
    }
    const signature = Buffer.from(proof.signature.slice(2), "hex");
    const recovered = Buffer.concat([signature.subarray(64), signature.subarray(0, 64)]);
    const publicKey = secp256k1.recoverPublicKey(recovered, digest.digest(), { prehash: false });
    return "0x" + Buffer.from(blake2b(publicKey, settings).subarray(0, 20)).toString("hex");
}

function connection(socket) {
    let next = 0;
    const queue = new Map();
    socket.addEventListener("message", event => {
        const response = JSON.parse(event.data);
        const task = queue.get(response.id);
        if (!task) return;
        queue.delete(response.id);
        clearTimeout(task.timer);
        if (response.error) task.reject(new Error(response.error.message));
        else task.resolve(response.result);
    });
    return (method, params = {}) => new Promise((resolve, reject) => {
        const id = ++next;
        const timer = setTimeout(() => {
            queue.delete(id);
            reject(new Error("Unanswered Chrome command " + method));
        }, 8000);
        queue.set(id, { resolve, reject, timer });
        socket.send(JSON.stringify({ id, method, params }));
    });
}

await mkdir(downloads, { recursive: true });
await buildBrowser(extension);
const manifestPath = join(extension, "manifest.json");
const manifest = JSON.parse(await readFile(manifestPath, "utf8"));
// Headless Chrome has no permission dialog. Install a test copy with this fixture's relay host granted.
const targetRelay = new URL(relay);
manifest.host_permissions = [`${targetRelay.protocol}//${targetRelay.hostname}/*`];
await writeFile(manifestPath, JSON.stringify(manifest));
const id = createHash("sha256").update(extension).digest("hex").slice(0, 32)
    .replace(/./g, digit => String.fromCharCode(97 + Number.parseInt(digit, 16)));
const home = "chrome-extension://" + id + "/index.html";

const tls = certificate ? new X509Certificate(await readFile(certificate)) : null;
const trust = tls ? ["--ignore-certificate-errors-spki-list=" +
    createHash("sha256").update(tls.publicKey.export({ format: "der", type: "spki" })).digest("base64")] : [];
const browser = spawn(chrome, [
    "--headless=new", "--no-sandbox", "--disable-gpu", "--no-first-run", "--no-default-browser-check",
    "--remote-debugging-port=0", "--user-data-dir=" + chromeProfile, "--load-extension=" + extension,
    "--force-device-scale-factor=1", "--window-size=1440,900", ...trust, "about:blank",
], { stdio: ["ignore", "ignore", "ignore"] });
browser.on("error", error => { console.error(error.message); process.exitCode = 1; });
const endBrowser = () => browser.kill("SIGTERM");
process.once("SIGTERM", endBrowser);

let socket;
try {
    const port = await wait("Chrome", async () => (await readFile(join(chromeProfile, "DevToolsActivePort"), "utf8")).split("\n")[0], 25_000);
    const endpoint = "http://127.0.0.1:" + port;
    const tab = await wait("Chrome tab", async () =>
        (await (await fetch(endpoint + "/json/list")).json()).find(target => target.type === "page"));
    socket = new WebSocket(tab.webSocketDebuggerUrl);
    await new Promise((resolve, reject) => {
        socket.addEventListener("open", resolve, { once: true });
        socket.addEventListener("error", reject, { once: true });
    });
    const cdp = connection(socket);
    async function evaluate(expression) {
        const result = await cdp("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true, userGesture: true });
        if (result.exceptionDetails) throw new Error(result.exceptionDetails.exception?.description ?? result.exceptionDetails.text);
        return result.result.value;
    }
    const see = text => wait(text, () => evaluate(`document.body.innerText.includes(${JSON.stringify(text)})`));
    const findButton = (label, selector) => `Array.from(document.querySelectorAll(${JSON.stringify(selector + " button")}))` +
        `.find(button=>button.textContent===${JSON.stringify(label)}&&!button.disabled)`;
    async function click(label, selector = "#main") {
        const find = findButton(label, selector);
        await wait("button " + label, () => evaluate(`Boolean(${find})`));
        await evaluate(`(${find}).click()`);
    }
    async function input(selector, value) {
        await evaluate(`(() => { const input = document.querySelector(${JSON.stringify(selector)});
            input.focus(); input.value = ${JSON.stringify(value)}; })()`);
    }
    async function file(name, packet, selector = '#main input[type="file"]') {
        const path = join(output, name);
        await writeFile(path, packet);
        const { root } = await cdp("DOM.getDocument");
        const { nodeId } = await cdp("DOM.querySelector", { nodeId: root.nodeId, selector });
        await cdp("DOM.setFileInputFiles", { nodeId, files: [path] });
    }
    async function screenshot(name, width = 1440) {
        await evaluate("document.fonts.ready.then(() => true)");
        await sleep(200);
        const metrics = await evaluate("({width: innerWidth, height: innerHeight, scale: devicePixelRatio, zoom: visualViewport.scale})");
        if (metrics.scale !== 1 || metrics.zoom !== 1 || metrics.width !== width || metrics.height !== 900) {
            throw new Error("Chrome viewport is not at 100%.");
        }
        const image = await cdp("Page.captureScreenshot", { format: "png" });
        await writeFile(join(output, "browser100-" + name + ".png"), Buffer.from(image.data, "base64"));
    }
    async function load() {
        const page = await cdp("Page.navigate", { url: home });
        if (page.errorText) throw new Error(page.errorText);
        await see("StemKey");
    }
    async function reload() {
        const previous = await evaluate("performance.timeOrigin");
        await cdp("Page.reload", { ignoreCache: true });
        await wait("new extension document", () => evaluate(`performance.timeOrigin !== ${previous}`));
        await see("StemKey");
    }
    await cdp("Page.enable");
    await cdp("Emulation.setDeviceMetricsOverride", { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false });
    await cdp("Page.setDownloadBehavior", { behavior: "allow", downloadPath: downloads });
    await load();

    async function receivingCodeFlow() {
        const transfer = JSON.parse(await wait("Android receiving code", async () => readDevice("transfer-invite.json")));
        if (transfer.relay !== relay || !transfer.code.startsWith("STX1.")) throw new Error("Wrong Android receiving code.");
        await click("Contract requests", "nav");
        await click("Send with receiving code");
        await input("main input[type=url]", relay);
        await input("main input[type=text]", transfer.code);
        await file("transfer-request.json", JSON.stringify(transfer.document));
        await click("Send encrypted transfer");
        const waiting = "Waiting for the other device to save the transfer.";
        await see(waiting);
        await reload();
        await see(waiting);
        await click("Open request");
        await see(waiting);
        await screenshot("transfer-sent");
        signal("transfer-uploaded");
        await see("Received on the other device");
        await click("Done");

        await click("Receive a contract");
        await input("main input[type=url]", relay);
        await click("Create receiving code");
        const code = () => evaluate("document.querySelector('.transfer-code')?.value");
        const created = await wait("Chromium receiving code", code);
        await reload();
        await click("Receive a contract");
        if (await wait("restored receiving code", code) !== created) throw new Error("The receiving code changed after reloading.");
        const qr = await wait("receiving QR image", () => evaluate("document.querySelector('canvas.transfer-qr')?.toDataURL('image/png')"));
        await screenshot("transfer-code");
        signal("transfer-browser-invite", JSON.stringify({ relay, code: created, png: qr.slice(qr.indexOf(",") + 1) }));

        const expected = JSON.parse(await wait("Android uploaded signatures", async () => readDevice("transfer-signatures.json")));
        await click("Check for transfer");
        await see("Matches a request you sent with a receiving code.");
        await see(expected.txId);
        await screenshot("transfer-signatures");
        await reload();
        await click("Receive a contract");
        await click("Review received contract");
        await see(expected.txId);
        await evaluate(`(() => {
            const transaction = IDBDatabase.prototype.transaction;
            window.restoreTransferStorage = () => { IDBDatabase.prototype.transaction = transaction; };
            IDBDatabase.prototype.transaction = function (...args) {
                const result = transaction.apply(this, args);
                if (this.name === "stem-wallet-contract-transfers" && args[1] === "readwrite") queueMicrotask(() => result.abort());
                return result;
            };
        })()`);
        await click("Save received signatures");
        await wait("failed browser save", () => evaluate('Boolean(document.querySelector("main [role=alert]"))'));
        await evaluate("window.restoreTransferStorage()");
        if (await evaluate(`Boolean(${findButton("Download signatures", "#main")})`)) throw new Error("Failed save appeared committed.");
        signal("transfer-save-failed");
        await wait("Android confirmed no receipt", async () => readDevice("transfer-no-receipt"));
        await click("Save received signatures");
        await see("Download signatures");
        await reload();
        await see("Saved code transfers");
        await click("Open saved transfer");
        await click("Download signatures");
        const saved = JSON.parse(await wait("downloaded signatures", () => readFile(join(downloads, "stem-contract-signatures.json"), "utf8")));
        if (JSON.stringify(saved) !== JSON.stringify(expected) || saved.broadcast !== false || saved.signedGroups.length !== 2) {
            throw new Error("The browser changed the signatures or transaction.");
        }
        signal("transfer-downloaded", JSON.stringify(saved));
        const { identifier } = await cdp("Page.addScriptToEvaluateOnNewDocument", { source: `Object.defineProperty(navigator, "language", { value: "zh-CN" })` });
        await reload();
        await click("打开传输记录");
        await wait("ready Chinese download action", () => evaluate(`Boolean(${findButton("下载签名", "#main")})`));
        await screenshot("transfer-signatures-zh");
        await cdp("Emulation.setEmulatedMedia", { features: [{ name: "prefers-color-scheme", value: "light" }] });
        await screenshot("transfer-signatures-zh-light");
        await cdp("Emulation.setDeviceMetricsOverride", { width: 320, height: 900, deviceScaleFactor: 1, mobile: false });
        if (!await evaluate("document.documentElement.scrollWidth <= innerWidth")) throw new Error("The transfer view overflows at 320px.");
        await screenshot("transfer-signatures-zh-narrow", 320);
        await cdp("Page.removeScriptToEvaluateOnNewDocument", { identifier });
        console.log("Chromium and Android exchanged a contract and two signatures without pairing, with delivery and review restored after reload.");
    }

    async function pairedFlow() {
        await click("Paired devices", "nav");
        await see("HTTPS relay address");
        await input("main input", relay);
        await click("Save relay");
        await see("Pairing code from phone");

        const invitation = await wait("Android pairing invite", async () => readDevice("invitation"));
        await input("main textarea", invitation.trim());
        await click("Join device");
        await see("Confirm on both devices");
        const comparison = await wait("Android comparison code", async () => readDevice("comparison"));
        if (comparison.trim() !== await evaluate('document.querySelector(".code")?.textContent')) throw new Error("Comparison codes differ.");
        await screenshot("compare");
        await click("Codes match");
        await see("Waiting for the phone to confirm.");
        await load();
        await see("Waiting for the phone to confirm.");
        if (await evaluate('document.body.innerText.includes("Connected devices")')) throw new Error("Paired before phone confirmation.");
        signal("confirmed");
        await see("Connected devices");
        console.log("Chromium and Android confirmed the same pairing, including browser reload");

        async function websiteFlow(site, other) {
            async function visit(url) {
                const page = new URL("/browser", url).href;
                const result = await cdp("Page.navigate", { url: page });
                if (result.errorText) throw new Error(result.errorText);
                await wait("HTTPS fixture", () => evaluate(`location.href === ${JSON.stringify(page)} && Boolean(window.fixture?.send)`));
            }
            const external = (action, content) => evaluate(`fixture.send(${JSON.stringify(id)}, ${JSON.stringify({
                protocol: "stem-wallet-browser/1", action, ...content,
            })})`);
            const submit = (id, method, params) => external("submit", { call: { id, method, params } });
            async function invoke(id, method, params = {}) {
                const ticket = await submit(id, method, params);
                if (ticket.id !== id || !["pending", "ready"].includes(ticket.state)) throw new Error(JSON.stringify(ticket));
                const status = await wait(method + " from Android", async () => {
                    const reply = await external("status", { id });
                    if (reply.error) throw new Error(reply.error);
                    return reply.state === "ready" ? reply : null;
                });
                if (status.response.id !== id) throw new Error("Wrong website response ID.");
                return status.response;
            }
            async function read(id, method, params = {}) {
                const response = await invoke(id, method, params);
                await external("release", { id });
                return response;
            }
            async function allow(origin) {
                await click("Website connections", "nav");
                await input("main input[type=url]", origin);
                await click("Allow website");
                await see(new URL(origin).origin);
            }
            await allow(site);
            await screenshot("website-settings");
            await visit(other);
            const denied = await submit("unlisted", "accounts", {});
            if (!denied.error?.includes("Enable this website")) throw new Error("Unlisted origin could reach the phone.");
            await load();
            await allow(other);
            await visit(site);
            if (scenario === "funding") {
                const fixture = JSON.parse(await wait("funding fixture", async () => readDevice("website-funding.json")));
                const protocol = "stem-wallet-funding/1";
                const base = chain => ({ chain, genesis: fixture[chain].genesis });
                const capabilities = await read("capabilities", "getCapabilities");
                if (capabilities.result?.funding?.protocol !== protocol || capabilities.result.funding.method !== "getFundingCells") {
                    throw new Error("Funding discovery capability is missing.");
                }
                const plain = await read("connect", "connect", { mode: "personal" });
                if (plain.result?.mode !== "personal" || plain.result.funding) throw new Error("An ordinary connection granted funding access.");
                const unapproved = await read("unapproved", "getFundingCells", base("stem"));
                if (unapproved.result || !unapproved.error?.includes("Approve funding access")) throw new Error("Funding was disclosed without consent.");

                const connection = { mode: "personal", funding: protocol };
                if ((await submit("funding-grant", "connect", connection)).state !== "pending") throw new Error("Upgrade skipped consent.");
                const approved = await read("funding-grant", "connect", connection);
                if (approved.result?.funding !== protocol || approved.result.addresses.stem !== fixture.stem.address) throw new Error("Wrong funding grant.");
                await wait("wallet selected a different account", async () => readDevice("funding-account-switched"));

                const first = (await read("stem-first", "getFundingCells", base("stem"))).result;
                const second = (await read("stem-next", "getFundingCells", { ...base("stem"), cursor: first?.next })).result;
                if (first?.cells?.length !== 32 || second?.cells?.length !== 2 || second.next !== null) throw new Error("Wrong STEM page sizes.");
                const stemCells = [...first.cells, ...second.cells];
                const types = stemCells.filter(row => row.asset).map(row => row.asset);
                if (types.length !== 1 || types[0].kind !== "cappedToken" || types[0].amount !== "75" ||
                    first.address !== fixture.stem.address || second.address !== fixture.stem.address ||
                    new Set(stemCells.map(row => JSON.stringify(row.out_point))).size !== 34) throw new Error("Wrong STEM funding inventory.");
                const ckb = (await read("ckb", "getFundingCells", base("ckb"))).result;
                if (ckb?.address !== fixture.ckb.address || ckb.next !== null ||
                    ckb.cells.map(row => row.capacity).sort().join(",") !== "40000000000,60000000000") throw new Error("Wrong Nervos L1 funding inventory.");
                const wrongCursor = await read("wrong-cursor", "getFundingCells", { ...base("ckb"), cursor: first.next });
                if (!wrongCursor.error?.includes("Read the first page again") || wrongCursor.result) throw new Error("Funding cursor changed networks.");
                await evaluate(`fixture.funding(${stemCells.length}, ${ckb.cells.length})`);
                await screenshot("funding-result");
                await writeFile(join(output, "funding-result.json"), JSON.stringify({ stem: { first, second }, ckb }) + "\\n");

                await visit(other);
                const crossOrigin = await read("other-funding", "getFundingCells", base("stem"));
                if (!crossOrigin.error?.includes("Connect this app first") || crossOrigin.result) throw new Error("A different origin read the funding inventory.");
                await visit(site);
                signal("funding-queried");
                await wait("funding permission revoked on Android", async () => readDevice("funding-revoked"));
                const revoked = await read("revoked", "getFundingCells", base("stem"));
                const identity = await read("identity", "accounts");
                if (revoked.result || !revoked.error?.includes("Approve funding access") ||
                    identity.result?.addresses?.stem !== fixture.stem.address || identity.result.funding) {
                    throw new Error("Funding-only revocation did not preserve the personal connection.");
                }
                await evaluate("fixture.revokeFunding()");
                await screenshot("funding-revoked");
                signal("funding-complete");
                console.log("Funding consent, scope, two chains, pagination and revocation verified through Chromium.");
                return;
            }
            const first = await submit("connect-site", "connect", { mode: "personal" });
            if (first.state !== "pending") throw new Error("The phone skipped origin consent.");
            const collision = await submit("connect-site", "connect", { mode: "space" });
            if (!collision.error?.includes("new ID")) throw new Error("A submitted website operation could be replaced.");
            await visit(site);
            const connection = await invoke("connect-site", "connect", { mode: "personal" });
            if (connection.result?.mode !== "personal" || typeof connection.result.addresses?.stem !== "string") {
                throw new Error("Wrong wallet identity response.");
            }
            await evaluate("fixture.show('Wallet connected')");
            if (scenario === "messages") {
                await external("release", { id: "connect-site" });
                const sample = JSON.parse(await wait("message fixtures", async () => readDevice("website-messages.json")));
                const capability = (await read("message-capability", "getCapabilities")).result?.messages;
                if (capability?.method !== "submitMessage" || capability.format !== "stem-wallet-message-proof-v1") {
                    throw new Error("The wallet did not advertise message signatures.");
                }
                const injected = await read("message-spoofed", "submitMessage", { ...sample.stem, origin: new URL(other).origin });
                if (!injected.error?.includes("Unexpected app request fields") || injected.result) throw new Error("A site injected an origin.");
                const ids = {};
                for (const chain of ["stem", "ckb"]) {
                    const reply = (await read("message-" + chain, "submitMessage", sample[chain])).result;
                    if (reply?.kind !== "message" || reply.state !== "pending" || reply.signed) throw new Error("Message skipped phone review.");
                    ids[chain] = reply.id;
                }
                const pending = (await read("unsigned", "request", { id: ids.stem })).result;
                if (pending?.state !== "pending" || pending.signed) throw new Error("Message was signed before approval.");
                signal("message-pending");
                await wait("two messages signed on the phone", async () => readDevice("message-signed"));

                const proofs = {};
                for (const chain of ["stem", "ckb"]) {
                    const result = (await invoke("proof-" + chain, "request", { id: ids[chain] })).result;
                    const proof = result?.signed;
                    const expected = sample[chain];
                    if (result?.state !== "signed" || proof?.format !== capability.format || !/^0x[0-9a-f]{130}$/.test(proof.signature) ||
                        proof.claims.chain !== chain || proof.claims.genesis !== expected.genesis || proof.claims.message !== expected.message ||
                        proof.claims.nonce !== expected.nonce || proof.claims.origin !== new URL(site).origin ||
                        proof.claims.address !== connection.result.addresses[chain] || proof.claims.expires_at !== result.expiresAt ||
                        (await recoverMessageOwner(proof)) !== sample.owner) throw new Error("The returned message proof did not verify.");
                    const tampered = { ...proof, claims: { ...proof.claims, origin: new URL(other).origin } };
                    if ((await recoverMessageOwner(tampered).catch(() => null)) === sample.owner) throw new Error("An edited message proof verified.");
                    proofs[chain] = proof;
                    await evaluate(`fixture.messageProof(${JSON.stringify(chain === "ckb" ? "Nervos L1" : "STEM")}, ${JSON.stringify(proof.claims.address)})`);
                    await screenshot("message-" + chain);
                }
                await writeFile(join(output, "message-proofs.json"), JSON.stringify(proofs, null, 2) + "\n");
                await visit(other);
                const ticket = await external("status", { id: "proof-stem" });
                const cross = await read("other-proof", "request", { id: ids.stem });
                if (!ticket.error?.includes("unavailable") || !cross.error?.includes("Connect this app first") || cross.result) {
                    throw new Error("Another origin accessed a message proof.");
                }
                await visit(site);
                const recovered = await external("status", { id: "proof-stem" });
                if (JSON.stringify(recovered.response?.result?.signed) !== JSON.stringify(proofs.stem)) throw new Error("Proof lost on navigation.");
                const expiring = { ...sample.stem, title: "One-time access check", nonce: "expiring-workshop-challenge", expiresAt: Math.floor(Date.now() / 1000) + 22 };
                const queued = (await read("expiring", "submitMessage", expiring)).result;
                if (queued?.state !== "pending") throw new Error("Expected a pending short-lived challenge.");
                signal("message-expiring", queued.id);
                await wait("expired message on the phone", async () => readDevice("message-expired"));
                const expired = (await read("expired-result", "request", { id: queued.id })).result;
                if (expired?.state !== "expired" || expired.signed) throw new Error("Expired challenge returned a signature.");
                if (!(await read("disconnect", "disconnect")).result?.disconnected) throw new Error("Failed to disconnect.");
                const removed = await read("removed-proof", "request", { id: ids.stem });
                if (!removed.error?.includes("Connect this app first") || removed.result) throw new Error("A revoked connection accessed a proof.");
                signal("message-complete");
                console.log("Both website message proofs verified independently. Cross-origin and expired requests were rejected.");
                return;
            }
            const body = JSON.parse(await wait("STEM payment fixture", async () => readDevice("website-payment.json")));
            const isContract = body.transaction != null;
            const isCkb = body.chain === "ckb";
            const method = isContract ? "submitTransaction" : "submitPayment";
            const network = await invoke("site-network", "getNetwork");
            if (network.result?.[body.chain] !== body.genesis) throw new Error("Website received the wrong network.");
            const queued = await invoke("queue-payment", method, body);
            if (queued.result?.state !== "pending" || queued.result.signed) throw new Error("Payment did not wait for review.");
            const request = { id: queued.result.id };
            let signed;
            let signedTicket;
            for (let index = 0; index < 8 && !signed; index++) {
                const name = "read-payment-" + index;
                const result = await invoke(name, "request", request);
                if (result.result?.state === "signed") {
                    signed = result.result.signed;
                    signedTicket = name;
                }
                else {
                    await external("release", { id: name });
                    await sleep(1300);
                }
            }
            if (!signed?.txId || !signed.transaction) throw new Error("The website never received its signature.");
            if (isContract) {
                if (signed.protocol !== "stem-wallet-contract/1" || !Number.isInteger(signed.signedGroup) || signed.broadcast !== false) {
                    throw new Error("Unexpected contract signature response.");
                }
                await evaluate(isCkb ? "fixture.ckbContract()" : "fixture.contract()");
            }
            await evaluate(`fixture.show(${JSON.stringify(isContract ? "Wallet signature received" : "Payment signed on your phone")}, ${JSON.stringify(signed.txId)})`);
            await screenshot("website-result");
            await visit(other);
            const stolen = await external("status", { id: signedTicket, origin: new URL(site).origin });
            if (!stolen.error?.includes("unavailable")) throw new Error("A different website read the origin's connection.");
            const scoped = await invoke("attempt-other-website", "request", request);
            if (scoped.result || !scoped.error?.includes("Connect this app first")) throw new Error("Wallet leaked a cross-origin request.");
            await visit(site);
            const resumed = await external("status", { id: signedTicket });
            if (JSON.stringify(resumed.response?.result?.signed?.transaction) !== JSON.stringify(signed.transaction)) {
                throw new Error("The approved website could not recover its exact signed result.");
            }
            if (isContract) {
                const stale = await invoke("stale-contract", method, body);
                if (stale.result?.state !== "pending" || stale.result.id === request.id) throw new Error("Expected a distinct review request.");
            }
            signal("website-signed", JSON.stringify(signed));
            await wait("payment independently certified", async () => readDevice("website-confirmed"));
            if (isContract) await wait("spent inputs rejected", async () => readDevice("website-stale"));
            if ((await invoke("disconnect-site", "disconnect")).result?.disconnected !== true) throw new Error("Phone connection was not revoked.");
            const after = await invoke("after-disconnect", "request", request);
            if (after.result || !after.error?.includes("Connect this app first")) throw new Error("Revoked web grant still worked.");
            signal("website-closed");
            console.log("Browser carried an origin-bound signature and rejected another site and the revoked grant");
        }
        if (scenario === "paired-contract") {
            const request = await wait("contract request fixture", async () => readDevice("contract-request.json"));
            const source = JSON.parse(request);
            await click("Contract requests", "nav");
            await file("contract-request.json", request);
            await click("Send to paired device");
            await see("Delivered to relay");
            await click("Open request", "#main section:first-of-type");
            await see("Matches a request sent to this device.");
            await screenshot("contract-returned");
            await click("Download signatures");
            const signatures = await wait("downloaded contract signatures", () =>
                readFile(join(downloads, "stem-contract-signatures.json"), "utf8"));
            if (JSON.parse(signatures).chain !== source.request.chain || JSON.parse(signatures).broadcast !== false) {
                throw new Error("The downloaded signatures did not match the requested network.");
            }
            await click("Save request");
            await see("Request saved.");
            await reload();
            await see("Saved requests");
            await click("Open request", "#main section:nth-of-type(2)");
            await see("Download signatures");
            await click("‹ Contract requests");
            signal("contract-download", signatures);

            const { identifier } = await cdp("Page.addScriptToEvaluateOnNewDocument", { source:
                'Object.defineProperty(Navigator.prototype, "language", { get: () => "zh-CN" });' });
            await reload();
            await wait("Simplified Chinese locale", () => evaluate('navigator.language === "zh-CN"'));
            await see("已保存的请求");
            await click("打开请求", "#main section:nth-of-type(2)");
            await see("下载签名");
            await screenshot("contract-returned-zh");
            await cdp("Page.removeScriptToEvaluateOnNewDocument", { identifier });
            await reload();

            const remote = await wait("independent contract signature fixture", async () => readDevice("contract-signatures.json"));
            await see("Android contract follow-up");
            await click("Open request", "#main section:first-of-type");
            await see("Return signatures");
            await screenshot("contract-incoming");
            if (source.request.chain === "ckb") {
                const different = { ...JSON.parse(remote), txId: "0x" + "ab".repeat(32) };
                await file("different-signature.json", JSON.stringify(different));
                await click("Send signatures");
                await see("The signature file changes the transaction or its ID.");
            }
            await file("contract-signatures.json", remote);
            await click("Send signatures");
            await see("Contract queued for delivery.");
            const merged = JSON.parse(await wait("Android verification", async () => readDevice("contract-verified")));
            if (merged.signedGroups.length !== 2 || merged.broadcast !== false) throw new Error("Android did not merge both signatures.");
            console.log("Chromium and Android exchanged exact contract requests and independently produced signatures");
        } else if (firstSite && otherSite) {
            await websiteFlow(firstSite, otherSite);
        } else {
            const request = await wait("unsigned certified-input proposal fixture", async () => readDevice("request.json"));
            await click("Approval inbox", "nav");
            await see("Send a proposal");
            await file("request.json", request);
            await click("Send proposal");
            await see("Delivered to relay");
            await click("Open request", "#main section:first-of-type");
            await see("Approval returned from");
            await screenshot("returned");
            await click("Download proposal");
            const returned = await wait("downloaded approval", () => readFile(join(downloads, "stem-space-proposal.json"), "utf8"));
            if (JSON.parse(returned).approvals.length !== 1) throw new Error("Browser did not return the phone's approval.");
            await click("Save request");
            await see("Request saved.");
            signal("download", returned);
            console.log("Browser exported the Android approval for the original proposal");

            const signed = await wait("second reviewed signer fixture", async () => readDevice("approval.json"));
            await load();
            await see("Saved requests");
            await click("Open request", "#main section:first-of-type");
            await see("Return an approval");
            await screenshot("incoming");
            await file("approval.json", signed);
            await click("Send approval");
            await see("Approval queued.");
            await see("ended the pairing.");
            await click("Paired devices", "nav");
            await see("Pair a device");
            if (await evaluate('document.body.innerText.includes("Connected devices")')) throw new Error("Browser still trusts the removed peer.");
            signal("revoked");
            console.log("Browser returned the second signer and honored authenticated phone removal");
        }
    }
    if (scenario === "contract-transfer") await receivingCodeFlow();
    else await pairedFlow();
} finally {
    socket?.close();
    endBrowser();
}
