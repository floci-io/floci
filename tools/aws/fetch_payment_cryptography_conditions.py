#!/usr/bin/env python3
"""Vendor what AWS says the AWS Payment Cryptography condition keys holding what is associated with a key hold into
tools/aws/sources/payment-cryptography-condition-keys.json, a source of the request resources table.

AWS's Service Reference gives the key and alias resource types `payment-cryptography:ResourceAliases`. It does not say
what the key holds. The Service Authorization Reference's row does:

    payment-cryptography:ResourceAliases  Filters access by aliases associated with a key for the specified operation

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_payment-cryptography.html

The user guide's page on aliases says access is decided on them:

    You can also allow and deny access to AWS Payment Cryptography key based on their aliases without editing policies
    or managing grants.

    https://docs.aws.amazon.com/payment-cryptography/latest/userguide/keys-managealias.html

and its page about them what an alias is named by:

    When you create an alias, you specify the alias name prefixed by alias/.

    https://docs.aws.amazon.com/payment-cryptography/latest/userguide/alias-about.html

A key whose row says it holds the things of a kind "associated with a key" is written with that kind's plural as the
row names it (`plural`, "aliases"), the kind (`kind`, "alias") and what of each the about page says one is named by
(`held`, "name"), the row, the page on aliases' sentence on deciding access on them (`access`) and the about page's
sentence (`sentence`): what the request resources generator reads as the key holding, for the key an operation acts
on, the names of the aliases ListAliases answers for it (`ASSOCIATION_KEY_SOURCES`).

Every Payment Cryptography key the Service Reference lists has a row, or the build is refused. A row naming things
associated with something in other words is refused, as are a plural the pages do not say once that access is decided
on or what each is named by, and no such row at all. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_payment_cryptography_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_payment_cryptography_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows, text

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_payment-cryptography.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/payment-cryptography/payment-cryptography.json"
ALIASES_PAGE = "https://docs.aws.amazon.com/payment-cryptography/latest/userguide/keys-managealias.html"
ABOUT_PAGE = "https://docs.aws.amazon.com/payment-cryptography/latest/userguide/alias-about.html"
PAGES = (KEYS_PAGE, REFERENCE, ALIASES_PAGE, ABOUT_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/payment-cryptography-condition-keys.json"

KEY_RE = re.compile(r"^payment-cryptography:\S+$")
# A row giving its key the things of a kind associated with the key an operation acts on.
ASSOCIATED_RE = re.compile(r"^Filters access by (?P<plural>[a-z]+) associated with a key for the specified operation$")
# A row naming things associated with something, in any words.
ASSOCIATED_MENTION_RE = re.compile(r"\b[a-z]+s associated with\b")
# The page on aliases' sentence saying access is decided on the things of a kind.
ACCESS_RE = re.compile(r"You can also allow and deny access to [^.]*? based on their (?P<plural>[a-z]+) [^.]*\.")
# The about page's sentence saying what one of a kind is named by.
NAMED_RE = re.compile(r"When you create an? (?P<kind>[a-z]+), you specify the (?P=kind) (?P<held>name) prefixed by "
                      r"(?P<prefix>[a-z]+/) ?\.")


def spoken(sentence: str) -> str:
    """A sentence as the page reads it, without the space a tag left before a stop: "prefixed by alias/."."""
    return re.sub(r" (?=[.,])", "", sentence)


def plural_of(kind: str, plural: str) -> bool:
    """Whether `plural` is the plural of `kind`: "aliases" of "alias"."""
    return plural in (kind + "s", kind + "es")


def associations(rows: Mapping[str, str], keys: list[str], aliases: str, about: str) -> list[dict]:
    """Each of `keys` whose row says it holds the things of a kind associated with a key, with the kind's plural, the
    kind and what of each one is named by, its row and the pages' sentences on deciding access on them and on naming
    one. A row naming such things in other words, a plural the page on aliases does not say once that access is decided
    on, or one the about page does not say once what each is named by, is refused."""
    access = [found for found in ACCESS_RE.finditer(text(aliases))]
    named = [found for found in NAMED_RE.finditer(text(about))]
    entries = []
    for key in keys:
        row = rows.get(key)
        if row is None:
            raise ValueError(f"{KEYS_PAGE} has no row for {key}, which the Service Reference lists")
        found = ASSOCIATED_RE.match(row)
        if found is None:
            if ASSOCIATED_MENTION_RE.search(row):
                raise ValueError(f"{KEYS_PAGE} gives {key} what is associated with something in words it does not "
                                 f"read: its wording changed")
            continue
        plural = found.group("plural")
        decided = [sentence for sentence in access if sentence.group("plural") == plural]
        held = [sentence for sentence in named if plural_of(sentence.group("kind"), plural)]
        if len(decided) != 1:
            raise ValueError(f"{ALIASES_PAGE} does not say once that access is decided on the {plural} {key} holds: "
                             f"its wording changed")
        if len(held) != 1:
            raise ValueError(f"{ABOUT_PAGE} does not say once what each of the {plural} {key} holds is named by: its "
                             f"wording changed")
        entries.append({"key": key, "plural": plural, "kind": held[0].group("kind"), "held": held[0].group("held"),
                        "row": row, "access": decided[0].group(0), "sentence": spoken(held[0].group(0))})
    if not entries:
        raise ValueError(f"{KEYS_PAGE} gives no key what is associated with a key: its wording changed")
    return entries


def build(pages: Mapping[str, str]) -> dict:
    rows = dict(key_rows(pages[KEYS_PAGE], KEY_RE, KEYS_PAGE))
    reference = json.loads(pages[REFERENCE])
    keys = sorted(entry["Name"] for entry in reference["ConditionKeys"] if KEY_RE.match(entry["Name"]))
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Payment Cryptography key the Service Reference lists whose row says it holds the things of "
                    "a kind associated with a key, with the kind's plural, the kind and what of each one is named by, "
                    "the row, and the user guide's sentences on deciding access on them and on naming one.",
        },
        "associations": associations(rows, keys, pages[ALIASES_PAGE], pages[ABOUT_PAGE]),
    }


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str, ...]:
    """The pages in the order of `PAGES`, as `stale` takes them after the vendored file."""
    with ThreadPoolExecutor(max_workers=len(PAGES)) as pool:
        return tuple(pool.map(fetch, PAGES))


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what the `--verify` of the
    generator reading it asks."""
    built = build(dict(zip(PAGES, pages, strict=True)))
    return any(vendored.get(key) != value for key, value in built.items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Payment Cryptography pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Payment Cryptography pages do: "
                  f"run tools/aws/fetch_payment_cryptography_conditions.py and then make iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Payment Cryptography pages")
        return 0
    built = build(dict(zip(PAGES, pages, strict=True)))
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['associations'])} entries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
