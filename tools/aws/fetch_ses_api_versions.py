#!/usr/bin/env python3
"""Vendor the value of `ses:ApiVersion` the Amazon SES developer guide gives a version of the SES API, the SDK client
it names that version by, and AWS's answer to a policy on that value, into tools/aws/sources/ses-api-versions.json, a
source of the request condition keys table.

The guide's page on controlling access says what the key restricts, gives a policy allowing the actions of one version
by the value that version takes, and names the client of version 1:

    By using the ses:ApiVersion key in conditions, you can restrict access to SES based on the version of the SES API.

    Allowing Access to only SES API version 2
    The following policy allows a user to call only the SES actions of API version 2.
        "Action":[ "ses:*" ], "Resource":"*", "Condition": { "StringEquals" : { "ses:ApiVersion" : "2" } }

    The SendBounce operation is available only in version 1 of the Amazon SES API (the aws ses CLI commands and the
    SES v1 SDK clients).

    https://docs.aws.amazon.com/ses/latest/dg/control-user-access.html

and its page on configuration sets the client of version 2:

    You can use the SES console, the CreateConfigurationSet action in the Amazon SES API v2, or the aws sesv2
    create-configuration-set command in the Amazon SES CLI v2 to create a new configuration set.

    https://docs.aws.amazon.com/ses/latest/dg/creating-configuration-sets.html

A command of the AWS CLI is named as its SDK client, botocore's service name. The same policy was measured on AWS, by
IAM users of one account in eu-north-1 on 10 Dec 2026, and published with the Python that made the calls: a SendEmail
through boto3's `sesv2` client passes it ("a call that passes authorization answers MessageRejected"), and one through
its `ses` client is refused:

    https://github.com/ministackorg/ministack/issues/2963

This script copies the key's sentence, every example allowing the actions of one version with the value it gives, the
note on the version the SMTP interface uses, and each sentence naming the CLI of a version; it reads the published
calls (`ast`, never running them) and AWS's answer to each. A version takes the value the example titled with it gives,
and is the client the guide names it by, where the measured calls under that value pass through that client and are
refused through each other version's. A version the guide gives no value of takes none. A page or capture worded
otherwise, an example whose value is not its version's, a version named by two clients, or a measurement disagreeing
with the guide, is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ses_api_versions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ses_api_versions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/ses/latest/dg/"
ACCESS = GUIDE + "control-user-access.html"
CONFIGURATION_SETS = GUIDE + "creating-configuration-sets.html"
CAPTURE = "https://api.github.com/repos/ministackorg/ministack/issues/2963"
CAPTURE_PAGE = "https://github.com/ministackorg/ministack/issues/2963"
PAGES = (ACCESS, CONFIGURATION_SETS, CAPTURE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ses-api-versions.json"
# What --verify compares, the file's date aside.
FIELDS = ("key", "examples", "smtp", "versions", "capture", "keys")

KEY_RE = re.compile(r"^By using the (?P<key>ses:[A-Za-z]+) key in conditions, you can restrict access to SES based on "
                    r"the version of the SES API\.$")
TITLE_RE = re.compile(r"^Allowing Access to only SES API version (?P<version>\d+)$")
ALLOWS_RE = re.compile(r"^The following policy allows a user to call only the SES actions of API version "
                       r"(?P<version>\d+)\.$")
SMTP_RE = re.compile(r"^The SES SMTP interface uses SES API version (?P<version>\d+) of (?P<action>ses:[A-Za-z]+)\.$")
# A version named by the commands of its CLI: version 1's in the access page's note on SendBounce, version 2's on the
# configuration sets page.
CLIENT_RES = (
    re.compile(r"\bversion (?P<version>\d+) of the Amazon SES API \(the aws (?P<client>[a-z][a-z0-9-]*) CLI commands "
               r"and the SES v(?P=version) SDK clients\)"),
    re.compile(r"\bin the Amazon SES API v(?P<version>\d+), or the aws (?P<client>[a-z][a-z0-9-]*) [a-z][a-z-]* "
               r"command in the Amazon SES CLI v(?P=version)\b"),
)
CAPTURED_RE = re.compile(r"^Captured on AWS on (?P<date>\d{1,2} [A-Z][a-z]{2} \d{4}) \((?P<region>[a-z]{2}(?:-[a-z]+)+"
                         r"-\d+)\), the same calls by IAM users of one account:$", re.M)
PASSES_RE = re.compile(r"a call that passes authorization answers `(?P<code>[A-Za-z]+)`")
FENCE_RE = re.compile(r"^```(?P<language>[a-z]*)\n(?P<code>.*?)^```", re.M | re.S)
REFUSED_RE = re.compile(r"^User '[^']+' is not authorized to perform '(?P<action>[a-z0-9-]+:[A-Za-z]+)' on resource "
                        r"'[^']+'$")


def text(fragment: str) -> str:
    """A fragment of a page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,:])", r"\1", plain)


def code(fragment: str) -> str:
    """A code block of a page as the text it shows: its copy button, comments and tags dropped."""
    shown = re.sub(r'<div class="code-btn-container">.*?</div></div>', "", fragment, flags=re.S)
    shown = re.sub(r"<!--.*?-->", "", shown, flags=re.S)
    return html.unescape(re.sub(r"<[^>]+>", "", shown))


def body(page: str, url: str) -> str:
    """The page's main column, its navigation and footer left out."""
    found = re.search(r'<div id="main-col-body">(.*?)<div id="js_error_message"', page, re.S)
    if found is None:
        raise ValueError(f"{url} has no main column: its layout changed")
    return found.group(1)


def sentences(page: str) -> list[str]:
    """Each sentence of a page's paragraphs, as text."""
    return [sentence for fragment in re.findall(r"<p>(.*?)</p>", page, re.S)
            for sentence in re.split(r"(?<=[.:])\s+(?=[A-Z])", text(fragment))]


def one(page: str, url: str, pattern: re.Pattern, what: str) -> re.Match:
    """The one sentence of the page matching `pattern`."""
    found = [match for sentence in sentences(page) for match in [pattern.match(sentence)] if match]
    if len(found) != 1:
        raise ValueError(f"{url} has {len(found)} sentences saying {what}, not one: its wording changed")
    return found[0]


def examples(page: str, key: str) -> list[dict]:
    """Each example allowing the actions of one version: its title, the sentence saying so, the version, and the value
    of `key` its policy allows them under, which has to be the version's."""
    found = []
    for heading in re.finditer(r"<h3\b[^>]*>(.*?)</h3>", page, re.S):
        title = TITLE_RE.match(text(heading.group(1)))
        if title is None:
            continue
        section = page[heading.end():]
        following = re.search(r"<h[1-6]\b", section)
        section = section[:following.start()] if following else section
        paragraph = re.search(r"<p>(.*?)</p>", section, re.S)
        allows = ALLOWS_RE.match(text(paragraph.group(1))) if paragraph else None
        block = re.search(r'<pre class="programlisting"[^>]*>(.*?)</pre>', section, re.S)
        if allows is None or block is None or allows.group("version") != title.group("version"):
            raise ValueError(f"{ACCESS} titles an example '{text(heading.group(1))}' without the sentence and the "
                             f"policy of that version: its wording changed")
        try:
            policy = json.loads(code(block.group(1)))
        except json.JSONDecodeError as e:
            raise ValueError(f"{ACCESS} gives an example policy that is not JSON ({e}): its layout changed") from e
        statements = policy.get("Statement")
        if not isinstance(statements, list) or len(statements) != 1:
            raise ValueError(f"{ACCESS} gives the example of version {title.group('version')} a policy of other than "
                             f"one statement: its wording changed")
        statement = statements[0]
        condition = statement.get("Condition")
        if statement.get("Effect") != "Allow" or statement.get("Action") != ["ses:*"] \
                or condition != {"StringEquals": {key: condition.get("StringEquals", {}).get(key)}} \
                or not isinstance(condition["StringEquals"][key], str):
            raise ValueError(f"{ACCESS} gives the example of version {title.group('version')} the statement "
                             f"{statement}, not one allowing ses:* under one value of {key}: its wording changed")
        value = condition["StringEquals"][key]
        if value != title.group("version"):
            raise ValueError(f"{ACCESS} gives version {title.group('version')} the value {value} of {key}: its "
                             f"wording changed")
        found.append({"title": text(heading.group(1)), "sentence": allows.group(0), "version": title.group("version"),
                      "statement": statement})
    if not found:
        raise ValueError(f"{ACCESS} gives no example allowing the actions of one version of the SES API: its wording "
                         f"changed")
    return found


def versions(pages: dict[str, str]) -> list[dict]:
    """Each version a page names by the commands of its CLI, with the client it names and the sentence naming it."""
    found = {}
    for url, page in pages.items():
        for sentence in sentences(page):
            for pattern in CLIENT_RES:
                for match in pattern.finditer(sentence):
                    named = found.setdefault(match.group("version"), {"version": match.group("version"),
                                                                      "client": match.group("client"),
                                                                      "page": url, "sentence": sentence})
                    if named["client"] != match.group("client"):
                        raise ValueError(f"{url} names version {match.group('version')} by aws "
                                         f"{match.group('client')}, and {named['page']} by aws {named['client']}: "
                                         f"their wording changed")
    return [found[version] for version in sorted(found, key=int)]


def _literal(node: ast.AST):
    """The value of a literal node of the published code, or None where it is not a literal."""
    try:
        return ast.literal_eval(node)
    except ValueError:
        return None


def calls(source: str, key: str) -> tuple[str, dict, list[dict]]:
    """The published calls of the policy on `key`: the name the code gives that policy, its condition, and each call
    under it, with the label it prints and the SDK client and method it is made by."""
    tree = ast.parse(source)
    policies = [node.value for node in ast.walk(tree)
                if isinstance(node, ast.Assign) and isinstance(node.value, ast.Dict)
                and any(isinstance(target, ast.Name) and target.id == "policies" for target in node.targets)]
    if len(policies) != 1:
        raise ValueError(f"{CAPTURE_PAGE} gives {len(policies)} dicts of policies, not one: its code changed")
    named = []
    for name, statements in zip(policies[0].keys, policies[0].values):
        for statement in statements.elts if isinstance(statements, ast.List) else ():
            given = _literal(statement.args[0]) if isinstance(statement, ast.Call) and statement.args else None
            if isinstance(given, dict) and any(isinstance(keys, dict) and key in keys for keys in given.values()):
                named.append((_literal(name), given))
    if len(named) != 1:
        raise ValueError(f"{CAPTURE_PAGE} gives {len(named)} policies on {key}, not one: its code changed")
    policy, condition = named[0]
    sends = [node for node in ast.walk(tree) if isinstance(node, ast.FunctionDef) and node.name == "send"]
    branches = [node for send in sends for node in ast.walk(send)
                if isinstance(node, ast.If) and isinstance(node.test, ast.Name)]
    if len(sends) != 1 or len(branches) != 1:
        raise ValueError(f"{CAPTURE_PAGE} gives no send choosing its client by one flag: its code changed")
    flag = branches[0].test.id

    def made_by(statements: list[ast.stmt]) -> tuple[str, str]:
        made = [(node.func.value.args[0].value, node.func.attr) for statement in statements
                for node in ast.walk(statement)
                if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
                and isinstance(node.func.value, ast.Call) and isinstance(node.func.value.func, ast.Name)
                and node.func.value.func.id == "client" and node.func.value.args
                and isinstance(node.func.value.args[0], ast.Constant)]
        if len(made) != 1:
            raise ValueError(f"{CAPTURE_PAGE} sends by {len(made)} clients in one branch, not one: its code changed")
        return made[0]

    clients = {True: made_by(branches[0].body), False: made_by(branches[0].orelse)}
    made = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == "send" \
                and len(node.args) >= 2 and _literal(node.args[0]) == policy:
            flagged = next((_literal(each.value) for each in node.keywords if each.arg == flag), False)
            client, method = clients[flagged is True]
            made.append({"label": _literal(node.args[1]), "client": client, "method": method})
    if not made:
        raise ValueError(f"{CAPTURE_PAGE} makes no call under its policy on {key}: its code changed")
    return policy, condition, made


def capture(issue: str, key: str) -> dict:
    """The published measurement of the policy on `key`: when and where it was made, the answer of a call that passes
    authorization, the policy's condition, and each call under it with AWS's answer and whether it passed."""
    written = json.loads(issue).get("body") or ""
    fences = list(FENCE_RE.finditer(written))
    code_blocks = [fence.group("code") for fence in fences if fence.group("language") == "python"]
    captured = CAPTURED_RE.search(written)
    passes = PASSES_RE.search(written)
    if len(code_blocks) != 1 or captured is None or passes is None:
        raise ValueError(f"{CAPTURE_PAGE} gives no code, capture on AWS and answer of a passing call: its wording "
                         f"changed")
    answers = next((fence.group("code") for fence in fences if fence.start() > captured.end()), None)
    if answers is None:
        raise ValueError(f"{CAPTURE_PAGE} gives no answers after '{captured.group(0)}': its layout changed")
    policy, condition, made = calls(code_blocks[0], key)
    line_re = re.compile(rf"^{re.escape(policy)}\s+(?P<label>\S+(?: \S+)*)\s+: (?P<status>\d{{3}}) "
                         rf"(?P<code>[A-Za-z]+): (?P<message>.*)$", re.M)
    answered = {line.group("label"): line for line in line_re.finditer(answers)}
    for call in made:
        line = answered.get(call["label"])
        if line is None:
            raise ValueError(f"{CAPTURE_PAGE} gives AWS's answer to no call '{call['label']}': its capture changed")
        refused = REFUSED_RE.match(line.group("message"))
        if line.group("code") == passes.group("code"):
            call["passes"] = True
        elif line.group("status") == "403" and refused is not None:
            call["passes"] = False
            call["refusedAction"] = refused.group("action")
        else:
            raise ValueError(f"{CAPTURE_PAGE} gives '{call['label']}' the answer {line.group('status')} "
                             f"{line.group('code')}, neither passing nor refused: its capture changed")
        call["answer"] = f"{line.group('status')} {line.group('code')}"
    return {"page": CAPTURE_PAGE, "captured": captured.group(0), "date": captured.group("date"),
            "region": captured.group("region"), "passing": passes.group(0), "condition": condition, "calls": made}


def keys(key: str, given: list[dict], named: list[dict], measured: dict) -> list[dict]:
    """The value of `key` a request of each version's client takes: the one the example of its version gives, where
    the measured calls under that value pass through that client and are refused through every other version's."""
    clients = {each["version"]: each["client"] for each in named}
    found = []
    for example in given:
        version = example["version"]
        if version not in clients:
            raise ValueError(f"{ACCESS} gives version {version} a value, and no page names its client: their wording "
                             f"changed")
        value = example["statement"]["Condition"]["StringEquals"][key]
        if measured["condition"] != {"StringEquals": {key: value}}:
            continue
        others = {client for each, client in clients.items() if each != version}
        through = [call for call in measured["calls"] if call["client"] == clients[version]]
        if not through or not all(call["passes"] for call in through) \
                or any(call["passes"] for call in measured["calls"] if call["client"] in others) \
                or not any(call["client"] in others for call in measured["calls"]):
            raise ValueError(f"{CAPTURE_PAGE} measures {key} {value} otherwise than {ACCESS} gives it version "
                             f"{version}, the aws {clients[version]} client's: the capture or the guide changed")
        found.append({"key": key, "apiValue": value, "client": clients[version], "version": version})
    if not found:
        raise ValueError(f"{CAPTURE_PAGE} measures no value {ACCESS} gives a version of: their wording changed")
    return found


def build(fetch) -> dict:
    access = body(fetch(ACCESS), ACCESS)
    configuration_sets = body(fetch(CONFIGURATION_SETS), CONFIGURATION_SETS)
    key = one(access, ACCESS, KEY_RE, "what the key restricts")
    given = examples(access, key.group("key"))
    smtp = one(access, ACCESS, SMTP_RE, "which version the SMTP interface uses")
    named = versions({ACCESS: access, CONFIGURATION_SETS: configuration_sets})
    measured = capture(fetch(CAPTURE), key.group("key"))
    return {
        "_source": {
            "pages": [ACCESS, CONFIGURATION_SETS, CAPTURE_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The SES developer guide's sentence on what ses:ApiVersion restricts, each example allowing the "
                    "actions of one version of the SES API with the value its policy gives, its note on the version "
                    "the SMTP interface uses, and each sentence naming the CLI of a version, copied as they stand; "
                    "and the calls a published measurement on AWS made under that policy, read from its code, with "
                    "AWS's answer to each.",
        },
        "key": {"key": key.group("key"), "sentence": key.group(0)},
        "examples": given,
        "smtp": {"sentence": smtp.group(0), "version": smtp.group("version"), "action": smtp.group("action")},
        "versions": named,
        "capture": measured,
        "keys": keys(key.group("key"), given, named, measured),
    }


def stale(vendored: dict, access: str, configuration_sets: str, issue: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source, which reads `PAGES`."""
    read = {ACCESS: access, CONFIGURATION_SETS: configuration_sets, CAPTURE: issue}
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the SES developer guide and the published measurement", "request-condition-keys-sync",
                                lambda built: f"{len(built['examples'])} examples, {len(built['versions'])} versions, "
                                              f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
