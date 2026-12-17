#!/usr/bin/env python3
"""Vendor the query parameters an EC2 Instance Connect Endpoint tunnel request carries, and the keys AWS says are the
tunnel's own, into tools/aws/sources/ec2-instance-connect-tunnel-parameters.json, a source of the request condition key
table.

AWS's Service Reference gives OpenTunnel's resource, the endpoint, the keys `ec2-instance-connect:remotePort`,
`ec2-instance-connect:privateIpAddress` and `ec2-instance-connect:maxTunnelDuration`. The EC2 user guide's page on
the endpoint's permissions says they are the tunnel's, in the section on the action:

    The ec2-instance-connect:OpenTunnel action grants permission to establish a TCP connection to an instance ...
    Conditions
      ec2-instance-connect:remotePort – The port on the instance that can be used to establish a TCP connection. ...

    https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/permissions-for-ec2-instance-connect-endpoint.html

botocore does not model the operation: it is a WebSocket upgrade to a presigned URL, not an API call. The AWS CLI
builds that URL, in its EC2 Instance Connect customization (Apache-2.0, https://github.com/aws/aws-cli):

    qs_components = {
        "instanceConnectEndpointId": self.instance_connect_endpoint_id,
        "remotePort": self.remote_port,
        "privateIpAddress": self.instance_private_ip,
    }
    if self.max_tunnel_duration:
        qs_components["maxTunnelDuration"] = self.max_tunnel_duration
    ...
        operation_name="openTunnel",

    https://raw.githubusercontent.com/aws/aws-cli/v2/awscli/customizations/ec2instanceconnect/eicesigner.py

This script copies the operation the CLI signs the URL for and the name of each query parameter it puts in it, in
order, as the file gives them; and each key of the guide's list of conditions on the action whose description is of
the TCP connection the action establishes, with the description, as it stands. Nothing in the output is written by
hand; regen_request_condition_keys.py reads each of those keys from the one parameter named as the key is, as a
member of the operation's query string.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eic_tunnel_parameters.py           # rewrite the vendored file from the CLI's source
    python3 tools/aws/fetch_eic_tunnel_parameters.py --verify  # online: the file still says what the source does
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

PAGE = "https://raw.githubusercontent.com/aws/aws-cli/v2/awscli/customizations/ec2instanceconnect/eicesigner.py"
GUIDE = "https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/permissions-for-ec2-instance-connect-endpoint.html"
PAGES = (PAGE, GUIDE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ec2-instance-connect-tunnel-parameters.json"

# The query string components the presigned URL is built from: the literal that opens them, and each one added after.
COMPONENTS_RE = re.compile(r"qs_components = \{(?P<literal>[^}]*)\}")
LITERAL_NAME_RE = re.compile(r'^\s*"(?P<name>[A-Za-z]+)":', re.M)
ADDED_NAME_RE = re.compile(r'qs_components\["(?P<name>[A-Za-z]+)"\] =')
# The operation the URL is signed for.
OPERATION_RE = re.compile(r'operation_name="(?P<operation>[A-Za-z]+)"')
# The guide's section on the action, up to the next, and the sentence that opens it.
SECTION_RE = re.compile(r'<h2 id="iam-OpenTunnel">(?P<section>.*?)(?=<h2|$)', re.S)
ACTION_RE = re.compile(r"^The ec2-instance-connect:(?P<action>[A-Za-z]+) action grants permission to establish a TCP "
                       r"connection\b")
# An item of the section's list of conditions: a key, and a description of the TCP connection.
CONDITION_RE = re.compile(r"^(?P<key>ec2-instance-connect:[A-Za-z]+) – (?P<row>The .*\bTCP connection\b.*)$")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def tunnel_keys(guide: str) -> tuple[str, list[dict]]:
    """The action the guide's section on OpenTunnel is about, and each key of its conditions of the tunnel."""
    section = SECTION_RE.search(guide)
    paragraphs = [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", section.group("section"), re.S)] \
        if section else []
    action = ACTION_RE.match(paragraphs[0]) if paragraphs else None
    if action is None:
        raise ValueError(f"{GUIDE} has no section on the action that establishes a TCP connection: its layout changed")
    keys = [{"key": found.group("key"), "row": found.group("row")}
            for found in map(CONDITION_RE.match, paragraphs[1:]) if found]
    if not keys:
        raise ValueError(f"{GUIDE} lists no condition of the TCP connection: its layout changed")
    return action.group("action"), keys


def build(fetch) -> dict:
    source = fetch(PAGE)
    components, operation = COMPONENTS_RE.search(source), OPERATION_RE.search(source)
    if components is None or operation is None:
        raise ValueError(f"{PAGE} builds no presigned URL from query string components: its layout changed")
    parameters = LITERAL_NAME_RE.findall(components.group("literal")) + ADDED_NAME_RE.findall(source)
    if not parameters or len(set(parameters)) != len(parameters):
        raise ValueError(f"{PAGE} names its query parameters as {parameters}: its layout changed")
    action, keys = tunnel_keys(fetch(GUIDE))
    if action.lower() != operation.group("operation").lower():
        raise ValueError(f"{GUIDE} gives the conditions of {action}, and {PAGE} signs {operation.group('operation')}")
    return {
        "_source": {
            "page": PAGE,
            "guide": GUIDE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The operation the AWS CLI signs an EC2 Instance Connect Endpoint tunnel URL for, and each query "
                    "parameter it puts in the URL, in order, copied as the file gives them; and each condition the "
                    "guide's section on the action gives of the TCP connection it establishes, with its "
                    "description, copied as it stands.",
        },
        "operation": operation.group("operation"),
        "parameters": parameters,
        "keys": keys,
    }


def stale(vendored: dict, page: str, guide: str) -> bool:
    """Whether the CLI's source or the guide now gives something other than the vendored file, its date aside."""
    built = build({PAGE: page, GUIDE: guide}.__getitem__)
    return any(vendored.get(field) != built[field] for field in ("operation", "parameters", "keys"))


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the source")
    args = parser.parse_args(argv)
    try:
        page, guide = fetch(PAGE), fetch(GUIDE)
    except OSError as e:
        print(f"error: could not read the AWS CLI's source or the EC2 user guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page, guide):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the AWS CLI's source and the EC2 user "
                  f"guide do: run tools/aws/fetch_eic_tunnel_parameters.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS CLI's source and the EC2 user guide")
        return 0
    built = build({PAGE: page, GUIDE: guide}.__getitem__)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['parameters'])} parameters)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
