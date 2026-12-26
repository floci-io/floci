#!/usr/bin/env python3
"""Tests for regen_iam_principal_types.py."""
from __future__ import annotations

import json

import pytest

import regen_iam_principal_types as r


FORMATS = {"role": ["arn:${Partition}:iam::${Account}:role/${RoleNameWithPath}"],
           "user": ["arn:${Partition}:iam::${Account}:user/${UserNameWithPath}"],
           "group": ["arn:${Partition}:iam::${Account}:group/${GroupNameWithPath}"]}
RESOLVED = [{"entity": "role", "principal": "arn:aws:iam::AWS-account-ID:role/role-name", "sentence": "..."},
            {"entity": "user", "principal": "arn:aws:iam::AWS-account-ID:user/user-name", "sentence": "..."}]
NEVER = [{"entity": "group", "sentence": "..."}]


def source(types: list[str] | None = None, resolved: list[dict] | None = None,
           never: list[dict] | None = None) -> dict:
    return {
        "_source": {"pages": ["https://docs.aws.amazon.com/page.html"]},
        "principalTypes": {"types": ["AWS", "Federated", "Service", "CanonicalUser"] if types is None else types,
                           "rule": "<principal_map_entry> = (...) :"},
        "resolvedOnSave": RESOLVED if resolved is None else resolved,
        "neverPrincipals": NEVER if never is None else never,
    }


def test_the_types_are_taken_in_the_grammar_order():
    built = r.build(source(), "generator", FORMATS)
    assert built["principalTypes"] == ["AWS", "Federated", "Service", "CanonicalUser"]
    assert built["_source"]["pages"] == ["https://docs.aws.amazon.com/page.html"]


@pytest.mark.parametrize("types, message", [([], "names no principal type"), (["AWS", "AWS"], "twice")])
def test_a_source_naming_no_type_or_one_twice_is_refused(types, message):
    with pytest.raises(ValueError, match=message):
        r.build(source(types), "generator", FORMATS)


def test_each_principal_resolved_on_save_is_the_iam_type_its_form_fits():
    assert r.build(source(), "generator", FORMATS)["resolvedOnSave"] == ["role", "user"]


def test_each_entity_never_a_principal_is_the_iam_type_it_is_named():
    assert r.build(source(), "generator", FORMATS)["neverPrincipals"] == ["group"]


@pytest.mark.parametrize("never, message", [
    ([{"entity": "gruop", "sentence": "..."}], "IAM gives no ARN format"),
    ([], "names no entity a policy cannot name"),
])
def test_an_entity_never_a_principal_iam_has_no_type_of_or_none_is_refused(never, message):
    with pytest.raises(ValueError, match=message):
        r.build(source(never=never), "generator", FORMATS)


@pytest.mark.parametrize("resolved, message", [
    ([{**RESOLVED[0], "entity": "user"}], r"for an IAM user, which the ARN format of IAM's \['role'\] fits"),
    ([{**RESOLVED[0], "principal": "arn:aws:iam::AWS-account-ID:policy/p"}], "IAM's no type fits"),
    ([], "names no principal IAM resolves"),
])
def test_a_form_of_another_type_than_its_entity_or_of_none_is_refused(resolved, message):
    with pytest.raises(ValueError, match=message):
        r.build(source(resolved=resolved), "generator", FORMATS)


def test_check_compares_the_file_with_what_its_source_gives(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(source()))
    formats = tmp_path / "iam-action-resources.json"
    formats.write_text(json.dumps({"resourceArnFormats": FORMATS}))
    monkeypatch.setattr(r, "SOURCE", src)
    monkeypatch.setattr(r, "ACTION_RESOURCES", formats)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    output = tmp_path / "iam-principal-types.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    output.write_text(output.read_text().replace('"Federated"', '"Other"'))
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_generated_file_is_what_the_vendored_page_gives():
    assert r.main(["--check"]) == 0
