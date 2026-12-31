#!/usr/bin/env python3
"""Vendor the Apache Airflow roles an IAM policy grants on an Amazon MWAA environment into
tools/aws/sources/mwaa-airflow-roles.json, a source of the request-resources table.

AWS's Service Reference gives CreateWebLoginToken and InvokeRestApi one resource type, an Airflow role of an environment
(`role/${EnvironmentName}/${RoleName}`), and no member of either request names a role. The MWAA user guide says which
roles there are, beside a policy with the ARN they go in:

    Specify the Admin, Op, User, Viewer or the Public role in {airflow-role} to customize your level of access for the
    web token.
    https://docs.aws.amazon.com/mwaa/latest/userguide/access-policies.html

and that a caller has each of them its policies allow, one being enough:

    Amazon MWAA manages access to your environment by mapping your IAM principals to one or more of Apache Airflow's
    default roles.
    Any of the 5 default roles (such as Admin) not authorized by IAM which are added using the Apache Airflow UI will be
    removed on next user log-in.
    https://docs.aws.amazon.com/mwaa/latest/userguide/limit-access-to-dags.html

This script copies those sentences as they stand, with the roles, the placeholder they go in, and the actions and the
ARN of the policy after each. Nothing in the output is written by hand; regen_iam_request_resources.py reads it, checked
against the Service Reference.

Run from anywhere in the repo:
    python3 tools/aws/fetch_mwaa_airflow_roles.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_mwaa_airflow_roles.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/mwaa/latest/userguide/"
POLICY_PAGES = (GUIDE + "access-policies.html", GUIDE + "access-mwaa-apache-airflow-rest-api.html")
MAPPING_PAGE = GUIDE + "limit-access-to-dags.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/mwaa-airflow-roles.json"

# A paragraph, or a policy: the guide gives each policy's roles in the paragraph before it.
BLOCK_RE = re.compile(r"<p>(?P<paragraph>.*?)</p>|<pre\b[^>]*>(?P<policy>.*?)</pre>", re.S)
VALUES_RE = re.compile(r"\b(?P<sentence>(?:In the following policy sample, )?[Ss]pecify the (?P<values>\w+(?:, \w+)*,? or "
                       r"(?:the )?\w+) role in (?P<placeholder>\{[a-z-]+\}) to [^.]*\.)")
ONE_OR_MORE_RE = re.compile(r"\bAmazon MWAA manages access to your environment by mapping your IAM principals to one or "
                            r"more of Apache Airflow[’']s default roles\.")
REMOVED_RE = re.compile(r"\bAny of the (?P<count>\d+) default roles \(such as \w+\) not authorized by IAM which are added "
                        r"using the Apache Airflow UI will be removed on next user log-in\.")


def text(fragment: str) -> str:
    """A fragment of the page as text, its inline marks and comments left out and its spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<!--.*?-->|<[^>]+>", "", fragment, flags=re.S))).strip()


def policies(page: str, content: str) -> list[dict]:
    """Each policy of the page whose ARN holds the placeholder the paragraph before it gives the values of."""
    found = []
    said = None
    for block in BLOCK_RE.finditer(content):
        if block.group("paragraph") is not None:
            said = VALUES_RE.search(text(block.group("paragraph"))) or said
            continue
        if said is None:
            continue
        for statement in json.loads(text(block.group("policy")))["Statement"]:
            actions, resources = ([value] if isinstance(value, str) else value
                                  for value in (statement["Action"], statement["Resource"]))
            if len(resources) != 1 or said.group("placeholder") not in resources[0]:
                raise ValueError(f"{page} no longer follows its sentence on {said.group('placeholder')} with a policy "
                                 f"on one ARN holding it: its layout changed")
            found.append({"page": page, "sentence": said.group("sentence"), "placeholder": said.group("placeholder"),
                          "values": re.findall(r"\b(?!or\b|the\b)\w+", said.group("values")),
                          "actions": sorted(actions), "resource": resources[0]})
        said = None
    if not found or said is not None:
        raise ValueError(f"{page} no longer gives the roles of a policy before it: its layout or its wording changed")
    return found


def build(*pages: str) -> dict:
    *guides, mapping = pages
    entries = [entry for page, content in zip(POLICY_PAGES, guides, strict=True) for entry in policies(page, content)]
    paragraphs = [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", mapping, re.S)]
    mapped, removed = (next(filter(None, map(pattern.search, paragraphs)), None)
                       for pattern in (ONE_OR_MORE_RE, REMOVED_RE))
    if mapped is None or removed is None:
        raise ValueError(f"{MAPPING_PAGE} no longer says a principal has one or more of the default roles, those IAM "
                         f"authorizes: its layout or its wording changed")
    if any(len(set(entry["values"])) != int(removed.group("count")) for entry in entries):
        raise ValueError(f"{MAPPING_PAGE} counts {removed.group('count')} default roles, not as many as each policy's "
                         f"sentence names")
    return {
        "_source": {
            "pages": [*POLICY_PAGES, MAPPING_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The guide's sentences naming the values of a placeholder of the ARN in the policy after them, with "
                    "that policy's actions and ARN, and its sentences saying a principal has one or more of those "
                    "values, each its policies allow, copied as they stand.",
        },
        "entries": entries,
        "oneOrMore": mapped.group(0),
        "removed": removed.group(0),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    return tuple(fetch(page) for page in (*POLICY_PAGES, MAPPING_PAGE))


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(*pages)
    return any(vendored.get(key) != built[key] for key in ("entries", "oneOrMore", "removed"))


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
        built = build(*pages)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the MWAA user guide does: run "
                  f"tools/aws/fetch_mwaa_airflow_roles.py and then make iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the MWAA user guide")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['entries'])} entries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
