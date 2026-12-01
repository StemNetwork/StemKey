#!/usr/bin/env python3
"""Build the pinned Pocket Node CKB verifier for StemKey Android."""
import io
import hashlib
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile

POCKET_NODE = "https://github.com/RaheemJnr/pocket-node.git"
REVISION = "254ef33d19ea649e39bc33039241a3b9fe57c8d2"
TREE = "b9a404ada4a18879aaae20314fb7beb58d803a84"
SOURCE_PATH = "external/ckb-light-client"
TARGETS = {"arm64-v8a": "aarch64-linux-android", "x86_64": "x86_64-linux-android"}
ROOT = Path(__file__).resolve().parents[2]
DEVNET_PATCH = Path(__file__).with_name("ckb-light-devnet.patch")


def snapshot():
    target = ROOT / "target" / "ckb-light-sdk"
    target.mkdir(parents=True, exist_ok=True)
    overlay = hashlib.sha256(DEVNET_PATCH.read_bytes()).hexdigest()[:12]
    ready = target / f"{REVISION}-{overlay}"
    if ready.is_dir():
        return ready / SOURCE_PATH
    with tempfile.TemporaryDirectory(dir=target) as work:
        repo = Path(work) / "pocket-node"
        subprocess.run(["git", "init", "--bare", repo], check=True, stdout=subprocess.DEVNULL)
        subprocess.run(["git", "-C", repo, "fetch", "--no-tags", "--depth=1", POCKET_NODE, REVISION], check=True)
        tree = subprocess.check_output(["git", "-C", repo, "rev-parse", f"{REVISION}:{SOURCE_PATH}"], text=True).strip()
        if tree != TREE:
            raise ValueError("Pocket Node CKB light-client source differs from the pin")
        data = subprocess.check_output(["git", "-C", repo, "archive", REVISION, SOURCE_PATH])
        staged = Path(work) / "source"
        staged.mkdir()
        with tarfile.open(fileobj=io.BytesIO(data), mode="r:") as archive:
            archive.extractall(staged, filter="data")
        env = os.environ.copy()
        env["GIT_CEILING_DIRECTORIES"] = str(Path(work))
        subprocess.run(["git", "apply", DEVNET_PATCH], cwd=staged, env=env, check=True)
        staged.rename(ready)
    return ready / SOURCE_PATH


def main():
    output = Path(sys.argv[1]).resolve()
    abis = sys.argv[2].split(",")
    source = snapshot()
    sdk = Path(os.environ.get("ANDROID_HOME", os.environ.get("ANDROID_SDK_ROOT", Path.home() / "Android/Sdk")))
    ndk = Path(os.environ.get("ANDROID_NDK_HOME", sdk / "ndk" / "27.1.12297006"))
    host = {"Linux": "linux-x86_64", "Darwin": "darwin-x86_64"}[platform.system()]
    bin_dir = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin"
    build = ROOT / "target" / "android-ckb-light"
    for stale in output.glob("*/libckb_light_client_lib.so"):
        if stale.parent.name not in abis:
            stale.unlink()
    for abi in abis:
        target = TARGETS[abi]
        clang = bin_dir / f"{target}28-clang"
        if not clang.is_file():
            raise SystemExit(f"Android NDK linker not found at {clang}")
        env = os.environ.copy()
        cargo_prefix = "CARGO_TARGET_" + target.upper().replace("-", "_")
        cc_suffix = target.replace("-", "_")
        env.update({
            "CARGO_TARGET_DIR": str(build),
            cargo_prefix + "_LINKER": str(clang),
            cargo_prefix + "_RUSTFLAGS": "-C link-arg=-Wl,-z,max-page-size=16384",
            "CC_" + cc_suffix: str(clang),
            "AR_" + cc_suffix: str(bin_dir / "llvm-ar"),
            "ANDROID_NDK_HOME": str(ndk),
        })
        subprocess.run(
            ["cargo", "+1.95.0", "build", "--locked", "--release", "--lib", "-p", "ckb-light-client-lib",
             "--features", "jni-bridge", "--target", target],
            cwd=source, env=env, check=True,
        )
        dest = output / abi
        dest.mkdir(parents=True, exist_ok=True)
        binary = "libckb_light_client_lib.so"
        shutil.copy2(build / target / "release" / binary, dest / binary)


if __name__ == "__main__":
    main()
