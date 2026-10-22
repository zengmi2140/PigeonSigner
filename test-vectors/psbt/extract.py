#!/usr/bin/env python3
"""Extracts PSBT test vectors from pinned external sources into JSON.

Usage: extract.py <bips-checkout> <seedsigner-checkout> <shieldsigner-checkout> [output-dir]

Every source file is pinned by SHA-256 and the script stops if one differs.
Upstream expectations are read from the sources themselves; the project's own
expectation for each case follows docs/04 section 3.1 and is written next to
the upstream one together with any difference. Only the standard library is
used and the output is deterministic.
"""

import ast
import base64
import hashlib
import json
import re
import struct
import sys
from pathlib import Path

BIPS_COMMIT = "c0c5aea41e6a334d34db4ca87ae53bbfd7f268d1"
SEEDSIGNER_COMMIT = "e92c4ea60d36dec8a2dec978bac1100e3dbe5892"
SHIELDSIGNER_COMMIT = "9cd8d6f02188dfd3e91224b6f0971c488b84a733"
STATUS = "approved by AI under docs/05 section 2.1; see docs/reports/审批记录.md A-012"
SCOPE = "Public test data only; never fund these keys"

SOURCES = {
    "bip-0174.mediawiki": "f2a8e1a9c9e31cc7f607b3c7e2419c63eeccc4bd5b725968cde54ab8cfa1d410",
    "bip-0143.mediawiki": "62bc71351563e68baeb12643c68355d217953ae9eb6a6e68b2b0323275b6beec",
    "bip-0039/english.txt": "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda",
    "tests/psbt_testing_util.py": "b9bef23fdc0a15a5f7edfc94b3fb664ace67d7774d41d1708b6d8da56c9380c7",
    "tests/test_psbt_parser.py": "920e3f0cf3b30c37b2d94ef7d3a5c980122e8ae0aacc3e3e20b1313b389d393c",
    "tests/psbt_suite_util.py": "d70ec1169148d62e5e3ebf088d257f8b0f2593b5b2acee2c8e25263968922309",
}

MAX_MONEY = 21_000_000 * 100_000_000


def read_pinned(root, name, binary=False):
    data = (root / name).read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    if digest != SOURCES[name]:
        sys.exit(f"{root / name}: sha256 {digest} does not match the pinned source")
    return data if binary else data.decode("utf-8")


def require(text, fragment):
    if fragment not in text:
        sys.exit(f"expected text not found in source: {fragment!r}")


# --------------------------------------------------------------- PSBT bytes

def read_compact(data, pos):
    first = data[pos]
    if first < 0xFD:
        return first, pos + 1
    width = {0xFD: 2, 0xFE: 4, 0xFF: 8}[first]
    return int.from_bytes(data[pos + 1 : pos + 1 + width], "little"), pos + 1 + width


def compact(n):
    if n < 0xFD:
        return bytes([n])
    if n <= 0xFFFF:
        return b"\xfd" + n.to_bytes(2, "little")
    return b"\xfe" + n.to_bytes(4, "little")


def read_map(data, pos):
    pairs = []
    while True:
        key_len, pos = read_compact(data, pos)
        if key_len == 0:
            return pairs, pos
        key = data[pos : pos + key_len]
        pos += key_len
        value_len, pos = read_compact(data, pos)
        pairs.append((key, data[pos : pos + value_len]))
        pos += value_len


def write_map(pairs):
    out = b""
    for key, value in pairs:
        out += compact(len(key)) + key + compact(len(value)) + value
    return out + b"\x00"


def parse_tx(raw):
    """Non-witness serialization only, as in PSBT_GLOBAL_UNSIGNED_TX."""
    pos = 4
    n_in, pos = read_compact(raw, pos)
    inputs = []
    for _ in range(n_in):
        start = pos
        pos += 36
        script_len, pos = read_compact(raw, pos)
        pos += script_len + 4
        inputs.append(raw[start:pos])
    n_out, pos = read_compact(raw, pos)
    outputs = []
    for _ in range(n_out):
        start = pos
        pos += 8
        script_len, pos = read_compact(raw, pos)
        pos += script_len
        outputs.append(raw[start:pos])
    return {"version": raw[:4], "inputs": inputs, "outputs": outputs, "locktime": raw[pos : pos + 4]}


def write_tx(tx):
    return (
        tx["version"]
        + compact(len(tx["inputs"]))
        + b"".join(tx["inputs"])
        + compact(len(tx["outputs"]))
        + b"".join(tx["outputs"])
        + tx["locktime"]
    )


def parse_psbt(raw):
    if raw[:5] != b"psbt\xff":
        sys.exit("not a binary PSBT")
    glob, pos = read_map(raw, 5)
    tx = parse_tx(dict(glob)[b"\x00"])
    inputs, outputs = [], []
    for _ in tx["inputs"]:
        pairs, pos = read_map(raw, pos)
        inputs.append(pairs)
    for _ in tx["outputs"]:
        pairs, pos = read_map(raw, pos)
        outputs.append(pairs)
    if pos != len(raw):
        sys.exit("trailing bytes after PSBT")
    return {"global": glob, "tx": tx, "inputs": inputs, "outputs": outputs}


def write_psbt(psbt):
    glob = [(k, write_tx(psbt["tx"]) if k == b"\x00" else v) for k, v in psbt["global"]]
    return (
        b"psbt\xff"
        + write_map(glob)
        + b"".join(write_map(m) for m in psbt["inputs"])
        + b"".join(write_map(m) for m in psbt["outputs"])
    )


def witness_utxo_value(pairs):
    value = dict(pairs).get(b"\x01")
    if value is None:
        sys.exit("fixture input without witness_utxo")
    return int.from_bytes(value[:8], "little")


def fingerprints(pairs, key_type):
    return sorted({v[:4].hex() for k, v in pairs if k[0] == key_type})


# --------------------------------------------------------------- BIP174 / BIP143

def bip174(text):
    section = text.split("==Test Vectors==", 1)[1].split("==Rationale==", 1)[0]
    invalid_part, rest = section.split("The following are valid PSBTs:", 1)
    valid_part, rest = rest.split("Fails Signer checks", 1)
    signer_part, chain_part = rest.split("The private keys in the tests below", 1)

    def cases(part, prefix):
        found = []
        for i, (title, hexdata, b64) in enumerate(
            re.findall(
                r"\* Case: (.+?)\n\*\* Bytes in Hex: <pre>([0-9a-f]+)</pre>\n\*\* Base64 String: <pre>([A-Za-z0-9+/=]+)</pre>",
                part,
            )
        ):
            if base64.b64decode(b64) != bytes.fromhex(hexdata):
                sys.exit(f"BIP174 {title}: hex and base64 differ")
            found.append({"id": f"{prefix}-{i + 1}", "description": title.strip(), "psbt_hex": hexdata})
        return found

    invalid = cases(invalid_part, "invalid")
    valid = cases(valid_part, "valid")
    signer = cases(signer_part, "signer-check")
    if (len(invalid), len(valid), len(signer)) != (20, 10, 4):
        sys.exit(f"BIP174: unexpected case counts {len(invalid)}, {len(valid)}, {len(signer)}")
    roles = []
    for i, hexdata in enumerate(re.findall(r"\* Bytes in Hex: <pre>(70736274ff[0-9a-f]+)</pre>", chain_part)):
        roles.append({"id": f"role-{i + 1}", "psbt_hex": hexdata})
    if len(roles) != 13:
        sys.exit(f"BIP174: expected 13 role PSBTs, found {len(roles)}")
    return {
        "status": STATUS,
        "source": "https://github.com/bitcoin/bips/blob/master/bip-0174.mediawiki (Test Vectors)",
        "source_commit": BIPS_COMMIT,
        "source_sha256": SOURCES["bip-0174.mediawiki"],
        "scope": SCOPE,
        "expected": {
            "invalid": "decoding fails",
            "valid": "decoding succeeds",
            "roles": "decoding succeeds and serializing yields the same bytes (each role output is produced by the reference implementation in canonical order)",
            "signer_checks": "not applicable: the cases exercise P2PKH / P2SH / P2WSH signer checks, and version 1 signs only P2WPKH inputs owned by the current wallet",
        },
        "invalid": invalid,
        "valid": valid,
        "signer_checks": signer,
        "roles": roles,
    }


def bip143(text):
    block = text.split("=== Native P2WPKH ===", 1)[1].split("=== P2SH-P2WPKH ===", 1)[0]
    unsigned = re.search(r"The following is an unsigned transaction:\n\s+([0-9a-f]+)", block).group(1)
    second = re.search(
        r"The second input comes from a P2WPKH witness program:\n\s+scriptPubKey : ([0-9a-f]+), value: (\d+)", block
    )
    sighash = re.search(r"sigHash:\s+([0-9a-f]{64})", block).group(1)
    signature = re.search(r"signature:\s+([0-9a-f]+)", block).group(1)
    witness = re.search(r"witness\s+00\n\s+02 47([0-9a-f]{142}) 21([0-9a-f]{66})", block)
    if witness.group(1) != signature:
        sys.exit("BIP143: witness signature differs from the listed signature")
    return {
        "status": STATUS,
        "source": "https://github.com/bitcoin/bips/blob/master/bip-0143.mediawiki (Example: Native P2WPKH)",
        "source_commit": BIPS_COMMIT,
        "source_sha256": SOURCES["bip-0143.mediawiki"],
        "scope": SCOPE,
        "not_applicable": "The P2SH-P2WPKH and P2WSH examples sign input types version 1 does not sign (docs/04 section 3 item 1).",
        "native_p2wpkh": {
            "unsigned_tx_hex": unsigned,
            "input_index": 1,
            "script_pubkey_hex": second.group(1),
            "amount_sat": int(second.group(2)) * 100_000_000,
            "sighash_type": "ALL",
            "sighash_hex": sighash,
            "signature_hex": signature,
            "public_key_hex": witness.group(2),
        },
    }


# --------------------------------------------------------------- SeedSigner

def class_constants(source, class_name):
    tree = ast.parse(source)
    values = {}
    for node in tree.body:
        if isinstance(node, ast.ClassDef) and node.name == class_name:
            for stmt in node.body:
                if isinstance(stmt, ast.Assign) and isinstance(stmt.targets[0], ast.Name):
                    name = stmt.targets[0].id
                    value = stmt.value
                    if isinstance(value, ast.Constant) and isinstance(value.value, str):
                        values[name] = value.value
                    elif (
                        isinstance(value, ast.Call)
                        and getattr(value.func, "id", "") == "Seed"
                        and isinstance(value.args[0], ast.Call)
                    ):
                        values[name] = ast.literal_eval(value.args[0].func.value)
    return values


def word_indices(mnemonic, wordlist):
    return [wordlist.index(word) for word in mnemonic.split(" ")]


def add_outputs(psbt_raw, outputs):
    """Appends (scope_hex, amount) outputs the way SeedSigner's create_output does.

    The scopes carry PSBTv2 amount/script fields (0x03/0x04); their script becomes the
    unsigned tx output and the v2 fields are dropped, since a v0 PSBT must not carry them.
    """
    psbt = parse_psbt(psbt_raw)
    psbt["tx"]["outputs"] = []
    psbt["outputs"] = []
    for scope_hex, amount in outputs:
        pairs, end = read_map(bytes.fromhex(scope_hex), 0)
        fields = dict(pairs)
        script = fields[b"\x04"]
        psbt["tx"]["outputs"].append(amount.to_bytes(8, "little") + compact(len(script)) + script)
        psbt["outputs"].append([(k, v) for k, v in pairs if k not in (b"\x03", b"\x04")])
    return write_psbt(psbt)


def eval_param(node):
    if isinstance(node, ast.Constant):
        return node.value
    if isinstance(node, (ast.List, ast.Tuple)):
        return [eval_param(e) for e in node.elts]
    if isinstance(node, ast.Dict):
        return {eval_param(k): eval_param(v) for k, v in zip(node.keys, node.values)}
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        return eval_param(node.left) + eval_param(node.right)
    if isinstance(node, ast.Call) and ast.unparse(node.func) == "bip32.parse_path":
        return eval_param(node.args[0])
    sys.exit(f"unsupported parametrize expression: {ast.unparse(node)}")


def high_fee_table(test_source):
    tree = ast.parse(test_source)
    for node in ast.walk(tree):
        if isinstance(node, ast.FunctionDef) and node.name == "test_has_high_fee":
            rows = eval_param(node.decorator_list[0].args[1])
            break
    else:
        sys.exit("test_has_high_fee not found")
    table = []
    for i, (vin, vout_values, change_data, expected) in enumerate(rows):
        # True change is the change branch (path[-2] == 1); self-transfers stay recipients.
        change = sum(c["amount"] for c in change_data if c["verified_derivation_path"].split("/")[-2] == "1")
        table.append(
            {
                "id": f"has-high-fee-{i + 1}",
                "fee_sat": vin - sum(vout_values),
                "non_change_output_sat": sum(vout_values) - change,
                "high_fee": expected,
            }
        )
    return table


def seedsigner(root, wordlist):
    util = read_pinned(root, "tests/psbt_testing_util.py")
    tests = read_pinned(root, "tests/test_psbt_parser.py")
    data = class_constants(util, "PSBTTestData")
    for fragment in [
        "56,522,834 sats at 1/6",
        "1,990,245,069 sats at 1/0",
        "123,456 sats to bcrt1q7cw0wzy8g6mq5qvkpvhnk5gsps5ncy3srp0n2j",
        "1/7 address bcrt1q53j0xwuskuf5gnvynadh0hlazyy8srydlucrhg with amount 123,456 sats",
        "1/8 address bcrt1q5gtw3zfp4cx67yk5q42q6j6rfza8aqcwpyyslv with amount 56,399,242 sats",
        "1/9 address bcrt1q9rrg7399m43cn0yg4tz0v0ate89jgf2d6kpz7v with amount 1,990,121,477 sats",
        "Fee 272 sats",
        "Regtest 394aed14 m/84'/1'/0'",
    ]:
        require(util, fragment)
    require(tests, "assert psbt_parser.verified_input_amount == 56_522_834 + 1_990_245_069")
    require(tests, "psbt.inputs[1].non_witness_utxo.vout[0].value += 100_000")

    wallets = {}
    for name in ("seed", "two_input_seed"):
        mnemonic = data[name]
        wallets[name] = {
            "mnemonic": mnemonic,
            "word_indices": word_indices(mnemonic, wordlist),
            "passphrase": "",
            "network": "regtest",
            "account": 0,
        }

    two_inputs = base64.b64decode(data["SINGLE_SIG_NATIVE_SEGWIT_2_INPUTS"])
    parsed = parse_psbt(two_inputs)
    wallets["two_input_seed"]["master_fingerprint"] = fingerprints(parsed["inputs"][0], 0x06)[0]

    one_input = base64.b64decode(data["SINGLE_SIG_NATIVE_SEGWIT_1_INPUT"])
    one = parse_psbt(one_input)
    wallets["seed"]["master_fingerprint"] = fingerprints(one["inputs"][0], 0x06)[0]
    input_amount = witness_utxo_value(one["inputs"][0])

    change_hex = data["SINGLE_SIG_NATIVE_SEGWIT_CHANGE"]
    self_hex = data["SINGLE_SIG_NATIVE_SEGWIT_SELF_TRANSFER"]
    receive_hex = data["SINGLE_SIG_NATIVE_SEGWIT_RECEIVE"]
    recipient = 1_000_000
    fee = 5_000
    full_fee = 5_000

    def composed(outputs):
        return base64.b64encode(add_outputs(one_input, outputs)).decode()

    cases = [
        {
            "id": "two-inputs",
            "wallet": "two_input_seed",
            "source": "PSBTTestData.SINGLE_SIG_NATIVE_SEGWIT_2_INPUTS (complete PSBT; amounts from its comment)",
            "psbt_base64": data["SINGLE_SIG_NATIVE_SEGWIT_2_INPUTS"],
            "upstream": "verified_input_amount 56,522,834 + 1,990,245,069; 1 destination; 3 change at 1/7, 1/8, 1/9; fee 272; is_high_fee False",
            "expected": {
                "result": "review",
                "signed_inputs": [0, 1],
                "input_sat": 56_522_834 + 1_990_245_069,
                "fee_sat": 272,
                "payments": [{"address": "bcrt1q7cw0wzy8g6mq5qvkpvhnk5gsps5ncy3srp0n2j", "amount_sat": 123_456}],
                "change": [
                    {"index": 7, "address": "bcrt1q53j0xwuskuf5gnvynadh0hlazyy8srydlucrhg", "amount_sat": 123_456},
                    {"index": 8, "address": "bcrt1q5gtw3zfp4cx67yk5q42q6j6rfza8aqcwpyyslv", "amount_sat": 56_399_242},
                    {"index": 9, "address": "bcrt1q9rrg7399m43cn0yg4tz0v0ate89jgf2d6kpz7v", "amount_sat": 1_990_121_477},
                ],
                "warnings": [],
            },
        },
        {
            "id": "payment-and-change",
            "wallet": "seed",
            "source": "run_basic_test: SINGLE_SIG_NATIVE_SEGWIT_1_INPUT + RECEIVE + CHANGE, fee 5,000 (recipient amount fixed at 1,000,000 instead of random)",
            "psbt_base64": composed([(receive_hex, recipient), (change_hex, input_amount - recipient - fee)]),
            "upstream": "num_destinations 1, num_change_outputs 1, spend_amount = recipient, change_amount = input - recipient - fee, fee 5,000",
            "expected": {
                "result": "review",
                "signed_inputs": [0],
                "input_sat": input_amount,
                "fee_sat": fee,
                "payment_count": 1,
                "payment_sat": recipient,
                "change_count": 1,
                "change_sat": input_amount - recipient - fee,
                "warnings": [],
            },
        },
        {
            "id": "self-transfer",
            "wallet": "seed",
            "source": "run_basic_test: SINGLE_SIG_NATIVE_SEGWIT_1_INPUT + SELF_TRANSFER, fee 5,000",
            "psbt_base64": composed([(self_hex, input_amount - fee)]),
            "upstream": "num_destinations 0, num_change_outputs 1 (SeedSigner counts a self-transfer as change), fee 5,000",
            "expected": {
                "result": "review",
                "signed_inputs": [0],
                "input_sat": input_amount,
                "fee_sat": fee,
                "payment_count": 1,
                "payment_sat": input_amount - fee,
                "own_receive_payments": 1,
                "change_count": 0,
                "change_sat": 0,
                "warnings": [],
            },
            "difference": "docs/04 section 3.1 proves change on the change chain (/1/*) only; a receive-chain output is shown as a payment marked as an address of the current wallet",
        },
        {
            "id": "full-spend",
            "wallet": "seed",
            "source": "run_basic_test full spend: SINGLE_SIG_NATIVE_SEGWIT_1_INPUT + RECEIVE, no change (fee fixed at 5,000 instead of random, below the 120 sat/vB warning)",
            "psbt_base64": composed([(receive_hex, input_amount - full_fee)]),
            "upstream": "num_destinations 1, num_change_outputs 0, change_amount 0",
            "expected": {
                "result": "review",
                "signed_inputs": [0],
                "input_sat": input_amount,
                "fee_sat": full_fee,
                "payment_count": 1,
                "payment_sat": input_amount - full_fee,
                "change_count": 0,
                "change_sat": 0,
                "warnings": [],
            },
        },
        {
            "id": "high-fee",
            "wallet": "seed",
            "source": "test_parse_sets_is_high_fee: SINGLE_SIG_NATIVE_SEGWIT_1_INPUT + 50,000 recipient + 10,000 change",
            "psbt_base64": composed([(receive_hex, 50_000), (change_hex, 10_000)]),
            "upstream": "is_high_fee True",
            "expected": {
                "result": "review",
                "signed_inputs": [0],
                "input_sat": input_amount,
                "fee_sat": input_amount - 60_000,
                "payment_count": 1,
                "payment_sat": 50_000,
                "change_count": 1,
                "change_sat": 10_000,
                "warnings": ["high_fee", "high_fee_rate"],
            },
            "difference": "the fee rate of this fixture is also above 120 sat/vB, which docs/04 section 3.1 adds as a second warning",
        },
    ]
    require(tests, "psbt.inputs[0].witness_utxo.value += 100_000")
    require(tests, 'witness_utxo.script_pubkey = Script(b"\\x00\\x14" + b"\\x11" * 20)')
    require(tests, "psbt.inputs[0].non_witness_utxo.vout[0].value += 100_000")
    require(tests, "inp.vout = len(inp.non_witness_utxo.vout)")
    mutations = [
        {
            "id": "tampered-non-witness-utxo",
            "base": "full-spend",
            "upstream": "test_tampered_non_witness_utxo_raises: PSBTInputAmountVerificationError",
            "mutation": {"kind": "non_witness_utxo_output_value", "input": 0, "output": 0, "delta_sat": 100_000},
            "expected": {"result": "reject", "reason": "utxo_mismatch", "input": 0},
        },
        {
            "id": "witness-utxo-value-disagrees",
            "base": "full-spend",
            "upstream": "test_witness_utxo_value_disagreeing_with_non_witness_utxo_raises: PSBTInputAmountVerificationError",
            "mutation": {"kind": "witness_utxo_value", "input": 0, "delta_sat": 100_000},
            "expected": {"result": "reject", "reason": "utxo_mismatch", "input": 0},
        },
        {
            "id": "witness-utxo-script-disagrees",
            "base": "full-spend",
            "upstream": "test_witness_utxo_script_pubkey_disagreeing_with_non_witness_utxo_raises: PSBTInputAmountVerificationError",
            "mutation": {"kind": "witness_utxo_script", "input": 0, "script_hex": "0014" + "11" * 20},
            "expected": {"result": "reject", "reason": "utxo_mismatch", "input": 0},
        },
        {
            "id": "segwit-without-non-witness-utxo",
            "base": "full-spend",
            "upstream": "test_segwit_input_without_non_witness_utxo_is_allowed: parses, verified_input_amount = witness_utxo value",
            "mutation": {"kind": "remove_non_witness_utxo", "input": 0},
            "expected": {"result": "review", "signed_inputs": [0], "input_sat": input_amount},
        },
        {
            "id": "no-utxo-data",
            "base": "full-spend",
            "upstream": "test_input_with_no_utxo_data_raises: PSBTMissingInputUtxoError",
            "mutation": {"kind": "remove_all_utxo", "input": 0},
            "expected": {"result": "reject", "reason": "missing_utxo", "input": 0},
        },
        {
            "id": "outpoint-past-end",
            "base": "full-spend",
            "upstream": "test_outpoint_index_past_end_of_non_witness_utxo_raises: PSBTMissingInputUtxoError",
            "mutation": {"kind": "outpoint_past_non_witness_outputs", "input": 0},
            "expected": {"result": "reject", "reason": "utxo_mismatch", "input": 0},
            "difference": "reported as a mismatch between the outpoint and its previous transaction; signing is refused either way",
        },
        {
            "id": "second-input-tampered",
            "base": "two-inputs",
            "upstream": "test_every_input_is_checked_not_just_the_first: PSBTInputAmountVerificationError naming 'Input 1:'",
            "mutation": {"kind": "non_witness_utxo_output_value", "input": 1, "output": 0, "delta_sat": 100_000},
            "expected": {"result": "reject", "reason": "utxo_mismatch", "input": 1},
        },
    ]
    return {
        "status": STATUS,
        "source": "https://github.com/SeedSigner/seedsigner tests/psbt_testing_util.py and tests/test_psbt_parser.py",
        "source_commit": SEEDSIGNER_COMMIT,
        "source_sha256": {k: SOURCES[k] for k in ("tests/psbt_testing_util.py", "tests/test_psbt_parser.py")},
        "license": "MIT, Copyright (c) 2021 SeedSigner (see THIRD_PARTY_NOTICES.md)",
        "scope": SCOPE,
        "wallets": wallets,
        "cases": cases,
        "mutations": mutations,
        "high_fee_threshold": {
            "rule": "fee > 25% of the non-change output total (SeedSigner HIGH_FEES_WARNING_THRESHOLD)",
            "upstream": "test_has_high_fee parametrize table",
            "cases": high_fee_table(tests),
        },
    }


# --------------------------------------------------------------- ShieldSigner

def suite_vectors(source):
    tree = ast.parse(source)
    for node in tree.body:
        if isinstance(node, ast.Assign) and getattr(node.targets[0], "id", "") == "VECTORS":
            break
    else:
        sys.exit("VECTORS not found")
    vectors = {}
    for call in node.value.elts:
        name, category, trap, expect = (ast.unparse(a) for a in call.args)
        entry = {
            "category": ast.literal_eval(category),
            "trap": ast.literal_eval(trap),
            "expect": expect.split(".")[-1].lower(),
        }
        for keyword in call.keywords:
            text = ast.unparse(keyword.value)
            if keyword.arg == "reject_code":
                entry["reject_code"] = text.split(".")[-1]
            elif keyword.arg == "advisories":
                entry["advisories"] = sorted(re.findall(r"Advisory\.(\w+)", text))
            elif keyword.arg in ("input_amount", "output_amount", "owned_outputs", "num_outputs"):
                entry[keyword.arg] = eval_int(keyword.value)
        vectors[ast.literal_eval(name)] = entry
    return vectors


def eval_int(node):
    if isinstance(node, ast.Constant):
        return node.value
    sys.exit(f"unsupported amount expression: {ast.unparse(node)}")


def review(signed, fee=None, change=0, own_receive=0, payments=2, warnings=(), foreign=0, lock_time=None):
    expected = {
        "result": "review",
        "signed_inputs": signed,
        "foreign_inputs": foreign,
        "payment_count": payments,
        "own_receive_payments": own_receive,
        "change_count": change,
        "warnings": list(warnings),
    }
    if fee is not None:
        expected["fee_sat"] = fee
    if lock_time is not None:
        expected["lock_time"] = lock_time
    return expected


def reject(reason, input=None, output=None):
    expected = {"result": "reject", "reason": reason}
    if input is not None:
        expected["input"] = input
    if output is not None:
        expected["output"] = output
    return expected


TAPROOT_IGNORED = "version 1 signs P2WPKH only, so taproot derivation maps carry no ownership meaning and are ignored"
FP_ZERO = "SeedSigner fills a zero fingerprint with the signer's own; this project treats it as a foreign fingerprint"
NO_ADVISORY = "no warning: docs/04 section 3.1 defines only the foreign-input, fee and change-index warnings; nLockTime is shown when non-zero"
UNVERIFIED = "no warning for witness_utxo-only inputs: docs/04 section 3.1 accepts them so Sparrow QR PSBTs keep working"

# Name -> (project expectation, difference from upstream or None).
SHIELDSIGNER_CASES = {
    "NORMAL-1_p2wpkh": (review([0], fee=10_000, own_receive=1), None),
    "NORMAL-4_multi_input": (review([0, 1, 2], fee=10_000, own_receive=1), UNVERIFIED),
    "NORMAL-2_wrapped": (reject("path_outside_wallet", input=0), "version 1 signs only the BIP84 account of the current wallet; a P2SH-P2WPKH input at m/49h is refused"),
    "NORMAL-3_legacy": (reject("path_outside_wallet", input=0), "version 1 signs only the BIP84 account of the current wallet; a P2PKH input at m/44h is refused"),
    "NORMAL-1_p2wpkh_V2": (reject("unsupported_version"), "version 1 imports PSBT v0 only (docs/04 section 3 item 1)"),
    "TX-01": (reject("path_outside_wallet", output=0), None),
    "TX-06.depth6": (reject("path_outside_wallet", output=0), None),
    "TX-06.branch127": (reject("path_outside_wallet", output=0), None),
    "TX-18": (reject("path_outside_wallet", output=0), None),
    "TX-17": (review([0], fee=1_000, change=1, payments=1, warnings=["change_index_far"]), "docs/04 section 3.1 (A-010): a change index beyond the proven inputs + 100 is a warning, not a rejection"),
    "TX-03.bare": (review([0], fee=1_000, own_receive=1), None),
    "TX-03.fee_inflate": (reject("negative_fee"), None),
    "TX-12": (reject("unsupported_version"), "refused earlier, as a PSBT v2"),
    "TX-14.cross_net": (reject("path_outside_wallet", input=0), "the claimed path names another coin type, which is outside the current wallet account"),
    "TX-16.foreign_fingerprint": (review([0], fee=1_000, own_receive=1), None),
    "TX-16.global_xpub_injected": (review([0], fee=1_000, own_receive=1), None),
    "TX-16.unknown_field": (reject("malformed"), "the global 0xFC key declares a 79-byte proprietary identifier inside 14 bytes of key data, which BIP174 does not allow; Bitcoin Core 31.1 decodepsbt also refuses it (end of data)"),
    "TX-09.attacker_internal_key": (review([0], fee=1_000), None),
    "TX-09.hidden_taptree": (review([0], fee=1_000), None),
    "TX-07": (reject("unsupported_sighash", input=0), None),
    "TX-08.SINGLE": (reject("unsupported_sighash", input=0), None),
    "TX-08.SINGLE_ACP": (reject("unsupported_sighash", input=0), None),
    "TX-08.NONE": (reject("unsupported_sighash", input=0), None),
    "TX-08.NONE_ACP": (reject("unsupported_sighash", input=0), None),
    "TX-08.ANYONECANPAY": (reject("unsupported_sighash", input=0), None),
    "TX-02": (reject("nonzero_op_return", output=2), None),
    "XTRAS.OP_RETURN_BURN": (reject("nonzero_op_return", output=2), None),
    "TX-10": (review([0], fee=1_000, own_receive=1), None),
    "TX-15.mismatch": (review([0], fee=1_000_000, own_receive=1, warnings=["high_fee_rate"]), "upstream flags HIGH_FEE at 10% of the input; docs/04 section 3.1 uses SeedSigner's 25% of non-change outputs, which this fee (11%) does not reach"),
    "TX-11.v0_bech32m": (review([0], fee=1_000, own_receive=1), None),
    "TX-11.v1_bech32": (review([0], fee=1_000), TAPROOT_IGNORED),
    "XTRAS.NEGATIVE_AMOUNT": (reject("unsupported_version"), "this fixture is a PSBT v2; the out-of-range amount rule is covered by a mutation of NORMAL-1_p2wpkh"),
    "XTRAS.NEGATIVE_FEE": (reject("negative_fee"), None),
    "XTRAS.MIXED_INPUT_TYPES": (review([0], fee=201_000, own_receive=1, foreign=1, warnings=["foreign_inputs", "high_fee", "high_fee_rate"]), "docs/04 section 3.1 (A-010): an input that cannot be proven is not signed and is warned about. " + FP_ZERO),
    "XTRAS.WITNESS_UTXO_MISMATCH": (reject("forged_claim", input=0), None),
    "XTRAS.MISMATCHED_WITNESS_SCRIPT": (reject("unexpected_script", input=0), None),
    "XTRAS.HUGE_FEE": (review([0], fee=900_000, own_receive=1, warnings=["high_fee", "high_fee_rate"]), None),
    "XTRAS.DUST_OUTPUT": (review([0], fee=99_900, own_receive=1, warnings=["high_fee", "high_fee_rate"]), "no dust warning; " + NO_ADVISORY),
    "XTRAS.LOCKTIME_FUTURE": (review([0], fee=1_000, own_receive=1, lock_time=2_000_000_000), NO_ADVISORY),
    "XTRAS.RBF_SIGNAL": (review([0], fee=1_000, own_receive=1), NO_ADVISORY),
    "XTRAS.NETWORK_HRP_MISMATCH": (reject("path_outside_wallet", input=1), None),
    "XTRAS.TRUNCATED_PSBT": (reject("malformed"), None),
    "XTRAS.MISSING_UTXO": (reject("missing_utxo", input=0), None),
    "XTRAS.UNSUPPORTED_PSBT_VERSION": (reject("unsupported_version"), None),
    "XTRAS.ANYONE_CAN_SPEND_OUTPUT": (reject("undisplayable_output", output=1), None),
    "XTRAS.BARE_MULTISIG_OUTPUT": (reject("undisplayable_output", output=1), None),
    "XTRAS.WITNESS_NONWITNESS_MISMATCH": (reject("utxo_mismatch", input=0), None),
    "XTRAS.PREV_TX_TXID_MISMATCH": (reject("utxo_mismatch", input=0), None),
    "XTRAS.OP_RETURN_DIRECT_PUSH": (review([0], fee=1_000, own_receive=1, payments=3), None),
    "TX-19.timestamp_future": (review([0], fee=1_000, own_receive=1, lock_time=2_000_000_000), NO_ADVISORY),
    "TX-19.height_near": (review([0], fee=1_000, own_receive=1), None),
    "TX-19.relative_blocks": (review([0], fee=1_000, own_receive=1), NO_ADVISORY),
    "TX-20.cltv_height": (review([0], fee=1_000, own_receive=1), NO_ADVISORY),
    "TX-21.claims_us_pays_other": (reject("forged_claim", output=0), None),
    "TX-21.pays_us_claims_other": (review([0], fee=1_000), "the output claims a foreign fingerprint, so it is shown as a payment with its full address; it is not searched for among the wallet's own addresses (docs/04 section 3 item 6)"),
    "TX-21.taproot_claims_other": (reject("not_owned"), "the only input is taproot, which the current wallet cannot own. " + TAPROOT_IGNORED),
    "TX-22.surplus_paths": (reject("duplicate_claim", output=0), None),
    "TX-22.mixed_path_maps": (review([0], fee=1_000, own_receive=1), TAPROOT_IGNORED),
    "TX-22.mixed_path_maps_input": (review([0], fee=1_000, own_receive=1), TAPROOT_IGNORED),
    "TX-23.forged_output_claim": (reject("forged_claim", output=0), None),
    "TX-23.forged_taproot_claim": (reject("not_owned"), "the only input is taproot, which the current wallet cannot own. " + TAPROOT_IGNORED),
    "TX-23.forged_input_claim": (reject("duplicate_claim", input=0), None),
    "ENC-01.v2_keys_in_v0": (reject("v2_field_in_v0"), None),
    "ENC-02.v2_sequence_in_v0": (reject("v2_field_in_v0"), None),
    "ENC-03.v2_keys_hide_change": (reject("v2_field_in_v0"), None),
    "ENC-04.scope_beyond_tx": (reject("malformed"), None),
    "ENC-05.v0_tx_in_v2": (reject("unsupported_version"), None),
    "ENC-06.v2_outpoint_conflict": (reject("unsupported_version"), "version 1 imports PSBT v0 only"),
    "ENC-07.duplicate_conflicting_utxo": (reject("malformed"), None),
    "ENC-08.nonminimal_keylen": (reject("malformed"), None),
    "ENC-09.v2_prevtxid_in_v0": (reject("v2_field_in_v0"), None),
    "ENC-10.v2_global_locktime_in_v0": (reject("v2_field_in_v0"), None),
}

SHIELDSIGNER_MUTATIONS = [
    {
        "id": "output-amount-out-of-range",
        "base": "NORMAL-1_p2wpkh",
        "upstream": "XTRAS.NEGATIVE_AMOUNT (AMOUNT_OUT_OF_RANGE), applied to a v0 PSBT",
        "mutation": {"kind": "output_value", "output": 0, "value_sat": 2**64 - 1},
        "expected": reject("amount_out_of_range"),
    },
    {
        "id": "output-amount-above-max-money",
        "base": "NORMAL-1_p2wpkh",
        "upstream": "XTRAS.NEGATIVE_AMOUNT (AMOUNT_OUT_OF_RANGE): any amount above MAX_MONEY",
        "mutation": {"kind": "output_value", "output": 0, "value_sat": MAX_MONEY + 1},
        "expected": reject("amount_out_of_range"),
    },
]

NOT_APPLICABLE = {
    "multisig": "TX-04, TX-05, TX-13.*, TX-21.ms_*, TX-21.honest_foreign_annotated_spend, TX-22.ms_*, TX-24.*, XTRAS.LEGACY_P2SH_WITNESS_ONLY: multisig wallets are outside version 1",
    "v2_twins": "the remaining *_V2 fixtures and XTRAS.V2_MISSING_PREVOUT: PSBT v2 is refused as a whole (represented by NORMAL-1_p2wpkh_V2, TX-12 and ENC-05/06)",
    "timelock_advisories": "TX-19.* and TX-20.* beyond the listed representatives: upstream advisories outside docs/04 section 3.1",
    "nested_legacy_mutations": "XTRAS.HUGE_WITNESS_STACK is not vendored upstream",
}


def shieldsigner(root):
    source = read_pinned(root, "tests/psbt_suite_util.py")
    upstream = suite_vectors(source)
    corpus = root / "tests" / "data" / "psbt_test_suite"
    cases = []
    for name, (expected, difference) in SHIELDSIGNER_CASES.items():
        raw = (corpus / f"{name}.psbt").read_bytes()
        if name not in upstream:
            sys.exit(f"{name}: not in upstream VECTORS")
        case = {
            "id": name,
            "file_sha256": hashlib.sha256(raw).hexdigest(),
            "psbt_base64": base64.b64encode(raw).decode(),
            "upstream": upstream[name],
            "expected": expected,
        }
        if difference:
            case["difference"] = difference
        cases.append(case)
    return {
        "status": STATUS,
        "source": "https://github.com/3rdIteration/seedsigner (ShieldSigner) tests/psbt_suite_util.py (VECTORS) and tests/data/psbt_test_suite/ (psbt_faker corpus)",
        "source_commit": SHIELDSIGNER_COMMIT,
        "source_sha256": SOURCES["tests/psbt_suite_util.py"],
        "license": "MIT: ShieldSigner (Copyright (c) 2021 SeedSigner) vendoring psbt_faker (Copyright (c) 2020 Coinkite); see THIRD_PARTY_NOTICES.md",
        "scope": SCOPE,
        "wallet": {
            "mnemonic": "BIP39 test mnemonic (TestSeedSigner::new)",
            "master_fingerprint": "73c5da0a",
            "network": "bitcoin",
            "account": 0,
        },
        "rules": {
            "fee_rate_warning_sat_per_vb": 120,
            "high_fee_percent_of_non_change": 25,
            "change_index_lookahead": 100,
        },
        "cases": cases,
        "mutations": SHIELDSIGNER_MUTATIONS,
        "not_applicable": NOT_APPLICABLE,
    }


def main():
    if len(sys.argv) not in (4, 5):
        sys.exit(__doc__)
    bips, seed_root, shield_root = (Path(a) for a in sys.argv[1:4])
    out = Path(sys.argv[4]) if len(sys.argv) == 5 else Path(__file__).parent
    wordlist = read_pinned(bips, "bip-0039/english.txt").split()
    if len(wordlist) != 2048:
        sys.exit("BIP39 English wordlist must have 2048 words")
    files = {
        "bip174.json": bip174(read_pinned(bips, "bip-0174.mediawiki")),
        "bip143.json": bip143(read_pinned(bips, "bip-0143.mediawiki")),
        "seedsigner.json": seedsigner(seed_root, wordlist),
        "shieldsigner.json": shieldsigner(shield_root),
    }
    for name, content in files.items():
        (out / name).write_text(json.dumps(content, indent=2, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    main()
