#!/usr/bin/env python3
"""Vendor the policies the Amazon Redshift Database Developer Guide gives for each statement of an external schema on
the AWS Glue Data Catalog into tools/aws/sources/redshift-glue-catalog-policies.json, a source of the actions Redshift
asks the schema's role for.

The guide's page on IAM policies for Redshift Spectrum has a section "Controlling access to the AWS Glue Data Catalog"
("For example, you might want to expose only a few databases and tables to a specific IAM role"), which gives, for one
statement after another, the statement and the policy that statement needs:

    The following example query creates an external table.

        CREATE EXTERNAL TABLE example_db.example_tbl0( ... ) ...

    The following IAM policy gives the minimum permissions required to create an external table.

        {"Statement": [{"Effect": "Allow", "Action": ["glue:CreateTable"],
                        "Resource": ["arn:aws:glue:us-west-2:111122223333:catalog", ...]}]}

    https://docs.aws.amazon.com/redshift/latest/dg/c-spectrum-iam-policies.html

This script copies each of them as the page gives it: the subsection it is in, the sentence introducing its queries,
each query as written, the sentence introducing its policy, and the policy's statements, each with its actions and
resources, an account the page marks as a placeholder ({{111122223333}}) given as written inside the braces. A section
missing, a sentence with no query or policy after it, a policy that does not parse or whose statement does not allow,
or a page whose sentences do not alternate is refused, so a reworded page fails rather than leaving a statement out.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_redshift_glue_catalog_policies.py           # rewrite the vendored file
    python3 tools/aws/fetch_redshift_glue_catalog_policies.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/redshift/latest/dg/c-spectrum-iam-policies.md"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/redshift-glue-catalog-policies.json"
# What --verify compares, the file's date aside.
FIELDS = ("grants", "examples")

SECTION_RE = re.compile(r"^## Controlling access to the AWS Glue Data Catalog\n(?P<section>.*?)(?=^## |\Z)",
                        re.S | re.M)
GRANTS_RE = re.compile(r"If you use AWS Glue for your data catalog, you can apply fine-grained access control to the "
                       r"AWS Glue Data Catalog with your IAM policy\.")
SUBSECTION_RE = re.compile(r"^### (?P<title>[^\n]+)\n", re.M)
# The sentences and code blocks of a subsection, in page order.
PART_RE = re.compile(r"^(?P<query>The following example quer(?:y|ies) [^\n]*\.)[ \t]*$"
                     r"|^(?P<policy>The following IAM policy gives the minimum permissions required [^\n]*\.)[ \t]*$"
                     r"|^```(?P<language>\w*)[ \t]*\n(?P<code>.*?)^```[ \t]*$", re.S | re.M)
PLACEHOLDER_RE = re.compile(r"\{\{([^{}]*)\}\}")


def examples(section: str) -> list[dict]:
    """Each statement of the section: its queries and the policy the page gives them, in page order."""
    found = []
    titles = list(SUBSECTION_RE.finditer(section))
    for at, title in enumerate(titles):
        text = section[title.end():titles[at + 1].start() if at + 1 < len(titles) else len(section)]
        example = None
        for part in PART_RE.finditer(text):
            if part["query"]:
                if example is not None:
                    raise ValueError(f"{PAGE} has '{part['query']}' before the policy of '{example['query']}': its "
                                     "layout changed")
                example = {"section": title["title"], "query": part["query"], "statements": [], "permissions": None,
                           "policy": None}
            elif part["policy"]:
                if example is None or not example["statements"]:
                    raise ValueError(f"{PAGE} has '{part['policy']}' after no query: its layout changed")
                example["permissions"] = part["policy"]
            elif example is not None and example["permissions"] is None:
                if part["language"]:
                    raise ValueError(f"{PAGE} gives a {part['language']} block as a query of '{example['query']}': its "
                                     "layout changed")
                example["statements"].append(part["code"].strip())
            elif example is not None:
                example["policy"] = policy(example["permissions"], part["code"])
                found.append(example)
                example = None
        if example is not None:
            raise ValueError(f"{PAGE} gives no policy after '{example['query']}': its layout changed")
    if not found:
        raise ValueError(f"{PAGE} gives no statement and policy in its section on the AWS Glue Data Catalog: its "
                         "layout changed")
    return found


def policy(sentence: str, code: str) -> list[dict]:
    """The statements of the policy following the sentence, each allowing its actions on its resources."""
    try:
        document = json.loads(PLACEHOLDER_RE.sub(r"\1", code))
    except json.JSONDecodeError as e:
        raise ValueError(f"{PAGE} gives a policy after '{sentence}' that does not parse: {e}") from e
    statements = []
    for statement in document.get("Statement", []):
        actions, resources = statement.get("Action"), statement.get("Resource")
        if statement.get("Effect") != "Allow" or not isinstance(actions, list) or not isinstance(resources, list) \
                or not actions or not resources:
            raise ValueError(f"{PAGE} gives a policy after '{sentence}' whose statement {statement} allows no list "
                             "of actions on a list of resources")
        statements.append({"actions": actions, "resources": resources})
    if not statements:
        raise ValueError(f"{PAGE} gives a policy of no statement after '{sentence}'")
    return statements


def build(fetch) -> dict:
    page = fetch(PAGE)
    section = SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{PAGE} has no section \"Controlling access to the AWS Glue Data Catalog\": its layout "
                         "changed")
    grants = GRANTS_RE.search(section["section"])
    if grants is None:
        raise ValueError(f"{PAGE} no longer says the Data Catalog's access is controlled by the IAM policy: its "
                         "wording changed")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the Amazon Redshift Database Developer Guide gives each statement of an external schema on "
                    "the AWS Glue Data Catalog: the subsection it is in, the sentence introducing its queries, each "
                    "query, the sentence introducing its policy, and the policy's statements, as the page gives them.",
        },
        "grants": grants.group(0),
        "examples": examples(section["section"]),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each of the sources, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Redshift Database Developer Guide", "iam-request-resources-sync",
                                lambda built: f"{len(built['examples'])} statements")


if __name__ == "__main__":
    sys.exit(main())
