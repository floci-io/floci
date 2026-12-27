#!/usr/bin/env python3
"""Tests for fetch_s3_object_lambda.py, on pages in the Service Authorization Reference's and S3 user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_s3_object_lambda as f

PREFIX = ('<p>Amazon S3 Object Lambda (service prefix: <code class="code">s3-object-lambda</code>) provides the '
          'following</p>')
HEADER = ("<thead><tr><th>Actions</th><th>Description</th><th>Resource types (*required)</th><th>Condition keys</th>"
          "<th>Access level</th></tr></thead>")
USE = ('<p>Making requests through Amazon S3 Object Lambda Access Points works the same as making requests through '
       'other\naccess points. For more information about how to make requests through an access point, see its '
       'guide.</p>')


SECURITY = ("<h2>Access points security</h2><p>S3 Object Lambda uses two access points. When you make a request to an\n"
            "Object Lambda Access Point, S3 either invokes Lambda on your behalf, or it delegates the request to the\n"
            "supporting access point, depending upon the S3 Object Lambda configuration. When Lambda is invoked for a "
            "request S3 generates a presigned URL.</p><p>S3 Object Lambda does not allow anonymous access. When "
            "invoking requests through an Object Lambda Access Point, you\nmust have the <code>lambda:InvokeFunction"
            "</code> permission for the configured Lambda function. Similarly, when invoking other API operations "
            "through an Object Lambda Access Point, you must have the required <code>s3:*</code> permissions.</p>"
            "<p>Without these permissions, requests to invoke Lambda or delegate to S3 will fail with HTTP 403 "
            "(Forbidden) errors.</p>")
INVOKE = {"Sid": "AllowLambdaInvocation", "Action": ["lambda:InvokeFunction"], "Effect": "Allow",
          "Resource": "arn:aws:lambda:us-east-1:111122223333:function:MyObjectLambdaFunction:1",
          "Condition": {"ForAnyValue:StringEquals": {"aws:CalledVia": ["s3-object-lambda.amazonaws.com"]}}}
OWN = {"Sid": "AllowObjectLambdaAccess", "Action": ["s3-object-lambda:Get*"], "Effect": "Allow",
       "Resource": "arn:aws:s3-object-lambda:us-east-1:111122223333:accesspoint/my-object-lambda-ap"}


def policy(*statements: dict) -> str:
    return ('<pre class="programlisting"><code class="json">'
            + json.dumps({"Version": "2012-10-17", "Statement": list(statements)}).replace('"', "&quot;")
            + "</code></pre>")


POLICIES = '<pre class="programlisting">{ "Statement": [ ...</pre>' + policy(INVOKE, OWN)


def row(action: str, url: str) -> str:
    return (f'<tr><td rowspan="1" tabindex="-1"><p><span id="list_s3-object-lambda-action-{action}"></span>'
            f'<a href="{url}">{action}</a></p></td><td><p>Grants permission</p></td>'
            f'<td><p><a href="#r">objectlambdaaccesspoint*</a></p></td><td></td><td>Read</td></tr>')


REPLICATION = "https://docs.aws.amazon.com/AmazonS3/latest/dev/setting-repl-config-perm-overview.html"
REFERENCE = PREFIX + '<table id="d0e1">' + HEADER + "".join((
    row("GetObject", f.API + "API_GetObject.html"),
    row("WriteGetObjectResponse", f.API + "API_WriteGetObjectResponse.html"),
    row("GetObjectVersionTagging", REPLICATION),
)) + "</table>"


def pages(**changed: str) -> dict[str, str]:
    return {f.REFERENCE: changed.get("reference", REFERENCE), f.USE: changed.get("use", USE),
            f.SECURITY: changed.get("security", SECURITY), f.POLICIES: changed.get("policies", POLICIES)}


def test_each_action_is_copied_with_its_link_and_the_sentence_as_it_stands():
    built = f.build(pages().__getitem__)
    assert built["through"] == [{"page": f.USE, "sentence": f.THROUGH}]
    assert built["links"] == {"s3-object-lambda:GetObject": f.API + "API_GetObject.html",
                              "s3-object-lambda:WriteGetObjectResponse": f.API + "API_WriteGetObjectResponse.html"}
    assert built["unlinked"] == {"s3-object-lambda:GetObjectVersionTagging": REPLICATION}


def test_the_security_sentences_and_each_statement_conditioned_on_called_via_are_copied():
    built = f.build(pages().__getitem__)
    assert built["delegation"] == [{"page": f.SECURITY, "sentence": sentence} for sentence in f.DELEGATION]
    # The statement on the Object Lambda access point itself names no aws:CalledVia, and a fragment is no policy.
    assert built["calledVia"] == [{"page": f.POLICIES, "actions": ["lambda:InvokeFunction"],
                                   "resource": INVOKE["Resource"], "calledVia": ["s3-object-lambda.amazonaws.com"]}]


@pytest.mark.parametrize("changed, refusal", [
    ({"use": "<p>Making requests through Object Lambda Access Points needs a policy.</p>"},
     "no longer says a request through an Object Lambda access point works as one through other access points"),
    ({"reference": REFERENCE.replace(f.API, "https://docs.aws.amazon.com/other/")},
     "links no action to the S3 API reference"),
    ({"reference": REFERENCE.replace(">GetObject</a>", ">GetObjects</a>")}, "links GetObject as 'GetObjects'"),
    ({"security": SECURITY.replace("delegates the request", "forwards the request")}, "olap-security.html no longer "
                                                                                       "says"),
    ({"policies": policy(OWN)}, "gives no example statement conditioned on aws:CalledVia"),
    ({"policies": policy(dict(INVOKE, Effect="Deny"))}, "conditions a statement on aws:CalledVia that allows no one "
                                                        "resource"),
])
def test_a_page_saying_none_of_it_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(pages(**changed).__getitem__)


def test_the_file_is_stale_once_a_page_says_otherwise():
    vendored = f.build(pages().__getitem__)
    assert not f.stale(vendored, pages())
    assert f.stale(vendored, pages(reference=REFERENCE.replace("API_GetObject.html", "API_HeadObject.html")))


def test_the_vendored_file_links_the_namespace_actions_to_the_s3_api_reference():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["through"][0]["sentence"] == f.THROUGH
    assert vendored["links"]["s3-object-lambda:WriteGetObjectResponse"] == f.API + "API_WriteGetObjectResponse.html"
    assert all(action.startswith("s3-object-lambda:") for action in vendored["links"])
    assert {service for statement in vendored["calledVia"] for service in statement["calledVia"]} \
        == {"s3-object-lambda.amazonaws.com"}
