#!/usr/bin/env python3
"""Vendor the Amazon API Gateway Developer Guide into tools/aws/sources/apigateway-guide.json, a source of the IAM
authorized actions table, with the URI an integration invokes a Lambda function by.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `lambdaInvokeUri`: the format of the ARN an integration invokes a Lambda function by, and the part of it the guide
  says is the REST API URI path of the Lambda action it invokes:

      When setting up the Lambda or Lambda proxy integration, you assign the Amazon Resource Name (ARN) for invoking
      the Lambda function as the integration request URI value. This ARN has the following format:
      (arn:aws:apigateway:api-region:lambda:path//2015-03-31/functions/arn:aws:lambda:lambda-region:account-id:...)

      The part after arn:aws:apigateway:api-region:lambda:path/, namely, /2015-03-31/functions/arn:aws:lambda:
      lambda-region:account-id:function:lambda-function-name/invocations, is the REST API URI path of the Lambda
      Invoke action.

Each is read from a sentence the guide words exactly so, and a guide that words one otherwise, or gives it nowhere, is
refused, so a reworded guide fails rather than giving a URI. Nothing in the output is written by hand.

Source:
    https://docs.aws.amazon.com/apigateway/latest/developerguide/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_apigateway_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_apigateway_guide.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import guide_corpus
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/apigateway/latest/developerguide/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/apigateway-guide.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("lambdaInvokeUri", "corpus")

# The sentence the guide leads the format of a Lambda integration's URI with.
INVOKE_LEAD = ("When setting up the Lambda or Lambda proxy integration, you assign the Amazon Resource Name (ARN) for "
               "invoking the Lambda function as the integration request URI value. This ARN has the following format:")
# The sentence saying which part of it is the path of the Lambda action it invokes.
INVOKE_PATH_RE = re.compile(r"^The part after (?P<prefix>arn:\S+?:path/), namely, (?P<path>/\S+), is the REST API URI "
                            r"path of the Lambda (?P<action>[A-Z][A-Za-z]+) action\.")


def lambda_invoke_uri(corpus: dict) -> dict:
    """The format of the ARN an integration invokes a Lambda function by, and its prefix, its path and the Lambda
    action the guide says that path is of. A format that is not the prefix and the path together is refused."""
    block = guide_corpus.block(corpus, INVOKE_LEAD, "a Lambda integration's URI format")
    written = "".join(block["text"].split())
    said = [statement["text"] for statement in corpus["statements"] if statement["page"] == block["page"]]
    found = guide_corpus.one(INVOKE_PATH_RE, said, "the path of a Lambda integration's URI")
    if found.group("prefix") + found.group("path") != written:
        raise ValueError(f"{block['page']} gives the format {written}, not the prefix and the path it names")
    return {"page": block["page"], "format": written, "sentence": found.group(0), "prefix": found.group("prefix"),
            "path": found.group("path"), "action": found.group("action")}


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the Amazon API Gateway Developer Guide, its statements, led lists, code blocks and "
                    "tables copied as they stand (corpus), and the format of the URI an integration invokes a Lambda "
                    "function by, with the part of it that is the REST API URI path of the Lambda action it invokes.",
        },
        "lambdaInvokeUri": lambda_invoke_uri(corpus),
        "corpus": corpus,
    }


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> dict[str, str]:
    """Every page of the guide, by URL, in its table of contents' order."""
    return guide_corpus.fetch_guide(GUIDE, fetch)


def stale(vendored: Mapping, pages: Mapping[str, str]) -> bool:
    """Whether the guide now gives something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(field) != built[field] for field in FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the guide")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon API Gateway Developer Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_apigateway_guide.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon API Gateway Developer Guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
