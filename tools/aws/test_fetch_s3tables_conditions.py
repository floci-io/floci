#!/usr/bin/env python3
"""Tests for fetch_s3tables_conditions.py, on a page in the Service Authorization Reference's markup."""
from __future__ import annotations

import pytest

import fetch_s3tables_conditions as f


def row(key: str, description: str) -> str:
    return f'<tr><td><a id="key-{key}">{key}</a></td><td>{description}</td><td>String</td></tr>'


ROWS = (row("s3tables:tableName", "Filters access by the name of the tables in the table bucket")
        + row("s3tables:namespace", "Filters access by the namespaces created in the table bucket")
        + row("s3tables:KMSKeyArn", "Filters access by the AWS KMS key ARN for the key used to encrypt a table"))


def page(rows: str = ROWS) -> str:
    return f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>"


def test_a_key_filtering_on_a_member_of_the_tables_is_read_from_that_member():
    keys = {entry["key"]: entry for entry in f.build(lambda url: page())["keys"]}
    assert keys["s3tables:tableName"]["member"] == "name"
    assert keys["s3tables:tableName"]["row"] == "Filters access by the name of the tables in the table bucket"
    # A key its row names by no member of the tables is not read here.
    assert set(keys) == {"s3tables:tableName"}


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table"):
        f.build(lambda url: "<table></table>")
    with pytest.raises(ValueError, match="no key by a member of the tables"):
        f.build(lambda url: page(row("s3tables:tableName", "Filters access by the table name")))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(lambda url: page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(ROWS.replace("the name of the tables", "the title of the tables")))
