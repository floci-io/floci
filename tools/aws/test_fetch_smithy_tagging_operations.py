#!/usr/bin/env python3
"""Tests for fetch_smithy_tagging_operations.py, on the Smithy specification's page in its layout and archives laid out
as AWS's Smithy API models repository is."""
from __future__ import annotations

import json

import pytest

import fetch_smithy_required_actions as smithy
import fetch_smithy_tagging_operations as f
import vendored_sources
from test_fetch_smithy_required_actions import archive


def member(name: str, says: str) -> str:
    return (f"<tr><td><p>{name}</p></td>\n<td><p><code><span>ShapeID</span></code></p></td>\n<td><p><strong>Optional"
            f"</strong> {says} The value MUST be a valid <a href=\"#shape-id\">Shape ID</a>.</p></td></tr>\n")


PAGE = ("<h2><code>aws.api#tagEnabled</code> trait</h2>\n<tr><td><p>disableDefaultOperations</p></td>\n<td><p><code>"
        "boolean</code></p></td>\n<td><p>Set to true to indicate that the service does not have default tagging\n"
        "operations that create, read, update, and delete tags on resources.</p></td></tr>\n"
        "<p>The default operations for resource tagging operations are named TagResource,\nUntagResource, and "
        "ListTagsForResource. All three operations are required to be\nin the service.</p>\n"
        "<p>Any unset member falls back to the\ndefault-named operation (<code>TagResource</code>, <code>UntagResource"
        "</code>,\n<code>ListTagsForResource</code> respectively).</p>\n<p><strong>Properties</strong></p>\n"
        "<tr><th><p>Property</p></th>\n<th><p>Type</p></th>\n<th><p>Description</p></th></tr>\n"
        + member("tagApi", "Defines the service-wide operation that creates and\nupdates tags on resources.")
        + member("untagApi", "Defines the service-wide operation that removes tags\nfrom resources.")
        + member("listTagsApi", "Defines the service-wide operation that lists tags on\nresources.")
        + "<h2><code>aws.api#taggable</code> trait</h2>\n")


def model(namespace: str | None, trait: dict | None) -> dict:
    traits = {"aws.api#service": {"sdkId": "Svc", **({"arnNamespace": namespace} if namespace else {})},
              **({f.TRAIT: trait} if trait is not None else {})}
    return {"smithy": "2.0", "shapes": {"com.amazonaws.svc#Svc": {"type": "service", "traits": traits},
                                        "com.amazonaws.svc#TagResource": {"type": "operation"}}}


NAMED = {"apiConfig": {"tagApi": "com.amazonaws.svc#LabelResource"}}
MODELS = {"ecs": model("ecs", {}), "lambda": model("lambda", {"disableDefaultOperations": True}),
          "media": model("media", NAMED), "sqs": model("sqs", None), "unnamed": model(None, {})}


def served(page: str = PAGE, commit: str = "abc", **models: dict):
    """What each source answers: the specification's page, the models' archive and the commit it is of."""
    held = archive(**(models or MODELS))

    def fetch(url: str, accept: str | None = None) -> bytes:
        if url == f.SPECIFICATION:
            return page.encode()
        return commit.encode() if url == smithy.COMMIT else held
    return fetch


def built(fetch) -> dict:
    return f.build(f.read_all(fetch).__getitem__)


def test_each_side_s_member_and_default_name_are_read_from_the_specification_s_sentences():
    found = built(served())
    assert found["sentences"] == [
        "The default operations for resource tagging operations are named TagResource, UntagResource, and "
        "ListTagsForResource.",
        "Set to true to indicate that the service does not have default tagging operations that create, read, update, "
        "and delete tags on resources.",
        "Any unset member falls back to the default-named operation (TagResource, UntagResource, ListTagsForResource "
        "respectively)."]
    assert found["operations"] == [
        {"side": "tag", "member": "tagApi", "default": "TagResource",
         "sentence": "Defines the service-wide operation that creates and updates tags on resources."},
        {"side": "untag", "member": "untagApi", "default": "UntagResource",
         "sentence": "Defines the service-wide operation that removes tags from resources."}]


def test_the_default_names_are_the_specification_s_own():
    renamed = built(served(PAGE.replace("UntagResource", "RemoveTags")))
    assert [operation["default"] for operation in renamed["operations"]] == ["TagResource", "RemoveTags"]


def test_each_service_s_trait_is_copied_by_its_namespace_as_its_model_gives_it():
    found = built(served())
    # A service without the trait, and one whose model names no ARN namespace, give none.
    assert [(service["namespace"], service["tagEnabled"]) for service in found["services"]] == [
        ("ecs", {}), ("lambda", {"disableDefaultOperations": True}), ("media", NAMED)]
    assert found["services"][0]["model"] == "models/ecs/service/2020-01-01/ecs-2020-01-01.json"
    assert found["_source"]["commit"] == "abc"


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("are named TagResource", "are called TagResource"), "says 0 times, not once"),
    (lambda page: page.replace("does not have default tagging", "lacks default tagging"), "says 0 times, not once"),
    (lambda page: page.replace("falls back to the", "uses the"), "says 0 times, not once"),
    (lambda page: page.replace("<code>TagResource</code>", "<code>AddTags</code>"),
     "not one each of those it names first"),
    (lambda page: page.replace(member("listTagsApi", "Defines the service-wide operation that lists tags on\n"
                                                      "resources."), ""), "not one each of those it names first"),
    (lambda page: page.replace("removes tags\nfrom resources", "deletes tags\nfrom resources"),
     "has 0 members, not one, that say 'Defines the service-wide operation that removes tags"),
])
def test_a_specification_worded_otherwise_is_refused(changed, refusal):
    page = changed(PAGE)
    assert page != PAGE
    with pytest.raises(ValueError, match=refusal):
        built(served(page))


def test_an_archive_holding_no_service_with_the_trait_is_refused():
    with pytest.raises(ValueError, match="holds no service with aws.api#tagEnabled"):
        built(served(sqs=model("sqs", None)))


def test_verify_compares_the_vendored_file_with_the_specification_and_the_models(monkeypatch, tmp_path, capsys):
    output = tmp_path / "tools/aws/sources/smithy-tagging-operations.json"
    output.parent.mkdir(parents=True)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served()) == 0
    # A later commit whose models still give the same is no drift.
    assert f.main(["--verify"], fetch=served(commit="def")) == 0
    for drifted in (served(PAGE.replace("UntagResource", "RemoveTags")),
                    served(**{**MODELS, "sqs": model("sqs", {})})):
        assert f.main(["--verify"], fetch=drifted) == 1
        assert "no longer matches the Smithy specification and AWS's Smithy API models" in capsys.readouterr().err


def test_the_vendored_file_gives_lambda_no_default_operation():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    traits = {service["namespace"]: service["tagEnabled"] for service in vendored["services"]}
    assert traits["lambda"] == {"disableDefaultOperations": True} and traits["ecs"] == {}
    assert [(operation["side"], operation["default"]) for operation in vendored["operations"]] == [
        ("tag", "TagResource"), ("untag", "UntagResource")]
