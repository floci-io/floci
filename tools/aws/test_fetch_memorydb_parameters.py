"""MemoryDB's parameters are copied from the developer guide and AWS's recorded answers, with drift and changed wording
rejected."""
import json

import pytest

import fetch_memorydb_parameters as f

GUIDE = """## Valkey 7 and Redis OSS 7 parameter changes

**Parameter group family:** memorydb\\_valkey7

| latency-tracking | Permitted values: `yes`, `no`<br />Default: `no`<br />Type: string | Tracks. |

## Redis OSS 6 parameters

**Parameter group family:** memorydb\\_redis6

|  Name  |  Details |  Description  |
| --- | --- | --- |
|  timeout | Type: INTEGER<br />Permitted values: 0,20-<br />Default: 0 | The number of seconds.<br />+ 0 - never | \n\
|  notify-keyspace-events | Type: STRING<br />Permitted values: NULL<br />Default: NULL | The `events`, see [Pub](a.md). | \n\

## MemoryDB node-type specific parameters

| db.r7g.large | 14037181030 |
"""
TIMEOUT = {"Name": "timeout", "Value": "0", "Description": "Close connection", "DataType": "integer",
           "AllowedValues": "0,20-"}


def recording(operation, member, answered):
    return json.dumps({"steps": [
        {"operation": operation, "output": {"status": 400, "body": {"__type": "Refused"}}},
        {"operation": operation, "output": {"status": 200, "body": {member: answered}}}]})


def version(engine, number, patch, family):
    return {"Engine": engine, "EngineVersion": number, "EnginePatchVersion": patch, "ParameterGroupFamily": family}


VERSIONS = [version("redis", "6.2", "6.2.6", "memorydb_redis6"), version("redis", "7.1", "7.1.1", "memorydb_redis7"),
            version("redis", "7.0", "7.0.7", "memorydb_redis7"), version("valkey", "7.2", "7.2.6", "memorydb_valkey7")]
GROUPS = [{"Name": "default.memorydb-redis7.search.preview", "Family": "memorydb_redis7.search.preview",
           "Description": "Preview", "ARN": "arn"},
          {"Name": "default.memorydb-redis6", "Family": "memorydb_redis6", "Description": "Six", "ARN": "arn"}]
PAGES = {
    "guide": GUIDE,
    "DescribeEngineVersions": recording("DescribeEngineVersions", "EngineVersions", VERSIONS),
    "DescribeParameterGroups": recording("DescribeParameterGroups", "ParameterGroups", GROUPS),
    "DescribeParameters": recording("DescribeParameters", "Parameters",
                                    [{**TIMEOUT, "Source": "system", "MinimumEngineVersion": "7.2.6"}]),
}


def test_each_family_has_its_parameters_and_lowest_patch_version():
    families = f.build(PAGES)["families"]
    assert families["memorydb_valkey7"] == {"minimumEngineVersion": "7.2.6", "parameters": [TIMEOUT]}
    assert families["memorydb_redis7"] == {"minimumEngineVersion": "7.0.7", "parameters": [TIMEOUT]}
    assert families["memorydb_redis6"] == {"minimumEngineVersion": "6.2.6", "parameters": [
        TIMEOUT, {"Name": "notify-keyspace-events", "Description": "The events, see Pub.", "DataType": "string"}]}


def test_a_parameter_is_read_whatever_its_name_is_made_of():
    page = GUIDE.replace("|  timeout |", "|  lfu2\\_timeout |")
    assert [parameter["Name"] for parameter in f.build({**PAGES, "guide": page})["families"]["memorydb_redis6"][
        "parameters"]] == ["lfu2_timeout", "notify-keyspace-events"]


def test_a_default_group_for_search_has_search_enabled():
    assert f.build(PAGES)["defaultGroups"] == [
        {"name": "default.memorydb-redis6", "family": "memorydb_redis6", "description": "Six",
         "parametersOf": "memorydb_redis6", "values": {}},
        {"name": "default.memorydb-redis7.search.preview", "family": "memorydb_redis7.search.preview",
         "description": "Preview", "parametersOf": "memorydb_redis7", "values": {"search-enabled": "yes"}}]


@pytest.mark.parametrize("name, text", [
    ("guide", "Moved."),
    ("guide", GUIDE.replace("Default: 0", "Starts at 0")),
    ("guide", GUIDE.replace("|  timeout |", "|  Time out |")),
    ("DescribeParameters", recording("DescribeParameters", "Parameters", [])),
    ("DescribeParameters", recording("DescribeUsers", "Users", [{}])),
    ("DescribeEngineVersions", recording("DescribeEngineVersions", "EngineVersions",
                                         [*VERSIONS, version("valkey", "8.0", "8.0.1", "memorydb_valkey8")])),
    ("DescribeParameterGroups", recording("DescribeParameterGroups", "ParameterGroups",
                                          [{**GROUPS[0], "Family": "memorydb_other"}]))])
def test_a_source_that_changed_is_refused(name, text):
    with pytest.raises(ValueError):
        f.build({**PAGES, name: text})


def test_verify_reports_drift(tmp_path, monkeypatch):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "parameters.json")
    pages = {f.GUIDE: PAGES["guide"], **{url: PAGES[name] for name, url in f.RECORDINGS.items()}}
    assert f.main([], pages.__getitem__) == 0
    assert f.main(["--verify"], pages.__getitem__) == 0
    pages[f.GUIDE] = GUIDE.replace("Default: 0", "Default: 30")
    assert f.main(["--verify"], pages.__getitem__) == 1
    pages[f.GUIDE] = "Moved."
    assert f.main(["--verify"], pages.__getitem__) == 2
