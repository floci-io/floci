#!/usr/bin/env python3
"""Vendor what AWS says the Amazon RDS condition keys of a DB instance and of a resource's tags hold into
tools/aws/sources/rds-condition-keys.json, a source of the request condition key, request resource and tag-on-create
tables.

AWS's Service Reference lists eight keys on a DB instance (`rds:DatabaseClass`, `rds:Piops`) and on some actions,
without saying what of either each holds. The Service Authorization Reference's rows do, in words:

    rds:DatabaseClass   Filters access by the type of DB instance class
    rds:DatabaseEngine  Filters access by the database engine. For possible values refer to the engine parameter in
                        CreateDBInstance API
    rds:Piops           ... the number of Provisioned IOPS (PIOPS) that the instance supports. To indicate a DB instance
                        that does not have PIOPS enabled, specify 0
    rds:StorageSize     Filters access by the storage volume size (in GB)
    rds:pg-tag/${TagKey}  Filters access by the tag attached to a DB parameter group
    rds:req-tag/${TagKey} Filters access by the set of tag keys and values that can be used to tag a resource

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_rds.html

This script finds, for each of the eight, the one member of botocore's `DBInstance` its row names (`instance_member`):
the member of the key's own name, the one whose name in words the row holds ("DB instance class", "IOPS"), the one
whose documentation opens with the key's name in words ("The initial database name"), or for a size "(in GB)" the one
documented as "The amount of storage in gibibytes (GiB)". An operation the Service Reference lists the key on is read
at its request member of that name, or of the name it takes there (`request_member`): a DB cluster's
`DBClusterInstanceClass`, the member the key itself is named after (CreateDBCluster's `DatabaseName`), or the green
environment's `TargetDBInstanceClass`.

What a request leaving a member out asks for is given for CreateDBInstance alone, in AWS's words: the user guide's policy
to "create a DB instance that uses a specific DB engine and isn't MultiAZ" allows `rds:MultiAz` `false`, the row of
`rds:Piops` says to specify 0, and botocore documents `StorageEncrypted` "By default, it isn't encrypted." `rds:Vpc` is
named by no member: the user guide says "Your DB instance is in a virtual private cloud (VPC)", so it is true on every
operation listing it.

What a restore or a read replica leaving a member out takes is the value of what it restores or replicates, as botocore
documents the member: "Default: Inherits the value from the source DB instance." (CreateDBInstanceReadReplica's
`DBInstanceClass`), "Default: The same DBInstanceClass as the original DB instance." (RestoreDBInstanceFromDBSnapshot's
`DBInstanceClass`), "Default: The same as source" (a restore's `Engine`), "If this parameter isn't specified, the IOPS
value is taken from the backup." (RestoreDBInstanceFromDBSnapshot's `Iops`). Each such operation is given (`sources`)
with the sentence, the member of the DB instance the key holds (`recorded`, with its `unset`), and the request's members
naming what it takes it from (`from`, `source_default`): those botocore documents as the identifier, resource ID or ARN
"of the source DB instance from which to restore", of the "DB snapshot to restore from" or of the "DB instance that will
act as the source", each with how it names it (`by`) and what it names (`thing`). A sentence naming what some of them
name ("the source DB instance", and not "the Multi-AZ DB cluster") takes it from those alone, and one naming none of
them ("source", "the backup") from each, the request naming one of them. What a record of each holds is its service's
to answer.

Where botocore documents no such default, what AWS's emulator builds the restored or replicated resource from says it:
the code of each operation whose request names what it restores or replicates, read never building or running it.

    iops: input.iops.or(source.iops),
    // `AllocatedStorage` is not a member of this operation: the restored cluster
    // starts with the storage the snapshot holds.
    allocated_storage: source.allocated_storage,
    multi_az: input.multi_az.unwrap_or(false),

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-rds-amazonrdsv19/src/ops (CC0-1.0)

A request may make a copy of what it names: botocore documents CreateBlueGreenDeployment's `Source` as "The Amazon
Resource Name (ARN) of the source production database. Specify the database that you want to clone.", and the emulator
builds the green database as a copy of it, setting some fields from the request where it gives them:

    let mut green = source.clone();
    ...
    if let Some(class) = &input.target_db_instance_class {
        green.db_instance_class = class.clone();
    }

A field of the DB instance such a copy keeps, or sets only from the request's member where the request gives one, takes
the value of what the request names (`cloned`), from that member of its record (`recorded`).

A field the emulator gives the value of the field of what the request restores or replicates (`source.iops`), after
the request's own where it gives one (`input.iops.or(source.iops)`), or one of two such values as a condition holds,
takes it from that where the request leaves the member out, from each member naming it, as `code`, with the request
member it stands in for (`given`); an expression giving anything else is not read. One whose request has no member of
the key (RestoreDBClusterFromSnapshot's storage) takes it from that always (`sourceKeys`). A field given by the
request's member, else a literal (`input.multi_az.unwrap_or(false)`), holds that literal where the request leaves it
out, as the key's default on that operation (`defaultCode`). The emulator spells a member's name in words joined by
underscores (`allocated_storage`).

ModifyDBInstance's `Engine` is not read: botocore documents it as "The target Oracle DB engine when you convert a
non-CDB to a CDB", not as the engine of the instance, which stays the one stored.

The guide's policy to "Allow a user to create DB instances" allows CreateDBInstance on a DB instance, an option group, a
parameter group and a subnet group in one statement conditioned on `rds:DatabaseEngine` and `rds:DatabaseClass`, another
allows it on `"*"` where `rds:MultiAz` is false, and a third denies it on `"*"` where `rds:Piops` is not 0, which would
refuse every create if a resource lacked the key. These keys are in the context of every resource a CreateDBInstance is
checked on (`everyResource`, `every_resource`); the others are on the resources whose row in the reference lists them.

One key holds the tags of the request rather than of a resource, the one whose row says "that can be used to tag a
resource" (`requestTagKey`): `rds:req-tag/`, which the guide's policy to "Limit the set of tag keys and values that can
be used to tag a resource" allows AddTagsToResource under.

Nothing in the output is written by hand: a row, a sentence or a policy worded otherwise, and a key matching no member or
several, are refused.

Run from anywhere in the repo:
    python3 tools/aws/fetch_rds_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_rds_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

from fetch_cloudcontrol_handler_calls import blanked, code
from fetch_eks_conditions import fetch_url, key_rows, text
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_rds.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/rds/rds.json"
GUIDE = "https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/"
CREATE_PAGE = GUIDE + "security_iam_id-based-policy-examples-create-and-modify-examples.html"
CONDITIONS_PAGE = GUIDE + "UsingWithRDS.IAM.Conditions.Examples.html"
VPC_PAGE = GUIDE + "USER_VPC.WorkingWithRDSInstanceinaVPC.html"
CLUSTER_GROUP_PAGE = "https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/databaseclustergroups-iam.html"
PAGES = (KEYS_PAGE, REFERENCE, CREATE_PAGE, CONDITIONS_PAGE, VPC_PAGE, CLUSTER_GROUP_PAGE)
EMULATOR = "https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-rds-amazonrdsv19/src/ops"
EMULATOR_CODE = ("https://raw.githubusercontent.com/aws/aws-emulator/main/services/"
                 "service-com-amazonaws-rds-amazonrdsv19/src/ops/")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/rds-condition-keys.json"

KEY_RE = re.compile(r"^rds:\S+$")
TAG_KEY_RE = re.compile(r"^(?P<prefix>rds:[a-z-]+/)\$\{TagKey}$")
TAG_ROW_RE = re.compile(r"^Filters access by the tag attached to an? (?P<resource>[A-Za-z ]+)$")
REQUEST_TAG_ROW = "Filters access by the set of tag keys and values that can be used to tag a resource"
# The row of a key saying whether a DB instance is in a VPC, the value it takes for one that is, and the guide's
# sentence saying every DB instance is.
VPC_ROW_RE = re.compile(r"whether the DB instance runs in an Amazon Virtual Private Cloud \(Amazon VPC\)\. To indicate "
                        r"that the DB instance runs in an Amazon VPC, specify (?P<value>true)$")
VPC_SENTENCE = "Your DB instance is in a virtual private cloud (VPC)."
# The row of a key giving the value of a DB instance that has none of what the key counts.
NONE_ROW_RE = re.compile(r"To indicate a DB instance that does not have \w+ enabled, specify (?P<value>\d+)$")
SIZE_ROW_RE = re.compile(r"\bstorage volume size \(in GB\)$")
SIZE_DOC = "The amount of storage in gibibytes (GiB)"
OFF_DOC_RE = re.compile(r"\bBy default, it isn't [a-z]+\.")
EXAMPLE_RE = re.compile(r"Grant permission to create a DB instance that uses a specific DB engine and isn't (?P<not>\w+)")
# What a paragraph of botocore's documentation of a member says it takes where a request leaves it out, from what the
# request restores or replicates, up to the end of its sentence.
SOURCE_DEFAULT_RE = re.compile(r"(?:Default: (?:Inherits the value from|The same(?: [\w ]+?)? as) (?:the )?"
                               r"(?:source|original)|\bthe \w+ value is taken from the backup)[^.]*")
# What botocore documents a request member naming what the request restores or replicates as.
SOURCE_MEMBER_RE = re.compile(r"^The (?P<by>identifier|resource ID|Amazon Resource Name \(ARN\)) (?:for|of) the "
                              r"(?P<thing>.+?)(?: (?:to restore from|from which to restore|that will act as the source)"
                              r"\b|\. Specify the database that you want to clone\.)")
# A field of what AWS's emulator builds, at the start of its line, the expression giving it after it.
FIELD_RE = re.compile(r"^[ \t]*(?P<field>[a-z][a-z0-9_]*):[ \t]*", re.M)
# An expression giving the value a field holds in what the request restores or replicates, after the request's own
# where it gives one, kept only where the resource the request creates has the field.
TAKEN = (r"(?P<request>input\.{field}(?:\.clone\(\))?\.(?:or|or_else|unwrap_or|unwrap_or_else)\((?:\|\| )?)?"
         r"source\.{field}(?:\.clone\(\))?(?(request)\))(?:\.filter\(\|_\| \w+\))?")
# What AWS's emulator builds as a copy of what the request names, before changing some of its fields.
CLONE_RE = re.compile(r"\blet mut (?P<made>[a-z_]+) = source\.clone\(\);")
# A field of the copy given the value of a request member, where the request gives one.
GATED = (r"if let Some\((?P<bound>[a-z_]+)\) = &?input\.{given} \{{ "
         r"{made}\.{field} = [^;{{}}]*\b(?P=bound)\b[^;{{}}]*; \}}")
# An expression giving one of two such expressions, as a condition holds.
EITHER_RE = re.compile(r"if [^{}]+ \{ (?P<then>[^{}]+) \} else \{ (?P<otherwise>[^{}]+) \}")
# An expression giving the request's member, else a literal.
REQUEST_DEFAULT = r"input\.{field}\.unwrap_or\((?P<value>true|false|\d+)\)"
# What botocore documents a ModifyDBInstance `Engine` as, which is not the engine of the instance it names.
CONVERSION_DOC_RE = re.compile(r"^The target (?:\w+ )?DB engine when you convert\b")
# What the user guide's page on the IAM of database cluster groups says a key holds on a request leaving its setting
# out, each before the policy relying on it: the value of the key that policy's condition gives it, or the key and the
# value the sentence names.
OMITTED_RE = re.compile(r"Amazon RDS evaluates an omitted setting as (?P<value>true|false)\b")
LEFT_OUT_RE = re.compile(r"[^.]*\bleaves out (?P<member>[A-Z]\w+)\b[^.]*\bIAM evaluates the (?P<key>rds:\w+) key as "
                         r"(?P<value>\d+) for that request\b")
# A code block of a page, whole: a policy's ARN may hold a placeholder in code of its own.
POLICY_BLOCK_RE = re.compile(r"<pre[^>]*>(.*?)</pre>", re.S)
CREATE = "CreateDBInstance"
MODIFY = "ModifyDBInstance"


def words(name: str) -> str:
    """A name in words, lower case: `DBInstanceClass` is `db instance class`."""
    return " ".join(re.findall(r"[A-Z]+(?![a-z])|[A-Z][a-z]*|[a-z]+|\d+", name)).lower()


def snake(name: str) -> str:
    """A member's name as AWS's emulator spells it: `DBClusterInstanceClass` is `db_cluster_instance_class`."""
    return words(name).replace(" ", "_")


def documentation(spec: Mapping) -> str:
    return text(spec.get("documentation", ""))


def instance_member(key: str, row: str, members: Mapping[str, Mapping]) -> str:
    """The one member of the DB instance the row of `key` names; refused where it names none or several."""
    own = key.split(":", 1)[1]
    said = f" {re.sub(r'[^a-z0-9]+', ' ', row.lower())} "
    named = [name for name in members if name.lower() == own.lower()]
    if not named:
        held = [name for name in members if f" {words(name)} " in said]
        longest = max((len(words(name)) for name in held), default=0)
        named = [name for name in held if len(words(name)) == longest]
    if not named:
        named = [name for name, spec in members.items()
                 if re.match(rf"The (?:\w+ )?{words(own)}\b", documentation(spec))]
    if not named and SIZE_ROW_RE.search(row):
        named = [name for name, spec in members.items() if documentation(spec).startswith(SIZE_DOC)]
    if len(named) != 1:
        raise ValueError(f"{KEYS_PAGE} says {key} \"{row}\", which names {named or 'no member'} of botocore's DB "
                         f"instance: its wording changed")
    return named[0]


def request_member(key: str, member: str, members: Mapping[str, Mapping]) -> str | None:
    """The request member giving what the DB instance's `member` holds: the one of its name, the one the key is named
    after, a DB cluster's for each of its instances, or a blue/green deployment's for its green environment; None for a
    request carrying none, and refused where it carries several. The engine a request converts an instance to is not the
    instance's."""
    names = {member.lower(), key.split(":", 1)[1].lower(), f"target{member}".lower()}
    found = [name for name, spec in members.items() if (name.lower() in names
             or "Cluster" in name and name.replace("Cluster", "", 1) == member)
             and not CONVERSION_DOC_RE.match(documentation(spec))]
    if len(found) > 1:
        raise ValueError(f"a request carries {found}, which all give {key}")
    return found[0] if found else None


def policies(page: str, url: str) -> list[dict]:
    """The statements of each policy the page shows."""
    statements = []
    for block in re.findall(r"<code[^>]*>(.*?)</code>", page, re.S):
        raw = html.unescape(re.sub(r"<[^>]+>", "", block)).strip()
        if raw.startswith("{") and '"Statement"' in raw:
            statements += json.loads(raw)["Statement"]
    if not statements:
        raise ValueError(f"{url} shows no policy: its layout changed")
    return statements


def condition_keys(statement: Mapping) -> dict:
    return {key: value for keys in statement.get("Condition", {}).values() for key, value in keys.items()}


def actions_of(statement: Mapping) -> list[str]:
    action = statement.get("Action", [])
    return [action] if isinstance(action, str) else action


def every_resource(create_page: str, conditions_page: str) -> dict:
    """The keys the guide's policies need on every resource a CreateDBInstance is checked on: those a statement allows
    it under on resources of several types or on all (`"*"`), and those one denies it on all under a negated
    operator, which a resource without the key meets."""
    keys: set[str] = set()
    for url, page in ((CREATE_PAGE, create_page), (CONDITIONS_PAGE, conditions_page)):
        found = set()
        for statement in policies(page, url):
            resources = statement.get("Resource", [])
            if actions_of(statement) != [f"rds:{CREATE}"] or resources != "*" and (
                    isinstance(resources, str) or len({arn.split(":")[5] for arn in resources}) < 2):
                continue
            for operator, conditioned in statement.get("Condition", {}).items():
                if statement["Effect"] == "Allow" or "Not" in operator:
                    found |= set(conditioned)
        if not found:
            raise ValueError(f"{url} no longer shows a policy conditioning every resource of a {CREATE}: its wording "
                             f"changed")
        keys |= found
    return {"operation": CREATE, "keys": sorted(keys)}


def not_multi_az(page: str, key: str) -> dict:
    """The value the guide's policy to create a DB instance that "isn't MultiAZ" allows `key`."""
    titled = EXAMPLE_RE.search(text(page))
    values = [condition_keys(statement)[key] for statement in policies(page, CONDITIONS_PAGE)
              if actions_of(statement) == [f"rds:{CREATE}"] and key in condition_keys(statement)]
    if titled is None or titled.group("not").lower() != key.split(":", 1)[1].lower() or values != [False]:
        raise ValueError(f"{CONDITIONS_PAGE} no longer shows a policy creating a DB instance that isn't MultiAZ: its "
                         f"wording changed")
    return {"default": "false", "defaultSentence": titled.group(0)}


def default(key: str, member: str, row: str, spec: Mapping, conditions_page: str) -> dict:
    """What `key` holds on a CreateDBInstance leaving `member` out, with the words saying so; nothing where AWS gives
    none."""
    none = NONE_ROW_RE.search(row)
    if none is not None:
        return {"default": none.group("value"), "defaultSentence": none.group(0)}
    off = OFF_DOC_RE.search(documentation(spec))
    if off is not None:
        return {"default": "false", "defaultSentence": off.group(0)}
    return not_multi_az(conditions_page, key) if member == "MultiAZ" else {}


def source_default(request: Mapping[str, Mapping], given: str) -> dict | None:
    """What an operation whose request members are `request` takes for `given` where it leaves it out, as a paragraph
    of botocore's documentation of it says (`SOURCE_DEFAULT_RE`): the sentence, and the members naming what it takes it
    from (`SOURCE_MEMBER_RE`), each with how it names it and what it names, those naming what the sentence names alone
    where some do. None where botocore documents no such default; refused where it names nothing to take it from."""
    found = next((said for paragraph in re.findall(r"<p>(.*?)</p>", request[given].get("documentation", ""), re.S)
                  if (said := SOURCE_DEFAULT_RE.search(text(paragraph)))), None)
    if found is None:
        return None
    sources = source_members(request)
    said = [source for source in sources if f" {source['thing']}" in found.group(0)]
    if not sources:
        raise ValueError(f"botocore documents {given} as \"{found.group(0)}\" on a request naming no member it takes "
                         f"it from: its wording changed")
    return {"sentence": found.group(0), "from": said or sources}


def source_members(request: Mapping[str, Mapping]) -> list[dict]:
    """The request members naming what it restores or replicates (`SOURCE_MEMBER_RE`), with how each names it and what
    it names."""
    return [{"member": name, "by": named.group("by"), "thing": named.group("thing")}
            for name, spec in sorted(request.items()) if (named := SOURCE_MEMBER_RE.match(documentation(spec)))]


def taking_operations(model: Mapping) -> list[str]:
    """The operations whose request names what they restore or replicate."""
    shapes = model["shapes"]
    return sorted(name for name, operation in model["operations"].items()
                  if "input" in operation and source_members(shapes[operation["input"]["shape"]]["members"]))


def emulator_pages(model: Mapping) -> tuple[str, ...]:
    """The code of each operation `taking_operations` gives, in its order, as AWS's emulator names its file."""
    return tuple(f"{EMULATOR_CODE}{snake(name)}.rs" for name in taking_operations(model))


def page_urls(model: Mapping) -> tuple[str, ...]:
    """The pages `build` reads, in the order `fetch_all` gives them."""
    return PAGES + emulator_pages(model)


def expressions(source: str, field: str) -> list[str]:
    """Each expression AWS's emulator gives `field` by in `source`, up to the comma or bracket ending it, its comments
    left out and its whitespace collapsed."""
    plain = code(source)
    blank = blanked(plain)
    found = []
    for match in FIELD_RE.finditer(plain):
        if match.group("field") != field:
            continue
        depth, end = 0, len(blank)
        for at in range(match.end(), len(blank)):
            if blank[at] in "([{":
                depth += 1
            elif blank[at] in ")]}" and depth:
                depth -= 1
            elif blank[at] in ")]},;":
                end = at
                break
        found.append(re.sub(r"\s+(?=\.)|(?<=\()\s+|\s+(?=\))", "", " ".join(plain[match.end():end].split())))
    return found


def takes_source(expression: str, field: str) -> bool:
    """Whether `expression` gives `field` what the request restores or replicates holds of it, after the request's
    own where it gives one (`TAKEN`), or one of two such expressions."""
    taken = TAKEN.format(field=field)
    either = EITHER_RE.fullmatch(expression)
    parts = [either.group("then"), either.group("otherwise")] if either else [expression]
    return all(re.fullmatch(taken, part) for part in parts)


def cloned(source: str, field: str, given: str | None) -> str | None:
    """The code by which AWS's emulator builds what the request makes as a copy of what it names (`CLONE_RE`), where it
    keeps that copy's `field`, or sets it only from the request's member `given` where the request gives one
    (`GATED`): CreateBlueGreenDeployment's `let mut green = source.clone();`, which sets the green database's
    `db_instance_class` only from `target_db_instance_class`. None for code building no copy, or setting the field
    otherwise in any copy it builds."""
    plain = " ".join(code(source).split())
    copies = CLONE_RE.findall(plain)
    if not copies:
        return None
    for made in set(copies):
        set_at = len(re.findall(rf"\b{made}\.{field} = ", plain))
        gated = len(re.findall(GATED.format(given=snake(given), made=made, field=field), plain)) if given else 0
        if set_at != gated:
            return None
    return CLONE_RE.search(plain).group(0)


def emulated(key: str, member: str, operation: str, request: Mapping[str, Mapping], source: str) -> dict:
    """What AWS's emulator gives the resource `operation` creates of `key`, whose DB instance member is `member`, where
    its request leaves the key's member out: the request member it stands in for (`given`, None for a request carrying
    none), the code taking it from what the request restores or replicates (`taken`), or copies (`cloned`), with the
    member of that copy's record it is (`recorded`), and the literal it holds instead (`default`, with its code).
    Neither where the emulator gives neither."""
    given = request_member(key, member, request)
    field = snake(given or member)
    found = expressions(source, field)
    taken = next((said for said in found if takes_source(said, field)), None)
    copied = cloned(source, snake(member), given) if taken is None else None
    defaults = [(literal.group("value"), said) for said in found
                if (literal := re.fullmatch(REQUEST_DEFAULT.format(field=field), said))]
    if len({value for value, _ in defaults}) > 1:
        raise ValueError(f"AWS's emulator gives {operation}'s {field} two literals: its code changed")
    return {"given": given,
            **({"taken": f"{field}: {taken}"} if taken is not None else {}),
            **({"taken": copied, "recorded": member} if copied is not None else {}),
            **({"default": defaults[0][0], "defaultCode": f"{field}: {defaults[0][1]}"} if defaults else {})}


def omitted_values(page: str) -> list[dict]:
    """What the cluster group page says each key holds on a request leaving its setting out (`OMITTED_RE`,
    `LEFT_OUT_RE`), with the sentence saying so and the operations of the policy following it that condition the key,
    the member a sentence names, and the value the policy gives the key where the sentence names none."""
    found = []
    before = 0
    for block in POLICY_BLOCK_RE.finditer(page):
        raw = html.unescape(re.sub(r"<[^>]+>", "", block.group(1))).strip()
        if not (raw.startswith("{") and '"Statement"' in raw):
            continue
        said = text(page[before:block.start()])
        before = block.end()
        statements = json.loads(raw)["Statement"]
        for sentence in [*OMITTED_RE.finditer(said), *LEFT_OUT_RE.finditer(said)]:
            named = sentence.groupdict().get("key")
            keys = sorted({key for statement in statements for key, value in condition_keys(statement).items()
                           if (key == named if named else str(value).lower() == sentence.group("value"))})
            if len(keys) != 1:
                raise ValueError(f"{CLUSTER_GROUP_PAGE} says \"{sentence.group(0).strip()}\" before a policy "
                                 f"conditioning {keys or 'no key'} on it: its wording changed")
            operations = sorted({action.split(":", 1)[1] for statement in statements
                                 if keys[0] in condition_keys(statement) for action in actions_of(statement)})
            found.append({"key": keys[0], "value": sentence.group("value"), "sentence": sentence.group(0).strip(),
                          "member": sentence.groupdict().get("member"), "operations": operations})
    if not found:
        raise ValueError(f"{CLUSTER_GROUP_PAGE} no longer says what a key holds on a request leaving its setting out: "
                         f"its wording changed")
    return found


def tag_keys(rows: list[tuple[str, str]]) -> list[dict]:
    """Each key whose row says it holds the tags attached to a kind of resource, by the start of its name."""
    keys = []
    for key, row in rows:
        named, said = TAG_KEY_RE.match(key), TAG_ROW_RE.match(row)
        if named and said:
            keys.append({"prefix": named.group("prefix"), "resource": said.group("resource"), "row": row})
    if not keys:
        raise ValueError(f"{KEYS_PAGE} gives no key the tags attached to a resource: its wording changed")
    return sorted(keys, key=lambda entry: entry["prefix"])


def request_tag_key(rows: list[tuple[str, str]]) -> dict:
    """The one key whose row says it holds the tags a request gives a resource, by the start of its name."""
    keys = [named.group("prefix") for key, row in rows if row == REQUEST_TAG_ROW and (named := TAG_KEY_RE.match(key))]
    if len(keys) != 1:
        raise ValueError(f"{KEYS_PAGE} gives {keys or 'no key'} the tags of a request: its wording changed")
    return {"prefix": keys[0], "row": REQUEST_TAG_ROW}


def build(pages: Mapping[str, str], model: Mapping) -> dict:
    rows = key_rows(pages[KEYS_PAGE], KEY_RE, KEYS_PAGE)
    described = dict(rows)
    reference = json.loads(pages[REFERENCE])
    instance = next(entry for entry in reference["Resources"] if entry["Name"] == "db")["ConditionKeys"]
    shapes = model["shapes"]
    modify = shapes[model["operations"][MODIFY]["input"]["shape"]]["members"]
    if not CONVERSION_DOC_RE.match(documentation(modify["Engine"])):
        raise ValueError(f"botocore no longer documents {MODIFY}'s Engine as the engine to convert an instance to: its "
                         f"wording changed")
    keys, stored, taken_alone = [], [], []
    emulator = dict(zip(taking_operations(model), emulator_pages(model), strict=True))

    def request_of(name: str) -> Mapping[str, Mapping]:
        return shapes[model["operations"][name]["input"]["shape"]]["members"]

    for key in sorted(key for key in instance if KEY_RE.match(key) and "/" not in key):
        row = described.get(key)
        if row is None:
            raise ValueError(f"{KEYS_PAGE} has no row for {key}, which the Service Reference lists on a DB instance")
        listed = sorted(action["Name"] for action in reference["Actions"]
                        if key in (action.get("ActionConditionKeys") or [])
                        or any(kind["Name"] == "db" for kind in action.get("Resources") or []))
        vpc = VPC_ROW_RE.search(row)
        if vpc is not None:
            if VPC_SENTENCE not in text(pages[VPC_PAGE]):
                raise ValueError(f"{VPC_PAGE} no longer says \"{VPC_SENTENCE}\"")
            keys.append({"key": key, "operationValues": {name: vpc.group("value") for name in listed}, "row": row,
                         "sentence": VPC_SENTENCE})
            continue
        member = instance_member(key, row, shapes["DBInstance"]["members"])
        none = NONE_ROW_RE.search(row)
        held_none = {"unset": none.group("value")} if none else {}
        readings = {name: emulated(key, member, name, request_of(name), pages[url])
                    for name, url in emulator.items() if name in listed}
        named: dict[str, list[str]] = {}
        for name in listed:
            request = model["operations"].get(name, {}).get("input", {}).get("shape")
            given = request_member(key, member, shapes[request]["members"]) if request else None
            if given is not None:
                named.setdefault(given, []).append(name)
        for given, operations in sorted(named.items()):
            entry = {"key": key, "path": given, "operations": operations, "row": row}
            if CREATE in operations:
                spec = shapes[model["operations"][CREATE]["input"]["shape"]]["members"][given]
                unset = default(key, member, row, spec, pages[CONDITIONS_PAGE])
                if unset:
                    entry |= {**unset, "defaultOperations": [CREATE]}
            sources = [{"operation": name, **found, "recorded": member, **held_none} for name in operations
                       if (found := source_default(request_of(name), given))]
            for name in operations:
                read = readings.get(name, {})
                if "taken" in read and all(source["operation"] != name for source in sources):
                    sources.append({"operation": name, "code": read["taken"], "given": given,
                                    "from": source_members(request_of(name)), "recorded": read.get("recorded", given),
                                    **held_none})
                if "default" in read:
                    if entry.get("default", read["default"]) != read["default"]:
                        raise ValueError(f"AWS's emulator gives {name}'s {given} the default {read['default']}, and "
                                         f"AWS's pages {entry['default']}: their wording changed")
                    entry["default"] = read["default"]
                    entry["defaultOperations"] = sorted({*entry.get("defaultOperations", []), name})
                    entry.setdefault("defaultCode", {})[name] = read["defaultCode"]
            if sources:
                entry["sources"] = sorted(sources, key=lambda source: source["operation"])
            keys.append(entry)
        alone = [{"operation": name, "code": read["taken"], "given": None, "from": source_members(request_of(name)),
                  "recorded": member, **held_none}
                 for name, read in sorted(readings.items()) if read["given"] is None and "taken" in read]
        if alone:
            taken_alone.append({"key": key, "row": row, "sources": alone})
        stored.append({"key": key, "member": member, **({"unset": none.group("value")} if none else {}),
                       "requestFirst": True})
    for omitted in omitted_values(pages[CLUSTER_GROUP_PAGE]):
        key = omitted["key"]
        row = described.get(key)
        if row is None:
            raise ValueError(f"{KEYS_PAGE} has no row for {key}, which {CLUSTER_GROUP_PAGE} gives a value")
        listed = sorted(action["Name"] for action in reference["Actions"]
                        if key in (action.get("ActionConditionKeys") or []))
        named: dict[str, list[str]] = {}
        for name in listed:
            request = model["operations"][name]["input"]["shape"]
            given = request_member(key, omitted["member"] or key.split(":", 1)[1], shapes[request]["members"])
            if given is not None:
                named.setdefault(given, []).append(name)
        unread = sorted(set(omitted["operations"]) - {name for operations in named.values() for name in operations})
        if unread or len(named) != 1:
            raise ValueError(f"{CLUSTER_GROUP_PAGE} gives {key} a value on {omitted['operations']}, whose requests "
                             f"carry {sorted(named) or 'no member'} of it: its wording changed")
        (given, operations), = named.items()
        keys.append({"key": key, "path": given, "operations": operations, "row": row, "default": omitted["value"],
                     "defaultSentence": omitted["sentence"], "defaultOperations": omitted["operations"]})
    return {
        "_source": {
            "pages": list(PAGES) + [EMULATOR],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key the Service Reference lists on a DB instance, with its row, the request member botocore "
                    "names for it on each operation listing it, and the member of the DB instance holding it; the keys "
                    "whose rows give them a resource's tags; the key whose row gives it a request's; and the user "
                    "guide's policy conditioning every resource of a create; what the cluster group page says a key "
                    "holds on a request leaving its setting out; and what a restore, a read replica or a copy "
                    "leaving a member out takes from what it restores, replicates or copies, with the members naming "
                    "that, as botocore documents it or, where it does not, as AWS's emulator builds the resource; each "
                    "key an operation whose request has no member of it takes from what it restores or copies "
                    "(sourceKeys).",
        },
        "keys": keys,
        "sourceKeys": taken_alone,
        "storedKeys": stored,
        "tagKeys": tag_keys(rows),
        "requestTagKey": request_tag_key(rows),
        "everyResource": every_resource(pages[CREATE_PAGE], pages[CONDITIONS_PAGE]),
    }


def rds_model() -> dict:
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, "rds"))


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str, ...]:
    """The pages in the order of `page_urls`, as `stale` takes them after the vendored file."""
    urls = page_urls(rds_model())
    with ThreadPoolExecutor(max_workers=len(urls)) as pool:
        return tuple(pool.map(fetch, urls))


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages and botocore now give something other than the vendored file, its date aside: what the
    `--verify` of the generators reading it asks."""
    model = rds_model()
    built = build(dict(zip(page_urls(model), pages, strict=True)), model)
    return any(vendored.get(key) != value for key, value in built.items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Amazon RDS pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Amazon RDS pages do: run "
                  f"tools/aws/fetch_rds_conditions.py, then make iam-request-resources-sync, make "
                  f"iam-tag-on-create-sync and tools/aws/regen_request_condition_keys.py", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Amazon RDS pages")
        return 0
    model = rds_model()
    built = build(dict(zip(page_urls(model), pages, strict=True)), model)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['storedKeys'])} stored keys, "
          f"{len(built['tagKeys'])} tag keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
