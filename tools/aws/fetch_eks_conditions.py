#!/usr/bin/env python3
"""Vendor which request member carries each Amazon EKS access entry and presence condition key into
tools/aws/sources/eks-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives CreateAccessEntry the keys `eks:principalArn`, `eks:accessEntryType`,
`eks:kubernetesGroups` and `eks:username`, and AssociateAccessPolicy and DisassociateAccessPolicy `eks:policyArn`,
`eks:accessScope` and `eks:namespaces`, without saying where a request carries them, and botocore does not say it
either. The Service Authorization Reference's table of the keys EKS defines does, naming the request member each
holds:

    eks:principalArn    Filters access by the principalArn present in the access entry requests the user makes to
                        the EKS service
    eks:accessEntryType Filters access by the access entry type present in the access entry requests ...

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonelastickubernetesservice.html

This script copies the row of each key the access entry and access policy requests carry, as it stands, with the
member it names: the one its row names by its name, or, where the row names it in words ("the access entry type",
"the Kubernetes username"), the one the last of them names, with the words before it (`of`), which
regen_request_condition_keys.py reads it from only where botocore's documentation of the member has them too ("The type
of the new access entry", "The username to authenticate to Kubernetes with"). Nothing in the output is written by hand;
regen_request_condition_keys.py reads it to give the table those members, where botocore says the request carries one.

The same table gives `eks:kubeApiServerConfig`, `eks:kubeControllerManagerConfig` and `eks:kubeSchedulerConfig` as
whether something is present in a request:

    eks:kubeApiServerConfig  Filters access by whether the kube-api-server configuration is present in the create /
                             update cluster request

This script copies each such row with the operations the Service Reference lists its key on, where the reference types
the key `Bool`, and gives the key `true` where the request has the member of the key's own name, the generator's
reading of a key by its name (`names`, `given` and `value`): CreateCluster's and UpdateClusterConfig's
`kubeApiServerConfig`, which regen_request_condition_keys.py checks botocore gives the request.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eks_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_eks_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from vendored_sources import fetch_url

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonelastickubernetesservice.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/eks/eks.json"
# The pages `build` reads, in the order `stale` takes them.
PAGES = (PAGE, REFERENCE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eks-condition-keys.json"

# The requests whose keys this file reads, as the rows name them.
REQUESTS = ("access entry requests", "associate / disassociate access policy requests")
# A row naming the member it filters on and the requests that carry it.
ROW_RE = re.compile(r"^Filters access by the (?P<named>.+?) present in the (?P<requests>.+?) the user makes to the "
                    r"EKS service$")
# A row giving a key whether a request carries something, and the requests.
PRESENT_RE = re.compile(r"^Filters access by whether the (?P<named>.+?) is present in the (?P<requests>.+?)$")
# A member a row names by its name.
MEMBER_RE = re.compile(r"^[a-z][A-Za-z0-9]*$")
# A member a row names in words: the last of them its name, the words before it saying whose it is.
WORDS_RE = re.compile(r"^(?P<of>[A-Za-z]+(?: [A-Za-z]+)*) (?P<member>[a-z][A-Za-z0-9]*)$")
KEY_RE = re.compile(r"^eks:[A-Za-z]+$")
# The separators of a list of names in a key's row: "Available during A, B, and C operations".
SEPARATOR_RE = re.compile(r",? and |, ")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def key_rows(page: str, key_re: re.Pattern = KEY_RE, url: str = PAGE) -> list[tuple[str, str]]:
    """Each key `key_re` matches in the table of condition keys of the Service Authorization Reference's page at `url`,
    EKS's by default, with its row's description as text."""
    rows = []
    for row in re.findall(r"<tr>(.*?)</tr>", page, re.S):
        cells = [text(cell) for cell in re.findall(r"<t[dh][^>]*>(.*?)</t[dh]>", row, re.S)]
        if len(cells) > 1 and key_re.match(cells[0]):
            rows.append((cells[0], cells[1]))
    if not rows:
        raise ValueError(f"{url} has no table of condition keys: its layout changed")
    return rows


def present_key(key: str, row: str, found: re.Match, types: list[str], operations: list[str]) -> dict:
    """The entry of a key whose row gives it whether the request carries something: `true` where the request has the
    member of the key's own name, on the operations the Service Reference lists the key on, which types it `Bool`."""
    if types != ["Bool"] or not operations:
        raise ValueError(f"{PAGE} gives {key} whether a request carries something, but the Service Reference types it "
                         f"{types} on {len(operations)} actions: its layout changed")
    name = key.split(":", 1)[1]
    return {"key": key, "names": [name], "given": name, "value": "true", "operations": sorted(operations),
            "requests": found.group("requests"), "row": row}


def build(fetch) -> dict:
    reference = json.loads(fetch(REFERENCE))
    types = {entry["Name"]: entry.get("Types", []) for entry in reference["ConditionKeys"]}
    listed: dict[str, list[str]] = {}
    for action in reference.get("Actions", []):
        for key in action.get("ActionConditionKeys", []):
            listed.setdefault(key, []).append(action["Name"])
    keys = []
    for key, row in key_rows(fetch(PAGE)):
        present = PRESENT_RE.match(row)
        if present is not None:
            keys.append(present_key(key, row, present, types.get(key, []), listed.get(key, [])))
            continue
        # The page doubles a word now and then ("requests requests"); the row is copied as it stands.
        found = ROW_RE.match(re.sub(r"\b(\w+) \1\b", r"\1", row))
        if found is None or found.group("requests") not in REQUESTS:
            continue
        named = found.group("named")
        words = None if MEMBER_RE.match(named) else WORDS_RE.match(named)
        if not MEMBER_RE.match(named) and words is None:
            raise ValueError(f"{PAGE} names {key}'s member as '{named}', which is no member's name nor words ending "
                             f"in one: its layout changed")
        entry = {"key": key, "member": named if words is None else words.group("member")}
        if words is not None:
            entry["of"] = words.group("of")
        keys.append({**entry, "requests": found.group("requests"), "row": row})
    if not keys:
        raise ValueError(f"{PAGE} names no access entry key's member: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EKS key whose row of the page's table of condition keys filters on what the access entry or "
                    "access policy requests carry, with the member the row names and the row, copied as it stands; "
                    "a member the row names in words is the last of them, the words before it in `of`; and each key "
                    "whose row gives it whether a request carries something, as true where the request has the member "
                    "of the key's own name, with the operations the Service Reference lists it on and the row.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str, reference: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    pages = dict(zip(PAGES, (page, reference), strict=True))
    return vendored.get("keys") != build(pages.__getitem__)["keys"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = {url: fetch(url) for url in PAGES}
    except OSError as e:
        print(f"error: could not read the Service Authorization Reference or the Service Reference ({e})",
              file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *(pages[url] for url in PAGES)):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Service Authorization Reference and "
                  f"the Service Reference do: run tools/aws/fetch_eks_conditions.py and then make "
                  f"request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Service Authorization Reference and the Service Reference")
        return 0
    built = build(pages.__getitem__)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
