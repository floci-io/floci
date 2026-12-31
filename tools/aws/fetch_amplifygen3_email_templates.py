#!/usr/bin/env python3
"""Vendor the emails of the sign-in of an AWS Amplify Gen 3 backend into
src/main/resources/amplifygen3/email-templates.json: each email's built-in English template, the variables a template
of an app must and may use, and the languages one can be written in. Beside it, for Gen3EmailTemplatesTest, go the
CLI's test cases, whose answers are those of the service.

The AWS CLI (Apache-2.0) has them for "aws amplifygen3 templates scaffold" and "validate", kept equal to the service's:

    https://github.com/aws/aws-cli/blob/2.44.9/awscli/customizations/amplifygen3/email_templates.py

That module builds the templates, so this runs it, and only when it is byte for byte the one whose digest is below. To
take a newer release, read its module, then change the release and the digest here and run the script again. Nothing in
the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_amplifygen3_email_templates.py           # rewrite the vendored file
    python3 tools/aws/fetch_amplifygen3_email_templates.py --verify  # online: the vendored file is the source's
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

from vendored_sources import fetch_url

RELEASE = "https://raw.githubusercontent.com/aws/aws-cli/2.44.9/"
SOURCE = RELEASE + "awscli/customizations/amplifygen3/email_templates.py"
CASES = RELEASE + "tests/unit/customizations/amplifygen3/testdata/email_template_vectors.json"
SHA256 = "0b2b7acfedfafcd47f70883e214beaf7838a8769504d47224cadd8ba2531f826"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/amplifygen3/email-templates.json"
CASES_OUTPUT = REPO_ROOT / "src/test/resources/amplifygen3/email-template-vectors.json"


def render(source: str, sha256: str = SHA256) -> str:
    """The vendored file for the text of the module."""
    digest = hashlib.sha256(source.encode("utf-8")).hexdigest()
    if digest != sha256:
        raise ValueError(f"the module has the digest {digest}, not the one that was read")
    module: dict = {"__name__": "email_templates"}
    exec(compile(source, "email_templates.py", "exec"), module)  # noqa: S102 - pinned by its digest
    templates = module["builtin_templates"]()
    flows = {flow: {"required": list(spec.required), "optional": list(spec.optional), "template": templates[flow]}
             for flow, spec in module["FLOW_SPECS"].items()}
    return json.dumps({"locales": list(module["TEMPLATE_LOCALES"]), "flows": flows}, indent=2,
                      ensure_ascii=False) + "\n"


def main(argv: list[str] | None = None, fetch=fetch_url, output: Path = OUTPUT,
         cases: Path = CASES_OUTPUT, sha256: str = SHA256) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file is the source's")
    args = parser.parse_args(argv)
    try:
        texts = {output: render(fetch(SOURCE), sha256), cases: fetch(CASES)}
    except (OSError, ValueError) as e:
        print(f"error: could not read the templates ({e})", file=sys.stderr)
        return 2
    if args.verify:
        for path, text in texts.items():
            if not path.exists() or path.read_text(encoding="utf-8") != text:
                print(f"error: {path.name} is not its source: run make amplifygen3-email-templates-sync",
                      file=sys.stderr)
                return 1
        return 0
    for path, text in texts.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        print(f"wrote {path.name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
