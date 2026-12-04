# StemKey

[TondiKey Android 对齐计划](TONDI_PARITY.md)

One BIP39 recovery phrase opens the CKB and Stem sides of the wallet. The first
account uses the CKB derivation path `m/44'/309'/0'/0/0` for both locks. CKB
addresses follow RFC 0021. Stem addresses carry the Stem network ID
and a 20-byte owner argument in a Bech32m payload with prefix `stem`.

The Compose app uses a mineral blue palette with light and dark themes. It carries over
TondiKey's restore, send, review, and receipt interactions and its Geist fonts.
The font license is included in the app. The two balances update separately as
their indexed heights advance. A receipt keeps its row and earlier fields as
its milestones advance. The native Jolteon request port wakes the foreground
wallet when the node commits a new certified height. The wallet coalesces height
changes and falls back to polling if the node's watch endpoint is unavailable.
The app updates immediately when it submits a transaction.
**Assets** shows pending transactions for the selected account across both
networks. Open a single receipt to follow confirmation and settlement, or open
the summary to see the account’s pending transactions. **Open activity** keeps
the existing Activity filters. Use **Clear filters** beside the filter summary
to see both chains in the same account scope. **Recheck status** reads
the current status from the relevant network and keeps the last known status
when a node is unavailable. Resubmitting a signed transaction is a separate
action on the receipt.
**Pay again** on a confirmed payment opens a fresh draft with the original
recipient addresses, fungible asset Types, and separate CKB choices. Enter
new amounts. For a receipt with a collectible, use **New payment to this
address** or **New payment to these addresses** to reuse the addresses and
fungible assets, then choose any collectibles for the new payment.
Open the recipient details in a payment draft or tap the recipient address
on its receipt to save a name for that address.
The contact is shared by the signing accounts of that wallet on its network.
In **Manage Cells**, use **Clear selection** to
deselect all Cells before reviewing a different set.
The Stem height listener notifies receipts and markets independently of
wallet Cell scans. The balance, market depth and trading fee workers keep only
the latest queued height and retain their last successful result while the
node catches up. A failed read retries even when the chain has no new commits.
CKB scans use the indexed block hash and height. If a new block or reorg
invalidates a scan, the wallet keeps the previous balance while it rescans.
Bridge xUDT balances and Spore custody follow the two chain heads independently
of the capacity balance. Returning from a trading form keeps the last verified
market snapshot and order book scroll position as the market refreshes.
An open CLOB cancellation menu holds its row positions, updates remaining
sizes after partial fills, and disables closed orders in place.
Updated Jolteon nodes return each wallet Cell scan from one committed RocksDB
snapshot, so a new block can land while the wallet is reading a large account.
The scan runs outside the consensus queue. Older nodes use the existing
height-pinned pages. The wallet and node bound the scan size and reject
oversized scans without displaying a partial balance.
CKB and Stem receipts progress independently. The wallet merges milestones
from overlapping requests and keeps pending signed transactions in separate
files so receipt updates do not rewrite the transaction bytes. An admitted
transaction can still be retried with the same signed bytes until its source
chain confirms it. A CKB retry first checks whether the node already knows
the transaction.
On updated Jolteon nodes, the wallet searches for up to 16 pending transaction
IDs together and can advance through 256 blocks per request. The search reads
one committed snapshot outside consensus. Each match still needs a committee
certificate and an execution inclusion proof before the receipt shows
**Certified**. Older nodes use individual block lookups. An archive replica
is needed to find executions that ordinary nodes have pruned.

**Activity** puts pending transactions first and groups the rest by date in
the app language. The timeline uses indexed block times when available and
keeps the original time recorded for new local receipts. Rows stay in place
while status changes arrive and regroup when you refresh or reopen Activity.
The filter row above the timeline shows the current network and account scope.
Open it to change the direction, show pending transactions, or find a
transaction or asset.
**All accounts**
includes this wallet's local receipts as well as indexed transactions for the
selected networks. When a certified Stem transfer touches multiple accounts,
the indexed row shows their combined net capacity while the CKB checkpoint is
pending. Open the row for each account's change and the linked wallet receipt.
Use the account name in the Activity toolbar to switch accounts in place. The
picker can search signing and read-only accounts by name or address. The new
scope reloads indexed history and keeps the search and filters. A read-only
account opens its own timeline and can use filters for its network. Its Assets
tab lists configured xUDT and Spore holdings and, on Stem, wrapped xUDT, capped
tokens, and native collectibles. Both signing and read-only accounts group
unconfigured CKB Types by their exact Type hash under **Other CKB holdings**.
Open a group to inspect its Cell count, CKB capacity, Type script, outpoints,
and confirmed Cell activity. Signing accounts can pin a group and find it with
the asset library's **Pinned** filter. Activity search accepts the Type hash
for holdings in the selected account scope. An indexed transaction's asset
changes can open Cell activity even after every Cell of that Type has been
spent. Recently inspected Types also appear in search during that wallet
session. When an asset scan fails, available scans still update and the wallet
marks the retained holdings as incomplete.
In **Activity → Search & filters**, choose **Search by CKB Type script** to
paste the complete script JSON from an explorer or **Copy Type script** in a
wallet transaction. Signing and read-only accounts can search by the exact
script even when they hold none of its Cells. The activity shows Cell counts.
An indexed transaction detail lists the asset changes for each account in its
selected scope. Each row opens the exact Type hash. Unknown types show input and
output Cell counts. Asset activity opened from a transaction includes matching
wallet receipts in the same account scope. Returning from a receipt keeps the
asset filter and list position. From an asset-filtered timeline, the detail shows
the selected asset's net movement, its Type hash on that chain, and the wallet
scope's net CKB capacity. A wallet receipt also opens activity for its recognized
token and collectible types on the receipt's chain. Local rows show the selected
asset's recorded quantity, or the reviewed net change when available. If a CKB
input is unavailable, the wallet leaves the net amount unresolved. Stem
transaction details require an updated archive. The node can
also recover details from its older per-Type history when that history covers
the transaction and the address can be checked within the scan limit.
**Recheck account** refreshes both network balances for the selected signing
account and reloads the current history view. For a read-only account it
checks the watched address and its history. If a node is unavailable or its
index moves backwards, the wallet retains the last loaded data, local
receipts, and payment drafts.
On wide screens, the wallet moves its main tabs to a side rail. Activity shows
the timeline beside the selected transaction or wallet receipt. The receipt
shows its current status next to the amount, with earlier milestones under
**Status history**. Closing a detail returns to the same list position. Narrow
screens show the detail on its own. Changing the window width keeps the active
selection and search in the current wallet session.
Searching by full transaction ID continues through older indexed pages until
it finds the transaction or reaches the end. You can pause and resume the search.
Under **Activity → Filters**, use **Find activity** to find a token or collectible
by name, symbol, or ID. Each match includes its identity and networks. The wallet
searches asset-specific history and displays movements in that asset. On a
Stem deployment with native assets, a complete Type Hash can also find a
previously transferred asset whose name is unavailable. Choose its type to
search. Tokens with unknown precision appear in raw units.

## Build

The wallet SDK is built from Git commit
[`2b534a6eef0f34bf69a7ee92a6eabcc1d7c0f619`](https://github.com/a19q3/stem/commit/2b534a6eef0f34bf69a7ee92a6eabcc1d7c0f619).
`STEM_REVISION` and `SDK.lock` select the source and dependency graph.
The Android build materializes the base in `target/android-wallet-sdk` from Git
objects. On a fresh StemKey checkout, the build fetches the pinned commit
from [the upstream Stem repository](https://github.com/a19q3/stem).
The node requires this branch's wallet query additions. Native Android code
uses the pinned ledger for Stem signing and verification. CCC 1.23.0 assembles
CKB transactions from review data in an isolated local WebView. Rust compares
the exact encoded transaction with the review before signing.

Use JDK 17, Android SDK 36, NDK 27.1.12297006, Node.js 20 or newer, and Rust
1.98.1 with the Android targets.

```sh
rustup target add --toolchain 1.98.1 aarch64-linux-android x86_64-linux-android
npm ci --prefix wallet/ccc
cd wallet/android
./gradlew :app:assembleDebug
```

The debug APK is `app/build/outputs/apk/debug/app-debug.apk`. Use
`-PwalletAbis=x86_64` for an emulator-only build. A release build requires an
HTTPS CKB endpoint. For emulator devnet connections, use the debug APK and
the host address `10.0.2.2`. Android can connect to a Stem HTTPS wallet gateway
or reach a native Jolteon TCP client port over a trusted network.

## Shared interface conventions

| Element | Android and Chromium |
| --- | --- |
| Account and network | Name the selected account. Use **Stem** and **CKB** as ledger labels and **CKB** as the capacity unit. Pair each home balance with its ledger mark and text. |
| Amounts | Use tabular digits for headline balances, locale-aware grouping, and up to eight fractional digits for CKB. Keep the unit beside the value. Reserve a dash for an unknown balance and show its status. |
| Payment source | Place the funding ledger, current account and available capacity together beside the amount. Label a retained value after an unsuccessful refresh. Show the fee and total debit at review. |
| Receive | Keep the selected network, account, QR, address and copy action together. A network change updates both the visible address and the QR payload. |
| Actions | Use a visible verb and a Phosphor icon for Send and Receive. Use a solid mineral-blue face for the primary action, a 48 dp or CSS pixel minimum target, and a visible keyboard focus indicator. |
| Layout | Use dividers between related balances and holdings. Allow long names and amounts to wrap. On Android, stack balances at large text sizes. On a wide screen, scroll the history independently of its title. Android keeps the expanded filters above the records. Chromium restores the selected receipt and list position when returning to history. |

| Color role | Light | Dark |
| --- | --- | --- |
| Background | `#F4F6F9` | `#101923` |
| Text | `#172538` | `#EDF3FC` |
| Supporting text | `#41556D` | `#BBC9DC` |
| Action | `#264E94` | `#ACC8F7` |
| Success | `#17634A` | `#91D5B6` |
| Secondary action fill | `#E8EFF9` | `#1E2D40` |
| Selected surface | `#DFEAF8` | `#243B55` |
| Form surface | `#FFFFFF` | `#172331` |
| Control outline | `#637790` | `#8198B2` |

Use Geist regular for body text and semibold for headings and actions, with system glyph fallback. Related rows share a divider. A form that needs a separate surface uses a 10 dp or CSS pixel radius. Give text fields and action buttons a minimum target height of 48 dp or CSS pixels. Each navigation group exposes one current item with a visible marker. Keyboard focus has its own indicator.

On the Android asset overview, when both ledger balances are unavailable, show one message with a connection action. When just one ledger fails, place the status in that ledger’s row and keep the other balance visible.

## Display preferences

Use **Settings → Preferences → Language** or **Language** on the locked wallet to
choose English, Simplified Chinese, Traditional Chinese, or the device default. The preference also appears
in Android's per-app language settings on Android 13 and later. Changing it
keeps the current wallet and unfinished form entries.

Both Chinese variants cover the main navigation, wallet setup and unlock,
accounts, backups, payment requests, sending and receiving, and transaction
receipts. Wallet names, addresses, and amounts retain their original values.

Use **Settings → Preferences → Appearance** to choose Light, Dark, or System
default. Dark is the initial appearance. The setting applies to each wallet
on this Android installation, including the lock screen.

Buttons change color on press. Navigation uses a short selection transition,
and the balance details animate the depth of the capacity diagram when it
first appears. With Android animations disabled, both the selection marker
and the capacity diagram appear directly in their final state.

## Wallet security and recovery

Choose **Restore wallet** during setup, from the unlock screen, or from
**Settings → Backups & recovery** to use a recovery phrase, encrypted backup
file, Google Drive, or device transfer. With an existing wallet, the restore
opens a separate wallet after confirmation. The phrase form checks
the BIP39 checksum before enabling restoration and accepts 12, 15, 18, 21, or
24 words. Settings and **Backups & recovery** keep their scroll position as
you open and return from related tasks.

The **Assets** screen prompts for an encrypted backup when the wallet has no
recorded copy or backed-up data has changed. **Backups & recovery** shows the
recorded copy's date, how it was recorded, and which sections have changed.
Each wallet records its own successful file or Google Drive export, verified
backup, or restore from an encrypted copy. The status uses the app language and
compares the recorded data with the wallet's current data on this device.

Open **Settings → Wallet security → Biometric unlock** on an Android device
with a strong biometric enrolled. The current wallet password enables the
shortcut for that wallet on this device. Changing the wallet password revokes
the shortcut. The lock screen also accepts the wallet password.

If the wallet locks or restarts during a password change, the lock screen
checks the saved wallet and tells you which password to use. The notice stays
until a successful unlock.

Open **Settings → Wallet security → Passkey unlock** and confirm your current
wallet password. Choose a credential provider that supports the WebAuthn PRF
extension. Once enabled, **Use passkey** appears on the lock screen.
Removing the shortcut or changing the password revokes it on this device.

In **Backups & recovery**, choose **Create passkey backup** to encrypt a
portable file for the enrolled passkey. To restore, open the file from
**Restore wallet → Restore from backup file**, choose **Open with passkey**,
review the wallet details and set a new local password. The receiving
device needs the same passkey and a build configured for the same domain.
Previously exported passkey backups remain usable after a local password change.
You can also choose **Passkey** when saving a Google Drive snapshot and use
that passkey to open the snapshot during recovery.

For a passkey-enabled Android build, set `-PwalletPasskeyRpId=your-domain`
to the HTTPS relying-party domain you operate. Host
`/.well-known/assetlinks.json` there with the
`delegate_permission/common.get_login_creds` relation for the installed
Android package and its signing certificate SHA-256 fingerprint. Configure
debug and release as separate package and certificate entries. The app
uses Credential Manager with required user verification and derives its
backup encryption key locally from the credential's PRF output.
[Android Credential Manager prerequisites](https://developer.android.com/identity/credential-manager/prerequisites)

Open **Settings → Backups & recovery → Save to Google Drive** to upload a
wallet backup to the app's private Drive folder. For a password-protected
snapshot, select **Restore from Google Drive** and enter the wallet password
used when it was saved. The app previews the saved accounts, recipients,
signing work and network before saving with a new local password.

Google Drive requires Google Play services on the device. Enable the Drive
API, configure the OAuth consent screen and register an Android OAuth client
for the installed package (`org.stem.wallet` for release or
`org.stem.wallet.dev` for debug) and its signing certificate SHA-1 in the same
Google Cloud project. The app requests `drive.appdata` access.
[Android client registration](https://developers.google.com/android/guides/client-auth) ·
[Drive application data folder](https://developers.google.com/workspace/drive/api/guides/appdata)

## Sign and verify a message

Open **Settings → Message proofs** and choose CKB or Stem to write a
message. Review the literal text and signing address, then sign and copy the
proof JSON or save it to a file. **Import request** opens a request from a file
or pasted JSON. **Verify proof** checks the exact text and signer offline with
the matching network profile, and reports whether the proof is still current.
Message proofs use a separate signing domain from ledger transactions.

A request is a JSON object with `format` set to `stem-wallet-message-request-v1`,
`chain` set to `ckb` or `stem`, the corresponding `genesis` hash, the full
`address`, a `nonce` of 16 to 128 ASCII letters, digits, hyphens or underscores,
integer Unix seconds `issued_at` and `expires_at`, and the literal `message`.
An imported request can also name a canonical HTTPS `origin`. This identifies
the requested signing context. The wallet treats it as supplied by the requester.
Requests can last up to five minutes and messages can contain up to 4,096 UTF-8
bytes. A `stem-wallet-message-proof-v1` document contains the reviewed `claims`
and a hex-encoded recoverable secp256k1 `signature`. The proof is bound to the
address, network genesis, challenge, validity period and unmodified message.
The native digest and recovery rules are in [message.rs](native/src/message.rs).

Android can also open a message request from a browser or another app.
Use `stemwallet://message/v1?data=<request>`, with the request JSON encoded
as unpadded base64url from its UTF-8 bytes. The lock screen shows a pending
request notice. After unlocking, choose **Review message**. If the request
addresses another saved signing account in the current wallet, the review
offers to switch to that account. A website name carried in the link is
shown as a claim from the requester. After approving the exact message,
save the proof to a file or copy its JSON.

## Connect a deployment

Start a Stem replica with the wallet queries and a CKB node with the Indexer
RPC enabled. Export the profile with the deployed standard CKB secp256k1
Dep Group, deployed Stem Lock Cell and their trusted RPC endpoints.

```sh
python3 wallet/profile.py \
  --genesis /path/to/stem.json --name "Local devnet" \
  --ckb-rpc http://10.0.2.2:8114 --ckb-hrp ckt \
  --ckb-secp-dep "0x<ckb-dep-tx-hash>:0" \
  --stem-host 10.0.2.2 --stem-port 19400 \
  --stem-lock /path/to/stem-lock --stem-lock-dep "0x<stem-lock-tx-id>:0" \
  --checkpoint-type /path/to/checkpoint-type.json > wallet-profile.json
```

Pass `--ckb-genesis` for an unbridged deployment. The optional
`--checkpoint-type` file contains the full CKB Jolteon Checkpoint Type Script
with `hash_type` set to `data2`, as published by the Jolteon checkpoint relay.

For Android HTTPS, start the wallet gateway in Android mode and reverse-proxy
`/android` over HTTPS. Export the Android profile with
`--stem-https-rpc https://example.org/android` in place of the TCP host and port.
The exported profile uses `stem.https_rpc`. A profile with `stem.host` and
`stem.port` connects over the native TCP client port.

```sh
python3 wallet/stem_gateway.py --android --port 8043 --node-port 8041
```

An Android profile can include a CKB light client with
`--ckb-light-config /path/to/ckb-light.json`. The JSON contains `spec`
(the HTTPS chain specification), `sha256` (its digest as 64 lowercase hex
digits), `peer` (the CKB peer ID), and `tunnel` (its WSS endpoint).
Expose a WebSocket tunnel to the CKB P2P port and enable the CKB node's light
client and block filter protocols. StemKey verifies headers and matching
blocks on the phone and serves balances and activity from its local index.
Operations such as resolving untracked Cells can still use the CKB RPC URL.

For Stem's native assets, export both the executable and its live OutPoint
with `--capped-token`, `--capped-token-dep`, `--collectible` and
`--collectible-dep`. Add `--intent-lock` and `--intent-lock-dep` to enable
atomic swaps between capped tokens. In Android, open **Assets → Swap tokens**.
Post an offer, wait for confirmation, and share its signed code. The other
account pastes the code to review and settle. Cancel any still-live offer from
**My offers**.

Open **More → Network → Import network profile** or paste the JSON on
the Network page. The app checks both genesis identities before saving. A
bridged profile also pins the vault Type, burn code
and checkpoint Type to one CKB genesis and one Stem genesis committee. Use an
updated Stem replica started with `--archive` for wallet connections. It can
serve proofs for the live CKB checkpoint while newer Stem blocks change the
SystemRoot, and can track older wallet transactions after extended downtime.
The replica retains the System Patricia nodes from its current state onward.
After upgrading a replica or restoring a state snapshot, use a CKB checkpoint
at or after that Stem height to fetch proofs automatically.

To change servers for the same deployment, edit the CKB RPC URL or the Stem
endpoint in **More → Network**. **Check and save** checks the
CKB genesis and Indexer and the Stem network against the imported profile.
Both nodes must pass before the wallet stores the new endpoints. **Check
connection** tests the current endpoints without writing to the profile.
The same accounts, drafts and receipts remain available after a change.

Open **More → Network → Block explorers** to configure the explorer for
each connected chain. CKB mainnet and testnet use the official explorer when
the profile pins the matching genesis. Leave a URL blank to hide that chain's
explorer links. The choice is stored on this device for that genesis and can
be changed while the nodes are offline.

Receive pages, submitted receipts, indexed activity and asset details can open
public records in the configured explorer. Use an HTTPS base URL and include
the deployment path if the explorer serves multiple networks. CKB uses
`/address/<address>`, `/transaction/<hash>`
and `/xudt/<type-hash>`. A Stem explorer uses `/addresses/<address>`,
`/transactions/<id>` and `/assets/<type-hash>`.

For an xUDT lane, add `--xudt-lanes /path/to/tokens.json`. The file holds an
array of objects with `l1_type` (the full original CKB Type Script),
`l1_dep` (its CKB Cell Dep), `wrapped_dep` (the Stem code OutPoint),
`symbol` and `decimals`. The exporter finds the exact matching asset and
vault in the genesis. The wallet supports the bridge's 16-byte amount profile
with no xUDT extensions. See [Nervos RFC 52](https://github.com/nervosnetwork/rfcs/blob/master/rfcs/0052-extensible-udt/0052-extensible-udt.md).

For standalone xUDT payments, add entries to the optional `ckb.payment_tokens`
array in the network profile. Each entry specifies the complete CKB Type
script in `type`, a direct code Cell OutPoint in `dep`, and the verified
`symbol` and `decimals`. The wallet supports the no-extension, 16-byte amount
format. Open the holding under **Other CKB holdings** or choose **Send → CKB →
Add asset**. The wallet verifies the code Cell against the Type when preparing
and signing each payment.
To request one of these tokens, use **Receive → CKB → Choose asset**, or open
**Receive** from its holding. A configured token can be requested with a zero
balance. The QR code and shared link carry the CKB genesis, the recipient,
the exact Type hash, and the amount in raw units. The payer reviews the request
before it fills a payment draft.
Read-only CKB accounts also show configured xUDT balances and asset activity.
Use **Receive** from the holding or the read-only account to request payment
to its public address. If a token lookup fails, the wallet displays its last
known quantity when available and marks the holdings as incomplete.

Use **Assets → Manage Cells** to combine selected Cells on CKB or Stem.
The wallet returns the capacity after fees to the same account, with one
output per selected xUDT type and one per Spore. This includes configured
standalone xUDTs on CKB. **Input Cells** and **Output Cells** show the
outpoints, capacities and asset amounts in the review and saved receipt.
The wallet checks these facts when it signs.
A selection must reduce the number of Cells.

In a payment review or receipt, open **Funding Cells** to see the exact
inputs, their capacity, and the combined input capacity. The section records
automatic selection, selected-only funding, or explicitly excluded Cells,
and shows when the maximum was requested. The wallet checks the funding
facts against the signed transaction and retains them with the receipt.
Earlier receipts show the input outpoints recorded at the time.

Open **Details** on a balance card to see the selected account’s Cell capacity
at the reported block. The breakdown shows ordinary capacity available for
payments, Cells reserved for pending transactions, capacity held in assets or
data, and immature CKB mining rewards. The ordinary payment amount is
before fees and is subject to transaction size and change rules.
Use **Manage Cells** from the breakdown to open the same chain. Older Stem
replicas that only provide ordinary Cell snapshots show that coverage explicitly.

On **Assets**, open a row under **Tokens & collectibles** to pin a token or
add a held Spore to the collectible showcase. Pins follow the selected
wallet, account and network. A Spore's **View artwork** screen can show its
embedded image or text and a local cover picked from the device. Encrypted
backups include pins and local covers.

From a token or Spore detail, **View activity** shows the matching account's
confirmed transactions, with exact token units or collectible counts. Filter
by network, direction or transaction ID to see the amounts received and spent
in each transaction. An upgraded Stem archive records asset activity from the
first block it indexes after the upgrade. The activity screen shows the indexed
range.

### Assets in shared spaces

Open **Spaces → your vault → Fund with assets** to send configured CKB
xUDT or Spore V2 to the vault address. The treasury shows spendable CKB and the
vault's supported token and collectible holdings.

Choose **New proposal** and select CKB, a token amount, or one Spore. The
review shows the asset, recipient, carried CKB, fee, and any change returned
to the vault. Signers can exchange a proposal file or send it to a paired
device. When enough members approve, submit it from the same review and
follow its confirmation in the receipt. An on-chain time lock applies to the
typed Cells as well as the vault's plain capacity Cells.

### Native Stem vaults

Deploy `stem-shared-vault` in a live Stem code Cell. Export its reviewed code
and OutPoint with `--shared-vault-lock /path/to/stem-shared-vault` and
`--shared-vault-lock-dep 0x<tx-hash>:<index>`. The profile exporter uses
the genesis transaction cycle budget to set the maximum approval threshold.

Open **Spaces → Create space → Stem** and choose **Shared vault**,
**Time lock**, or **Council**. Enter the Stem addresses of the signers and the required count.
Share the vault address from **Receive**, or send capacity from the active
account with **Fund vault**. The address is scoped to the Stem network,
genesis and Lock deployment.

Use **Copy invitation link** to share a CKB or Stem vault policy.
Open the link on Android, then review the derived vault address, network,
approval threshold and signers before saving the space. A link opened while
the wallet is locked is ready to review after unlocking.
An explorer can open the same review with `stemwallet://space/v1?data=<document>`.
Encode the public vault policy, vault spend reference or community reference as unpadded base64url
from its UTF-8 JSON, up to 16 KiB before encoding.

Open **Spaces → Import space or approvals → Find a vault from a transaction**
to recover the policy from a confirmed CKB or certified Stem spend. On Stem,
use an archive node and add the transaction's block height if you know it.
Review the verified input lock, signer list and threshold before saving.

When the network profile includes a capped-token or collectible deployment,
**Fund with assets** sends a holding from the active account to the vault.
**Treasury assets** shows the vault's live holdings. **New proposal** can pay
CKB capacity, send an exact quantity of a capped token, or transfer one
collectible title. Token change returns to the vault. A collectible payout
preserves its Type and carried capacity and leaves the content and editor intact.

Profiles with xUDT or Spore routes also show wrapped xUDT and mapped Spore held
on Stem. Bridge those assets into the active wallet first, then select them
under **Fund with assets**. A vault proposal binds the configured original
asset and its exact Stem Type. Wrapped xUDT change returns to the vault. A
mapped Spore payout transfers the same content and keeps its carried capacity.

Exchange proposals and approvals as files or through device transfers. The
wallet checks the approved inputs and dependencies before broadcast. An asset
proposal binds the live token controller or collectible content to the review.
If that Cell is replaced during approval, create a fresh proposal and collect
approvals again. For timed vaults, the Lock checks the committed parent block
timestamp for all spends. The receipt tracks certified execution on Stem.

### Council decisions

Choose **Spaces → Create space**, select **CKB** or **Stem**, then
choose **Council**. Set the signer addresses and approval threshold for that
network. **New proposal** offers a payment or a resolution. A resolution
records the title and details in the CKB transaction witness or Stem
transaction message and returns the spent CKB to the council after fees.
Enter text that members can publish on-chain.

The review collects approvals and displays signed **Against** and **Abstain**
ballots alongside them. Only approvals authorize a transaction. Export the
proposal to exchange decisions with other signers. Any member with the proposal
can use **Check on-chain result** to verify the exact confirmed transaction
and its approvals. Use a Stem archive to look up a result independently
when your wallet has no certified receipt for it.

**Propose rule change** reviews the old and new signers, the new vault address,
and the Cells being moved. The existing threshold authorizes the move.
CKB rotation supports plain CKB and configured xUDT and Spore V2, with
up to 16 reviewed inputs per proposal. Stem rotation also supports up to 16
inputs and requires a node with the wallet lock snapshot capability. It
preserves the Type, data and carried capacity of configured capped-token
holdings, native collectible titles, wrapped xUDT and mapped Spore. The
wallet checks the entire old vault again before broadcast. After verifying
confirmation, open the updated council and share its address for future
deposits. The previous address retains its own rule for any later deposits.
Encrypted backups carry both definitions and the verified link.

### Asset-backed governance on Stem

The `stem-governance` deployment validates community creation, proposals,
votes, refunds, execution and archival on Stem. Pin its ELF and live program
Cell with `--governance /path/to/stem-governance` and
`--governance-dep 0x<tx-hash>:<index>` when exporting the profile.

Open **Spaces → Create space → Stem → Weighted community** to review and
submit the charter. The community page shows its treasury, proposals and
available actions. Use **Fund treasury** for CKB or **Fund with assets** for
supported tokens and collectibles. To invite another wallet, copy the
invitation link from the community page or export its JSON reference.
The receiving wallet opens the link or chooses **Join community** in
Spaces. It verifies the community's live State Cell against a certified
Stem block and shows the charter and treasury address. The user confirms
**Join community** to save it. Encrypted wallet backups include the saved
community references.

A community may assign voting power to CKB capacity, one fungible Type, or
a set of collectible Types. The proposer supplies voting power, records
the first support vote and posts a refundable proposal deposit. Each vote
locks actual Cells and posts its own refundable deposit. Abstentions count
toward quorum. Support is calculated from votes for and against. Starting a
proposal snapshots its voting rules, and execution honors both the proposal's
and the current community's treasury unlock times.

For a collectible ballot, select the specific works to lock from the eligible
titles held by the active signing account. The review and receipt list the
exact Type hashes for the selected or returned works. If a selected title
becomes unavailable before review, refresh the community and check the selection.

Passing proposals can record a resolution, make a treasury payment, or amend
the charter. Anyone can execute an eligible proposal and archive a completed
proposal after the vote deposits are released. The on-chain rules return the
escrowed assets to their recorded owner with the original Type, data and
capacity. Released votes remain included in the result. The proposal deposit
then returns to the original proposer when the proposal is archived.

The native wallet operations are `governance_location`, `governance_inspect`,
`governance_holdings`, `governance_prepare` and `governance_sign`. A community
reference binds the creation input, deployment, network and genesis. Run the
chain and wallet integration cases with
`cargo test --release -p stem --test native_store governance_`. The Android
development-network case uses `tools/wallet_capped_token_localnet.py --governance`
with the Stem Lock and capped-token programs.

### Capped tokens on Stem

The **Assets** screen lists bridged and native holdings below the account
overview. Use **Tokens**, **Collectibles**, and **Search** to find holdings by
name, symbol, or asset ID. Search results show the chain and Type hash, and
collectibles use compact rows with thumbnails. Opening a result preserves the
query, filters, and browsing position. On wide screens, details open next to
the list. Changing
categories or hiding the selected result with a filter closes its details.
**Pinned** shows the assets saved for the selected account and network.

Tap the plus icon in the asset library to **Create asset**. Switch between
**Fungible token** and **Collectible** on networks that support both programs.
Each form keeps its own entries while you switch types or return from review.
The submission receipt returns you to the matching asset category. A rejected
receipt returns to the same form with its entries intact.

Open **Asset identity** to copy the full Type hashes. Bridged holdings list
the original CKB Type and the corresponding Stem Type. New native token
reviews and receipts include the supply controller Type and the issuance seed
Cell. The seed is the first input that was consumed when the asset was created.
Use the explorer link to look up that Cell's transaction.

Deploy the `stem-capped-token` executable in a live Stem code Cell and export
the reviewed deployment with `--capped-token /path/to/stem-capped-token` and
`--capped-token-dep 0x<tx-hash>:<index>`. Connect an updated replica with the
wallet capped-token scanner. Use an archive replica for transaction history.

Under **Tokens** on **Assets**, open **Capped tokens on Stem**. Creating a
token commits its name, symbol, decimals, optional HTTPS metadata link, initial
amount and cumulative cap. The creating account holds the supply controller.
The wallet shows the quantity issued, in circulation, and burned. The contract
keeps the cap fixed when units are burned. Holders can send and receive units
and view their indexed activity. The send form accepts Stem addresses from
saved recipients, the clipboard, or a QR code. The receive page shows the
address as a QR code and includes the token Type hash. Mint and burn actions
need the controller.

### Native collectibles on Stem

Deploy `stem-collectible` in a live Stem code Cell and export the matching
profile with `--collectible /path/to/stem-collectible` and
`--collectible-dep 0x<tx-hash>:<index>`. Use an updated Stem replica for the
wallet collectible scanner and an archive replica for title activity.

Under **Collectibles** on **Assets**, open **Stem collectibles**.
Browse the gallery by held, created, or pinned work, or search by name or
Type hash. Open a work to inspect its artwork or view its exact asset activity.
**Content, rules & identity** includes the title Type, content Type and the
hash of the displayed content revision. New collectible receipts preserve
these identifiers and the issuance seed for that work.
Use **Artwork options → Choose local cover** to display a device image in the
gallery. Open **View artwork** to switch between the local cover and the
embedded on-chain artwork. Encrypted wallet backups include local covers.
The creator supplies a name, optional embedded artwork, description, links and
properties, and chooses fixed or editable content. The wallet prepares a small
WebP for embedded artwork and shows the on-chain capacity before signing.

The collectible title and its artwork state are separate Cells. Before reviewing
a transfer, the holder can select a saved recipient, scan an address QR code,
or enter an address. The creator's account keeps the ability to update an
editable work. The update review compares the changed title, description,
links, properties and embedded artwork. Unpublished edits are saved in an
encrypted draft on this device for that wallet, account, network and
collectible. Reopen **Edit artwork content** to resume it after locking the
wallet. A draft keeps the on-chain revision it started from. If the revision
changes, discard the draft to edit the latest content. StemKey clears the
draft after saving its signed transaction receipt. Each accepted update increments its
revision, and newly recorded edit receipts keep the text comparison and note
any artwork change. The creator must
hold the title to burn it from the wallet. Burning returns the title capacity,
subject to fees, and permanently records the final revision in the content
Cell. That Cell keeps the capacity needed to store its artwork. These assets
use the native Stem collectible format. The Spore custody workflow is available
through its own configured routes.

For direct CKB payouts, `--vault-code-dep "0x<tx-hash>:0"` pins the deployed
Vault code Cell. An xUDT lane can also include a `payout_gate_dep` OutPoint for
its escrow gate. By default the wallet looks for the live code Cells among
the dependencies of the transactions that created the Vault and escrow Cells.
It checks the code hashes before signing.

For a CKB-origin Spore V2 route, add `--spore-routes /path/to/spores.json`.
Each object in the array contains:

| Field | Deployment value |
| --- | --- |
| `object_id`, `label` | The original 32-byte Spore ID and the wallet label |
| `mailbox_id` | The CKB Mailbox Type ID |
| `mailbox_code`, `mailbox_dep` | The configured Intercell code hash and its CKB OutPoint |
| `escrow_code`, `escrow_dep` | The CKB Spore escrow code hash and OutPoint |
| `endpoint_code`, `endpoint_dep` | The Stem Spore endpoint code hash and OutPoint |
| `spore_dep` | The published Spore V2 code's CKB OutPoint |

OutPoints use `{"tx_hash":"0x…","index":"0x0"}`. The route derives both chain
Scripts and expects an initialized CKB Mailbox and a live Stem endpoint bond.
The exporter adds the genesis guardian roster for imports. Refer to the
[Spore settlement deployment](../OPERATIONS.md#exercise-ckb-spore-settlement)
and the [Spore contract](https://github.com/sporeprotocol/spore-contract).

Pass `--stake-registry-dep "0x<registry-code-tx-hash>:0"` with a stake-backed
genesis. The exporter takes the complete Registry Type from the genesis's
stake trust file. Open **CKB staking and delegation** from **Assets** or from
the CKB balance details. The signed-in view lists the current account’s
validator bonds, delegated principal, and unbonding capacity at one indexed
CKB block. A stake deployment with a configured validator fee fund and a bridge checkpoint also
shows **Stake rewards**. From a read-only CKB account, the staking page shows
validator bonds, delegations, and unbonding principal for the watched Lock.
On reward-enabled deployments it also verifies the accrued balance on Stem.
The reward balance and CKB positions show their respective checked block heights.

For CKB Intercell mailboxes, add `--intercell-mailboxes /path/to/mailboxes.json`.
The file supplies the deployed CKB Mailbox code OutPoint and the Type IDs of
the initialized mailboxes that can send messages.

```json
{
  "dep": { "tx_hash": "0x…", "index": "0x0" },
  "mailboxes": [{ "id": "0x…", "label": "Primary mailbox" }]
}
```

Each outgoing mailbox must use the deployed `Data2` contract and the wallet's
CKB Lock as owner. An empty mailbox list still enables receipt on Stem. The
exporter includes the Intercell code hash and CKB reference guardian roster
from genesis.

## Connect Stem markets

Pass `--markets /path/to/markets.json` when exporting the network profile.
The file pins the Lineage `marker` and `fee_lock`, and lists the deployed
`venues`. Each program entry contains its CKB-personalized Data hash in
`code` and its Stem `dep` OutPoint. A venue supplies `name`, `kind`
(`amm` or `clob`), `base`, `quote`, `head` (Lineage ID), and
`executor`. An AMM also supplies the two-asset `reserve` program and
may include this wallet's funded `position` Lineage ID. CLOB membership and
inventory come from the deployed book. The current closed CLOB contract
supports four funded participants and sixteen resting orders.

For a fresh development deployment, build the six RISC-V programs listed in
`market_seed.py` and generate the genesis and signed registrations from four
wallet public owner arguments. Each wallet shows its 20-byte owner argument
in Settings after importing a network profile. The generator funds reserve
inventory, seeds a bid and an ask, and emits a separate market profile for
each participant.

```sh
python3 wallet/market_seed.py generate \
  --genesis base-genesis.json --contracts /path/to/contracts \
  --operator-key /path/to/private-devnet-key --output /tmp/stem-market \
  --wallet-owner "$OWNER_1" --wallet-owner "$OWNER_2" \
  --wallet-owner "$OWNER_3" --wallet-owner "$OWNER_4"
```

Start the development replicas with the generated `genesis.json`. Use
`market_seed.py submit --registrations /tmp/stem-market/registrations.json
--port <Jolteon-client-port>` from the node host. Wait for the registered
Heads to finalize, then export each wallet profile with the corresponding
`markets-N.json` and the Stem Lock OutPoint in `stem-lock-dep.json`.
For a deployment with a CKB checkpoint and no Vault, export with
`--ckb-genesis` and `--checkpoint-type`. The wallet verifies the checkpoint
against both genesis identities and the initial Stem committee.

In **Assets → Stem markets**, fund the trading fee Lock from the regular
Stem balance. Funding several fee Cells allows independent commands to
remain pending together. Unused fee capacity can return to the regular
Stem Lock. Market amounts are integer asset atoms, and CLOB prices are quote
atoms per base atom. The AMM review displays a quote and the signed minimum
output. A CLOB review shows the limit, maximum collateral and estimated
immediate fill. Commands use the latest eligible Heads at execution and
expire at the displayed Stem height.

The app verifies both AMM reserve Heads against one certified Header. It
shows a scrollable CLOB book with a fixed viewport and the wallet's cancellable
orders. A market receipt leads with the outcome and puts the original quote
under **Quoted terms**. A certified rejection shows the charged fee. An
expired command proves that its exact fee Cell still exists at a certified
height after the deadline. After a rejected or expired AMM swap, choose
**Start a fresh quote** to reopen the same market with its original direction,
amount, fee and slippage limit. The current Heads determine the new quote,
which requires a new review and signature. With a
bridge checkpoint configured, a later checkpoint independently confirms
the execution height on CKB.

## Connect an app

Open a site's HTTPS address in **Apps**. A `stemwallet://app/v1?url=` link
with a percent-encoded HTTPS URL opens a native review of the destination.
The wallet displays the website's origin and asks the user to connect a
signing account, a shared space, or a weighted Stem community. Permissions belong to that origin,
wallet and network. The selected identity determines the public addresses
the site can read and the requests it can create.

The browser toolbar shows the website’s origin and connected identity.
**Requests** opens that website’s inbox. Opening a request and signing in
the wallet preserves the current page. Choose **Return to website** on the
signed result to resume the same page and keep any form entries.

A top-level page in the wallet browser uses
`window.StemWallet.postMessage(JSON.stringify({id, method, params}))`. Listen
on `window.StemWallet.onmessage` for a JSON object containing the same
`id` and either `result` or `error`. Use `getCapabilities` and
`getNetwork` to discover the protocol and genesis hashes. `connect`
accepts the optional `mode` `personal`, `space`, `community`, or `any`. Use
`accounts` to read the approved public identity.

- A personal connection uses `submitPayment` with `chain` (`ckb` or
  `stem`), `genesis`, the canonical `recipient`, and a decimal `amount`
  string in CKB. It can also supply a decimal `fee`, a `title`, and an
  integer `expiresAt` in Unix seconds.
- A shared space connection uses `submitSpaceApproval` with a portable
  `proposal` object for the connected vault and optional `expiresAt`.
- A weighted community connection uses the `stem-wallet-community-action/1`
  protocol. `getCommunity` returns the connected community, charter, proposals,
  treasury balances and the current State Cell OutPoint. The signer’s wallet
  balances stay private.
- The submission methods return a request ID. Query `requests` for summaries and
  `request` with `{id}` for the full result. Once the wallet approves, the
  request includes `signed` with the chain, transaction ID, and the signed
  CKB JSON transaction, Stem hex transaction, or updated space proposal for
  transaction requests. A message request returns a portable message proof
  directly in `signed`. The website can broadcast a transaction or collect
  the space approval.
- Pending transaction requests default to a 24-hour review period. Signed results remain
  available until the request or connection is removed. Use `cancelRequest`
  with `{id}` while pending, or `disconnect` to revoke the connection. The
  wallet user can review, decline and remove requests in **Website requests**
  and revoke access under **Connected apps**.

On Android, **Website requests** and **Contract requests** have **Needs review**
and **Signed** filters. Open a signed website request and choose **Save signed
result** to export its exact JSON. Message requests use **Save proof file**.
The app journal contains website authorizations, their requests and results,
and manually imported contracts. The device’s Android Keystore encrypts the
journal with authentication bound to the wallet. The app opens it after unlock
and migrates a previous plaintext journal on the first successful unlock.

Encrypted recovery carries manually imported contract requests and their
signed files. Open a pending request in **Apps → Contract requests** to
review and sign it on its original network.
Already-signed website results appear under **Apps → Website requests →
Signed**, where the exact file is available for export. Approve a new
connection when a website needs to submit a new request on the restored
device.

### Website funding Cells

An HTTPS site can ask the wallet to share available Cells for one personal
account. Call `connect` with `{ "mode": "personal", "funding": "stem-wallet-funding/1" }`
and wait for the phone to approve funding access. An ordinary personal
connection can be upgraded from the same account. The wallet user can select
**Stop sharing funding** in **Connected apps** to revoke this permission while
keeping the connection and its signing requests.

Call `getFundingCells` with `chain` (`ckb` or `stem`) and the exact `genesis`
returned by `getNetwork`. The reply includes `protocol`, `chain`, `genesis`,
the granted `address`, the snapshot `height`, and up to 32 `cells`. Each row
contains a JSON-RPC `out_point`, `capacity` as a decimal string in shannons,
and `asset` when a supported asset occupies the Cell. Asset amounts use base
units. Continue with the returned `next` object as `cursor` until it is null.
If the eligible Cell set changes, start again without a cursor.

The snapshot includes plain capacity, configured xUDT and Spore, and native
Stem capped-token holdings and collectible titles. It omits immature CKB
cellbase rewards, inputs reserved by pending wallet transactions, and Cells
such as token controllers that have separate spending rules. CKB uses
the configured indexer checkpoint. Transaction review rechecks the requested
inputs before signing. The same permission boundary applies in the Android
Apps browser and the Chromium companion.

### Website message signatures

Call `submitMessage` from a personal connection with `chain` (`stem` or
`ckb`), its exact `genesis` from `getNetwork`, a literal UTF-8 `message`
of up to 4,096 bytes, and a fresh `nonce` of 16–128 ASCII letters,
digits, hyphens, or underscores. You can supply a `title` and an integer
`expiresAt` in Unix seconds within five minutes of intake. The wallet
supplies the signer address, actual HTTPS origin, and issue time. It
keeps the exact message characters, including line breaks and spaces.

The phone shows the website, account, network, and message and returns a
`stem-wallet-message-proof-v1` object in the approved `request` result.
It is the same proof format accepted by **Settings → Message proofs →
Verify signature**. To verify a login, check the signature, expected
chain, address, origin, message, and validity interval, then consume
the matching one-time nonce.

The signature is 65 bytes, with compact secp256k1 `r || s` followed
by the recovery ID. The digest uses 32-byte CKB Blake2b with
`ckb-default-hash` personalization. Hash the ASCII domain
`Stem Wallet\0Literal Message Proof\0v1\0`, the one-byte chain tag
(1 for CKB, 2 for Stem), the 32 genesis bytes, and the issue and expiry
seconds as little-endian 64-bit integers. Append the address, HTTPS
origin, nonce, and literal message in that order, each encoded as UTF-8
and prefixed by its little-endian 32-bit byte length. Recover the
compressed public key from the digest and compare the first 20 bytes of
its CKB Blake2b hash to the signer address’s account identifier.

### Website contract transactions

A personal connection can submit a canonical Cell transaction with
`submitTransaction`. Both chains require the exact `genesis` from
`getNetwork`. A request can include a `title` and an integer `expiresAt`
in Unix seconds.

- For `chain: "stem"`, send the lowercase `0x`-prefixed `transaction` bytes.
  Include an ordered `headers` array of `{hash, height}` locators when the
  transaction declares Header Deps. The wallet independently certifies
  each Header. Export the profile from the network’s genesis with
  `wallet/profile.py` to include the Header Dep horizon.
- For `chain: "ckb"`, send a CKB JSON-RPC `transaction` object with
  its own `header_deps` field. The wallet uses the configured CKB node
  to check Cell liveness and the canonical chain, and checks the committed
  transactions and Headers against their hashes. The review recognizes
  [Nervos DAO](https://github.com/nervosnetwork/rfcs/blob/master/rfcs/0023-dao-deposit-withdraw/0023-dao-deposit-withdraw.md)
  deposits, withdrawal preparations and claims.

The request supports up to 240 KiB of transaction bytes, 48 distinct Cell
references after Dep Group expansion, 48 output Cells and eight Header Deps.

Native review shows the selected account’s incoming and outgoing capacity,
the transaction fee, each Cell and its scripts, the script groups and
their witnesses, and the dependencies. CKB review also shows input
`since` values and extra transaction witnesses. For a Nervos DAO claim,
the wallet checks the original deposit and prepared Cell, the canonical
Header Deps, and the absolute epoch since the deposit. It calculates the
claimable capacity and DAO compensation from those Headers. It uses
compensated input capacity to calculate the network fee. Preparation
review also shows when the withdrawing Cell changes holders. The phone resolves
the live transaction again before signing. Android applies the same review
to imported contract links and files.

Open **Full transaction data** during review to inspect the request and save
its complete JSON. The on-screen preview limits long data. After signing,
**Inspect signed data** previews the result alongside the existing export.

Query `request` for the signed result, which carries the
`stem-wallet-contract/1` protocol, `chain`, `genesis`, `txId`, the
updated `transaction`, and the zero-based `signedGroup`. The wallet
fills the selected account’s standard Lock witness and preserves the
other witnesses. The result carries updated transaction bytes for Stem
or the updated JSON object for CKB. The site collects any further
signatures and submits the transaction for network execution.

### Import a contract request on Android

Open **Apps → Contract requests → Open request file** to import a Stem or
CKB contract. A request file is a UTF-8 JSON object with
`format: "stem-wallet-contract-request-v1"` and a `request` object with the
same fields as `submitTransaction`. The optional top-level `signer` is the
exact address of the account that should sign. Request files can be up to
512 KiB.

To open the same request from another app, encode the complete file as
unpadded base64url in `stemwallet://contract/v1?data=<request>`. Links
accept up to 32 KiB of decoded JSON and remain behind the unlock screen.
Open the request, choose the signing account, and review the transaction.

**Sign contract** saves the partially signed result in the wallet’s
**Contract requests** list. **Save signed transaction** exports the same
result shape as the website API with `broadcast: false`. The recipient of
the exported file can collect any additional signatures and submit the
transaction separately. If the wallet cannot write its request list after
signing or merging, the same result stays available in the running app
for file export or a retry. Reopening the wallet in the same process
preserves access to that result. Website callers can retrieve their
result after the wallet saves it.

To combine independently signed copies, open the saved contract and choose
**Open signature file**. The file uses the `stem-wallet-contract/1` result
format. The wallet checks the transaction and network, verifies each
standard Lock signature against the live inputs, and requires matching
group messages, Type witness data, and other witnesses. Review the signer
addresses and choose **Save signatures** for the first signed result or
**Merge signatures** when the request already has signatures.
Reimporting a file whose signatures are already included leaves the saved
result intact. The combined export includes the verified zero-based
`signedGroups` and remains available after restart.

### Website governance requests

Call `submitGovernanceAction` with the exact `communityId`, `genesis`, and
`statePoint` from `getCommunity`. The OutPoint is the 36-byte Stem value
encoded as lowercase hex with a `0x` prefix. Include an `operation` and use
a decimal CKB `fee` or the default of `0.01`. An optional integer
`expiresAt` is a Unix timestamp in seconds.

| Operation | Additional request fields |
| --- | --- |
| `propose` | `title`, optional `details`, `weight` or `collectibleTypes`, and `decision` |
| `vote` | Numeric `proposal`, `choice` of `for`, `against` or `abstain`, and `weight` or `collectibleTypes` |
| `release`, `execute`, `archive` | Numeric `proposal` |

Quantities such as `weight` are positive decimal strings in the voting
asset's base units. With collectible voting rules, `collectibleTypes` selects
one or more distinct, canonical Type hashes from the ballot's eligible set,
up to `communityActions.maxVotingCollectibles` from `getCapabilities`. The
wallet uses the number selected as the voting weight. If both fields are
supplied, `weight` must equal that number. The wallet verifies that the
signing account can spend the requested works during review. Existing
weight-only requests use the live wallet's eligible holdings.

A resolution uses `{"kind":"resolution"}`. A payment
decision includes a Stem `recipient`, an `amount` in base units and an
`asset` with `kind` of `capacity`, `token` or `collectible`. A token or
collectible requires its on-chain `type_hash`. A charter amendment uses
`kind` of `rules` and a `charter` of the same shape returned by
`getCommunity`.

The request opens in the native review with the HTTPS origin, connected
account, voting terms, and applicable payment or refund. If another
transaction consumed the State Cell, read it again and submit a new
request. **Sign and return** saves the exact signed Stem transaction for
the connected origin. The site retrieves it with `request` and submits
it separately. A collectible ballot's signed result includes the exact
`collectibleTypes` locked or returned by the transaction.

## Pair devices

Open **Paired devices** from **Spaces** or **Settings** and enter the same
HTTPS relay address on both wallets. Create a pairing code on one wallet,
then scan or paste it from the other. Compare the short code and confirm it
on both wallets. Pairing invitations expire in ten minutes. The wallet can
resume one across a lock or restart. The Android Keystore encrypts saved
pairing state, with each local wallet using a distinct storage context.

Open a saved space proposal and use **Send to paired device** to send the
proposal or its current approvals. **Spaces** puts the highest-priority proposal
above the rest of the work list. Open **Spaces → Approval inbox** to see
incoming requests and saved proposals grouped by their next step. Within a
group, the nearest approval deadline appears first. After submission, the
proposal stays under **Waiting for confirmation** and opens the exact receipt.
Confirmed proposals remain in the space's history. A fully signed time lock
stays under **Waiting for unlock** until the configured CKB or Stem node
reports that the unlock time has arrived. The wallet checks again while
you view Spaces or the proposal, and you can also check from the proposal
detail. If the time read fails, the proposal shows **Network time unverified**
and keeps broadcasting disabled until a later successful read.

Incoming device requests show a count on the Spaces tab or side
rail and list the paired sender and expiry in the inbox. Review a request
and choose **Approve and return** to save your
signature and queue an encrypted reply. You can also save the request for
later review.

When the original wallet is unlocked, it verifies the reply and merges the
signatures into the matching saved proposal. **Broadcast transaction** remains
a separate action. The relay stores encrypted messages for up to 24 hours.
**Forget device** removes the local pair and queues an authenticated removal
for the other wallet.

Open **Apps → Contract requests** to send a saved CKB or Stem contract
request to a paired Android wallet or Chromium extension. Incoming contracts and signature results appear
under **From paired devices** with the sender and expiry. Open a request to
save it, then review the transaction before signing. For a signature result,
the wallet verifies the transaction and standard Lock signatures before you
save or merge them. The signed result can be sent back from the same detail
screen. Sharing, signing, and merging through this inbox never broadcast.

The reference relay in `wallet/peer_relay.py` serves opaque, expiring
mailboxes. To run it with TLS, give it a persistent SQLite database and
the certificate and key for the relay hostname.

```sh
python3 wallet/peer_relay.py --database peer-relay.sqlite3 --port 9794 --cert relay.pem --key relay.key
```

The relay binds to loopback by default. It can also sit behind an HTTPS
reverse proxy that forwards the authorization and expiry headers. The
Android debug build accepts a loopback HTTP relay for local tests. When
running the bridge fixture on an Android device, use `--android-peers`
with the relay address as seen by that device.

### Use StemKey in Chromium

In Chromium, open `chrome://extensions`, turn on **Developer mode**, and
choose **Load unpacked** with the built `target/wallet-browser/extension`
directory. Run these commands from the repository root to build it.

```sh
npm ci --prefix wallet/ccc
npm run --prefix wallet/ccc build:browser
```

The full build includes the native Stem verifier. With the [WASM build
tools](../sdk/wasm/README.md) installed, run these commands from the
repository root.

```sh
sdk/wasm/build.sh target/wallet-browser/stem-sdk
STEM_WALLET_WASM_DIR="$PWD/target/wallet-browser/stem-sdk" npm run --prefix wallet/ccc build:browser
```

Open **StemKey** from the extensions menu. In **Local wallet**, create a
wallet or restore an English BIP39 recovery phrase and set a browser password.
Choose **Connect network** from the account. If the build includes a recommended
network, StemKey asks for node access and verifies the network identity before
using it. To use custom nodes, open **Advanced network settings** and import the
profile provided by your network operator. **Receive** lets you select CKB or
Stem and copy or scan the address for the selected account. **Message proofs** supports writing or
importing a request, reviewing its exact text, signing and exporting the JSON.
Verify proofs from either platform, including while the local wallet is locked.
The local signing session locks on page reload or after five minutes of inactivity.

To bundle a recommended network in a distribution, set
`STEM_WALLET_NETWORK_PROFILE` to the path of the approved profile JSON
when running the browser build. The build requires a usable CKB node or
a Stem gateway with the Stem SDK for a recommended network.

To send ordinary CKB from the browser, connect a profile with an indexed
CKB RPC endpoint and its standard secp256k1 dependency. The endpoint
can use HTTPS or a loopback HTTP address for a local node. Select an account
and choose **Connect network** next to that balance to grant node access and see the indexed
spendable balance. **Send CKB** opens the payment form. Review the amount,
recipient, fee, change, funding Cells and transaction ID before choosing
**Sign and send**.

The browser saves the signed transaction in **Payment history** before
submission. **Refresh status** checks for block confirmation. If submission
is interrupted, reopen the receipt and use **Retry same transaction** to
submit the saved signature with the same transaction ID.

For a Stem deployment, run the browser gateway alongside a Jolteon
replica and include its `/wallet` URL when exporting the profile with
`wallet/profile.py --stem-rpc`. Use loopback HTTP for a local node or
serve the gateway behind a TLS reverse proxy for remote wallets.

```sh
python3 wallet/stem_gateway.py --port 8042 --node-host 127.0.0.1 --node-port 8041
```

With that profile, the **Stem** card shows the wallet's indexed capacity.
**Send Stem** sends CKB-denominated capacity to a personal Stem address.
The browser uses the profile's genesis committee and subsequent
committee handoffs to verify the funding Cells and deployed wallet Lock
before review and again before signing. **Refresh status** confirms a
receipt only after verifying the exact executed transaction and fee.
An interrupted submission can be retried from the same saved receipt.

### Pair with Android

Enter the same HTTPS relay origin on both devices and grant the extension
access to that relay when prompted.

In **Paired devices**, create a code on either device and enter it on the
other. Compare the short code in both windows and approve on both devices.
The browser keeps paired devices and queued deliveries across restarts.
The relay holds encrypted requests and delivers them the next time the
recipient opens their wallet or the browser's approval inbox.

In the browser's **Approval inbox**, choose a paired device and a Stem
space proposal JSON file. On Android, open **Spaces → Approval inbox**,
review the exact proposal, then choose **Approve and return**. Open the
reply in Chromium to save or download the approved proposal. For a proposal
received in Chromium, **Send approval** accepts a separately signed file
for that exact request. Android independently verifies and merges the
approval. The browser can exchange both CKB and Stem proposal files.
Transaction signing and broadcast are wallet actions.

Use **Contract requests** in Chromium to send a contract request file and
its optional signed result. Incoming contracts show the sender and expiry.
Open a returned result to save it in the encrypted pairing inbox or download
the request and signatures separately. To return a result from a signing
wallet, open the incoming request and attach its signature file. Android
performs the live transaction review, signature verification and merging.

To run the browser and Android acceptance case, use
`tools/wallet_capped_token_localnet.py` with `--shared-vault-lock`,
`--approval-relay` and `--browser-peer` pointing to a Chrome for Testing
binary. The fixture uses a disposable Chrome profile and Android acceptance
package. With a loopback HTTP relay, run `adb reverse tcp:9794 tcp:9794`
and use `http://127.0.0.1:9794` on both devices.

### Website requests from Chromium

After pairing, open **Website connections** in the extension. Add the
site's HTTPS address and choose the paired wallet that will receive its
requests. The site must send requests from a top-level HTTPS page. Its
initial connection opens in **Apps → Website requests** on Android.
The approval shows the website and paired browser before you select an
account, a vault or a community. These grants belong to a specific origin,
paired device and wallet network.

The site uses the extension ID shown under **Website connections** and
sends the same calls as the built-in Apps browser. The browser transport
uses asynchronous tickets because the phone may be locked or offline.

```js
const transport = (action, fields) => chrome.runtime.sendMessage(extensionId, {
  protocol: "stem-wallet-browser/1", action, ...fields,
});

const id = crypto.randomUUID();
await transport("submit", {call: {id, method: "connect", params: {mode: "personal"}}});
const ticket = await transport("status", {id});
```

`submit` saves the encrypted call and returns its ID and state. Retrying
with the same ID and payload reuses the ticket. Query `status` until
`state` is `ready`. Its `response` contains the wallet's `id` and
either `result` or `error`. An outer `error` indicates a browser or
transport failure. Tickets survive page navigation and remain available for
24 hours. Use `release` with `{id}` to discard a completed ticket.

After an approved connection, use `getNetwork`, then submit a payment,
vault approval or governance action in the matching scope. The submission
result contains the wallet request ID. Use a new transport ticket to call
`request` with that wallet ID and retrieve the signed result. Android
keeps its own review and signing step. The website submits the signed
transaction separately.

Use **Connected apps** on Android to revoke the wallet grant or call
`disconnect` from the site. **Remove website** in Chromium disables
that browser route and erases its saved tickets. Removing the device also
removes the routes and wallet grants tied to that pairing.

## Transfer a wallet, proposal, or contract with a receiving code

On the new device, open **Restore wallet** and choose **Receive wallet from
another device**. If the device already has a wallet, start from **Add wallet**.
Enter the HTTPS relay address and create a receiving code. On the old device,
open **Backups & recovery**, choose **Send wallet to another device**, and scan
or paste the code. Enter the old wallet password to create the encrypted backup.
On the new device, check for the transfer, enter the old password to review
the backup, and choose a new local password. The restored wallet has the same
keys and saved backup contents.
Wallet transfers by receiving code support encrypted files up to 1 MiB. Save
an encrypted backup file or use Google Drive for a larger wallet.

To exchange a proposal, create a receiving code from **Spaces**, then
open the saved proposal on the sending wallet and choose **Send proposal
to another device**. The receiving wallet verifies the exact transaction
and any approvals and asks before saving. A new code can carry the
signed result back.

For a contract, open **Apps → Contract requests → Receive a contract** on
the receiving wallet. Open the request or signed result on the sending wallet,
then choose **Send request with a code** or **Send signatures with a code**.
An approved signature can be transferred from the recovery screen if the
wallet journal could not save it. The receiving wallet checks the network and
transaction, shows verified signature groups before saving, and combines
compatible signatures with an existing request. The transfer carries the
document and signatures for review. Submission is a separate operation.

In the Chromium extension, **Contract requests** also offers **Receive a
contract** and **Send with receiving code**. To send, choose the request file,
an optional signature file, and the relay and code from the receiving device.
The browser keeps the transfer and its receipt status across reloads. Save
received documents before downloading them. Open the downloaded request and
signatures in Android to review the live Cells and verify or combine signatures.

Both devices use the same relay. Receiving codes expire in ten minutes.
The relay receives encrypted payloads. After the receiving wallet saves
the transfer, the sending wallet verifies a receipt for those exact
encrypted bytes. A receipt can reach the sender after it reopens.

## Verify the flows

- Create or restore the wallet, import a profile, and fund the CKB and Stem
  receipt addresses with plain capacity Cells.
- Open the account picker on **Assets** to add, rename, or switch accounts.
  Each account derives a separate owner and pair of receiving addresses from
  the same recovery phrase. The first account uses the original wallet address
  and keeps its existing receipts. The selected account determines which
  balance, receiving addresses, and receipts are shown and which key signs.
- In **Send**, open **Recipients** to add, edit, remove, or reuse an address.
  Selecting an address fills the draft and leaves the normal review step in
  place. Saved entries are scoped to the connected profile and recipient
  network. Recent entries are from the selected account’s successful
  submissions on that network.
- Use **Settings → Wallet security → Change password** to replace the local
  vault password. After saving, lock the wallet and reopen it with the new
  password. Account names and the selected account are stored separately.
- In **Settings → Backups & recovery**, create an encrypted backup using the
  current wallet password. The file carries the recovery phrase, named accounts,
  selected account, saved recipients, active network profile, imported contracts
  and signed website results. **Check a
  backup file** verifies that it can be opened and belongs to the current wallet.
  On a fresh installation, choose **Restore wallet → Restore from backup file**,
  review the account and recipient counts, then choose a local unlock password.
  The file uses the password from when it was created. Transaction receipts and
  retry data stay on the device where they were recorded.
- Send on each network. Confirm the exact amount, fee, change, and recipient.
  In **Recipients**, search saved contacts, your wallet accounts, and recent
  recipients by name or address. Results belong to the current network and
  chain. The payment review shows the full address alongside any local label.
  **Add asset** searches xUDTs and Spores by name, ID, or Type hash. It shows
  the Type hash for the selected chain and excludes Cells reserved for pending
  transactions and immature CKB mining rewards. Dismiss the picker to
  keep the current draft. **Use available** fills a single recipient's token
  quantity from the checked balance, and review verifies the inputs and fee.
  On Stem, the same picker also lists available native capped tokens and
  collectibles when the deployment supports them. A single transaction can
  combine these with wrapped assets and pay several recipients. Each unique
  collectible can go to one recipient. The transfer keeps its title Cell's
  carried capacity and checks the metadata again before signing.
  Choose **Send CKB separately** on an asset payment to give that recipient
  an ordinary CKB Cell alongside the asset Cells. The review and receipt
  show the separate transfer and the capacity carried by the assets.
  When using **Max**, the ordinary Cell receives the remaining capacity
  after fees, the asset Cells, and token change.
  In single and batch payments, capacity, token quantities, and network fees
  use the current decimal separator without digit grouping. The draft keeps
  the locale in which each amount was edited so a language change preserves
  the exact value. An invalid amount must be corrected before review.
  Reopen the same send screen after leaving it or restarting the app to
  continue the draft. Each wallet, account, chain profile, and selected token
  has its own draft. Drafts stay encrypted on this device. Choose **Discard
  draft** to start over. Recording the signed transaction closes its draft.
  Open **Signing account** on the review page to verify the wallet, address,
  and network genesis. Net debit above the recipient list includes the
  network fee and shows the capacity and assets leaving the signing account.
  Outputs returning to that account are marked in the list. Tap a shortened
  address to see and copy the full address, or open **Transaction details**
  to check full Type hashes, change, and funding inputs.
  The Android back gesture previews leaving the review. Releasing it early
  keeps the review open. Completing it returns to the original payment draft.
  Leave Activity and return to check that the same receipt advances in place.
  Batch receipts lead with the latest confirmation and show each recipient's
  assets in the same order as review. New receipts keep the reviewed net debit.
  **Status history** shows the other network milestones. Open a shortened
  address to copy the full address. **Transaction details** contains output
  capacities, the fee, the transaction ID, asset Type hashes, and token change.
  **Pay again** reuses the confirmed payment’s recipients and fungible asset
  Types in a fresh draft with empty amounts.
- Use **Share address** or **Copy address** to send the receiving address.
  Choose **Request an amount** to make an amount QR code and a
  `stemwallet://pay/v1` link. The amount field uses the app language, and the
  QR and link carry the same exact integer amount in shannons. On a phone,
  share and copy stay at the bottom while the address and QR scroll.
  From the **Receive** screen of a configured xUDT or a Stem capped token,
  the same action creates a `stemwallet://pay/v2` request. It carries the Type hash on the selected
  network and an integer quantity in the token's smallest unit. The payer
  sees the token name, amount, and Type hash before creating or filling a
  draft. For capped tokens the wallet resolves the Type against checked
  on-chain records for the payer or recipient.
  **Copy address only** copies the raw address while keeping the request open.
  **Address only** shows the address QR.
  In **Send**, paste a link or scan its
  QR code with the camera or an image. You can also open the link from another
  Android app. After unlock, review the network, recipient, and amount before
  choosing **Use request**. A link opened from another app creates its own
  draft. In a batch, applying a request fills the selected recipient and
  removes assets previously assigned to that recipient. If the draft used
  manual Cell selection, removing assets or applying a token request
  returns funding to automatic selection. Other recipients stay in the batch. A rejected link blocks
  review until you correct it or choose **Keep current draft**. The filled
  draft still goes through regular transaction review and signing.
  Requests are bound to the
  selected ledger's genesis, and the local QR scanner works without a remote
  scanning service.
- Deposit CKB into Stem and withdraw to a standard CKB address. The deployment
  must run vault consolidation, guardian attestations and a checkpoint
  publisher as described in [Stem operations](../OPERATIONS.md). Open the
  original withdrawal or stake reward receipt after it reaches **Recorded on CKB**
  and select **Pay out on CKB**. The wallet verifies the queued withdrawal
  against the live confirmed checkpoint and uses plain CKB Cells to pay the
  fee. The beneficiary receives the amount and address fixed in the Stem
  receipt. The payout transaction follows its own CKB milestones, and the
  original receipt becomes **Settled** after CKB confirms the exact payout.
  The wallet fetches the proof at the checkpoint's Stem height. If the
  configured replica cannot serve that height, save the matching `stem bridge
  withdrawal-witness` output as a file and attach it through **Payout options**.
  Existing payout relayers can also settle the receipt.
- Select a configured xUDT under Bridge to see its two balances and transfer
  in either direction. Enter the token amount and the CKB capacity it carries.
  Review the original CKB Type hash and token change. Withdrawals are tracked
  against that asset's vault nonce through payout. The CKB payout restores the
  original Type Script.
- Use Bridge → Spore collectibles to deposit the CKB Spore, send it on Stem,
  or return it to CKB. The review shows the original Type hash, content hash,
  and optional Cluster ID.
- A recipient or fee sponsor can use **Import on Stem** after custody. For
  the CKB deposit's Mailbox output, collect the guardians' `stem bridge
  attest-reference` votes for the same historical OutPoint and CKB anchor.
  Combine the vote objects into a JSON array and attach it with **Use a transfer
  file**. Enter the mapped Cell capacity and review the fee. Stem must have adopted that CKB
  anchor. The wallet verifies the threshold and exact Mailbox output, and
  preserves the recipient encoded in the confirmed deposit.
- A return consumes the mapped Cell and preserves the endpoint bond. The
  existing checkpoint and Intercell relayer consume the outbox proof to
  restore the original CKB Spore. The wallet follows settlement using the
  confirmed CKB escrow spend, the committed Mailbox delivery witness and the
  exact recipient and content. Standard content and optional Cluster
  membership are supported.
- Use Bridge → Intercell messages to send from Stem to a CKB mailbox. Recipients
  can copy their configured mailbox Script and share it with the sender. The
  wallet validates it against both networks, derives the receiver hash and
  watches the exact mailbox after the CKB checkpoint confirms. Once the relayer
  submits the delivery, the wallet checks the confirmed block, transaction and
  witness inclusion, signed message and replay-root update before saving the
  CKB transaction ID. Sending to a Type hash also works. For a hash outside the
  wallet's configured mailboxes, paste the relay transaction ID in Activity
  and choose **Verify CKB delivery**.
- To relay directly from the recipient wallet, open **Receive on CKB**,
  choose a configured mailbox and enter the Stem message ID. The wallet
  checks the live CKB checkpoint, the Stem outbox proof at its height and the
  mailbox replay root before displaying the message and CKB fee for review.
  The wallet signs the mailbox spend with its CKB key and tracks the confirmed
  delivery. If the configured replica cannot serve the checkpoint height,
  attach a matching `stem intercell delivery-witness` file in **Delivery options**. The wallet
  accepts a historical proof anchored to that checkpoint. Proofs bind the
  message to the selected mailbox and the replay root of its current live Cell.
- To send from CKB, select **Send from CKB**, choose the wallet's configured
  mailbox and enter a Stem address. After CKB confirms the transaction, use
  the Mailbox OutPoint shown in Activity. Collect the guardians' `stem bridge
  attest-reference` votes for that exact historical output and the same CKB
  anchor adopted by Stem. In the recipient wallet, attach the vote array as a
  file in **Receive on Stem**. The wallet verifies the threshold and the exact message,
  then tracks the certified inbox entry. The protocol rejects a second
  delivery of the same message.
- Register a validator with its Ed25519 public key, intended activation epoch,
  bond and commission. Copy the registration request, save it as `request.json`
  and run `stem stake sign-registration --request request.json --key-file <validator-key>`
  on the validator operator's machine. The command verifies the transition and
  recomputes the digest. Paste the returned `signature` into the form and review
  the transaction. If the live Registry advances, prepare and sign a fresh
  request. The validator private key stays with the operator.
- A wallet can increase and withdraw its own validator bond, request exit,
  fund a delegation, reduce principal and withdraw mature unbonded principal.
  **Your delegations** recovers live positions from the CKB indexer and checks
  the transaction and witness inclusion before showing the wallet's ownership.
  Open an action directly from a delegation row to start its reduction or
  withdrawal form with the identity filled in. Your validator bonds appear
  above the network directory after the wallet checks each Stake Cell against
  its Registry record. For principal changes the wallet can rebuild
  a proof from the live delegation set and checks it against the Registry root.
  An archive CKB endpoint is needed to recover historical witnesses. You can
  also paste an identity and use `stem stake retirement-proof` or
  `stem stake delegation-proof` against the current CKB Registry. Enter the
  resulting registry data in **Advanced staking options**.
  Deploy guardian snapshots and the checkpoint relayer for activation,
  retirement and reduction confirmation. The wallet tracks authenticated
  Registry application and the corresponding CKB checkpoint when configured.
- In **Stake rewards**, choose **Find recent rewards** to check the last eight
  epoch slots and **Check older epochs** to continue. The wallet verifies
  the closed epochs on Stem and replays the CKB Registry history to recover
  the historical validator and delegation positions. It verifies the
  historical Registry commitments, each committee's delegation roots and
  the absence of claim markers before offering up to 32 unclaimed positions
  for review. Automatic discovery uses the updated Stem reward history
  endpoint and an archive CKB indexer.
  **Reward options** can import the full
  [closed-epoch reward claim request](../OPERATIONS.md#verify-closed-epoch-stake-rewards)
  as a file. The wallet uses its
  own CKB address and verifies the beneficiary and prior-claim proof for each
  position. A node with `/stem/wallet-rewards` supplies the epoch records,
  claim markers, accrued balance and payout lane at one certified height.
  The wallet can accrue new earnings, claim and pay them out together, or
  pay out the accrued balance. The Vault receipt advances through certified
  execution, checkpoint and payout.

**Submitted** records the source node's submission reply. **Accepted** records
Stem admission or CKB pool observation. **Certified** records verified Stem
execution or an authenticated deposit mint marker. A fee-charging rejected trade
keeps its **Trade rejected** outcome visible through certification and checkpointing.
**Checkpointed** requires the
configured checkpoint Cell to cover the Stem height and reach the configured
CKB confirmation depth. When a profile provides a checkpoint, native Stem
payments, Spore transfers, reward accrual and trading fee transactions track
it alongside bridge, market and staking activity. The wallet verifies inclusion
of the latest eligible historical checkpoint even after a newer transaction
spends it. **Settled** records the Stem mint for deposits,
the confirmed CKB Vault payout for withdrawals or rewards, or the confirmed
release of the original Spore. When the wallet locates the Vault payout in CKB
history, it verifies the transaction and witness inclusion against the certified
withdrawal ticket and saves the CKB transaction ID. A certified Stem Vault lane
whose nonce has advanced past the withdrawal also records settlement. Opening
a settled withdrawal or reward receipt without a CKB transaction ID resumes
the lookup, using the proved Vault output when available. Intercell receipts follow the verified
outbox or inbox and the delivery confirmation when the deployment provides it.
A deposit can mint before a later
CKB checkpoint covers its Stem height.

Wallet tests run against the pinned checkout with:

```sh
sdk_dir=$(python3 wallet/android/pin_sdk.py)
(cd "$sdk_dir" && cargo +1.98.1 test --locked -p stem-wallet-android)
node --test wallet/ccc/transaction.test.mjs
```

Run `python3 wallet/acceptance.py execution` for wallet, bridge, AMM and CLOB
execution. This includes CKB mailbox execution and authenticated import and
replay rejection on Stem, native CKB wallet deposit, mint, burn and Vault
payout across both VMs, and wallet stake rewards through a committee handoff.
The reward test verifies a live output and a spent input against a certified
CellRoot. It accrues the wallet's earnings, publishes the terminal committee
handoff on CKB, advances to the incoming committee's checkpoint, and executes
the Vault payout on the CKB VM before verifying the resulting lane on Stem.
The same suite covers provisioning market Heads, funding fees, rejecting a
swap after the price moves through its signed minimum, and placing and
cancelling a partially filled limit order. The `bridge`, `spore`, and `delegation` commands
forward options to the deployment fixtures. Those fixtures use Python’s
`cryptography` package and the contract binaries listed in Stem operations. Use `--help` after a scenario for
the corresponding devnet flags. Run `python3 wallet/acceptance.py lifecycle`
for receipt ordering, expiry, reward proof import and conflated balance
refresh tests. With an Android device or emulator connected, run
`python3 wallet/acceptance.py android` to check receipt, balance and order
book geometry during rapid updates and signed transaction storage across
wallet restarts.

For a real Android run against both devnets, use one connected Android device
or emulator and a new fixture output directory. The fixture starts CKB with
its Indexer, starts the Stem replicas, funds the public test account on both
chains, and exports the network profile. While the wallet runs, it mines
CKB, consolidates the wallet's deposit, gathers guardian approvals for the
mint, and publishes a checkpoint covering the wallet's withdrawal. The
wallet submits the Vault payout. The fixture verifies its confirmed CKB
output, attests the settlement back to Stem, and writes the lane proof and
transaction IDs to `jolteon-bridge-report.json`.

```sh
contracts=target/stem-contracts/riscv64imac-unknown-none-elf/release
python3 wallet/acceptance.py bridge \
  --android-serial <adb-device-serial> --output /tmp/stem-android-devnet \
  --binary target/release/stem --l1 /path/to/ckb \
  --vault "$contracts/vault-type" --deposit-lock "$contracts/deposit-lock" \
  --direct-checkpoint "$contracts/jolteon-checkpoint" \
  --native-lock "$contracts/stem-lock" --wrapped "$contracts/bridge-udt"
```

Add `--android-funding` to run the Cell funding scenario on its own. The
wallet checks consolidation, explicitly excluded and selected Cells, maximum
payments, and the persisted funding details of confirmed receipts on both
CKB and Stem. Use `--funding` with `android-devnet` for this same scenario.

Add `--xudt /path/to/xudt --xudt-gate "$contracts/xudt-gate"` to run the
xUDT route in the same Android session. The fixture issues 1,200 units to
the test wallet. The wallet deposits 900 units and returns 525 to CKB. The
test checks 825 units on CKB and 375 on Stem, and the fixture checks the
unchanged original Type Script, the matching escrow balance and the final
Stem lane proof.

Add `--android-mixed-payment "$contracts/stem-capped-token" "$contracts/stem-collectible"`
to the xUDT fixture to verify a batch with bridged and native assets. Android
deposits 900 XUDT, waits for the verified Stem mint, and sends 225 XUDT with
a capped token, a collectible, and CKB capacity. The fixture checks the
675 XUDT change, the original CKB escrow, and matching recipient and asset
change Cells on all replicas. It also captures the picker, review, and
receipt in English and Simplified Chinese at the emulator's original scale.

To run against a devnet that is already running, keep CKB mining, the bridge
consolidation and guardian mint services, and the checkpoint publisher active.
Let the wallet submit the Vault payout. Export a bridged `ckt` profile with
local node addresses and pass it to the Android runner.

```sh
python3 wallet/acceptance.py android-devnet \
  --profile /path/to/local-wallet-profile.json --serial <adb-device-serial>
```

Fund at least 2,000 CKB of plain capacity on each network for the public
test owner `0x196f6c1f21f7dbf0df814539b840059facbafc24`. Use the standard
secp256k1 Lock on CKB and the profile's deployed Stem Lock with those same
owner arguments on Stem. The test installs the wallet under the separate
`org.stem.wallet.dev.acceptance` application ID and sets up temporary ADB
reverse forwards to the two local nodes. It restores the test account through
the wallet, rejects both foreign-network address formats, submits real CKB
and Stem payments, checks Live Cell inclusion and absence, then deposits,
withdraws, and pays out through the Vault. It checks the Stem payment's
certificate and subsequent CKB checkpoint, verifies the stored withdrawal
link, and prints all five transaction IDs. Use
`--stage-timeout` to allow more time for CKB mining or checkpoints.
Pass `--xudt` to `android-devnet` when the profile has one zero-decimal xUDT
lane and the test owner starts with 1,200 units on CKB and zero on Stem.

For the Spore round trip, start a new devnet with the same base contracts:

```sh
python3 wallet/acceptance.py spore \
  --android-serial <adb-device-serial> --output /tmp/stem-android-spore \
  --binary target/release/stem --l1 /path/to/ckb \
  --vault "$contracts/vault-type" --deposit-lock "$contracts/deposit-lock" \
  --direct-checkpoint "$contracts/jolteon-checkpoint" \
  --native-lock "$contracts/stem-lock" --wrapped "$contracts/bridge-udt" \
  --intercell-mailbox "$contracts/intercell-mailbox" \
  --ckb-spore-escrow "$contracts/ckb-spore-escrow" \
  --stem-spore "$contracts/stem-spore" --spore-v2 /path/to/spore
```

The fixture mints the original on CKB. The wallet deposits it, imports it
using guardian votes for its confirmed CKB mailbox, transfers the mapped
Cell on Stem, and signs the return. The relayer publishes the checkpoint
and restores the original collectible. The wallet verifies the receipt
and the fixture checks the Type Script, capacity and exact content.
Add `--spore-cluster-v2 /path/to/cluster` to include a Cluster ID and
`--spore-content-bytes 4800` to exercise committed content.

For Android Intercell acceptance, use the same CKB bridge contracts and add
the mailbox contract:

```sh
python3 wallet/acceptance.py intercell \
  --android-serial <adb-device-serial> --output /tmp/stem-android-intercell \
  --binary target/release/stem --l1 /path/to/ckb \
  --vault "$contracts/vault-type" --deposit-lock "$contracts/deposit-lock" \
  --direct-checkpoint "$contracts/jolteon-checkpoint" \
  --native-lock "$contracts/stem-lock" --wrapped "$contracts/bridge-udt" \
  --intercell-mailbox "$contracts/intercell-mailbox"
```

The fixture creates a CKB mailbox for the test wallet and provides reference
votes for the wallet's signed CKB send. The wallet certifies the incoming
message on Stem, signs a reply and submits the CKB delivery using the
reply's message ID after the checkpoint confirms. It independently verifies
the sender, recipient and payload in both directions, rejects an invalid
guardian signature and refuses a repeated delivery on each chain. The report
includes the four transaction IDs and the CKB mailbox's verified replay root.

To run the markets against both Android and live devnets, supply the directory
containing the six market binaries from `market_seed.py`:

```sh
python3 wallet/acceptance.py markets \
  --android-serial <adb-device-serial> --output /tmp/stem-android-markets \
  --binary target/release/stem --l1 /path/to/ckb \
  --vault "$contracts/vault-type" --deposit-lock "$contracts/deposit-lock" \
  --direct-checkpoint "$contracts/jolteon-checkpoint" \
  --native-lock "$contracts/stem-lock" --wrapped "$contracts/bridge-udt" \
  --android-markets "$contracts"
```

The fixed-supply markets use a separate seeded Stem devnet with its own CKB
checkpoint. The wallet funds four trading fee Cells, verifies an applied AMM swap, and
signs a second zero-slippage quote whose execution is rejected after a
competing swap moves the price. It places an order with a fill and a resting
remainder, checks both book viewports during a burst of signed market
updates, cancels the remainder and verifies its CKB checkpoint. The test
also checks the wallet's final inventory and returns unused fee capacity.

To drive the CKB Stake Registry from Android, start the staking fixture with
the Registry and checkpoint binaries:

```sh
python3 wallet/acceptance.py delegation \
  --android-serial <adb-device-serial> --output /tmp/stem-android-staking \
  --binary target/release/stem --l1 /path/to/ckb \
  --stake-registry "$contracts/stake-registry" \
  --direct-checkpoint "$contracts/jolteon-checkpoint" \
  --native-lock "$contracts/stem-lock"
```

The wallet registers a validator with 400 CKB, increases the bond to 450 CKB,
delegates 100 CKB to the incumbent, and reduces the delegation by 35 CKB. The
fixture signs the validator's public registration request and certifies each
committed Registry successor through a Stem snapshot and CKB checkpoint.
The wallet rejects early withdrawal, later collects the 35 CKB, and confirms
that 65 CKB stays delegated. It also requests validator exit and withdraws
the mature bond after the runner proves retirement. The report records all
seven wallet transactions, their CKB inclusion and their Registry application
proofs.

Add `--android-rewards --vault "$contracts/vault-type" --deposit-lock
"$contracts/deposit-lock" --wrapped "$contracts/bridge-udt"` to include the
reward round before reducing the delegation. The fixture closes an epoch
with an 800 CKB fee charge. The wallet discovers its validator and delegation
rewards, accrues 357.5 CKB, rejects replay of the claimed proofs, and pays out
that balance using its CKB Vault transaction. The report checks the two
claim markers, the confirmed CKB release, and the reconciled Stem reward
balance and bridge backing.

Run `python3 wallet/acceptance.py spore-wallet --spore-v2 /path/to/spore`
to exercise wallet-signed CKB custody, Stem import and transfer, and CKB
redemption with the published Spore V2 executable in the CKB VM. The fixture
supplies guardian votes and publishes a checkpoint in the CKB VM using a
Jolteon two-chain proof for the committed Stem Header. The wallet verifies
CKB inclusion. The test checks the original Type Script, capacity, content
and Cluster ID at release.

Run `python3 wallet/acceptance.py xudt-wallet --xudt /path/to/xudt` for
wallet-signed xUDT deposit and burn, with real CKB token and Vault scripts.
It publishes a checkpoint using the same two-chain proof and verifies the
original Type Script on payout, available and reserved amounts, and an
authenticated lane proof after settlement.

Deployment fixtures are available for [xUDT and Intercell](../tools/jolteon_bridge_localnet.py),
[Spore](../tools/spore_settlement_localnet.py),
[stake and delegation](../tools/jolteon_stake_localnet.py),
[AMM](../tests/native_store/lineage.rs), and [CLOB](../tests/native_store/clob.rs).
