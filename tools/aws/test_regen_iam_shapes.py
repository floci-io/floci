"""Tests for regen_iam_shapes: what this generator does that the shared one does not.

The driver, the staleness check and the file contract every constraints generator must hold are
`request_shapes.main`'s and are tested in test_request_shapes; the readings of what AWS's evaluation suite records IAM
answering are validation_answers' and are tested in test_validation_answers. What is IAM's own is which readings it
switches on, and that the vendored file carries each.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import regen_iam_shapes as r
import validation_answers

DOC = json.loads(r.OUTPUT.read_text(encoding="utf-8"))


def test_every_operation_of_the_model_with_a_request_is_held_to_its_constraints():
    # IamQueryHandler checks no bound of its own, so an operation left out would take any value: the generator keeps
    # every operation the model gives a request, the paged ones and the alias ones among them.
    paged = json.loads((r.OUTPUT.parent / "iam-paginators.json").read_text(encoding="utf-8"))["operations"]

    assert sorted(set(paged) - set(DOC["operations"])) == []
    assert {"CreateAccountAlias", "DeleteAccountAlias"} <= set(DOC["operations"])


def test_the_model_is_read_with_the_enum_orders_and_the_quoted_patterns_iam_is_recorded_answering():
    # A pattern IAM quotes in another text is kept beside the model's, which the value is still held to.
    quoted = {name: shape for name, shape in DOC["shapes"].items() if "quotedPattern" in shape}

    assert quoted
    assert all(shape["quotedPattern"] != shape["pattern"] for shape in quoted.values())
    # botocore lists the filter's values User, Role, Group, LocalManagedPolicy, AWSManagedPolicy.
    assert DOC["shapes"]["EntityType"]["enum"] == ["LocalManagedPolicy", "User", "AWSManagedPolicy", "Role", "Group"]


def test_the_vendored_file_carries_every_reading_iam_switches_on():
    answers = DOC["answers"]

    assert answers["wholeLists"] is True
    assert "tagKeyListType" in answers["notNullMembers"]
    assert answers["quoted"]["SimulatePrincipalPolicy"] is True
    assert answers["quoted"]["CreateUser"] is False
    assert answers["sentences"]["CreateAccountAlias"]["AccountAlias"].startswith(
        "The specified value for {member} is invalid.")
    assert answers["emptyLists"]["UntagRole"]["TagKeys"] == {
        "code": "InvalidInput", "message": "The provided tag keys must not be null/empty.", "status": 400}


def test_the_readings_are_each_the_one_validation_answers_gives_for_iam():
    recorded = validation_answers.recorded(r.SERVICE)

    assert DOC["answers"]["emptyLists"].keys() == recorded["emptyLists"].keys()
    assert sorted(DOC["answers"]["sentences"]) == sorted(recorded["sentences"])
