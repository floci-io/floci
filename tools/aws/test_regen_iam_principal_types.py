#!/usr/bin/env python3
"""Tests for regen_iam_principal_types.py."""
from __future__ import annotations

import json

import pytest

import regen_iam_principal_types as r


FORMATS = {"role": ["arn:${Partition}:iam::${Account}:role/${RoleNameWithPath}"],
           "user": ["arn:${Partition}:iam::${Account}:user/${UserNameWithPath}"],
           "group": ["arn:${Partition}:iam::${Account}:group/${GroupNameWithPath}"]}
RESOLVED = [{"entity": "role", "principal": "arn:aws:iam::AWS-account-ID:role/role-name", "sentence": "...",
             "shown": "..."},
            {"entity": "user", "principal": "arn:aws:iam::AWS-account-ID:user/user-name", "sentence": "...",
             "shown": "..."}]
NEVER = [{"entity": "group", "sentence": "..."}]
BLOCKS = {"version": {"elements": ["Version"], "values": ["2008-10-17", "2012-10-17"], "rule": "..."},
          "statement": {"elements": ["Statement"], "rule": "..."},
          "resource": {"elements": ["Resource", "NotResource"], "rule": "..."}}
ORIGIN = "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity <origin access identity ID>"
RESOURCE_FORMATS = {
    "cloudfront": {"distribution": "arn:${Partition}:cloudfront::${Account}:distribution/${DistributionId}",
                   "origin-access-identity": "arn:${Partition}:cloudfront::${Account}:origin-access-identity/${Id}"},
    "s3": {"accesspoint": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}"},
}


def source(types: list[str] | None = None, resolved: list[dict] | None = None,
           never: list[dict] | None = None, origin: str = ORIGIN, renamed: str = "user",
           blocks: dict | None = None) -> dict:
    return {
        "_source": {"pages": ["https://docs.aws.amazon.com/page.html"]},
        "principalTypes": {"types": ["AWS", "Federated", "Service", "CanonicalUser"] if types is None else types,
                           "rule": "<principal_map_entry> = (...) :"},
        "blocks": BLOCKS if blocks is None else blocks,
        "resolvedOnSave": RESOLVED if resolved is None else resolved,
        "neverPrincipals": NEVER if never is None else never,
        "originAccessIdentity": {"principal": origin, "sentence": "..."},
        "renamed": {"entity": renamed, "sentence": "..."},
    }


def build(given: dict, resource_formats: dict | None = None) -> dict:
    return r.build(given, "generator", FORMATS, RESOURCE_FORMATS if resource_formats is None else resource_formats)


def test_the_types_are_taken_in_the_grammar_order():
    built = build(source())
    assert built["principalTypes"] == ["AWS", "Federated", "Service", "CanonicalUser"]
    assert built["_source"]["pages"] == ["https://docs.aws.amazon.com/page.html"]


@pytest.mark.parametrize("types, message", [([], "names no principal type"), (["AWS", "AWS"], "twice")])
def test_a_source_naming_no_type_or_one_twice_is_refused(types, message):
    with pytest.raises(ValueError, match=message):
        build(source(types))


def test_each_block_is_taken_with_its_elements_and_values_without_its_rule():
    assert build(source())["policyBlocks"] == {
        "version": {"elements": ["Version"], "values": ["2008-10-17", "2012-10-17"]},
        "statement": {"elements": ["Statement"]},
        "resource": {"elements": ["Resource", "NotResource"]}}


@pytest.mark.parametrize("blocks", [
    {},
    {**BLOCKS, "id": {"elements": [], "rule": "..."}},
    {**BLOCKS, "other": {"elements": ["Statement"], "rule": "..."}},
])
def test_no_block_one_naming_no_element_or_an_element_two_blocks_name_is_refused(blocks):
    with pytest.raises(ValueError, match="gives no block, one naming no element, or an element two blocks name"):
        build(source(blocks=blocks))


def test_each_principal_resolved_on_save_is_the_iam_type_its_form_fits():
    assert build(source())["resolvedOnSave"] == ["role", "user"]


def test_each_entity_never_a_principal_is_the_iam_type_it_is_named():
    assert build(source())["neverPrincipals"] == ["group"]


@pytest.mark.parametrize("never, message", [
    ([{"entity": "gruop", "sentence": "..."}], "IAM gives no ARN format"),
    ([], "names no entity a policy cannot name"),
])
def test_an_entity_never_a_principal_iam_has_no_type_of_or_none_is_refused(never, message):
    with pytest.raises(ValueError, match=message):
        build(source(never=never))


@pytest.mark.parametrize("resolved, message", [
    ([{**RESOLVED[0], "entity": "user"}], r"for an IAM user, which the ARN format of IAM's \['role'\] fits"),
    ([{**RESOLVED[0], "principal": "arn:aws:iam::AWS-account-ID:policy/p"}], "IAM's no type fits"),
    ([], "names no principal IAM resolves"),
    ([{**RESOLVED[0], "shown": ""}], "without saying what a policy shows once it is deleted"),
])
def test_a_form_of_another_type_than_its_entity_or_of_none_is_refused(resolved, message):
    with pytest.raises(ValueError, match=message):
        build(source(resolved=resolved))


def test_the_principal_of_an_origin_access_identity_is_the_iam_format_its_form_fits_with_the_id_it_spells():
    assert build(source())["originAccessIdentity"] == {
        "principal": "arn:${Partition}:iam::cloudfront:user/CloudFront Origin Access Identity ${Id}",
        "id": "Id", "type": "user", "of": "cloudfront:origin-access-identity"}


@pytest.mark.parametrize("origin, resource_formats, message", [
    (ORIGIN.replace(" <origin access identity ID>", ""), None, "with 0 placeholders"),
    (ORIGIN + "<origin access identity ID>", None, "with 2 placeholders"),
    (ORIGIN.replace("origin access identity ID", "origin identity ID"), None, "which 0 resource types"),
    (ORIGIN, {**RESOURCE_FORMATS, "lightsail": {"origin-access-identity": "arn:${Partition}:x::${Account}:o/${Id}"}},
     "which 2 resource types"),
    (ORIGIN.replace(":user/", ":policy/"), None, "which the ARN formats of 0 IAM types fit"),
])
def test_an_origin_access_identity_form_fitting_or_spelling_other_than_one_is_refused(origin, resource_formats,
                                                                                       message):
    with pytest.raises(ValueError, match=message):
        build(source(origin=origin), resource_formats)


def test_check_compares_the_file_with_what_its_source_gives(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(source()))
    formats = tmp_path / "iam-action-resources.json"
    formats.write_text(json.dumps({"resourceArnFormats": FORMATS}))
    monkeypatch.setattr(r, "SOURCE", src)
    monkeypatch.setattr(r, "ACTION_RESOURCES", formats)
    resource_formats = tmp_path / "iam-request-resources.json"
    resource_formats.write_text(json.dumps({"arnFormats": RESOURCE_FORMATS}))
    monkeypatch.setattr(r, "REQUEST_RESOURCES", resource_formats)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    output = tmp_path / "iam-principal-types.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    output.write_text(output.read_text().replace('"Federated"', '"Other"'))
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_generated_file_is_what_the_vendored_page_gives():
    assert r.main(["--check"]) == 0


@pytest.mark.parametrize("renamed", ["group", ""])
def test_a_renamed_entity_iam_does_not_resolve_when_a_policy_is_saved_is_refused(renamed):
    with pytest.raises(ValueError, match="says a policy follows a renamed"):
        build(source(renamed=renamed))
