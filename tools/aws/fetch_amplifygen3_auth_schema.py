#!/usr/bin/env python3
"""Vendor the JSON Schema of the sign-in settings of an AWS Amplify Gen 3 backend into
src/main/resources/amplifygen3/auth-config.schema.json, which Gen3AuthSettings checks a deployment's settings with.

The AWS CLI (Apache-2.0) ships it for "aws amplifygen3 local run", derived from the service's own AuthConfiguration
shape, which botocore only has as a string:

    https://github.com/aws/aws-cli/tree/2.44.9/awscli/customizations/amplifygen3/local

It is read at a release, so it never changes: to take a newer one, change the release here and run the script again.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_amplifygen3_auth_schema.py           # rewrite the vendored file
    python3 tools/aws/fetch_amplifygen3_auth_schema.py --verify  # online: the vendored file is the source's
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

from vendored_sources import fetch_url

SOURCE = ("https://raw.githubusercontent.com/aws/aws-cli/2.44.9/awscli/customizations/amplifygen3/local/"
          "auth-config.schema.json")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/amplifygen3/auth-config.schema.json"


def main(argv: list[str] | None = None, fetch=fetch_url, output: Path = OUTPUT) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file is the source's")
    args = parser.parse_args(argv)
    try:
        text = fetch(SOURCE)
    except OSError as e:
        print(f"error: could not read the schema ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if not output.exists() or output.read_text(encoding="utf-8") != text:
            print(f"error: {output.name} is not its source: run make amplifygen3-auth-schema-sync", file=sys.stderr)
            return 1
        return 0
    output.write_text(text, encoding="utf-8")
    print(f"wrote {output.name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
