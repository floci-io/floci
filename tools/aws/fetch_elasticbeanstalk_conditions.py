#!/usr/bin/env python3
"""Vendor what each Elastic Beanstalk condition key holds into tools/aws/sources/elasticbeanstalk-condition-keys.json,
a source of the request resources table and of the request condition key table.

AWS's Service Reference gives Elastic Beanstalk's application versions, configuration templates and environments the
key `elasticbeanstalk:InApplication`, typed an ARN, and its creates and updates
`elasticbeanstalk:FromApplicationVersion` and the other `From` keys, without saying what they hold. The developer
guide's page on the resources and conditions of Elastic Beanstalk actions does, in its list of the keys Elastic
Beanstalk supports:

    InApplication
        Specifies the application that contains the resource that the action operates on.
    FromApplicationVersion
        Specifies an application version as a dependency or a constraint on an input parameter.
        ... The FromApplicationVersion condition constrains the VersionLabel parameter to allow only the application
        version My Version to update the environment.

    https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/AWSHowTo.iam.policies.actions.html

The page writes each key without its prefix, saying "their names contain the elasticbeanstalk: prefix". This script
copies each key's description as it stands, with the prefix the page gives, in two lists:

- `containers`: a key specifying the resource of a kind that contains the resource the action operates on, with that
  kind's words (`application`), which regen_iam_request_resources.py reads as the ARN of the resource of the type of
  that name the resource lies in (`containerKeys`).
- `dependencies`: a key specifying a resource of a kind as a dependency or a constraint on an input parameter, with
  that kind's words, the parameter its example says it constrains where the example names one, and the action the
  example allows (`operation`, "The following example allows the UpdateEnvironment action").

AWS's evaluation suite, whose checks were each verified against real AWS, grants a role an action under such a key
and calls the action with the member whose value the key's value ends in:

    "Action": "elasticbeanstalk:CreateConfigurationTemplate",
    "Condition": {"StringEquals": {
        "elasticbeanstalk:FromSolutionStack":
            f"arn:aws:elasticbeanstalk:{ctx.region}::solutionstack/{allowed_stack}",
    }},
    ...
    made = scoped.create_configuration_template(
        ApplicationName=app, TemplateName="sim2real-on-stack", SolutionStackName=allowed_stack
    )

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/elasticbeanstalk (CC0-1.0)

This script reads every Elastic Beanstalk check of the suite, never running one, for a statement allowing an action
under an `elasticbeanstalk:` key whose value is a formatted string ending in a name, and a call of that action's method
passing that name as a member (`checks`, with the check and the value as it is written).

AWS's emulator of Elastic Beanstalk says which member of each request a key is read from, in its module authorizing a
request, whose condition context is "what that request carries values for", and in each operation's handler:

    pub fn solution_stack_arn(region: &str, solution_stack_name: &str) -> String {
    ...
    pub fn from_solution_stack(mut self, region: &str, solution_stack_name: Option<&str>) -> Self {
    ...
    .from_solution_stack(&region, input.solution_stack_name.as_deref())

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-elasticbeanstalk-awselasticbeanstalkservice
    (CC0-1.0)

This script reads the emulator's source, never running it: each method of the request's condition context taking the
Region and one value, the key it gives and, where the module formats it, the ARN it gives the key from that value; and,
in each operation handler, each such method its condition context is built with and the member of the request it is
passed (`emulated`, with the handler's file). It spells each member as botocore's model names it, as the emulator's Rust
names it in snake case. A source written otherwise than this reading reads is refused, so a changed emulator fails
rather than giving a reading.

Each key one of these gives a member of an operation's request is in `keys`, as regen_request_condition_keys.py reads
a vendored page (`CONDITION_SOURCES`): the key, the operation, the member, and the resource type of the kind's words
(`application version`, `applicationversion`) with its ARN from the Service Reference, the key holding the ARN of the
resource that member names. A guide's parameter is one only where botocore's model gives the operation's request a
member of that name (`VersionLabel`; not `solutionstack`, which the suite gives as `SolutionStackName`), and a check's
value, or the ARN the emulator gives the key, only where it is that type's ARN with the member's value in its one
variable. Two of them giving one operation
two members for one key is refused. A key described otherwise is not copied. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_elasticbeanstalk_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_elasticbeanstalk_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import ast
import html
import io
import json
import re
import sys
import tarfile
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_access_denied_forms import ARCHIVE, fetch_archive
from fetch_eks_conditions import fetch_url as fetch_text
from fetch_ses_sending_conditions import STRING_CONSTANT_RE, body, closing, constants, masked, parts, spelled
from regen_partitions import resolve_botocore_data
from request_shapes import load_model

PAGE = "https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/AWSHowTo.iam.policies.actions.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/elasticbeanstalk/elasticbeanstalk.json"
SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/elasticbeanstalk"
# The suite's checks of Elastic Beanstalk, as its archive names their paths past its top directory.
CHECKS = "behavioral/elasticbeanstalk/"
REPOSITORY = "https://github.com/aws/aws-emulator"
CRATE = "services/service-com-amazonaws-elasticbeanstalk-awselasticbeanstalkservice"
# The crate's handlers, one file each; the module list naming them is generated when the crate is built.
LISTING = f"https://api.github.com/repos/aws/aws-emulator/contents/{CRATE}/src/ops"
RAW = f"https://raw.githubusercontent.com/aws/aws-emulator/main/{CRATE}/src/"
AUTHORIZATION = RAW + "service/authorization.rs"
MODEL = Path("elasticbeanstalk/2010-12-01")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/elasticbeanstalk-condition-keys.json"
# What the file is built from, read before anything is built, in the order `stale` takes them; `stale` reads the
# handlers the listing names.
PAGES = (PAGE, REFERENCE, ARCHIVE, LISTING, AUTHORIZATION)
# What --verify compares, the file's date and the suite's commit aside.
FIELDS = ("prefix", "containers", "dependencies", "checks", "emulated", "keys")

# The section listing the keys Elastic Beanstalk supports, up to the next section.
SECTION_RE = re.compile(r'<h2 id="AWSHowTo\.iam\.policies\.conditions">(?P<section>.*?)(?=<h2\b|$)', re.S)
# The note giving the prefix the page leaves out of each key's name.
PREFIX_RE = re.compile(r"their names contain the (?P<prefix>[a-z0-9-]+:) prefix")
# Each key of the section's list, named in code, with what the page says of it.
TERM_RE = re.compile(r'<dt><span class="term"><code class="code">(?P<name>[A-Za-z]+)</code></span></dt>\s*'
                     r"<dd>(?P<body>.*?)(?=<dt><span class=\"term\">|$)", re.S)
PARAGRAPH_RE = re.compile(r"<p>(?P<text>.*?)</p>", re.S)
# A key holding the resource that contains the one the action operates on.
CONTAINER_RE = re.compile(r"^Specifies the (?P<kind>[a-z]+(?: [a-z]+)*) that contains the resource that the action "
                          r"operates on\.$")
# A key holding a resource the action depends on or takes as an input parameter.
DEPENDENCY_RE = re.compile(r"^Specifies an? (?P<kind>[a-z]+(?: [a-z]+)*) as a dependency or a constraint on an input "
                           r"parameter\.$")
# The parameter a key's example says it constrains.
CONSTRAINS_RE = re.compile(r"\bThe (?P<name>[A-Za-z]+) condition constrains the (?P<parameter>[A-Za-z]+) parameter\b")
# The action a key's example allows.
ALLOWS_RE = re.compile(r"\bThe following (?:example|policy) allows the (?P<operation>[A-Z][A-Za-z]+) action\b")
# A method of the emulator's condition context of a request taking the Region and one value.
METHOD_RE = re.compile(r"\bpub fn (?P<method>\w+)\(mut self, region: &str, (?P<parameter>\w+): [^)]*\) -> Self")
# The key such a method models, and the value it gives the key: a function of the Region and the value, or of a name
# bound to the value where the value is there and not empty.
PUBLISHED_RE = re.compile(r"\bself\.published\.push\((?P<key>[A-Z_]+)\);")
CONTEXT_RE = re.compile(r"\bself\.context\.push\(\(\s*(?P<key>[A-Z_]+)\.to_string\(\),\s*(?P<function>[\w:]+)"
                        r"\(region,\s*&?(?P<argument>\w+)\),?\s*\)\);")
BOUND_RE = re.compile(r"\blet Some\((?P<name>\w+)\) = (?P<parameter>\w+)(?:\.filter\(\|(?P<each>\w+)\| "
                      r"!(?P=each)\.is_empty\(\)\))?")
# A function formatting such a value into an ARN: one format string of the Region, the value and string constants.
FORMAT_RE = re.compile(r'^\s*format!\(\s*"(?P<format>[^"\\]*)"\s*\)\s*$')
# The operation a handler serves, and a member of its request it passes, read as it is.
NAME_RE = re.compile(r'\bconst NAME: &\'static str = "(?P<operation>[A-Za-z0-9]+)";')
MEMBER_RE = re.compile(r"^&?input\.(?P<member>\w+)(?:\.as_deref\(\)|\.as_str\(\))?$")


def fetch_url(url: str):
    """A page as text, and the suite's archive as its bytes."""
    return fetch_archive(url) if url == ARCHIVE else fetch_text(url)


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, with none before a full stop."""
    return re.sub(r"\s+([.,])", r"\1", re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment)))).strip()


def build(fetch) -> dict:
    page = fetch(PAGE)
    section = SECTION_RE.search(page)
    prefix = PREFIX_RE.search(re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", page)))
    if section is None or prefix is None:
        raise ValueError(f"{PAGE} gives no list of condition keys with their prefix: its layout changed")
    containers, dependencies = [], []
    for term in TERM_RE.finditer(section.group("section")):
        paragraphs = [text(paragraph) for paragraph in PARAGRAPH_RE.findall(term.group("body"))]
        if not paragraphs:
            continue
        key = prefix.group("prefix") + term.group("name")
        contained = CONTAINER_RE.match(paragraphs[0])
        depended = DEPENDENCY_RE.match(paragraphs[0])
        if contained:
            containers.append({"key": key, "kind": contained.group("kind"), "description": paragraphs[0]})
        elif depended:
            entry = {"key": key, "kind": depended.group("kind"), "description": paragraphs[0]}
            constrained = [found for paragraph in paragraphs[1:] for found in CONSTRAINS_RE.finditer(paragraph)
                           if found.group("name") == term.group("name")]
            if len(constrained) == 1:
                entry["parameter"] = constrained[0].group("parameter")
                entry["sentence"] = next(paragraph for paragraph in paragraphs[1:]
                                         if constrained[0].group(0) in paragraph)
                allowed = ALLOWS_RE.search(entry["sentence"])
                if allowed is not None:
                    entry["operation"] = allowed.group("operation")
            dependencies.append(entry)
    if not containers:
        raise ValueError(f"{PAGE} gives no key of the resource containing the one an action operates on: its wording "
                         f"changed")
    types = {resource["Name"]: resource.get("ARNFormats", []) for resource in json.loads(fetch(REFERENCE))["Resources"]}
    commit, sources = suite_checks(fetch(ARCHIVE))
    model = load_model(resolve_botocore_data(None)[0], MODEL)
    found = sorted((entry for path, source in sorted(sources.items()) for entry in checked(path, source, model)),
                   key=lambda entry: (entry["key"], entry["operation"], entry["check"]))
    methods = authorization(fetch(AUTHORIZATION))
    emulated = sorted((entry for file in handler_files(fetch(LISTING))
                       for entry in handler(fetch(RAW + "ops/" + file), RAW + "ops/" + file, methods, model)),
                      key=lambda entry: (entry["key"], entry["operation"]))
    if not emulated:
        raise ValueError(f"{LISTING}: no handler builds its condition context with {', '.join(sorted(methods))}: "
                         f"its layout changed")
    return {
        "_source": {
            "pages": [PAGE, REFERENCE, SUITE, f"{REPOSITORY}/tree/main/{CRATE}"],
            "files": [AUTHORIZATION, LISTING],
            "commit": commit,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Elastic Beanstalk condition key the guide's list describes as holding the resource "
                    "containing the one an action operates on, or a resource an action depends on, with the kind of "
                    "resource it names, its description, the parameter its example says it constrains and the action "
                    "it allows; each statement of an evaluation suite check allowing an action under such a key whose "
                    "value ends in a name the check passes that action's call as a member; each key AWS's emulator "
                    "of Elastic Beanstalk (CC0-1.0) gives an operation's condition context from a member of its "
                    "request, with the ARN its authorization module formats from the member's value where it does; "
                    "and the member each gives the key of an operation, with the resource type of the kind's words "
                    "and its ARN from the Service Reference, copied as they stand.",
        },
        "prefix": prefix.group("prefix"),
        "containers": sorted(containers, key=lambda entry: entry["key"]),
        "dependencies": sorted(dependencies, key=lambda entry: entry["key"]),
        "checks": found,
        "emulated": emulated,
        "keys": keyed(dependencies, found, emulated, types, model),
    }


def suite_checks(archive: bytes) -> tuple[str, dict[str, str]]:
    """The commit the suite's archive holds and the source of each of its Elastic Beanstalk checks, by path."""
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for member in tar:
            path = member.name.split("/", 1)[1] if "/" in member.name else ""
            if member.isfile() and path.startswith(CHECKS) and path.endswith(".py"):
                read[path] = tar.extractfile(member).read().decode("utf-8", "replace")
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit) or not read:
        raise ValueError("the suite's archive names no commit, or holds no Elastic Beanstalk check: its layout changed")
    return commit, read


def written(node: ast.AST) -> str | None:
    """A formatted string as a check writes it, each value in braces as its expression; None for another node."""
    if not isinstance(node, ast.JoinedStr):
        return None
    return "".join(part.value if isinstance(part, ast.Constant) else "{" + ast.unparse(part.value) + "}"
                   for part in node.values)


def checked(path: str, source: str, model: dict) -> list[dict]:
    """Each key a statement of the check allows an Elastic Beanstalk action under, whose value is a formatted string
    ending in a name, with the member the check passes that name as to a call of that action's method."""
    from botocore import xform_name

    methods = {xform_name(operation): operation for operation in model["operations"]}
    tree = ast.parse(source)
    calls = [node for node in ast.walk(tree) if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
             and node.func.attr in methods]
    found = []
    for statement in (node for node in ast.walk(tree) if isinstance(node, ast.Dict)):
        fields = {key.value: value for key, value in zip(statement.keys, statement.values)
                  if isinstance(key, ast.Constant) and isinstance(key.value, str)}
        if "Condition" not in fields or "Action" not in fields:
            continue
        actions = [node.value for node in ast.walk(fields["Action"])
                   if isinstance(node, ast.Constant) and isinstance(node.value, str)
                   and node.value.startswith("elasticbeanstalk:")]
        if not isinstance(fields["Condition"], ast.Dict):
            continue
        for keys in fields["Condition"].values:
            if not isinstance(keys, ast.Dict):
                continue
            for key, value in zip(keys.keys, keys.values):
                text_value = written(value)
                if not isinstance(key, ast.Constant) or not str(key.value).startswith("elasticbeanstalk:") \
                        or text_value is None or not isinstance(value.values[-1], ast.FormattedValue) \
                        or not isinstance(value.values[-1].value, ast.Name):
                    continue
                name = value.values[-1].value.id
                for action in actions:
                    operation = action.split(":", 1)[1]
                    members = {keyword.arg for call in calls if methods[call.func.attr] == operation
                               for keyword in call.keywords
                               if isinstance(keyword.value, ast.Name) and keyword.value.id == name}
                    if len(members) == 1:
                        found.append({"key": key.value, "operation": operation, "member": members.pop(),
                                      "value": text_value, "check": path})
    return found


def authorization(source: str) -> dict[str, dict]:
    """Each method of the emulator's condition context of a request taking the Region and one value, by name: the key
    it gives (`key`), its value's parameter (`parameter`), and the ARN it gives the key, the value in its parameter's
    braces and the Region in `{region}` (`value`), where the module formats it, else the function giving it
    (`function`)."""
    code = masked(source)
    keys = constants(source, STRING_CONSTANT_RE)
    start, end = body(code, r"\bimpl RequestConditions\s*\{", AUTHORIZATION)
    found = {}
    for method in METHOD_RE.finditer(code, start, end):
        opening = code.index("{", method.end())
        inside = code[opening:closing(code, opening)]
        published = PUBLISHED_RE.findall(inside)
        given = list(CONTEXT_RE.finditer(inside))
        if len(published) != 1 or len(given) != 1 or given[0].group("key") != published[0] \
                or published[0] not in keys:
            raise ValueError(f"{AUTHORIZATION}: {method.group('method')} gives its key otherwise: its layout changed")
        argument = given[0].group("argument")
        bound = {each.group("name"): each.group("parameter") for each in BOUND_RE.finditer(inside)}
        if argument != method.group("parameter") and bound.get(argument) != method.group("parameter"):
            raise ValueError(f"{AUTHORIZATION}: {method.group('method')} gives {keys[published[0]]} {argument}, no "
                             f"value of its parameter")
        entry = {"key": keys[published[0]], "parameter": method.group("parameter")}
        function = given[0].group("function")
        defined = re.search(rf"\bpub fn {re.escape(function)}\(region: &str, (?P<name>\w+): &str\) -> String", code)
        if defined is None:
            entry["function"] = function
        else:
            arn_start, arn_end = body(code, rf"\bpub fn {re.escape(function)}\(region: &str,", AUTHORIZATION)
            formatted = FORMAT_RE.match(source[arn_start:arn_end])
            if formatted is None:
                raise ValueError(f"{AUTHORIZATION}: {function} formats no one ARN: its layout changed")
            value = re.sub(r"\{([A-Z_]+)\}", lambda each: keys.get(each.group(1), each.group(0)),
                           formatted.group("format"))
            placed = set(re.findall(r"\{(\w+)\}", value))
            if placed != {"region", defined.group("name")}:
                raise ValueError(f"{AUTHORIZATION}: {function} formats {value}, not of the Region and its value alone")
            entry["value"] = value.replace("{" + defined.group("name") + "}", "{" + method.group("parameter") + "}")
        found[method.group("method")] = entry
    if not found:
        raise ValueError(f"{AUTHORIZATION}: the condition context has no method taking the Region and a value: its "
                         f"layout changed")
    return found


def handler_files(listing: str) -> list[str]:
    """The handlers' files of the crate's directory of them, as GitHub lists it."""
    entries = json.loads(listing)
    if not isinstance(entries, list):
        raise ValueError(f"{LISTING} lists no files: {str(entries)[:200]}")
    files = sorted(entry["name"] for entry in entries
                   if entry.get("type") == "file" and entry["name"].endswith(".rs") and entry["name"] != "mod.rs")
    if not files:
        raise ValueError(f"{LISTING} lists no handler: its layout changed")
    return files


def handler(source: str, where: str, methods: dict[str, dict], model: dict) -> list[dict]:
    """Each key one operation handler builds its request's condition context with by a method of `methods`, with the
    member of the request it passes the method, spelled as botocore's model names it."""
    code = masked(source)
    called = [found for found in re.finditer(r"\.(?P<method>\w+)\(", code) if found.group("method") in methods]
    if not called:
        return []
    named = [found for found in NAME_RE.finditer(source) if code[found.start():found.start() + 5] == "const"]
    if len(named) != 1 or named[0].group("operation") not in model["operations"]:
        raise ValueError(f"{where}: serves {len(named)} operations of botocore's model, not one")
    operation = named[0].group("operation")
    found, read = [], set()
    for built in re.finditer(r"\bRequestConditions::new\(\)", code):
        index = built.end()
        while (step := re.compile(r"\s*\.(?P<method>\w+)\(").match(code, index)) is not None:
            opening = step.end() - 1
            shut = closing(code, opening)
            if step.group("method") in methods:
                arguments = parts(code[opening + 1:shut])
                member = MEMBER_RE.match(arguments[-1]) if len(arguments) == 2 and arguments[0] == "&region" else None
                if member is None:
                    raise ValueError(f"{where}: {step.group('method')} is passed {arguments}, which this reading does "
                                     f"not read")
                method = methods[step.group("method")]
                entry = {"key": method["key"], "operation": operation,
                         "member": spelled(model, operation, member.group("member"))}
                entry.update({"value": method["value"]} if "value" in method else {"function": method["function"]})
                found.append({**entry, "file": where})
                read.add(opening)
            index = shut + 1
    if len(read) != len(called):
        raise ValueError(f"{where}: {len(called) - len(read)} of its condition context's methods are called outside "
                         f"a context built from RequestConditions::new()")
    return found


def input_members(model: dict, operation: str) -> set[str]:
    """The members botocore's model gives the request of `operation`; none for an operation it does not have."""
    shape = model["operations"].get(operation, {}).get("input", {}).get("shape")
    return set(model["shapes"][shape].get("members", {})) if shape else set()


def keyed(dependencies: list[dict], found: list[dict], emulated: list[dict], types: dict[str, list[str]],
          model: dict) -> list[dict]:
    """Each key a guide's parameter, a check or the emulator gives a member of an operation's request, with the
    resource type of the kind's words and its ARN (`keys`)."""
    kinds = {entry["key"]: entry["kind"] for entry in dependencies}
    keys: dict[tuple[str, str], dict] = {}

    def typed(key: str) -> tuple[str, str] | None:
        named = [name for name, arns in types.items()
                 if key in kinds and name == kinds[key].replace(" ", "") and len(arns) == 1]
        return (named[0], types[named[0]][0]) if named else None

    def add(entry: dict) -> None:
        given = keys.setdefault((entry["key"], entry["operation"]), entry)
        if given["member"] != entry["member"]:
            raise ValueError(f"{entry['key']} of {entry['operation']} is given {given['member']} and "
                             f"{entry['member']}: the sources changed")

    def formats(arn: str, value: str, region: str, account: str) -> bool:
        """Whether `value` is the type's `arn` in AWS's partition, with the Region and the account as `value` writes
        them, and the one variable of the type's own its last `{...}`."""
        own = [variable for variable in re.findall(r"\$\{(\w+)\}", arn)
               if variable not in ("Partition", "Region", "Account")]
        example = arn.replace("${Partition}", "aws").replace("${Region}", region).replace("${Account}", account)
        return len(own) == 1 and example.replace("${" + own[0] + "}", value[value.rindex("{"):]) == value

    for entry in dependencies:
        found_type = typed(entry["key"])
        if "operation" in entry and entry["parameter"] in input_members(model, entry["operation"]) and found_type:
            add({"key": entry["key"], "operation": entry["operation"], "member": entry["parameter"],
                 "type": found_type[0], "arn": found_type[1], "sentence": entry["sentence"]})
    for entry in found:
        found_type = typed(entry["key"])
        if found_type is None or entry["member"] not in input_members(model, entry["operation"]):
            continue
        if formats(found_type[1], entry["value"], "{ctx.region}", "{ctx.account}"):
            add({"key": entry["key"], "operation": entry["operation"], "member": entry["member"],
                 "type": found_type[0], "arn": found_type[1], "check": entry["check"]})
    for entry in emulated:
        found_type = typed(entry["key"])
        if found_type is None or "value" not in entry \
                or entry["member"] not in input_members(model, entry["operation"]):
            continue
        if formats(found_type[1], entry["value"], "{region}", "{account}"):
            add({"key": entry["key"], "operation": entry["operation"], "member": entry["member"],
                 "type": found_type[0], "arn": found_type[1], "emulator": entry["file"]})
    return [keys[pair] for pair in sorted(keys)]


def fetch_all(fetch=fetch_url) -> tuple:
    """The pages the file is built from, in the order `stale` takes them."""
    return tuple(fetch(url) for url in PAGES)


def read_all(fetch=fetch_url) -> dict:
    """The pages the file is built from and the emulator's handlers its listing names, by URL."""
    pages = {url: fetch(url) for url in PAGES}
    pages.update({RAW + "ops/" + name: fetch(RAW + "ops/" + name) for name in handler_files(pages[LISTING])})
    return pages


def stale(vendored: dict, page: str, reference: str, archive: bytes, listing: str, authorization_rs: str,
          fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date and the suite's commit aside."""
    pages = {PAGE: page, REFERENCE: reference, ARCHIVE: archive, LISTING: listing, AUTHORIZATION: authorization_rs}
    pages.update({RAW + "ops/" + name: fetch(RAW + "ops/" + name) for name in handler_files(listing)})
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the Elastic Beanstalk developer guide, the Service Reference, AWS's evaluation "
                                "suite and AWS's emulator", "iam-request-resources-sync",
                                lambda built: f"{len(built['containers'])} container keys, "
                                              f"{len(built['dependencies'])} dependency keys, "
                                              f"{len(built['keys'])} keys read from a member")


if __name__ == "__main__":
    sys.exit(main())
