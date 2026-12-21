#!/usr/bin/env python3
"""Tests for regen_iam_principal_types.py."""
from __future__ import annotations

import json

import pytest

import regen_iam_principal_types as r


def source(types: list[str] | None = None) -> dict:
    return {
        "_source": {"pages": ["https://docs.aws.amazon.com/page.html"]},
        "principalTypes": {"types": ["AWS", "Federated", "Service", "CanonicalUser"] if types is None else types,
                           "rule": "<principal_map_entry> = (...) :"},
    }


def test_the_types_are_taken_in_the_grammar_order():
    built = r.build(source(), "generator")
    assert built["principalTypes"] == ["AWS", "Federated", "Service", "CanonicalUser"]
    assert built["_source"]["pages"] == ["https://docs.aws.amazon.com/page.html"]


@pytest.mark.parametrize("types, message", [([], "names no principal type"), (["AWS", "AWS"], "twice")])
def test_a_source_naming_no_type_or_one_twice_is_refused(types, message):
    with pytest.raises(ValueError, match=message):
        r.build(source(types), "generator")


def test_check_compares_the_file_with_what_its_source_gives(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(source()))
    monkeypatch.setattr(r, "SOURCE", src)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    output = tmp_path / "iam-principal-types.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    output.write_text(output.read_text().replace('"Federated"', '"Other"'))
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_generated_file_is_what_the_vendored_page_gives():
    assert r.main(["--check"]) == 0
