#!/usr/bin/env python3
"""Vendor SQS GetQueueUrl account ownership from its API reference.

The generator reads the parameter and sentence copied from this page, rather than
inferring resource ownership from botocore member documentation.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_iam_identifiers import PARAMETERS_RE, sentences, text
from fetch_sqs_redrive_permissions import fetch_url

API_PAGE = "https://docs.aws.amazon.com/AWSSimpleQueueService/latest/APIReference/API_GetQueueUrl.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sqs-owner-accounts.json"
OWNER_RE = re.compile(r"^(?:\(Optional\) )?The (?:Amazon Web Services|AWS) account ID of the account that created the queue\.")


def build(page: str) -> dict:
    parameters = PARAMETERS_RE.search(page)
    owners = [{"operation": "GetQueueUrl", "parameter": text(parameter), "sentence": sentence}
              for parameter, body in re.findall(r"<dt\b[^>]*>.*?<b>(.*?)</b>.*?</dt>\s*<dd>(.*?)</dd>",
                                                parameters.group(0) if parameters else "", re.S)
              for sentence in sentences(body) if OWNER_RE.match(sentence)]
    if not owners:
        raise ValueError(f"{API_PAGE} gives no queue-owner parameter: its layout or wording changed")
    return {"_source": {"pages": [API_PAGE],
                        "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                        "note": "Queue-owner request parameters and their API reference sentences, copied as written."},
            "owners": owners}


def fetch_all(fetch=fetch_url) -> tuple[str]:
    return (fetch(API_PAGE),)


def stale(vendored: dict, page: str) -> bool:
    return vendored.get("owners") != build(page)["owners"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
        built = build(*pages)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT} differs from the SQS API reference", file=sys.stderr)
            return 1
    else:
        OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
