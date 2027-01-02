#!/usr/bin/env python3
"""Tests for fetch_cli_examples.py, on example files in the AWS CLI's layout, user guide pages in AWS's markup and a
model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_cli_examples as f

MODEL = {"operations": {
    "CreateBlueGreenDeployment": {"input": {"shape": "CreateMessage"}},
    "DeleteDataGroup": {"input": {"shape": "DeleteMessage"}},
    "FailoverGlobalCluster": {"input": {"shape": "FailoverMessage"}}},
    "shapes": {"CreateMessage": {"members": {"BlueGreenDeploymentName": {}, "Source": {}, "Tags": {}}},
               "DeleteMessage": {"members": {"DataGroupIdentifier": {}}},
               "FailoverMessage": {"members": {"GlobalClusterIdentifier": {}, "TargetDbClusterIdentifier": {}}}}}
SOURCE = "arn:aws:rds:us-east-1:123456789012:cluster:my-aurora-mysql-cluster"
EXAMPLE = f"""**Example: To create a blue/green deployment**

The following ``create-blue-green-deployment`` example creates a blue/green deployment. ::

    aws rds create-blue-green-deployment \\
        --blue-green-deployment-name my-blue-green-deployment \\
        --source {SOURCE} \\
        --cli-read-timeout 30 \\
        --no-paginate

Output::

    {{
        "BlueGreenDeployment": {{
            "Source": "{SOURCE}"
        }}
    }}

**Example 2: To show the source of a new blue/green deployment** ::

    aws rds create-blue-green-deployment --source {SOURCE} --query BlueGreenDeployment.Source

Output::

    "{SOURCE}"
"""
DATA_GROUP = "dg-a1b2c3d4-5678-90ab-cdef-EXAMPLE11111"
GUIDE = (f'<pre class="programlisting"><code class="bash">aws rds delete-data-group \\\n'
         f'    --data-group-identifier {DATA_GROUP}</code></pre><p>The output:</p>'
         f'<pre class="programlisting"><code class="json">{{\n  "DataGroupIdentifier": "{DATA_GROUP}"\n}}</code></pre>'
         '<pre class="programlisting"><code>$ aws --region us-east-1 rds failover-global-cluster ^\n'
         '  --global-cluster-identifier g1 ^\n  --target-db-cluster-identifier '
         'arn:aws:rds:us-west-2:123456789012:cluster:c2\n{\n  "GlobalCluster": {}\n}\n'
         'aws rds failover-global-cluster --global-cluster-identifier "open</code></pre>')
GUIDE_URL = "https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-data-groups-deleting.html"


def test_each_command_is_copied_with_the_members_its_options_give_and_the_answer_it_shows():
    found = f.examples(EXAMPLE, "rds", MODEL, "create-blue-green-deployment.rst")
    assert found == [
        # An option naming no member of the request, or giving no value, is not copied.
        {"operation": "CreateBlueGreenDeployment", "page": "create-blue-green-deployment.rst",
         "request": {"BlueGreenDeploymentName": "my-blue-green-deployment", "Source": SOURCE},
         "response": {"BlueGreenDeployment": {"Source": SOURCE}}},
        # An answer --query reshapes names what the example's own query does, so none is copied.
        {"operation": "CreateBlueGreenDeployment", "page": "create-blue-green-deployment.rst",
         "request": {"Source": SOURCE}, "response": None}]


def test_an_option_given_with_an_equals_sign_gives_its_member_and_a_query_so_given_still_reshapes_the_answer():
    page = ("    aws rds create-blue-green-deployment --source=" + SOURCE + " --blue-green-deployment-name=bg\n\n"
            "Output::\n\n    {\"BlueGreenDeployment\": {}}\n\n**Example 2** ::\n\n"
            "    aws rds create-blue-green-deployment --source=" + SOURCE + " --query=BlueGreenDeployment\n\n"
            "Output::\n\n    {}\n")
    found = f.examples(page, "rds", MODEL, "x.rst")
    assert found == [
        {"operation": "CreateBlueGreenDeployment", "page": "x.rst",
         "request": {"Source": SOURCE, "BlueGreenDeploymentName": "bg"}, "response": {"BlueGreenDeployment": {}}},
        {"operation": "CreateBlueGreenDeployment", "page": "x.rst", "request": {"Source": SOURCE}, "response": None}]


def test_a_guides_command_past_a_global_option_given_with_an_equals_sign_is_copied():
    page = (f'<pre class="programlisting"><code>aws --region=us-east-1 rds delete-data-group '
            f'--data-group-identifier={DATA_GROUP}</code></pre>')
    assert f.guide_examples(page, "rds", MODEL, GUIDE_URL) == [
        {"operation": "DeleteDataGroup", "page": GUIDE_URL, "request": {"DataGroupIdentifier": DATA_GROUP},
         "response": None}]


def test_a_command_that_does_not_split_into_words_is_refused():
    with pytest.raises(ValueError, match="does not split into words: its layout changed"):
        f.examples('    aws rds create-blue-green-deployment --source "open\n', "rds", MODEL, "x.rst")


def test_a_guides_command_is_copied_with_the_json_of_its_block_or_the_next():
    assert f.guide_examples(GUIDE, "rds", MODEL, GUIDE_URL) == [
        {"operation": "DeleteDataGroup", "page": GUIDE_URL, "request": {"DataGroupIdentifier": DATA_GROUP},
         "response": {"DataGroupIdentifier": DATA_GROUP}},
        # Past a prompt and global options, continued by a caret; a command that does not split is left out.
        {"operation": "FailoverGlobalCluster", "page": GUIDE_URL,
         "request": {"GlobalClusterIdentifier": "g1",
                     "TargetDbClusterIdentifier": "arn:aws:rds:us-west-2:123456789012:cluster:c2"},
         "response": {"GlobalCluster": {}}}]


def test_the_shipped_examples_give_their_string_members_and_their_answers():
    shipped = {"examples": {"CreateBlueGreenDeployment": [{"input": {"Source": SOURCE, "Tags": [{"Key": "k"}],
                                                                     "Names": ["a", "b"]},
                                                           "output": {"BlueGreenDeployment": {}}}]}}
    assert f.reference_examples(shipped, "botocore rds/2014-10-31/examples-1.json") == [
        {"operation": "CreateBlueGreenDeployment", "page": "botocore rds/2014-10-31/examples-1.json",
         "request": {"Source": SOURCE, "Names": ["a", "b"]}, "response": {"BlueGreenDeployment": {}}}]


def served() -> dict[str, str]:
    listing = f.LISTING.format(client="rds")
    toc = json.dumps({"contents": [{"title": "Deleting", "href": "aurora-data-groups-deleting.html"}]})
    return {listing: json.dumps([{"type": "file", "name": "create-blue-green-deployment.rst"},
                                 {"type": "dir", "name": "nested"}]),
            f.EXAMPLE.format(client="rds", name="create-blue-green-deployment.rst"): EXAMPLE,
            **{guide + "toc-contents.json": toc for guide in f.GUIDES["rds"]},
            **{guide + "aurora-data-groups-deleting.html": GUIDE for guide in f.GUIDES["rds"]}}


def test_every_example_file_and_guide_page_is_read_and_a_change_is_stale(monkeypatch):
    monkeypatch.setattr(f, "client_models", lambda: {"rds": MODEL})
    monkeypatch.setattr(f, "shipped_examples", lambda: {"rds": ("botocore", {})})
    pages, guides = f.fetch_all(served().__getitem__)
    assert list(pages["rds"]) == [f.EXAMPLE.format(client="rds", name="create-blue-green-deployment.rst")]
    assert sorted(guides["rds"]) == sorted(guide + "aurora-data-groups-deleting.html" for guide in f.GUIDES["rds"])
    built = f.build(pages, {"rds": MODEL}, {"rds": ("botocore", {})}, guides)
    assert [example["operation"] for example in built["namespaces"]["rds"]["examples"]] == [
        "CreateBlueGreenDeployment", "CreateBlueGreenDeployment", "DeleteDataGroup", "FailoverGlobalCluster",
        "DeleteDataGroup", "FailoverGlobalCluster"]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_cli_examples.py"
    assert not f.stale(built, pages, guides)
    assert f.stale(built, pages, {"rds": {}})


def test_main_writes_the_file_and_verify_refuses_examples_that_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "cli-examples.json")
    monkeypatch.setattr(f, "client_models", lambda: {"rds": MODEL})
    monkeypatch.setattr(f, "shipped_examples", lambda: {"rds": ("botocore", {})})
    monkeypatch.setattr(f, "build", lambda pages, models, shipped, guides: {"_source": {}, "namespaces": {
        namespace: {"examples": sorted(by_url.values())} for namespace, by_url in pages.items()}})
    given = served()
    assert f.main([], given.__getitem__) == 0
    assert f.main(["--verify"], given.__getitem__) == 0
    moved = {**given, f.EXAMPLE.format(client="rds", name="create-blue-green-deployment.rst"): ""}
    assert f.main(["--verify"], moved.__getitem__) == 1
