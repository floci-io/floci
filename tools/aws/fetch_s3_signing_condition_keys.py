#!/usr/bin/env python3
"""Vendor what AWS's pages say S3's signing condition keys hold into tools/aws/sources/s3-signing-condition-keys.json,
a source of the S3 Control tag condition key table.

AWS's Service Reference gives nearly every S3 action `s3:authType`, `s3:signatureversion`, `s3:signatureAge`,
`s3:x-amz-content-sha256` and `s3:TlsVersion`, without saying what value each takes: none is a request member, each
is a property of how the request was signed or sent. Three pages say it:

- the S3 developer guide's table of the policy keys "related Amazon S3 Signature Version 4 authentication", one row a
  key: `"AWS4-HMAC-SHA256" identifies Signature Version 4`; "The length of time, in milliseconds, that a signature is
  valid"; "When you use Signature Version 4, for requests that use the Authorization header, you add the
  x-amz-content-sha256 header in the signature calculation";
- the Prescriptive Guidance on presigned URLs: "Presigned URLs use query string authentication, and presigned POSTs use
  POST authentication", "REST-QUERY-STRING is the s3:authType value for query strings, and POST is the s3:authType
  value for POST", "The policy uses s3:authType to allow only header-based authentication" before a policy naming
  REST-HEADER, and "s3:signatureAge limits the maximum age of X-Amz-Date in a signature only for presigned requests";
- the S3 user guide's condition key examples: "You can use the s3:TlsVersion condition key to write IAM, virtual
  private cloud endpoint (VPCE), or bucket policies that restrict user or application access to Amazon S3 buckets
  based on the TLS version that's used by the client" and "denies PutObject requests by clients that have a TLS version
  earlier than 1.2"; its sentence on what a service's call has redacted, "certain network-specific authorization
  context is redacted, including aws:SourceIp and aws:VpcSourceIp", names the key where a service's call has it
  redacted (the guide's PDF named `s3:TlsVersion` there; the page no longer does);
- the S3 developer guide's page on signing in the Authorization header: "When signing your requests, you can use either
  AWS Signature Version 4 or AWS Signature Version 4A", "With AWS Signature Version 4A, the signature ... is calculated
  using the AWS4-ECDSA-P256-SHA256 algorithm", and "When you send a request, you must tell Amazon S3 which of the
  preceding options you have chosen in your signature calculation, by adding the x-amz-content-sha256 header", so a
  request signed either way in its Authorization header sends the header the table's row names.

    https://docs.aws.amazon.com/AmazonS3/latest/developerguide/bucket-policy-s3-sigv4-conditions.html
    https://docs.aws.amazon.com/prescriptive-guidance/latest/presigned-url-best-practices/additional-guardrails.html
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/amazon-s3-policy-keys.html
    https://docs.aws.amazon.com/AmazonS3/latest/developerguide/sigv4-auth-using-authorization-header.html

This script copies, for each key of the developer guide's table and the TLS key, what gives its value (`valueFrom`),
the facts its sentences name and the sentences, as they stand: the value each way of signing gives
`authenticationMethod`, each signature version `signatureVersion`, the unit and the ways of signing of `signatureAge`,
the header, ways of signing and signature versions of `header` (each version with the algorithm the pages say it signs
with), and whether a service's call has `tlsVersion`
redacted. A way of signing is named by the words the pages use for it (`METHODS`). A row of the table, or a sentence,
this script cannot read is refused: the layout changed. regen_s3control_tag_condition_keys.py reads the file. Nothing
in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_signing_condition_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_signing_condition_keys.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import SEPARATOR_RE, fetch_url, key_rows, text

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-signing-condition-keys.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
SIGV4_KEYS = "https://docs.aws.amazon.com/AmazonS3/latest/developerguide/bucket-policy-s3-sigv4-conditions.html"
GUARDRAILS = ("https://docs.aws.amazon.com/prescriptive-guidance/latest/presigned-url-best-practices/"
              "additional-guardrails.html")
POLICY_KEYS = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/amazon-s3-policy-keys.html"
AUTH_HEADER = "https://docs.aws.amazon.com/AmazonS3/latest/developerguide/sigv4-auth-using-authorization-header.html"
# The pages, in the order `stale` takes them.
PAGES = (SIGV4_KEYS, GUARDRAILS, POLICY_KEYS, AUTH_HEADER)

# The ways a request is signed, each by the name Floci gives it, with the words the pages name it by.
METHODS = (("authorizationHeader", ("header-based", "the Authorization header")),
           ("queryString", ("query string",)),
           ("postForm", ("POST",)))

# What gives a key its value, as this script names each by the sentence pattern saying so: the value the way of signing
# gives, the value the signature version gives, the age of the signature, a header of the request, the TLS version.
VALUE_SOURCES = ("authenticationMethod", "signatureVersion", "signatureAge", "header", "tlsVersion")
# What the file gives a key beside its name and sentences: what gives its value, then the facts its sentences name.
FACTS = ("valueFrom", "values", "methods", "header", "signatureVersions", "unit", "redactedOnServiceCalls", "example")

KEY = r"s3:[A-Za-z0-9-]+"
ROW_KEY_RE = re.compile(rf"^{KEY}$")
# The developer guide's rows: what each says its key holds.
VERSION_RE = re.compile(r'"(?P<value>[^"]+)" identifies Signature Version (?P<version>\d+)')
AGE_UNIT_RE = re.compile(r"\bThe length of time, in (?P<unit>[a-z]+), that a signature is valid\b")
HEADER_RE = re.compile(r"\bWhen you use Signature Version (?P<version>\d+), for requests that use (?P<method>the "
                       r"Authorization header), you add the (?P<header>[A-Za-z0-9-]+) header in the signature "
                       r"calculation\b")
VALID_VALUES_RE = re.compile(r"\bValid values: (?P<values>(?:[A-Z][A-Z-]* ?)+)")
# The Prescriptive Guidance's sentences.
PRESIGNED_RE = re.compile(r"\bPresigned URLs use (?P<url>[a-z ]+?) authentication, and presigned POSTs use "
                          r"(?P<post>[A-Za-z ]+?) authentication\b")
VALUE_FOR_RE = re.compile(rf"\b(?P<value>[A-Z][A-Z-]*) is the (?P<key>{KEY}) value for (?P<words>[A-Za-z ]+?)(?=[,.])")
ALLOW_ONLY_RE = re.compile(rf"\bThe policy uses (?P<key>{KEY}) to allow only (?P<words>[A-Za-z-]+) authentication\b")
AGE_RE = re.compile(rf"\b(?P<key>{KEY}) limits the maximum age of (?P<date>[A-Za-z-]+) in a signature only for "
                    rf"presigned requests\b")
# The S3 user guide's sentences.
TLS_RE = re.compile(rf"\bYou can use the (?P<key>{KEY}) condition key to write .*? based on the TLS version that's "
                    rf"used by the client\b")
TLS_EXAMPLE_RE = re.compile(r"\bclients that have a TLS version earlier than (?P<version>\d+\.\d+)\b")
REDACTED_RE = re.compile(r"\bcertain network-specific authorization context is redacted, including (?P<keys>.+?)\.$")
# The developer guide's page on signing in the Authorization header.
EITHER_VERSION_RE = re.compile(r"\bWhen signing your requests, you can use either AWS Signature Version "
                               r"(?P<first>\w+) or AWS Signature Version (?P<second>\w+)\.")
VERSION_ALGORITHM_RE = re.compile(r"\bWith AWS Signature Version (?P<version>\w+), the signature .*?is calculated "
                                  r"using the (?P<algorithm>[A-Z0-9-]+) algorithm\b")
SENT_HEADER_RE = re.compile(r"\bWhen you send a request, you must tell Amazon S3 which of the preceding options you "
                            r"have chosen in your signature calculation, by adding the (?P<header>[A-Za-z0-9-]+) "
                            r"header\b")


def method(words: str, url: str) -> str:
    """The way of signing `words` names, by Floci's name for it."""
    named = [name for name, phrases in METHODS if any(phrase in words for phrase in phrases)]
    if len(named) != 1:
        raise ValueError(f"{url} names a way of signing as '{words}', which this fetcher cannot read: its layout "
                         f"changed")
    return named[0]


def closed(fragment: str) -> str:
    """A fragment as text with no space a tag left before a mark ("query string authentication ," for a link ending
    before the comma)."""
    return re.sub(r"\s+(?=[,.;:])", "", text(fragment))


def blocks(page: str) -> list[tuple[str, str]]:
    """The page's paragraphs and listings in order, each as ("p", its text) or ("pre", its text)."""
    return [("p" if tag == "p" else "pre", closed(body))
            for tag, body in re.findall(r"<(p|pre)\b[^>]*>(.*?)</\1>", page, re.S)]


def sentences(page: str) -> list[str]:
    """Each sentence of the page's paragraphs, as text."""
    return [sentence for kind, paragraph in blocks(page) if kind == "p"
            for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", paragraph)]


def _one(pattern: re.Pattern, found: list[str], url: str, what: str) -> tuple[re.Match, str]:
    matches = [(match, sentence) for sentence in found if (match := pattern.search(sentence)) is not None]
    if len(matches) != 1:
        raise ValueError(f"{url} says {what} in {len(matches)} sentences, not one: its layout changed")
    return matches[0]


def _cite(url: str, sentence: str) -> dict:
    return {"page": url, "sentence": sentence}


def sigv4_keys(page: str) -> dict[str, dict]:
    """What each row of the developer guide's table says its key holds, with the row's sentences."""
    keys = {}
    for key, row in key_rows(page, ROW_KEY_RE, SIGV4_KEYS):
        row = closed(row)
        cite = [_cite(SIGV4_KEYS, row)]
        if versions := VERSION_RE.findall(row):
            keys[key] = {"valueFrom": "signatureVersion",
                         "values": {version: value for value, version in versions}, "sentences": cite}
        elif (unit := AGE_UNIT_RE.search(row)) is not None:
            keys[key] = {"valueFrom": "signatureAge", "unit": unit.group("unit"), "sentences": cite}
        elif (header := HEADER_RE.search(row)) is not None:
            keys[key] = {"valueFrom": "header", "header": header.group("header"),
                         "methods": [method(header.group("method"), SIGV4_KEYS)],
                         "signatureVersions": {header.group("version"): None}, "sentences": cite}
        elif (valid := VALID_VALUES_RE.search(row)) is not None:
            keys[key] = {"valueFrom": "authenticationMethod", "validValues": valid.group("values").split(),
                         "sentences": cite}
        else:
            raise ValueError(f"{SIGV4_KEYS} says of {key} '{row}', which this fetcher cannot read: its layout changed")
    return keys


def guardrails(page: str, keys: dict[str, dict]) -> None:
    """Adds to `keys` what the Prescriptive Guidance says: the value each way of signing gives the authentication
    method key, and the ways of signing the signature age key is given for."""
    found = sentences(page)
    presigned, presigned_sentence = _one(PRESIGNED_RE, found, GUARDRAILS, "how presigned requests are signed")
    presigned_methods = sorted({method(presigned.group("url"), GUARDRAILS),
                                method(presigned.group("post"), GUARDRAILS)})
    values = {}
    for sentence in found:
        for match in VALUE_FOR_RE.finditer(sentence):
            values.setdefault(match.group("key"), []).append((method(match.group("words"), GUARDRAILS),
                                                              match.group("value"), sentence))
    listed = blocks(page)
    for index, (kind, paragraph) in enumerate(listed):
        allow = ALLOW_ONLY_RE.search(paragraph) if kind == "p" else None
        if allow is None:
            continue
        policy = next((body for later, body in listed[index + 1:] if later == "pre"), "")
        named = re.search(rf'"{re.escape(allow.group("key"))}": "(?P<value>[^"]+)"', policy)
        if named is None:
            raise ValueError(f"{GUARDRAILS} gives no {allow.group('key')} value in the policy after '{paragraph}': "
                             f"its layout changed")
        sentence = next(s for s in sentences(f"<p>{paragraph}</p>") if ALLOW_ONLY_RE.search(s))
        values.setdefault(allow.group("key"), []).append((method(allow.group("words"), GUARDRAILS),
                                                          named.group("value"), sentence))
    for key, given in values.items():
        entry = keys.get(key)
        if entry is None or entry["valueFrom"] != "authenticationMethod":
            raise ValueError(f"{GUARDRAILS} gives a value of {key}, which {SIGV4_KEYS} has no row of valid values "
                             f"for: its layout changed")
        by_method = {}
        for name, value, sentence in given:
            if value not in entry["validValues"] or by_method.setdefault(name, value) != value:
                raise ValueError(f"{GUARDRAILS} gives {key} the value {value}, which is not a valid value of its "
                                 f"row, or gives one way of signing two: its layout changed")
            cite = _cite(GUARDRAILS, sentence)
            if cite not in entry["sentences"]:
                entry["sentences"].append(cite)
        if missing := sorted(set(entry["validValues"]) - set(by_method.values())):
            raise ValueError(f"{GUARDRAILS} gives no way of signing the valid value {', '.join(missing)} of {key}: "
                             f"its layout changed")
        entry["values"] = dict(sorted(by_method.items()))
    age, age_sentence = _one(AGE_RE, found, GUARDRAILS, "which requests the signature age is given for")
    entry = keys.get(age.group("key"))
    if entry is None or entry["valueFrom"] != "signatureAge":
        raise ValueError(f"{GUARDRAILS} names {age.group('key')} as the signature age, which {SIGV4_KEYS} does not: "
                         f"its layout changed")
    entry["methods"] = presigned_methods
    entry["sentences"] += [_cite(GUARDRAILS, presigned_sentence), _cite(GUARDRAILS, age_sentence)]
    for key, entry in keys.items():
        if entry["valueFrom"] == "authenticationMethod" and "values" not in entry:
            raise ValueError(f"{GUARDRAILS} gives no way of signing a value of {key}: its layout changed")


def tls_key(page: str) -> tuple[str, dict]:
    """The S3 user guide's key holding the TLS version the client used, with whether a service's call has it
    redacted."""
    found = sentences(page)
    tls, tls_sentence = _one(TLS_RE, found, POLICY_KEYS, "which key holds the TLS version")
    example, example_sentence = _one(TLS_EXAMPLE_RE, found, POLICY_KEYS, "a TLS version a policy compares")
    redacted, redacted_sentence = _one(REDACTED_RE, found, POLICY_KEYS, "what a service's call has redacted")
    key = tls.group("key")
    entry = {"valueFrom": "tlsVersion", "example": example.group("version"),
             "sentences": [_cite(POLICY_KEYS, tls_sentence), _cite(POLICY_KEYS, example_sentence)]}
    if key in SEPARATOR_RE.split(redacted.group("keys")):
        entry["redactedOnServiceCalls"] = True
        entry["sentences"].append(_cite(POLICY_KEYS, redacted_sentence))
    return key, entry


def authorization_header(page: str, keys: dict[str, dict]) -> None:
    """Adds to `keys` what the page on signing in the Authorization header says: the signature versions a request
    signed there may use, each with the algorithm it signs with, for the key holding the header such a request sends,
    as the table's row names it."""
    found = sentences(page)
    either, either_sentence = _one(EITHER_VERSION_RE, found, AUTH_HEADER, "which signature versions sign the header")
    sent, sent_sentence = _one(SENT_HEADER_RE, found, AUTH_HEADER, "which header a header-signed request sends")
    # The algorithm each version signs with, with the page and sentence saying so: the table's row of the signature
    # version key, then this page.
    algorithms = {version: (value, row["sentences"][0])
                  for row in keys.values() if row["valueFrom"] == "signatureVersion"
                  for version, value in row["values"].items()}
    for sentence in found:
        for match in VERSION_ALGORITHM_RE.finditer(sentence):
            algorithms[match.group("version")] = (match.group("algorithm"), _cite(AUTH_HEADER, sentence))
    held = [entry for entry in keys.values()
            if entry["valueFrom"] == "header" and entry["header"] == sent.group("header")]
    if len(held) != 1:
        raise ValueError(f"{AUTH_HEADER} names the {sent.group('header')} header, which {SIGV4_KEYS} gives no key of "
                         f"a request signed in its Authorization header: its layout changed")
    entry = held[0]
    versions = [either.group("first"), either.group("second")]
    if not set(entry["signatureVersions"]) <= set(versions) or not all(version in algorithms for version in versions):
        raise ValueError(f"{AUTH_HEADER} signs the Authorization header with {' and '.join(versions)}, which "
                         f"{SIGV4_KEYS}'s row does not take or no page gives an algorithm: its layout changed")
    entry["signatureVersions"] = {version: algorithms[version][0] for version in versions}
    for cite in (_cite(AUTH_HEADER, either_sentence), *[algorithms[version][1] for version in versions],
                 _cite(AUTH_HEADER, sent_sentence)):
        if cite not in entry["sentences"]:
            entry["sentences"].append(cite)


def build(fetch) -> dict:
    keys = sigv4_keys(fetch(SIGV4_KEYS))
    guardrails(fetch(GUARDRAILS), keys)
    key, entry = tls_key(fetch(POLICY_KEYS))
    if key in keys:
        raise ValueError(f"{POLICY_KEYS} names {key}, which {SIGV4_KEYS} gives another value: its layout changed")
    authorization_header(fetch(AUTH_HEADER), keys)
    keys[key] = entry
    for key, entry in keys.items():
        entry.pop("validValues", None)
        if set(entry) - {"sentences", *FACTS}:
            raise ValueError(f"{key} is given a fact FACTS does not name")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each S3 condition key the pages say holds a property of how the request was signed or sent, with "
                    "what gives its value and the facts and sentences of the pages saying so, copied as they stand. "
                    "A way of signing is named by the words of METHODS.",
            "methods": {name: list(phrases) for name, phrases in METHODS},
        },
        "keys": [{"key": key, **entry} for key, entry in sorted(keys.items())],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    by_url = dict(zip(PAGES, pages))
    return vendored.get("keys") != build(lambda url: by_url[url])["keys"]


def problems(pages: list[str]) -> list[str]:
    """Where the vendored file no longer says what the pages, as read, do."""
    if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
        return [f"{OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's pages do: run "
                f"{FETCHER} and then make s3control-tag-condition-keys-sync"]
    return []


def read_pages(fetch=fetch_url) -> list[str]:
    """The pages as they stand, in `PAGES`' order; OSError where one cannot be read."""
    return [fetch(url) for url in PAGES]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = read_pages(fetch)
    except OSError as e:
        print(f"error: could not read AWS's pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        found = problems(pages)
        for problem in found:
            print(f"error: {problem}", file=sys.stderr)
        if not found:
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's pages")
        return 1 if found else 0
    built = build(lambda url: pages[PAGES.index(url)])
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
