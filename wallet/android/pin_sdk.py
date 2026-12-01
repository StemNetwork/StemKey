"""Materialize the wallet's published STEM base from Git objects."""
import io
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
from tempfile import NamedTemporaryFile

REPO = Path(__file__).resolve().parents[2]
WALLET = REPO / "wallet"
STEM_UPSTREAM = "https://github.com/a19q3/stem.git"


def snapshot():
    revision = (WALLET / "STEM_REVISION").read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ValueError("STEM_REVISION is not a full Git commit ID")
    if subprocess.run(["git", "cat-file", "-e", f"{revision}^{{commit}}"], cwd=REPO,
                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
        subprocess.run(["git", "fetch", "--no-tags", "--depth=1", "--no-write-fetch-head",
                        STEM_UPSTREAM, revision], cwd=REPO, check=True)
    dest = REPO / "target/android-wallet-sdk" / revision
    if not dest.exists():
        data = subprocess.check_output([
            "git", "archive", revision, "Cargo.toml", "ledger", "intent",
            "bridge-wire", "stake", "vendor",
        ], cwd=REPO)
        dest.mkdir(parents=True, exist_ok=True)
        with tarfile.open(fileobj=io.BytesIO(data)) as archive:
            archive.extractall(dest, filter="data")
    proof = dest / "src/l1_proof.rs"
    if not proof.exists():
        proof.parent.mkdir(parents=True, exist_ok=True)
        proof.write_bytes(subprocess.check_output(["git", "show", f"{revision}:src/l1_proof.rs"], cwd=REPO))
    source = subprocess.check_output(["git", "show", f"{revision}:Cargo.toml"], cwd=REPO, text=True)
    manifest = "[workspace]" + source.split("[workspace]", 1)[1]
    manifest = re.sub(r"^members = .*", 'members = ["wallet/native"]', manifest, count=1, flags=re.M)
    manifest = re.sub(r"^default-members = .*\n", "", manifest, count=1, flags=re.M)
    # The wallet links the ledger and its wire dependencies. It has no VM or database dependency.
    manifest = re.sub(r"(?ms)^\[patch\.[^\n]+\]\n.*?(?=^\[|\Z)", "", manifest)
    (dest / "Cargo.toml").write_text(manifest)

    shutil.copytree(WALLET / "native", dest / "wallet/native", dirs_exist_ok=True,
                    ignore=shutil.ignore_patterns("target"))
    for name in ("capped_token_wire.rs", "collectible_wire.rs", "shared_vault_wire.rs", "governance_wire.rs"):
        wire = Path("contracts/src") / name
        (dest / wire).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(REPO / wire, dest / wire)
    lock = WALLET / "SDK.lock"
    if lock.exists():
        with NamedTemporaryFile(dir=dest, delete=False) as staged:
            staged.write(lock.read_bytes())
        os.replace(staged.name, dest / "Cargo.lock")
    return dest


if __name__ == "__main__":
    print(snapshot())
