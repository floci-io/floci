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

The guide gives `dynamodb:LeadingKeys` as the partition key values of the items a request reaches; the emulator says
which, in `AddressedKeys`, the keys a handler passes its authorization:

    The partition-key values this request addresses, as AWS's documented `dynamodb:LeadingKeys` condition key reads
    them

with a constructor for each way a request addresses them (`of_maps`, the maps it names; `of_values`, the values its key
condition gives; `of_statement`, what its PartiQL statement does; `whole_table`, none of its own; `unknown`, a reading it
has none for), the text it gives each type of value as (`condition_key_text`), and, in its PartiQL module, the items
each kind of statement reaches by (`addressed_keys`: the map an INSERT stores, the partitions a filter's top-level
conjunction pins). This script reads those, each handler's call of a constructor with the members of its request it
passes, and, for a handler authorizing each element of a request by its own action, the member each element's variant
is read from, giving each path as botocore's model names it. The DynamoDB condition key table keeps the actions the
Service Reference gives the key, each read where the part naming its table starts.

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
# The store's types, among them the map of attribute values an item and a key are.
STATE = RAW + "state.rs"
# The PartiQL module, with the action each kind of statement performs.
PARTIQL = RAW + "state/partiql.rs"
MODEL = Path("dynamodb/2012-08-10")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-request-keys.json"
# What the sources say, the fields a refresh compares; the date they were read on is no change.
FIELDS = ("methods", "selections", "addressing", "handlers")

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
    re.compile(r"\bfor\s+(?P<names>&?\((?:[^()]|\([^()]*\))*\)|\w+)\s+in\b(?P<source>[^{]*)\{"),
)
# The map of attribute values the store declares an item, and a key, to be.
ITEM_RE = re.compile(r"\bpub type Item = HashMap<String, (?P<value>\w+)>;")
# How `condition_context` gives the partitions a call addresses as a key.
ADDRESSED_CONTEXT_RE = re.compile(r"letmutcontext:Vec<\(String,String\)>=keys\.(?P<field>\w+)\.values\.iter\(\)"
                                  r"\.flatten\(\)\.map\(\|(?P<value>\w+)\|\((?P<key>[A-Z_]+)\.to_string\(\),(?P=value)"
                                  r"\.clone\(\)\)\)\.collect\(\);")
# The ways a constructor of `AddressedKeys` sets the partitions: none of its own (a walk), none it can read, the
# partition attribute of each map it is passed, the text of each value it is passed, and by the statement it is passed.
WALK_RE = re.compile(r"^Self\{values:Some\(Vec::new\(\)\),?\}$")
UNKNOWN_RE = re.compile(r"^Self\{values:None,?\}$")
MAPS_RE = re.compile(r"^let(?P<partition>\w+)=(?P<table>\w+)\.partition_key_name\(\);Self::(?P<values>\w+)\("
                     r"(?P<maps>\w+)\.into_iter\(\)\.map\(\|(?P<map>\w+)\|(?P=map)\.get\((?P=partition)\)\)\)$")
VALUES_RE = re.compile(r"^letmut(?P<addressed>\w+)=Vec::new\(\);for(?P<value>\w+)in(?P<values>\w+)\{match(?P=value)"
                       r"\.and_then\((?P<text>\w+)\)\{Some\((?P<given>\w+)\)=>(?P=addressed)\.push\((?P=given)\),"
                       r"None=>returnSelf::(?P<unknown>\w+)\(\),?\}\}Self\{values:Some\((?P=addressed)\),?\}$")
STATEMENT_RE = re.compile(r"^let(?P<pinned>\w+)=\|(?P<predicate>\w+):&\w+\|\{Self::(?P<values>\w+)\(\[(?P<equalities>\w+)"
                          r"\((?P=predicate)\)\.get\((?P<table>\w+)\.partition_key_name\(\)\)\]\)\};match(?P<statement>\w+)"
                          r"\{(?P<arms>.*)\}$")
# An arm of `of_statement`, and what it addresses: the partition attribute of one map of the statement; the partition
# its filter pins; and, a filter being optional, the partition it pins or what a statement with none addresses.
STATEMENT_ARM_RE = re.compile(r"^\w+::(?P<variant>\w+)\((?P<binding>\w+)\)=>(?P<expression>.+)$")
STATEMENT_MAP_RE = re.compile(r"^Self::(?P<maps>\w+)\((?P<table>\w+),\[&(?P<binding>\w+)\.(?P<field>\w+)\]\)$")
STATEMENT_PINNED_RE = re.compile(r"^(?P<pinned>\w+)\(&(?P<binding>\w+)\.(?P<filter>\w+)\)$")
STATEMENT_FILTERED_RE = re.compile(r"^match&(?P<binding>\w+)\.(?P<filter>\w+)\{Some\((?P<given>\w+)\)=>(?P<pinning>.+?),"
                                   r"?None=>Self::(?P<unfiltered>\w+)\(\),?\}$")
STATEMENT_EQUALITY_RE = re.compile(r"^\{let(?P<equalities>\w+)=(?P<pinning>\w+)\((?P<given>\w+)\);match(?P=equalities)"
                                   r"\.get\((?P<table>\w+)\.partition_key_name\(\)\)\{Some\((?P<value>\w+)\)=>Self::"
                                   r"(?P<values>\w+)\(\[Some\((?P=value)\)\]\),None=>Self::(?P<unpinned>\w+)\(\),?\}\}$")
# An arm of `condition_key_text`: the type of a value, and how it gives its text: itself, or by a function it is passed
# to.
TEXT_ARM_RE = re.compile(r"^\w+::(?P<type>\w+)\((?P<value>\w+)\)=>(?P<expression>.+)$")
TEXT_FORMS = (re.compile(r"^Some\((?P<value>\w+)\.(?P<function>clone)\(\)\)$"),
              re.compile(r"^(?P<function>\w+)\((?P<value>\w+)\)\.ok\(\)$"),
              re.compile(r"^Some\((?:::)?(?P<function>(?:\w+::)*\w+)\((?P<value>\w+)\)\)$"))
# An arm of a method of the handler's own giving, by the variant of `self`, a field of what it holds or a literal.
FIELD_ARM_RE = re.compile(r"^Self::(?P<variant>\w+)\((?P<binding>\w+)\)=>&?(?P=binding)\.(?P<field>\w+)$")
LITERAL_ARM_RE = re.compile(r"^(?P<variants>Self::\w+\(_\)(?:\|Self::\w+\(_\))*)=>\"(?P<value>[^\"]+)\"$")
# The authorization of a call, and how a `Query` passes the partitions its key condition addresses: each value the
# partition attribute is compared equal to.
DENIAL_RE = re.compile(r"\bauthorization::denial\w*\(")
ADDRESSING_RE = re.compile(r"\b(?:AddressedKeys::(?P<constructor>\w+)|RequestKeys::(?P<keys>\w+))\(")
COMPARED_RE = re.compile(r"^(?P<comparisons>\w+)\.iter\(\)\.filter\(\|(?P<each>\w+)\|\{?(?P=each)\.attribute==(?P<table>\w+)"
                         r"\.partition_key_name\(\)&&(?P=each)\.operator==\w+::Equal\}?\)\.map\(\|(?P=each)\|\{?(?P=each)"
                         r"\.operands\.first\(\)\.and_then\(\w+::defined\)\}?\)$")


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


def matched_arms(text: str, where: str) -> list[str]:
    """The arms of the one `match` a function's body, without its whitespace, is."""
    found = re.match(r"^match&?\w+\{", text)
    if found is None or closing(text, found.end() - 1) != len(text) - 1:
        raise ValueError(f"{where}: a function read here is no single match: its layout changed")
    return parts(text[found.end():-1])


def kind(kinds: dict[str, dict], constructor: str, addresses: str, where: str) -> str:
    """`constructor`, refused unless it is a constructor of `AddressedKeys` setting the partitions as `addresses`."""
    if kinds.get(constructor, {}).get("addresses") != addresses:
        raise ValueError(f"{where}: AddressedKeys::{constructor} is no constructor setting the partitions as "
                         f"{addresses}")
    return constructor


def addressing(source: str, state: str, partiql: str) -> dict:
    """How the emulator gives the partitions a call addresses as a key: the key; the value type of the map of attribute
    values a key or an item is; how each constructor of `AddressedKeys` sets them (`maps`, the partition attribute of
    each map it is passed; `values`, the text of each value it is passed; `none`, none of its own, a walk; `unknown`,
    none it can read; `statement`, by the statement it is passed), with the place of what it is passed; each
    constructor of `RequestKeys` setting them from one of those; the function each type of value gives its text by,
    `clone` for the value itself; and, for each kind of statement, the action it performs and what it addresses: the
    partition attribute of a map of it, or the partition its filter pins, with what a statement pinning none, and one
    with no filter, addresses. Any other form is refused."""
    code = masked(source)
    names = constants(source, STRING_CONSTANT_RE)
    start, end = body(code, r"\bfn condition_context\(", AUTHORIZATION)
    keyed = ADDRESSED_CONTEXT_RE.search(compact(code[start:end]))
    if keyed is None or keyed.group("key") not in names:
        raise ValueError(f"{AUTHORIZATION}: condition_context gives the partitions a call addresses otherwise than "
                         f"this reading reads")
    item = ITEM_RE.search(masked(state))
    if item is None:
        raise ValueError(f"{STATE}: no map of attribute values declared as Item: its layout changed")
    start, end = body(code, r"\bimpl AddressedKeys\b", AUTHORIZATION)
    kinds, read, statement = {}, {}, None
    for found in CONSTRUCTOR_RE.finditer(code, start, end):
        opening = code.index("{", found.end())
        text = compact(code[opening + 1:closing(code, opening)])
        declared, name = parameters(found.group("parameters")), found.group("constructor")
        maps, values, statement_ = MAPS_RE.match(text), VALUES_RE.match(text), STATEMENT_RE.match(text)
        if WALK_RE.match(text) and not declared:
            kinds[name] = {"addresses": "none"}
        elif UNKNOWN_RE.match(text) and not declared:
            kinds[name] = {"addresses": "unknown"}
        elif maps and {maps.group("maps"), maps.group("table")} <= set(declared):
            kinds[name] = {"addresses": "maps", "position": declared.index(maps.group("maps"))}
            read[name] = maps
        elif values and values.group("values") in declared:
            kinds[name] = {"addresses": "values", "position": declared.index(values.group("values"))}
            read[name] = values
        elif statement_ and {statement_.group("statement"), statement_.group("table")} <= set(declared) \
                and statement is None:
            kinds[name] = {"addresses": "statement", "position": declared.index(statement_.group("statement"))}
            statement = statement_
        else:
            raise ValueError(f"{AUTHORIZATION}: AddressedKeys::{name} sets the partitions as {text}, which this "
                             f"reading does not read")
    by_kind = {}
    for name, each in kinds.items():
        if by_kind.setdefault(each["addresses"], name) != name:
            raise ValueError(f"{AUTHORIZATION}: two constructors of AddressedKeys set the partitions as "
                             f"{each['addresses']}")
    if set(by_kind) != {"none", "unknown", "maps", "values", "statement"}:
        raise ValueError(f"{AUTHORIZATION}: the constructors of AddressedKeys set the partitions as "
                         f"{', '.join(sorted(by_kind))}, not as this reading reads")
    kind(kinds, read[by_kind["maps"]].group("values"), "values", AUTHORIZATION)
    values = read[by_kind["values"]]
    kind(kinds, values.group("unknown"), "unknown", AUTHORIZATION)
    kind(kinds, statement.group("values"), "values", AUTHORIZATION)
    return {"key": names[keyed.group("key")], "item": item.group("value"), "constructors": dict(sorted(kinds.items())),
            "requestKeys": request_keys(code, kinds),
            "texts": texts(source, code, values.group("text")),
            "statements": statements(statement, kinds, partiql)}


def request_keys(code: str, kinds: dict[str, dict]) -> dict[str, str]:
    """Each constructor of `RequestKeys` setting the partitions from a constructor of `AddressedKeys` it passes its own
    parameters on to, in their order, or nothing: that constructor."""
    found = {}
    for each in CONSTRUCTOR_RE.finditer(code):
        opening = code.index("{", each.end())
        text = compact(code[opening + 1:closing(code, opening)])
        set_by = re.search(rf"\b(?P<field>\w+):AddressedKeys::(?P<constructor>\w+)\((?P<arguments>[^()]*)\)", text)
        if set_by and set_by.group("constructor") in kinds:
            passed = [argument for argument in set_by.group("arguments").split(",") if argument]
            if passed and passed != parameters(each.group("parameters")):
                raise ValueError(f"{AUTHORIZATION}: RequestKeys::{each.group('constructor')} passes AddressedKeys::"
                                 f"{set_by.group('constructor')} other than its own parameters in their order")
            found[each.group("constructor")] = set_by.group("constructor")
    return dict(sorted(found.items()))


def texts(source: str, code: str, function: str) -> dict[str, str]:
    """The function each type of value `function` gives a text for gives it by, `clone` for the value itself; every
    other type must give none."""
    start, end = body(code, rf"\bfn {function}\(", AUTHORIZATION)
    arms = matched_arms(compact(code[start:end]), AUTHORIZATION)
    if arms[-1:] != ["_=>None"]:
        raise ValueError(f"{AUTHORIZATION}: {function} gives a text for every type: its layout changed")
    given = {}
    for arm in arms[:-1]:
        found = TEXT_ARM_RE.match(arm)
        form = next((each.match(found.group("expression")) for each in TEXT_FORMS
                     if found and each.match(found.group("expression"))), None)
        if form is None or form.group("value") != found.group("value"):
            raise ValueError(f"{AUTHORIZATION}: {function} gives a text as {arm}, which this reading does not read")
        given[found.group("type")] = form.group("function")
    return dict(sorted(given.items()))


def statements(statement: re.Match, kinds: dict[str, dict], partiql: str) -> dict[str, dict]:
    """Each kind of statement `of_statement` addresses the partitions of, by its variant: the action it performs, as
    the statement's own `action` gives it, and the map whose partition attribute it addresses, or the filter whose
    pinned partition it addresses, with what one pinning none (`unpinned`) and one stating no filter (`unfiltered`)
    addresses."""
    pinned = statement.group("pinned")
    found, enum = {}, None
    for arm in parts(statement.group("arms")):
        each = STATEMENT_ARM_RE.match(arm)
        if each is None:
            raise ValueError(f"{AUTHORIZATION}: of_statement addresses {arm}, which this reading does not read")
        enum = enum or arm.split("::", 1)[0]
        expression, binding = each.group("expression"), each.group("binding")
        mapped, alone = STATEMENT_MAP_RE.match(expression), STATEMENT_PINNED_RE.match(expression)
        filtered = STATEMENT_FILTERED_RE.match(expression)
        if mapped and mapped.group("binding") == binding:
            kind(kinds, mapped.group("maps"), "maps", AUTHORIZATION)
            entry = {"map": mapped.group("field")}
        elif alone and alone.group("binding") == binding and alone.group("pinned") == pinned:
            entry = {"filter": alone.group("filter"), "unpinned": "unknown"}
        elif filtered and filtered.group("binding") == binding:
            pinning = filtered.group("pinning")
            equality = STATEMENT_EQUALITY_RE.match(pinning)
            if pinning == f"{pinned}({filtered.group('given')})":
                unpinned = "unknown"
            elif equality and equality.group("given") == filtered.group("given") \
                    and equality.group("pinning") == statement.group("equalities"):
                kind(kinds, equality.group("values"), "values", AUTHORIZATION)
                unpinned = kinds[equality.group("unpinned")]["addresses"] if equality.group("unpinned") in kinds else ""
            else:
                raise ValueError(f"{AUTHORIZATION}: of_statement pins a partition as {pinning}, which this reading "
                                 f"does not read")
            unfiltered = kinds.get(filtered.group("unfiltered"), {}).get("addresses")
            if {unpinned, unfiltered} - {"none", "unknown"}:
                raise ValueError(f"{AUTHORIZATION}: of_statement addresses a statement pinning no partition as "
                                 f"neither a walk nor none it can read")
            entry = {"filter": filtered.group("filter"), "unpinned": unpinned, "unfiltered": unfiltered}
        else:
            raise ValueError(f"{AUTHORIZATION}: of_statement addresses {arm}, which this reading does not read")
        found[each.group("variant")] = entry
    actions = statement_actions(partiql, enum)
    if set(actions) != set(found):
        raise ValueError(f"{PARTIQL}: {enum}::action gives the actions of {', '.join(sorted(actions))}, not of the "
                         f"statements of_statement addresses")
    return {variant: {"action": actions[variant], **entry} for variant, entry in sorted(found.items())}


def statement_actions(partiql: str, enum: str) -> dict[str, str]:
    """The action `enum`'s `action` method gives each of its variants."""
    code = masked(partiql)
    start, end = body(code, rf"\bimpl {enum}\b", PARTIQL)
    start, end = body(code, r"\bpub fn action\(&self\) -> &'static str", PARTIQL, start, end)
    return literal_arms(partiql, code, start, end, PARTIQL)


def literal_arms(source: str, code: str, start: int, end: int, where: str) -> dict[str, str]:
    """The literal a method of a `match` on `self` gives each variant, the method's body spanning `start` to `end`."""
    text = compact(LITERAL_RE.sub(lambda found: found.group(0) if found.group(0)[0] in "\"'" else " ",
                                  source[start:end]))
    given = {}
    for arm in matched_arms(text, where):
        found = LITERAL_ARM_RE.match(arm)
        if found is None:
            raise ValueError(f"{where}: a method gives {arm}, which this reading does not read")
        for variant in re.findall(r"Self::(\w+)\(_\)", found.group("variants")):
            given[variant] = found.group("value")
    return given


def enclosing(code: str, at: int, where: str) -> tuple[int, int]:
    """The span of the body of the innermost function `at` is in."""
    spans = [(opening + 1, closing(code, opening)) for opening in
             (found.end() - 1 for found in re.finditer(r"\bfn\s+\w+[^{;]*\{", code))]
    inside = [(start, end) for start, end in spans if start <= at < end]
    if not inside:
        raise ValueError(f"{where}: the place {at} is in no function")
    return max(inside)


def origins(code: str, text: str) -> list[str]:
    """`text`, and the source of every binding a name in it, or in such a source, is carried from in `code`; the
    handler's request, `input`, is no binding."""
    found, pending, seen = [text], [text], {"input"}
    while pending:
        names = set(re.findall(r"(?<![.\w:])([a-z_]\w*)\b(?!\s*(?:\(|::|!))", pending.pop())) - seen
        seen |= names
        for carrying in CARRYING:
            for each in carrying.finditer(code):
                if names & set(re.findall(r"\b[a-z_]\w*", each.group("names"))):
                    source = compact(each.group("source"))
                    found.append(source)
                    pending.append(source)
    return found


def fields(code: str, text: str) -> list[str]:
    """The fields read in `text` and in what it is carried from, method calls aside."""
    return sorted({field for each in origins(code, text) for field in re.findall(r"\.([a-z_]\w*)\b(?!\s*\()", each)})


def method_arms(source: str, code: str, method: str, where: str) -> tuple[str, int, int]:
    """The type a method of the handler's own, on `self`, is of, and its body's span."""
    found = list(re.finditer(rf"\bfn {method}\(&self\)", code))
    if len(found) != 1:
        raise ValueError(f"{where}: {len(found)} methods named {method}, not one")
    impls = [each for each in re.finditer(r"\bimpl(?:<[^>]*>)?\s+(?P<type>\w+)(?:<[^>]*>)?\s*\{", code)
             if each.end() - 1 < found[0].start() < closing(code, each.end() - 1)]
    if len(impls) != 1:
        raise ValueError(f"{where}: {method} is a method of no one type")
    start, end = body(code, rf"\bfn {method}\(&self\)", where)
    return impls[0].group("type"), start, end


def dispatched(source: str, code: str, receiver_method: str, action_method: str, where: str) -> list[dict]:
    """The maps a method of the handler's own gives by the variant of a type's value, each with the action another
    method of it gives that variant and the type the variant holds."""
    owner, start, end = method_arms(source, code, receiver_method, where)
    by_variant = {}
    for arm in matched_arms(compact(code[start:end]), where):
        found = FIELD_ARM_RE.match(arm)
        if found is None:
            raise ValueError(f"{where}: {receiver_method} gives {arm}, which this reading does not read")
        by_variant[found.group("variant")] = found.group("field")
    action_owner, start, end = method_arms(source, code, action_method, where)
    actions = literal_arms(source, code, start, end, where)
    start, end = body(code, rf"\benum {owner}\b", where)
    held = dict(re.findall(r"(\w+)\(\s*&\s*(?:'\w+\s+)?(\w+)\s*\)", code[start:end]))
    if action_owner != owner or set(actions) != set(by_variant) or set(held) != set(by_variant) \
            or any(not ACTION_RE.match(f'"{action}"') for action in actions.values()):
        raise ValueError(f"{where}: {owner}'s {receiver_method}, {action_method} and variants are not one set")
    return [{"variant": variant, "action": actions[variant], "shape": held[variant], "field": field}
            for variant, field in sorted(by_variant.items())]


def key_condition(code: str, fn_code: str, comparisons: str, where: str) -> dict:
    """The members of the request a `Query`'s key condition is read from, by the function its comparisons are bound
    from: the expression, the members passed with it in order, and the legacy conditions read where it states
    none."""
    bound = [each for each in CARRYING[0].finditer(fn_code) if each.group("names") == comparisons]
    called = re.match(r"^(?P<function>\w+)\(&input\)", compact(bound[0].group("source"))) if len(bound) == 1 else None
    if called is None:
        raise ValueError(f"{where}: the comparisons are bound otherwise than this reading reads")
    start, end = body(code, rf"\bfn {called.group('function')}\(", where)
    text = compact(code[start:end])
    legacy = re.search(r"let(?P<stated>\w+)=input\.(?P<member>\w+)\.as_ref\(\);let(?P<legacy>\w+)=(?P=stated)\.filter\(",
                       text)
    matched = re.search(r"match\(input\.(?P<expression>\w+)\.as_deref\(\),(?P<legacy>\w+)\)\{", text)
    parsed = re.search(r"\(Some\((?P<given>\w+)\),None\)=>(?P<parser>\w+)\((?P=given),(?P<arguments>(?:input\.\w+\.as_ref"
                       r"\(\),)+)", text)
    if not legacy or not matched or not parsed or matched.group("legacy") != legacy.group("legacy") \
            or not re.search(rf"\(None,Some\((?P<conditions>\w+)\)\)=>(?P=conditions)\.iter\(\)", text):
        raise ValueError(f"{where}: {called.group('function')} reads a key condition otherwise than this reading reads")
    return {"expression": matched.group("expression"),
            "arguments": re.findall(r"input\.(\w+)\.as_ref\(\)", parsed.group("arguments")),
            "legacy": legacy.group("member")}


def handler_addressing(source: str, reading: dict, where: str) -> list[dict]:
    """Each place a handler passes the authorization the partitions its call addresses: the action it names, as a
    literal, or each the variants of the value it dispatches on give; the constructor of `AddressedKeys` the keys are
    built by, the keys or what they are carried from naming it; and what it is passed: the fields its maps are read
    from, or, for a dispatch, each variant's field and the type it holds; the members a `Query`'s key condition is
    read from; or the members a statement and its parameters are read from."""
    code = masked(source)
    constructors, through = reading["constructors"], reading["requestKeys"]
    found = []
    for denial in DENIAL_RE.finditer(code):
        given = [text for _, text in arguments(source, code, denial.end() - 1)]
        if "now" not in given or given.index("now") == 0:
            raise ValueError(f"{where}: an authorization is passed no time behind its action")
        if given.index("now") == len(given) - 1:
            # The authorization of a call passing no keys of its own: none of the partitions its request names.
            continue
        action, keys = given[given.index("now") - 1], given[given.index("now") + 1]
        start, end = enclosing(code, denial.start(), where)
        fn_code = code[start:end]
        calls = [(each, text) for text in origins(fn_code, keys) for each in ADDRESSING_RE.finditer(text)
                 if each.group("constructor") in constructors or each.group("keys") in through]
        if len(calls) != 1:
            raise ValueError(f"{where}: an authorization's keys address the partitions by {len(calls)} constructors, "
                             f"not one")
        call, text = calls[0]
        constructor = call.group("constructor") or through[call.group("keys")]
        spec = constructors[constructor]
        passed = parts(text[call.end():closing(text, call.end() - 1)])
        argument = passed[spec["position"]] if "position" in spec and spec["position"] < len(passed) else ""
        literal = ACTION_RE.match(action)
        entry = {"constructor": constructor}
        if spec["addresses"] == "statement":
            entry.update(statement_members(source, code, where))
            if not re.match(r"^\w+\.action\(\)$", action):
                raise ValueError(f"{where}: a statement is authorized for {action}, not the action it performs")
        elif spec["addresses"] == "maps" and re.match(r"^\[\w+\.\w+\(\)\]$", argument) and literal is None:
            receiver_method = re.match(r"^\[\w+\.(\w+)\(\)\]$", argument).group(1)
            action_method = re.match(r"^\w+\.(\w+)\(\)$", action)
            if action_method is None:
                raise ValueError(f"{where}: a dispatched map is authorized for {action}, which this reading does not "
                                 f"read")
            entry["variants"] = dispatched(source, code, receiver_method, action_method.group(1), where)
        elif literal is None:
            raise ValueError(f"{where}: the partitions are authorized for {action}, not an action named as a literal")
        elif spec["addresses"] == "maps":
            entry.update({"action": literal.group("action"), "fields": fields(fn_code, argument)})
        elif spec["addresses"] == "values":
            compared = COMPARED_RE.match(argument)
            if compared is None:
                raise ValueError(f"{where}: AddressedKeys::{constructor} is passed {argument}, which this reading "
                                 f"does not read")
            entry.update({"action": literal.group("action"),
                          "keyCondition": key_condition(code, fn_code, compared.group("comparisons"), where)})
        elif spec["addresses"] == "none":
            entry["action"] = literal.group("action")
        else:
            raise ValueError(f"{where}: the keys address the partitions by AddressedKeys::{constructor}, which no "
                             f"handler passes")
        found.append(entry)
    return found


def statement_members(source: str, code: str, where: str) -> dict:
    """The members a handler's statements and their parameters are read from: what each call of `parse_statement`
    is passed, the statement a member of what it reads, and the parameters bound from one."""
    read = set()
    for call in re.finditer(r"\bparse_statement\(", code):
        passed = [text for _, text in arguments(source, code, call.end() - 1)]
        start, end = enclosing(code, call.start(), where)
        statement = re.match(r"^&\w+\.(\w+)$", passed[0]) if passed else None
        bound = [compact(each.group("source")) for each in CARRYING[0].finditer(code[start:end])
                 if len(passed) == 2 and f"&{each.group('names')}" == passed[1]]
        parameters_ = re.match(r"^\w+\.(\w+)\.", bound[0]) if len(bound) == 1 else None
        if statement is None or parameters_ is None:
            raise ValueError(f"{where}: parse_statement is passed {', '.join(passed)}, which this reading does not read")
        read.add((statement.group(1), parameters_.group(1)))
    if len(read) != 1:
        raise ValueError(f"{where}: the statements are parsed from {len(read)} sets of members, not one")
    statement, parameters_ = read.pop()
    return {"statement": statement, "parameters": parameters_}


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


def attribute_maps(model: dict, shape: str, value: str, prefix: tuple[str, ...] = (),
                   seen: frozenset[str] = frozenset()) -> list[tuple[str, ...]]:
    """Every path from `shape` to a map of `value`s, each step a member's name or `*` for an element or a value; a
    `value` itself is not walked into."""
    spec = model["shapes"][shape]
    if spec["type"] == "map" and spec["value"]["shape"] == value:
        return [prefix]
    if shape in seen or shape == value:
        return []
    found = []
    for name, member in spec.get("members", {}).items():
        found += attribute_maps(model, member["shape"], value, prefix + (name,), seen | {shape})
    for side in ("member", "value"):
        if side in spec:
            found += attribute_maps(model, spec[side]["shape"], value, prefix + ("*",), seen | {shape})
    return found


def maps_read(model: dict, shape: str, value: str, rusts: list[str], where: str) -> list[str]:
    """The paths from `shape` to a map of `value`s whose every member the emulator's Rust names reads."""
    found = sorted(".".join(path) for path in attribute_maps(model, shape, value)
                   if all(step == "*" or snake(step) in rusts for step in path))
    if not found:
        raise ValueError(f"{where}: {shape} has no map of {value}s along the fields {', '.join(rusts)}")
    return found


def resolve_addressing(model: dict, operation: str, value: str, entry: dict, where: str) -> None:
    """`entry`, a handler's place of addressing the partitions, with the request's members spelled as botocore's model
    names them: the paths of the maps of attribute values it reads, from the request or, for a dispatch, from the type
    each variant holds; the members of a key condition; and the members of a statement and its parameters."""
    input_shape = model["operations"][operation]["input"]["shape"]
    if "fields" in entry:
        entry["maps"] = maps_read(model, input_shape, value, entry.pop("fields"), where)
    for variant in entry.get("variants", []):
        if variant["shape"] not in model["shapes"]:
            raise ValueError(f"{where}: {variant['variant']} holds {variant['shape']}, no shape of botocore's model")
        variant["maps"] = maps_read(model, variant["shape"], value, [variant["field"]], where)
    if "keyCondition" in entry:
        condition = entry["keyCondition"]
        entry["keyCondition"] = {"expression": member(model, operation, condition["expression"]),
                                 "arguments": [member(model, operation, rust) for rust in condition["arguments"]],
                                 "legacy": member(model, operation, condition["legacy"])}
    for field in ("statement", "parameters"):
        if field in entry:
            entry[field] = member_within(model, operation, entry[field])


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
    """The crate's list of handlers, each handler, the authorization module, the module resolving selections, the
    store's types and the PartiQL module."""
    listing = fetch(LISTING)
    return {LISTING: listing, AUTHORIZATION: fetch(AUTHORIZATION), INDEXED_READ: fetch(INDEXED_READ),
            STATE: fetch(STATE), PARTIQL: fetch(PARTIQL),
            **{RAW + "ops/" + name: fetch(RAW + "ops/" + name) for name in handler_files(listing)}}


def build(fetch, model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
    methods = authorization(fetch(AUTHORIZATION))
    selection = selections(fetch(AUTHORIZATION), fetch(INDEXED_READ))
    projection = projection_parameters(fetch(INDEXED_READ))
    reading = addressing(fetch(AUTHORIZATION), fetch(STATE), fetch(PARTIQL))
    handlers = []
    for file in handler_files(fetch(LISTING)):
        where = RAW + "ops/" + file
        calls = handler(fetch(where), methods, where)
        selected = handler_selections(fetch(where), selection, projection, where)
        addressed = handler_addressing(fetch(where), reading, where)
        if not calls and not selected and not addressed:
            continue
        operation = operation_named(model, file)
        for call in calls:
            passed = MEMBER_RE.match(call["argument"])
            if passed:
                call["member"] = member(model, operation, passed.group("member"))
        for each in selected:
            each["members"] = {parameter: [member_within(model, operation, rust) for rust in rusts]
                               for parameter, rusts in each["members"].items()}
        for each in addressed:
            resolve_addressing(model, operation, reading["item"], each, where)
        handlers.append({"file": file, "operation": operation, "calls": calls,
                         **({"selections": selected} if selected else {}),
                         **({"addressing": addressed} if addressed else {})})
    if not handlers:
        raise ValueError(f"no handler of {LISTING} passes a parameter of its request: its layout changed")
    return {
        "_source": {
            "repository": f"{REPOSITORY}/tree/main/{CRATE}",
            "files": [AUTHORIZATION, INDEXED_READ, STATE, PARTIQL, LISTING],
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
                    "for an action named as a literal, by the parameter each is passed for. Also how its constructors "
                    "of the partitions a call addresses set them, the text each type of value gives, and what each "
                    "kind of statement addresses, and, for each handler, the constructor its authorization's keys "
                    "address the partitions by, for the action it names, with the maps of attribute values it reads "
                    "them from (each path of the request, as botocore names it, whose members it reads), the members "
                    "a key condition, or a statement and its parameters, is read from.",
        },
        "methods": methods,
        "selections": selection,
        "addressing": reading,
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
