"""What IAM and STS answer a request member breaking its constraints, as
src/main/resources/aws/iam-validation-answers.json vendors it from AWS's evaluation suite
(tools/aws/fetch_iam_validation_answers.py), read against botocore's model into the fields QueryConstraintCheck reads
beside the model's constraints.

Each reading is generic and is switched on for a service by the generator of its request shapes:

- `enum_orders`: an enum a recorded refusal lists its values of, in the order it lists them, where that is not the
  model's. A recorded list that is no reordering of the model's is refused.
- `quoted_patterns`: the pattern a recorded refusal quotes for a shape, where that is not the model's text; what a
  value is held to stays the model's. A shape recorded quoting two texts is refused.
- `whole_lists`: the service answers a list of scalars as a whole, "Value at 'tagKeys' failed to satisfy constraint:
  Member must satisfy constraint: [...]", its members' constraints nested, where a refusal naming one member at its
  index would read "tagKeys.1.member". Switched on where every recorded refusal of a list of scalars names the list
  and none a member of it. A list whose recorded nested constraints end "Member must not be null", which botocore's
  model does not give, is named (`notNullMembers`); recorded nested constraints that are otherwise not the model's
  member constraints are refused.
- `quoting`: whether each operation a refusal is recorded of writes the value beside the member, where the service's
  operations differ. An operation recorded both ways is refused. A check's answer names no operation, so this and
  `sentences` read the recordings alone; the readings of a shape read a check's answer too, on each operation the
  manifest says it calls whose request has the member it names.
- `sentences`: each member of an operation the service answers a value breaking its pattern with a sentence of its
  own, "The specified value for roleName is invalid. It must contain only ...", the sentence with the member's name
  written {member}. Each value the suite pins that it was recorded answering breaks the pattern, a length too where it
  does ("q7" for an account alias), and each the operation was recorded answering in the validation layer's form holds
  it: a member recorded with two sentences is refused, as is one recorded answering with its sentence a value its
  pattern holds, or answering its pattern in the validation layer's form.
- `empty_lists`: each list member of an operation the service answers, sent empty, in the operation's own error rather
  than as a member left out: the code, the message and the status. A member that is no list of the request, or one
  answered two ways, is refused.
"""

from __future__ import annotations

import json
import re
from pathlib import Path

from request_shapes import REPO_ROOT, referred

ANSWERS = REPO_ROOT / "src/main/resources/aws/iam-validation-answers.json"
VALUE = "{}"
JAVA_ESCAPE_RE = re.compile(r"\\u([0-9A-Fa-f]{4,6})")


def scalar(shape: dict) -> bool:
    """Whether the model's `shape` is a scalar: one naming no other shape and holding no members."""
    return not referred(shape, keys=True) and "members" not in shape


def recorded(service: str, path: Path = ANSWERS) -> dict:
    """The answers the suite records of `service`, by field and operation, and the answers its checks assert on one of
    its operations (`checks`), each with those operations of the service."""
    document = json.loads(path.read_text(encoding="utf-8"))
    if service not in document["services"]:
        raise SystemExit(f"{path.relative_to(REPO_ROOT)} holds no answer of {service}: run "
                         f"tools/aws/fetch_iam_validation_answers.py")
    checks = []
    for entry in document["checks"]:
        operations = [called.split(":", 1)[1] for called in entry["operations"] if called.startswith(service + ":")]
        if operations:
            checks.append({**entry, "operations": operations})
    return {**document["services"][service], "checks": checks}


def member_name(segment: str, members: dict) -> str | None:
    """The member a path segment names, the validation layer lowering the first letter of the member's name."""
    for name in (segment, segment[:1].upper() + segment[1:]):
        if name in members:
            return name
    return None


def resolve(model: dict, operation: str, path: str) -> str | None:
    """The shape a refusal's path names in `operation`'s request, or none where the path is not the request's."""
    if operation not in model["operations"] or "input" not in model["operations"][operation]:
        return None
    shape_name = model["operations"][operation]["input"]["shape"]
    segments = path.split(".")
    at = 0
    while at < len(segments):
        shape = model["shapes"][shape_name]
        if shape["type"] == "structure":
            member = member_name(segments[at], shape.get("members", {}))
            if member is None:
                return None
            shape_name = shape["members"][member]["shape"]
            at += 1
        elif shape["type"] == "list":
            if not segments[at].isdigit() or segments[at + 1:at + 2] != ["member"]:
                return None
            shape_name = shape["member"]["shape"]
            at += 2
        elif shape["type"] == "map":
            shape_name = shape["value"]["shape"]
            at += 2 if segments[at + 1:at + 2] == ["member"] else 1
        else:
            return None
    return shape_name


def violations(model: dict, answers: dict, checked: bool = True):
    """Each recorded violation, with the operation and the shape its path names, and, `checked`, each a check asserts on
    each operation it may be of; a recorded one naming no shape of the request is refused."""
    for operation, found in answers["violations"].items():
        for violation in found:
            shape = resolve(model, operation, violation["path"])
            if shape is None:
                raise SystemExit(f"a recorded refusal of {operation} names {violation['path']}, which its request in "
                                 f"botocore's model does not have: the model or the suite changed")
            yield operation, shape, violation
    for entry in answers["checks"] if checked else []:
        if entry["field"] == "violations":
            for operation in entry["operations"]:
                shape = resolve(model, operation, entry["path"])
                if shape is not None:
                    yield operation, shape, entry


def enum_orders(model: dict, answers: dict) -> dict:
    """`model` with each enum a recorded refusal lists in another order listed in that one."""
    shapes = dict(model["shapes"])
    ordered: dict[str, list[str]] = {}

    def order(shape_name: str, values: list[str]) -> None:
        declared = shapes[shape_name].get("enum")
        if declared is None or sorted(declared) != sorted(values):
            raise SystemExit(f"{shape_name} declares {declared}, which a recorded refusal lists as {values}: the model "
                             f"or the suite changed")
        if ordered.setdefault(shape_name, values) != values:
            raise SystemExit(f"{shape_name}'s values are recorded in two orders: {ordered[shape_name]} and {values}")

    for _, shape_name, violation in violations(model, answers):
        for held in violation["constraints"]:
            if "enum" in held:
                order(shape_name, held["enum"])
            for nested in held.get("members", []):
                if "enum" in nested:
                    order(shapes[shape_name]["member"]["shape"], nested["enum"])
    for shape_name, values in ordered.items():
        shapes[shape_name] = {**shapes[shape_name], "enum": values}
    return {**model, "shapes": shapes}


def quoted_patterns(model: dict, answers: dict) -> dict:
    """`model` with each shape a recorded refusal quotes another pattern of carrying that text as `quotedPattern`."""
    shapes = dict(model["shapes"])
    quoted: dict[str, str] = {}
    for _, shape_name, violation in violations(model, answers):
        for held in violation["constraints"]:
            for name, rule in [(shape_name, held)] + [(shapes[shape_name].get("member", {}).get("shape"), nested)
                                                       for nested in held.get("members", [])]:
                if "pattern" not in rule or VALUE in rule["pattern"]:
                    continue
                declared = shapes[name].get("pattern")
                if declared is None:
                    raise SystemExit(f"{name} declares no pattern, which a recorded refusal quotes as "
                                     f"{rule['pattern']}: the model or the suite changed")
                text = quoted.setdefault(name, rule["pattern"])
                if text != rule["pattern"]:
                    raise SystemExit(f"{name}'s pattern is recorded quoted as {text} and as {rule['pattern']}")
    for name, text in quoted.items():
        if text != shapes[name]["pattern"]:
            shapes[name] = {**shapes[name], "quotedPattern": text}
    return {**model, "shapes": shapes}


def member_rules(shape: dict) -> list[dict]:
    """A scalar shape's constraints in the order a nested refusal lists them."""
    rules = []
    if "max" in shape:
        rules.append({"maxLength": shape["max"]})
    if shape.get("min", 0) > 0:
        rules.append({"minLength": shape["min"]})
    if "pattern" in shape:
        rules.append({"pattern": shape["pattern"]})
    if "enum" in shape:
        rules.append({"enum": sorted(shape["enum"])})
    return rules


def whole_lists(model: dict, answers: dict) -> dict:
    """Whether the service answers a list of scalars as a whole, and the lists whose members it holds not null."""
    whole, not_null = False, set()
    for operation, shape_name, violation in violations(model, answers):
        shape = model["shapes"][shape_name]
        parent = violation["path"].rsplit(".", 2)
        if parent[-1:] == ["member"] and len(parent) == 3 and parent[1].isdigit() and scalar(shape):
            raise SystemExit(f"a recorded refusal of {operation} names {violation['path']}, a member of a list at its "
                             f"index: the service does not answer a list of scalars as a whole")
        nested = [held["members"] for held in violation["constraints"] if "members" in held]
        if not nested:
            continue
        if shape["type"] != "list" or not scalar(model["shapes"][shape["member"]["shape"]]):
            raise SystemExit(f"a recorded refusal of {operation} nests constraints under {violation['path']}, which is "
                             f"no list of scalars")
        rules = [rule for rule in nested[0] if "notNull" not in rule]
        expected = member_rules(model["shapes"][shape["member"]["shape"]])
        if not agrees(rules, expected):
            raise SystemExit(f"a recorded refusal of {operation} nests {nested[0]} under {violation['path']}, not the "
                             f"constraints {expected} botocore gives its members")
        whole = True
        if len(rules) != len(nested[0]):
            not_null.add(shape_name)
    if not whole:
        raise SystemExit("no recorded refusal names a list of scalars as a whole")
    return {"wholeLists": True, "notNullMembers": sorted(not_null)}


def agrees(rules: list[dict], expected: list[dict]) -> bool:
    """Whether recorded nested constraints are the model's: a bound a check formats stands for any, an enum is compared
    as a set, and a pattern as `quoted_patterns` reads it."""
    if [next(iter(rule)) for rule in rules] != [next(iter(rule)) for rule in expected]:
        return False
    for rule, declared in zip(rules, expected):
        field, value = next(iter(rule.items()))
        if field == "enum":
            if sorted(value) != declared[field]:
                return False
        elif field != "pattern" and value is not None and value != declared[field]:
            return False
    return True


def quoting(model: dict, answers: dict) -> dict[str, bool]:
    """Whether each operation a refusal is recorded of writes the value beside the member."""
    quoted: dict[str, bool] = {}
    for operation, _, violation in violations(model, answers, checked=False):
        if quoted.setdefault(operation, violation["quoted"]) != violation["quoted"]:
            raise SystemExit(f"{operation} is recorded both writing the value beside a member and not")
    return dict(sorted(quoted.items()))


def empty_lists(model: dict, answers: dict) -> dict[str, dict[str, dict]]:
    """Each list member each operation answers sent empty in its own error, with the code, the message and the
    status."""
    found: dict[str, dict[str, dict]] = {}
    for operation, entries in answers["emptyLists"].items():
        for entry in entries:
            shape_name = resolve(model, operation, entry["member"])
            if shape_name is None or model["shapes"][shape_name]["type"] != "list":
                raise SystemExit(f"{operation} is recorded answering {entry['member']} sent empty, which its request "
                                 f"in botocore's model does not have as a list")
            answer = {key: entry[key] for key in ("code", "message", "status")}
            if found.setdefault(operation, {}).setdefault(entry["member"], answer) != answer:
                raise SystemExit(f"{operation}'s {entry['member']} is recorded answered two ways sent empty: "
                                 f"{found[operation][entry['member']]} and {answer}")
    return {operation: dict(sorted(members.items())) for operation, members in sorted(found.items())}


def java_pattern(pattern: str) -> re.Pattern:
    """A model pattern as Python reads it, its escapes of a code point written as Python writes them."""
    return re.compile(JAVA_ESCAPE_RE.sub(lambda m: chr(int(m.group(1)[:4], 16)) + m.group(1)[4:], pattern))


def sentences(model: dict, answers: dict) -> dict[str, dict[str, str]]:
    """Each member each operation answers a value breaking its pattern with a sentence of its own, the sentence with
    the member's name written {member}."""
    found: dict[str, dict[str, str]] = {}
    for operation, entries in answers["sentences"].items():
        for entry in entries:
            path = entry["member"][:1].lower() + entry["member"][1:]
            shape_name = resolve(model, operation, path)
            if shape_name is None or "pattern" not in model["shapes"][shape_name]:
                raise SystemExit(f"{operation} is recorded answering a sentence for {entry['member']}, which its "
                                 f"request in botocore's model does not have, or holds to no pattern")
            template = found.setdefault(operation, {}).setdefault(entry["member"], entry["template"])
            if template != entry["template"]:
                raise SystemExit(f"{operation}'s {entry['member']} is recorded with two sentences: {template!r} and "
                                 f"{entry['template']!r}")
            pattern = java_pattern(model["shapes"][shape_name]["pattern"])
            if "value" in entry and pattern.fullmatch(entry["value"]):
                raise SystemExit(f"{operation}'s {entry['member']} is recorded answering {entry['value']!r} with its "
                                 f"sentence, a value its pattern in botocore's model holds")
            for violation in answers["violations"].get(operation, []):
                if violation["path"] == path and any("pattern" in held for held in violation["constraints"]):
                    raise SystemExit(f"{operation}'s {entry['member']} is recorded answering its pattern both with "
                                     f"its sentence and in the validation layer's form")
    return {operation: dict(sorted(members.items())) for operation, members in sorted(found.items())}
