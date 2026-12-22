#!/usr/bin/env python3
"""Tests for fetch_s3_signing_condition_keys.py, on pages in the markup of AWS's guides."""
from __future__ import annotations

import json

import pytest

import fetch_s3_signing_condition_keys as f

AUTH_TYPE_ROW = ("Amazon S3 supports various methods of authentication. You can optionally use this condition key to "
                 "restrict incoming requests to use a specific authentication method. Valid values:<p>REST-HEADER</p>"
                 "<p>REST-QUERY-STRING</p><p>POST</p>")
AGE_ROW = ("The length of time, in milliseconds, that a signature is valid in an authenticated request. In Signature "
           "Version 4, the signing key is valid for up to seven days. Example value: 100")
VERSION_ROW = ("Identifies the version of AWS Signature that you want to support for authenticated requests. Valid "
               "values:<p><code>\"AWS\"</code> identifies Signature Version 2</p><p><code>\"AWS4-HMAC-SHA256\"</code> "
               "identifies Signature Version 4</p>")
CONTENT_ROW = ("You can use this condition key to disallow unsigned content in your bucket. When you use Signature "
               "Version 4, for requests that use the <code>Authorization</code> header, you add the "
               "<code>x-amz-content-sha256</code> header in the signature calculation and then set its value to the "
               "hash payload. Valid value: <code>UNSIGNED-PAYLOAD</code>")


def sigv4_page(**rows: str) -> str:
    rows = {"s3:authType": AUTH_TYPE_ROW, "s3:signatureAge": AGE_ROW, "s3:signatureversion": VERSION_ROW,
            "s3:x-amz-content-sha256": CONTENT_ROW, **rows}
    return ("<table><tr><th>Applicable keys</th><th>Description</th></tr>"
            + "".join(f"<tr><td><code>{key}</code></td><td>{row}</td></tr>" for key, row in rows.items() if row)
            + "</table>")


GUARDRAILS = ("<p>Presigned URLs use <a href=\"#query\">query string authentication</a>, and presigned POSTs use "
              "<a href=\"#post\">POST authentication</a>. REST-QUERY-STRING is the <code>s3:authType</code> value for "
              "query strings, and POST is the <code>s3:authType</code> value for POST.</p>"
              "<p>The policy uses <code>s3:authType</code> to allow only header-based authentication.</p>"
              "<pre>{\n  \"Condition\": {\n    \"StringNotEquals\": {\n      \"s3:authType\": \"REST-HEADER\"\n    }\n"
              "  }\n}</pre>"
              "<p><code>s3:signatureAge</code> limits the maximum age of <code>X-Amz-Date</code> in a signature only "
              "for presigned requests.</p>")
POLICY_KEYS = ("<p>You can use the <code>s3:TlsVersion</code> condition key to write IAM, virtual private cloud "
               "endpoint (VPCE), or bucket policies that restrict user or application access to Amazon S3 buckets "
               "based on the TLS version that's used by the client.</p>"
               "<p>The following example bucket policy denies <code>PutObject</code> requests by clients that have a "
               "TLS version earlier than 1.2, for example, 1.1 or 1.0.</p>"
               "<p>When a service makes a call on your behalf, certain network-specific authorization context is "
               "redacted, including <code>aws:SourceIp</code> and <code>aws:VpcSourceIp</code>.</p>")


AUTH_HEADER = ("<p>When signing your requests, you can use either AWS Signature Version 4 or AWS Signature "
               "Version 4A.\nThe key difference between the two is determined by how the signature is calculated. "
               "With\nAWS Signature Version 4A, the signature does not include Region-specific information and is "
               "calculated\nusing the <code class=\"code\">AWS4-ECDSA-P256-SHA256</code> algorithm.</p>"
               "<p>When you send a request, you must tell Amazon S3 which of the preceding options you have\n"
               "chosen in your signature calculation, by adding the\n<code class=\"code\">x-amz-content-sha256</code> "
               "header with one of the following\nvalues:</p>")


def pages(sigv4: str | None = None, guardrails: str = GUARDRAILS, policy_keys: str = POLICY_KEYS,
          auth_header: str = AUTH_HEADER):
    by_url = dict(zip(f.PAGES, (sigv4 or sigv4_page(), guardrails, policy_keys, auth_header)))
    return lambda url: by_url[url]


def facts(built: dict) -> dict[str, dict]:
    return {entry["key"]: {fact: value for fact, value in entry.items() if fact not in ("key", "sentences")}
            for entry in built["keys"]}


def test_each_key_takes_the_facts_its_sentences_give():
    assert facts(f.build(pages())) == {
        "s3:TlsVersion": {"valueFrom": "tlsVersion", "example": "1.2"},
        "s3:authType": {"valueFrom": "authenticationMethod", "values": {
            "authorizationHeader": "REST-HEADER", "postForm": "POST", "queryString": "REST-QUERY-STRING"}},
        "s3:signatureAge": {"valueFrom": "signatureAge", "unit": "milliseconds",
                            "methods": ["postForm", "queryString"]},
        "s3:signatureversion": {"valueFrom": "signatureVersion", "values": {"2": "AWS", "4": "AWS4-HMAC-SHA256"}},
        "s3:x-amz-content-sha256": {"valueFrom": "header", "header": "x-amz-content-sha256",
                                    "methods": ["authorizationHeader"],
                                    "signatureVersions": {"4": "AWS4-HMAC-SHA256", "4A": "AWS4-ECDSA-P256-SHA256"}}}


def test_the_header_key_cites_each_sentence_giving_it_a_signature_version():
    [content] = [entry for entry in f.build(pages())["keys"] if entry["key"] == "s3:x-amz-content-sha256"]
    assert [sentence["page"] for sentence in content["sentences"]] == [
        f.SIGV4_KEYS, f.AUTH_HEADER, f.SIGV4_KEYS, f.AUTH_HEADER, f.AUTH_HEADER]


def test_a_link_ending_before_a_mark_leaves_no_space_in_the_sentence():
    [auth_type] = [entry for entry in f.build(pages())["keys"] if entry["key"] == "s3:authType"]
    assert {"page": f.GUARDRAILS, "sentence": "REST-QUERY-STRING is the s3:authType value for query strings, and POST "
                                              "is the s3:authType value for POST."} in auth_type["sentences"]


def test_the_tls_key_is_redacted_on_a_services_call_only_where_the_page_names_it():
    assert "redactedOnServiceCalls" not in facts(f.build(pages()))["s3:TlsVersion"]
    named = POLICY_KEYS.replace("<code>aws:SourceIp</code> and",
                                "<code>aws:SourceIp</code>, <code>s3:TlsVersion</code>, and")
    assert facts(f.build(pages(policy_keys=named)))["s3:TlsVersion"]["redactedOnServiceCalls"] is True


@pytest.mark.parametrize("words, name", [("header-based", "authorizationHeader"),
                                         ("the Authorization header", "authorizationHeader"),
                                         ("query strings", "queryString"), ("POST", "postForm")])
def test_a_way_of_signing_is_named_by_the_words_of_the_pages(words, name):
    assert f.method(words, f.GUARDRAILS) == name


@pytest.mark.parametrize("words", ["a browser form", "POST or query string"])
def test_words_naming_no_way_of_signing_or_two_are_refused(words):
    with pytest.raises(ValueError, match="layout changed"):
        f.method(words, f.GUARDRAILS)


@pytest.mark.parametrize("changed", [
    # A row this fetcher cannot read.
    pages(sigv4=sigv4_page(**{"s3:authType": "Restricts the authentication method."})),
    # A value the table gives the key no row of valid values for.
    pages(guardrails=GUARDRAILS.replace("POST is the <code>s3:authType</code> value for POST",
                                        "FORM is the <code>s3:authType</code> value for POST")),
    # One way of signing given two values, or a valid value given to none.
    pages(guardrails=GUARDRAILS.replace("and POST is the <code>s3:authType</code> value for POST",
                                        "and REST-HEADER is the <code>s3:authType</code> value for query strings")),
    pages(guardrails=GUARDRAILS.replace("The policy uses <code>s3:authType</code> to allow only header-based "
                                        "authentication.", "The following policy is an example.")),
    # A policy naming no value of the key it allows.
    pages(guardrails=GUARDRAILS.replace("\"s3:authType\": \"REST-HEADER\"", "\"aws:SecureTransport\": \"true\"")),
    # No sentence saying how presigned requests are signed, or which the signature age is given for.
    pages(guardrails=GUARDRAILS.replace("Presigned URLs use", "Presigned URLs carry")),
    pages(guardrails=GUARDRAILS.replace("only for presigned requests", "for every request")),
    # The signature age sentence naming a key the table gives no age.
    pages(guardrails=GUARDRAILS.replace("<code>s3:signatureAge</code> limits", "<code>s3:signatureversion</code> "
                                                                               "limits")),
    # No key of the TLS version, or the TLS key a row of the table.
    pages(policy_keys=POLICY_KEYS.replace("based on the TLS version", "based on the protocol")),
    pages(sigv4=sigv4_page(**{"s3:TlsVersion": AGE_ROW})),
    # No table at all.
    pages(sigv4="<p>The keys moved.</p>"),
    # The Authorization header page naming no versions, another header, or a version no page gives an algorithm.
    pages(auth_header=AUTH_HEADER.replace("you can use either", "you can use")),
    pages(auth_header=AUTH_HEADER.replace("x-amz-content-sha256", "x-amz-checksum-sha256")),
    pages(auth_header=AUTH_HEADER.replace("With\nAWS Signature Version 4A", "With\nAWS Signature Version 4B")),
    pages(auth_header=AUTH_HEADER.replace("Version 4 or AWS", "Version 2B or AWS")),
])
def test_a_page_this_fetcher_cannot_read_is_refused_as_changed(changed):
    with pytest.raises(ValueError, match="layout changed"):
        f.build(changed)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, sigv4_page(), GUARDRAILS, POLICY_KEYS, AUTH_HEADER)
    assert f.stale(vendored, sigv4_page(**{"s3:signatureAge": AGE_ROW.replace("milliseconds", "seconds")}),
                   GUARDRAILS, POLICY_KEYS, AUTH_HEADER)


def test_the_vendored_file_has_a_problem_once_the_pages_say_something_else(monkeypatch, tmp_path):
    output = tmp_path / "s3-signing-condition-keys.json"
    output.write_text(json.dumps(f.build(pages())), encoding="utf-8")
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    assert f.problems([sigv4_page(), GUARDRAILS, POLICY_KEYS, AUTH_HEADER]) == []
    [problem] = f.problems([sigv4_page(**{"s3:signatureAge": AGE_ROW.replace("milliseconds", "seconds")}),
                            GUARDRAILS, POLICY_KEYS, AUTH_HEADER])
    assert "no longer says what AWS's pages do" in problem


def test_main_writes_and_verifies_the_file(monkeypatch, tmp_path, capsys):
    output = tmp_path / "s3-signing-condition-keys.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages()) == 0
    assert facts(json.loads(output.read_text(encoding="utf-8")))["s3:authType"]["values"]["postForm"] == "POST"
    assert f.main(["--verify"], fetch=pages()) == 0

    def unreachable(url):
        raise OSError("offline")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read AWS's pages (offline)" in capsys.readouterr().err


def test_the_vendored_file_gives_the_five_keys_with_the_sentences_of_each_page():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert facts(vendored) == facts(f.build(pages()))
    assert vendored["_source"]["pages"] == list(f.PAGES)
    assert {sentence["page"] for entry in vendored["keys"] for sentence in entry["sentences"]} == set(f.PAGES)
