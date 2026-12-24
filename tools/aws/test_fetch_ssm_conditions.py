#!/usr/bin/env python3
"""Tests for fetch_ssm_conditions.py, on pages in the Service Authorization Reference's and the user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_ssm_conditions as f

DOCUMENT = "Filters access by verifying that a user has permission to access a document belonging to a specific "
ROWS = {
    "aws:TagKeys": "Filters access by 'Create' requests",
    "ssm:DocumentCategories": DOCUMENT + "category enum",
    "ssm:DocumentType": DOCUMENT + "document type. Only available in &quot;aws&quot; and &quot;aws-cn&quot; partitions",
    "ssm:DocumentVersion": "Filters access by verifying that a user has permission to access a specific version of a "
                           "document",
    "ssm:resourceTag/aws:ssmmessages:session-id": "Filters access by based on a tag key-value pair",
    "ssm:resourceTag/aws:ssmmessages:target-id": "Filters access by based on a tag key-value pair",
    "ssm:resourceTag/tag-key": "Filters access by based on a tag key-value pair"}
SESSIONS = """<p>When a user in your AWS account starts a session, Session Manager applies
    two resource tags to the session. The first resource tag is <code>aws:ssmmessages:target-id</code>, with which you
    specify the ID of the managed node that the user is allowed to end. The other resource tag is
    <code>aws:ssmmessages:session-id</code>, whose value is the user ID of the caller that started the session. This value
    matches the <code>aws:userid</code> policy variable.</p>
    <p>Session Manager doesn't support custom tags for this IAM access control policy. You must use these.</p>
    <p>For the system tags to be applied, the ID you supply can contain the following characters only: Unicode letters,
    0-9, space, <code>_</code>, <code>.</code>, <code>@</code>, and <code>\\</code>.</p>"""


DOCUMENT_TYPE = """<table><tr><td><a>document</a></td>
    <td><p>arn:${Partition}:ssm:${Region}:${Account}:document/${DocumentName}</p></td>
    <td><p><a>aws:ResourceTag/${TagKey}</a></p><p><a>ssm:DocumentCategories</a></p><p><a>ssm:DocumentType</a></p>
    <p><a>ssm:resourceTag/${TagKey}</a></p></td></tr></table>"""


def keys_page(rows: dict[str, str]) -> str:
    return DOCUMENT_TYPE + "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>String</td></tr>"
                               for key, row in rows.items()) + "</table>"


def pages(rows: dict[str, str] = ROWS, sessions: str = SESSIONS) -> dict[str, str]:
    return {f.KEYS_PAGE: keys_page(rows), f.SESSIONS_PAGE: sessions}


def test_each_document_key_has_the_property_its_row_names_and_the_partitions_it_is_limited_to():
    keys = f.build(pages())["documentKeys"]
    # Not a key on a document's version, which the row names no property of the document by.
    assert [(key["key"], key["member"], key.get("partitions")) for key in keys] == [
        ("ssm:DocumentCategories", "CategoryEnum", None), ("ssm:DocumentType", "DocumentType", ["aws", "aws-cn"])]
    assert keys[0]["row"] == ROWS["ssm:DocumentCategories"]


def test_each_session_tag_has_the_value_its_sentence_gives():
    tags = f.build(pages())["sessionTags"]
    assert [(tag["tag"], tag.get("idOf"), tag.get("policyVariable")) for tag in tags["tags"]] == [
        ("aws:ssmmessages:session-id", None, "aws:userid"), ("aws:ssmmessages:target-id", "managed node", None)]
    assert tags["characters"] == ["Unicode letters", "0-9", "space", "_", ".", "@", "\\"]


@pytest.mark.parametrize("old, new, message", [
    ("doesn't support custom tags", "supports custom tags", "no longer says"),
    ("applies\n    two resource tags", "applies\n    three resource tags", "no longer says"),
    ("matches the <code>aws:userid</code>", "resembles the <code>aws:userid</code>", "session-id no one value"),
    ("can contain the following characters only", "is free text", "no longer gives the characters"),
])
def test_a_user_guide_reworded_is_refused(old, new, message):
    assert old in SESSIONS
    with pytest.raises(ValueError, match=message):
        f.build(pages(sessions=SESSIONS.replace(old, new)))


def test_a_key_table_without_the_keys_is_refused():
    without = {key: row for key, row in ROWS.items() if "Document" not in key}
    with pytest.raises(ValueError, match=r"rows name the property of \[\]"):
        f.build(pages(without))
    without = {key: row for key, row in ROWS.items() if not key.endswith("target-id")}
    with pytest.raises(ValueError, match="lists 1 keys on a session's tags"):
        f.build(pages(without))
    unquoted = {**ROWS, "ssm:DocumentType": DOCUMENT + "document type. Only available in some partitions"}
    with pytest.raises(ValueError, match="partitions it does not quote"):
        f.build(pages(unquoted))


@pytest.mark.parametrize("key", ["ssm:DocumentCategories", "ssm:DocumentType"])
def test_one_document_row_reworded_is_refused_rather_than_dropped(key):
    reworded = {**ROWS, key: "Filters access by the document's kind"}
    with pytest.raises(ValueError, match="lists .*'ssm:DocumentCategories', 'ssm:DocumentType'.* its wording changed"):
        f.build(pages(reworded))


def test_a_page_without_the_document_resource_type_is_refused():
    with pytest.raises(ValueError, match="lists no resource type document"):
        f.document_keys(keys_page(ROWS).replace(DOCUMENT_TYPE, ""))


def test_main_writes_the_file_and_verify_refuses_a_page_that_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "keys.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=pages().get) == 0
    assert json.loads(f.OUTPUT.read_text(encoding="utf-8"))["documentKeys"][1]["member"] == "DocumentType"
    assert f.main(["--verify"], fetch=pages().get) == 0
    moved = {**ROWS, "ssm:DocumentType": DOCUMENT + "document type"}
    assert f.main(["--verify"], fetch=pages(moved).get) == 1

    def unreachable(url):
        raise OSError("down")

    assert f.main([], fetch=unreachable) == 2
