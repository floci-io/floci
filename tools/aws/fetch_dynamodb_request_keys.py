#!/usr/bin/env python3
"""Vendor the request member AWS's emulator of Amazon DynamoDB gives a condition key from, for each operation it
authorizes, into tools/aws/sources/dynamodb-request-keys.json, a source of the DynamoDB condition key table.

AWS's Service Authorization Reference gives the item operations `dynamodb:ReturnValues` and
`dynamodb:ReturnConsumedCapacity`, and the developer guide's page on conditions says each "Represents the ReturnValues
parameter of a request" and "Represents the ReturnConsumedCapacity parameter of a request"; neither says what a request
naming none of it carries, nor which parameter a request without one of that name gives. AWS's emulator of DynamoDB
says so, in its module authorizing a request:

    A call that carries such a parameter answers for this key with the value it asked for, and one that carries none
    answers with the documented default of that parameter ([`RETURN_VALUES_NONE`]): "if ReturnValues is not specified,
    or if its value is NONE, then nothing is returned" (`PutItem$ReturnValues`)

    A call that carries the parameter answers for this key with the value it named, and one that names none carries NO
    value for it

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810 (CC0-1.0)

with, in `RequestKeys`, the method setting each value from the parameter a handler passes (`returning`, the value it is
given or its default; `reporting_capacity`, the value it is given or none), in `condition_context`, the key each value
is given as, and, in each operation's handler, the member of its request it passes each method for the action it
authorizes:

    .returning(input.return_values.as_deref())
    .reporting_capacity(input.return_consumed_capacity.as_deref()),

This script reads the emulator's source, never running it: the methods of `RequestKeys` taking a request's parameter,
the key `condition_context` gives the value each sets as and the default it sets where the request gives none, and, in
each handler, every call of one of those methods with what it passes and, where the call is in the keys a handler
passes the authorization with an action named as a literal, that action. What a call passes is spelled as botocore's
DynamoDB model names it where it is a member of the handler's request (`input.return_values`, ReturnValues), as the
emulator's Rust names it in snake case, and is kept as the emulator writes it otherwise (the parameter of a
transaction's item, `requested.return_values_on_condition_check_failure()`). A source written otherwise than this
reading reads is refused, so a changed emulator fails rather than giving a reading. Nothing in the output is written by
hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_request_keys.py           # rewrite the vendored file from the sources
    python3 tools/aws/fetch_dynamodb_request_keys.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_ses_sending_conditions import (LITERAL_RE, PAIRS, STRING_CONSTANT_RE, body, closing, constants,
                                          masked, parts, snake)
from regen_partitions import resolve_botocore_data
from request_shapes import load_model

REPOSITORY = "https://github.com/aws/aws-emulator"
CRATE = "services/service-com-amazonaws-dynamodb-dynamodb-20120810"
# The crate's handlers, one file each; the module list naming them is generated when the crate is built.
LISTING = f"https://api.github.com/repos/aws/aws-emulator/contents/{CRATE}/src/ops"
RAW = f"https://raw.githubusercontent.com/aws/aws-emulator/main/{CRATE}/src/"
AUTHORIZATION = RAW + "state/authorization.rs"
# The module resolving what a `Query` or `Scan` selects, and the projection every read states.
INDEXED_READ = RAW + "state/indexed_read.rs"
MODEL = Path("dynamodb/2012-08-10")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-request-keys.json"
# What the sources say, the fields a refresh compares; the date they were read on is no change.
FIELDS = ("methods", "selections", "handlers")

# A method of `RequestKeys` taking a parameter of the request, and the two ways it sets a value from it: the value it
# is given or a default, and the value it is given or none.
METHOD_RE = re.compile(r"\bpub fn (?P<method>\w+)\(mut self, (?P<parameter>\w+): Option<&str>\) -> Self\b")
DEFAULTED_RE = re.compile(r"^self\.(?P<field>\w+)=Some\((?P<parameter>\w+)\.unwrap_or\((?P<default>[A-Z_]+)\)"
                          r"\.to_string\(\)\);self$")
NAMED_RE = re.compile(r"^self\.(?P<field>\w+)=match(?P<parameter>\w+)\{Some\((?P<value>\w+)\)=>(?P<type>\w+)::"
                      r"(?P<named>\w+)\((?P=value)\.to_string\(\)\),None=>(?P=type)::(?P<none>\w+),?\};self$")
# How `condition_context` gives a key such a value: the value a field holds, and the value of a field's variant naming
# one.
GIVEN_RE = re.compile(r"ifletSome\((?P<value>\w+)\)=keys\.(?P<field>\w+)\.as_deref\(\)\{context\.push\(\("
                      r"(?P<key>[A-Z_]+)\.to_string\(\),(?P=value)\.to_string\(\),?\)\);\}")
VARIANT_RE = re.compile(r"iflet(?P<type>\w+)::(?P<variant>\w+)\((?P<value>\w+)\)=&keys\.(?P<field>\w+)\{context\."
                        r"push\(\((?P<key>[A-Z_]+)\.to_string\(\),(?P=value)\.clone\(\),?\)\);\}")
# The keys a handler passes the authorization with, behind the action it authorizes and the time.
KEYS_RE = re.compile(r"&crate::state::authorization::RequestKeys::(?P<constructor>\w+)\(")
ACTION_RE = re.compile(r'^"(?P<action>dynamodb:[A-Z][A-Za-z]+)"$')
# A member of the handler's request, as a call passes it.
MEMBER_RE = re.compile(r"^input\.(?P<member>\w+)(?:\.as_deref\(\))?$")
# How `condition_context` gives the key whose value is a constant a constructor of `RequestKeys` sets.
SELECTED_RE = re.compile(r"ifletSome\((?P<value>\w+)\)=keys\.(?P<field>\w+)\{context\.push\(\((?P<key>[A-Z_]+)"
                         r"\.to_string\(\),(?P=value)\.to_string\(\),?\)\);\}")
# A constructor of `RequestKeys`, and the two ways one sets that value: by whether the projection it is passed is
# given, and by the variant of the selection it is passed.
CONSTRUCTOR_RE = re.compile(r"\bpub fn (?P<constructor>\w+)(?:<[^(]*>)?\((?P<parameters>[^)]*)\)\s*->\s*Self\b")
BY_PROJECTION_RE = re.compile(r"^Some\(match(?P<parameter>\w+)\{Some\(_\)=>(?P<given>[A-Z_]+),None=>(?P<none>[A-Z_]+),?"
                              r"\}\)$")
BY_VARIANT_RE = re.compile(r"let\((?P<value>\w+),\w+\):\([^)]*\)=match(?P<parameter>\w+)\{(?P<arms>[^}]*)\};")
VARIANT_ARM_RE = re.compile(r"(?P<type>\w+)::(?P<variant>\w+)(?:\(\w+\))?=>\((?P<constant>[A-Z_]+),")
# How `resolve_selection` resolves a read that states no selection, by the projection it requested and whether it reads
# an index, and the selection each value a read states resolves to.
UNSTATED_RE = re.compile(r"match(?P<stated>\w+)\{None=>Ok\(match(?P<requested>\w+)\{Some\((?P<paths>\w+)\)=>"
                         r"(?P<type>\w+)::(?P<projected>\w+)\((?P=paths)\),Noneif(?P<index>\w+)=>(?P=type)::"
                         r"(?P<indexed>\w+),None=>(?P=type)::(?P<otherwise>\w+),?\}\),")
STATED_RE = re.compile(r"Some\(\"(?P<value>[A-Z_]+)\"\)(?:if\w+)?=>(?:Ok\(|\w+\.map\()(?P<type>\w+)::"
                       r"(?P<variant>\w+)\b")
# A value a handler passes for a parameter: a member of what it reads, kept as it is or asked whether it is given.
PASSED_RE = re.compile(r"^(?:\w+\.)+(?P<field>\w+)(?:\.as_deref\(\)|\.as_ref\(\)|\.is_some\(\))?$")
# A branch of `resolve_selection` for a value a read states.
STATED_ARM_RE = re.compile(r"Some\(\"[A-Z_]+\"\)(?:if\w+)?=>")
# The ways a handler carries a value on to another name: bound by `let`, unwrapped by `if let`, put in a collection, and
# taken out of one by a loop.
CARRYING = (
    re.compile(r"\blet\s+(?:mut\s+)?(?P<names>\w+)\s*(?::[^=;]+)?=(?!=)(?P<source>[^;]*);"),
    re.compile(r"\bif\s+let\s+Some\((?P<names>\w+)\)\s*=(?P<source>[^{]*)\{"),
    re.compile(r"\b(?P<names>\w+)\.(?:insert|push)\((?P<source>[^;]*)\);"),
    re.compile(r"\bfor\s+(?P<names>\((?:[^()]|\([^()]*\))*\)|\w+)\s+in\b(?P<source>[^{]*)\{"),
)


def compact(code: str) -> str:
    return re.sub(r"\s+", "", code)


def authorization(source: str) -> dict[str, dict]:
    """Each method of `RequestKeys` taking a parameter of the request, by name: the key it gives the value it sets, and
    the default it sets where the request gives none. A value `condition_context` gives as a key that no method read
    here sets is refused, so a method written otherwise than this reading reads fails rather than dropping its key."""
    code = masked(source)
    names = constants(source, STRING_CONSTANT_RE)
    start, end = body(code, r"\bfn condition_context\(", AUTHORIZATION)
    context = compact(code[start:end])
    given = {found.group("field"): found.group("key") for found in GIVEN_RE.finditer(context)}
    variants = {found.group("field"): (found.group("type"), found.group("variant"), found.group("key"))
                for found in VARIANT_RE.finditer(context)}
    methods, fields = {}, set()
    for found in METHOD_RE.finditer(code):
        opening = code.index("{", found.end())
        setting = compact(code[opening + 1:closing(code, opening)])
        defaulted, named = DEFAULTED_RE.match(setting), NAMED_RE.match(setting)
        if defaulted and defaulted.group("parameter") == found.group("parameter") \
                and defaulted.group("field") in given and defaulted.group("default") in names:
            methods[found.group("method")] = {"key": names.get(given[defaulted.group("field")]),
                                              "default": names[defaulted.group("default")]}
            fields.add(defaulted.group("field"))
        elif named and named.group("parameter") == found.group("parameter") \
                and variants.get(named.group("field"), ())[:2] == (named.group("type"), named.group("named")):
            methods[found.group("method")] = {"key": names.get(variants[named.group("field")][2])}
            fields.add(named.group("field"))
        else:
            raise ValueError(f"{AUTHORIZATION}: RequestKeys::{found.group('method')} sets {setting}, which this "
                             f"reading does not read")
        if methods[found.group("method")]["key"] is None:
            raise ValueError(f"{AUTHORIZATION}: condition_context gives RequestKeys::{found.group('method')}'s value "
                             f"as a key it declares no name of")
    unset = sorted((set(given) | set(variants)) - fields)
    if unset:
        raise ValueError(f"{AUTHORIZATION}: condition_context gives {', '.join(unset)} as a key, which no method of "
                         f"RequestKeys this reading reads sets: its layout changed")
    if not methods:
        raise ValueError(f"{AUTHORIZATION}: RequestKeys has no method taking a parameter of the request: its layout "
                         f"changed")
    return dict(sorted(methods.items()))


def parameters(signature: str) -> list[str]:
    """The names of the parameters a function's signature, between its brackets, declares."""
    return [found.group(1) for found in re.finditer(r"(?:^|,)\s*(?:mut\s+)?(\w+)\s*:(?!:)", signature)]


def selections(source: str, indexed_read: str) -> dict:
    """The key a constructor of `RequestKeys` gives a constant as, and how each constructor setting one chooses it: by
    whether the projection it is passed is given, or by the variant of the selection it is passed, which
    `resolve_selection` resolves from the selection a read states, the projection it requested and whether it reads an
    index. A constructor setting the value otherwise is refused, as is a key no constructor read here sets."""
    code = masked(source)
    names = constants(source, STRING_CONSTANT_RE)
    start, end = body(code, r"\bfn condition_context\(", AUTHORIZATION)
    keyed = {found.group("field"): found.group("key") for found in SELECTED_RE.finditer(compact(code[start:end]))}
    constructors, keys = {}, set()
    for found in CONSTRUCTOR_RE.finditer(code):
        opening = code.index("{", found.end())
        text = compact(code[opening + 1:closing(code, opening)])
        literal = re.search(r"Self\{", text)
        if literal is None:
            continue
        fields = dict(part.split(":", 1) for part in parts(text[literal.end():closing(text, literal.end() - 1)])
                      if ":" in part)
        setting = [(field, value) for field, value in fields.items() if field in keyed]
        if not setting or all(value == "None" for _, value in setting):
            continue
        if len(setting) != 1:
            raise ValueError(f"{AUTHORIZATION}: RequestKeys::{found.group('constructor')} sets {len(setting)} such "
                             f"values, not one")
        field, value = setting[0]
        declared = parameters(found.group("parameters"))
        by_projection = BY_PROJECTION_RE.match(value)
        by_variant = BY_VARIANT_RE.search(text) if value == f"Some({field})" else None
        if by_projection and by_projection.group("parameter") in declared \
                and {by_projection.group("given"), by_projection.group("none")} <= names.keys():
            constructors[found.group("constructor")] = {
                "parameter": by_projection.group("parameter"),
                "position": declared.index(by_projection.group("parameter")),
                "given": names[by_projection.group("given")], "otherwise": names[by_projection.group("none")]}
        elif by_variant and by_variant.group("value") == field and by_variant.group("parameter") in declared:
            arms = {arm.group("variant"): names.get(arm.group("constant"))
                    for arm in VARIANT_ARM_RE.finditer(by_variant.group("arms"))}
            if not arms or None in arms.values():
                raise ValueError(f"{AUTHORIZATION}: RequestKeys::{found.group('constructor')} maps a variant to no "
                                 f"constant it declares")
            constructors[found.group("constructor")] = {"parameter": by_variant.group("parameter"),
                                                        "position": declared.index(by_variant.group("parameter")),
                                                        "variants": arms}
        else:
            raise ValueError(f"{AUTHORIZATION}: RequestKeys::{found.group('constructor')} sets {field} as "
                             f"{value}, which this reading does not read")
        keys.add(names.get(keyed[field]))
    if len(keys) != 1 or None in keys:
        raise ValueError(f"{AUTHORIZATION}: the constructors read here set {len(keys)} keys, not one: its layout "
                         f"changed")
    variants = [constructor for constructor in constructors.values() if "variants" in constructor]
    if len(variants) != 1:
        raise ValueError(f"{AUTHORIZATION}: {len(variants)} constructors set the value by a selection's variant, not "
                         f"one")
    return {"key": keys.pop(), "constructors": dict(sorted(constructors.items())),
            "resolution": resolution(indexed_read, variants[0]["variants"])}


def resolution(source: str, variants: dict[str, str]) -> dict:
    """How `resolve_selection` resolves a read's selection, by its parameters' names: the selection a read states, the
    variant each value it states resolves to having that value, and, where it states none, the variant of a requested
    projection, of a read of an index, and otherwise."""
    code = masked(source)
    signature = re.search(r"\bpub fn resolve_selection\((?P<parameters>[^)]*)\)", code)
    if signature is None:
        raise ValueError(f"{INDEXED_READ}: no resolve_selection: its layout changed")
    start, end = body(code, r"\bpub fn resolve_selection\(", INDEXED_READ)
    text = compact(LITERAL_RE.sub(lambda found: found.group(0) if found.group(0)[0] in "\"'" else " ",
                                  source[start:end]))
    unstated = UNSTATED_RE.search(compact(code[start:end]))
    declared = parameters(signature.group("parameters"))
    if unstated is None or not {unstated.group("stated"), unstated.group("requested"),
                                unstated.group("index")} <= set(declared):
        raise ValueError(f"{INDEXED_READ}: resolve_selection resolves a read stating no selection otherwise than this "
                         f"reading reads")
    rules = [("requested", "projected"), ("index", "indexed"), (None, "otherwise")]
    if any(unstated.group(variant) not in variants for _, variant in rules):
        raise ValueError(f"{INDEXED_READ}: resolve_selection resolves to a variant no constructor maps")
    stated = list(STATED_RE.finditer(text))
    if not stated or any(variants.get(arm.group("variant")) != arm.group("value") for arm in stated):
        raise ValueError(f"{INDEXED_READ}: resolve_selection resolves a stated selection to a variant of another "
                         f"value")
    if {arm.start() for arm in STATED_ARM_RE.finditer(text)} != {arm.start() for arm in stated}:
        raise ValueError(f"{INDEXED_READ}: resolve_selection resolves a stated selection otherwise than this reading "
                         f"reads")
    return {"parameters": declared, "stated": unstated.group("stated"),
            "statedValues": sorted(arm.group("value") for arm in stated),
            "unstated": [{"when": unstated.group(when), "variant": unstated.group(variant)} if when
                         else {"variant": unstated.group(variant)} for when, variant in rules]}


def projection_parameters(source: str) -> list[str]:
    """The parameters of `requested_projection`, in order: a handler's projection is the members it passes for those
    named as they are."""
    signature = re.search(r"\bpub fn requested_projection\((?P<parameters>[^)]*)\)", masked(source))
    if signature is None:
        raise ValueError(f"{INDEXED_READ}: no requested_projection: its layout changed")
    return parameters(signature.group("parameters"))


def bound_call(source: str, code: str, function: str, where: str) -> tuple[str | None, list[str]]:
    """The one call of `crate::state::<function>` in a handler: the name its result is bound to, and its arguments."""
    found = list(re.finditer(rf"(?:\blet\s+(?P<name>\w+)\s*=\s*)?crate::state::{function}\(", code))
    if len(found) != 1:
        raise ValueError(f"{where}: {len(found)} calls of {function}, not one")
    return found[0].group("name"), [text for _, text in arguments(source, code, found[0].end() - 1)]


def passed_fields(arguments_: list[str], declared: list[str], where: str) -> dict[str, str]:
    """Each parameter passed a member of what the handler reads, by name: the member's Rust name."""
    if len(arguments_) != len(declared):
        raise ValueError(f"{where}: a call passes {len(arguments_)} values for {len(declared)} parameters")
    return {parameter: PASSED_RE.match(argument).group("field") for parameter, argument in zip(declared, arguments_)
            if PASSED_RE.match(argument)}


def carriers(code: str, bound: str) -> set[str]:
    """`bound` and every name a handler carries its value on to, the names of what a value reaching it is carried in."""
    carried, grown = {bound}, True
    while grown:
        grown = False
        for carrying in CARRYING:
            for found in carrying.finditer(code):
                if set(re.findall(r"\w+", found.group("source"))) & carried:
                    names = set(re.findall(r"\b[a-z_]\w*", found.group("names"))) - carried
                    grown |= bool(names)
                    carried |= names
    return carried


def passes(code: str, given: str, bound: str | None) -> bool:
    """Whether the value a handler passes is one `bound`'s value is carried in."""
    root = re.match(r"&?(?P<name>[a-z_]\w*)\b(?!::|\()", given)
    return bound is not None and root is not None and root.group("name") in carriers(code, bound)


def handler_selections(source: str, selection: dict, projection: list[str], where: str) -> list[dict]:
    """Each place a handler passes the authorization keys a constructor read in `selection` builds, behind an action
    named as a literal: the constructor, the action, and the members, by their Rust names, it reads them from. The
    projection is the one `requested_projection` call's, from each member passed for a parameter of its name; a
    selection is the one `resolve_selection` call's, from the member passed for the selection a read states, that
    projection, and the member asked whether it is given for an index. The constructor must be passed that call's
    result, or a name the handler carries it on to."""
    code = masked(source)
    found = []
    for keys in KEYS_RE.finditer(code):
        constructor = selection["constructors"].get(keys.group("constructor"))
        if constructor is None:
            continue
        given = arguments(source, code, opened(code, keys.start()))
        at = next((index for index, (start, _) in enumerate(given) if start <= keys.start()
                   and (index + 1 == len(given) or given[index + 1][0] > keys.start())), None)
        action = ACTION_RE.match(given[at - 2][1]) if at is not None and at >= 2 and given[at - 1][1] == "now" else None
        if action is None:
            continue
        bound, passed = bound_call(source, code, "requested_projection", where)
        requested = sorted(field for parameter, field in passed_fields(passed, projection, where).items()
                           if field == parameter)
        if not requested:
            raise ValueError(f"{where}: requested_projection is passed no member for a parameter of its name")
        entry = {"constructor": keys.group("constructor"), "action": action.group("action")}
        built = arguments(source, code, keys.end() - 1)
        passed_on = built[constructor["position"]][1] if constructor["position"] < len(built) else ""
        refusal = (f"{where}: RequestKeys::{keys.group('constructor')} is passed {passed_on or 'nothing'} for its "
                   f"{constructor['parameter']}, not what")
        if "variants" not in constructor:
            if not passes(code, passed_on, bound):
                raise ValueError(f"{refusal} requested_projection gives")
            found.append({**entry, "members": {constructor["parameter"]: requested}})
            continue
        resolution = selection["resolution"]
        resolved, resolving = bound_call(source, code, "resolve_selection", where)
        if not passes(code, passed_on, resolved):
            raise ValueError(f"{refusal} resolve_selection gives")
        if len(resolving) != len(resolution["parameters"]):
            raise ValueError(f"{where}: resolve_selection is passed {len(resolving)} values for "
                             f"{len(resolution['parameters'])} parameters")
        by_parameter = dict(zip(resolution["parameters"], resolving))
        whens = [rule["when"] for rule in resolution["unstated"] if "when" in rule]
        stated = PASSED_RE.match(by_parameter[resolution["stated"]])
        index = PASSED_RE.match(by_parameter[whens[1]])
        if stated is None or index is None or not by_parameter[whens[1]].endswith(".is_some()") \
                or bound is None or by_parameter[whens[0]] != bound:
            raise ValueError(f"{where}: resolve_selection is passed {', '.join(resolving)}, which this reading does "
                             f"not read")
        found.append({**entry, "members": {resolution["stated"]: [stated.group("field")], whens[0]: requested,
                                           whens[1]: [index.group("field")]}})
    return found


def arguments(source: str, code: str, opening: int) -> list[tuple[int, str]]:
    """The arguments of the call whose bracket opens at `opening` in `code` (the source masked), each with its place,
    as the source writes them, whitespace and comments left out."""
    end = closing(code, opening)
    spans, depth, start = [], 0, opening + 1
    for index in range(opening + 1, end):
        if code[index] in PAIRS:
            depth += 1
        elif code[index] in PAIRS.values():
            depth -= 1
        elif code[index] == "," and depth == 0:
            spans.append((start, index))
            start = index + 1
    spans.append((start, end))
    written = [(start, compact(LITERAL_RE.sub(lambda found: "" if found.group(0).startswith("/") else found.group(0),
                                              source[start:stop]))) for start, stop in spans]
    return [(start, text) for start, text in written if text]


def opened(code: str, at: int) -> int:
    """The place of the bracket opening the call `at` is an argument of."""
    depth = 0
    for index in range(at - 1, -1, -1):
        if code[index] in ")]}":
            depth += 1
        elif code[index] in "([{":
            if depth == 0:
                return index
            depth -= 1
    raise ValueError(f"the place {at} is in no call")


def chain(code: str, end: int) -> list[tuple[str, int, int]]:
    """The methods called one after another on what ends at `end` in `code`: each name and its brackets' places."""
    links = []
    index = end + 1
    while True:
        while index < len(code) and code[index].isspace():
            index += 1
        found = re.match(r"\.(?P<method>\w+)\(", code[index:])
        if found is None:
            return links
        opening = index + found.end() - 1
        links.append((found.group("method"), opening, closing(code, opening)))
        index = links[-1][2] + 1


def member(model: dict, operation: str, rust: str) -> str:
    """A member of the operation's request as botocore's model names it, from the emulator's Rust name of it."""
    shape = model["operations"][operation]["input"]["shape"]
    named = [name for name in model["shapes"][shape].get("members", {}) if snake(name) == rust]
    if len(named) != 1:
        raise ValueError(f"{operation}'s request has {len(named)} members named {rust} in Rust, not one")
    return named[0]


def member_within(model: dict, operation: str, rust: str) -> str:
    """A member anywhere in the operation's request as botocore's model names it, from the emulator's Rust name of it:
    one name, wherever the request's shapes carry it."""
    named, pending, seen = set(), [model["operations"][operation]["input"]["shape"]], set()
    while pending:
        shape = pending.pop()
        if shape in seen:
            continue
        seen.add(shape)
        spec = model["shapes"][shape]
        named |= {name for name in spec.get("members", {}) if snake(name) == rust}
        pending += [member["shape"] for member in spec.get("members", {}).values()]
        pending += [spec[field]["shape"] for field in ("member", "key", "value") if field in spec]
    if len(named) != 1:
        raise ValueError(f"{operation}'s request has {len(named)} members named {rust} in Rust, not one")
    return named.pop()


def handler(source: str, methods: dict[str, dict], where: str) -> list[dict]:
    """Every call in a handler of a method taking a parameter of the request: the method, what it passes, and the action
    of the keys it is in where the handler passes them the authorization behind an action named as a literal."""
    code = masked(source)
    placed = {}
    for found in KEYS_RE.finditer(code):
        given = arguments(source, code, opened(code, found.start()))
        at = next((index for index, (start, _) in enumerate(given) if start <= found.start()
                   and (index + 1 == len(given) or given[index + 1][0] > found.start())), None)
        action = ACTION_RE.match(given[at - 2][1]) if at is not None and at >= 2 and given[at - 1][1] == "now" else None
        opening = code.index("(", found.end() - 1)
        for method, link_opening, _ in chain(code, closing(code, opening)):
            if method in methods:
                placed[link_opening] = action.group("action") if action else None
    calls = []
    for method in methods:
        for found in re.finditer(rf"\.{method}\(", code):
            opening = found.end() - 1
            passed = arguments(source, code, opening)
            if len(passed) != 1:
                # Each of the methods takes one value: a call passing another number is of another type's method.
                continue
            call = {"method": method, "argument": passed[0][1]}
            if placed.get(opening):
                call["action"] = placed[opening]
            calls.append((opening, call))
    return [call for _, call in sorted(calls, key=lambda each: each[0])]


def handler_files(listing: str) -> list[str]:
    """The handlers' files of the crate's directory of them, as GitHub lists it."""
    entries = json.loads(listing)
    if not isinstance(entries, list):
        raise ValueError(f"{LISTING} lists no files: {str(entries)[:200]}")
    return sorted(entry["name"] for entry in entries
                  if entry.get("type") == "file" and entry["name"].endswith(".rs") and entry["name"] != "mod.rs")


def operation_named(model: dict, file: str) -> str:
    """The operation of botocore's model a handler's file is named for (`batch_get_item.rs`, BatchGetItem)."""
    named = [operation for operation in model["operations"] if snake(operation) == file.removesuffix(".rs")]
    if len(named) != 1:
        raise ValueError(f"botocore's DynamoDB model has {len(named)} operations named {file}, not one")
    return named[0]


def read_all(fetch=fetch_url) -> dict[str, str]:
    """The crate's list of handlers, each handler, the authorization module and the module resolving selections."""
    listing = fetch(LISTING)
    return {LISTING: listing, AUTHORIZATION: fetch(AUTHORIZATION), INDEXED_READ: fetch(INDEXED_READ),
            **{RAW + "ops/" + name: fetch(RAW + "ops/" + name) for name in handler_files(listing)}}


def build(fetch, model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
    methods = authorization(fetch(AUTHORIZATION))
    selection = selections(fetch(AUTHORIZATION), fetch(INDEXED_READ))
    projection = projection_parameters(fetch(INDEXED_READ))
    handlers = []
    for file in handler_files(fetch(LISTING)):
        where = RAW + "ops/" + file
        calls = handler(fetch(where), methods, where)
        selected = handler_selections(fetch(where), selection, projection, where)
        if not calls and not selected:
            continue
        operation = operation_named(model, file)
        for call in calls:
            passed = MEMBER_RE.match(call["argument"])
            if passed:
                call["member"] = member(model, operation, passed.group("member"))
        for each in selected:
            each["members"] = {parameter: [member_within(model, operation, rust) for rust in rusts]
                               for parameter, rusts in each["members"].items()}
        handlers.append({"file": file, "operation": operation, "calls": calls,
                         **({"selections": selected} if selected else {})})
    if not handlers:
        raise ValueError(f"no handler of {LISTING} passes a parameter of its request: its layout changed")
    return {
        "_source": {
            "repository": f"{REPOSITORY}/tree/main/{CRATE}",
            "files": [AUTHORIZATION, INDEXED_READ, LISTING],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "license": "CC0-1.0",
            "note": "AWS's emulator of DynamoDB: each method of its request keys taking a parameter of the request, "
                    "with the condition key it gives the value it sets and the default it sets where the request "
                    "gives none; and, for each operation's handler, every call of one of those methods, with what it "
                    "passes (the member of the request, as botocore names it, where it is one), and the action the "
                    "handler authorizes the keys the call is in for, where it names it as a literal. Also how its "
                    "constructors of request keys set the key whose value is a constant (the selection a read asks "
                    "for), with how a selection is resolved, and, for each handler, the members it builds them from "
                    "for an action named as a literal, by the parameter each is passed for.",
        },
        "methods": methods,
        "selections": selection,
        "handlers": handlers,
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the sources now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "AWS's emulator of DynamoDB", "dynamodb-condition-keys-sync",
                                lambda built: f"{len(built['methods'])} methods, {len(built['handlers'])} handlers")


if __name__ == "__main__":
    sys.exit(main())
