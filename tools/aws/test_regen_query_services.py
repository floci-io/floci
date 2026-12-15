"""Tests for regen_query_services.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import regen_query_services as r


def model(api_version: str, *operations: str) -> dict:
    return {"metadata": {"apiVersion": api_version}, "operations": {name: {} for name in operations}}


def test_a_service_gets_every_operation_and_version_of_its_models():
    doc = r.build({
        "rds": {"rds": model("2014-10-31", "CreateDBCluster", "DescribeEvents"),
                "docdb": model("2014-10-31", "CreateDBCluster", "CreateGlobalCluster")},
        "elasticloadbalancing": {"elbv2": model("2015-12-01", "CreateLoadBalancer", "CreateTargetGroup"),
                                 "elb": model("2012-06-01", "CreateLoadBalancer", "ConfigureHealthCheck")},
    }, "botocore test")

    assert doc["_source"] == {"generator": "tools/aws/regen_query_services.py", "botocore": "botocore test"}
    assert doc["services"] == {
        "elasticloadbalancing": {
            "apiVersions": ["2012-06-01", "2015-12-01"],
            "operations": ["ConfigureHealthCheck", "CreateLoadBalancer", "CreateTargetGroup"],
        },
        "rds": {
            "apiVersions": ["2014-10-31"],
            "operations": ["CreateDBCluster", "CreateGlobalCluster", "DescribeEvents"],
        },
    }


def test_the_latest_api_version_is_read(tmp_path):
    for version in ("2014-09-01", "2016-11-15", "2015-10-01"):
        (tmp_path / "ec2" / version).mkdir(parents=True)
        (tmp_path / "ec2" / version / "service-2.json").write_text("{}")
    # A version directory holding no service model is not an API version of the model.
    (tmp_path / "ec2" / "2017-01-01").mkdir()

    assert r.latest_model_dir(tmp_path, "ec2").name == "2016-11-15"


def test_every_api_version_is_read_the_latest_under_the_models_name(tmp_path):
    for version, operations in (("2014-09-01", ("RunInstances", "OldOperation")), ("2016-11-15", ("RunInstances",)),
                                ("2015-10-01", ("RunInstances",))):
        (tmp_path / "ec2" / version).mkdir(parents=True)
        (tmp_path / "ec2" / version / "service-2.json").write_text(json.dumps(model(version, *operations)))
    (tmp_path / "ec2" / "2017-01-01").mkdir()

    assert [path.name for path in r.model_dirs(tmp_path, "ec2")] == ["2014-09-01", "2015-10-01", "2016-11-15"]
    models = r.versioned_models(tmp_path, "ec2")
    assert {key: found["metadata"]["apiVersion"] for key, found in models.items()} == {
        "ec2": "2016-11-15", "ec2@2014-09-01": "2014-09-01", "ec2@2015-10-01": "2015-10-01"}
    assert "OldOperation" in models["ec2@2014-09-01"]["operations"]
    assert {r.client_of(key) for key in models} == {"ec2"}
    # A Query service declares each API version an SDK sends, an older one with the operations it has, and a current
    # one with its latest models' operations alone: a request declaring 2016-11-15 does not call OldOperation.
    assert r.build({"ec2": models}, "botocore test")["services"]["ec2"] == {
        "apiVersions": ["2014-09-01", "2015-10-01", "2016-11-15"], "operations": ["RunInstances"],
        "olderVersions": {"2014-09-01": ["OldOperation", "RunInstances"], "2015-10-01": ["RunInstances"]}}
    # An older version of one model that is another model's latest is that model's current version.
    other = {"elb": model("2014-09-01", "ConfigureHealthCheck")}
    assert "olderVersions" not in r.build({"ec2": {**{"ec2@2014-09-01": models["ec2@2014-09-01"]}, **other}},
                                          "botocore test")["services"]["ec2"]


def test_check_ignores_the_provenance_and_catches_a_changed_operation(tmp_path):
    data = tmp_path / "data"
    for name, models in r.SERVICES.items():
        for index, botocore_model in enumerate(models):
            directory = data / botocore_model / "2020-01-01"
            directory.mkdir(parents=True, exist_ok=True)
            (directory / "service-2.json").write_text(
                json.dumps(model("2020-01-01", f"{name.title()}{index}")), encoding="utf-8")
    output = tmp_path / "query-services.json"

    assert r.main(["--botocore-data", str(data), "--output", str(output)]) == 0
    assert r.main(["--check", "--botocore-data", str(data), "--output", str(output)]) == 0

    stale = json.loads(output.read_text(encoding="utf-8"))
    stale["_source"]["botocore"] = "another label"
    output.write_text(json.dumps(stale), encoding="utf-8")
    assert r.main(["--check", "--botocore-data", str(data), "--output", str(output)]) == 0

    stale["services"]["sqs"]["operations"].append("Unlisted")
    output.write_text(json.dumps(stale), encoding="utf-8")
    assert r.main(["--check", "--botocore-data", str(data), "--output", str(output)]) == 1
