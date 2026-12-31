#!/usr/bin/env python3
"""Vendor what the request members of some Amazon ECS condition keys are, and the resource of another service some hold
the ARN of, into tools/aws/sources/ecs-condition-keys.json, a source of the request condition key table.

ECS spells its keys as the AWS CLI spells a parameter (`ecs:enable-execute-command`), so the request condition key
table finds no member named as one. Three sources name the member:

- A row of the Service Authorization Reference's table of ECS's keys naming the member as botocore spells it:

    ecs:enable-ecs-managed-tags  Filters access by the enableECSManagedTags configuration of your Amazon ECS task or
                                 Amazon ECS service

  copied as `member`, read wherever the request of an action the Service Reference lists the key on has it.
- The developer guide's page on customer managed keys for Fargate ephemeral storage, naming the member as the
  condition key, beside example policies of the key:

    When creating or updating a cluster, you have the option to use the condition key
    fargateEphemeralStorageKmsKeyId.

    "Action": ["ecs:CreateCluster", "ecs:UpdateCluster"], ... "ecs:fargate-ephemeral-storage-kms-key": "a1b2..."

    https://docs.aws.amazon.com/AmazonECS/latest/developerguide/fargate-create-storage-key.html

  copied as `member`, with the actions of the policies as its `operations`.
- The developer guide's page on ECS Exec, naming the AWS CLI flag that turns it on, spelled as the key is, and the
  commands taking it, beside a policy letting users "only launch tasks when ECS Exec is turned off":

    You can turn on the ECS Exec feature for your services and standalone tasks by specifying the
    --enable-execute-command flag when using one of the following AWS CLI commands: create-service, update-service,
    start-task, or run-task.

    "Action": ["ecs:RunTask", "ecs:StartTask", "ecs:CreateService", "ecs:UpdateService"], ...
    "ecs:enable-execute-command": "false"

    https://docs.aws.amazon.com/AmazonECS/latest/developerguide/ecs-exec.html

  copied as `flag`, with the actions of the policy, which must be the commands', as its `operations`;
  regen_request_condition_keys.py reads the key from the member of each operation's request the AWS CLI spells as the
  flag (botocore's `xform_name`).

The rest of this docstring is about a key holding the ARN of another service's resource.

AWS's Service Reference gives CreateService, UpdateService and ListServicesByNamespace the key `ecs:namespace`,
typed as an ARN, and the request member of that name gives it, but botocore documents the member as "The namespace
name or full Amazon Resource Name (ARN) of the Cloud Map namespace". The Service Authorization Reference's table of
the keys ECS defines says whose ARN the key holds, naming another service and one of its resource types:

    ecs:namespace  Filters access by the ARN of AWS Cloud Map namespace which is defined in the Service Connect
                   Configuration

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_ecs.html

the reference's list of services gives that service's name with its prefix:

    AWS Cloud Map (servicediscovery)

    https://docs.aws.amazon.com/service-authorization/latest/reference/reference_policies_actions-resources-contextkeys.html

and that service's page gives the ARN of a resource of that type:

    namespace  arn:${Partition}:servicediscovery:${Region}:${Account}:namespace/${NamespaceId}

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_servicediscovery.html

This script copies, for each key whose row gives it as the ARN of a resource of another service the list names, the
row, the service's name and prefix, and the resource type with its ARN, each as it stands. A row naming ECS's own
resources ("the ARN of an Amazon ECS cluster") names no other service and is not copied; one naming a service whose
page this script does not read fails the run. Nothing in the output is written by hand; regen_request_condition_keys.py
reads it to give the key the ARN of the resource that service finds by what the request gives.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ecs_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ecs_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/"
PAGE = REFERENCE + "list_ecs.html"
INDEX = REFERENCE + "reference_policies_actions-resources-contextkeys.html"
# The page of each other service a key of PAGE names, all read before the file is built.
SERVICE_PAGES = (REFERENCE + "list_servicediscovery.html",)
GUIDE = "https://docs.aws.amazon.com/AmazonECS/latest/developerguide/"
# The developer guide's pages naming a key's member: ECS Exec's, by the AWS CLI flag turning it on, and Fargate
# ephemeral storage's customer managed keys', as the condition key.
EXEC = GUIDE + "ecs-exec.html"
STORAGE = GUIDE + "fargate-create-storage-key.html"
PAGES = (PAGE, INDEX, *SERVICE_PAGES, EXEC, STORAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ecs-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^ecs:[a-z][a-z-]*$")
# A row giving the key as the ARN of a resource, in words naming it.
ROW_RE = re.compile(r"^Filters access by the ARN of (?P<what>.+)$")
# Each service the reference lists, by its page, its name and its prefix.
SERVICE_RE = re.compile(r'<a href="\./(?P<page>list_[a-z0-9-]+\.html)">(?P<name>[^<(]+?) \((?P<prefix>[a-z0-9-]+)\)</a>')
# The prefix a service's page gives itself.
PREFIX_RE = re.compile(r'service prefix: <code class="code">(?P<prefix>[a-z0-9-]+)</code>')
# A resource type, as the first cell of a row of a page's table of resource types names it.
TYPE_RE = re.compile(r"^[a-z][A-Za-z0-9-]*$")
# A member a row names as botocore spells it, a word in lower camel case, each capital or run of capitals followed by
# lower case ("the enableECSManagedTags configuration"); a unit ("1 vCPU") is no member.
NAMED_RE = re.compile(r"\b[a-z]+(?:[A-Z]+[a-z][a-z0-9]*)+\b")
# The start of a sentence of a paragraph.
SENTENCE = r"(?:^|(?<=\. ))[A-Z][^.]*?"
# A guide's sentence naming a member as the condition key a request is checked with.
CONDITION_MEMBER_RE = re.compile(SENTENCE + r"\buse the condition key (?P<member>[a-z][A-Za-z0-9]*)\.")
# A guide's sentence naming the AWS CLI flag turning something on, with the commands taking it.
FLAG_RE = re.compile(SENTENCE + r"\bby specifying the --(?P<flag>[a-z][a-z-]*) flag when using one of the "
                     r"following AWS CLI commands: (?P<commands>[a-z-]+(?:, [a-z-]+)*,? or [a-z-]+)\.")
COMMANDS_SEPARATOR_RE = re.compile(r", (?:or )?| or ")
# A statement of a guide's example policy: its actions and the one ECS key its condition names.
POLICY_RE = re.compile(r'"Action": \[(?P<actions>[^\]]*)\] ?, "Resource": "[^"]*" ?, "Condition": \{ "[A-Za-z]+": \{ '
                       r'"(?P<key>ecs:[a-z-]+)"')


def policies(body: str, url: str) -> list[tuple[str, list[str]]]:
    """Each statement of the example policies of a page as text: the ECS key its condition names, and its actions
    without their prefix, each an ECS action."""
    found = []
    for statement in POLICY_RE.finditer(body):
        actions = re.findall(r'"([^"]+)"', statement.group("actions"))
        if not actions or any(not action.startswith("ecs:") for action in actions):
            raise ValueError(f"{url} gives {statement.group('key')} a policy of {actions}, not of ECS actions: its "
                             f"layout changed")
        found.append((statement.group("key"), sorted(action.split(":", 1)[1] for action in actions)))
    return found


def paragraphs(page: str) -> list[str]:
    """Each paragraph of a page as text, without the space a tag leaves before a comma or a period."""
    return [re.sub(r" ([,.])", r"\1", text(paragraph)) for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S)]


def named_rows(rows: list[tuple[str, str]]) -> list[dict]:
    """The key of each row of the Service Authorization Reference's table naming a member as botocore spells it, with
    that member; a row naming two is refused."""
    entries = []
    for key, row in rows:
        named = sorted(set(NAMED_RE.findall(row)))
        if len(named) > 1:
            raise ValueError(f"{PAGE} names {named} in {key}'s row, not one member: its wording changed")
        if named:
            entries.append({"key": key, "member": named[0], "row": row})
    return entries


def condition_member(page: str) -> dict:
    """The key of the example policies of the page on Fargate ephemeral storage's keys, read from the member the page
    names as the condition key, on the actions of its policies."""
    members = {found.group("member"): found.group(0) for paragraph in paragraphs(page)
               for found in CONDITION_MEMBER_RE.finditer(paragraph)}
    statements = policies(text(page), STORAGE)
    keys = {key for key, _ in statements}
    if len(members) != 1 or len(keys) != 1:
        raise ValueError(f"{STORAGE} names {sorted(members)} as the condition key, and its policies {sorted(keys)}, "
                         f"not one each: its layout changed")
    (member, sentence), = members.items()
    return {"key": keys.pop(), "member": member,
            "operations": sorted({action for _, actions in statements for action in actions}),
            "sentence": sentence, "page": STORAGE}


def flag_key(page: str) -> dict:
    """The key spelled as the AWS CLI flag the ECS Exec page turns ECS Exec on with, on the actions of the commands
    taking it, which the page's policy of the key must name."""
    # Imported here so that a module reading the pages alone needs no botocore, as the SES fetchers do.
    from botocore import xform_name

    flags = [found for paragraph in paragraphs(page) for found in FLAG_RE.finditer(paragraph)]
    if len(flags) != 1:
        raise ValueError(f"{EXEC} names {len(flags)} AWS CLI flags turning ECS Exec on, not one: its layout changed")
    found = flags[0]
    key = "ecs:" + found.group("flag")
    commands = sorted(COMMANDS_SEPARATOR_RE.split(found.group("commands")))
    statements = [actions for named, actions in policies(text(page), EXEC) if named == key]
    if not statements:
        raise ValueError(f"{EXEC} gives no policy of {key}, the key spelled as its flag: its layout changed")
    for actions in statements:
        if sorted(xform_name(action, "-") for action in actions) != commands:
            raise ValueError(f"{EXEC} gives {key} a policy of {actions}, not of the commands {commands} its flag is "
                             f"named on: its layout changed")
    return {"key": key, "flag": found.group("flag"), "operations": statements[0], "commands": commands,
            "sentence": found.group(0), "page": EXEC}


def build(fetch) -> dict:
    services = {found.group("name"): (found.group("prefix"), REFERENCE + found.group("page"))
                for found in SERVICE_RE.finditer(fetch(INDEX))}
    page = fetch(PAGE)
    own = PREFIX_RE.search(page)
    if not services or own is None:
        raise ValueError(f"{INDEX} lists no services, or {PAGE} gives itself no prefix: their layout changed")
    others = {name: found for name, found in services.items() if found[0] != own.group("prefix")}
    rows = key_rows(page, KEY_RE, PAGE)
    keys = [*named_rows(rows), condition_member(fetch(STORAGE)), flag_key(fetch(EXEC))]
    for key, row in rows:
        found = ROW_RE.match(row)
        if found is None:
            continue
        what = found.group("what")
        named = [name for name in others if what.startswith(name + " ")]
        if not named:
            continue
        service = max(named, key=len)
        prefix, url = others[service]
        if url not in SERVICE_PAGES:
            raise ValueError(f"{PAGE} gives {key} the ARN of a resource of {service}, whose page {url} this script "
                             f"does not read: add it to SERVICE_PAGES")
        other = fetch(url)
        given = PREFIX_RE.search(other)
        if given is None or given.group("prefix") != prefix:
            raise ValueError(f"{url} gives itself the prefix {given and given.group('prefix')}, not {prefix} as "
                             f"{INDEX} does: their layout changed")
        types = {name: arn for name, arn in key_rows(other, TYPE_RE, url) if arn.startswith("arn:")}
        rest = what[len(service) + 1:]
        typed = [name for name in types if rest == name or rest.startswith(name + " ")]
        if not typed:
            raise ValueError(f"{PAGE} gives {key} the ARN of {service}'s '{rest}', which starts with none of the "
                             f"resource types {url} gives: their layout changed")
        resource = max(typed, key=len)
        keys.append({"key": key, "service": service, "namespace": prefix, "type": resource,
                     "arn": types[resource], "row": row})
    if not any("namespace" in entry for entry in keys):
        raise ValueError(f"{PAGE} gives no key as the ARN of another service's resource: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each ECS key whose row of the Service Authorization Reference's table of condition keys names "
                    "its member as botocore spells it; the key of the developer guide's example policies on Fargate "
                    "ephemeral storage's keys, with the member the page names as the condition key; the key spelled "
                    "as the AWS CLI flag the ECS Exec page turns ECS Exec on with, with the commands taking it and "
                    "the actions of its policy; and each ECS key whose row gives it as the ARN of a resource of "
                    "another service the reference lists: that service's name and prefix as the list gives them, and "
                    "the resource type its page's table of resource types names with its ARN, each copied as it "
                    "stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str, index: str, *others: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source. `others` are the other services' pages
    and the guide's, in the order of PAGES."""
    read = dict(zip(PAGES, (page, index, *others)))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
