#!/usr/bin/env python3
"""Build the STEM Wallet JNI library with the Android NDK."""

import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys

from pin_sdk import snapshot

repo = Path(__file__).resolve().parents[2]
source = snapshot()
output = Path(sys.argv[1]).resolve()
sdk = Path(os.environ.get("ANDROID_HOME", os.environ.get("ANDROID_SDK_ROOT", Path.home() / "Android/Sdk")))
ndk = Path(os.environ.get("ANDROID_NDK_HOME", sdk / "ndk" / "27.1.12297006"))
host = {"Linux": "linux-x86_64", "Darwin": "darwin-x86_64"}[platform.system()]
bin_dir = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin"
targets = {"arm64-v8a": "aarch64-linux-android", "x86_64": "x86_64-linux-android"}
abis = sys.argv[2].split(",")
for old in output.glob("*/libstem_wallet_android.so"):
    if old.parent.name not in abis:
        old.unlink()

for abi in abis:
    target = targets[abi]
    clang = bin_dir / f"{target}28-clang"
    if not clang.is_file():
        raise SystemExit(f"Android NDK linker not found at {clang}")
    env = dict(os.environ)
    build_root = repo / "target" / "android-wallet"
    env["CARGO_TARGET_DIR"] = str(build_root)
    prefix = "CARGO_TARGET_" + target.upper().replace("-", "_")
    env[prefix + "_LINKER"] = str(clang)
    env[prefix + "_RUSTFLAGS"] = "-C link-arg=-Wl,-z,max-page-size=16384"
    env["CC_" + target.replace("-", "_")] = str(clang)
    env["AR_" + target.replace("-", "_")] = str(bin_dir / "llvm-ar")
    subprocess.run(
        ["cargo", "+1.98.1", "build", "--locked", "--release", "-p", "stem-wallet-android", "--target", target],
        cwd=source, env=env, check=True,
    )
    dest = output / abi
    dest.mkdir(parents=True, exist_ok=True)
    shutil.copy2(build_root / target / "release" / "libstem_wallet_android.so", dest)
