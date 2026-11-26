#!/usr/bin/env python3
"""Direct-dependency whitelist (docs/03 section 6.1) and dependency direction (docs/05 section 4)."""

import json
import subprocess
import sys

ALL = "*"
PROVISIONING = "oms-card-provisioning"
BITCOIN_USERS = {"oms-core", PROVISIONING, "oms-signer-satochip", "oms-signer-seed-testing", "oms-cli"}
KEYCARD = "oms-signer-keycard"

# crate -> (packages allowed as a normal/build dependency, allowed as a dev-dependency anywhere)
WHITELIST = {
    "bitcoin": (BITCOIN_USERS | {KEYCARD}, False),
    "miniscript": (BITCOIN_USERS, False),
    "bip39": (BITCOIN_USERS, False),
    "secp256k1": (BITCOIN_USERS | {KEYCARD}, False),
    "zeroize": (ALL, True),
    "thiserror": (ALL, True),
    "uniffi": ({"oms-ffi"}, False),
    "zeroizing-alloc": ({"oms-ffi"}, False),
    "aes": ({"oms-signer-satochip", KEYCARD}, False),
    "cbc": ({"oms-signer-satochip"}, False),
    "hmac": ({"oms-signer-satochip"}, False),
    "sha1": ({"oms-signer-satochip"}, False),
    "sha2": ({"oms-signer-satochip", KEYCARD}, False),
    "getrandom": ({"oms-signer-satochip", PROVISIONING, KEYCARD}, False),
    "ccm": ({KEYCARD}, False),
    "hkdf": ({KEYCARD}, False),
    "pcsc": ({"oms-pcsc"}, False),
    "clap": ({"oms-cli"}, False),
    "hex": ({"oms-cli"}, True),
    "serde_json": (set(), True),
}

TESTING = "oms-signer-seed-testing"
FORBIDDEN_RELEASE_BACKENDS = {TESTING, "oms-pcsc", "oms-cli"}


def is_backend(name):
    return name.startswith("oms-signer-") and name not in ("oms-signer-api", TESTING)


def internal_allowed(pkg, dep, kind):
    """Dependency direction: app -> oms-ffi -> {oms-core, backends} -> oms-signer-api."""
    if dep == TESTING:
        return kind == "dev" or pkg == "oms-cli"
    if pkg == "oms-signer-api":
        return False
    if pkg == "oms-core":
        return dep == "oms-signer-api"
    if is_backend(pkg) or pkg == "oms-pcsc":
        return dep == "oms-signer-api"
    if pkg == PROVISIONING:
        return dep == "oms-signer-api"
    if pkg == TESTING:
        return dep in ("oms-signer-api", PROVISIONING)
    if pkg == "oms-ffi":
        return dep in ("oms-core", "oms-signer-api", PROVISIONING) or is_backend(dep)
    if pkg == "oms-cli":
        return True
    return False


def main():
    meta = json.loads(
        subprocess.run(
            ["cargo", "metadata", "--format-version", "1", "--no-deps", "--locked"],
            check=True,
            capture_output=True,
            text=True,
        ).stdout
    )
    internal = {p["name"] for p in meta["packages"]}
    errors = []
    for pkg in meta["packages"]:
        name = pkg["name"]
        for dep in pkg["dependencies"]:
            dname, kind = dep["name"], dep["kind"] or "normal"
            where = f"{name} -> {dname} ({kind})"
            if dname in internal:
                if not internal_allowed(name, dname, kind):
                    errors.append(f"dependency direction violated: {where}")
                continue
            if dname not in WHITELIST:
                errors.append(f"not in docs/03 section 6.1 whitelist: {where}")
                continue
            if not dep["req"].startswith("="):
                errors.append(f"version not pinned with '=': {where} {dep['req']}")
            normal_users, dev_ok = WHITELIST[dname]
            if kind == "dev":
                ok = dev_ok or normal_users == ALL or name in normal_users
            else:
                ok = normal_users == ALL or name in normal_users
            if not ok:
                errors.append(f"crate not allowed here: {where}")

    tree = subprocess.run(
        ["cargo", "tree", "-p", "oms-ffi", "--edges", "normal,build", "--prefix", "none", "--locked"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    forbidden = FORBIDDEN_RELEASE_BACKENDS.intersection(line.split()[0] for line in tree.splitlines())
    if forbidden:
        errors.append("forbidden crate(s) in the oms-ffi release dependency graph: " + ", ".join(sorted(forbidden)))

    for error in errors:
        print(error, file=sys.stderr)
    if errors:
        sys.exit(1)
    print(f"checked {len(meta['packages'])} workspace crates")


if __name__ == "__main__":
    main()
