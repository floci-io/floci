#!/usr/bin/env python3
"""Vendor which request member names the resource each Amazon EMR on EKS condition key holds the ARN of into
tools/aws/sources/emr-containers-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives StartJobRun the key `emr-containers:JobTemplateArn`, typed as an ARN, without saying
where a request carries it, and no member of the request is named as the key is. The Service Authorization
Reference's table of the keys EMR on EKS defines says what the key holds, and its table of resource types gives the
ARN of a resource of those words:

    emr-containers:JobTemplateArn  Filters access by the job template arn present in the request
    jobTemplate                    arn:${Partition}:emr-containers:${Region}:${Account}:/jobtemplates/${JobTemplateId}

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_emr-containers.html

and the EMR on EKS API reference's page on StartJobRun gives its request that resource by its ID, in the same words:

    jobTemplateId  The job template ID to be used to start the job run.

    https://docs.aws.amazon.com/emr-on-eks/latest/APIReference/API_StartJobRun.html

This script copies, for each key whose row gives it as the ARN of a resource present in the request that the API
reference's request gives by its ID, the row, the parameter with its sentence, and the resource type of the same
words whose ARN ends in that ID, each as it stands. A key whose resource the request gives as an ARN, in a member
named as the key is (`executionRoleArn`, "The execution role ARN for the job run."), needs none of this and is not
copied. Nothing in the output is written by hand; regen_request_condition_keys.py reads it to read the key from that
parameter, as the ARN of the resource of the ID it holds.

Run from anywhere in the repo:
    python3 tools/aws/fetch_emr_containers_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_emr_containers_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import first_sentence
from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_emr-containers.html"
API_PAGE = "https://docs.aws.amazon.com/emr-on-eks/latest/APIReference/API_StartJobRun.html"
PAGES = (PAGE, API_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/emr-containers-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^emr-containers:[A-Za-z]+$")
# A row giving the key as the ARN of a resource present in the request, in the resource's words.
ROW_RE = re.compile(r"^Filters access by the (?P<what>[a-z]+(?: [a-z]+)*) arn present in the request$")
# A resource type, as the first cell of a row of the page's table of resource types names it.
TYPE_RE = re.compile(r"^[a-z][A-Za-z0-9]*$")
# Each request member of the API reference's page, by the operation and the name it gives, with what it says of it.
PARAMETER_RE = re.compile(r'<dt id="emroneks-(?P<operation>[A-Za-z]+)-request-(?:uri-)?(?P<name>[A-Za-z]+)">.*?</dt>'
                          r'\s*<dd>(?P<said>.*?)</dd>', re.S)


def build(fetch) -> dict:
    page = fetch(PAGE)
    types = {name: arn for name, arn in key_rows(page, TYPE_RE, PAGE) if arn.startswith("arn:")}
    parameters = [(found.group("operation"), found.group("name"), first_sentence(found.group("said")))
                  for found in PARAMETER_RE.finditer(fetch(API_PAGE))]
    if not types or not parameters:
        raise ValueError(f"{PAGE} gives no resource types, or {API_PAGE} no request parameters: their layout changed")
    keys = []
    for key, row in key_rows(page, KEY_RE, PAGE):
        found = ROW_RE.match(row)
        if found is None:
            continue
        what = found.group("what")
        by_id = [parameter for parameter in parameters if re.match(rf"The {re.escape(what)} ID\b", parameter[2])]
        if not by_id and any(re.match(rf"The {re.escape(what)} ARN\b", said) for _, _, said in parameters):
            continue
        words = what.split()
        named = words[0] + "".join(word.capitalize() for word in words[1:])
        variable = "${" + "".join(word.capitalize() for word in words) + "Id}"
        if len(by_id) != 1 or not types.get(named, "").endswith(variable):
            raise ValueError(f"{API_PAGE} gives {len(by_id)} parameters as the {what} ID, and {PAGE} the {what} "
                             f"{types.get(named, 'no ARN')}, not one parameter and an ARN ending in {variable}: their "
                             f"layout changed")
        operation, member, said = by_id[0]
        keys.append({"key": key, "operation": operation, "member": member, "type": named, "arn": types[named],
                     "row": row, "memberSentence": said})
    if not keys:
        raise ValueError(f"{PAGE} gives no key as the ARN of a resource {API_PAGE} gives by its ID: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EMR on EKS key whose row of the Service Authorization Reference's table of condition keys "
                    "gives it as the ARN of a resource present in the request, where the API reference gives the "
                    "request that resource by its ID: the operation and the parameter the API reference names, with "
                    "its sentence, and the resource type of the same words with its ARN from the reference's table of "
                    "resource types, each copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str, api_page: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build({PAGE: page, API_PAGE: api_page}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the EMR on EKS API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
