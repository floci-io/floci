#!/usr/bin/env python3
"""Tests for fetch_ram_conditions.py, on a page in the Service Authorization Reference's markup."""
from __future__ import annotations

import json

import pytest

import fetch_ram_conditions as f


def row(key: str, description: str, kind: str = "String") -> str:
    return f'<tr><td><a id="{key}"></a>{key}</td><td>{description}</td><td>{kind}</td></tr>'


SPECIFIED = row("ram:ResourceShareName", "Filters access by a resource share with the specified name")
AN = row("ram:ExampleOwner", "Filters access by an example thing with the specified owner")
OTHER = row("ram:RequestedResourceType", "Filters access by the resource type that is being requested")


def page(rows: str = SPECIFIED + AN + OTHER) -> str:
    return f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>"


def test_a_key_holding_what_of_a_thing_is_specified_is_read_with_the_thing_and_what():
    assert f.build(lambda url: page())["keys"] == [
        {"key": "ram:ExampleOwner", "thing": "example thing", "specified": "owner",
         "row": "Filters access by an example thing with the specified owner"},
        {"key": "ram:ResourceShareName", "thing": "resource share", "specified": "name",
         "row": "Filters access by a resource share with the specified name"}]


def test_a_row_in_no_such_form_is_not_read():
    assert "ram:RequestedResourceType" not in {entry["key"] for entry in f.build(lambda url: page())["keys"]}


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table"):
        f.build(lambda url: "<table><tr><th>Key</th></tr></table>")
    with pytest.raises(ValueError, match="gives no key"):
        f.build(lambda url: page(OTHER))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(lambda url: page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(SPECIFIED.replace("specified name", "specified ARN") + AN + OTHER))
    assert f.stale(vendored, page(SPECIFIED + OTHER))


def test_main_writes_the_page_and_verifies_it(tmp_path, monkeypatch, capsys):
    output = tmp_path / "ram-condition-keys.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=lambda url: page()) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["keys"][1]["specified"] == "name"
    assert f.main(["--verify"], fetch=lambda url: page()) == 0
    assert f.main(["--verify"], fetch=lambda url: page(SPECIFIED)) == 1
    assert "no longer says what" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("offline")

    assert f.main([], fetch=unreachable) == 2
