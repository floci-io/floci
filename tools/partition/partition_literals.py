#!/usr/bin/env python3
"""Keep hardcoded AWS-partition assumptions in src/main from growing back.

Floci is moving from a commercial-only (`aws`) emulator to one that serves every AWS
partition (`aws-cn`, `aws-us-gov`, the ISO partitions, `aws-eusc`). The blockers are
string literals that bake the commercial partition into a code path: an `arn:aws:`
prefix, an `amazonaws.com` host, a Route 53 hosted zone that only exists in one
partition, a hand-rolled `arn:aws[a-z-]*:` or `arn:[^:]+:` regex that recognises some
partitions but not others, or more than a partition. Each one is a silent bug in a non-commercial deployment, and each one is
trivial to add by accident, because the literal is exactly what an `aws` deployment
prints.

It also counts ARNs handled by hand, which name no partition but bypass the helpers that
get every partition right: an ARN concatenated from `"arn:"` (`arn-concat`), a
`startsWith("arn:")` probe (`arn-probe`), a `split(":")` of an ARN-named value (`arn-split`), a
substring probe for an ARN segment (`arn-contains`), an ARN-named value cut at its last `/` or `:`
(`arn-slice`), an ARN minted through a format string or a builder (`arn-format`) and a global
service's ARN minted with a Region (`global-arn-region`). A category starts with its existing
sites recorded in the baseline, which only shrink.

This script inventories those literals in `src/main/java` by category and gates them
against a checked-in per-file baseline (`baseline.tsv`):

- a literal in a file the baseline does not know fails (new files start clean);
- a file whose count grew fails;
- a file whose count dropped also fails, until the baseline is regenerated, so the
  "N remaining" number stays exact and the drop is visible in the PR diff.

Comments never count. A literal that is genuinely partition-invariant is excused in one
of two ways, both of which must state a reason: an entry in `allowlist.yaml` (a whole
file, or a regex matched against the source line with its comments removed, so a comment
never excuses the code beside it), or a trailing `// partition-literal: <reason>` comment on
the line. `// partition-literal[arn-regex]: <reason>` (or `[arn-regex,arn-slice]`) excuses only
the categories it names; with no bracket the escape covers every category on the line. The
audit always prints the escapes so they are reviewed, not forgotten.

Run from anywhere in the repo:
    python3 tools/partition/partition_literals.py                   # per-package audit
    python3 tools/partition/partition_literals.py --check           # CI gate against baseline.tsv
    python3 tools/partition/partition_literals.py --write-baseline  # regenerate baseline.tsv
"""
from __future__ import annotations

import argparse
import re
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from java_sources import PACKAGE_DIR, SOURCE_ROOT as SOURCE_DIR  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE_ROOT = REPO_ROOT / SOURCE_DIR
PACKAGE_ROOT = REPO_ROOT / PACKAGE_DIR
TOOL_DIR = Path(__file__).resolve().parent
ALLOWLIST = TOOL_DIR / "allowlist.yaml"
BASELINE = TOOL_DIR / "baseline.tsv"

ESCAPE_RE = re.compile(
    r"//\s*partition-literal(?:\[(?P<categories>[^\]]*)\])?:\s*(?P<reason>\S.*?)\s*$")

REGION_PREFIXES = "us|eu|ap|ca|sa|me|af|il|mx|cn|us-gov|us-iso|us-isob|eu-isoe|us-isof|eusc-de"

# A dot in a host, as written or escaped for a Java regex (amazonaws\\.com).
DOT = r"\\*\."

# An identifier whose name says it holds an ARN: arn, arnParts, roleArn, getArn(), resourceARN,
# ROLE_ARN. An upper-case ARN counts only as a word of its own, so WARNING does not.
ARN_NAME = r"\b(?:arn\w*|\w*(?:Arn|(?<![A-Z])ARN(?![A-Z]))\w*)(?:\(\s*\))?"

# One call argument: no top-level comma, with string literals and one level of nested calls.
ARGUMENT = r'(?:[^(),;"]|"[^"]*"|\([^()]*\))*'


class Escape(str):
    """An escape comment's reason, plus the categories it is limited to (empty: every category)."""

    categories: frozenset = frozenset()

    def covers(self, category: str) -> bool:
        return not self.categories or category in self.categories


@dataclass(frozen=True)
class Category:
    name: str
    regex: re.Pattern
    gated: bool
    description: str
    # "literal" runs the regex over each string literal's content; "code" over the whole source
    # with comments and text blocks blanked, for a partition bug that is a call shape rather than a
    # literal, even one split across lines.
    scope: str = "literal"


# Regexes run against the content of one string literal (one line of a text block), never
# against comments. Order is the audit column order.
CATEGORIES: tuple[Category, ...] = (
    Category(
        "arn-literal",
        re.compile(r"\barn:aws(?:-[a-z]+)*:"),
        True,
        "an ARN prefix naming one partition (arn:aws:, arn:aws-cn:, ...); mint through AwsArnUtils",
    ),
    Category(
        "arn-regex",
        # "arn:" followed by regex syntax where the partition goes: a class, a group, a quantified
        # wildcard or an escape class, with or without a leading "aws" (arn:aws[a-z-]*, arn:aws(-cn)?).
        # A pattern built from PARTITION_REGEX has nothing after "arn:" in its literal, so it never
        # matches; neither does prose (arn:partition:service) or a template (arn:${AWS::Partition}).
        re.compile(r"arn:(?:aws(?:-[a-z]+)*(?=\\)|(?:aws(?:-[a-z]+)*)?(?=[\[(]|\.[*+?{]|\\+[wWsSdDpP]))"),
        True,
        "a hand-rolled regex for the partition segment of an ARN; build the pattern from "
        "AwsArnUtils.PARTITION_REGEX, or test the value with AwsArnUtils.isArnFor / parse",
    ),
    Category(
        "dns-suffix",
        # A dot may be escaped (amazonaws\\.com in a Java regex), so a hand-written host pattern
        # is held to the same rule as a host. The suffixes are the dnsSuffix and dualStackDnsSuffix
        # values of src/main/resources/aws/partitions.json; amazonaws.com.cn counts once, as
        # amazonaws.com. The commercial dual-stack suffix (api.aws) is not listed.
        re.compile(
            "amazonaws" + DOT + "(?:com|eu)"
            "|amazonwebservices" + DOT + "(?:com" + DOT + "cn|eu)"
            "|(?<![a-z0-9])c2s" + DOT + "ic" + DOT + "gov"
            "|sc2s" + DOT + "sgov" + DOT + "gov"
            "|cloud" + DOT + "adc-e" + DOT + "uk"
            "|csp" + DOT + "hci" + DOT + "ic" + DOT + "gov"
            "|api" + DOT + "aws" + DOT + "(?:ic" + DOT + "gov|scloud|hci" + DOT + "ic" + DOT + "gov)"
            "|api" + DOT + "cloud-aws" + DOT + "adc-e" + DOT + "uk"
            "|cloudfront" + DOT + "net|signin" + DOT + "aws|public" + DOT + "ecr" + DOT + "aws"
        ),
        True,
        "a DNS suffix or host of one partition; derive from the partition's dnsSuffix",
    ),
    Category(
        "hosted-zone-id",
        re.compile(r"^Z[0-9A-Z]{12,14}$"),
        True,
        "a Route 53 hosted zone id, which differs per region and partition",
    ),
    Category(
        "region-literal",
        re.compile(
            r"(?<![a-z0-9-])(?:" + REGION_PREFIXES + r")-[a-z]+-\d[a-z]?(?![a-z0-9-])"
        ),
        True,
        "a region or availability-zone id; take it from the request or the resource, or the configured default",
    ),
    Category(
        "blank-region-arn",
        re.compile(r'Arn\.of\(\s*"[^"]*"\s*,\s*(?:""|null)\s*,'),
        True,
        "an ARN minted by Arn.of with a blank region, which silently means the commercial partition; "
        "use Arn.global with the resource's or the request's partition",
        "code",
    ),
    Category(
        "aws-partition-compare",
        re.compile(
            r'"aws"\s*\.\s*equals(?:IgnoreCase)?\s*\('
            r'|\.\s*equals(?:IgnoreCase)?\s*\(\s*"aws"\s*\)'
            # Objects.equals with "aws" as either argument; the other argument may hold one level of
            # nested calls, and the match ends at this call's own closing parenthesis.
            r'|Objects\.equals\(\s*"aws"\s*,'
            r'|Objects\.equals\(\s*(?:[^(),;"]|"[^"]*"|\([^()]*\))*,\s*"aws"\s*\)'
            # A switch label naming "aws", alone or in a list (case "aws" ->, case "x", "aws":).
            r'|\bcase\s+(?:"[^"]*"\s*,\s*)*"aws"\s*(?:->|:|,)'
        ),
        True,
        "a value compared with, or switched on, the literal \"aws\", which as a partition check holds only "
        "in the commercial partition; compare with AwsRegions.partitionFor(region) or the stored ARN's own "
        "partition, or escape a non-partition use (an account, a command name)",
        "code",
    ),
    Category(
        "arn-concat",
        # An ARN assembled by concatenation. A regex built from PARTITION_REGEX is the sanctioned
        # way to recognise one, so that form does not count.
        re.compile(r'"arn:"\s*\+(?!\s*(?:AwsArnUtils\s*\.\s*)?PARTITION_REGEX\b)'),
        True,
        "an ARN or ARN prefix built by concatenating \"arn:\"; mint through AwsArnUtils.Arn.of / Arn.global "
        "or RegionResolver.buildArn, and recognise one with AwsArnUtils.PARTITION_REGEX",
        "code",
    ),
    Category(
        "arn-probe",
        re.compile(r'\.\s*startsWith\(\s*"arn:"\s*\)'),
        True,
        "a hand-rolled ARN check; use AwsArnUtils.isArn, isArnFor or parse",
        "code",
    ),
    Category(
        "arn-split",
        # A split on ":" of a value whose name says it is an ARN (arn, roleArn, getArn(), arnParts,
        # resourceARN...), or a split into six parts of any value: six parts is the ARN shape.
        re.compile(ARN_NAME + r'\s*\.\s*split\(\s*":"|\.\s*split\(\s*":"\s*,\s*6\s*\)'),
        True,
        "an ARN cut into fields by hand; use AwsArnUtils.parse (parseOrThrow for request input) and its "
        "partition(), region(), accountId() and resource()",
        "code",
    ),
    Category(
        "arn-contains",
        # A substring probe for an ARN segment: contains(":sns:"), indexOf(":role/"), endsWith(":root").
        re.compile(
            r'\.\s*(?:contains|indexOf|lastIndexOf|endsWith)\(\s*"(?::[A-Za-z0-9_-]+[:/]|:root)"'
        ),
        True,
        "an ARN recognised by a substring; use AwsArnUtils.isArnFor(value, service, resourceType), or "
        "AwsArnShapes.isIamUser / isAccountRoot for a principal",
        "code",
    ),
    Category(
        "arn-slice",
        # The last path or colon segment of an ARN-named value, taken by position.
        re.compile(
            ARN_NAME + r"""\s*\.\s*(?:lastIndexOf\(\s*(?:'[/:]'|"[/:]")\s*\)|split\(\s*"/")"""
        ),
        True,
        "an ARN's resource cut by position; use AwsArnUtils.parse and Arn.resourceType() / Arn.resourceId(), "
        "or AwsArnShapes.roleName / assumedRoleToRoleArn for a role",
        "code",
    ),
    Category(
        "arn-format",
        # An ARN minted through a format string ("arn:%s:..." with String.format or formatted, or
        # held in a constant), a builder (append("arn:")), a join of its fields, or a constant
        # holding the bare prefix.
        re.compile(
            r'"arn:%s'
            r'|\.\s*append\(\s*"arn:"\s*\)'
            r'|String\s*\.\s*join\(\s*":"\s*,\s*"arn"\s*,'
            r'|=\s*"arn:"\s*;'
        ),
        True,
        "an ARN or ARN prefix built from a format string, a builder or a constant \"arn:\"; mint through "
        "AwsArnUtils.Arn.of / Arn.global or RegionResolver.buildArn / buildGlobalArn",
        "code",
    ),
    Category(
        "global-arn-region",
        # A global service's ARN minted with a Region argument, or an Arn record built with a
        # blank Region, which bypasses the partition Arn.global asks for.
        re.compile(
            r'\bbuildArn\(\s*"(?:iam|sts|cloudfront|organizations|route53)"\s*,'
            # Arn.of with a Region; a blank one is blank-region-arn's.
            r'|\bArn\.of\(\s*"(?:iam|sts|cloudfront|organizations|route53)"\s*,(?!\s*(?:""|null)\s*,)'
            r'|\bnew\s+(?:AwsArnUtils\s*\.\s*)?Arn\(\s*' + ARGUMENT + "," + ARGUMENT + r',\s*""\s*,'
        ),
        True,
        "a regionless ARN minted with a Region or with a blank one; use RegionResolver.buildGlobalArn "
        "for the request's partition or Arn.global(partition, ...) with the resource's own",
        "code",
    ),
)

CATEGORY_BY_NAME = {category.name: category for category in CATEGORIES}
GATED = tuple(category for category in CATEGORIES if category.gated)


@dataclass(frozen=True)
class Literal:
    line: int
    text: str


@dataclass(frozen=True)
class Finding:
    category: str
    path: str
    line: int
    source: str
    excuse: str | None = None

    @property
    def counted(self) -> bool:
        return self.excuse is None


SCAN_START = re.compile(r"""[\n/"']""")


def scan_java(text: str) -> tuple[list[Literal], dict[int, str]]:
    """Extracts string literals (one per line for text blocks) and per-line escape comments.

    A tiny lexer rather than a regex: `//` inside a string is a URL, not a comment, and a
    `"` inside a comment or char literal is not a string. Block comments and text blocks
    span lines, so line numbers are tracked by hand.
    """
    literals: list[Literal] = []
    escapes: dict[int, Escape] = {}
    i = 0
    n = len(text)
    line = 1
    while i < n:
        char = text[i]
        if char == "\n":
            line += 1
            i += 1
        elif text.startswith("//", i):
            end = text.find("\n", i)
            end = n if end < 0 else end
            match = ESCAPE_RE.match(text[i:end])
            if match:
                escape = Escape(match.group("reason"))
                if match.group("categories") is not None:
                    escape.categories = frozenset(
                        name.strip() for name in match.group("categories").split(",") if name.strip())
                    unknown = sorted(escape.categories - set(CATEGORY_BY_NAME))
                    if unknown or not escape.categories:
                        raise ValueError(
                            f"line {line}: partition-literal escape names no known category: "
                            f"{', '.join(unknown) or '(empty)'}")
                escapes[line] = escape
            i = end
        elif text.startswith("/*", i):
            end = text.find("*/", i + 2)
            end = n if end < 0 else end + 2
            line += text.count("\n", i, end)
            i = end
        elif text.startswith('"""', i):
            j = i + 3
            while j < n and not text.startswith('"""', j):
                j += 2 if text[j] == "\\" else 1
            block = text[i + 3:j]
            for offset, part in enumerate(block.split("\n")):
                if part.strip():
                    literals.append(Literal(line + offset, part))
            line += block.count("\n")
            i = min(j + 3, n)
        elif char == '"':
            j = i + 1
            buffer: list[str] = []
            while j < n and text[j] not in '"\n':
                if text[j] == "\\":
                    buffer.append(text[j:j + 2])
                    j += 2
                else:
                    buffer.append(text[j])
                    j += 1
            literals.append(Literal(line, "".join(buffer)))
            i = j + 1 if j < n and text[j] == '"' else j
        elif char == "'":
            j = i + 1
            while j < n and text[j] not in "'\n":
                j += 2 if text[j] == "\\" else 1
            i = j + 1 if j < n and text[j] == "'" else j
        else:
            # Plain code up to the next newline, comment or literal.
            following = SCAN_START.search(text, i + 1)
            i = following.start() if following else n
    return literals, escapes


LEXICAL_START = re.compile(r"""[/"']""")


def blank_comments(text: str) -> tuple[str, str]:
    """The source twice: with comments and text blocks blanked, and with only comments blanked.

    One pass for both, since lexing dominates the gate's run time. Newlines survive in each, so
    an offset maps back to its line.
    """
    code: list[str] = []
    uncommented: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        if text.startswith("//", i):
            end = text.find("\n", i)
            end = n if end < 0 else end
            blank = " " * (end - i)
            code.append(blank)
            uncommented.append(blank)
            i = end
        elif text.startswith("/*", i) or text.startswith('"""', i):
            closer = "*/" if text[i + 1] == "*" else '"""'
            j = i + len(closer)
            while j < n and not text.startswith(closer, j):
                j += 2 if closer == '"""' and text[j] == "\\" else 1
            end = min(j + len(closer), n)
            blank = "".join(c if c == "\n" else " " for c in text[i:end])
            code.append(blank)
            uncommented.append(text[i:end] if closer == '"""' else blank)
            i = end
        elif text[i] in "\"'":
            quote = text[i]
            j = i + 1
            while j < n and text[j] not in quote + "\n":
                j += 2 if text[j] == "\\" else 1
            end = j + 1 if j < n and text[j] == quote else j
            code.append(text[i:end])
            uncommented.append(text[i:end])
            i = end
        else:
            # Plain code up to the next character that can open a comment or a literal.
            following = LEXICAL_START.search(text, i + 1)
            end = following.start() if following else n
            code.append(text[i:end])
            uncommented.append(text[i:end])
            i = end
    return "".join(code), "".join(uncommented)


def code_text(text: str, keep_text_blocks: bool = False) -> str:
    """The source with every comment and text block blanked, string literals kept as written.

    Newlines survive, so an offset maps back to its line. Uses the same lexing rules as
    scan_java: a `//` inside a string is not a comment, a call shape inside a comment, javadoc or
    text block never counts, and a call split across lines is still one match. With
    keep_text_blocks only comments are blanked, which is the line an allowlist pattern is
    matched against.
    """
    return blank_comments(text)[1 if keep_text_blocks else 0]


@dataclass(frozen=True)
class AllowRule:
    kind: str
    value: str
    reason: str


def load_allowlist(path: Path) -> list[AllowRule]:
    if not path.exists():
        return []
    data = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    rules: list[AllowRule] = []
    for entry in data.get("files") or []:
        rules.append(AllowRule("file", str(entry["path"]), str(entry["reason"])))
    for entry in data.get("patterns") or []:
        rules.append(AllowRule("pattern", str(entry["regex"]), str(entry["reason"])))
    for rule in rules:
        if not rule.reason.strip():
            raise ValueError(f"allowlist entry {rule.value!r} has no reason")
    return rules


def excuse_for(rel_path: str, source_line: str, rules: list[AllowRule]) -> str | None:
    for rule in rules:
        if rule.kind == "file" and rule.value == rel_path:
            return f"allowlist file: {rule.reason}"
        if rule.kind == "pattern" and re.search(rule.value, source_line):
            return f"allowlist pattern {rule.value!r}: {rule.reason}"
    return None


def collect_findings(source_root: Path, rules: list[AllowRule]) -> list[Finding]:
    findings: list[Finding] = []
    for java in sorted(source_root.rglob("*.java")):
        rel_path = java.relative_to(REPO_ROOT).as_posix() if java.is_relative_to(REPO_ROOT) \
            else java.relative_to(source_root).as_posix()
        text = java.read_text(encoding="utf-8")
        lines = text.split("\n")
        try:
            literals, escapes = scan_java(text)
        except ValueError as error:
            raise ValueError(f"{rel_path}: {error}") from error
        code, uncommented_text = blank_comments(text)
        uncommented = uncommented_text.split("\n")
        hits: list[tuple[str, int]] = []
        for literal in literals:
            for category in CATEGORIES:
                if category.scope == "literal":
                    hits += [(category.name, literal.line)] * len(category.regex.findall(literal.text))
        for category in CATEGORIES:
            if category.scope == "code":
                hits += [(category.name, code.count("\n", 0, match.start()) + 1)
                         for match in category.regex.finditer(code)]
        for name, line_number in hits:
            source_line = lines[line_number - 1] if line_number - 1 < len(lines) else ""
            code_line = uncommented[line_number - 1] if line_number - 1 < len(uncommented) else ""
            excuse = excuse_for(rel_path, code_line, rules)
            if excuse is None and line_number in escapes and escapes[line_number].covers(name):
                excuse = f"escape: {escapes[line_number]}"
            findings.append(Finding(name, rel_path, line_number, source_line.strip(), excuse))
    return findings


def count(findings: list[Finding], gated_only: bool = False) -> Counter:
    counter: Counter = Counter()
    for finding in findings:
        if not finding.counted:
            continue
        if gated_only and not CATEGORY_BY_NAME[finding.category].gated:
            continue
        counter[(finding.category, finding.path)] += 1
    return counter


def read_baseline(path: Path) -> Counter:
    counter: Counter = Counter()
    if not path.exists():
        return counter
    for raw in path.read_text(encoding="utf-8").splitlines():
        if not raw.strip() or raw.startswith("#"):
            continue
        parts = raw.split("\t")
        if len(parts) != 3:
            raise ValueError(f"{path}: malformed baseline row {raw!r}")
        category, rel_path, value = parts
        if category not in CATEGORY_BY_NAME:
            raise ValueError(f"{path}: unknown category {category!r}")
        counter[(category, rel_path)] = int(value)
    return counter


def format_baseline(counter: Counter) -> str:
    rows = [
        "# category\tpath\tcount",
        "# Generated by tools/partition/partition_literals.py --write-baseline; do not hand-edit.",
        "# A count may only shrink: fix a site, then regenerate with 'make partition-baseline'.",
    ]
    for (category, rel_path), value in sorted(counter.items()):
        rows.append(f"{category}\t{rel_path}\t{value}")
    return "\n".join(rows) + "\n"


def write_baseline(path: Path, findings: list[Finding]) -> Counter:
    counter = count(findings, gated_only=True)
    path.write_text(format_baseline(counter), encoding="utf-8")
    return counter


def check(findings: list[Finding], baseline: Counter) -> list[str]:
    """Returns one problem per (category, file) that drifted from the baseline; empty when green."""
    current = count(findings, gated_only=True)
    by_key: dict[tuple[str, str], list[Finding]] = defaultdict(list)
    for finding in findings:
        if finding.counted:
            by_key[(finding.category, finding.path)].append(finding)
    problems: list[str] = []
    for key in sorted(set(current) | set(baseline)):
        category, rel_path = key
        if not CATEGORY_BY_NAME[category].gated:
            continue
        now = current.get(key, 0)
        before = baseline.get(key, 0)
        if now == before:
            continue
        if key not in baseline:
            head = f"{rel_path}: {now} {category} literal(s) with no baseline entry for this file"
        elif now > before:
            head = f"{rel_path}: {category} grew from {before} to {now}"
        else:
            head = f"{rel_path}: {category} dropped from {before} to {now}; run 'make partition-baseline' and commit baseline.tsv"
        lines = [head]
        if now > before:
            lines.extend(f"    {f.path}:{f.line}: {f.source}" for f in by_key[key])
            lines.append(f"    {CATEGORY_BY_NAME[category].description}")
        problems.append("\n".join(lines))
    return problems


def package_of(rel_path: str) -> str:
    try:
        relative = Path(rel_path).relative_to(PACKAGE_ROOT.relative_to(REPO_ROOT))
    except ValueError:
        return Path(rel_path).parent.as_posix()
    parts = relative.parts[:-1]
    return "/".join(parts[:2]) if parts else "(root)"


def format_audit(findings: list[Finding], baseline: Counter) -> str:
    names = [category.name for category in CATEGORIES]
    per_package: dict[str, Counter] = defaultdict(Counter)
    totals: Counter = Counter()
    for finding in findings:
        if finding.counted:
            per_package[package_of(finding.path)][finding.category] += 1
            totals[finding.category] += 1
    width = max([len("package"), len("total")] + [len(p) for p in per_package]) + 2
    column = max(19, max(len(name) for name in names) + 2)
    header = f"{'package':<{width}}" + "".join(f"{name:>{column}}" for name in names) + f"{'total':>8}"
    out = [header, "-" * len(header)]
    for package, counter in sorted(per_package.items(), key=lambda item: (-sum(item[1].values()), item[0])):
        out.append(
            f"{package:<{width}}"
            + "".join(f"{counter.get(name, 0):>{column}}" for name in names)
            + f"{sum(counter.values()):>8}"
        )
    out.append("-" * len(header))
    out.append(
        f"{'total':<{width}}"
        + "".join(f"{totals.get(name, 0):>{column}}" for name in names)
        + f"{sum(totals.values()):>8}"
    )
    gate = "".join(
        f"{'gated' if category.gated else 'report-only':>{column}}" for category in CATEGORIES
    )
    out.append(f"{'':<{width}}{gate}")
    if baseline:
        baseline_totals: Counter = Counter()
        for (category, _), value in baseline.items():
            baseline_totals[category] += value
        out.append("")
        out.append("baseline.tsv: " + ", ".join(
            f"{category.name} {baseline_totals.get(category.name, 0)} -> {totals.get(category.name, 0)}"
            for category in GATED
        ))
    excused = [finding for finding in findings if not finding.counted]
    escapes = sorted({(f.path, f.line, f.excuse) for f in excused if f.excuse and f.excuse.startswith("escape:")})
    allowed: Counter = Counter(
        f.excuse for f in excused if f.excuse and f.excuse.startswith("allowlist")
    )
    out.append("")
    out.append(f"escapes (// partition-literal: <reason>): {len(escapes)}")
    out.extend(f"  {path}:{line}  {excuse[len('escape: '):]}" for path, line, excuse in escapes)
    out.append(f"allow-listed occurrences: {sum(allowed.values())}")
    out.extend(f"  {value:>4}  {excuse}" for excuse, value in sorted(allowed.items()))
    return "\n".join(out)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="exit 1 when a gated count drifted from the baseline")
    mode.add_argument("--write-baseline", action="store_true", help="regenerate the baseline from the current tree")
    mode.add_argument("--audit", action="store_true", help="print the per-package table (the default)")
    parser.add_argument("--source", type=Path, default=SOURCE_ROOT, help=argparse.SUPPRESS)
    parser.add_argument("--allowlist", type=Path, default=ALLOWLIST, help=argparse.SUPPRESS)
    parser.add_argument("--baseline", type=Path, default=BASELINE, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    rules = load_allowlist(args.allowlist)
    findings = collect_findings(args.source, rules)

    if args.write_baseline:
        counter = write_baseline(args.baseline, findings)
        print(f"wrote {args.baseline.relative_to(REPO_ROOT) if args.baseline.is_relative_to(REPO_ROOT) else args.baseline}: "
              f"{sum(counter.values())} gated literal(s) across {len({p for _, p in counter})} file(s)")
        return 0

    baseline = read_baseline(args.baseline)
    if args.check:
        problems = check(findings, baseline)
        for problem in problems:
            print(problem)
        if problems:
            print("")
            print(f"error: {len(problems)} file(s) drifted from tools/partition/baseline.tsv. "
                  "Mint ARNs through AwsArnUtils.Arn.of / RegionResolver.buildArn, read them with "
                  "AwsArnUtils.parse, and derive hosts from the partition's dnsSuffix; "
                  "when a literal is genuinely partition-invariant, add it to tools/partition/allowlist.yaml "
                  "or end the line with '// partition-literal: <reason>' "
                  "('// partition-literal[<category>]: <reason>' to excuse one category).")
            return 1
        gated_total = sum(count(findings, gated_only=True).values())
        print(f"partition literals match baseline.tsv ({gated_total} gated occurrence(s) remaining)")
        return 0

    print(format_audit(findings, baseline))
    return 0


if __name__ == "__main__":
    sys.exit(main())
