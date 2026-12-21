#!/usr/bin/env python3
"""Tests for fetch_query_member_names.py, on botocore models as the releases store them."""
from __future__ import annotations

import gzip
import json

import pytest

import fetch_query_member_names as f


def model(protocol: str, members: dict[str, dict]) -> dict:
    return {"metadata": {"protocol": protocol, "apiVersion": "2012-11-05"},
            "operations": {"CreateQueue": {"input": {"shape": "CreateQueueRequest"}},
                           "ListQueues": {"input": {"shape": "ListQueuesRequest"}},
                           "GetStatus": {}},
            "shapes": {"CreateQueueRequest": {"type": "structure", "members": members},
                       "ListQueuesRequest": {"type": "structure", "members": {"QueueNamePrefix": {"shape": "String"}}}}}


QUERY = model("query", {"QueueName": {"shape": "String"},
                        "Attributes": {"shape": "Attributes", "locationName": "Attribute"},
                        "tags": {"shape": "Tags", "locationName": "Tag"}})
QUERY["shapes"].update({
    "Attributes": {"type": "map", "key": {"shape": "String", "locationName": "Name"},
                   "value": {"shape": "String", "locationName": "Value"}, "flattened": True},
    "Tags": {"type": "map", "key": {"shape": "String", "locationName": "Key"},
             "value": {"shape": "String", "locationName": "Value"}, "flattened": True},
})
JSON = model("json", {"QueueName": {"shape": "String"}, "Attributes": {"shape": "Attributes"},
                      "tags": {"shape": "Tags"}})


def releases(**models: dict):
    """A reader of botocore's releases, each holding the model given for it: `r1_34_89=QUERY`."""
    def fetch(url: str) -> bytes:
        release = url.split("/")[5]
        found = models.get("r" + release.replace(".", "_"))
        if found is None:
            raise OSError(f"404 {url}")
        body = json.dumps(found).encode("utf-8")
        return gzip.compress(body) if release.endswith("90") else body
    return fetch


def test_the_last_release_speaking_query_gives_each_member_its_query_name():
    built = f.build({"sqs": "2012-11-05"}, releases(r1_34_89=QUERY, r1_34_90=JSON))
    assert built["clients"] == {"sqs": {"release": "1.34.89", "next": "1.34.90", "apiVersion": "2012-11-05",
                                        "operations": {"CreateQueue": {"Attributes": "Attribute", "tags": "Tag"}},
                                        "numbering": {"CreateQueue": {
                                            "Attributes": {"flattened": True, "key": "Name", "value": "Value"},
                                            "tags": {"flattened": True, "key": "Key", "value": "Value"}}}}}
    assert built["_source"]["models"] == [
        "https://raw.githubusercontent.com/boto/botocore/1.34.89/botocore/data/sqs/2012-11-05/service-2.json"]


def test_a_member_naming_no_query_name_goes_by_the_one_of_the_shape_it_holds():
    """botocore's Query serializer names a member by its own locationName, else by the one of the shape it holds."""
    query = model("query", {"QueueUrl": {"shape": "String"}, "Tags": {"shape": "TagMap", "documentation": "The tags."},
                            "Attributes": {"shape": "TagMap", "locationName": "Attribute"}})
    query["shapes"]["TagMap"] = {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"},
                                 "flattened": True, "locationName": "Tag"}
    assert f.query_names(query) == {"CreateQueue": {"Attributes": "Attribute", "Tags": "Tag"}}


def test_a_flattened_list_naming_its_elements_goes_by_their_name():
    """botocore's Query serializer numbers a flattened list's elements under their own name, in place of the list's:
    UntagQueue's TagKeys go as TagKey.1. A list that is not flattened keeps its own name, its elements under it."""
    query = model("query", {"TagKeys": {"shape": "Flat"}, "Names": {"shape": "Nested"},
                            "Bare": {"shape": "BareFlat", "locationName": "Plain"}})
    query["shapes"]["Flat"] = {"type": "list", "member": {"shape": "String", "locationName": "TagKey"},
                               "flattened": True}
    query["shapes"]["Nested"] = {"type": "list", "member": {"shape": "String", "locationName": "Name"}}
    query["shapes"]["BareFlat"] = {"type": "list", "member": {"shape": "String"}, "flattened": True}
    assert f.query_names(query) == {"CreateQueue": {"Bare": "Plain", "TagKeys": "TagKey"}}


def test_a_renamed_list_or_map_is_given_how_the_serializer_numbers_it():
    """botocore's Query serializer numbers a flattened list or map right under its name, else under `member` or
    `entry`, and a map's entries' key and value under their shapes' locationName, else `key` and `value`."""
    query = model("query", {"TagKeys": {"shape": "Flat"}, "Names": {"shape": "Nested", "locationName": "Name"},
                            "Pairs": {"shape": "Pairs", "locationName": "Pair"},
                            "Label": {"shape": "String", "locationName": "Text"}})
    query["shapes"]["Flat"] = {"type": "list", "member": {"shape": "String", "locationName": "TagKey"},
                               "flattened": True}
    query["shapes"]["Nested"] = {"type": "list", "member": {"shape": "String"}}
    query["shapes"]["Pairs"] = {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}}
    names = f.query_names(query)
    assert f.query_numbering(query, names) == {"CreateQueue": {
        "Names": {"flattened": False}, "Pairs": {"flattened": False, "key": "key", "value": "value"},
        "TagKeys": {"flattened": True}}}


def test_ec2_s_protocol_is_a_query_protocol():
    assert f.speaks_query({"metadata": {"protocol": "ec2"}})
    assert f.speaks_query({"metadata": {"protocol": "json", "protocols": ["json", "query"]}})
    assert not f.speaks_query({"metadata": {"protocol": "json"}})


@pytest.mark.parametrize("fetch, problem", [
    (releases(r1_34_89=JSON, r1_34_90=JSON), "1.34.89's sqs model does not speak Query"),
    (releases(r1_34_89=QUERY, r1_34_90=QUERY), "1.34.90's sqs model still speaks Query"),
])
def test_a_release_that_is_not_the_last_speaking_query_is_refused(fetch, problem):
    with pytest.raises(ValueError, match=problem):
        f.build({"sqs": "2012-11-05"}, fetch)


def test_a_release_that_cannot_be_read_is_an_outage_not_a_change():
    with pytest.raises(OSError, match="botocore 1.34.89 holds no sqs model"):
        f.build({"sqs": "2012-11-05"}, releases())
    with pytest.raises(OSError, match="botocore 1.34.90 holds no sqs model"):
        f.stale(f.build({"sqs": "2012-11-05"}, releases(r1_34_89=QUERY, r1_34_90=JSON)), releases(r1_34_89=QUERY))


def test_stale_compares_everything_but_the_date():
    built = f.build({"sqs": "2012-11-05"}, releases(r1_34_89=QUERY, r1_34_90=JSON))
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), releases(r1_34_89=QUERY, r1_34_90=JSON))
    renamed = model("query", {"tags": {"shape": "Tags", "locationName": "Tags"}})
    assert f.stale(built, releases(r1_34_89=renamed, r1_34_90=JSON))
    assert f.stale({"clients": {}}, releases(r1_34_89=QUERY, r1_34_90=JSON))


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_query_member_names.py"
    assert set(vendored["clients"]) == set(f.RELEASES)
    sqs = vendored["clients"]["sqs"]
    assert (sqs["release"], sqs["next"]) == ("1.34.89", "1.34.90")
    assert sqs["operations"]["CreateQueue"] == {"Attributes": "Attribute", "tags": "Tag"}
    assert sqs["operations"]["TagQueue"] == {"Tags": "Tag"}
    assert sqs["operations"]["UntagQueue"] == {"TagKeys": "TagKey"}
