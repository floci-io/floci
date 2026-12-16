#!/usr/bin/env python3
"""Tests for fetch_ec2_conditions.py, on a page in the Service Authorization Reference's markup."""
from __future__ import annotations

import pytest

import fetch_ec2_conditions as f


def row(key: str, description: str, kind: str = "String") -> str:
    return f'<tr><td><a id="{key}"></a>{key}</td><td>{description}</td><td>{kind}</td></tr>'


ARN_OF = row("ec2:LaunchTemplate", "Filters access by the ARN of a launch template", "ARN")
SPECIFIED_IN = row("ec2:IsLaunchTemplateResource",
                   "Filters access by whether users are able to override resources that are specified in the launch "
                   "template", "Bool")
# "the ARN of the <thing>" names the thing a resource is of, not one a request uses.
OF_THE = row("ec2:Subnet", "Filters access by the ARN of the subnet", "ARN")
OTHER = row("ec2:InstanceType", "Filters access by the type of the instance")


def page(rows: str = ARN_OF + SPECIFIED_IN + OF_THE + OTHER) -> str:
    return f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>"


def test_a_key_on_the_arn_of_a_thing_a_request_uses_is_read_with_the_thing():
    keys = {entry["key"]: entry for entry in f.build(lambda url: page())["keys"]}
    assert keys["ec2:LaunchTemplate"] == {"key": "ec2:LaunchTemplate", "arnOf": "launch template",
                                          "row": "Filters access by the ARN of a launch template"}


def test_a_key_on_whether_a_resource_is_one_a_thing_specifies_is_read_with_the_thing():
    keys = {entry["key"]: entry for entry in f.build(lambda url: page())["keys"]}
    assert keys["ec2:IsLaunchTemplateResource"]["specifiedIn"] == "launch template"
    assert "arnOf" not in keys["ec2:IsLaunchTemplateResource"]


def test_a_row_in_neither_form_is_not_read():
    keys = {entry["key"] for entry in f.build(lambda url: page())["keys"]}
    assert "ec2:Subnet" not in keys and "ec2:InstanceType" not in keys


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table"):
        f.build(lambda url: "<table><tr><th>Key</th></tr></table>")
    with pytest.raises(ValueError, match="gives no key"):
        f.build(lambda url: page(SPECIFIED_IN + OTHER))
    with pytest.raises(ValueError, match="gives no key"):
        f.build(lambda url: page(ARN_OF + OTHER))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(lambda url: page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(ARN_OF.replace("a launch template", "a launch configuration") + SPECIFIED_IN))
