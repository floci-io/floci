#!/usr/bin/env python3
"""Vendor every AWS global condition key the IAM user guide describes, with what its entry says of when a request
carries it and what it takes its value from, into tools/aws/sources/iam-global-condition-keys.json, the source of
regen_iam_global_condition_keys.py.

Botocore and the Service Reference say nothing of the global condition keys; the IAM user guide's page does, one
entry per key, each under the section of the request it describes:

    aws:SecureTransport ... Availability – This key is always included in the request context.
    aws:PrincipalAccount ... For anonymous requests, the request context returns anonymous.
    aws:SourceIp ... When AWS services make calls to other AWS services on your behalf (service-to-service calls),
        certain network-specific authorization context is redacted.
    aws:referer ... The aws:referer request context value is provided by the caller in an HTTP header. The Referer
        header is included in a web browser request when you select a link on a web page.
    aws:SourceIp ... Use this key to compare the requester's IP address with the IP address that you specify in the
        policy.
    aws:SecureTransport ... Use this key to check whether the request was sent using TLS.
    aws:RequestedRegion ... Use this key to compare the AWS Region that was called in the request with the Region that
        you specify in the policy.
    aws:ViaAWSService ... The request context key returns true when a service uses forward access sessions to make a
        request on behalf of the original IAM principal. The request context key also returns false when the
        principal makes the call directly.
    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html

and the policy variables page gives each kind of principal's values for three of them:

    Principal | aws:username | aws:userid | aws:PrincipalType
    Anonymous caller (Amazon SQS, Amazon SNS, and Amazon S3 only) | (not present) | anonymous | Anonymous
    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_variables.html#principaltable

The entry of aws:UserAgent says the caller provides it in an HTTP header without naming the header; the Athena ODBC
driver's release notes name it:

    This release changes the driver User-Agent header for Athena, AWS Glue, Amazon S3, and supported identity provider
    requests. ... If you match the driver's User-Agent in IAM aws:UserAgent policy conditions, log filters, or
    identity provider sign-on rules, update the pattern to *lib/AmazonAthenaODBC#*.
    https://docs.aws.amazon.com/athena/latest/ug/odbc-v2-driver-release-notes.html

and Amazon S3's user guide says it serves a bucket only at the endpoint of the Region the bucket is in, so the Region
a request S3 serves was called in is its bucket's:

    If you try to access a bucket with the legacy global endpoint or another endpoint that is different than the one
    for the Region where the bucket resides, you receive an HTTP response code 301 Permanent Redirect error ...
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/VirtualHosting.html

This script copies every key entry of the first page, all of them: its section, and its availability, data type and
value type as they stand. Of each entry it also copies the sentence that states each of these, when the entry has one,
in the words the guide uses for it: that the key is always in the request context; that anonymous requests include it,
or do not; the value it has for an anonymous request; that a call a service makes on a caller's behalf has it
redacted; that the caller provides it in an HTTP header, with the header the entry names; that it takes the
requester's IP address, whether the request was sent using TLS, or the Region called in the request; and the value it
returns on a call a service makes with forward access sessions, and on one the principal makes directly. Of the second
page it copies every row of the principal key values table as it stands, and the row of the anonymous caller. Of the
release notes it copies each sentence naming the header a key is matched against, with the sentence calling that a
header, and of each service page granted below the sentence saying it serves a resource only in its own Region. A page
whose entries, table, row or sentence is gone, or that no longer says one of these facts of any key, is refused, so a
reworded page fails rather than dropping a key. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_global_condition_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_iam_global_condition_keys.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

GLOBAL_KEYS_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html"
VARIABLES_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_variables.html"
HEADER_KEYS_PAGE = "https://docs.aws.amazon.com/athena/latest/ug/odbc-v2-driver-release-notes.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-global-condition-keys.json"

# The words the guide states each fact of a key's entry in.
ALWAYS = "This key is always included in the request context."
ANONYMOUS_INCLUDED = "including anonymous requests"
ANONYMOUS_EXCLUDED_RE = re.compile(r"^Anonymous requests\b.*\bdo not include this key\.$")
ANONYMOUS_VALUE_RE = re.compile(r"^For anonymous requests, the request context returns (\S+?)\.$")
REDACTED = "certain network-specific authorization context is redacted"
FROM_HEADER = "is provided by the caller in an HTTP header"
HEADER_RE = re.compile(r"^The (\S+) header is included in\b")
REQUESTER_ADDRESS = "Use this key to compare the requester's IP address with "
SENT_OVER_TLS = "Use this key to check whether the request was sent using TLS."
REGION_CALLED = "Use this key to compare the AWS Region that was called in the request with "
FORWARDED_CALL_RE = re.compile(r"^The request context key (?:also )?returns (\S+?) when a service uses forward access "
                               r"sessions to make a request on behalf of the original IAM principal\.$")
DIRECT_CALL_RE = re.compile(r"^The request context key (?:also )?returns (\S+?) when the principal makes the call "
                            r"directly\.$")
# The facts an entry's sentence gives in those words, each of which some key's entry must still give.
VALUE_SOURCES = (("requesterAddress", REQUESTER_ADDRESS), ("sentOverTls", SENT_OVER_TLS),
                 ("regionCalled", REGION_CALLED))
CALL_VALUES = (("forwardedCallValue", FORWARDED_CALL_RE), ("directCallValue", DIRECT_CALL_RE))
# The release notes' words naming the header a key is matched against, and calling it a header.
HEADER_KEY_RE = re.compile(r"\bmatch the driver's (\S+) in IAM (aws:\w+) policy conditions\b")
HEADER_NAMED_RE = r"\bthe driver {} header\b"
# The page each service says on that it serves a resource only at the endpoint of the Region the resource is in, and
# its words.
RESOURCE_REGION_PAGES = {
    "s3": ("https://docs.aws.amazon.com/AmazonS3/latest/userguide/VirtualHosting.html",
           "another endpoint that is different than the one for the Region where the bucket resides, you receive an "
           "HTTP response code 301 Permanent Redirect error"),
}
# The principal key values table: its heading's anchor, and the words of the row of the anonymous caller.
PRINCIPAL_TABLE = "principaltable"
ANONYMOUS_ROW = "Anonymous caller"

SECTION_RE = re.compile(r'<h2 id="condition-keys-([a-z0-9-]+)">(.*?)</h2>', re.S)
ENTRY_RE = re.compile(r'<h3 id="condition-keys-[a-z0-9-]+">(.*?)</h3>', re.S)
FIELD_RE = re.compile(r"<p><b>(?:<a[^>]*>)?(Availability|Data type|Value type)(?:</a>)?</b>\s*(?:&ndash;|–|-)\s*"
                      r"(.*?)</p>", re.S)
TABLE_RE = re.compile(r"<table.*?</table>", re.S)
ROW_RE = re.compile(r"<tr>(.*?)</tr>", re.S)
CELL_RE = re.compile(r"<t[hd][^>]*>(.*?)</t[hd]>", re.S)
SENTENCE_RE = re.compile(r"(?<=[.:])\s+(?=[A-Z])")
LABEL_RE = re.compile(r"^(?:Availability|Data type|Value type) (?:–|-) ")


def text(fragment: str) -> str:
    """A fragment of a page as text: inline markup dropped, other tags read as a space, spaces collapsed."""
    inline = re.sub(r"</?(?:a|b|code|em|i|span|strong|awsui-icon)\b[^>]*>", "", fragment)
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", inline))).strip()


def sentences(fragment: str) -> list[str]:
    """The sentences of a fragment, paragraph by paragraph, a field's label ("Availability –") left out."""
    found = []
    for paragraph in re.split(r"</p>|</li>|</div>", fragment):
        said = LABEL_RE.sub("", text(paragraph))
        found.extend(part.strip() for part in SENTENCE_RE.split(said) if part.strip())
    return found


def read_entry(key: str, section: str, body: str) -> dict:
    """A key's entry: its section, its fields as they stand and the sentences stating each fact it gives."""
    entry: dict = {"section": section}
    for name, value in FIELD_RE.findall(body):
        entry[{"Availability": "availability", "Data type": "dataType", "Value type": "valueType"}[name]] = text(value)
    said = sentences(body)
    for sentence in said:
        if sentence == ALWAYS:
            entry["always"] = sentence
        if ANONYMOUS_INCLUDED in sentence:
            entry["anonymous"] = {"included": True, "sentence": sentence}
        elif ANONYMOUS_EXCLUDED_RE.match(sentence):
            entry["anonymous"] = {"included": False, "sentence": sentence}
        value = ANONYMOUS_VALUE_RE.match(sentence)
        if value:
            entry["anonymousValue"] = {"value": value.group(1), "sentence": sentence}
        if REDACTED in sentence:
            entry["redactedOnServiceCalls"] = sentence
        if FROM_HEADER in sentence:
            entry.setdefault("fromHeader", {"sentence": sentence})
        for name, words in VALUE_SOURCES:
            if sentence.startswith(words):
                entry[name] = sentence
        for name, pattern in CALL_VALUES:
            value = pattern.match(sentence)
            if value:
                entry[name] = {"value": value.group(1), "sentence": sentence}
    if "fromHeader" in entry:
        for sentence in said:
            named = HEADER_RE.match(sentence)
            if named:
                entry["fromHeader"].update({"header": named.group(1), "headerSentence": sentence})
                break
    return entry


def read_keys(page: str) -> dict[str, dict]:
    """Every key entry of the global condition keys page, under the section it is in."""
    sections = list(SECTION_RE.finditer(page))
    keys: dict[str, dict] = {}
    for index, section in enumerate(sections):
        end = sections[index + 1].start() if index + 1 < len(sections) else len(page)
        entries = list(ENTRY_RE.finditer(page, section.end(), end))
        for position, found in enumerate(entries):
            stop = entries[position + 1].start() if position + 1 < len(entries) else end
            key = text(found.group(1))
            if key in keys:
                raise ValueError(f"{GLOBAL_KEYS_PAGE} describes {key} twice: its layout changed")
            keys[key] = read_entry(key, text(section.group(2)), page[found.end():stop])
    if not keys:
        raise ValueError(f"{GLOBAL_KEYS_PAGE} gives no key entry: its layout changed")
    described = [key for key, entry in keys.items() if "availability" in entry]
    if len(described) < len(keys) / 2:
        raise ValueError(f"{GLOBAL_KEYS_PAGE} gives most keys no availability: its layout changed")
    if not any("always" in entry for entry in keys.values()):
        raise ValueError(f"{GLOBAL_KEYS_PAGE} says of no key '{ALWAYS}': it was reworded")
    for name, words in VALUE_SOURCES + CALL_VALUES:
        if not any(name in entry for entry in keys.values()):
            said = words if isinstance(words, str) else words.pattern
            raise ValueError(f"{GLOBAL_KEYS_PAGE} says of no key '{said}': it was reworded")
    return keys


def read_header_keys(page: str) -> list[dict]:
    """Each key the release notes say a header is matched against, with the header and the sentences saying so."""
    said = sentences(page)
    found: dict[tuple[str, str], dict] = {}
    for sentence in said:
        named = HEADER_KEY_RE.search(sentence)
        if named is None or (named.group(2), named.group(1)) in found:
            continue
        header, key = named.group(1), named.group(2)
        called = next((other for other in said if re.search(HEADER_NAMED_RE.format(re.escape(header)), other)), None)
        if called is None:
            raise ValueError(f"{HEADER_KEYS_PAGE} matches {key} against the driver's {header}, but no longer calls "
                             "that a header: it was reworded")
        found[(key, header)] = {"key": key, "header": header, "sentence": sentence, "headerSentence": called}
    if not found:
        raise ValueError(f"{HEADER_KEYS_PAGE} no longer names the header a key is matched against: it was reworded")
    return list(found.values())


def read_resource_regions(fetch) -> dict[str, dict]:
    """The sentence of each granted service's page saying it serves a resource only in the Region it is in."""
    regions = {}
    for namespace, (url, words) in RESOURCE_REGION_PAGES.items():
        said = next((sentence for sentence in sentences(fetch(url)) if words in sentence), None)
        if said is None:
            raise ValueError(f"{url} no longer says '{words}': it was reworded")
        regions[namespace] = {"page": url, "sentence": said}
    return regions


def read_principal_values(page: str) -> dict:
    """The principal key values table, row by row as it stands, and the row of the anonymous caller."""
    anchor = page.find(f'id="{PRINCIPAL_TABLE}"')
    table = TABLE_RE.search(page, anchor) if anchor >= 0 else None
    if table is None:
        raise ValueError(f"{VARIABLES_PAGE} has no principal key values table: its layout changed")
    rows = [[text(cell) for cell in CELL_RE.findall(row)] for row in ROW_RE.findall(table.group(0))]
    header, body = rows[0], rows[1:]
    if not header or header[0] != "Principal" or any(len(row) != len(header) for row in body):
        raise ValueError(f"{VARIABLES_PAGE}'s principal key values table changed its columns")
    values = [{"principal": row[0], "values": dict(zip(header[1:], row[1:]))} for row in body]
    anonymous = [row for row in values if row["principal"].startswith(ANONYMOUS_ROW)]
    if len(anonymous) != 1:
        raise ValueError(f"{VARIABLES_PAGE}'s principal key values table has no one row of '{ANONYMOUS_ROW}'")
    return {"page": f"{VARIABLES_PAGE}#{PRINCIPAL_TABLE}", "rows": values, "anonymousCaller": anonymous[0]}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [GLOBAL_KEYS_PAGE, f"{VARIABLES_PAGE}#{PRINCIPAL_TABLE}", HEADER_KEYS_PAGE,
                      *(url for url, _words in RESOURCE_REGION_PAGES.values())],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every key entry of the IAM user guide's global condition keys page, with its section, "
                    "availability, data type and value type as they stand, and the sentence stating each fact the "
                    "entry gives: always in the request context, included or not for anonymous requests, its value "
                    "for one, redacted on a call a service makes on a caller's behalf, provided by the caller in an "
                    "HTTP header and which one, taking the requester's IP address, whether the request was sent "
                    "using TLS or the Region called, and its value on a call a service makes with forward access "
                    "sessions and on one the principal makes directly. Then every row of the policy variables page's "
                    "principal key values table, and the row of the anonymous caller; each header the Athena ODBC "
                    "driver's release notes say a key is matched against; and the sentence of each granted service's "
                    "page saying it serves a resource only at the endpoint of the Region the resource is in.",
        },
        "keys": read_keys(fetch(GLOBAL_KEYS_PAGE)),
        "principalValues": read_principal_values(fetch(VARIABLES_PAGE)),
        "headerKeys": read_header_keys(fetch(HEADER_KEYS_PAGE)),
        "calledInResourceRegion": read_resource_regions(fetch),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, built: dict) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        built = build(fetch)
    except OSError as e:
        print(f"error: could not read a page ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, built):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the pages do: run "
                  f"tools/aws/fetch_iam_global_condition_keys.py and then make iam-global-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys, "
          f"{len(built['principalValues']['rows'])} principal rows)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
