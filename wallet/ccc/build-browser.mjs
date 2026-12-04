import { build } from "esbuild";
import { cp, mkdir, readFile, readdir, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { readDocument, readProfile } from "./browser-crypto.mjs";

const here = dirname(fileURLToPath(import.meta.url));

async function bundledNotices(outputs) {
    const packages = new Set();
    const marker = "node_modules/";
    for (const output of Object.values(outputs)) {
        for (const [input, { bytesInOutput }] of Object.entries(output.inputs)) {
            const start = input.lastIndexOf(marker) + marker.length;
            if (!bytesInOutput || !input.includes(marker)) continue;
            const parts = input.slice(start).split("/");
            const name = parts.slice(0, parts[0].startsWith("@") ? 2 : 1).join("/");
            packages.add(input.slice(0, start) + name);
        }
    }
    return Promise.all([...packages].sort().map(async path => {
        const manifest = JSON.parse(await readFile(join(path, "package.json"), "utf8"));
        const files = (await readdir(path)).filter(name => /^(licen[cs]e|copying|notice)(\.(txt|md))?$/i.test(name));
        const texts = await Promise.all(files.map(file => readFile(join(path, file), "utf8")));
        return [`${manifest.name} ${manifest.version} (${manifest.license ?? "see package license"})`, manifest.homepage, ...texts]
            .filter(Boolean).join("\n\n");
    }));
}

export async function buildBrowser(output, stemSdk = process.env.STEM_WALLET_WASM_DIR) {
    const source = resolve(here, "../browser");
    const root = resolve(output);
    if (root === source || root.startsWith(source + "/")) throw new Error("Build into a directory outside wallet/browser.");
    const presetPath = process.env.STEM_WALLET_NETWORK_PROFILE;
    const preset = presetPath ? readProfile(readDocument(await readFile(presetPath, "utf8"))) : null;
    if (presetPath && !preset.ckb.rpc && !(stemSdk && preset.stem.rpc)) {
        throw new Error("The bundled wallet profile needs a usable CKB node or a Stem node with the Stem SDK.");
    }
    await mkdir(root, { recursive: true });
    await cp(source, root, { recursive: true });
    await Promise.all([
        cp(join(here, "../android/app/src/main/res/font/geist_regular.ttf"), join(root, "geist_regular.ttf")),
        cp(join(here, "../android/app/src/main/res/font/geist_semibold.ttf"), join(root, "geist_semibold.ttf")),
        cp(join(here, "../android/app/src/main/assets/FONT-LICENSE.txt"), join(root, "FONT-LICENSE.txt")),
    ]);
    if (stemSdk) {
        const wasmDirectory = join(root, "stem-sdk");
        await mkdir(wasmDirectory, { recursive: true });
        await Promise.all(["stem_wasm.js", "stem_wasm_bg.wasm", "LICENSE"].map(name =>
            cp(join(stemSdk, name), join(wasmDirectory, name))));
    }
    await writeFile(join(root, "browser-build.js"), `export const hasStemSdk = ${Boolean(stemSdk)};\n` +
        `export const recommendedProfile = ${JSON.stringify(preset)};\n`);
    const options = { bundle: true, platform: "browser", format: "esm", target: "chrome120",
        minify: true, legalComments: "linked", metafile: true };
    const [crypto, ripple, qr] = await Promise.all([
        build({ ...options, entryPoints: [join(here, "browser-crypto.mjs")], outfile: join(root, "wallet-crypto.js") }),
        build({ ...options, entryPoints: [join(here, "node_modules/@material/web/ripple/ripple.js")],
            outfile: join(root, "material-ripple.js") }),
        build({ ...options, entryPoints: [join(here, "node_modules/qrcode-generator/dist/qrcode.mjs")],
            outfile: join(root, "transfer-qr.js") }),
    ]);
    const notices = await bundledNotices({ ...crypto.metafile.outputs, ...ripple.metafile.outputs, ...qr.metafile.outputs });
    await writeFile(join(root, "THIRD-PARTY-NOTICES.txt"), notices.join("\n\n") + "\n");
    return root;
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
    console.log(await buildBrowser(process.argv[2] ?? resolve(here, "../../target/wallet-browser/extension")));
}
