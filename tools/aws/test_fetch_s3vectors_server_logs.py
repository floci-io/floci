#!/usr/bin/env python3
"""Tests for fetch_s3vectors_server_logs.py, on a page in the S3 User Guide's markup."""
from __future__ import annotations

import pytest

import fetch_s3vectors_server_logs as f

NEEDED = ('<ul class="itemizedlist"><li class="listitem">\n<p>On the vector bucket, you need <code class="code">'
          's3vectors:PutVectorBucketLogging</code>\n to turn logging on or off, and <code class="code">'
          's3vectors:GetVectorBucketLogging</code> to view the logging configuration.</p></li><li class="listitem">'
          '<p>On the destination bucket, you need <code class="code">s3:ListBucket</code>, and <code class="code">'
          's3:GetBucketLocation</code>. S3 Vectors uses these permissions to check it.</p></li>'
          '<li class="listitem"><p>If you use the Amazon S3 console to turn on logging, you also need <code>'
          's3:PutBucketPolicy</code> on the destination bucket.</p></li>'
          '<li class="listitem"><p>The destination bucket must not have Requester Pays enabled.</p></li></ul>')
POLICY = ('<p>Set <code>Resource</code> to the bucket.</p><pre class="programlisting"><code class="json">{"Statement": '
          '[{"Effect": "Allow", "Principal": {"Service": "logging.s3.amazonaws.com"}, "Action": "s3:PutObject", '
          '"Resource": "arn:aws:s3:::<code class="replaceable">amzn-s3-demo-bucket</code>/*"}]}</code></pre>')


def build(*parts: str) -> dict:
    page = f'<div id="main-col-body">{"".join(parts)}</div><div class="prev-next"></div>'
    return f.build({f.PAGE: page}.__getitem__)


def test_what_each_bucket_needs_and_the_statement_of_the_delivery_service_are_kept():
    built = build(NEEDED, POLICY)
    assert [(each["bucket"], each["actions"]) for each in built["permissions"]] == [
        ("vector", ["s3vectors:PutVectorBucketLogging", "s3vectors:GetVectorBucketLogging"]),
        ("destination", ["s3:ListBucket", "s3:GetBucketLocation"]), ("destination", ["s3:PutBucketPolicy"])]
    assert built["permissions"][0]["sentence"].startswith(
        "On the vector bucket, you need s3vectors:PutVectorBucketLogging to turn logging on or off, and")
    assert built["policies"] == [{"sentence": "Set Resource to the bucket.", "service": "logging.s3.amazonaws.com",
                                  "action": "s3:PutObject"}]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_s3vectors_server_logs.py"


@pytest.mark.parametrize("parts, message", [((POLICY,), "does not say which permissions"),
                                            ((NEEDED,), "s3-vectors-server-logs.html gives no policy")])
def test_a_page_missing_either_is_refused(parts, message):
    with pytest.raises(ValueError, match=message):
        build(*parts)


def test_a_reworded_page_makes_the_vendored_file_stale():
    vendored = build(NEEDED, POLICY)
    page = f'<div id="main-col-body">{NEEDED}{POLICY}</div>'
    assert not f.stale(vendored, page)
    assert f.stale(vendored, page.replace("s3:GetBucketLocation", "s3:GetBucketAcl"))
