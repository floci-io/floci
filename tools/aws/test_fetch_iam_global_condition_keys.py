#!/usr/bin/env python3
"""Tests for fetch_iam_global_condition_keys.py, on pages in the IAM user guide's markup."""
from __future__ import annotations

import pytest

import fetch_iam_global_condition_keys as f


def entry(key: str, anchor: str, *paragraphs: str, availability: str, data_type: str = "String") -> str:
    """A key entry as the global condition keys page lays one out."""
    return (f'<h3 id="condition-keys-{anchor}">{key}</h3>' + "".join(f"<p>{p}</p>" for p in paragraphs)
            + '<div class="itemizedlist"><ul class="itemizedlist">'
            + f'<li class="listitem"><p><b>Availability</b> – {availability}</p></li>'
            + f'<li class="listitem"><p><b>Data type</b> – <a href="x">{data_type}</a></p></li>'
            + '<li class="listitem"><p><b>Value type</b> – Single-valued</p></li></ul></div>')


KEYS = ('<html><body><h2 id="condition-keys-principal-properties">Properties of the principal</h2>'
        + entry("aws:PrincipalAccount", "principalaccount",
                "Use this key to compare the account. For anonymous requests, the request context returns anonymous.",
                availability="This key is included in the request context for all requests, including anonymous "
                             "requests.")
        + entry("aws:PrincipalArn", "principalarn", "Use this key to compare the ARN.",
                availability="This key is included in the request context for all signed requests. Anonymous "
                             "requests do not include this key.", data_type="ARN")
        + '<h2 id="condition-keys-network-properties">Properties of the network</h2>'
        + entry("aws:SourceIp", "sourceip",
                "Use this key to compare the requester's IP address with the IP address that you specify in the "
                "policy.",
                "When AWS services make calls to other AWS services on your behalf (service-to-service calls), "
                "certain network-specific authorization context is redacted.",
                availability="This key is included in the request context, except when the requester uses a VPC "
                             "endpoint to make the request.", data_type="IP address")
        + entry("aws:ViaAWSService", "viaawsservice", "Use this key to check whether an AWS service makes a request.",
                "The request context key returns true when a service uses forward access sessions to make a request "
                "on behalf of the original IAM principal. The request context key also returns false when the "
                "principal makes the call directly.",
                availability="This key is always included in the request context.", data_type="Boolean")
        + '<h2 id="condition-keys-request-properties">Properties of the request</h2>'
        + entry("aws:RequestedRegion", "requestedregion",
                "Use this key to compare the AWS Region that was called in the request with the Region that you "
                "specify in the policy.", availability="This key is always included in the request context.")
        + entry("aws:SecureTransport", "securetransport",
                "Use this key to check whether the request was sent using TLS. The request context returns true or "
                "false.", availability="This key is always included in the request context.", data_type="Boolean")
        + entry("aws:referer", "referer", "The aws:referer request context value is provided by the caller in an "
                "HTTP header. The Referer header is included in a web browser request when you select a link.",
                availability="This key is included in the request context only if the request was invoked by "
                             "linking from a web page URL in the browser.")
        + entry("aws:UserAgent", "useragent", "Use this key to compare the requester's client application.",
                availability="This key is always included in the request context.")
        + '<div class="awsdocs-note-text"><p>Since the <code class="code">aws:UserAgent</code> value is provided by '
          'the caller in an HTTP header, unauthorized parties can provide any value.</p></div>'
        + '<h2 id="condition-keys-other">Other cross-service condition keys</h2><p>AWS STS supports more.</p>'
        + "</body></html>")
VARIABLES = ('<html><body><h3 id="principaltable">Principal key values</h3><table>'
             '<tr><th>Principal</th><th>aws:username</th><th>aws:userid</th><th>aws:PrincipalType</th></tr>'
             '<tr><td>IAM user</td><td>IAM-user-name</td><td>unique ID</td><td>User</td></tr>'
             '<tr><td>Anonymous caller (Amazon SQS, Amazon SNS, and Amazon S3 only)</td><td>(not present)</td>'
             '<td>anonymous</td><td>Anonymous</td></tr></table></body></html>')


NOTES = ('<html><body><h3>2.1.0</h3><p>Action required: User-Agent header change</p>'
         '<p>This release changes the driver <code class="code">User-Agent</code> header for Athena, AWS Glue, Amazon '
         'S3, and supported identity provider requests.</p>'
         '<p>If you match the driver\'s <code class="code">User-Agent</code> in IAM\n <code class="code">aws:UserAgent'
         '</code> policy conditions, log filters, or identity provider sign-on rules, update the pattern to <code '
         'class="code">*lib/AmazonAthenaODBC#*</code>. This pattern does not match Windows Integrated Authentication '
         'requests.</p></body></html>')
S3_ENDPOINTS = ('<html><body><h2>Path-style requests</h2><p>For all other Regions, the path-style syntax requires '
                'that you use the Region-specific endpoint when attempting to access a bucket. If you try to access a '
                'bucket with the legacy global endpoint or another endpoint that is different than the one for the '
                'Region where the bucket resides, you receive an HTTP response code 301 Permanent Redirect error and '
                'a message that indicates the correct URI for your resource.</p></body></html>')
S3_PAGE = f.RESOURCE_REGION_PAGES["s3"][0]


def fetcher(keys: str = KEYS, variables: str = VARIABLES, notes: str = NOTES, s3: str = S3_ENDPOINTS):
    pages = {f.GLOBAL_KEYS_PAGE: keys, f.VARIABLES_PAGE: variables, f.HEADER_KEYS_PAGE: notes, S3_PAGE: s3}
    return lambda url: pages[url]


def test_every_entry_is_copied_with_the_sentence_stating_each_fact():
    built = f.build(fetcher())
    keys = built["keys"]
    assert list(keys) == ["aws:PrincipalAccount", "aws:PrincipalArn", "aws:SourceIp", "aws:ViaAWSService",
                          "aws:RequestedRegion", "aws:SecureTransport", "aws:referer", "aws:UserAgent"]
    assert keys["aws:PrincipalAccount"]["section"] == "Properties of the principal"
    assert keys["aws:PrincipalAccount"]["anonymous"]["included"] is True
    assert keys["aws:PrincipalAccount"]["anonymousValue"] == {
        "value": "anonymous", "sentence": "For anonymous requests, the request context returns anonymous."}
    assert keys["aws:PrincipalArn"]["anonymous"] == {
        "included": False, "sentence": "Anonymous requests do not include this key."}
    assert keys["aws:PrincipalArn"]["dataType"] == "ARN"
    assert "redactedOnServiceCalls" in keys["aws:SourceIp"]
    assert keys["aws:referer"]["fromHeader"]["header"] == "Referer"
    assert keys["aws:UserAgent"]["always"] == "This key is always included in the request context."
    assert "header" not in keys["aws:UserAgent"]["fromHeader"]


def test_the_sentence_giving_what_a_key_takes_its_value_from_is_copied():
    keys = f.build(fetcher())["keys"]
    assert keys["aws:SourceIp"]["requesterAddress"].startswith("Use this key to compare the requester's IP address")
    assert keys["aws:SecureTransport"]["sentOverTls"] == "Use this key to check whether the request was sent using TLS."
    assert keys["aws:RequestedRegion"]["regionCalled"].startswith("Use this key to compare the AWS Region that was")
    assert keys["aws:ViaAWSService"]["forwardedCallValue"]["value"] == "true"
    assert keys["aws:ViaAWSService"]["directCallValue"] == {
        "value": "false",
        "sentence": "The request context key also returns false when the principal makes the call directly."}
    assert not {"requesterAddress", "sentOverTls", "regionCalled"} & set(keys["aws:ViaAWSService"])


def test_the_release_notes_header_and_the_s3_region_sentence_are_copied():
    built = f.build(fetcher())
    assert built["headerKeys"] == [{
        "key": "aws:UserAgent", "header": "User-Agent",
        "sentence": "If you match the driver's User-Agent in IAM aws:UserAgent policy conditions, log filters, or "
                    "identity provider sign-on rules, update the pattern to *lib/AmazonAthenaODBC#*.",
        "headerSentence": "This release changes the driver User-Agent header for Athena, AWS Glue, Amazon S3, and "
                          "supported identity provider requests."}]
    assert built["calledInResourceRegion"]["s3"]["page"] == S3_PAGE
    assert "different than the one for the Region where the bucket resides" in (
        built["calledInResourceRegion"]["s3"]["sentence"])
    assert S3_PAGE in built["_source"]["pages"] and f.HEADER_KEYS_PAGE in built["_source"]["pages"]


def test_the_principal_key_values_table_is_copied_with_the_anonymous_callers_row():
    values = f.build(fetcher())["principalValues"]
    assert values["rows"][0] == {"principal": "IAM user", "values": {
        "aws:username": "IAM-user-name", "aws:userid": "unique ID", "aws:PrincipalType": "User"}}
    assert values["anonymousCaller"]["values"] == {
        "aws:username": "(not present)", "aws:userid": "anonymous", "aws:PrincipalType": "Anonymous"}


@pytest.mark.parametrize("keys, variables, message", [
    ("<html><body><p>No keys.</p></body></html>", VARIABLES, "gives no key entry"),
    (KEYS.replace("always included", "usually included"), VARIABLES, "was reworded"),
    (KEYS, VARIABLES.replace('id="principaltable"', 'id="other"'), "no principal key values table"),
    (KEYS, VARIABLES.replace("Anonymous caller", "Unsigned caller"), "no one row"),
    (KEYS.replace("requester's IP address", "caller's address"), VARIABLES, "requester's IP address"),
    (KEYS.replace("sent using TLS", "sent over TLS"), VARIABLES, "sent using TLS"),
    (KEYS.replace("Region that was called", "Region called"), VARIABLES, "Region that was called"),
    (KEYS.replace("when the principal makes the call directly", "otherwise"), VARIABLES, "makes the call"),
    (KEYS.replace("uses forward access sessions", "forwards"), VARIABLES, "forward access"),
])
def test_a_changed_page_is_refused(keys, variables, message):
    with pytest.raises(ValueError, match=message):
        f.build(fetcher(keys, variables))


@pytest.mark.parametrize("notes, s3, message", [
    (NOTES.replace("policy conditions", "conditions"), S3_ENDPOINTS, "no longer names the header"),
    (NOTES.replace("User-Agent</code> header", "User-Agent</code> string"), S3_ENDPOINTS,
     "no longer calls that a header"),
    (NOTES, S3_ENDPOINTS.replace("301 Permanent Redirect", "307 Temporary Redirect"), "no longer says"),
])
def test_a_changed_release_note_or_service_page_is_refused(notes, s3, message):
    with pytest.raises(ValueError, match=message):
        f.build(fetcher(notes=notes, s3=s3))


def test_verify_finds_a_page_that_changed_but_not_a_new_date():
    vendored = f.build(fetcher())
    rebuilt = f.build(fetcher())
    rebuilt["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, rebuilt)
    changed = f.build(fetcher(KEYS.replace("including anonymous requests", "except anonymous requests")))
    assert f.stale(vendored, changed)
