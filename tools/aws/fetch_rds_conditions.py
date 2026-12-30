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

from fetch_eks_conditions import fetch_url, key_rows, text
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_rds.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/rds/rds.json"
GUIDE = "https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/"
CREATE_PAGE = GUIDE + "security_iam_id-based-policy-examples-create-and-modify-examples.html"
CONDITIONS_PAGE = GUIDE + "UsingWithRDS.IAM.Conditions.Examples.html"
VPC_PAGE = GUIDE + "USER_VPC.WorkingWithRDSInstanceinaVPC.html"
PAGES = (KEYS_PAGE, REFERENCE, CREATE_PAGE, CONDITIONS_PAGE, VPC_PAGE)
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
                              r"(?P<thing>.+?) (?:to restore from|from which to restore|that will act as the source)\b")
# What botocore documents a ModifyDBInstance `Engine` as, which is not the engine of the instance it names.
CONVERSION_DOC_RE = re.compile(r"^The target (?:\w+ )?DB engine when you convert\b")
CREATE = "CreateDBInstance"
MODIFY = "ModifyDBInstance"


def words(name: str) -> str:
    """A name in words, lower case: `DBInstanceClass` is `db instance class`."""
    return " ".join(re.findall(r"[A-Z]+(?![a-z])|[A-Z][a-z]*|[a-z]+|\d+", name)).lower()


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
    sources = [{"member": name, "by": named.group("by"), "thing": named.group("thing")}
               for name, spec in sorted(request.items()) if (named := SOURCE_MEMBER_RE.match(documentation(spec)))]
    said = [source for source in sources if f" {source['thing']}" in found.group(0)]
    if not sources:
        raise ValueError(f"botocore documents {given} as \"{found.group(0)}\" on a request naming no member it takes "
                         f"it from: its wording changed")
    return {"sentence": found.group(0), "from": said or sources}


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
    keys, stored = [], []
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
            recorded = {"recorded": member, **({"unset": none.group("value")} if none else {})}
            sources = [{"operation": name, **found, **recorded} for name in operations
                       if (found := source_default(shapes[model["operations"][name]["input"]["shape"]]["members"],
                                                   given))]
            if sources:
                entry["sources"] = sources
            keys.append(entry)
        stored.append({"key": key, "member": member, **({"unset": none.group("value")} if none else {}),
                       "requestFirst": True})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key the Service Reference lists on a DB instance, with its row, the request member botocore "
                    "names for it on each operation listing it, and the member of the DB instance holding it; the keys "
                    "whose rows give them a resource's tags; the key whose row gives it a request's; and the user "
                    "guide's policy conditioning every resource of a create; and what a restore or a read replica "
                    "leaving a member out takes from what it restores or replicates, with the members naming that.",
        },
        "keys": keys,
        "storedKeys": stored,
        "tagKeys": tag_keys(rows),
        "requestTagKey": request_tag_key(rows),
        "everyResource": every_resource(pages[CREATE_PAGE], pages[CONDITIONS_PAGE]),
    }


def rds_model() -> dict:
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, "rds"))


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str, ...]:
    """The pages in the order of `PAGES`, as `stale` takes them after the vendored file."""
    with ThreadPoolExecutor(max_workers=len(PAGES)) as pool:
        return tuple(pool.map(fetch, PAGES))


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages and botocore now give something other than the vendored file, its date aside: what the
    `--verify` of the generators reading it asks."""
    built = build(dict(zip(PAGES, pages, strict=True)), rds_model())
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
    built = build(dict(zip(PAGES, pages, strict=True)), rds_model())
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['storedKeys'])} stored keys, "
          f"{len(built['tagKeys'])} tag keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
