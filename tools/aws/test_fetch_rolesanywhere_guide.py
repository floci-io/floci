#!/usr/bin/env python3
"""Tests for fetch_rolesanywhere_guide.py, on pages in the IAM Roles Anywhere User Guide's markup and OpenSSL's
source."""
from __future__ import annotations

import json

import pytest

import fetch_rolesanywhere_guide as f

TRUST = f.GUIDE + "trust-model.html"
MAPPING = f.GUIDE + "attribute-mapping.html"
SESSION = f.GUIDE + "authentication-create-session.html"
TIP = f.GUIDE + "trusted-identity-propagation.html"


def _list(lead: str, *items: str) -> str:
    return (f"<p>{lead}</p><div class=\"itemizedlist\"><ul class=\"itemizedlist\">"
            + "".join(f"<li class=\"listitem\"><p>{item}</p></li>" for item in items) + "</ul></div>")


TRUST_PAGE = (
    '<h2 id="role-trusts">Role trusts</h2>'
    + _list("To use an IAM role with IAM Roles Anywhere, you must create a trust relationship with the IAM Roles "
            "Anywhere service principal rolesanywhere.amazonaws.com. To create the trust relationship, you create a "
            "trust policy, a JSON policy document. The policy must grant the permissions:",
            '<code class="code">sts:AssumeRole</code>', '<code class="code">sts:SetSourceIdentity</code>',
            '<code class="code">sts:TagSession</code>')
    + '<h2 id="trust-policy">Trust policy</h2>'
    "<p>Sessions issued by IAM Roles Anywhere have the source identity set to the common name(s) (CN) of the "
    "subject(s) you use in end-entity certificate(s) authenticating to the target role. IAM Roles Anywhere extracts "
    "values from the subject, issuer, and Subject Alternative Name (SAN) fields of the authenticating certificate and "
    "makes them available for policy evaluation via the sourceIdentity and principal tags. The sts:SourceIdentity key "
    "is present in the request when IAM Roles Anywhere initially sets the source identity while assuming a role.</p>"
    "<p>These values need to match the pattern defined in STS session tags. The service ignores values that do not "
    "match this pattern. You cannot use these values in policy conditions.</p>"
    "<p>X.509v3 certificates may include an extension to define additional identities. IAM Roles Anywhere will map "
    "the first value of the following types: DNS Names, Directory Name (DN), and URI Names. The resulting tags will be "
    "prefixed with x509SAN, with a corresponding type code. The type code will be one of DNS, URI, or Name. For values "
    "of type DN, the individual RDNs will be parsed, as with Subject and Issuer.</p>"
    "<pre>Certificate:\n  Subject: CN=Alice\n  X509v3 extensions:\n    X509v3 Subject Alternative Name:\n"
    "        DNS:example.com,\n        URI:spiffe://example.com/workload/alice,\n        DirName:/CN=Alice\n"
    "  # remainder omitted...</pre>"
    "<p>For the above certificate, the session principal tags and the SAN fields will look like the following:</p>"
    '<pre>"aws:PrincipalTag/x509Subject/CN": "Alice",\n"aws:PrincipalTag/x509Issuer/C": "US",\n'
    '"aws:PrincipalTag/x509SAN/DNS": "example.com",\n'
    '"aws:PrincipalTag/x509SAN/URI": "spiffe://example.com/workload/alice",\n'
    '"aws:PrincipalTag/x509SAN/Name/CN": "Alice"\n// Additional principal tags may be available...</pre>'
    "<p>Because principal tags do not support multiple values, IAM Roles Anywhere combines multiple values into a "
    "single string, separating them with forward slashes (/) in the order they appear in the certificate.</p>"
    "<p>For example, consider a certificate with these Subject values:</p>"
    "<pre>CN=alice, OU=Security, OU=Engineering, OU=Research</pre>"
    "<p>IAM Roles Anywhere creates the following principal tag:</p>"
    '<pre>"aws:PrincipalTag/x509Subject/OU": "Security/Engineering/Research"</pre>'
    '<h2 id="source-identity-rules">Source identity rules</h2>'
    + _list("We define a source identity prefix as follows:",
            '"CN=": the common name of the subject in the certificate is set and less than or equal to 61 characters.',
            '"ID=": the common name of the subject in the certificate is not set. This value is left-padded with zero '
            'to be even in length.',
            '"" (empty string): the common name of the subject in the certificate is set and has a length from 62 to '
            '256 characters.')
    + "<p>IAM Roles Anywhere does not support subject common names longer than 256 characters, and the CreateSession "
      "request fails.</p>"
    + _list("Hex encoding example:", "Decimal serial number 291 converts to hex 123, which becomes ID=0123",
            "Decimal serial number 17767 converts to hex 4567, which becomes ID=4567"))
MAPPING_PAGE = (
    '<h2 id="attribute-mapping-default">Default mapping behavior</h2>'
    + _list("The following attributes are mapped by default when you create a profile. The default mapping rules are "
            "as follows:",
            "x509Subject: maps all supported Relative Distinguished Names (RDNs) from an authenticating certificate's "
            "Subject into distinct PrincipalTag elements in the session.",
            "x509Issuer: maps all supported Relative Distinguished Names (RDNs) from an authenticating certificate's "
            "Issuer into distinct PrincipalTag elements in the session.",
            "x509SAN (Subject Alternative Name): maps the first value of the following types: DNS Name, Directory "
            "Name (DN), and URI Names.")
    + "<p>Default mapping rules in a JSON format:</p>"
    '<pre>"attributeMappings": [{"mappingRules": [{"specifier": "*"}], "certificateField": "x509Issuer"}, '
    '{"mappingRules": [{"specifier": "DNS"}, {"specifier": "URI"}, {"specifier": "Name/*"}], '
    '"certificateField": "x509SAN"}, {"mappingRules": [{"specifier": "*"}], "certificateField": "x509Subject"}]</pre>')
SESSION_PAGE = (
    '<h2 id="credentials-object">Credentials Object</h2>'
    "<p>From this, finalDurationSeconds is determined by the following: finalDurationSeconds = "
    "min(profileDurationSeconds, createSessionDurationSeconds), where finalDurationSeconds is the value for "
    "durationSeconds that will be sent in the AssumeRole request to assume the target role.</p>"
    '<h2 id="create-session-and-assume-role">The relationship between CreateSession and AssumeRole</h2>'
    "<p>The roleSessionName option in the CreateSession request allows you to customize the identifier of a role "
    "session. The provided value will be passed into the AssumeRole request during the CreateSession process and will "
    "be incorporated into the ARN and ID of the assumed role user.</p>")
TIP_PAGE = (
    '<h2 id="trusted-identity-propagation-keys">Condition keys</h2>'
    "<p>The following table lists the condition keys that trusted identity propagation adds to sessions.</p>"
    "<table><thead><tr><th>Key</th><th>Value</th></tr></thead>"
    "<tr><td>aws:OriginIdentity/Subject</td><td>The end-user or workload identifier: the value of the certificate "
    "field that the profile uses as its TIP Subject. For more information, see TIP Subject.</td></tr>"
    "<tr><td>aws:OriginIdentity/SubjectType</td><td>user or workload, as declared on the profile. If the profile "
    "doesn't declare a subject type, sessions don't have this key.</td></tr>"
    "<tr><td>aws:OriginIdentity/Issuer</td><td>The SHA-384 hash of the certificate authority (CA) certificate in the "
    "trust anchor that the certificate chain validated to. The hash is of the DER-encoded certificate, in lowercase "
    "hexadecimal.</td></tr>"
    "<tr><td>aws:OriginIdentity/FederatedProviderArn</td><td>The Amazon Resource Name (ARN) of the trust anchor that "
    "authenticated the certificate.</td></tr></table>"
    '<h2 id="trusted-identity-propagation-tip-subject">TIP Subject</h2>'
    + _list("The trusted identity propagation Subject (TIP Subject) is the value of aws:OriginIdentity/Subject. It "
            "comes from one certificate field, the TIP Subject source, which you choose for the profile:",
            "x509Subject/CN (default) \u2013 The common name (CN) in the certificate's Subject.",
            "x509SAN/URI \u2013 The first URI in the certificate's Subject Alternative Name (SAN) extension.")
    + _list("The default attribute mappings include both rules: * for x509Subject and URI for x509SAN. When trusted "
            "identity propagation is on for a profile, IAM Roles Anywhere doesn't issue a session in the following "
            "cases:",
            "The profile has no mapping rule for the TIP Subject source.",
            "The certificate doesn't have a TIP Subject.",
            "The TIP Subject is longer than 256 characters, or has characters other than letters, numbers, spaces, "
            "and _ . : / = + - @."))
PAGES = {TRUST: TRUST_PAGE, MAPPING: MAPPING_PAGE, SESSION: SESSION_PAGE, TIP: TIP_PAGE}
PRINTING = """int GENERAL_NAME_print(BIO *out, GENERAL_NAME *gen)
{
    switch (gen->type) {
    case GEN_EMAIL:
        BIO_printf(out, "email:");
        break;
    case GEN_DNS:
        BIO_printf(out, "DNS:");
        break;
    case GEN_URI:
        BIO_printf(out, "URI:");
        break;
    case GEN_DIRNAME:
        BIO_printf(out, "DirName:");
        break;
    }
    return 1;
}
"""
TYPES = "#define GEN_EMAIL 1\n#define GEN_DNS 2\n#define GEN_DIRNAME 4\n#define GEN_URI 6\n"


def test_the_session_is_what_the_guide_says_of_it():
    built = f.build(PAGES, (PRINTING, TYPES))

    assert built["principal"] == "rolesanywhere.amazonaws.com"
    assert built["trustActions"] == ["sts:AssumeRole", "sts:SetSourceIdentity", "sts:TagSession"]
    assert built["assume"] == {"action": "sts:AssumeRole", "passed": ["roleSessionName", "durationSeconds"]}
    assert built["sourceIdentity"] == {
        "key": "sts:SourceIdentity", "refusedAbove": 256, "separator": "/",
        "rules": [{"prefix": "CN=", "maxLength": 61, "rdn": "CN"},
                  {"prefix": "ID=", "serialNumber": {"radix": 16, "pad": "0", "padMultiple": 2}},
                  {"prefix": "", "minLength": 62, "maxLength": 256, "rdn": "CN"}]}
    assert [mapping["certificateField"] for mapping in built["attributeMappings"]] == [
        "x509Issuer", "x509SAN", "x509Subject"]
    assert built["fields"] == {"x509Subject": {"part": "Subject"}, "x509Issuer": {"part": "Issuer"},
                               "x509SAN": {"part": "Subject Alternative Name", "first": True}}
    assert built["principalTags"] == {
        "prefix": "aws:PrincipalTag/", "join": "/", "all": "*", "separator": "/", "unmatchedIgnored": True,
        "sanTypes": [{"code": "DNS", "generalName": 2, "parsed": False},
                     {"code": "URI", "generalName": 6, "parsed": False},
                     {"code": "Name", "generalName": 4, "parsed": True}]}
    assert built["trustedIdentity"] == {
        "keys": {"subject": "aws:OriginIdentity/Subject", "subjectType": "aws:OriginIdentity/SubjectType",
                 "issuer": "aws:OriginIdentity/Issuer", "provider": "aws:OriginIdentity/FederatedProviderArn"},
        "issuerDigest": "SHA-384", "sources": ["x509Subject/CN", "x509SAN/URI"], "defaultSource": "x509Subject/CN",
        "maxLength": 256, "pattern": r"[\p{L}\p{N}\p{Z}_\.:/=\+\-@]*"}
    assert {"statements", "lists", "blocks", "tables"} == set(built["corpus"])


def test_openssls_label_of_each_type_is_its_first_and_carries_the_tag_the_header_defines():
    assert f.general_names(PRINTING, TYPES) == {"email": 1, "DNS": 2, "URI": 6, "DirName": 4}


@pytest.mark.parametrize("page, said, reworded", [
    (TRUST, "The policy must grant the permissions:", "The policy needs these:"),
    (TRUST, "which becomes ID=0123", "which becomes ID=123"),
    (TRUST, "left-padded with zero", "padded"),
    (TRUST, "separating them with forward slashes (/)", "separating them with commas (,)"),
    (TRUST, "The type code will be one of DNS, URI, or Name.", "The type code is a word."),
    (TRUST, "DirName:/CN=Alice", "DirName:/CN=Bob"),
    (MAPPING, "Default mapping rules in a JSON format:", "Default rules:"),
    (SESSION, "will be passed into the AssumeRole request", "will be passed on"),
    (TRUST, "via the sourceIdentity and principal tags", "via principal tags"),
    (TIP, "The SHA-384 hash of the certificate authority", "A hash of the certificate authority"),
    (TIP, "x509SAN/URI \u2013", "SAN URI \u2013"),
    (TIP, "longer than 256 characters, or", "too long, or"),
    (TIP, "The certificate doesn't have a TIP Subject.", "The certificate is unusual."),
])
def test_a_page_wording_any_of_it_otherwise_is_refused(page, said, reworded):
    assert said in PAGES[page]
    with pytest.raises(ValueError):
        f.build({**PAGES, page: PAGES[page].replace(said, reworded)}, (PRINTING, TYPES))


def test_a_specifier_of_every_rdn_the_defaults_do_not_share_is_refused():
    with pytest.raises(ValueError):
        f.build({**PAGES, MAPPING: MAPPING_PAGE.replace('"Name/*"', '"Name/CN"')}, (PRINTING, TYPES))


def test_stale_reads_the_fields_and_not_the_date():
    built = f.build(PAGES, (PRINTING, TYPES))
    vendored = json.loads(json.dumps({**built, "_source": {**built["_source"], "retrieved": "2000-01-01"}}))

    assert not f.stale(vendored, PAGES, (PRINTING, TYPES))
    assert f.stale({**vendored, "trustActions": ["sts:AssumeRole"]}, PAGES, (PRINTING, TYPES))
