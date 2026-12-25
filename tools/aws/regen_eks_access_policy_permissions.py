#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/eks-access-policy-permissions.json, the Kubernetes permissions each Amazon EKS
access policy gives, from the EKS user guide's page reviewing them.

The page has a section for each access policy, headed by its name and giving its ARN:

    ARN – arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy
    https://docs.aws.amazon.com/eks/latest/userguide/access-policy-permissions.html

and, for most, a table of the Kubernetes API groups, resources, verbs and, in some, nonResourceURLs the policy
allows, a row for each rule. Every such section is read. Each row becomes a rule keyed as the AMP user guide prints
the rules of the access entry policy it makes for a scraper (src/main/resources/aws/aps-eks-access-entry.json): a
column's header names the one key whose letters it holds, as "Kubernetes API groups" holds apiGroups', and a table's
columns hold every key of at least one rule the AMP guide prints, as apiGroups, resources and verbs, or
nonResourceURLs and verbs. A cell's values are its code elements; an empty cell is the one empty value, which in the
API groups column is Kubernetes' core group, as the AMP guide prints it ("apiGroups": [""]). Words in parentheses after
a cell's values, as "(argocd-notifications-cm only)", limit the row to some objects of its resources: they are kept, as
printed, as the row's qualifier. A section giving its policy's permissions in words, with no table, is listed apart. A
section headed by a name an access policy's ARN can end in but giving no ARN, one whose ARN names another policy than
its heading, a table headed by other than one row of header cells alone, a header naming no key or several, columns
holding no printed rule's keys whole, a row of another width or words outside a cell's values are refused, so a
reworded page fails rather than changing the file unseen.

A section saying which access scope its policy typically has when associated to an access entry ("its access scope
is typically the cluster, rather than a Kubernetes namespace") gives the policy that scope: the first value botocore's
EKS model gives AccessScopeType that the sentence's words name, a word naming a value as it or as its plural.

The cluster creator's entry, the one EKS makes when CreateCluster's bootstrapClusterCreatorAdminPermissions is true,
comes from the EKS best practices guide's section on removing the cluster creator's cluster-admin permission:

    https://docs.aws.amazon.com/eks/latest/best-practices/identity-and-access-management.html#iam-cluster-creator

which disassociates the one access policy it names by its ARN. The creator's entry has that policy, with the access
scope the permissions page says it typically has; a section naming no access policy, or several, one the permissions
page gives no table, or one it states no typical scope for, is refused. Nothing in the output is written by hand.

The pages are live rather than a pinned dependency, so `--check` is offline: it reads the vendored file's shape, its
rules against the AMP guide's and its access scopes against the pinned botocore's AccessScopeType values. `--verify`
reads the pages again.

Run from anywhere in the repo:
    python3 tools/aws/regen_eks_access_policy_permissions.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_eks_access_policy_permissions.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_eks_access_policy_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from regen_aps_eks_access_entry import eks_enum, render, stale
from regen_aps_prometheus_apis import body, fetch_url, inline_text

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/eks-access-policy-permissions.json"
RULES_SOURCE = REPO_ROOT / "src/main/resources/aws/aps-eks-access-entry.json"
PAGE = "https://docs.aws.amazon.com/eks/latest/userguide/access-policy-permissions.html"
CREATOR_PAGE = "https://docs.aws.amazon.com/eks/latest/best-practices/identity-and-access-management.html"
CREATOR_SECTION_ID = "iam-cluster-creator"
POLICY_NAME = r"[A-Za-z0-9]+"
POLICY_ARN = r"arn:[a-z-]+:eks::aws:cluster-access-policy/(?P<name>" + POLICY_NAME + ")"
SECTION_RE = re.compile(r'<h2 id="[^"]*">(?P<heading>.*?)</h2>(?P<section>.*?)(?=<h2 |\Z)', re.S)
ARN_RE = re.compile(r"<strong>ARN</strong>\s*–\s*<code\b[^>]*>\s*(?P<arn>" + POLICY_ARN + r")\s*</code>")
POLICY_ARN_RE = re.compile(POLICY_ARN)
POLICY_NAME_RE = re.compile(POLICY_NAME)
TYPICAL_SCOPE_RE = re.compile(r"its access scope is typically (?P<scope>[^.]*)\.")
TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
HEADER_RE = re.compile(r"<th\b[^>]*>(?P<header>.*?)</th>", re.S)
ROW_RE = re.compile(r"<tr\b[^>]*>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<td\b[^>]*>(?P<cell>.*?)</td>", re.S)
CODE_RE = re.compile(r"<code\b[^>]*>(?P<code>.*?)</code>", re.S)
WORDS_RE = re.compile(r"\((?P<words>.*?)\)", re.S)
QUALIFIER = "qualifier"
TYPICAL_SCOPE = "typicalAccessScope"


def letters(words: str) -> str:
    return re.sub(r"[^a-z]", "", words.lower())


def eks_access_scope_types(botocore_data: Path | None = None) -> tuple[list[str], str]:
    """The values botocore's current EKS model gives `AccessScopeType`, and where they were read."""
    return eks_enum("AccessScopeType", botocore_data)


def typical_scope(section: str, scope_types: list[str], name: str) -> str | None:
    """The access scope a section says its policy typically has, or None when it says none."""
    stated = TYPICAL_SCOPE_RE.findall(inline_text(section))
    if len(stated) > 1:
        raise ValueError(f"{PAGE} states {len(stated)} typical access scopes for {name}: its layout changed")
    if not stated:
        return None
    for word in re.findall(r"[A-Za-z]+", stated[0]):
        named = [scope for scope in scope_types if word in (scope, scope + "s")]
        if named:
            return named[0]
    raise ValueError(f"{PAGE} states {name}'s typical access scope as \"{stated[0]}\", naming none of botocore's "
                     f"AccessScopeType values {scope_types}: its layout changed")


def rule_shapes(document: dict) -> list[list[str]]:
    """The keys each rule the AMP guide prints gives lists of values, each set of them once, in the order printed."""
    shapes: list[list[str]] = []
    for rule in document.get("accessEntryPolicy", {}).get("rules", []):
        shape = [key for key, value in rule.items() if isinstance(value, list)]
        if shape and all(set(shape) != set(known) for known in shapes):
            shapes.append(shape)
    if not shapes:
        raise ValueError(f"{RULES_SOURCE.name} prints no rule with a list of values")
    return shapes


def rule_keys(shapes: list[list[str]]) -> list[str]:
    """The keys the printed rules give lists of values, in the order they first appear."""
    return list(dict.fromkeys(key for shape in shapes for key in shape))


def holds_a_rule(keys: list[str], shapes: list[list[str]]) -> bool:
    """Whether the keys hold every key of at least one rule the AMP guide prints."""
    return any(set(shape) <= set(keys) for shape in shapes)


def column_keys(headers: list[str], shapes: list[list[str]], name: str) -> list[str]:
    """The rule key each header names: the one whose letters the header holds."""
    keys = rule_keys(shapes)
    columns = []
    for header in headers:
        named = [key for key in keys if letters(key) in letters(header)]
        if len(named) != 1:
            raise ValueError(f"{PAGE} heads a column of {name}'s table \"{header}\", which names {len(named)} of the "
                             f"rule keys {keys}, not one: its layout changed")
        columns.append(named[0])
    if len(set(columns)) != len(columns):
        raise ValueError(f"{PAGE} heads two columns of {name}'s table with the same rule key: its layout changed")
    if not holds_a_rule(columns, shapes):
        raise ValueError(f"{PAGE} heads {name}'s table with the rule keys {columns}, which hold the keys of none of "
                         f"the rules the AMP guide prints {shapes}: its layout changed")
    return columns


def cell(markup: str, name: str) -> tuple[list[str], str | None]:
    """A cell's values, the one empty value when it has none, and the words in parentheses after them, if any."""
    words = WORDS_RE.search(markup)
    qualifier = None
    if words is not None:
        qualifier = inline_text(words.group("words"))
        markup = markup[:words.start()] + markup[words.end():]
    values = [inline_text(code.group("code")) for code in CODE_RE.finditer(markup)]
    rest = inline_text(CODE_RE.sub("", markup)).replace(",", "").strip()
    if rest:
        raise ValueError(f"{PAGE} has words \"{rest}\" outside the values of a cell of {name}'s table: its layout "
                         f"changed")
    return values or [""], qualifier


def rules(table: str, shapes: list[list[str]], name: str) -> list[dict]:
    rows = [row.group("row") for row in ROW_RE.finditer(table)]
    headed = [index for index, row in enumerate(rows) if HEADER_RE.search(row)]
    if len(headed) != 1 or CELL_RE.search(rows[headed[0]]):
        raise ValueError(f"{PAGE} has {len(headed)} rows of header cells in {name}'s table, not one row of them "
                         f"alone: its layout changed")
    header = rows.pop(headed[0])
    columns = column_keys([inline_text(match.group("header")) for match in HEADER_RE.finditer(header)], shapes, name)
    found = []
    for row in rows:
        cells = [cell(match.group("cell"), name) for match in CELL_RE.finditer(row)]
        if len(cells) != len(columns):
            raise ValueError(f"{PAGE} has a row of {len(cells)} cells in {name}'s table of {len(columns)} columns: "
                             f"its layout changed")
        rule: dict = {key: values for key, (values, _) in zip(columns, cells)}
        qualifiers = [qualifier for _, qualifier in cells if qualifier is not None]
        if len(qualifiers) > 1:
            raise ValueError(f"{PAGE} qualifies a row of {name}'s table in {len(qualifiers)} cells: its layout "
                             f"changed")
        if qualifiers:
            rule[QUALIFIER] = qualifiers[0]
        found.append(rule)
    if not found:
        raise ValueError(f"{PAGE} has a table for {name} without rows: its layout changed")
    return found


def read(page: str, shapes: list[list[str]], scope_types: list[str]) -> tuple[list[dict], list[dict]]:
    """The access policies the page gives rules for, and those it describes in words, in its order."""
    tabled, worded = [], []
    for section in SECTION_RE.finditer(body(page, PAGE)):
        arn = ARN_RE.search(section.group("section"))
        name = inline_text(section.group("heading"))
        if arn is None:
            if POLICY_NAME_RE.fullmatch(name):
                raise ValueError(f"{PAGE} heads a section {name}, a name an access policy's ARN can end in, and gives "
                                 f"it no ARN: its layout changed")
            continue
        if arn.group("name") != name:
            raise ValueError(f"{PAGE} gives the section {name} the ARN {arn.group('arn')}: its layout changed")
        tables = TABLE_RE.findall(section.group("section"))
        if len(tables) > 1:
            raise ValueError(f"{PAGE} has {len(tables)} tables for {name}, not one: its layout changed")
        policy = {"name": name, "arn": arn.group("arn")}
        scope = typical_scope(section.group("section"), scope_types, name)
        if scope is not None:
            policy[TYPICAL_SCOPE] = scope
        if tables:
            tabled.append(policy | {"rules": rules(tables[0], shapes, name)})
        else:
            worded.append(policy)
    if not tabled:
        raise ValueError(f"{PAGE} gives no access policy a table of permissions: its layout changed")
    return tabled, worded


def read_creator(page: str, tabled: list[dict]) -> dict:
    """The cluster creator's entry: the one access policy the best practices section names, with its typical scope."""
    start = re.search(rf'<h[1-6] id="{CREATOR_SECTION_ID}">', body(page, CREATOR_PAGE))
    if start is None:
        raise ValueError(f"{CREATOR_PAGE} has no section {CREATOR_SECTION_ID}: its layout changed")
    markup = body(page, CREATOR_PAGE)[start.end():]
    end = re.search(r"<h[1-6][ >]", markup)
    named = sorted({found.group(0) for found in POLICY_ARN_RE.finditer(html.unescape(
        markup if end is None else markup[:end.start()]))})
    if len(named) != 1:
        raise ValueError(f"{CREATOR_PAGE}#{CREATOR_SECTION_ID} names {len(named)} access policies, not one: its "
                         f"layout changed")
    policy = next((policy for policy in tabled if policy["arn"] == named[0]), None)
    if policy is None:
        raise ValueError(f"{CREATOR_PAGE}#{CREATOR_SECTION_ID} names {named[0]}, which {PAGE} gives no table")
    if TYPICAL_SCOPE not in policy:
        raise ValueError(f"{PAGE} states no typical access scope for {policy['name']}, the cluster creator's")
    return {"policy": policy["name"], "arn": policy["arn"], "accessScope": {"type": policy[TYPICAL_SCOPE]}}


def build(page: str, creator_page: str, shapes: list[list[str]], scope_types: list[str], provenance: str) -> dict:
    tabled, worded = read(page, shapes, scope_types)
    return {
        "_source": {
            "page": PAGE,
            "creatorPage": f"{CREATOR_PAGE}#{CREATOR_SECTION_ID}",
            "rules": str(RULES_SOURCE.relative_to(REPO_ROOT)),
            "generator": "tools/aws/regen_eks_access_policy_permissions.py",
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each access policy the page gives a table of Kubernetes permissions, its rows as rules keyed as "
                    "the AMP user guide prints an access entry policy's (an empty cell is the empty value, the core "
                    "group in apiGroups; words in parentheses after a cell's values are the row's qualifier, as "
                    "printed), and each access policy the page describes in words only; with the access scope the "
                    "page says a policy typically has, as botocore's EKS model names it. The cluster creator's "
                    "entry has the access policy the best practices section names, with that policy's typical scope.",
        },
        "accessPolicies": tabled,
        "describedInWords": worded,
        "clusterCreator": read_creator(creator_page, tabled),
    }


def check(vendored: dict, shapes: list[list[str]], scope_types: list[str]) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    problems = []
    keys = rule_keys(shapes)

    def policy_problems(policy: object, where: str) -> list[str]:
        if not isinstance(policy, dict) or not isinstance(policy.get("name"), str) or not isinstance(
                policy.get("arn"), str):
            return [f"{where} is not an access policy with a name and an ARN"]
        found = ARN_RE.fullmatch(f'<strong>ARN</strong> – <code>{policy["arn"]}</code>')
        if found is None or found.group("name") != policy["name"]:
            return [f"{where} has the ARN {policy['arn']}, not an access policy ARN of {policy['name']}"]
        if TYPICAL_SCOPE in policy and policy[TYPICAL_SCOPE] not in scope_types:
            return [f"{where} has the typical access scope {policy[TYPICAL_SCOPE]!r}, none of botocore's "
                    f"AccessScopeType values {scope_types}"]
        return []

    tabled = vendored.get("accessPolicies")
    if not isinstance(tabled, list) or not tabled:
        problems.append("accessPolicies is not a list of access policies")
        tabled = []
    for index, policy in enumerate(tabled):
        problems += policy_problems(policy, f"accessPolicies[{index}]")
        policy_rules = policy.get("rules") if isinstance(policy, dict) else None
        if not isinstance(policy_rules, list) or not policy_rules:
            problems.append(f"accessPolicies[{index}] has no rules")
            continue
        for number, rule in enumerate(policy_rules):
            where = f"accessPolicies[{index}].rules[{number}]"
            if not isinstance(rule, dict) or not rule:
                problems.append(f"{where} is not a rule")
                continue
            if not holds_a_rule([key for key in rule if key != QUALIFIER], shapes):
                problems.append(f"{where} holds the keys of none of the rules the AMP guide prints")
            for key, value in rule.items():
                if key == QUALIFIER:
                    if not isinstance(value, str) or not value:
                        problems.append(f"{where} has a qualifier that is not words")
                elif key not in keys:
                    problems.append(f"{where} has the key {key}, which the AMP guide's rules do not")
                elif not isinstance(value, list) or not value or not all(isinstance(item, str) for item in value):
                    problems.append(f"{where} gives {key} no list of values")
    worded = vendored.get("describedInWords")
    if not isinstance(worded, list):
        problems.append("describedInWords is not a list of access policies")
        worded = []
    for index, policy in enumerate(worded):
        problems += policy_problems(policy, f"describedInWords[{index}]")
    creator = vendored.get("clusterCreator")
    given = next((policy for policy in tabled if isinstance(policy, dict) and isinstance(creator, dict)
                  and policy.get("name") == creator.get("policy") and policy.get("arn") == creator.get("arn")), None)
    if given is None:
        problems.append("clusterCreator does not name an access policy with rules")
    elif TYPICAL_SCOPE not in given or creator.get("accessScope") != {"type": given[TYPICAL_SCOPE]}:
        problems.append("clusterCreator's access scope is not its policy's typical one")
    return problems


def main(argv: list[str] | None = None, fetch=fetch_url, scope_types=eks_access_scope_types) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the vendored file is well formed")
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--rules", type=Path, default=RULES_SOURCE, help=argparse.SUPPRESS)
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        shapes = rule_shapes(json.loads(args.rules.read_text(encoding="utf-8")))
        if args.check:
            problems = check(json.loads(args.output.read_text(encoding="utf-8")), shapes,
                             scope_types(args.botocore_data)[0])
            for problem in problems:
                print(f"error: {problem}", file=sys.stderr)
            if problems:
                return 1
            print(f"{args.output.name}: the access policies' permissions are well formed")
            return 0
        built = build(fetch(PAGE), fetch(CREATOR_PAGE), shapes, *scope_types(args.botocore_data))
        if args.verify:
            if stale(json.loads(args.output.read_text(encoding="utf-8")), built):
                print(f"error: {args.output.name} no longer says what the EKS guides do: run "
                      f"make eks-access-policy-permissions-sync", file=sys.stderr)
                return 1
            print(f"{args.output.name} matches the EKS guides")
            return 0
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    args.output.write_text(render(built), encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(built['accessPolicies'])} access policies with rules, "
          f"{len(built['describedInWords'])} described in words, the creator's {built['clusterCreator']['policy']}) "
          f"from {PAGE} and {CREATOR_PAGE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
