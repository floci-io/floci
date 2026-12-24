#!/usr/bin/env python3
"""Vendor what the Amazon Managed Service for Prometheus user guide says AMP asks AWS KMS for, for a workspace encrypted
with a customer managed key, into tools/aws/sources/aps-kms-permissions.json, a source of the IAM tables.

AMP calls AWS KMS for such a workspace, some requests as the caller and others as itself, and neither the Service
Reference nor botocore says which those are. The guide's "Encryption at rest" page does:

    When you create an Amazon Managed Service for Prometheus workspace encrypted with a customer managed key, Amazon
    Managed Service for Prometheus creates the three grants on your behalf by sending CreateGrant requests to AWS KMS.

    https://docs.aws.amazon.com/prometheus/latest/userguide/encryption-at-rest-Amazon-Service-Prometheus.html

This script copies, each with the sentence or the example saying it:

- the request member that names the key ("When you create a workspace, you can specify the customer managed key by
  entering a KMS Key ARN, ..."), with the resource it is given for;
- the key policy statement the page gives AMP: its actions and the `kms:ViaService` value its condition names;
- each AWS CloudTrail event the page gives for a request AMP sends to AWS KMS: its name, whom it is made as
  (`userIdentity.type`, `AWSService` for AMP itself), what invokes it, and its request parameters, the example's key
  left out and each encryption context pair holding the resource type of the ARN the example gives it;
- how many grants AMP creates, and the encryption context the page's prose names, which its examples give under
  another key (`aws:amp:arn` in the prose, `aws:aps:arn` in every example).

A page in any other form is refused, so a reworded page fails rather than dropping a check. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_aps_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_aps_kms_permissions.py --verify  # online: the file still says what the page does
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
from typing import Callable

PAGE = "https://docs.aws.amazon.com/prometheus/latest/userguide/encryption-at-rest-Amazon-Service-Prometheus.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/aps-kms-permissions.json"

# The page's sections this script reads, by the id of their headings.
GRANTS_SECTION = "encryption-grant"
KEY_POLICY_SECTION = "create-key"
KEY_MEMBER_SECTION = "enable-custom-encryption"
CONTEXT_SECTION = "location-encryption-context"
EVENTS_SECTION = "example-custom-encryption"

# How many grants AMP creates.
GRANTS_RE = re.compile(r"^Amazon Managed Service for Prometheus requires (?P<count>[a-z]+) grants to use your "
                       r"customer managed key\.$")
# The request member naming the key, and the resource it is given for.
KEY_MEMBER_RE = re.compile(r"^When you create an? (?P<resource>[a-z]+), you can specify the customer managed key by "
                           r"entering an? (?P<member>[A-Z][A-Za-z]*(?: [A-Z][A-Za-z]*)*), which ")
# The encryption context the prose names: its key and the resource whose ARN it holds.
CONTEXT_RE = re.compile(r"^Amazon Managed Service for Prometheus uses the same encryption context in all AWS KMS "
                        r"cryptographic operations, where the key is (?P<key>[\w:]+) and the value is the Amazon "
                        r"Resource Name \(ARN\) of the (?P<resource>[a-z]+)\.$")
# The key policy statement's actions, and its kms:ViaService condition's value.
POLICY_ACTIONS_RE = re.compile(r'"Action"\s*:\s*\[(?P<actions>[^\]]*)\]')
POLICY_ACTION_RE = re.compile(r'"(?P<action>[^"]*)"')
POLICY_VIA_SERVICE_RE = re.compile(r'"kms:ViaService"\s*:\s*"(?P<via>[^"]+)"')
POLICY_SID_RE = re.compile(r'"Sid"\s*:\s*"(?P<sid>[^"]+)"')
ACTION_RE = re.compile(r"kms:[A-Z][A-Za-z]+")
HEADING_RE = re.compile(r"<h[1-6]\b[^>]*\bid=\"(?P<id>[^\"]+)\"")
ARN_RE = re.compile(r"arn:[\w-]+:(?P<service>[\w-]+):[\w-]*:\d*:(?P<type>[A-Za-z][\w-]*)[/:]")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")


def text(fragment: str) -> str:
    """A fragment of the page as text, its tags dropped and its spaces, non-breaking ones too, collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def code(fragment: str) -> str:
    """A code block of the page as it reads, its tags dropped and its lines kept."""
    return html.unescape(re.sub(r"<[^>]+>", "", fragment))


def body(page: str) -> str:
    """The page's own content, its navigation and scripts left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return re.sub(r"<(script|style)\b.*?</\1>", "", match.group("body") if match else page, flags=re.S)


def section(page: str, anchor: str, url: str = PAGE) -> str:
    """The section of the page at `url` under the heading whose id is `anchor`, up to the next heading with an id. The
    AMP user guide's other fetchers read their pages with it."""
    content = body(page)
    headings = list(HEADING_RE.finditer(content))
    for index, heading in enumerate(headings):
        if heading.group("id") == anchor:
            end = headings[index + 1].start() if index + 1 < len(headings) else len(content)
            return content[heading.end():end]
    raise ValueError(f"{url} has no section {anchor}: its layout changed")


def sentences(fragment: str) -> list[str]:
    """Each sentence of a fragment's paragraphs."""
    return [sentence for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", fragment, re.S)
            for sentence in SENTENCE_RE.split(text(paragraph))]


def blocks(fragment: str) -> list[str]:
    """Each code block of a fragment, as it reads."""
    return [code(block) for block in re.findall(r"<pre\b[^>]*>(.*?)</pre>", fragment, re.S)]


def one(fragment: str, pattern: re.Pattern, what: str, url: str = PAGE,
        split: Callable[[str], list[str]] = sentences) -> tuple[re.Match, str]:
    """The one sentence of a fragment of the page at `url` saying `what`, with what it names, its sentences as `split`
    gives them."""
    found = [(match, sentence) for sentence in split(fragment) for match in [pattern.search(sentence)] if match]
    if len(found) != 1:
        raise ValueError(f"{url} gives {len(found)} sentences on {what}, not one: its wording changed")
    return found[0]


def grants(page: str) -> dict:
    """How many grants AMP creates, with the sentence saying so."""
    match, sentence = one(section(page, GRANTS_SECTION), GRANTS_RE, "how many grants AMP creates")
    return {"count": match.group("count"), "sentence": sentence}


def key_member(page: str) -> dict:
    """The request member naming the customer managed key, in the page's words, and the resource it is given for."""
    match, sentence = one(section(page, KEY_MEMBER_SECTION), KEY_MEMBER_RE, "the member naming the key")
    return {"resource": match.group("resource"), "member": match.group("member"), "sentence": sentence}


def context(page: str) -> dict:
    """The encryption context the page's prose names: its key and the resource whose ARN it holds."""
    match, sentence = one(section(page, CONTEXT_SECTION), CONTEXT_RE, "the encryption context AMP uses")
    return {"key": match.group("key"), "resource": match.group("resource"), "sentence": sentence}


def key_policy(page: str) -> dict:
    """The first key policy statement the page gives AMP: its Sid, its actions in the order it gives them, and the
    value of its kms:ViaService condition. An action that is not AWS KMS's, or a statement without that condition, is
    refused."""
    found = blocks(section(page, KEY_POLICY_SECTION))
    if not found:
        raise ValueError(f"{PAGE} gives no key policy statement for AMP: its layout changed")
    statement = found[0]
    sid = POLICY_SID_RE.search(statement)
    actions = POLICY_ACTIONS_RE.search(statement)
    vias = POLICY_VIA_SERVICE_RE.findall(statement)
    if sid is None or actions is None or len(vias) != 1:
        raise ValueError(f"{PAGE} gives a key policy statement for AMP without a Sid, its actions or one "
                         f"kms:ViaService condition: its wording changed")
    named = POLICY_ACTION_RE.findall(actions.group("actions"))
    if not named or not all(ACTION_RE.fullmatch(action) for action in named) or len(set(named)) != len(named):
        raise ValueError(f"{PAGE} gives AMP's key policy statement the actions {named}, not AWS KMS actions each "
                         f"once: its wording changed")
    return {"sid": sid.group("sid"), "actions": named, "viaService": vias[0]}


def resource_type(arn: str) -> str:
    """The resource type an example ARN names."""
    match = ARN_RE.match(arn)
    if match is None:
        raise ValueError(f"{PAGE} gives an encryption context holding {arn}, which is no ARN: its wording changed")
    return match.group("type")


def events(page: str) -> list[dict]:
    """Each AWS CloudTrail event the page gives for a request AMP sends to AWS KMS, in the page's order: its name,
    whom it is made as and what invokes it, and its request parameters, the example's key left out and each encryption
    context pair holding the resource type of the ARN the example gives it. A block that is not one AWS KMS event, or
    the page giving an event twice, is refused."""
    found = []
    for block in blocks(section(page, EVENTS_SECTION)):
        try:
            event = json.loads(block)
        except ValueError as e:
            raise ValueError(f"{PAGE} gives an AWS CloudTrail example that is not JSON ({e}): its layout changed")
        identity = event.get("userIdentity") if isinstance(event, dict) else None
        parameters = event.get("requestParameters") if isinstance(event, dict) else None
        if not isinstance(identity, dict) or not isinstance(parameters, dict) \
                or event.get("eventSource") != "kms.amazonaws.com" or not isinstance(event.get("eventName"), str) \
                or not isinstance(identity.get("type"), str) or not isinstance(identity.get("invokedBy"), str):
            raise ValueError(f"{PAGE} gives an AWS CloudTrail example that is not an AWS KMS event with its name, "
                             f"whom it is made as, what invokes it and its request: its layout changed")
        request = {}
        for name, value in parameters.items():
            if name == "keyId":
                continue
            if name == "encryptionContext":
                if not isinstance(value, dict) or not value:
                    raise ValueError(f"{PAGE} gives {event['eventName']} an encryption context that is not pairs: "
                                     f"its layout changed")
                value = {key: resource_type(str(arn)) for key, arn in value.items()}
            request[name] = value
        found.append({"eventName": event["eventName"], "userIdentity": identity["type"],
                      "invokedBy": identity["invokedBy"], "request": request})
    names = [each["eventName"] for each in found]
    if not names or len(set(names)) != len(names):
        raise ValueError(f"{PAGE} gives the AWS CloudTrail events {names}, not each AWS KMS request once: its layout "
                         f"changed")
    return found


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The page's member naming a workspace's customer managed key, AMP's key policy statement, the "
                    "AWS CloudTrail events of the requests AMP sends to AWS KMS for the workspace, how many grants "
                    "it creates, and the encryption context its prose names, as they stand, with what each names.",
        },
        "keyMember": key_member(page),
        "keyPolicy": key_policy(page),
        "events": events(page),
        "grants": grants(page),
        "context": context(page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read {PAGE} ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what {PAGE} does: run "
                  f"tools/aws/fetch_aps_kms_permissions.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches {PAGE}")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['events'])} events)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
