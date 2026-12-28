#!/usr/bin/env python3
"""Tests for fetch_eks_conditions.py, on a page in the Service Authorization Reference's markup and a Service
Reference."""
from __future__ import annotations

import json

import pytest

import fetch_eks_conditions as f

SERVICE = " the user makes to the EKS service"
PRESENT = ("Filters access by whether the kube-api-server configuration is present in the create / update cluster "
           "request")


def row(key: str, description: str) -> str:
    return f'<tr><td><a id="key-{key}">{key}</a></td><td>{description}</td><td>String</td></tr>'


ROWS = (row("eks:principalArn", "Filters access by the principalArn present in the access entry requests requests"
                                + SERVICE)
        + row("eks:accessEntryType", "Filters access by the access entry type present in the access entry requests"
                                     + SERVICE)
        + row("eks:username", "Filters access by the Kubernetes username present in the access entry requests"
                              + SERVICE)
        + row("eks:namespaces", "Filters access by the namespaces present in the associate / disassociate access "
                                "policy requests" + SERVICE)
        + row("eks:authenticationMode", "Filters access by the authenticationMode present in the create / update "
                                        "cluster request")
        + row("eks:kubeApiServerConfig", PRESENT))


def page(rows: str = ROWS) -> str:
    return f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>"


def reference(types: list[str] | None = None,
              actions: tuple[str, ...] = ("CreateCluster", "UpdateClusterConfig")) -> str:
    """A Service Reference typing eks:kubeApiServerConfig `types`, Bool by default, and listing it on `actions`."""
    return json.dumps({"ConditionKeys": [{"Name": "eks:kubeApiServerConfig", "Types": types or ["Bool"]}],
                       "Actions": [{"Name": action, "ActionConditionKeys": ["eks:kubeApiServerConfig"]}
                                   for action in actions] + [{"Name": "DescribeCluster"}]})


def pages(rows: str = ROWS, given: str | None = None):
    found = {f.PAGE: page(rows), f.REFERENCE: given or reference()}
    return found.__getitem__


def test_each_access_entry_key_is_read_from_the_member_its_row_names():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["eks:principalArn"]["member"] == "principalArn"
    assert "of" not in keys["eks:principalArn"]
    # A member named in words is the one the last of them names, the words before it kept for the generator to find in
    # botocore's documentation of the member.
    assert (keys["eks:accessEntryType"]["member"], keys["eks:accessEntryType"]["of"]) == ("type", "access entry")
    assert (keys["eks:username"]["member"], keys["eks:username"]["of"]) == ("username", "Kubernetes")
    assert keys["eks:namespaces"]["requests"] == "associate / disassociate access policy requests"
    # A key of another request is not read here.
    assert "eks:authenticationMode" not in keys
    assert keys["eks:principalArn"]["row"].endswith("requests requests the user makes to the EKS service")


def test_a_key_a_row_gives_whether_a_request_carries_something_is_true_where_it_has_the_member_of_its_name():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["eks:kubeApiServerConfig"] == {
        "key": "eks:kubeApiServerConfig", "names": ["kubeApiServerConfig"], "given": "kubeApiServerConfig",
        "value": "true", "operations": ["CreateCluster", "UpdateClusterConfig"],
        "requests": "create / update cluster request", "row": PRESENT}


@pytest.mark.parametrize("given", [reference(["String"]), reference(actions=())])
def test_a_key_whose_row_gives_it_whether_but_the_reference_types_it_otherwise_or_lists_it_nowhere_is_refused(given):
    with pytest.raises(ValueError, match="gives eks:kubeApiServerConfig whether a request carries something"):
        f.build(pages(given=given))


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table"):
        f.build({f.PAGE: "<table></table>", f.REFERENCE: reference()}.__getitem__)
    # Words a member's name does not end are no member's name, nor words naming one.
    with pytest.raises(ValueError, match="no member's name nor words ending in one"):
        f.build(pages(row("eks:principalArn", "Filters access by the principal ARN present in the access entry "
                                              "requests" + SERVICE)))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, page(), reference())
    assert f.stale(vendored, page(ROWS.replace("the principalArn present", "the principal present")), reference())
    assert f.stale(vendored, page(), reference(actions=("CreateCluster",)))
