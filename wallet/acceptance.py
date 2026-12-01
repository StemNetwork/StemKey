#!/usr/bin/env python3
"""Run wallet and deployment scenarios against this checkout."""
import argparse
import base64
from contextlib import ExitStack
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit, urlunsplit

ROOT = Path(__file__).resolve().parents[1]
WALLET = ROOT / "wallet"


def run(command, cwd=ROOT, env=None):
    subprocess.run(command, cwd=cwd, env=env, check=True)


def android_devnet(arguments):
    options = argparse.ArgumentParser(prog="wallet/acceptance.py android-devnet",
                                      description="Run the wallet against a live CKB and STEM devnet on an Android device.")
    options.add_argument("--profile", type=Path, required=True, help="local bridged CKB testnet wallet profile")
    options.add_argument("--serial", required=True, help="ADB serial of the device to use")
    options.add_argument("--adb", default="adb", help="path to the Android platform-tools adb")
    routes = options.add_mutually_exclusive_group()
    routes.add_argument("--xudt", action="store_true", help="also round-trip a funded zero-decimal xUDT lane")
    routes.add_argument("--spore", action="store_true", help="round-trip a funded CKB-origin Spore")
    routes.add_argument("--intercell", action="store_true", help="send and authenticate mailbox messages in both directions")
    routes.add_argument("--markets", action="store_true", help="exercise seeded AMM and CLOB markets")
    routes.add_argument("--staking", action="store_true", help="exercise CKB staking and delegation through STEM snapshots")
    routes.add_argument("--spaces", action="store_true", help="exercise multisig approvals and an on-chain time lock")
    routes.add_argument("--space-assets", action="store_true", help="exercise a funded xUDT or Spore multisig treasury")
    routes.add_argument("--stem-space-assets", action="store_true", help="exercise a STEM multisig treasury funded by the bridge")
    routes.add_argument("--mixed-payment", action="store_true", help="deposit xUDT and combine it with native STEM assets")
    routes.add_argument("--funding", action="store_true", help="exercise Cell selection and maximum payments on CKB and Stem")
    routes.add_argument("--council", action="store_true", help="exercise council ballots, resolution, and treasury rotation")
    routes.add_argument("--apps", nargs=2, metavar=("PERSONAL_HTTPS", "COMMUNITY_HTTPS"),
                        help="exercise wallet requests and signatures through two HTTPS app fixtures")
    routes.add_argument("--peers", metavar="RELAY", help="pair independent wallet slots and exchange encrypted CKB approvals")
    options.add_argument("--events-file", type=Path, help=argparse.SUPPRESS)
    options.add_argument("--stage-timeout", type=int, default=240, metavar="SECONDS",
                         help="wait per wallet stage, including mining, bridge mint, and checkpoint publication")
    args = options.parse_args(arguments)
    if not 15 <= args.stage_timeout <= 900:
        options.error("--stage-timeout must be between 15 and 900 seconds")
    try:
        with args.profile.open("rb") as source:
            raw = source.read(32 * 1024 + 1)
        if len(raw) > 32 * 1024:
            raise ValueError("profile exceeds 32 KiB")
        profile = json.loads(raw)
        ckb, stem = profile["ckb"], profile["stem"]
        rpc = urlsplit(ckb["rpc"])
        local_hosts = {"127.0.0.1", "localhost", "10.0.2.2"}
        if ckb.get("hrp") != "ckt":
            raise ValueError("a CKB testnet profile is required")
        if not profile.get("bridge") and not ((args.markets or args.staking) and profile.get("checkpoint")):
            raise ValueError("provide a CKB bridge profile or a network profile with a CKB checkpoint")
        if args.staking and not profile.get("staking"):
            raise ValueError("The devnet profile must provide the CKB Stake Registry")
        if args.xudt or args.mixed_payment:
            tokens = profile["bridge"].get("tokens", [])
            if len(tokens) != 1 or tokens[0].get("decimals") != 0:
                raise ValueError("The xUDT case requires one zero-decimal xUDT lane in the profile")
            if args.mixed_payment and not (profile.get("capped_token") and profile.get("collectible")):
                raise ValueError("The mixed payment requires capped-token and collectible deployments")
        if args.space_assets or args.stem_space_assets or args.council:
            tokens = profile["bridge"].get("tokens", [])
            spores = profile["bridge"].get("spores", [])
            if len(tokens) + len(spores) != 1 or (tokens and tokens[0].get("decimals") != 0):
                raise ValueError("The shared treasury case requires one zero-decimal xUDT or one Spore lane")
            if args.stem_space_assets and not profile.get("shared_vault"):
                raise ValueError("The STEM treasury case requires a shared-vault deployment")
        if args.spore or args.intercell:
            bridge = profile["bridge"]
            route = bridge.get("spores", []) if args.spore else bridge.get("intercell", {}).get("mailboxes", [])
            if len(route) != 1 or not bridge.get("reference_authority"):
                selection = "Spore route" if args.spore else "Intercell mailbox"
                raise ValueError(f"The devnet profile must provide one {selection} and its reference authority")
        if args.markets:
            venues = profile.get("markets", {}).get("venues", [])
            if len(venues) != 2 or {venue.get("kind") for venue in venues} != {"amm", "clob"}:
                raise ValueError("The devnet profile must provide one seeded AMM and one seeded CLOB")
        if (rpc.scheme != "http" or rpc.hostname not in local_hosts or rpc.username is not None or rpc.fragment
                or stem["host"] not in local_hosts or not isinstance(stem["port"], int)
                or not 1 <= stem["port"] <= 65535 or rpc.port == 0):
            raise ValueError("profile must point to local HTTP CKB RPC and local STEM TCP ports")
    except (OSError, ValueError, KeyError, TypeError) as error:
        options.error(str(error))

    adb = [args.adb, "-s", args.serial]
    try:
        device_state = subprocess.check_output([*adb, "get-state"], text=True).strip()
    except (OSError, subprocess.CalledProcessError) as error:
        options.error(f"ADB could not open the specified Android device ({error})")
    if device_state != "device":
        options.error("the specified Android device is unavailable")
    android = WALLET / "android"
    run(["./gradlew", ":app:assembleDebug", ":app:assembleDebugAndroidTest", "-PwalletAcceptance=true"], cwd=android)
    outputs = android / "app/build/outputs/apk"
    run([*adb, "install", "-r", "-t", str(outputs / "debug/app-debug.apk")])
    run([*adb, "install", "-r", "-t", str(outputs / "androidTest/debug/app-debug-androidTest.apk")])

    with ExitStack() as forwards:
        def reverse(host_port):
            target = f"tcp:{host_port}"
            if args.mixed_payment or args.spaces or args.council or args.spore or args.apps:
                # Some platform-tools versions drop the reverse listener for an assigned port.
                run([*adb, "reverse", "--no-rebind", target, target])
                device_port = host_port
            else:
                assigned = subprocess.check_output([*adb, "reverse", "--no-rebind", "tcp:0", target], text=True)
                device_port = int(assigned.strip().removeprefix("tcp:"))
                if not 1 <= device_port <= 65535:
                    raise ValueError("ADB returned an invalid reverse port")
            forwards.callback(subprocess.run, [*adb, "reverse", "--remove", f"tcp:{device_port}"], check=False)
            return device_port

        ckb_port = reverse(rpc.port or 80)
        ckb["rpc"] = urlunsplit(("http", f"127.0.0.1:{ckb_port}", rpc.path, rpc.query, ""))
        stem.update(host="127.0.0.1", port=reverse(stem["port"]))
        payload = json.dumps(profile, ensure_ascii=False, separators=(",", ":")).encode()
        if len(payload) > 32 * 1024:
            options.error("profile with forwarded ports exceeds 32 KiB")
        encoded = base64.urlsafe_b64encode(payload).decode()
        if args.staking:
            test = "stakingAndDelegationFollowCheckpointedRegistryApplications"
        elif args.markets:
            test = "ammAndClobExecuteAndCheckpointThroughTheAndroidWallet"
        elif args.funding:
            test = "fundingControlsThroughRealAndroidPayments"
        elif args.intercell:
            test = "intercellMessagesCrossBothNetworksThroughTheAndroidWallet"
        elif args.spore:
            test = "sporeRoundTripThroughTheAndroidWallet"
        elif args.spaces:
            test = "sharedSpacesCollectOnChainApprovalsAndEnforceTheUnlock"
        elif args.space_assets:
            test = "sharedTreasuryReceivesAndPaysAssetsWithIndependentApprovals"
        elif args.stem_space_assets:
            test = "stemTreasuryReceivesAndPaysBridgeAssetsWithIndependentApprovals"
        elif args.council:
            test = "councilDecisionsAndRuleChangesRequireCurrentSigners"
        elif args.apps:
            test = "websiteRequestsReturnOnlyReviewedSignaturesToTheConnectedOrigin"
        elif args.peers:
            test = "pairedDevicesReturnOfflineApprovalsAndRevokeEachOther"
        else:
            test = "dualNetworkPaymentsAndBridgeRoundTripThroughTheAndroidWallet"
        scenario = ("WalletNativePaymentAssetsTest#certifiesBridgeFundedMixedPaymentAndChecksRecipientBalances"
                    if args.mixed_payment else f"WalletDevnetTest#{test}")
        command = [*adb, "shell", "am", "instrument", "-w", "-r", "-e", "class", f"org.stem.wallet.{scenario}",
                   "-e", "stemWalletProfile", encoded, "-e", "stemWalletTimeout", str(args.stage_timeout),
                   "-e", "stemWalletXudt", "true" if args.xudt else "false",
                   *(["-e", "stemMixedPaymentScreens", "true"] if args.mixed_payment else []),
                   *([] if not args.apps else ["-e", "stemAppFixture", args.apps[0], "-e", "stemCommunityFixture", args.apps[1]]),
                   *([] if not args.peers else ["-e", "stemPeerRelay", args.peers]),
                   "org.stem.wallet.dev.acceptance.test/androidx.test.runner.AndroidJUnitRunner"]
        output = args.events_file.open("w+", encoding="utf-8") if args.events_file else tempfile.TemporaryFile(mode="w+", encoding="utf-8")
        with output:
            try:
                result = subprocess.run(command, stdout=output, stderr=subprocess.STDOUT,
                                        timeout=args.stage_timeout * (60 if args.staking else 44 if args.xudt or args.markets else 28) + 120)
            finally:
                output.seek(0)
                events = output.read()
                print(events, end="", flush=True)
        statuses = re.findall(r"^INSTRUMENTATION_STATUS_CODE:\s*(-?\d+)\s*$", events, re.MULTILINE)
        if (result.returncode != 0 or [status for status in statuses if status != "2"] != ["1", "0"]
                or ("walletDevnetAppSpace=" if args.apps else "walletDevnetTransactions=") not in events
                or "INSTRUMENTATION_CODE: -1" not in events):
            raise SystemExit("Android devnet acceptance did not pass")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenario", choices=("wallet", "execution", "lifecycle", "android", "android-devnet",
                                             "bridge", "spore", "intercell", "markets", "spore-wallet", "xudt-wallet", "delegation"))
    parser.add_argument("arguments", nargs=argparse.REMAINDER, help="forwarded to the chosen deployment fixture")
    args = parser.parse_args()
    revision = (WALLET / "STEM_REVISION").read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise SystemExit("STEM_REVISION is not a full Git commit ID")
    print(f"Protocol base {revision}", flush=True)
    if args.scenario == "wallet":
        sdk = subprocess.check_output([sys.executable, WALLET / "android/pin_sdk.py"], cwd=ROOT, text=True).strip()
        run(["cargo", "+1.98.1", "test", "--locked", "-p", "stem-wallet-android"], cwd=sdk)
        run(["node", "--test", "wallet/ccc/transaction.test.mjs"])
    elif args.scenario == "execution":
        run(["cargo", "test", "--locked", "--release", "--lib", "wallet_cell_scan_keeps_one_view_after_a_payment_commits"])
        run(["cargo", "test", "--locked", "--release", "--lib", "wallet_execution_scan_batches_transaction_ids_in_a_committed_range"])
        for name in (
            "wallet_finds_cells_by_complete_script_identity",
            "wallet_stake_registration_increase_and_exit_execute_on_ckb_vm",
            "wallet_delegation_and_unbonding_execute_on_ckb_vm",
            "wallet_stake_rewards_accrue_and_settle_after_a_real_ckb_committee_handoff",
            "wallet_intercell_crosses_ckb_and_stem_and_rejects_replay",
            "wallet_capacity_round_trips_through_the_ckb_vault",
            "wallet_amm_funds_fees_and_certifies_slippage_race",
            "wallet_clob_places_and_cancels_a_partially_filled_limit_order",
            "wallet_market_seed_registers_a_funded_devnet",
            "bridge_mint_burn_and_payout_commit_backing_and_replay_state",
            "lineage_amm_enforces_slippage_payer_and_two_asset_groups",
            "native_clob_enforces_priority_ownership_and_atomic_rejection",
        ):
            run(["cargo", "test", "--locked", "--release", "--test", "native_store", name])
    elif args.scenario == "android-devnet":
        android_devnet(args.arguments[1:] if args.arguments[:1] == ["--"] else args.arguments)
    elif args.scenario in ("lifecycle", "android"):
        task = ":app:testDebugUnitTest" if args.scenario == "lifecycle" else ":app:connectedDebugAndroidTest"
        flags = args.arguments[1:] if args.arguments[:1] == ["--"] else args.arguments
        run(["./gradlew", task, *flags], cwd=WALLET / "android")
    elif args.scenario in ("spore-wallet", "xudt-wallet"):
        flag, env_key, test = {
            "spore-wallet": ("--spore-v2", "STEM_WALLET_SPORE_V2", "wallet_spore_preserves_the_original_across_ckb_and_stem"),
            "xudt-wallet": ("--xudt", "STEM_WALLET_XUDT", "wallet_xudt_round_trips_through_the_original_ckb_type"),
        }[args.scenario]
        options = argparse.ArgumentParser(prog=f"wallet/acceptance.py {args.scenario}")
        options.add_argument(flag, dest="contract", type=Path, required=True, help="published CKB RISC-V executable")
        fixture = options.parse_args(args.arguments)
        env = dict(os.environ)
        env[env_key] = str(fixture.contract.resolve(strict=True))
        run(["cargo", "test", "--locked", "--release", "--test", "native_store", test, "--", "--ignored"], env=env)
    else:
        fixture = {
            "bridge": "jolteon_bridge_localnet.py",
            "spore": "jolteon_bridge_localnet.py",
            "intercell": "jolteon_bridge_localnet.py",
            "markets": "jolteon_bridge_localnet.py",
            "delegation": "jolteon_stake_localnet.py",
        }[args.scenario]
        flags = args.arguments[1:] if args.arguments[:1] == ["--"] else args.arguments
        run([sys.executable, str(ROOT / "tools" / fixture), *flags])


if __name__ == "__main__":
    main()
