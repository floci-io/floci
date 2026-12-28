#!/usr/bin/env python3
"""Vendor the AWS API request fields and IAM examples for Performance Insights."""

from __future__ import annotations

import argparse
import json
import re
import urllib.request
from pathlib import Path

API = "https://docs.aws.amazon.com/performance-insights/latest/APIReference/API_"
PAGES = {name: f"{API}{name}.md" for name in (
    "DimensionGroup", "MetricQuery", "DescribeDimensionKeys", "GetResourceMetrics",
    "GetDimensionKeyDetails", "ListAvailableResourceDimensions",
)}
PAGES["Policies"] = ("https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/"
                     "USER_PerfInsights.access-control.dimensionAccess-policy.md")
OUTPUT = Path(__file__).resolve().parent / "sources" / "pi-iam.json"
FIELD = re.compile(r'^ .*<a name="performanceinsights-(?:Type-\w+|\w+-request)-(\w+)"></a>\s*$', re.M)


def fields(page: str) -> dict[str, str]:
    """The API reference's named request parameters or structure members."""
    parts = FIELD.split(page.split("## Response Syntax", 1)[0])
    return dict(zip(parts[1::2], parts[2::2], strict=True))


def field(members: dict[str, str], pattern: str) -> tuple[str, str]:
    matches = [(name, text) for name, text in members.items() if re.search(pattern, text)]
    if len(matches) != 1:
        raise ValueError(f"expected one parameter matching {pattern!r}, found {[name for name, _ in matches]}")
    return matches[0]


def code_items(text: str) -> list[str]:
    return re.findall(r"^\+\s+`([\w.]+)`", text, re.M)


def discovery_memberships(samples: list[str]) -> dict[str, set[str]]:
    """Read the group next to each identifier in the discovery responses, including policy-filtered items."""
    memberships: dict[str, set[str]] = {}
    for sample in samples:
        body = sample[sample.index("{"):]
        # The IAM guide shows denied members as commented-out Identifier objects.
        body = re.sub(r'(?m)^([ \t]*)//[ \t]*(?=\{[ \t]*"Identifier")', r"\1", body)
        body = re.sub(r"(?m)//[^\n]*$", "", body)
        body = re.sub(r"(?m)^\s*\.{3,}\s*$", "", body)
        body = re.sub(r",(?=\s*[\]}])", "", body)
        for metric in json.loads(body)["MetricDimensions"]:
            for group in metric["Groups"]:
                for item in group["Dimensions"]:
                    memberships.setdefault(group["Group"], set()).add(item["Identifier"])
    return memberships


def dimension_memberships(reference: str, groups: str, dimensions: str, api: str,
                          policy: str) -> dict[str, list[str]]:
    sample = re.search(r"(?ms)^#### Sample Response.*?^```[^\n]*\n(.*?)^```", api)
    guide_samples = re.findall(r"(?ms)^// Response[ \t]*\n(.*?)^```", policy)
    if sample is None or not guide_samples:
        raise ValueError("the API reference and IAM guide must both show dimension discovery responses")
    memberships = discovery_memberships([sample[1], *guide_samples])
    if not memberships:
        raise ValueError("dimension discovery responses have no members")

    introduction = reference.split("\n## ", 1)[0]
    examples = re.findall(
        r"the `([\w.]+)` dimension group consists of the following dimensions:[ \t]*\n((?:\+[^\n]+\n)+)",
        introduction,
    )
    if not examples:
        raise ValueError("the DimensionGroup introduction no longer lists a group's members")
    for group, items in examples:
        members = code_items(items)
        if not members:
            raise ValueError(f"the DimensionGroup introduction has no identifiers for {group}")
        memberships.setdefault(group, set()).update(members)

    for member, group in re.findall(r"Amazon RDS returns `([\w.]+)` from the `([\w.]+)` dimension group", dimensions):
        memberships.setdefault(group, set()).add(member)
    if not memberships.keys() <= set(code_items(groups)):
        raise ValueError("dimension membership evidence names an unknown group")
    return {group: sorted(members) for group, members in sorted(memberships.items())}


def group_paths(pages: dict[str, str], page: str, path: tuple[str, ...] = ()) -> list[dict]:
    result = []
    for member, text in fields(pages[page]).items():
        place = [*path, member]
        if "Type: [DimensionGroup]" in text:
            result.append({"at": place, "type": "group"})
        elif "Type: String to string map" in text and "filter for any other dimension" in text:
            result.append({"at": place, "type": "keys"})
        elif "Type: Array of [MetricQuery]" in text:
            result.extend(group_paths(pages, "MetricQuery", (*place, "*")))
    return result


def read_pages(pages: dict[str, str]) -> dict:
    reference = pages["DimensionGroup"]
    group_fields = fields(reference)
    group, groups = field(group_fields, r"(?m)^The name of the dimension group")
    select, dimensions = field(group_fields, r"signifies that all of the dimensions in the group")
    detail_fields = fields(pages["GetDimensionKeyDetails"])
    selector, _ = field(detail_fields, r"(?m)^The name of the dimension group\.")
    requested, detail = field(detail_fields, r"returns all dimension data within the specified dimension group")
    _, identifiers = field(detail_fields, r"(?m)^The ID of the dimension group")
    group_ids = {group: member for member, group in re.findall(
        r"(?m)^\+\s+`([\w.]+)` for dimension group `([\w.]+)`", identifiers)}
    if not group_ids or any(member != f"{group}.id" for group, member in group_ids.items()):
        raise ValueError("the details request no longer lists the ID of each dimension group")
    detail_names = {}
    for line in detail.splitlines():
        if not line.startswith("+"):
            continue
        names = re.findall(r"`([\w.]+)`", line)
        if len(names) != 3 or f"{names[0]}.{names[2]}" != names[1]:
            raise ValueError(f"could not read the dimensions for the details request: {line}")
        detail_names[names[0]] = names[1:]
    if not detail_names:
        raise ValueError("the details request no longer lists its groups and dimensions")
    if not group_ids.keys() <= detail_names.keys():
        raise ValueError("the details request gives the ID of a dimension group it does not list")

    discovery_page = "ListAvailableResourceDimensions"
    selection, text = field(fields(pages[discovery_page]), r"dimensions common for all the actions")
    allowed = re.search(r"(?m)^Valid Values: `([\w |]+)`", text)
    policy = pages["Policies"]
    guide = re.search(r"[Uu]se the `(\w+)` parameter in `(\w+)`.*?as follows:\s*((?:\+[^\n]+\n)+)", policy, re.S)
    if (allowed is None or guide is None or guide.groups()[:2] != (selection, discovery_page)
            or set(code_items(guide[3])) != set(allowed[1].split(" | "))):
        raise ValueError("the API reference and IAM guide disagree on response action selection")

    key = re.search(r'"(\w+:\w+)":\s*\[\s*"db\.', policy)
    arn = re.search(r'"(arn:[^"\s]+)"', policy)
    example = re.search(r'// Request\s*(\{.*?\})', policy, re.S)
    if key is None or arn is None or example is None:
        raise ValueError("the IAM guide no longer shows the example condition, request and resource ARN")
    request = json.loads(example[1])
    example_members = {name: value for name, value in request.items() if isinstance(value, str)
                       and any(value.lower() == part.lower() for part in arn[1].split(":", 5)[-1].split("/"))}

    paths = {name: group_paths(pages, name) for name in ("DescribeDimensionKeys", "GetResourceMetrics")}
    if not all({entry["type"] for entry in rows} == {"group", "keys"} for rows in paths.values()):
        raise ValueError("the API reference no longer documents grouping and filtering for each read")
    members_by_group = dimension_memberships(reference, groups, dimensions, pages[discovery_page], policy)
    for name, member in group_ids.items():
        members_by_group[name] = sorted({*members_by_group.get(name, []), member})
    members_by_group = dict(sorted(members_by_group.items()))
    return {
        "condition": key[1],
        "arnExample": {"arn": arn[1], "request": example_members},
        "dimensions": {"group": group, "select": select, "membersByGroup": members_by_group},
        "reads": paths,
        "details": {"operation": "GetDimensionKeyDetails", "group": selector,
                    "select": requested, "dimensions": detail_names},
        "discovery": {"operation": discovery_page, "member": selection, "actions": allowed[1].split(" | ")},
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    return ({name: fetch(url) for name, url in PAGES.items()},)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    return {key: value for key, value in vendored.items() if key != "_source"} != read_pages(pages)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args()
    pages, = fetch_all()
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            raise SystemExit(f"{OUTPUT.name} differs from the AWS API reference or IAM guide")
    else:
        source = {"_source": {"pages": list(PAGES.values()), "fetcher": "tools/aws/fetch_pi_iam.py"}, **read_pages(pages)}
        OUTPUT.write_text(json.dumps(source, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
