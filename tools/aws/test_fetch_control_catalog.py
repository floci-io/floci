#!/usr/bin/env python3
"""Tests for fetch_control_catalog.py."""
from __future__ import annotations

import json

import pytest

import fetch_control_catalog as f

ARN = "arn:aws:controlcatalog:::"


def item(kind: str, name: str, **members) -> dict:
    return {"Arn": f"{ARN}{kind}/{name}", "Name": name, "Description": f"About {name}.", "CreateTime": 1710288000.0,
            "LastUpdateTime": 1710288000.0, **members}


def reference(kind: str, name: str) -> dict:
    return {"Arn": f"{ARN}{kind}/{name}", "Name": name}


def recording(member: str, *answers: list[dict], objectives: tuple[str, ...] = (), status: int = 200, **body) -> str:
    asked = [{"CommonControlFilter": {"Objectives": [{"Arn": f"{ARN}objective/{name}"}]}} for name in objectives]
    return json.dumps({"steps": [
        {"input": {"body": asked[index] if asked else {}}, "output": {"status": status, "body": {member: answer, **body}}}
        for index, answer in enumerate(answers)]})


DOMAINS = recording("Domains", [item("domain", "d2"), item("domain", "d1")])
OBJECTIVES = recording("Objectives", [item("objective", "o1", Domain=reference("domain", "d1")),
                                      item("objective", "o2", Domain=reference("domain", "d2"))])
CONTROL_1 = item("common-control", "c1", Domain=reference("domain", "d1"), Objective=reference("objective", "o1"))
CONTROL_2 = item("common-control", "c2", Domain=reference("domain", "d2"), Objective=reference("objective", "o2"))
CONTROLS = recording("CommonControls", [CONTROL_1], [CONTROL_2], objectives=("o1", "o2"))



def control(name: str, identifier: str, kind: str = f.SECURITY_CONTROL, **members) -> dict:
    return {"Arn": f"{ARN}control/{name}", "Name": name, "CreateTime": 1710288000.0,
            "Implementation": {"Type": kind, "Identifier": identifier}, **members}


def asked(member: str, name: str, *found: dict) -> dict:
    return {"input": {"body": {"Filter": {"ControlArns": [f"{ARN}control/{name}"]}}},
            "output": {"status": 200, "body": {member: list(found)}}}


RULE = control("r1", "SOME_RULE", "AWS::Config::ConfigRule")
FIRST = control("s1", "Cognito.1")
SECOND = control("s2", "Cognito.2")
MAPPED = [f.framework(f"{ARN}control/s1", "PR.AA-01.01"),
          {"ControlArn": f"{ARN}control/s1", "MappingType": "COMMON_CONTROL",
           "Mapping": {"CommonControl": {"CommonControlArn": f"{ARN}common-control/c1"}}}]
PAGE = """## [Cognito.1] First
**Related requirements:** CRI Profile v2.2/PR.AA-01.01

## [Cognito.2] Second
**Related requirements:** NIST.800-53.r5 AC-6, CRI Profile v2.2/PR.AA-05.01, CRI Profile v2.2/PR.DS-01.02

## [Cognito.3] Third
**Category:** Protect
"""
PAGES = {
    f.CONTROLS[0]: recording("Controls", [RULE]),
    f.CONTROLS[1]: recording("Controls", [FIRST], [SECOND]),
    f.DETAILS: json.dumps({"steps": [{"input": {"body": {}}, "output": {"status": 200, "body": {
        **FIRST, "Parameters": [], "RegionConfiguration": {"DeployableRegions": ["us-east-1", "{{region}}"]}}},
        "region": "us-west-2"}]}),
    f.MAPPINGS: json.dumps({"steps": [asked("ControlMappings", "s1", *MAPPED)]}),
    f.CONTROLS_REFERENCE: "| [Cognito.1](cognito-controls.md#cognito-1) |",
    f.GUIDE + "cognito-controls.md": PAGE,
}


def build(domains: str = DOMAINS, objectives: str = OBJECTIVES, controls: str = CONTROLS, **pages) -> dict:
    ontology = dict(zip((url for url, _, _ in f.RECORDINGS.values()), (domains, objectives, controls)))
    return f.build({**ontology, **PAGES, **pages.get("pages", {})}.__getitem__)


def test_controls_hold_what_each_recording_says_of_them():
    controls = build()["controls"]
    assert [each["Name"] for each in controls] == ["r1", "s1", "s2"]
    assert controls[1] == {**FIRST, "Parameters": [],
                           "RegionConfiguration": {"DeployableRegions": ["us-east-1", "us-west-2"]}}
    assert '"CreateTime": 1710288000,' in json.dumps(controls[0])


def test_mappings_are_the_recorded_ones_or_those_of_the_guide():
    assert build()["controlMappings"] == [
        *MAPPED, f.framework(f"{ARN}control/s2", "PR.AA-05.01"), f.framework(f"{ARN}control/s2", "PR.DS-01.02")]


@pytest.mark.parametrize("url, text, message", [
    (f.GUIDE + "cognito-controls.md", PAGE.replace("v2.2/PR.AA-01.01", "v2.2/PR.AA-01.02"), "Control Catalog answers"),
    (f.GUIDE + "cognito-controls.md", PAGE.replace("**Related requirements:**", "Requirements:"), "can't be read"),
    (f.GUIDE + "cognito-controls.md", "Moved.", "wording changed"),
    (f.GUIDE + "cognito-controls.md", PAGE.replace("## [Cognito.2] Second", "Second"), "can't be read|no section"),
    (f.GUIDE + "cognito-controls.md", PAGE[:PAGE.index("## [Cognito.2]")], "no section of .'Cognito.2'"),
    (f.CONTROLS_REFERENCE, "Moved.", "layout changed"),
    (f.CONTROLS[0], recording("Controls", [{**RULE, "CreateTime": 1.5}]), "whole seconds"),
    (f.CONTROLS[0], recording("Controls", [{**RULE, "LastUpdateTime": 1.5}]), "whole seconds"),
    (f.CONTROLS[0], recording("Controls", [{**RULE, "Name": "{{region}}"}]), "placeholder"),
    (f.MAPPINGS, json.dumps({"steps": [asked("ControlMappings", "s1", *MAPPED)] * 2}), "may give a part"),
    (f.MAPPINGS, json.dumps({"steps": [asked("ControlMappings", "s1", *MAPPED) | {"input": {"body": {"Filter": {
        "ControlArns": [f"{ARN}control/s1"], "MappingTypes": ["FRAMEWORK"]}}}}]}), "may give a part"),
    (f.CONTROLS[0], recording("Controls", [RULE], NextToken="more"), "more pages"),
    (f.CONTROLS[0], recording("Controls", [{**FIRST, "Name": "other"}]), "two ways"),
    (f.CONTROLS[0], recording("Controls", [item("domain", "d1")]), "not the ARN of a control"),
    (f.MAPPINGS, json.dumps({"steps": [asked("ControlMappings", "s2", *MAPPED)]}), "another control"),
    (f.MAPPINGS, json.dumps({"steps": [asked("ControlMappings", "s9")]}), "does not hold")])
def test_a_control_source_that_changed_is_refused(url, text, message):
    with pytest.raises(ValueError, match=message):
        build(pages={url: text})


def test_a_control_the_guide_never_had_has_no_mappings():
    unlisted = control("s3", *f.NOT_IN_GUIDE)
    built = build(pages={f.CONTROLS[0]: recording("Controls", [RULE, unlisted])})
    assert [each for each in built["controlMappings"] if each["ControlArn"] == unlisted["Arn"]] == []


def test_the_guide_pages_are_read_with_the_recordings():
    assert f.sources(lambda url: PAGES.get(url, url))[f.GUIDE + "cognito-controls.md"] == PAGE


def test_every_item_is_copied_by_arn_with_times_in_whole_seconds():
    built = build()
    assert [each["Name"] for each in built["domains"]] == ["d1", "d2"]
    assert built["objectives"][0] == {**item("objective", "o1", Domain=reference("domain", "d1")),
                                      "CreateTime": 1710288000, "LastUpdateTime": 1710288000}
    assert '"CreateTime": 1710288000,' in json.dumps(built["commonControls"][0])
    assert [each["Name"] for each in built["commonControls"]] == ["c1", "c2"]


@pytest.mark.parametrize("recordings, message", [
    ({"domains": recording("Domains", [item("domain", "d1")], NextToken="more")}, "more pages"),
    ({"domains": recording("Domains", [], status=403)}, "without Domains"),
    ({"domains": recording("Domains", [])}, "no Domains"),
    ({"domains": recording("Domains", [item("objective", "d1")])}, "not the ARN of a domain"),
    ({"domains": recording("Domains", [item("domain", "d1") | {"CreateTime": 1.5}])}, "whole seconds"),
    ({"domains": recording("Domains", [item("domain", "d1"), item("domain", "d1") | {"Name": "other"}])}, "two ways"),
    ({"domains": recording("Domains", [item("domain", "d1")])}, "does not hold"),
    ({"controls": recording("CommonControls", [CONTROL_1], objectives=("o1",))}, "exactly the catalog's objectives"),
    ({"controls": recording("CommonControls", [CONTROL_1], [CONTROL_1], objectives=("o1", "o2"))}, "answers .*o2"),
    ({"controls": recording("CommonControls", [CONTROL_1 | {"Objective": reference("objective", "o9")}], [CONTROL_2],
                            objectives=("o1", "o2"))}, "does not hold"),
])
def test_a_recording_that_is_not_the_whole_catalog_is_refused(recordings, message):
    with pytest.raises(ValueError, match=message):
        build(**recordings)


def test_the_vendored_file_holds_every_field():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_control_catalog.py"
    assert all(vendored[field] for field in f.FIELDS)
