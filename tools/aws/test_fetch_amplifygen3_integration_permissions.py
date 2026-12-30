"""Tests for fetch_amplifygen3_integration_permissions.py."""
import json

import pytest

import fetch_amplifygen3_integration_permissions as f


def code(text: str) -> str:
    return f'<code class="code">{text}</code>'


BUCKET = (f"<h2>Permissions</h2> <p>The integration grants your app {code('s3:GetObject')}, {code('s3:PutObject')}, and "
          f"{code('s3:ListBucket')} on the bucket and the objects in it.</p> <h2>Create</h2> <ul><li> <p>Run "
          f"{code('s3:CreateBucket')}.</p></li></ul>")
CLUSTER = (f"<p>The integration grants your app {code('dsql:DbConnectAdmin')} on the cluster when it connects as "
           f"{code('admin')}, or {code('dsql:DbConnect')} when it connects as another database user.</p>")
MODEL = (f"<p>The integration grants your app the following permissions:</p> <ul><li> <p>{code('bedrock:InvokeModel')} "
         f"on the pinned model.</p> </li><li> <p>{code('bedrock:GetFoundationModel')}, and "
         f"{code('bedrock:ListInferenceProfiles')} on all resources, so that your app can look up models.</p> </li></ul>")


def pages(**given: str) -> dict[str, str]:
    contents = {"contents": [{"href": f"{name}.html"} for name in given]}
    return {f.CONTENTS: json.dumps(contents), **{f"{f.GUIDE}{name}.html": page for name, page in given.items()}}


def test_each_run_of_actions_is_copied_with_what_it_is_for():
    built = f.build(pages(s3=BUCKET, dsql=CLUSTER, bedrock=MODEL, other="<p>Nothing.</p>").__getitem__)
    assert built["integrations"] == [
        {"page": f"{f.GUIDE}bedrock.html", "service": "bedrock", "grants": [
            {"actions": ["bedrock:InvokeModel"], "on": "on the pinned model"},
            {"actions": ["bedrock:GetFoundationModel", "bedrock:ListInferenceProfiles"],
             "on": "on all resources, so that your app can look up models", "anywhere": True}]},
        {"page": f"{f.GUIDE}dsql.html", "service": "dsql", "grants": [
            {"actions": ["dsql:DbConnectAdmin"], "on": "on the cluster when it connects as admin", "user": "admin"},
            {"actions": ["dsql:DbConnect"], "on": "when it connects as another database user", "otherUser": True}]},
        {"page": f"{f.GUIDE}s3.html", "service": "s3", "grants": [
            {"actions": ["s3:GetObject", "s3:PutObject", "s3:ListBucket"],
             "on": "on the bucket and the objects in it"}]}]


@pytest.mark.parametrize("page, message", [
    ("<p>The integration grants your app access to the bucket.</p>", "without an action"),
    ("<div>The integration grants your app s3:GetObject.</div>", "a layout this script does not read"),
    (BUCKET.replace("s3:PutObject", "sqs:SendMessage"), "several services"),
    ("<p>Nothing.</p>", "no page of")])
def test_a_reworded_page_is_refused(page, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(page=page).__getitem__)


def test_a_changed_grant_makes_the_file_stale():
    read = pages(s3=BUCKET)
    assert f.fetch_all(read.__getitem__) == read
    built = f.build(read.__getitem__)
    assert not f.stale(built, read)
    assert f.stale(built, pages(s3=BUCKET.replace("s3:PutObject", "s3:DeleteObject")))
