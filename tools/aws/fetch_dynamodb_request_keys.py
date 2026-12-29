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
the key `condition_context` gives the value each sets as and the default it sets where the request gives none, and, at
each place a handler passes the authorization its keys, the method each value is passed to, with what it passes: a
member of the handler's request, as botocore's DynamoDB model names it (`input.return_values`, ReturnValues), or of
the part of the request the place authorizes (a transaction's item,
`requested.return_values_on_condition_check_failure()`, read through the method of the handler's own type giving each
variant's field). A name is followed through its `let` binding, or, a parameter of its function, through what every
call of the function passes it. A source written otherwise than this reading reads is refused, so a changed emulator
fails rather than giving a reading. Nothing in the output is written by hand.

The guide's PartiQL and transactions pages give `dynamodb:EnclosingOperation` as the operation a call is performed
inside, and the PartiQL page `dynamodb:FullTableScan` as whether a statement reads its whole table. The emulator gives
the first by the method of `RequestKeys` setting it (`within`), passed a variant of its own type, which a method of that
type names (`EnclosingOperation::name`), and the second in the keys of a statement (`of_statement`), as its PartiQL
planner decides it (`statement_scans_whole_source`: never for an INSERT, otherwise unless its filter pins the partition
key of the source it reads, the index's own where it names one). This script reads both, and, at each place, the
operation it is performed inside and the one kind of statement it narrows its statement to, if any.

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
Service Reference gives the key, a part's paths read from the part.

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
# The module planning a parsed statement, where whether a statement reads its whole source is decided.
PLANS = RAW + "state/partiql/plans.rs"
# The modules parsing a read's filter and a write's condition, each in the grammar it is written in.
READ_FILTER = RAW + "state/read_filter.rs"
CONDITIONS = RAW + "state/expressions/legacy_conditions.rs"
# The modules deciding whether the caller of a call on a table's items may use the KMS key the table is encrypted under,
# giving the encryption context that key is used under, recording the key a table holds and describing it, and the
# table's own description, with the KMS crate's store naming the managers of keys.
KEY_USE = RAW + "state/encryption_access.rs"
KEY_CONTEXT = RAW + "state/encryption_grant.rs"
ENCRYPTION = RAW + "state/encryption.rs"
TABLE = RAW + "state/table.rs"
KMS_STATE = "https://raw.githubusercontent.com/aws/aws-emulator/main/services/service-com-amazonaws-kms-trentservice/" \
            "src/state.rs"
MODEL = Path("dynamodb/2012-08-10")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-request-keys.json"
# What the sources say, the fields a refresh compares; the date they were read on is no change.
FIELDS = ("methods", "selections", "addressing", "enclosing", "fullTableScan", "attributes", "handlers", "keyUse")
# How `condition_context` gives the attributes a call names as a key: each name the field holds, under the key.
ATTRIBUTES_CONTEXT_RE = re.compile(r"context\.extend\(keys\.(?P<field>\w+)\.iter\(\)\.flatten\(\)"
                                   r"\.map\(\|(?P<value>\w+)\|\((?P<key>[A-Z_]+)\.to_string\(\),"
                                   r"(?P=value)\.clone\(\)\)\),?\);")
# The grammars a request's expression is parsed in, each by the call parsing it, passed the member it is read from.
GRAMMAR_RES = {"condition": re.compile(r"(?<!fn )\bParsedCondition::parse\("),
               "update": re.compile(r"(?<!fn )\bParsedUpdate::parse\("),
               "projection": re.compile(r"(?<!fn )\brequested_projection\(")}
# A key condition, parsed by the one function reading it, from the member of the request a match reads it from.
KEY_CONDITION_RE = re.compile(r"\bmatch\(input\.(?P<field>\w+)\.as_deref\(\),\w+\)\{(?:(?!\bmatch\().)*?"
                              r"\(Some\((?P<bound>\w+)\),None\)=>parse_key_condition_expression\((?P=bound),")
# A check of a request's substitution tables against each expression it carries, named by its member.
CHECKED_RE = re.compile(r"\.check_(?:all_referenced(?:_outside|_in_element)?|tables_well_formed)\(")
# A request's substitution tables, the first the attribute names its expressions' tokens stand for.
SUBSTITUTIONS_RE = re.compile(r"\bSubstitutions::new\(")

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
MEMBER_RE = re.compile(r"^input\.(?P<member>\w+)(?:\.as_deref\(\)|\.as_ref\(\))?$")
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
# An arm of a method of the handler's own giving, by the variant of `self`, a field of what it holds, that field's
# optional text, or a literal.
FIELD_ARM_RE = re.compile(r"^Self::(?P<variant>\w+)\((?P<binding>\w+)\)=>&?(?P=binding)\.(?P<field>\w+)$")
TEXT_FIELD_ARM_RE = re.compile(r"^Self::(?P<variant>\w+)\((?P<binding>\w+)\)=>(?P=binding)\.(?P<field>\w+)"
                               r"\.as_(?:deref|ref)\(\)$")
LITERAL_ARM_RE = re.compile(r"^(?P<variants>Self::\w+\(_\)(?:\|Self::\w+\(_\))*)=>\"(?P<value>[^\"]+)\"$")
# The method of `RequestKeys` setting the operation a call is performed inside, passed it whole, how it sets it, how
# `condition_context` gives it, by a method of the operation's type, and an arm of that method.
ENCLOSED_RE = re.compile(r"\bpub fn (?P<method>\w+)\(mut self, (?P<parameter>\w+): (?P<type>\w+)\) -> Self\b")
ENCLOSED_SET_RE = re.compile(r"^self\.(?P<field>\w+)=Some\((?P<parameter>\w+)\);self$")
ENCLOSED_CONTEXT_RE = re.compile(r"ifletSome\((?P<value>\w+)\)=keys\.(?P<field>\w+)\{context\.push\(\((?P<key>[A-Z_]+)"
                                 r"\.to_string\(\),(?P=value)\.(?P<name>\w+)\(\)\.to_string\(\),?\)\);\}")
UNIT_ARM_RE = re.compile(r"^Self::(?P<variant>\w+)=>\"(?P<value>[^\"]+)\"$")
# How `condition_context` gives a boolean as a key, by the constant text of each answer.
FLAG_CONTEXT_RE = re.compile(r"ifletSome\((?P<value>\w+)\)=keys\.(?P<field>\w+)\{context\.push\(\((?P<key>[A-Z_]+)"
                             r"\.to_string\(\),if(?P=value)\{(?P<true>[A-Z_]+)\.to_string\(\)\}else\{(?P<false>[A-Z_]+)"
                             r"\.to_string\(\)\},?\)\);\}")
# Whether a statement reads its whole source: by its filter and the index it names, unless the filter pins the
# partition key of that source, which the source's own function names; and an arm of the `match` on the statement.
SCANS_RE = re.compile(r"^let(?P<scans>\w+)=\|(?P<filter>\w+):Option<&\w+>,(?P<index>\w+):Option<&str>\|\{letSome\("
                      r"(?P<partition>\w+)\)=(?P<source>\w+)\((?P<table>\w+),(?P=index)\)else\{returntrue;\};!(?P=filter)"
                      r"\.is_some_and\(\|(?P<each>\w+)\|(?P<pinning>\w+)\((?P=each)\)\.contains_key\(&(?P=partition)\)\)"
                      r"\};match(?P<statement>\w+)\{(?P<arms>.*)\}$")
SCANS_ARM_RE = re.compile(r"^(?P<variants>\w+::\w+\((?P<binding>_|\w+)\)(?:\|\w+::\w+\((?P=binding)\))*)=>\{?(?P<expression>"
                          r"[^{}]+?)\}?$")
SOURCE_KEY_RE = re.compile(r"^match(?P<index>\w+)\.and_then\(\|(?P<named>\w+)\|\w+\((?P<table>\w+),(?P=named)\)\)\{"
                           r"Some\(\((?P<schema>\w+),_\)\)=>(?P=schema)\.iter\(\)\.find\(\|(?P<element>\w+)\|(?P=element)"
                           r"\.key_type==\"(?P<partition>\w+)\"\)\.map\(\|(?P=element)\|(?P=element)"
                           r"\.attribute_name\.clone\(\)\),None=>"
                           r"Some\((?P=table)\.partition_key_name\(\)\.to_string\(\)\),?\}$")
# The authorization of a call, and how a `Query` passes the partitions its key condition addresses: each value the
# partition attribute is compared equal to.
DENIAL_RE = re.compile(r"\bauthorization::denial\w*\(")
ADDRESSING_RE = re.compile(r"\b(?:AddressedKeys::(?P<constructor>\w+)|RequestKeys::(?P<keys>\w+))\(")
# How the use of a table's KMS key is decided for the caller: the function deciding it, the table's field holding its
# encryption, read as an option, the field of that encryption naming the key resolved, the one manager whose keys alone
# it decides, the use, by the constant naming the KMS operation, made through the service's endpoint, and the context it
# is decided under, by the function of the context module giving it, passed the table's field it is.
KEY_USE_FUNCTION_RE = re.compile(r"\bpubfn(?P<function>\w*key_use_denial)\b")
KEY_USE_OF_RE = re.compile(r",table:&super::(?P<type>\w+),?\)->Option<String>\{")
KEY_USE_ENCRYPTION_RE = re.compile(r"\blet(?P<binding>\w+)=table\.(?P<field>\w+)\.as_ref\(\)\?;")
KEY_USE_KEY_RE = re.compile(r"\.resolve\(&table\.region,&(?P<binding>\w+)\.(?P<field>\w+)\)")
KEY_USE_MANAGER_RE = re.compile(r"\bifkey\.(?P<field>\w+)!=kms_store::(?P<manager>[A-Z_]+)\{returnNone;\}")
KEY_USE_THROUGH_RE = re.compile(r"\bRequestedUse::through_service\((?P<operation>[A-Z_]+),")
KEY_USE_CONTEXT_RE = re.compile(r"\bSome\(&super::encryption_grant::(?P<function>\w+)\(&table\.(?P<field>\w+),?\)\)")
# The pairs of the encryption context: each key, by its constant, with what it holds, the parameter of the function
# giving it or the account the emulator runs as.
CONTEXT_PAIR_RE = re.compile(r"\((?P<key>[A-Z_]+)\.to_string\(\),(?P<value>(?:::)?[\w:]+?(?:\(\))?)\.to_string\(\),?\)")
ACCOUNT_VALUE = "::engine::emulator_account_id()"
# A description built of a record: the type it is, and each member set from a field of the record.
DESCRIBE_RE = re.compile(r"\bpubfndescribe\(&self,now:SystemTime\)->(?P<shape>\w+)\{")
DESCRIBED_KEY_RE = re.compile(r"\b(?P<member>\w+):Some\(self\.(?P<field>\w+)\.clone\(\)\)")
DESCRIBED_RECORD_RE = re.compile(r"\b(?P<member>\w+):self\.(?P<field>\w+)\.as_ref\(\)\.map\(\|(?P<each>\w+)\|"
                                 r"(?P=each)\.describe\(now\)\)")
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
    constructor of `RequestKeys` setting them from one of those; the authorization passed the index a call reads
    through, with its place among the authorization's parameters; the function each type of value gives its text by,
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
    indexed = [(found.group(1), parameters(found.group(2))) for found in
               re.finditer(r"\bpub fn (denial\w*)\(([^)]*)\)", code) if "index" in parameters(found.group(2))]
    if len(indexed) != 1 or "action" not in indexed[0][1] \
            or indexed[0][1].index("index") > indexed[0][1].index("action"):
        raise ValueError(f"{AUTHORIZATION}: {len(indexed)} authorizations are passed the index a call reads through "
                         f"ahead of its action, not one")
    return {"key": names[keyed.group("key")], "item": item.group("value"), "constructors": dict(sorted(kinds.items())),
            "indexed": {"function": indexed[0][0], "position": indexed[0][1].index("index")},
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


def enclosings(source: str) -> dict:
    """How the emulator gives the operation a call is performed inside as a key: the method of `RequestKeys` setting
    it, passed the operation whole, the type of the operation, the key `condition_context` gives it as, and the text
    each variant of the type gives, as the type's own method names it. Any other form is refused."""
    code = masked(source)
    names = constants(source, STRING_CONSTANT_RE)
    start, end = body(code, r"\bfn condition_context\(", AUTHORIZATION)
    given = {found.group("field"): found for found in ENCLOSED_CONTEXT_RE.finditer(compact(code[start:end]))}
    found = []
    for method in ENCLOSED_RE.finditer(code):
        opening = code.index("{", method.end())
        setting = ENCLOSED_SET_RE.match(compact(code[opening + 1:closing(code, opening)]))
        if setting and setting.group("parameter") == method.group("parameter") and setting.group("field") in given:
            found.append((method, given[setting.group("field")]))
    if len(found) != 1 or found[0][1].group("key") not in names:
        raise ValueError(f"{AUTHORIZATION}: {len(found)} methods of RequestKeys set the operation a call is performed "
                         f"inside as condition_context gives a key, not one")
    method, context = found[0]
    owner = method.group("type")
    start, end = body(code, rf"\bimpl {owner}\b", AUTHORIZATION)
    start, end = body(code, rf"\bfn {context.group('name')}\(self\) -> &'static str", AUTHORIZATION, start, end)
    text = compact(LITERAL_RE.sub(lambda each: each.group(0) if each.group(0)[0] in "\"'" else " ", source[start:end]))
    texts_ = {}
    for arm in matched_arms(text, AUTHORIZATION):
        unit = UNIT_ARM_RE.match(arm)
        if unit is None:
            raise ValueError(f"{AUTHORIZATION}: {owner}::{context.group('name')} gives {arm}, which this reading does "
                             f"not read")
        texts_[unit.group("variant")] = unit.group("value")
    start, end = body(code, rf"\benum {owner}\b", AUTHORIZATION)
    if set(re.findall(r"\b([A-Z]\w*)\b", code[start:end])) != set(texts_):
        raise ValueError(f"{AUTHORIZATION}: {owner}::{context.group('name')} names other operations than {owner}'s")
    return {"key": names[context.group("key")], "method": method.group("method"), "type": owner,
            "names": dict(sorted(texts_.items()))}


def block_arms(text: str) -> list[str]:
    """The arms of a `match` body without its whitespace, an arm ending at a comma or at the brace closing its own
    block."""
    arms, depth, start, block = [], 0, 0, False
    for index, char in enumerate(text):
        if char in PAIRS:
            block = block or (depth == 0 and char == "{" and text[index - 2:index] == "=>")
            depth += 1
        elif char in PAIRS.values():
            depth -= 1
            if depth == 0 and char == "}" and block:
                arms.append(text[start:index + 1])
                start, block = index + 1, False
        elif char == "," and depth == 0:
            arms.append(text[start:index])
            start = index + 1
    arms.append(text[start:])
    return [arm for arm in arms if arm]


def full_table_scan(source: str, plans: str, statements_: dict) -> dict:
    """How the emulator gives whether a statement reads its whole source as a key: the key, the text each answer
    gives, the constructor of `RequestKeys` setting it from its own parameters, and, for each kind of statement, whether
    it never does (`false`) or does unless its filter pins the partition key of its source (`unpinned`), with the
    members of the statement its filter and the index it names are read from; the source's partition key the index's
    own where the statement names one, the table's otherwise; and the pinning the same as the partitions a statement
    addresses are read by; and the key type an index's partition key is declared with, as the source's partition key
    is found by. Any other form is refused."""
    code = masked(source)
    names = constants(source, STRING_CONSTANT_RE)
    start, end = body(code, r"\bfn condition_context\(", AUTHORIZATION)
    flags = {found.group("field"): found for found in FLAG_CONTEXT_RE.finditer(compact(code[start:end]))}
    setters, pinning = [], set()
    for constructor in CONSTRUCTOR_RE.finditer(code):
        opening = code.index("{", constructor.end())
        text = compact(code[opening + 1:closing(code, opening)])
        statement_ = STATEMENT_RE.match(text)
        if statement_:
            pinning.add(statement_.group("equalities"))
        for field, flag in flags.items():
            set_by = re.search(rf"\b{field}:Some\((?P<function>\w+)\((?P<arguments>[^()]*)\)\)", text)
            if set_by:
                setters.append((constructor, flag, set_by))
    if len(setters) != 1 or len(pinning) != 1:
        raise ValueError(f"{AUTHORIZATION}: {len(setters)} constructors of RequestKeys set a boolean condition_context "
                         f"gives as a key, not one")
    constructor, flag, set_by = setters[0]
    if set_by.group("arguments").split(",") != parameters(constructor.group("parameters")) \
            or not {flag.group("key"), flag.group("true"), flag.group("false")} <= set(names):
        raise ValueError(f"{AUTHORIZATION}: RequestKeys::{constructor.group('constructor')} sets the boolean otherwise "
                         f"than from its own parameters, or condition_context gives it by no constant")
    planned = masked(plans)
    start, end = body(planned, rf"\bpub fn {set_by.group('function')}\(", PLANS)
    scans = SCANS_RE.match(compact(planned[start:end]))
    if scans is None or scans.group("pinning") != pinning.pop():
        raise ValueError(f"{PLANS}: {set_by.group('function')} decides it otherwise than this reading reads")
    start, end = body(planned, rf"\bpub fn {scans.group('source')}\(", PLANS)
    source_key = SOURCE_KEY_RE.match(compact(LITERAL_RE.sub(
        lambda each: each.group(0) if each.group(0)[0] in "\"'" else " ", plans[start:end])))
    if source_key is None:
        raise ValueError(f"{PLANS}: {scans.group('source')} gives a source's partition key otherwise than this reading "
                         f"reads")
    call = re.compile(rf"^{scans.group('scans')}\((?:(?P<given>\w+)\.(?P<filter>\w+)\.as_ref\(\)|Some\(&(?P<stated>\w+)"
                      rf"\.(?P<required>\w+)\)),(?:(?P<named>\w+)\.(?P<index>\w+)\.as_deref\(\)|None)\)$")
    found = {}
    for arm in block_arms(scans.group("arms")):
        each = SCANS_ARM_RE.match(arm)
        decided = call.match(each.group("expression")) if each else None
        binding = each.group("binding") if each else None
        if each and each.group("expression") == "false":
            entry = {"scans": False}
        elif decided and binding in (decided.group("given"), decided.group("stated")) \
                and decided.group("named") in (None, binding):
            entry = {"scans": "unpinned", "filter": decided.group("filter") or decided.group("required")}
            if decided.group("index"):
                entry["index"] = decided.group("index")
        else:
            raise ValueError(f"{PLANS}: {set_by.group('function')} decides {arm}, which this reading does not read")
        for variant in re.findall(r"::(\w+)\(", each.group("variants")):
            found[variant] = entry
    if set(found) != set(statements_):
        raise ValueError(f"{PLANS}: {set_by.group('function')} decides other kinds of statement than of_statement "
                         f"addresses")
    return {"key": names[flag.group("key")], "texts": {"true": names[flag.group("true")],
                                                       "false": names[flag.group("false")]},
            "constructor": constructor.group("constructor"), "partition": source_key.group("partition"),
            "statements": dict(sorted(found.items()))}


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
    found = list(re.finditer(rf"\bfn {method}\(\s*&self,?\s*\)", code))
    if len(found) != 1:
        raise ValueError(f"{where}: {len(found)} methods named {method}, not one")
    impls = [each for each in re.finditer(r"\bimpl(?:<[^>]*>)?\s+(?P<type>\w+)(?:<[^>]*>)?\s*\{", code)
             if each.end() - 1 < found[0].start() < closing(code, each.end() - 1)]
    if len(impls) != 1:
        raise ValueError(f"{where}: {method} is a method of no one type")
    start, end = body(code, rf"\bfn {method}\(\s*&self,?\s*\)", where)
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


def key_condition(source: str, code: str, fn_code: str, comparisons: str, where: str) -> dict:
    """The members of the request a `Query`'s key condition is read from, by the function its comparisons are bound
    from: the expression, the members passed with it in order, and the legacy conditions read where it states none,
    with how an entry of those is read (`legacy_condition`)."""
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
    each = re.search(r"\(None,Some\((?P<conditions>\w+)\)\)=>(?P=conditions)\.iter\(\)\.map\(\|\((?P<attribute>\w+),"
                     r"(?P<condition>\w+)\)\|(?P<function>\w+)\((?P=attribute),(?P=condition)\)\)", text)
    if not legacy or not matched or not parsed or matched.group("legacy") != legacy.group("legacy") or not each:
        raise ValueError(f"{where}: {called.group('function')} reads a key condition otherwise than this reading reads")
    return {"expression": matched.group("expression"),
            "arguments": re.findall(r"input\.(\w+)\.as_ref\(\)", parsed.group("arguments")),
            "legacy": legacy.group("member"),
            "comparison": legacy_condition(source, code, each.group("function"), where)}


def legacy_condition(source: str, code: str, function: str, where: str) -> dict:
    """How `function` reads one entry of a legacy key condition map, passed the attribute it is keyed by and the entry:
    the entry's type, the field naming its comparison with the text of it comparing equal, and the field listing its
    operands, the comparison's first operand the list's first."""
    start, end = body(code, rf"\bfn {function}\(", where)
    signature = re.search(rf"\bfn {function}\((?P<parameters>[^)]*)\)", code)
    declared = re.findall(r"(\w+)\s*:\s*&\s*(\w+)", signature.group("parameters")) if signature else []
    text = compact(LITERAL_RE.sub(lambda found: found.group(0) if found.group(0)[0] in "\"'" else " ",
                                  source[start:end]))
    if len(declared) != 2:
        raise ValueError(f"{where}: {function} is passed {len(declared)} references, not an attribute and an entry")
    entry, shape = declared[1]
    operands = re.search(rf"let(?P<operands>\w+)={entry}\.(?P<list>\w+)\.clone\(\)\.unwrap_or_default\(\);", text)
    operator = re.search(rf"match{entry}\.(?P<operator>\w+)\.as_str\(\)\{{(?P<arms>[^{{}}]*)", text)
    equal = re.findall(r"\"([^\"]+)\"=>\w+::Equal,", operator.group("arms")) if operator else []
    if not operands or len(equal) != 1 or not re.search(
            rf"operands:{operands.group('operands')}\.into_iter\(\)\.map\(\w+::Defined\)\.collect\(\)", text):
        raise ValueError(f"{where}: {function} reads a legacy condition otherwise than this reading reads")
    return {"shape": shape, "operator": operator.group("operator"), "equal": equal[0],
            "operands": operands.group("list")}


def handler_addressing(source: str, reading: dict, methods: dict[str, dict], enclosing_: dict,
                       where: str) -> list[dict]:
    """Each place a handler passes the authorization the keys of its call: the action it names, as a literal, or each
    the variants of the value it dispatches on give; the constructor of `AddressedKeys` the keys are built by, the keys
    or what they are carried from naming it; and what it is passed: the fields its maps are read from, or, for a
    dispatch, each variant's field and the type it holds; the members a `Query`'s key condition is read from, with the
    index it reads through; or the
    members a statement and its parameters are read from. Also the operation the keys say the call is performed inside,
    and what each method of `RequestKeys` taking a parameter of the request is passed (`traced`)."""
    code = masked(source)
    constructors, through = reading["constructors"], reading["requestKeys"]
    found = []
    for denial in DENIAL_RE.finditer(code):
        placed = arguments(source, code, denial.end() - 1)
        given = [text for _, text in placed]
        if "now" not in given or given.index("now") == 0:
            raise ValueError(f"{where}: an authorization is passed no time behind its action")
        if given.index("now") == len(given) - 1:
            # The authorization of a call passing no keys of its own: none of the partitions its request names.
            continue
        action, keys = given[given.index("now") - 1], given[given.index("now") + 1]
        keys_at = placed[given.index("now") + 1][0]
        keys_end = placed[given.index("now") + 2][0] - 1 if given.index("now") + 2 < len(placed) \
            else closing(code, denial.end() - 1)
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
            narrowing = rf"let(?:\w+::)*\w+::(?P<variant>\w+)\(\w+\)={re.escape(argument.lstrip('&'))}else\{{"
            narrowed = [each.group("variant") for each in re.finditer(narrowing, compact(fn_code))]
            if narrowed:
                if len(narrowed) != 1 or narrowed[0] not in reading["statements"]:
                    raise ValueError(f"{where}: a statement is narrowed to {', '.join(narrowed)}, not one kind")
                entry["kinds"] = narrowed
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
            indexed = reading["indexed"]
            if denial.group(0) != f"authorization::{indexed['function']}(" \
                    or not re.match(r"^input\.\w+\.as_deref\(\)$", given[indexed["position"]]):
                raise ValueError(f"{where}: a key condition is authorized with no member of the request naming the "
                                 f"index it reads through")
            entry.update({"action": literal.group("action"),
                          "keyCondition": {**key_condition(source, code, fn_code, compared.group("comparisons"), where),
                                           "index": given[indexed["position"]].split(".")[1]}})
        elif spec["addresses"] == "none":
            entry["action"] = literal.group("action")
        else:
            raise ValueError(f"{where}: the keys address the partitions by AddressedKeys::{constructor}, which no "
                             f"handler passes")
        links = {}
        for span in built_across(code, (start, end), (keys_at, keys_end), where):
            for method, opening in chained(code, *span, set(methods) | {enclosing_["method"]}, where).items():
                if links.setdefault(method, opening) != opening:
                    raise ValueError(f"{where}: the keys of an authorization call RequestKeys::{method} twice")
        for method, opening in links.items():
            passed = arguments(source, code, opening)
            if len(passed) != 1:
                raise ValueError(f"{where}: RequestKeys::{method} is passed {len(passed)} values, not one")
            value = traced(source, code, passed[0][1], passed[0][0], where)
            if method == enclosing_["method"]:
                if value.get("type") != enclosing_["type"] or value.get("variant") not in enclosing_["names"]:
                    raise ValueError(f"{where}: RequestKeys::{method} is passed {passed[0][1]}, "
                                     f"no {enclosing_['type']}")
                entry["within"] = value["variant"]
            elif {"request", "part"} & set(value):
                entry.setdefault("calls", {})[method] = value
            else:
                raise ValueError(f"{where}: RequestKeys::{method} is passed {passed[0][1]}, which this reading does "
                                 f"not read")
        found.append(entry)
    return found


def built_across(code: str, fn: tuple[int, int], span: tuple[int, int], where: str) -> list[tuple[int, int]]:
    """The spans the keys an authorization is passed, from `span`, are built across in the function body `fn`: the
    expression passed, and the source each name it is a method chain on, or such a source is, is bound from by its one
    `let`."""
    start, spans, fn_code = fn[0], [span], code[fn[0]:fn[1]]
    while receiver := re.match(r"\s*&?\s*(?P<name>[a-z_]\w*)\s*(?:\.|,?\s*$)", code[span[0]:span[1]]):
        bound = [each for each in CARRYING[0].finditer(fn_code) if each.group("names") == receiver.group("name")]
        if len(bound) != 1:
            raise ValueError(f"{where}: the keys of an authorization are carried from {receiver.group('name')}, "
                             f"bound {len(bound)} times by let, not once")
        span = (start + bound[0].start("source"), start + bound[0].end("source"))
        spans.append(span)
    return spans


def attributes_key(source: str) -> dict:
    """The key `condition_context` gives each attribute a call names as: the field of `RequestKeys` it reads, which
    holds the names or none (`Option<Vec<String>>`), and the key, a constant of the module."""
    code = masked(source)
    start, end = body(code, r"\bfn condition_context\(", AUTHORIZATION)
    found = list(ATTRIBUTES_CONTEXT_RE.finditer(compact(code[start:end])))
    names = constants(source, STRING_CONSTANT_RE)
    if len(found) != 1 or found[0].group("key") not in names:
        raise ValueError(f"{AUTHORIZATION}: condition_context gives {len(found)} keys of each name a field holds, "
                         f"not one key of the attributes a call names")
    field = found[0].group("field")
    if not re.search(rf"\b{field}:\s*Option<Vec<String>>,", code):
        raise ValueError(f"{AUTHORIZATION}: RequestKeys::{field} holds no names, or holds them otherwise")
    return {"key": names[found[0].group("key")]}


def written_member(source: str, text: str, where: str) -> str:
    """The member an argument names, as a string literal or a constant of `source` holding one."""
    if re.fullmatch(r'"\w+"', text):
        return text.strip('"')
    named = constants(source, STRING_CONSTANT_RE)
    if text not in named:
        raise ValueError(f"{where}: an expression is named by {text}, which this reading does not read")
    return named[text]


def expression_grammars(sources: dict[str, str]) -> dict[str, str]:
    """The grammar each member of a request holding an expression is parsed in, by the call parsing it: the member is
    the first argument the call is passed. A member parsed in two grammars is refused."""
    found = {}
    for where, source in sources.items():
        code = masked(source)
        for grammar, pattern in GRAMMAR_RES.items():
            for call in pattern.finditer(code):
                passed = arguments(source, code, call.end() - 1)
                put_grammar(found, written_member(source, passed[0][1], where), grammar, where)
    return found


def key_condition_fields(source: str) -> list[str]:
    """The fields of a handler's request its key condition is parsed from, by the one function parsing it."""
    return [found.group("field") for found in KEY_CONDITION_RE.finditer(compact(masked(source)))]


def handler_expressions(source: str, where: str) -> list[str]:
    """The members holding an expression a handler checks its request's substitution tables against: each pair of
    the first array each check is passed names one, by a literal or a constant; a pair naming it otherwise is
    refused."""
    code = masked(source)
    found = set()
    for check in CHECKED_RE.finditer(code):
        passed = arguments(source, code, check.end() - 1)
        if not passed or not passed[0][1].startswith("&["):
            given = passed[0][1] if passed else "nothing"
            raise ValueError(f"{where}: a check of the substitution tables is passed {given}, no array of the "
                             f"expressions")
        pairs = re.findall(r"[\[,]\((\"\w+\"|[A-Z_]+),", passed[0][1])
        if not pairs or len(pairs) != len(re.findall(r"[\[,]\(", passed[0][1])):
            raise ValueError(f"{where}: a check of the substitution tables names an expression otherwise than by a "
                             f"literal or a constant, or names none")
        found.update(written_member(source, each, where) for each in pairs)
    return sorted(found)


def substitution_names(source: str, where: str) -> set[str]:
    """The fields a handler's substitution tables take the attribute names its expressions' tokens stand for from: a
    member of its request or of the part of it an element is, as `traced` follows the first value each is passed."""
    code = masked(source)
    found = set()
    for call in SUBSTITUTIONS_RE.finditer(code):
        passed = arguments(source, code, call.end() - 1)
        if not passed:
            raise ValueError(f"{where}: substitution tables are built from nothing")
        read = re.match(r"^&?(?:\w+\.)+(?P<field>\w+)\.as_(?:deref|ref)\(\)$", passed[0][1])
        if read:
            found.add(read.group("field"))
            continue
        value = traced(source, code, passed[0][1], passed[0][0], where)
        if not {"request", "part"} & set(value):
            raise ValueError(f"{where}: substitution tables are built from {passed[0][1]}, no member of the request")
        found.add(value.get("request") or value["part"])
    return found


def chained(code: str, start: int, end: int, names: set[str], where: str) -> dict[str, int]:
    """The methods among `names` called one after another on the value the code from `start` to `end` gives, outside
    every bracket of it: each with the place of its opening bracket."""
    found, depth = {}, 0
    for index in range(start, end):
        char = code[index]
        if char in PAIRS:
            depth += 1
        elif char in PAIRS.values():
            depth -= 1
        elif char == "." and depth == 0:
            link = re.match(r"\.\s*(\w+)\s*\(", code[index:end])
            if link and link.group(1) in names:
                if link.group(1) in found:
                    raise ValueError(f"{where}: the keys of an authorization call RequestKeys::{link.group(1)} twice")
                found[link.group(1)] = index + link.end() - 1
    return found


def function_of(code: str, at: int, where: str) -> tuple[str, list[str]]:
    """The name of the innermost function `at` is in, and the names of its parameters."""
    start, _ = enclosing(code, at, where)
    for header in re.finditer(r"\bfn\s+(?P<name>\w+)\s*", code[:start]):
        index = header.end()
        if code[index:index + 1] == "<":
            depth = 0
            for index in range(header.end(), start):
                depth += {"<": 1, ">": -1}.get(code[index], 0) if code[index - 1:index + 1] != "->" else 0
                if depth == 0:
                    break
            index += 1
        if code[index:index + 1] == "(" and code.index("{", closing(code, index)) == start - 1:
            return header.group("name"), parameters(code[index + 1:closing(code, index)])
    raise ValueError(f"{where}: the place {at} is in no function this reading reads")


def traced(source: str, code: str, text: str, at: int, where: str, seen: frozenset = frozenset()) -> dict:
    """What a value written `text` at `at` is: a member of the handler's request, by the emulator's Rust name of it
    (`request`); a member of the part of the request a value is bound to (`part`), or the one each variant of a type of
    the handler's own gives by a method of it (`part`, with the type); or a variant of a type named whole. A name is
    followed through its `let` binding in its function or, a parameter of its function, through what every call of the
    function passes it, each giving the same. Any other value is refused."""
    member_ = MEMBER_RE.match(text)
    whole = re.match(r"^(?:\w+::)*(?P<type>[A-Z]\w*)::(?P<variant>[A-Z]\w*)$", text)
    field = re.match(r"^(?P<binding>\w+)\.(?P<field>\w+)\.as_(?:deref|ref)\(\)$", text)
    method = re.match(r"^(?P<binding>\w+)\.(?P<method>\w+)\(\)$", text)
    if member_:
        return {"request": member_.group("member")}
    if whole:
        return {"type": whole.group("type"), "variant": whole.group("variant")}
    if field:
        return {"part": field.group("field")}
    if method:
        owner, start, end = method_arms(source, code, method.group("method"), where)
        given = set()
        for arm in matched_arms(compact(code[start:end]), where):
            each = TEXT_FIELD_ARM_RE.match(arm)
            if each is None:
                raise ValueError(f"{where}: {owner}::{method.group('method')} gives {arm}, which this reading does not "
                                 f"read")
            given.add(each.group("field"))
        if len(given) != 1:
            raise ValueError(f"{where}: {owner}::{method.group('method')} gives {len(given)} fields, not one")
        return {"part": given.pop(), "type": owner}
    if not re.fullmatch(r"[a-z_]\w*", text) or (text, at) in seen:
        raise ValueError(f"{where}: a value passed as {text} is one this reading does not read")
    seen = seen | {(text, at)}
    start, end = enclosing(code, at, where)
    bound = [each for each in CARRYING[0].finditer(code, start, end) if each.group("names") == text]
    if len(bound) == 1:
        return traced(source, code, compact(bound[0].group("source")), bound[0].start("source"), where, seen)
    name, declared = function_of(code, at, where)
    if bound or text not in declared:
        raise ValueError(f"{where}: {text} is bound {len(bound)} times in {name}, and no parameter of it")
    found = []
    for call in re.finditer(rf"(?<!fn )\b{name}(?:::<[^>]*>)?\(", code):
        passed = arguments(source, code, call.end() - 1)
        if len(passed) != len(declared):
            raise ValueError(f"{where}: {name} is called with {len(passed)} values, not {len(declared)}")
        position, value = passed[declared.index(text)]
        found.append(traced(source, code, value, position, where, seen))
    if not found or any(each != found[0] for each in found):
        raise ValueError(f"{where}: the calls of {name} pass {text} {len(found)} values, not one")
    return found[0]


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
        legacy = member(model, operation, condition["legacy"])
        entry["keyCondition"] = {"expression": member(model, operation, condition["expression"]),
                                 "arguments": [member(model, operation, rust) for rust in condition["arguments"]],
                                 "legacy": legacy,
                                 "comparison": comparison_members(model, input_shape, legacy, condition["comparison"],
                                                                  where),
                                 "index": member(model, operation, condition["index"])}
    for field in ("statement", "parameters"):
        if field in entry:
            entry[field] = member_within(model, operation, entry[field])
    for method, value in entry.get("calls", {}).items():
        if "request" in value:
            entry["calls"][method] = {"member": member(model, operation, value["request"])}
            continue
        holders = {shape: name for shape, name in carrying(model, input_shape, value["part"]).items()
                   if shape != input_shape}
        variants = {variant["shape"] for variant in entry.get("variants", [])}
        if len(set(holders.values())) != 1 or not variants <= set(holders):
            raise ValueError(f"{where}: {value['part']}, which {method} is passed, is no member of each part of "
                             f"{operation}'s request")
        entry["calls"][method] = {"partMember": next(iter(holders.values()))}


def comparison_members(model: dict, input_shape: str, legacy: str, comparison: dict, where: str) -> dict:
    """The members of an entry of the legacy key condition map `legacy` as botocore names them: the one naming its
    comparison, with the value of it comparing equal, and the one listing its operands. Refused unless the map's
    values are the shape the emulator reads an entry as, and the value is one its comparison member allows."""
    held = model["shapes"][model["shapes"][input_shape]["members"][legacy]["shape"]]
    shape = held.get("value", {}).get("shape")
    if held.get("type") != "map" or shape != comparison["shape"]:
        raise ValueError(f"{where}: {legacy} holds {shape}, not the {comparison['shape']} the emulator reads")
    members = model["shapes"][shape]["members"]

    def named(rust):
        found = [name for name in members if snake(name) == rust]
        if len(found) != 1:
            raise ValueError(f"{where}: {shape} has {len(found)} members named {rust} in Rust, not one")
        return found[0]

    operator = named(comparison["operator"])
    allowed = model["shapes"][members[operator]["shape"]].get("enum")
    if allowed is not None and comparison["equal"] not in allowed:
        raise ValueError(f"{where}: {shape}.{operator} allows no {comparison['equal']}")
    return {"operator": operator, "equal": comparison["equal"], "operands": named(comparison["operands"])}


def carrying(model: dict, shape: str, rust: str) -> dict[str, str]:
    """Each shape reached from `shape` with a member the emulator's Rust name `rust` names, with that member's name."""
    found, pending, seen = {}, [shape], set()
    while pending:
        current = pending.pop()
        if current in seen:
            continue
        seen.add(current)
        spec = model["shapes"][current]
        found.update({current: name for name in spec.get("members", {}) if snake(name) == rust})
        pending += [each["shape"] for each in spec.get("members", {}).values()]
        pending += [spec[side]["shape"] for side in ("member", "key", "value") if side in spec]
    return found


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


def described(source: str, field: str, pattern: re.Pattern, where: str) -> tuple[str, str]:
    """The type a record's one description is, and the member of it set from the record's `field` as `pattern` reads
    it."""
    code = compact(masked(source))
    start, end = body(code, DESCRIBE_RE.pattern, where)
    shape = DESCRIBE_RE.search(code).group("shape")
    members = [found.group("member") for found in pattern.finditer(code[start:end]) if found.group("field") == field]
    if len(members) != 1:
        raise ValueError(f"{where}: the description sets {len(members)} members from {field}, not one: its layout "
                         f"changed")
    return shape, members[0]


def held_member(table: str, field: str, model: dict) -> str:
    """The member of the table's description, as botocore names it, set from the table's `field` itself."""
    record, member = described(table, field, DESCRIBED_KEY_RE, TABLE)
    found = [name for name in model["shapes"].get(record, {}).get("members", {}) if snake(name) == member]
    if len(found) != 1:
        raise ValueError(f"botocore's DynamoDB model has no member of {record} named {member}")
    return found[0]


def key_use(access: str, context: str, encryption: str, table: str, kms_state: str, handlers: dict[str, str],
            model: dict) -> dict:
    """How the use of a table's KMS key is decided for the caller of a call on its items, and the operations whose
    handlers ask it: the type of the store's table the decision is passed, the KMS operation, made through the service's
    endpoint, the one manager whose keys alone are decided, by the key's field read and its value in the KMS crate, the
    context, each key with what it holds (the table's field the function giving it is passed, with the member of the
    table's description set from it, or the account), the function giving the context, and the member of the table's
    description holding the key, as botocore names each step of it from the record it is."""
    code = compact(masked(access))
    functions = KEY_USE_FUNCTION_RE.findall(code)
    if len(functions) != 1:
        raise ValueError(f"{KEY_USE}: {len(functions)} functions decide the use of a table's key, not one")
    start, end = body(code, KEY_USE_FUNCTION_RE.pattern, KEY_USE)
    decision = code[start:end]
    of = KEY_USE_OF_RE.search(code[:start])
    if of is None:
        raise ValueError(f"{KEY_USE}: the decision is passed no table of the store")
    held = KEY_USE_ENCRYPTION_RE.findall(decision)
    keys = KEY_USE_KEY_RE.findall(decision)
    managers = KEY_USE_MANAGER_RE.findall(decision)
    uses = KEY_USE_THROUGH_RE.findall(decision)
    contexts = KEY_USE_CONTEXT_RE.findall(decision)
    if len(held) != 1 or len(keys) != 1 or keys[0][0] != held[0][0] or len(managers) != 1 or len(uses) != 1 \
            or len(contexts) != 1:
        raise ValueError(f"{KEY_USE}: the decision reads no one encryption of the table and key of it, one manager "
                         f"whose keys alone it decides, one use made through the service and one context: its layout "
                         f"changed")
    operation = constants(access, STRING_CONSTANT_RE).get(uses[0])
    field, manager_constant = managers[0]
    manager = constants(kms_state, STRING_CONSTANT_RE).get(manager_constant)
    if not operation or not manager:
        raise ValueError(f"{KEY_USE}: {uses[0]} or {manager_constant} names no string constant")
    function, passed = contexts[0]
    grants = compact(masked(context))
    signature = rf"\bpubfn{function}\((?P<parameter>\w+):&str\)->HashMap<String,String>\{{"
    parameter = re.search(signature, grants)
    if parameter is None:
        raise ValueError(f"{KEY_CONTEXT}: no function {function} taking one name gives the context")
    start, end = body(grants, signature, KEY_CONTEXT)
    named = constants(context, STRING_CONSTANT_RE)
    pairs = []
    for found in CONTEXT_PAIR_RE.finditer(grants[start:end]):
        value = found.group("value")
        holds = {"field": passed, "member": held_member(table, passed, model)} \
            if value == parameter.group("parameter") else "account" if value == ACCOUNT_VALUE else None
        if found.group("key") not in named or holds is None:
            raise ValueError(f"{KEY_CONTEXT}: the context pairs {found.group('key')} with {value}, no constant key "
                             f"holding the table's field or the account")
        pairs.append({"key": named[found.group("key")], "holds": holds})
    if not pairs:
        raise ValueError(f"{KEY_CONTEXT}: {function} gives no pair")
    record, member = described(table, held[0][1], DESCRIBED_RECORD_RE, TABLE)
    shape, key_member = described(encryption, keys[0][1], DESCRIBED_KEY_RE, ENCRYPTION)
    steps = []
    for owner, rust in ((record, member), (shape, key_member)):
        spec = model["shapes"].get(owner, {})
        found = [name for name in spec.get("members", {}) if snake(name) == rust]
        if spec.get("type") != "structure" or len(found) != 1:
            raise ValueError(f"botocore's DynamoDB model has no structure {owner} with one member named {rust}")
        steps.append(found[0])
    if model["shapes"][record]["members"][steps[0]]["shape"] != shape:
        raise ValueError(f"botocore's {record}.{steps[0]} is no {shape}, which the emulator describes it as")
    called = re.compile(rf"\bcrate::state::{functions[0]}\(")
    operations = sorted(operation_named(model, file) for file, source in handlers.items()
                        if called.search(masked(source)))
    if not operations:
        raise ValueError(f"no handler of {LISTING} asks {functions[0]}")
    return {"of": snake(of.group("type")), "operation": operation, "throughService": True,
            "keyManager": {"field": field, "value": manager},
            "context": {"function": function, "pairs": pairs}, "record": record, "held": ".".join(steps),
            "operations": operations}


def read_all(fetch=fetch_url) -> dict[str, str]:
    """The crate's list of handlers, each handler, the authorization module, the module resolving selections, the
    store's types, the PartiQL module and its planner, the modules parsing a filter and a condition, and the modules
    deciding and describing a table's use of its KMS key, with the KMS crate's store."""
    listing = fetch(LISTING)
    return {LISTING: listing, AUTHORIZATION: fetch(AUTHORIZATION), INDEXED_READ: fetch(INDEXED_READ),
            STATE: fetch(STATE), PARTIQL: fetch(PARTIQL), PLANS: fetch(PLANS), READ_FILTER: fetch(READ_FILTER),
            CONDITIONS: fetch(CONDITIONS), KEY_USE: fetch(KEY_USE), KEY_CONTEXT: fetch(KEY_CONTEXT),
            ENCRYPTION: fetch(ENCRYPTION), TABLE: fetch(TABLE), KMS_STATE: fetch(KMS_STATE),
            **{RAW + "ops/" + name: fetch(RAW + "ops/" + name) for name in handler_files(listing)}}


def build(fetch, model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
    methods = authorization(fetch(AUTHORIZATION))
    selection = selections(fetch(AUTHORIZATION), fetch(INDEXED_READ))
    projection = projection_parameters(fetch(INDEXED_READ))
    reading = addressing(fetch(AUTHORIZATION), fetch(STATE), fetch(PARTIQL))
    enclosing_ = enclosings(fetch(AUTHORIZATION))
    scanning = full_table_scan(fetch(AUTHORIZATION), fetch(PLANS), reading["statements"])
    named = attributes_key(fetch(AUTHORIZATION))
    files = {RAW + "ops/" + file: fetch(RAW + "ops/" + file) for file in handler_files(fetch(LISTING))}
    grammars = expression_grammars({READ_FILTER: fetch(READ_FILTER), CONDITIONS: fetch(CONDITIONS), **files})
    names = set()
    handlers = []
    for file in handler_files(fetch(LISTING)):
        where = RAW + "ops/" + file
        selected = handler_selections(fetch(where), selection, projection, where)
        addressed = handler_addressing(fetch(where), reading, methods, enclosing_, where)
        if not selected and not addressed:
            continue
        operation = operation_named(model, file)
        for field in key_condition_fields(fetch(where)):
            put_grammar(grammars, member_within(model, operation, field), "keyCondition", where)
        names |= {member_within(model, operation, field) for field in substitution_names(fetch(where), where)}
        expressions = handler_expressions(fetch(where), where)
        for each in selected:
            each["members"] = {parameter: [member_within(model, operation, rust) for rust in rusts]
                               for parameter, rusts in each["members"].items()}
        for each in addressed:
            resolve_addressing(model, operation, reading["item"], each, where)
        handlers.append({"file": file, "operation": operation,
                         **({"selections": selected} if selected else {}),
                         **({"authorizations": addressed} if addressed else {}),
                         **({"expressions": expressions} if expressions else {})})
    if not handlers:
        raise ValueError(f"no handler of {LISTING} passes a parameter of its request: its layout changed")
    if len(names) != 1:
        raise ValueError(f"the handlers of {LISTING} take the attribute names their expressions' tokens stand for from "
                         f"{len(names)} members, not one")
    unparsed = sorted({member for handler in handlers for member in handler.get("expressions", [])} - set(grammars))
    if unparsed:
        raise ValueError(f"the handlers of {LISTING} check {', '.join(unparsed)}, which no call this reading reads "
                         f"parses")
    keys = key_use(fetch(KEY_USE), fetch(KEY_CONTEXT), fetch(ENCRYPTION), fetch(TABLE), fetch(KMS_STATE),
                   {file: fetch(RAW + "ops/" + file) for file in handler_files(fetch(LISTING))}, model)
    passed = {method for handler in handlers for site in handler.get("authorizations", [])
              for method in site.get("calls", {})}
    if set(methods) - passed:
        raise ValueError(f"no handler of {LISTING} passes RequestKeys::{', '.join(sorted(set(methods) - passed))}: "
                         f"its layout changed")
    return {
        "_source": {
            "repository": f"{REPOSITORY}/tree/main/{CRATE}",
            "files": [AUTHORIZATION, INDEXED_READ, STATE, PARTIQL, PLANS, READ_FILTER, CONDITIONS, KEY_USE,
                      KEY_CONTEXT, ENCRYPTION, TABLE, KMS_STATE, LISTING],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "license": "CC0-1.0",
            "note": "AWS's emulator of DynamoDB: each method of its request keys taking a parameter of the request, "
                    "with the condition key it gives the value it sets and the default it sets where the request "
                    "gives none; and, at each place an operation's handler authorizes its keys, the member of the "
                    "request, or of the part of it the place authorizes, as botocore names it, each method is passed, "
                    "and the operation the place says it is performed inside, with the key that is given as and the "
                    "text each operation gives. Also whether a statement reads its whole source, as its planner "
                    "decides it for each kind of statement, with the key and the text each answer gives. Also how its "
                    "constructors of request keys set the key whose value is a constant (the selection a read asks "
                    "for), with how a selection is resolved, and, for each handler, the members it builds them from "
                    "for an action named as a literal, by the parameter each is passed for. Also how its constructors "
                    "of the partitions a call addresses set them, the text each type of value gives, and what each "
                    "kind of statement addresses, and, for each handler, the constructor its authorization's keys "
                    "address the partitions by, for the action it names, with the maps of attribute values it reads "
                    "them from (each path of the request, as botocore names it, whose members it reads), the members "
                    "a key condition, or a statement and its parameters, is read from. Also the key each attribute a "
                    "call names is given as, the member holding the attribute names its expressions' tokens stand "
                    "for, and the grammar each member holding an expression is parsed in, and, for each handler, the "
                    "members holding the expressions it checks those names against. Also how the caller's use of "
                    "the KMS key a table is encrypted under is decided for a call on its items: the KMS operation, "
                    "made through the service's endpoint, the manager whose keys alone are decided, the encryption "
                    "context, each key with what it holds, the member of the table's description holding the key, "
                    "and the operations whose handlers ask it.",
        },
        "methods": methods,
        "selections": selection,
        "addressing": reading,
        "enclosing": enclosing_,
        "fullTableScan": scanning,
        "attributes": {**named, "names": names.pop(), "grammars": dict(sorted(grammars.items()))},
        "handlers": handlers,
        "keyUse": keys,
    }


def put_grammar(grammars: dict[str, str], member: str, grammar: str, where: str) -> None:
    """Records that `member` is parsed in `grammar`, refusing a member parsed in two."""
    if grammars.setdefault(member, grammar) != grammar:
        raise ValueError(f"{where}: {member} is parsed as a {grammars[member]} and as a {grammar}")


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the sources now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "AWS's emulator of DynamoDB", "dynamodb-condition-keys-sync",
                                lambda built: f"{len(built['methods'])} methods, {len(built['handlers'])} handlers")


if __name__ == "__main__":
    sys.exit(main())
