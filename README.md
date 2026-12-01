# StemKey

A self-custodial wallet for **Stem and CKB**, with an Android app and a Chromium extension.

[Build for Android](#android) · [Load in Chromium](#chromium) · [Connect a network](wallet/README.md#connect-a-deployment)

<p>
  <a href="docs/images/android-assets.png"><img src="docs/images/android-assets.png" width="220" alt="StemKey Android in English and light mode, showing Stem and CKB balances side by side above Send and Receive"></a>
  <a href="docs/images/android-capacity.png"><img src="docs/images/android-capacity.png" width="220" alt="StemKey Android in Simplified Chinese and dark mode, showing a CKB capacity breakdown with exact amounts and a proportional diagram"></a>
</p>

Android assets and CKB capacity details on a test deployment.

## What you can do

- **Send and receive on Stem or CKB.** Manage accounts from one recovery phrase, with separate addresses, balances and activity for each network.
- **Review before signing.** Check the recipient, amount and network fee, then follow the transaction from submission to confirmation.
- **See what you can spend.** Android breaks confirmed capacity down into funds available for ordinary transfers, pending transactions, capacity held in asset or data Cells, and immature CKB mining rewards.
- **Work with connected apps.** Use Chromium for local signing, message proofs and supported website requests. Pair with Android to review and approve requests there. Android also supports shared spaces, bridging and staking on supported deployments.

## Run from source

### Android

Use JDK 17, Android SDK 36, NDK `27.1.12297006`, Node.js 20+, Python 3.12+ and rustup. Run these commands from the repository root with an Android device or emulator connected to ADB.

```sh
rustup toolchain install 1.98.1 --profile minimal --target aarch64-linux-android,x86_64-linux-android
rustup toolchain install 1.95.0 --profile minimal --target aarch64-linux-android,x86_64-linux-android
npm ci --prefix wallet/ccc
(cd wallet/android && ./gradlew :app:assembleDebug)
adb install -r wallet/android/app/build/outputs/apk/debug/app-debug.apk
```

Open StemKey, create or restore a wallet, then import a [network profile](wallet/README.md#connect-a-deployment). The first build fetches the pinned Stem SDK source.

### Chromium

Use Node.js 20 or newer and run these commands from the repository root.

```sh
npm ci --prefix wallet/ccc
npm run --prefix wallet/ccc build:browser
```

Open `chrome://extensions`, enable **Developer mode**, and choose **Load unpacked**. Select `target/wallet-browser/extension`. Follow the [Chromium guide](wallet/README.md#use-stemkey-in-chromium) to import a network profile or build with the Stem verifier for direct Stem payments.

## Project resources

- [Wallet guide](wallet/README.md) · Setup, recovery, network profiles, device pairing and transaction flows
- [Acceptance matrix](wallet/TONDI_PARITY.md) · Covered flows and verification results
- [Brand assets](brand/) · Marks, icon mappings and interaction studies
- [Upstream Stem](https://github.com/a19q3/stem) · Protocol and node documentation
- [License](LICENSE)
