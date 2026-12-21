#!/usr/bin/env python3
"""Vendor which AWS SDK services and operations Step Functions integrates with into
tools/aws/sources/stepfunctions-sdk-integrations.json, a source of regen_eventbridgev2_universal_targets.py.

The Step Functions Developer Guide lists each service an `aws-sdk:` integration can call, with the name its resource
ARN gives it, and under some the operations the integration does not support:

    **Amazon S3**
    Task state resource: `arn:aws:states:::aws-sdk:s3:{{[apiAction]}}`
    Exception prefix: `S3`
    **Unsupported operations:** `SelectObjectContent`

    https://docs.aws.amazon.com/step-functions/latest/dg/supported-services-awssdk.html

An EventBridge V2 universal target names its action the same way, and AWS answers it from the same index. This script
copies the ARN name of each service, and for each service the unsupported operations as the page writes them. A
service block, or a list of unsupported operations, laid out in any other way is refused, so a reworded page fails
rather than leaving an action valid that AWS refuses.

Run from anywhere in the repo:
    python3 tools/aws/fetch_stepfunctions_sdk_integrations.py           # rewrite the vendored file
    python3 tools/aws/fetch_stepfunctions_sdk_integrations.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/step-functions/latest/dg/supported-services-awssdk.md"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/stepfunctions-sdk-integrations.json"
# What --verify compares, the file's date aside.
FIELDS = ("services", "unsupportedOperations")

LIST_HEADING = "## Supported AWS SDK service integrations"
BLOCK_RE = re.compile(r"^\*\*(?P<name>[^*\n]+)\*\*  \n(?P<body>.*?)(?=\n\n|\Z)", re.M | re.S)
RESOURCE_RE = re.compile(r"^Task state resource: `arn:aws:states:::aws-sdk:(?P<service>[a-z0-9]+):\{\{\[apiAction\]\}\}`",
                         re.M)
RESOURCE_LINE_RE = re.compile(r"^Task state resource:", re.M)
UNSUPPORTED_RE = re.compile(r"^\*\*Unsupported operations:\*\* (?P<operations>`[A-Za-z0-9]+`(?:, `[A-Za-z0-9]+`)*)$",
                            re.M)


def integrations(page: str) -> tuple[list[str], dict[str, list[str]]]:
    """The ARN name of each service the page lists, and the operations it lists as unsupported for each service that
    has any."""
    if LIST_HEADING not in page:
        raise ValueError(f"{PAGE} has no '{LIST_HEADING}' section: its layout changed")
    listed = page.split(LIST_HEADING, 1)[1]
    services: list[str] = []
    unsupported: dict[str, list[str]] = {}
    for block in BLOCK_RE.finditer(listed):
        resource = RESOURCE_RE.search(block.group("body"))
        if resource is None:
            if block.group("name") != "Important":
                raise ValueError(f"{PAGE} lists '{block.group('name')}' with no task state resource: its layout "
                                 f"changed")
            continue
        service = resource.group("service")
        if service in services:
            raise ValueError(f"{PAGE} lists the service name {service} twice")
        services.append(service)
        if "Unsupported operations" in block.group("body"):
            found = UNSUPPORTED_RE.search(block.group("body"))
            if found is None:
                raise ValueError(f"{PAGE} lists the unsupported operations of '{block.group('name')}' in a layout "
                                 f"it did not use: its layout changed")
            unsupported[service] = sorted(re.findall(r"`([A-Za-z0-9]+)`", found.group("operations")))
    if len(RESOURCE_LINE_RE.findall(listed)) != len(services):
        raise ValueError(f"{PAGE} gives a task state resource outside a service heading it reads: its layout changed")
    if listed.count("Unsupported operations") != len(unsupported):
        raise ValueError(f"{PAGE} lists unsupported operations outside a service it gives a task state resource: its "
                         f"layout changed")
    if not services:
        raise ValueError(f"{PAGE} lists no service: its layout changed")
    return sorted(services), dict(sorted(unsupported.items()))


def build(fetch) -> dict:
    services, unsupported = integrations(fetch(PAGE))
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The name each AWS SDK service integration of Step Functions is called by in its task state "
                    "resource, and the operations the page lists as unsupported for each, as it writes them.",
        },
        "services": services,
        "unsupportedOperations": unsupported,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Step Functions Developer Guide", "aws-data-sync-botocore",
                                lambda built: f"{len(built['services'])} services")


if __name__ == "__main__":
    sys.exit(main())
