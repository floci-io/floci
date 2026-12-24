#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/aps-eks-access-entry.json, the access entry Amazon Managed Service for Prometheus
makes for a scraper on the Amazon EKS cluster it scrapes, from the AMP user guide's managed collector page.

The page's "Configure Amazon EKS for scraper access with access entries" section names the authentication modes a
cluster needs for it, and prints the access entry policy AMP generates:

    The cluster authentication mode must be set to either API or API_AND_CONFIG_MAP.

    ... any scrapers you create through the Amazon Managed Service for Prometheus API or CLI or through the Amazon
    EKS console will automatically have the correct access entry policy created for you, and the scrapers will have
    access to your cluster.

    Access entry policy created

    When you create a scraper and let Amazon Managed Service for Prometheus generate an access entry policy for you,
    it generates the following policy. ...

    https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-collector-how-to.html

The modes are copied from the sentence and each must be one botocore's EKS model gives `AuthenticationMode`; the
policy is the section's code block, read as the JSON it prints. A section without the sentence or the policy, a mode
EKS doesn't have, or a policy without rules is refused, so a reworded page fails rather than changing the file
unseen. Nothing in the output is written by hand.

The page is live rather than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and
`--verify` reads the page again.

Run from anywhere in the repo:
    python3 tools/aws/regen_aps_eks_access_entry.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_aps_eks_access_entry.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_aps_eks_access_entry.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from regen_aps_prometheus_apis import body, fetch_url
from regen_partitions import resolve_botocore_data, service_model, version_dirs
from request_shapes import load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/aps-eks-access-entry.json"
PAGE = "https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-collector-how-to.html"
SECTION_ID = "AMP-collector-eks-access-entry-setup"
SECTION_RE = re.compile(rf'<h3 id="{SECTION_ID}">.*?</h3>(?P<section>.*?)(?=<h[23] |\Z)', re.S)
MODE = r"[A-Z][A-Z_]*"
MODES_RE = re.compile(rf"The cluster authentication mode must be set to either (?P<modes>{MODE}(?:, {MODE})*,? or "
                      rf"{MODE})\.")
POLICY_RE = re.compile(r"<p><b>Access entry policy created</b></p>.*?<pre\b[^>]*>(?P<pre>.*?)</pre>", re.S)
CODE_RE = re.compile(r"<code\b[^>]*>(?P<code>.*?)</code>", re.S)


def text(markup: str) -> str:
    """The markup's text, its tags taken off and its runs of white space made one space."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", markup))).strip()


def section(page: str) -> str:
    found = SECTION_RE.search(body(page, PAGE))
    if found is None:
        raise ValueError(f"{PAGE} has no section {SECTION_ID}: its layout changed")
    return found.group("section")


def read_modes(page: str, known: set[str]) -> list[str]:
    """The authentication modes the section's sentence names, each one EKS has."""
    found = MODES_RE.search(text(section(page)))
    if found is None:
        raise ValueError(f"{PAGE} no longer says which authentication modes the cluster must have: its layout changed")
    modes = re.split(r",? or |, ", found.group("modes"))
    unknown = [mode for mode in modes if mode not in known]
    if unknown:
        raise ValueError(f"{PAGE} names the authentication modes {unknown}, which botocore's EKS model doesn't have")
    return modes


def read_policy(page: str) -> dict:
    """The access entry policy the section prints, as the JSON it is."""
    policy = POLICY_RE.search(section(page))
    code = CODE_RE.search(policy.group("pre")) if policy else None
    if code is None:
        raise ValueError(f"{PAGE} has no access entry policy in its section {SECTION_ID}: its layout changed")
    try:
        document = json.loads(html.unescape(re.sub(r"<[^>]+>", "", code.group("code"))))
    except json.JSONDecodeError as e:
        raise ValueError(f"{PAGE} prints an access entry policy that is not JSON ({e}): its layout changed") from e
    problems = policy_problems(document)
    if problems:
        raise ValueError(f"{PAGE} prints an access entry policy that {problems[0]}: its layout changed")
    return document


def policy_problems(policy: object) -> list[str]:
    """What keeps a document from being an access entry policy as the page prints one: a list of rule objects."""
    if not isinstance(policy, dict) or not isinstance(policy.get("rules"), list) or not policy["rules"]:
        return ["has no rules"]
    return [f"has a rule {index} that is not an object" for index, rule in enumerate(policy["rules"])
            if not isinstance(rule, dict) or not rule]


def eks_enum(shape: str, botocore_data: Path | None = None) -> tuple[list[str], str]:
    """The values botocore's current EKS model gives the enum `shape`, in its order, and where they were read."""
    data, provenance = resolve_botocore_data(botocore_data)
    model = load_model(data, version_dirs(data / "eks")[-1])
    return list(model["shapes"][shape]["enum"]), provenance


def eks_authentication_modes(botocore_data: Path | None = None) -> tuple[set[str], str]:
    """The values botocore's current EKS model gives `AuthenticationMode`, and where they were read."""
    modes, provenance = eks_enum("AuthenticationMode", botocore_data)
    return set(modes), provenance


def build(page: str, known: set[str], provenance: str) -> dict:
    return {
        "_source": {
            "page": f"{PAGE}#{SECTION_ID}",
            "generator": "tools/aws/regen_aps_eks_access_entry.py",
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The authentication modes the section says a cluster needs for AMP to make a scraper's access "
                    "entry, each one botocore's EKS model gives AuthenticationMode, and the access entry policy the "
                    "section prints, as it prints it.",
        },
        "authenticationModes": read_modes(page, known),
        "accessEntryPolicy": read_policy(page),
    }


def check(vendored: dict) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    problems = []
    modes = vendored.get("authenticationModes")
    if not isinstance(modes, list) or not modes or not all(
            isinstance(mode, str) and re.fullmatch(MODE, mode) for mode in modes):
        problems.append("authenticationModes is not a list of authentication modes")
    problems += [f"the access entry policy {problem}" for problem in policy_problems(vendored.get("accessEntryPolicy"))]
    return problems


def stale(vendored: dict, built: dict) -> bool:
    """Whether the page now gives something other than the vendored file, its source and date aside."""
    def facts(document: dict) -> dict:
        return {key: value for key, value in document.items() if key != "_source"}
    return facts(vendored) != facts(built)


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


def main(argv: list[str] | None = None, fetch=fetch_url, modes=eks_authentication_modes) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the vendored file is well formed")
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        if args.check:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            problems = check(vendored)
            for problem in problems:
                print(f"error: {problem}", file=sys.stderr)
            if problems:
                return 1
            print(f"{args.output.name}: the scraper access entry is well formed")
            return 0
        known, provenance = modes(args.botocore_data)
        built = build(fetch(PAGE), known, provenance)
        if args.verify:
            if stale(json.loads(args.output.read_text(encoding="utf-8")), built):
                print(f"error: {args.output.name} no longer says what the AMP user guide does: run "
                      f"make aps-eks-access-entry-sync", file=sys.stderr)
                return 1
            print(f"{args.output.name} matches the AMP user guide")
            return 0
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    args.output.write_text(render(built), encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(built['authenticationModes'])} modes, "
          f"{len(built['accessEntryPolicy']['rules'])} rules) from {PAGE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
