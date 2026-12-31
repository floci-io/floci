#!/usr/bin/env python3
"""Vendor the OIDC identity providers IAM treats as shared, with the claims a role trusting one has to evaluate, into
tools/aws/sources/iam-shared-oidc-providers.json, a source of the IAM authorized actions table.

The IAM User Guide's page on identity-provider controls "lists the shared OIDC providers that require identity-provider
controls in role trust policies", each with its URLs, the claim that tells its tenants apart and the condition keys
required, one of them where the page words them with "or":

    OIDC IdP         OIDC URL                                      Tenancy Claim              Required Claims
    Amazon Cognito   cognito-identity.amazonaws.com                aud                        ...:aud
    GitHub actions   https://token.actions.githubusercontent.com   sub or job_workflow_ref    ...:sub or
                                                                                              ...:job_workflow_ref

Every row is copied. A page with other columns, or with a row whose required keys do not belong to its URLs, is refused,
so a reworded page fails rather than giving a key. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_shared_oidc_providers.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_shared_oidc_providers.py --verify  # online: the file still says what the page does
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

PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/id_roles_providers_oidc_secure-by-default.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-shared-oidc-providers.json"
COLUMNS = ["OIDC IdP", "OIDC URL", "Tenancy Claim", "Required Claims"]
URL_RE = re.compile(r"^(?:https://)?(?P<issuer>[a-z0-9][a-z0-9.-]*\.[a-z]+(?:/[A-Za-z0-9._~-]+)*)$")
KEY_RE = re.compile(r"^(?P<prefix>[A-Za-z0-9./_~-]+):(?P<claim>[A-Za-z][A-Za-z0-9_]*)$")
# A required key that is not a claim of the provider's own but one of AWS STS, which every request has.
STS_PREFIX = "sts"


def _text(fragment: str) -> str:
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def _codes(cell: str) -> list[str]:
    return [_text(code) for code in re.findall(r"<code\b[^>]*>(.*?)</code>", cell, re.S)]


def providers(page: str) -> list[dict]:
    """The page's rows: each provider's name, issuers without their scheme, and the condition keys required of each."""
    tables = [table for table in re.findall(r"<table\b.*?</table>", page, re.S)
              if [_text(cell) for cell in re.findall(r"<th\b[^>]*>(.*?)</th>", table, re.S)] == COLUMNS]
    if len(tables) != 1:
        raise ValueError(f"{PAGE} has no one table headed {COLUMNS}: its layout changed")
    rows = []
    for row in re.findall(r"<tr>(.*?)</tr>", tables[0], re.S):
        cells = re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)
        if not cells:
            continue
        if len(cells) != len(COLUMNS):
            raise ValueError(f"{PAGE} has a row {[_text(cell) for cell in cells]} without its {len(COLUMNS)} cells")
        name = _text(cells[0]).rstrip("*").strip()
        issuers = [URL_RE.match(url) for url in _codes(cells[1])]
        keys = [KEY_RE.match(key) for key in _codes(cells[3])]
        if not name or not issuers or not keys or None in issuers or None in keys:
            raise ValueError(f"{PAGE} gives '{name}' the URLs {_codes(cells[1])} and the keys {_codes(cells[3])}, "
                             f"which are not each one")
        required = {issuer.group("issuer"): [key.group(0) for key in keys
                                            if key.group("prefix") in (issuer.group("issuer"), STS_PREFIX)]
                    for issuer in issuers}
        if not all(required.values()) or {key for each in required.values() for key in each} \
                != {key.group(0) for key in keys}:
            raise ValueError(f"{PAGE} requires of '{name}' the keys {_codes(cells[3])}, which are not of its URLs")
        rows.append({"provider": name, "tenancyClaim": _text(cells[2]), "required": required})
    issuers = [issuer for row in rows for issuer in row["required"]]
    if not rows or len(set(issuers)) != len(issuers):
        raise ValueError(f"{PAGE} gives no provider, or one URL twice: its layout changed")
    return rows


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The IAM User Guide's table of shared OIDC providers, each row as the page gives it: a role "
                    "trusting an issuer has to evaluate one of the condition keys listed under it.",
        },
        "providers": providers(page),
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored.get("providers") != providers(page)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read the IAM User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the IAM User Guide does: run "
                  f"tools/aws/fetch_iam_shared_oidc_providers.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the IAM User Guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['providers'])} provider(s))")
    return 0


if __name__ == "__main__":
    sys.exit(main())
