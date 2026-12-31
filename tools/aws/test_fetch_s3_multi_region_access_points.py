#!/usr/bin/env python3
"""Tests for fetch_s3_multi_region_access_points.py, on pages in the S3 user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_s3_multi_region_access_points as f


def listing(intro: str, *items: str) -> str:
    return (f'<p>{intro}</p>\n        <div class="itemizedlist">\n             \n        <ul class="itemizedlist">'
            + "".join(f'<li class="listitem">\n                <p>{item}</p>\n            </li>' for item in items)
            + "</ul></div>")


def linked(*operations: str) -> list[str]:
    return [f'<a href="https://docs.aws.amazon.com/AmazonS3/latest/API/API_{name}.html">{name}</a>'
            for name in operations]


def policy(key: str, value: str) -> str:
    """An example policy comparing `key` with `value`, a `<code class="replaceable">` placeholder in it."""
    written = json.dumps({"Version": "2012-10-17", "Statement": [{
        "Effect": "Allow", "Principal": {"AWS": "*"}, "Action": "*", "Resource": "arn:aws:s3:::amzn-s3-demo-bucket",
        "Condition": {"StringEquals": {key: "VALUE"}}}]}, indent=2)
    return ('<pre class="programlisting"><code class="json "><code class="userinput">'
            + written.replace('"VALUE"', f'"{value}"') + "</code>\n</code></pre>")


def placeholder(name: str) -> str:
    return f'<code class="replaceable">{name}</code>'


PERMIT = ("For a cross-account request to\n        succeed, the following policies must permit the operation:")
POLICIES = ("The Multi-Region Access Point policy", "The underlying AWS Identity and Access Management (IAM) policy",
            "The underlying bucket policy (where the request is routed to)")
SAME_ACCOUNT = ("For same account requests, only the underlying IAM policy, which grants the appropriate access, is "
                "required.")
ROUTED = ("Amazon S3 evaluates only the bucket policy of the bucket that the Multi-Region Access Point routes the "
          "request to.")
BLOCK = ("For any request that is made through a Multi-Region Access Point, Amazon S3 evaluates the Block Public "
         "Access\n            settings for:")
SETTINGS = ("The Multi-Region Access Point", "The underlying buckets (including external buckets)")
# The page breaks the line before the sentence's last word.
WRAPPED = ROUTED.replace(" request to.", " request\n            to.")
PERMISSIONS = (listing(PERMIT, *POLICIES)
               + f'<div class="awsdocs-note-text"><p>{SAME_ACCOUNT}</p></div>'
               + f"<p>{WRAPPED} The policies on the other buckets don't apply.</p>"
               + listing(BLOCK, *SETTINGS)
               + policy("s3:DataAccessPointArn", f"arn:aws:s3::{placeholder('111122223333')}:accesspoint/"
                                                 f"{placeholder('example-multi-region-access-point')}"))

OWN = f"arn:aws:s3::{placeholder('account-id')}:accesspoint/{placeholder('MultiRegionAccessPoint_alias')}"
OBJECT = (f"arn:aws:s3::{placeholder('account_id')}:accesspoint/{placeholder('MultiRegionAccessPoint_alias')}/object/"
          f"{placeholder('key')}")
REQUESTS = ('<p>Multi-Region Access Point ARNs use the following format:</p><p>\n        <code class="code">'
            f"{OWN}</code></p><p>ARNs for objects that are accessed through a Multi-Region Access Point use the "
            f'following format:</p><p><code class="code">{OBJECT}</code></p>')

ACCEPTED = ("You can perform operations on objects in buckets. The following S3 operations can\n            accept "
            "Multi-Region Access Point ARNs:")
COPY = ("Multi-Region Access Points supports copy operations using Multi-Region Access Points only as a destination "
        "when using the Multi-Region Access Point ARN.")
CONTROL = ("You can use the following Amazon S3 control plane operations to create and manage your\n            "
           "Multi-Region Access Points:")
NEEDS = ('In addition, you must grant the <code class="code">s3:ListAllMyBuckets</code> permission to the user,\n'
         "        role, or other AWS Identity and Access Management (IAM) entity that makes a request to manage a "
         "Multi-Region Access Point. ")
OPERATIONS = (listing(ACCEPTED, *linked("AbortMultipartUpload", "GetObject"))
              + f'<div class="awsdocs-note-text"><p>{COPY}</p></div>'
              + listing(CONTROL, *linked("CreateMultiRegionAccessPoint"))
              + f"<p>{NEEDS}</p>"
              + policy("s3:DataAccessPointAccount", placeholder("444455556666")))


def pages(**changed: str) -> dict[str, str]:
    return {f.PERMISSIONS: changed.get("permissions", PERMISSIONS), f.REQUESTS: changed.get("requests", REQUESTS),
            f.OPERATIONS: changed.get("operations", OPERATIONS)}


def test_each_part_the_pages_give_is_copied_as_it_stands():
    built = f.build(pages().__getitem__)
    assert built["permit"] == [{"page": f.PERMISSIONS, "sentence": PERMIT.replace("\n        ", " "),
                                "policies": list(POLICIES)}]
    assert built["sameAccount"] == [{"page": f.PERMISSIONS, "sentence": SAME_ACCOUNT}]
    assert built["routed"] == [{"page": f.PERMISSIONS, "sentence": ROUTED}]
    assert built["blockPublicAccess"] == [{"page": f.PERMISSIONS, "sentence": BLOCK.replace("\n            ", " "),
                                           "settings": list(SETTINGS)}]
    assert [(row["things"], row["format"]) for row in built["formats"]] == [
        ("Multi-Region Access Point ARNs", "arn:aws:s3::{account-id}:accesspoint/{MultiRegionAccessPoint_alias}"),
        ("ARNs for objects that are accessed through a Multi-Region Access Point",
         "arn:aws:s3::{account_id}:accesspoint/{MultiRegionAccessPoint_alias}/object/{key}")]
    assert built["conditions"] == [
        {"page": f.PERMISSIONS, "operator": "StringEquals", "key": "s3:DataAccessPointArn",
         "value": "arn:aws:s3::{111122223333}:accesspoint/{example-multi-region-access-point}"},
        {"page": f.OPERATIONS, "operator": "StringEquals", "key": "s3:DataAccessPointAccount",
         "value": "{444455556666}"}]
    assert [row["operation"] for row in built["operations"]] == ["AbortMultipartUpload", "GetObject"]
    assert built["copy"] == [{"page": f.OPERATIONS, "sentence": COPY}]
    assert [row["operation"] for row in built["control"]] == ["CreateMultiRegionAccessPoint"]
    assert [(row["action"], row["what"]) for row in built["needs"]] == [
        ("s3:ListAllMyBuckets", "manage a Multi-Region Access Point")]


def test_the_copy_note_gives_its_claim_apart_from_who_makes_it():
    # botocore's CopyObject says it as "Amazon S3 supports [...]", the user guide as "Multi-Region Access Points
    # supports [...]".
    claims = {f.COPY_RE.fullmatch(sentence).group("claim") for sentence in (
        COPY, COPY.replace("Multi-Region Access Points supports", "Amazon S3 supports", 1))}
    assert claims == {COPY.split(" supports ", 1)[1]}


@pytest.mark.parametrize("changed, refusal", [
    ({"permissions": PERMISSIONS.replace("must permit the operation:", "must permit it.")}, "lists no policies"),
    ({"permissions": PERMISSIONS.replace("For same account requests", "For requests")}, "same-account"),
    ({"requests": REQUESTS.split("<p>ARNs for objects")[0]}, "gives 1 ARN formats"),
    ({"operations": OPERATIONS.replace(">GetObject<", ">Get objects<")}, "no operation's name"),
    ({"operations": OPERATIONS.replace("you must grant", "you grant")}, "needs granted"),
    ({"permissions": PERMISSIONS.split("<pre")[0]}, "MultiRegionAccessPointPermissions.html gives no example policy"),
    ({"operations": OPERATIONS.split("<pre")[0]}, "MrapOperations.html gives no example policy"),
])
def test_pages_no_longer_laid_out_as_read_are_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(pages(**changed).__getitem__)


def test_the_vendored_file_is_stale_when_the_pages_say_something_else(monkeypatch, tmp_path):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "s3-multi-region-access-points.json")
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages().__getitem__) == 0
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert not f.stale(vendored, f.fetch_all(pages().__getitem__))
    assert f.main(["--verify"], fetch=pages().__getitem__) == 0
    fewer = pages(operations=OPERATIONS.replace(linked("GetObject")[0], linked("PutObject")[0]))
    assert f.stale(vendored, f.fetch_all(fewer.__getitem__))
    assert f.main(["--verify"], fetch=fewer.__getitem__) == 1
