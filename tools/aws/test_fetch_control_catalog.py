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


def build(domains: str = DOMAINS, objectives: str = OBJECTIVES, controls: str = CONTROLS) -> dict:
    return f.build(dict(zip(f.SOURCES, (domains, objectives, controls))).__getitem__)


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
