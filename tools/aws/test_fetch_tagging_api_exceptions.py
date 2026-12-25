#!/usr/bin/env python3
"""Tests for fetch_tagging_api_exceptions.py, on pages in the markdown of AWS's API references and guides."""
from __future__ import annotations

import json

import pytest

import fetch_tagging_api_exceptions as f
import vendored_sources

KVS_URL = f.KVS_API.format("API_TagResource")
KVS = ("# TagResource\n\nAdds one or more tags to a signaling channel **only**. **Note :** To tag streams, use the "
       "TagStream API instead. A *tag* is a key-value pair (the value is optional) that you can define and assign to "
       "AWS resources.\n\n## Request Syntax\n")
DELETE_URL = f.S3_API.format("API_DeleteBucketTagging")
DELETE = ("# DeleteBucketTagging\n\n**Note**  \nThis operation is not supported for directory buckets.\n\nDeletes tags "
          "from the general purpose bucket if attribute based access control (ABAC) is not enabled for the bucket. "
          "When you [enable ABAC](https://docs.aws.amazon.com/x.html), you can no longer use this operation.\n\nTo use "
          "this operation, you must have permission to perform the `s3:PutBucketTagging` action. By default, the "
          "bucket owner has this permission.\n")
GUIDE = ("# Using tags to control access to API Gateway REST API resources\n\nThe following example policy allows a "
         "user to change tags for those resources. To get the tags for a resource, the user must have `GET` "
         "permissions for that resource. To update the tags for a resource, the user must have `PATCH` permissions "
         "for that resource.\n")
LOGS_URL = f.LOGS_API.format("API_UntagLogGroup")
LOGS = ("# UntagLogGroup\n\n**Important**  \nThe UntagLogGroup operation is on the path to deprecation. We recommend "
        "that you use [UntagResource](API_UntagResource.md) instead.\n\nRemoves the specified tags from the specified "
        "log group.\n\nTo list the tags for a log group, use [ListTagsForResource](API_ListTagsForResource.md).\n")
OPERATION_URL = f.APIGATEWAY_API.format("API_UntagResource")
OPERATION = "# UntagResource\n\nRemoves a tag from a given resource.\n\n## Request Syntax\n"
SPECS = tuple(next(spec for spec in f.SPECS if spec["url"] == url)
              for url in (KVS_URL, DELETE_URL, f.APIGATEWAY_GUIDE, LOGS_URL, OPERATION_URL))
PAGES = {KVS_URL: KVS, DELETE_URL: DELETE, f.APIGATEWAY_GUIDE: GUIDE, LOGS_URL: LOGS, OPERATION_URL: OPERATION}


@pytest.fixture
def specs(monkeypatch):
    monkeypatch.setattr(f, "SPECS", SPECS)
    monkeypatch.setattr(f, "SOURCES", tuple(PAGES))


def test_a_page_is_read_as_text_with_its_links_emphasis_and_code_marks_dropped():
    assert f.plain("Adds tags to a channel **only**. A *tag* is a `key`, see [Tags](https://x/y.html).") == (
        "Adds tags to a channel only. A tag is a key, see Tags.")


def test_each_record_copies_its_sentences_and_the_actions_they_name(specs):
    assert f.build(PAGES.__getitem__)["exceptions"] == [
        {"kind": "notCandidate", "namespace": "kinesisvideo", "type": "stream", "side": "tag",
         "action": "kinesisvideo:TagResource", "instead": "kinesisvideo:TagStream", "url": KVS_URL,
         "sentences": ["Adds one or more tags to a signaling channel only. Note : To tag streams, use the TagStream "
                       "API instead."]},
        {"kind": "candidate", "namespace": "s3", "type": "bucket", "side": "untag", "action": "s3:PutBucketTagging",
         "operation": "DeleteBucketTagging", "url": DELETE_URL,
         "sentences": ["Deletes tags from the general purpose bucket if attribute based access control (ABAC) is not "
                       "enabled for the bucket.",
                       "To use this operation, you must have permission to perform the s3:PutBucketTagging action."]},
        {"kind": "also", "namespace": "apigateway", "type": "*", "sides": ["tag", "untag"],
         "action": "apigateway:PATCH", "url": f.APIGATEWAY_GUIDE,
         "sentences": ["To update the tags for a resource, the user must have PATCH permissions for that resource."]},
        {"kind": "anyOf", "namespace": "logs", "type": "log-group", "side": "untag",
         "actions": ["logs:UntagLogGroup", "logs:UntagResource"], "url": LOGS_URL,
         "sentences": ["Removes the specified tags from the specified log group.",
                       "The UntagLogGroup operation is on the path to deprecation. We recommend that you use "
                       "UntagResource instead."]},
        {"kind": "operation", "namespace": "apigateway", "side": "untag", "operation": "UntagResource",
         "url": OPERATION_URL, "sentences": ["Removes a tag from a given resource."]}]


@pytest.mark.parametrize("url, changed, refusal", [
    (KVS_URL, lambda page: page.replace("To tag streams", "To tag a stream"), "says 0 times, not once"),
    (KVS_URL, lambda page: page + KVS.split("\n\n")[1] + "\n", "says 2 times, not once"),
    (KVS_URL, lambda page: page.replace("# TagResource", "# Tag a resource"), "no longer titled with its operation"),
    (KVS_URL, lambda page: page.replace("use the TagStream API", "use the kinesisvideo:TagStream API"),
     "says 0 times, not once"),
    (DELETE_URL, lambda page: page.replace("`s3:PutBucketTagging` action", "`s3:PutBucketTagging` permission"),
     "says 0 times, not once"),
    (f.APIGATEWAY_GUIDE, lambda page: page.replace("`PATCH` permissions", "`patch` permissions"),
     "says 0 times, not once"),
    (LOGS_URL, lambda page: page.replace("Removes the specified tags", "Removes tags"), "says 0 times, not once"),
    (OPERATION_URL, lambda page: page.replace("# UntagResource", "# Untag a resource"),
     "no longer titled with its operation"),
])
def test_a_page_worded_otherwise_is_refused(specs, url, changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build({**PAGES, url: changed(PAGES[url])}.__getitem__)


def test_the_vendored_file_is_stale_once_a_page_names_another_action(specs):
    vendored = json.loads(json.dumps(f.build(PAGES.__getitem__)))
    assert not vendored_sources.stale(vendored, f.build(PAGES.__getitem__), f.FIELDS)
    renamed = {**PAGES, KVS_URL: KVS.replace("TagStream API", "TagVideoStream API")}
    assert vendored_sources.stale(vendored, f.build(renamed.__getitem__), f.FIELDS)


def test_verify_compares_the_vendored_file_with_its_pages(specs, monkeypatch, tmp_path, capsys):
    output = tmp_path / "tools/aws/sources/tagging-api-exceptions.json"
    output.parent.mkdir(parents=True)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=PAGES.__getitem__) == 0
    assert f.main(["--verify"], fetch=PAGES.__getitem__) == 0
    renamed = {**PAGES, KVS_URL: KVS.replace("TagStream API", "TagVideoStream API")}
    assert f.main(["--verify"], fetch=renamed.__getitem__) == 1
    assert "no longer matches AWS's documentation pages" in capsys.readouterr().err


def test_a_verb_that_gives_no_side_is_refused(specs, monkeypatch):
    monkeypatch.setattr(f, "VERB_SIDES", {verb: sides for verb, sides in f.VERB_SIDES.items() if verb != "adds"})
    with pytest.raises(ValueError, match="gives no one side by the verbs"):
        f.build(PAGES.__getitem__)


def test_a_type_is_the_noun_a_page_words_it_with_hyphenated_or_any_for_a_resource():
    assert [f._type_of(word) for word in ("bucket", "log group", "File system", "resource")] == [
        "bucket", "log-group", "file-system", "*"]


def test_every_spec_gives_a_page_and_a_namespace_and_none_of_what_its_sentences_say():
    for spec in f.SPECS:
        assert spec["patterns"] and spec["url"].endswith(".md")
        assert spec["namespace"]
        assert not {"kind", "type", "side", "sides"} & set(spec)


def _page_of(record: dict) -> str:
    title = record["url"].rsplit("/", 1)[1].removesuffix(".md").removeprefix("API_").removeprefix("control_")
    return f"# {title}\n\n" + "\n\n".join(record["sentences"]) + "\n"


def test_the_vendored_file_holds_what_each_spec_reads_from_its_sentences():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert [record["url"] for record in vendored["exceptions"]] == [spec["url"] for spec in f.SPECS]
    for spec, record in zip(f.SPECS, vendored["exceptions"]):
        assert record["kind"] in f.KINDS
        assert f.read(spec, _page_of(record)) == record
    stream = [record for record in vendored["exceptions"] if record["kind"] == "notCandidate"]
    assert [(record["action"], record["instead"]) for record in stream] == [
        ("kinesisvideo:TagResource", "kinesisvideo:TagStream"), ("kinesisvideo:UntagResource",
                                                                 "kinesisvideo:UntagStream")]
