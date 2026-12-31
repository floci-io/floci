#!/usr/bin/env python3
"""Vendor KMS request shapes from botocore's Apache-2.0 service model.

`KmsRequestShapes` reads, for each operation, the members its input takes and the ones it requires, as the model
states them: the operations taking `DryRun`, and the key identifier members each requires. Beside the shapes this
adds `keyIdentifiers`: the shape of a KMS key identifier, and the members KMS refuses an alias in, each a member
whose documentation names the key by "key ID or key ARN" alone:

    Specify the key ID or key ARN of the KMS key.

    To specify a KMS key, use its key ID or key ARN. Alias names are not supported.

where a member KMS takes an alias in names it by "key ID, key ARN, alias name, or alias ARN". An operation the
model gives `InvalidArnException`, which KMS answers such a request with, has its members in `aliasRefused`. An
operation the model gives no such error but `NotFoundException`, which KMS answers an identifier naming no key with,
has its members in `aliasNamesNoKey`: an alias there is read as a key ID that names no key. That is the `TargetKeyId`
of `CreateAlias` and `UpdateAlias`, of which the developer guide says "You cannot use another alias". A member of an
operation the model gives neither error is refused, as KMS would have no answer for an alias in it.

It also adds `keyPolicyNames`: for each operation whose input documents the key policy names it takes, the member,
those names, the one a request giving none means, and, where only some can be written, those:

    If no policy name is specified, the default value is <code>default</code>. Valid values are <code>default</code>
    and <code>AWS_RAM</code>, but you can set only the <code>default</code> key policy.

`ranges` gives, by operation, each integer member's range as the model states it, `lengths` each string member's
length and `patterns` each string member's pattern as the model states them, and `parameterWindows` the values
KMS takes in a member where it takes fewer than its range allows, with the one it reads when none is given, from the
API reference sentences `tools/aws/fetch_kms_parameter_windows.py` vendors:

    If you include a value, it must be between 7 and 30, inclusive. If you do not include a value, it defaults to 30.

`resourceQuotas` gives, by operation, the resource quota the developer guide says it meets, with its default value and
what it applies to, from the page `tools/aws/fetch_kms_resource_quotas.py` vendors:

    You can associate up to 50 aliases with each customer managed key. [...] You might encounter this quota when you
    create or update an alias.

An operation the model does not have, or gives no `LimitExceededException`, which KMS answers a request over a quota
with, is refused, as is one the page says meets two quotas.

`defaultKeyPolicy` gives the key policy of a key created with none, as botocore's example of GetKeyPolicy prints it, the
partition and account of its ARNs written `${Partition}` and `${Account}`:

    "Id": "key-default-1", "Statement": [{"Sid": "Enable IAM User Permissions", ...
    "AWS": "arn:aws:iam::111122223333:root" ... "Action": "kms:*", "Resource": "*"}]

The developer guide prints that one statement as "the entire default key policy for KMS keys created programmatically".

`managedKeyPolicy` gives the statement the developer guide says is in the key policy of an AWS managed key, from the
page `tools/aws/fetch_kms_conditions.py` vendors, with its values made any such key's:

    This policy statement is in the key policy for the AWS managed key for Amazon EBS. [...] "kms:CallerAccount":
    "111122223333", "kms:ViaService": "ec2.us-west-2.amazonaws.com"
    All AWS managed keys use a kms:ViaService condition key in their key policy document. This condition allows the
    KMS key to be used only for requests that come from the service that created the KMS key.
    You can also identify AWS managed keys by their aliases, which have the format aws/service-name

The value of the key the vendored rows say holds the caller's account is `${Account}`, and the value of the key the
sentence names, one of the guide's ViaService names, `${ViaService}`. `viaServices` gives, by the service name an
AWS managed key's alias holds after `aliasPrefix`, the service whose regional endpoint in the key's Region is its
ViaService name: the one each ViaService name of the guide's table starts with, by that name, or by the one its
qualifier gives ("ec2.AWS_region.amazonaws.com (EBS only)" is EBS's, whose alias is aws/ebs). A statement holding no
such value, or one of a name the table does not list, is refused.

`attestation` gives the attestation document a request's `Recipient` holds, from the KMS, Nitro Enclaves and EC2 guides
`tools/aws/fetch_kms_attestation.py` vendors: the structure and member holding it, its fields and the lengths of their
values, the ages KMS refuses one at, and the root certificate it chains to; with the operations whose input takes it,
which have to be those the guide names for its condition keys.

Run from anywhere in the repo:
    python3 tools/aws/regen_kms_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_kms_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

import json

import fetch_kms_attestation
import fetch_kms_conditions
import fetch_kms_parameter_windows
import fetch_kms_resource_quotas
import request_shapes
from request_shapes import REPO_ROOT, input_members

OUTPUT = REPO_ROOT / "src/main/resources/aws/kms-request-shapes.json"
MODEL = Path("kms/2014-11-01")
# A member naming the KMS key by its key ID or key ARN, no alias: "Specify the key ID or key ARN of the KMS key",
# "use its key ID or key ARN".
KEY_ONLY_RE = re.compile(r"\b(?:[Ss]pecify the|use its) key ID or key ARN\b")
# The error KMS answers an alias with where the member takes none.
ALIAS_REFUSAL = "InvalidArnException"
# The error KMS answers an identifier naming no key with, an alias where the operation gives no ALIAS_REFUSAL.
NO_KEY = "NotFoundException"
# The error KMS answers a request over a quota with: "The request was rejected because a length constraint or quota
# was exceeded."
OVER_QUOTA = "LimitExceededException"
# A member documenting the key policy names it takes, the one a request giving none means, and the ones a request can
# write: "Valid values are <code>default</code> and <code>AWS_RAM</code>", "the default value is <code>default</code>",
# "you can set only the <code>default</code> key policy".
VALID_NAMES_RE = re.compile(r"Valid values are <code>(\w+)</code> and <code>(\w+)</code>")
DEFAULT_NAME_RE = re.compile(r"the default value is <code>(\w+)</code>")
SETTABLE_NAME_RE = re.compile(r"you can set only the <code>(\w+)</code> key policy")
# The key the guide says every AWS managed key's policy uses, a ViaService name of its table, and the service name an
# alias format holds.
MANAGED_VIA_KEY_RE = re.compile(r"^All AWS managed keys use a (?P<key>kms:\w+) condition key\b")
VIA_NAME_RE = re.compile(r"\b(?P<service>[a-z0-9-]+)\.AWS_region\.amazonaws\.com\b(?: \((?P<only>\w+) only\))?")
ALIAS_SERVICE = "service-name"
# The account principal of an example's policy: its partition and account.
ACCOUNT_ROOT_RE = re.compile(r"\barn:aws:iam::\d{12}:root\b")


def key_identifiers(model: dict, document: dict) -> None:
    """Adds `keyIdentifiers` to `document`: the one shape of every member naming the KMS key by its key ID or key
    ARN alone, and those members by operation, in `aliasRefused` for each operation the model gives `ALIAS_REFUSAL`
    and in `aliasNamesNoKey` for each it gives `NO_KEY` alone. Refused when no member names it so, when two such
    members are of different shapes, or when one is of an operation the model gives neither error."""
    refused: dict[str, list[str]] = {}
    names_no_key: dict[str, list[str]] = {}
    kinds: set[str] = set()
    for name, member, spec in input_members(model):
        words = " ".join(re.sub(r"<[^>]+>", " ", spec.get("documentation", "")).split())
        if KEY_ONLY_RE.search(words) is None:
            continue
        kinds.add(spec["shape"])
        errors = {error["shape"] for error in model["operations"][name].get("errors", [])}
        if ALIAS_REFUSAL in errors:
            refused.setdefault(name, []).append(member)
        elif NO_KEY in errors:
            names_no_key.setdefault(name, []).append(member)
        else:
            raise ValueError(f"botocore's KMS {name} names its {member}'s key by its key ID or key ARN alone but "
                             f"gives neither {ALIAS_REFUSAL} nor {NO_KEY} to answer an alias in it with")
    if not refused:
        raise ValueError("botocore's KMS model names no member's key by its key ID or key ARN alone: its wording "
                         "changed")
    if len(kinds) != 1:
        raise ValueError(f"the members botocore names a KMS key in by its key ID or key ARN alone are of shapes "
                         f"{', '.join(sorted(kinds))}, not one")
    document["keyIdentifiers"] = {"shape": kinds.pop(), "aliasRefused": refused, "aliasNamesNoKey": names_no_key}


def key_policy_names(model: dict, document: dict) -> None:
    """Adds `keyPolicyNames` to `document`: for each operation whose input has a member documenting the key policy
    names it takes, that member, the names, the one a request giving none means, and the ones a request can set where
    the documentation limits them. Refused when no member documents them, when they are of different shapes, or when
    a default or settable name is not one of the names."""
    names: dict[str, dict] = {}
    kinds: set[str] = set()
    for name, member, spec in input_members(model):
        words = " ".join(spec.get("documentation", "").split())
        valid = VALID_NAMES_RE.search(words)
        if valid is None:
            continue
        default = DEFAULT_NAME_RE.search(words)
        if default is None or default.group(1) not in valid.groups():
            raise ValueError(f"botocore's KMS {name}.{member} gives no default among its key policy names")
        entry = {"member": member, "valid": list(valid.groups()), "default": default.group(1)}
        settable = SETTABLE_NAME_RE.search(words)
        if settable is not None:
            if settable.group(1) not in valid.groups():
                raise ValueError(f"botocore's KMS {name}.{member} can set {settable.group(1)}, not one of its "
                                 f"key policy names")
            entry["settable"] = [settable.group(1)]
        kinds.add(spec["shape"])
        names[name] = entry
    if not names:
        raise ValueError("botocore's KMS model documents no member's key policy names: its wording changed")
    # The policy a request can write is the one Floci stores; without the sentence limiting it, every name would be.
    if not any("settable" in entry for entry in names.values()):
        raise ValueError("botocore's KMS model documents no key policy names a request can set: its wording changed")
    if len(kinds) != 1:
        raise ValueError(f"the members botocore documents key policy names on are of shapes "
                         f"{', '.join(sorted(kinds))}, not one")
    document["keyPolicyNames"] = names


def ranges(model: dict, document: dict) -> None:
    """Adds `ranges` to `document`: by operation, the `min` and `max` the model gives each integer member of its
    input that has either."""
    found: dict[str, dict] = {}
    for name, member, spec in input_members(model):
        shape = model["shapes"][spec["shape"]]
        bounds = {key: shape[key] for key in ("min", "max") if key in shape}
        if shape.get("type") in ("integer", "long") and bounds:
            found.setdefault(name, {})[member] = bounds
    document["ranges"] = {name: dict(sorted(members.items())) for name, members in found.items()}


def string_members(model: dict):
    """Each string member of each operation's input, as (operation, path, shape): a member of the input itself by its
    name, and a member of a structure the input carries by the structure's member name and its own, joined with a dot
    (`XksProxyAuthenticationCredential.AccessKeyId`)."""
    shapes = model["shapes"]
    for name, member, spec in input_members(model):
        shape = shapes[spec["shape"]]
        if shape.get("type") == "string":
            yield name, member, shape
        elif shape.get("type") == "structure":
            for nested, nested_spec in shape.get("members", {}).items():
                nested_shape = shapes[nested_spec["shape"]]
                if nested_shape.get("type") == "string":
                    yield name, f"{member}.{nested}", nested_shape


def lengths(model: dict, document: dict) -> None:
    """Adds `lengths` to `document`: by operation, the `min` and `max` length the model gives each string member of its
    input that has either, as `string_members` names them."""
    found: dict[str, dict] = {}
    for name, member, shape in string_members(model):
        bounds = {key: shape[key] for key in ("min", "max") if key in shape}
        if bounds:
            found.setdefault(name, {})[member] = bounds
    document["lengths"] = {name: dict(sorted(members.items())) for name, members in found.items()}


def patterns(model: dict, document: dict) -> None:
    """Adds `patterns` to `document`: by operation, the `pattern` the model gives each string member of its input that
    has one, as `string_members` names them."""
    found: dict[str, dict] = {}
    for name, member, shape in string_members(model):
        if "pattern" in shape:
            found.setdefault(name, {})[member] = shape["pattern"]
    document["patterns"] = {name: dict(sorted(members.items())) for name, members in found.items()}


def enums(model: dict, document: dict) -> None:
    """Adds `enums` to `document`: by operation, the values the model gives each string member of its input that has
    an enum, as `string_members` names them."""
    found: dict[str, dict] = {}
    for name, member, shape in string_members(model):
        if "enum" in shape:
            found.setdefault(name, {})[member] = list(shape["enum"])
    document["enums"] = {name: dict(sorted(members.items())) for name, members in found.items()}


def sensitive(model: dict, document: dict) -> None:
    """Adds `sensitive` to `document`: by operation, the string members of its input the model marks `sensitive`, as
    `string_members` names them, whose value a refusal leaves out."""
    found: dict[str, list[str]] = {}
    for name, member, shape in string_members(model):
        if shape.get("sensitive"):
            found.setdefault(name, []).append(member)
    document["sensitive"] = {name: sorted(members) for name, members in found.items()}


def parameter_windows(model: dict, document: dict, windows: list[dict]) -> None:
    """Adds `parameterWindows` to `document`: by operation and member, the values the vendored API reference says KMS
    takes, and the one it reads when none is given, which the fetcher requires. Refused when the operation does not
    take the member as an integer, or the window or the default falls outside the range `ranges` gives it."""
    found: dict[str, dict] = {}
    for window in windows:
        operation, member = window["operation"], window["parameter"]
        bounds = document["ranges"].get(operation, {}).get(member)
        if bounds is None:
            raise ValueError(f"botocore's KMS {operation} takes no integer {member} with a range")
        if not bounds.get("min", window["min"]) <= window["min"] <= window["max"] <= bounds.get("max", window["max"]):
            raise ValueError(f"{operation}.{member} takes {window['min']} to {window['max']}, outside its range")
        if not window["min"] <= window["default"] <= window["max"]:
            raise ValueError(f"{operation}.{member} defaults to {window['default']}, outside what it takes")
        found.setdefault(operation, {})[member] = {"min": window["min"], "max": window["max"],
                                                   "default": window["default"]}
    document["parameterWindows"] = found


def resource_quotas(model: dict, document: dict, quotas: list[dict]) -> None:
    """Adds `resourceQuotas` to `document`: by operation, the quota the vendored developer guide says it meets, its
    `name`, default `value` and what it `appliesTo`. Refused when the model has no such operation or gives it no
    OVER_QUOTA error, or the guide says it meets two quotas."""
    found: dict[str, dict] = {}
    for quota in quotas:
        for operation in quota["operations"]:
            errors = [error["shape"] for error in model["operations"].get(operation, {}).get("errors", [])]
            if OVER_QUOTA not in errors:
                raise ValueError(f"botocore's KMS model gives no {operation} answering {OVER_QUOTA}, which the "
                                 f"developer guide says meets the quota {quota['name']!r}")
            if operation in found:
                raise ValueError(f"the developer guide says {operation} meets the quotas {found[operation]['name']!r} "
                                 f"and {quota['name']!r}")
            found[operation] = {"name": quota["name"], "value": quota["value"], "appliesTo": quota["appliesTo"]}
    document["resourceQuotas"] = dict(sorted(found.items()))


def default_key_policy(model: dict, document: dict) -> None:
    """Adds `defaultKeyPolicy` to `document`: the one policy botocore's GetKeyPolicy examples print, its account's ARN
    any account's. Refused when they print none or several, or one that is no single statement for the account."""
    printed = {example["output"]["Policy"] for example in model["examples"].get("GetKeyPolicy", [])
               if "Policy" in example.get("output", {})}
    if len(printed) != 1:
        raise ValueError(f"botocore's GetKeyPolicy examples print {len(printed)} key policies, not one")
    text, roots = ACCOUNT_ROOT_RE.subn("arn:${Partition}:iam::${Account}:root", printed.pop())
    policy = json.loads(text)
    if roots != 1 or len(policy["Statement"]) != 1:
        raise ValueError(f"botocore's GetKeyPolicy example is not the default key policy, one statement for the "
                         f"account: {policy}")
    document["defaultKeyPolicy"] = policy


def managed_key_policy(document: dict, vendored: dict) -> None:
    """Adds `managedKeyPolicy` to `document`: the vendored statement of an AWS managed key's policy, the caller's
    account it names `${Account}` and its service's ViaService name `${ViaService}`, the service each ViaService name
    of the guide's table starts with by the name an alias gives it, and the prefix of an AWS managed key's alias."""
    managed = vendored["managedKeys"]
    via_key = MANAGED_VIA_KEY_RE.match(managed["viaServiceSentence"])
    if via_key is None:
        raise ValueError("the vendored guide names no key every AWS managed key's policy uses")
    accounts = {entry["key"] for entry in vendored["keys"] if entry.get("callerAccount")}
    names: dict[str, str] = {}
    for row in managed["viaServices"]:
        for found in VIA_NAME_RE.finditer(row["viaService"]):
            names.setdefault((found.group("only") or found.group("service")).lower(), found.group("service"))
    statement = json.loads(json.dumps(managed["statement"]))
    # Its Sid names the example's service (EBS), which no other key's statement is about.
    statement.pop("Sid", None)
    values = statement.get("Condition", {}).get("StringEquals", {})
    account = [key for key in values if key in accounts]
    if len(account) != 1 or via_key.group("key") not in values:
        raise ValueError(f"the vendored AWS managed key's statement holds no one caller's account and no "
                         f"{via_key.group('key')}: {values}")
    via = re.fullmatch(r"(?P<service>[a-z0-9-]+)\.[a-z0-9-]+\.amazonaws\.com", values[via_key.group("key")])
    if via is None or via.group("service") not in names.values():
        raise ValueError(f"the vendored AWS managed key's statement names {values[via_key.group('key')]}, no "
                         f"ViaService name of the guide's table")
    values[account[0]] = "${Account}"
    values[via_key.group("key")] = "${ViaService}"
    alias = managed["aliasFormat"]
    if not alias.endswith(ALIAS_SERVICE) or alias == ALIAS_SERVICE:
        raise ValueError(f"the vendored alias format {alias!r} holds no prefix before the service's name")
    document["managedKeyPolicy"] = {"statement": statement, "aliasPrefix": alias.removesuffix(ALIAS_SERVICE),
                                    "viaServices": dict(sorted(names.items()))}


def attestation(model: dict, document: dict, vendored: dict) -> None:
    """Adds `attestation` to `document`: the vendored attestation document, the member of a request holding it, by its
    structure and its name there, and the operations whose input takes it, refused where they are not the ones the
    guide gives each of its condition keys on."""
    recipient, name = fetch_kms_attestation.MEMBER.split(".")
    taking = {operation: model["shapes"][spec["shape"]]["members"][name]["shape"]
              for operation, member, spec in input_members(model) if member == recipient}
    if not taking or any(sorted(entry["operations"]) != sorted(taking) for entry in vendored["keys"]):
        raise ValueError(f"the vendored guide gives an attestation key on other operations than the ones taking a "
                         f"{recipient}: {', '.join(taking)}")
    if len(set(taking.values())) != 1:
        raise ValueError(f"the model gives {recipient}.{name} more than one shape")
    shape = next(iter(taking.values()))
    document["attestation"] = {"recipient": recipient, "member": name, "operations": sorted(taking), "shape": shape,
                               "length": {bound: model["shapes"][shape][bound] for bound in ("min", "max")},
                               "age": fetch_kms_attestation.AGE,
                               "serviceNames": fetch_kms_attestation.SERVICE_NAMES, **vendored["document"]}


def readings(model: dict, document: dict) -> None:
    """Adds KMS's own readings of its model to `document`: `keyIdentifiers`, `keyPolicyNames`, `ranges`, `lengths`,
    `patterns`, `enums`, `sensitive`, the `parameterWindows` of the vendored API reference, the `resourceQuotas` and
    `managedKeyPolicy` of the vendored developer guide, the `defaultKeyPolicy` of its examples, and the `attestation` document of the vendored guides."""
    key_identifiers(model, document)
    key_policy_names(model, document)
    ranges(model, document)
    lengths(model, document)
    patterns(model, document)
    enums(model, document)
    sensitive(model, document)
    vendored = json.loads(fetch_kms_parameter_windows.OUTPUT.read_text(encoding="utf-8"))
    parameter_windows(model, document, vendored["windows"])
    quotas = json.loads(fetch_kms_resource_quotas.OUTPUT.read_text(encoding="utf-8"))
    resource_quotas(model, document, quotas["quotas"])
    default_key_policy(model, document)
    managed_key_policy(document, json.loads(fetch_kms_conditions.OUTPUT.read_text(encoding="utf-8")))
    attestation(model, document, json.loads(fetch_kms_attestation.OUTPUT.read_text(encoding="utf-8")))


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               required=True, extend=readings, examples=True)


if __name__ == "__main__":
    sys.exit(main())
