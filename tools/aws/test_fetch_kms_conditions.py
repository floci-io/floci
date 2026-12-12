#!/usr/bin/env python3
"""Tests for fetch_kms_conditions.py, on a page in the Service Authorization Reference's markup."""
from __future__ import annotations

import pytest

import fetch_kms_conditions as f

CONTEXT = "kms:EncryptionContext:${EncryptionContextKey}"


def row(key: str, description: str, kind: str = "String") -> str:
    return f'<tr><td><a id="kms_{key}">{key}</a></td><td>{description}</td><td>{kind}</td></tr>'


ROWS = (row("kms:CallerAccount", "Filters access to specified AWS KMS operations based on the AWS account ID of the "
                                 "caller. You can use this condition key to allow or deny access")
        + row(CONTEXT, "Filters access to a symmetric AWS KMS key based on the encryption context in a cryptographic "
                       "operation. This condition evaluates the key and value in each key-value encryption context "
                       "pair")
        + row("kms:EncryptionContextKeys", "Filters access to a symmetric AWS KMS key based on the encryption context "
                                           "in a cryptographic operation. This condition key evaluates only the key in "
                                           "each key-value encryption context pair", "ArrayOfString")
        + row("kms:KeySpec", "Filters access to an API operation based on the KeySpec property of the AWS KMS key"))


def page(rows: str = ROWS) -> str:
    # The actions table comes first, its rows naming actions and keys too.
    actions = '<table><tr><td><a id="kms-Decrypt">Decrypt</a></td><td>kms:CallerAccount</td></tr></table>'
    return (f'<h2 id="list_kms-actions-as-permissions">Actions</h2>{actions}'
            f'<h2 id="list_kms-policy-keys">Condition keys</h2>'
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>")


def test_each_key_the_rows_give_the_caller_s_account_or_the_key_of_each_pair_is_read():
    built = f.build(lambda url: page())
    keys = {entry["key"]: entry for entry in built["keys"]}
    assert set(keys) == {"kms:CallerAccount", "kms:EncryptionContextKeys"}
    assert keys["kms:CallerAccount"]["callerAccount"] is True
    assert keys["kms:EncryptionContextKeys"]["keysOf"] == CONTEXT
    assert keys["kms:EncryptionContextKeys"]["pairedRow"].endswith("the key and value in each key-value encryption "
                                                                   "context pair")
    # Every row of the table of condition keys is copied, and none of the actions table.
    assert [entry["key"] for entry in built["rows"]] == sorted(
        ["kms:CallerAccount", CONTEXT, "kms:EncryptionContextKeys", "kms:KeySpec"])


def test_a_page_whose_layout_or_wording_changed_is_refused():
    with pytest.raises(ValueError, match="no section of condition keys"):
        f.build(lambda url: ROWS)
    with pytest.raises(ValueError, match="no key the caller's account"):
        f.build(lambda url: page(ROWS.replace("account ID of the caller", "account of the caller")))
    with pytest.raises(ValueError, match="0 keys the key and value"):
        f.build(lambda url: page(ROWS.replace("evaluates the key and value", "evaluates the pair")))
    with pytest.raises(ValueError, match="no key the key of each pair"):
        f.build(lambda url: page(ROWS.replace("evaluates only the key in", "evaluates only")))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(lambda url: page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(ROWS.replace("KeySpec property", "KeySpec value")))
