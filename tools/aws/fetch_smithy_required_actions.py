#!/usr/bin/env python3
"""Vendor the actions AWS's Smithy API models say each operation requires into
tools/aws/sources/smithy-required-actions.json, a source of the IAM tables.

The Service Reference lists every action an operation may be authorized by (`AuthorizedActions`), flat, and botocore,
generated from AWS's Smithy models, drops the models' IAM traits. The models keep them: an operation's
`aws.iam#requiredActions`, or the `requiredActions` of its `aws.iam#iamAction`, names the actions a call needs beside
its own:

    https://github.com/aws/api-models-aws   (Apache-2.0, models/<service>/service/<version>/<service>-<version>.json)

They say an action is needed, not when: the Lambda developer guide makes lambda:PassNetworkConnector, which a model
requires, needed only where a request sets `egressNetworkConnectorArn`. So the generator checks nothing on them alone;
it marks which of the actions it reads no trigger for a model requires (`unreadActions`).

This script reads every model of the repository's main branch, from its archive, and copies each operation's required
actions, by the namespace its service's `aws.api#service` trait gives (`arnNamespace`) and the operation's name.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_smithy_required_actions.py           # rewrite the vendored file from the models
    python3 tools/aws/fetch_smithy_required_actions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import io
import json
import os
import re
import sys
import tarfile
import urllib.parse
import urllib.request
from collections.abc import Mapping
from datetime import datetime, timezone
from pathlib import Path
from typing import Iterator

REPOSITORY = "https://github.com/aws/api-models-aws"
ARCHIVE = "https://codeload.github.com/aws/api-models-aws/tar.gz/refs/heads/main"
COMMIT = "https://api.github.com/repos/aws/api-models-aws/commits/main"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/smithy-required-actions.json"

# The commit is read from api.github.com, which limits an anonymous request per address: a shared runner's address is
# often over its limit, and the read fails with "403 rate limit exceeded". GITHUB_TOKEN, when the environment has it, is
# sent to api.github.com over https and to no other host, including a host a redirect names. Its value is never printed.
GITHUB_API_HOST = "api.github.com"


def github_auth_headers(url: str, environ: Mapping[str, str] | None = None) -> dict[str, str]:
    """The Authorization header for `url`: the environment's GITHUB_TOKEN, when `url` is an https URL on
    api.github.com, and nothing otherwise."""
    token = (os.environ if environ is None else environ).get("GITHUB_TOKEN", "")
    parts = urllib.parse.urlsplit(url)
    if not token or parts.scheme != "https" or parts.hostname != GITHUB_API_HOST:
        return {}
    return {"Authorization": f"Bearer {token}"}


class _DropAuthorizationOnOtherHosts(urllib.request.HTTPRedirectHandler):
    """Follows a redirect as urllib does, but without the Authorization header when the redirect names another host."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        new = super().redirect_request(req, fp, code, msg, headers, newurl)
        if new is not None and urllib.parse.urlsplit(newurl).hostname != urllib.parse.urlsplit(req.full_url).hostname:
            new.remove_header("Authorization")
        return new


_OPENER = urllib.request.build_opener(_DropAuthorizationOnOtherHosts)

# A model in the archive, under its top directory: models/<service>/service/<version>/<service>-<version>.json.
MODEL_RE = re.compile(r"^[^/]+/models/[^/]+/service/[^/]+/[^/]+\.json$")
ACTION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9*]+$")


def arn_namespace(model: dict) -> str | None:
    """The ARN namespace a model's service names, None where it names none."""
    namespaces = {shape["traits"]["aws.api#service"].get("arnNamespace") for shape in model.get("shapes", {}).values()
                  if shape.get("type") == "service" and "aws.api#service" in shape.get("traits", {})}
    namespaces.discard(None)
    return namespaces.pop() if len(namespaces) == 1 else None


def required_actions(model: dict) -> dict[str, list[str]]:
    """Each operation of a model whose IAM traits name actions it requires, by `<arnNamespace>:<Operation>`; none for
    a model whose service names no ARN namespace."""
    namespace = arn_namespace(model)
    if namespace is None:
        return {}
    found: dict[str, list[str]] = {}
    for shape_id, shape in model["shapes"].items():
        if shape.get("type") != "operation":
            continue
        traits = shape.get("traits", {})
        actions = set(traits.get("aws.iam#requiredActions", []))
        actions |= set(traits.get("aws.iam#iamAction", {}).get("requiredActions", []))
        if not actions:
            continue
        unknown = sorted(action for action in actions if not ACTION_RE.match(action))
        if unknown:
            raise ValueError(f"{shape_id} requires {unknown}, which are no actions: the models' traits changed")
        found[f"{namespace}:{shape_id.split('#', 1)[1]}"] = sorted(actions)
    return found


def models(archive: bytes) -> Iterator[tuple[str, dict]]:
    """Every model the archive holds, with its path in the repository."""
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r:gz") as tar:
        for member in tar:
            if member.isfile() and MODEL_RE.match(member.name):
                yield member.name.split("/", 1)[1], json.load(tar.extractfile(member))


def read_archive(archive: bytes) -> dict[str, list[str]]:
    """Each operation's required actions, over every model the archive holds."""
    found: dict[str, set[str]] = {}
    for _, model in models(archive):
        for operation, actions in required_actions(model).items():
            found.setdefault(operation, set()).update(actions)
    if not found:
        raise ValueError(f"{ARCHIVE} holds no model requiring an action: its layout changed")
    return {operation: sorted(actions) for operation, actions in sorted(found.items())}


def build(archive: bytes, commit: str) -> dict:
    return {
        "_source": {
            "repository": REPOSITORY,
            "commit": commit,
            "license": "Apache-2.0",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each operation's aws.iam#requiredActions and aws.iam#iamAction requiredActions, by the ARN "
                    "namespace of its model's service and its name, copied as the models give them.",
        },
        "requiredActions": read_archive(archive),
    }


def fetch_url(url: str, accept: str | None = None) -> bytes:
    headers = {"User-Agent": "floci-tools", **({"Accept": accept} if accept else {}), **github_auth_headers(url)}
    with _OPENER.open(urllib.request.Request(url, headers=headers), timeout=300) as response:
        return response.read()


def fetch_all(fetch=fetch_url) -> tuple[bytes, str]:
    """The archive of the models' main branch, and the commit it is of."""
    commit = fetch(COMMIT, "application/vnd.github.sha").decode("ascii").strip()
    return fetch(f"{ARCHIVE[:ARCHIVE.rindex('/refs/')]}/{commit}"), commit


def stale(vendored: dict, archive: bytes, commit: str) -> bool:
    """Whether the models now give something other than the vendored file, its commit and date aside."""
    return vendored.get("requiredActions") != build(archive, commit)["requiredActions"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the models")
    args = parser.parse_args(argv)
    try:
        archive, commit = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Smithy API models ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, archive, commit):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Smithy API models do: run "
                  f"tools/aws/fetch_smithy_required_actions.py and then make iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Smithy API models")
        return 0
    built = build(archive, commit)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['requiredActions'])} operations, at {commit[:10]})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
