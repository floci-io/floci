#!/usr/bin/env python3
"""Tests for fetch_required_resource_types.py, on a page in the Service Authorization Reference's markup."""
from __future__ import annotations

import pytest

import fetch_required_resource_types as f


def action(name: str, resources: list[str]) -> str:
    """An action's rows, one for each resource type cell, as the reference lays them out."""
    cells = [f'<td tabindex="-1"><p><a href="#list_identitystore-resource-{kind.rstrip("*")}">{kind}</a></p></td>'
             for kind in resources] or ['<td tabindex="-1"><p></p></td>']
    keys = '<td tabindex="-1"><p><a href="#list_identitystore-identitystore_PrimaryRegion">PrimaryRegion</a></p></td>'
    rows = [f'<tr><td rowspan="{len(cells)}" tabindex="-1"><p><span id="list_identitystore-action-{name}"></span>'
            f'<a href="https://docs.aws.amazon.com/x.html">{name}</a></p></td><td rowspan="{len(cells)}">'
            f'<p>Grants permission</p></td>{cells[0]}{keys}<td rowspan="{len(cells)}"><p>Write</p></td></tr>']
    rows += [f"<tr>{cell}{keys}</tr>" for cell in cells[1:]]
    return "".join(rows)


def scenario(name: str, resources: list[str]) -> str:
    """A scenario row of the action above it, as the reference lays it out: its name, then the types it requires."""
    cells = "".join(f'<p><a href="#list_identitystore-resource-{kind.rstrip("*")}">{kind}</a></p>'
                    for kind in resources)
    return (f'<tr><td tabindex="-1"><p><b>SCENARIO: </b>{name}</p></td><td tabindex="-1">{cells}</td>'
            '<td tabindex="-1"></td><td tabindex="-1"></td></tr>')


OPERATIONS = ('<table id="d0e1"><thead><tr><th>Operation</th><th>IAM action</th></tr></thead><tr><td>'
              '<span id="list_identitystore-operation-CreateGroup"></span>CreateGroup</td></tr></table>')
PAGE = ('<html><body>' + OPERATIONS + '<table id="w1"><thead><tr><th>Actions</th><th>Description</th>'
        '<th>Resource types (*required)</th><th>Condition keys</th><th>Access level</th></tr></thead>'
        + action("CreateGroup", ["Identitystore*"])
        + action("DeleteGroupMembership", ["Group*", "GroupMembership*", "Identitystore*", "User*"])
        + action("ListIdentityStores", [])
        + action("CreateCacheCluster", ["cluster", "parametergroup*"])
        + action("RunInstances", ["image*", "subnet*", "volume"])
        + scenario("EC2-VPC-EBS", ["image*", "volume*"])
        + scenario("EC2-VPC-EBS-Subnet", ["image*", "subnet*", "volume*"])
        + action("StartInstances", ["instance*"])
        + '</table><table><thead><tr><th>Resource types</th><th>ARN</th></tr></thead></table></body></html>')


def test_each_action_keeps_its_resource_type_cells_as_they_stand():
    assert f.read_actions("page", PAGE) == {
        "CreateGroup": ["Identitystore*"],
        "DeleteGroupMembership": ["Group*", "GroupMembership*", "Identitystore*", "User*"],
        "ListIdentityStores": [],
        "CreateCacheCluster": ["cluster", "parametergroup*"],
        "RunInstances": ["image*", "subnet*", "volume"],
        "StartInstances": ["instance*"]}


def test_an_actions_scenarios_are_kept_apart_from_its_own_cells():
    assert f.read_scenarios("page", PAGE) == {"RunInstances": {
        "EC2-VPC-EBS": ["image*", "volume*"],
        "EC2-VPC-EBS-Subnet": ["image*", "subnet*", "volume*"]}}
    built = f.build({"identitystore": PAGE})["namespaces"]["identitystore"]
    assert built["actions"]["RunInstances"] == ["image*", "subnet*", "volume"]
    assert built["scenarios"]["RunInstances"]["EC2-VPC-EBS"] == ["image*", "volume*"]


def test_a_page_whose_service_prefix_has_a_hyphen_is_read_the_same_way():
    assert f.read_actions("page", PAGE.replace("list_identitystore-", "list_kafka-cluster-")) == f.read_actions(
        "page", PAGE)


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table headed"):
        f.read_actions("page", "<html><body>" + OPERATIONS + "</body></html>")
    with pytest.raises(ValueError, match="names no action"):
        f.read_actions("page", PAGE.replace('<span id="list_identitystore-action-', '<span id="other-'))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build({"identitystore": PAGE})
    assert vendored["namespaces"]["identitystore"]["page"] == f.PAGES["identitystore"]
    assert not f.stale(vendored, {"identitystore": PAGE})
    assert f.stale(vendored, {"identitystore": PAGE.replace(">User*<", ">User<")})
    assert f.stale(vendored, {"identitystore": PAGE.replace("EC2-VPC-EBS-Subnet", "EC2-VPC-Subnet")})
