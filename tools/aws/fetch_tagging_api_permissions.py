#!/usr/bin/env python3
"""Vendor what the Resource Groups Tagging API reference says a TagResources or UntagResources caller needs beside the
operation's own permission into tools/aws/sources/tagging-api-permissions.json, a source of the IAM tables.

The Service Reference lists only `tag:TagResources` (or `tag:UntagResources`) for the two operations, and says the
`tag` namespace takes no resource ARN. The operations' pages say what else is checked, under "Minimum permissions":

    In addition to the tag:TagResources permission required by this operation, you must also have the tagging
    permission defined by the service that created the resource. For example, to tag an Amazon EC2 instance using the
    TagResources operation, you must have both of the following permissions: tag:TagResources, ec2:CreateTags

    In addition, some services might have specific requirements for tagging some types of resources. For example, to
    tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging permission.

    https://docs.aws.amazon.com/resourcegroupstagging/latest/APIReference/API_TagResources.html
    https://docs.aws.amazon.com/resourcegroupstagging/latest/APIReference/API_UntagResources.html

No word of a page gives an operation's side of the tagging API actions table: the authorized-actions generator reads it
from the member botocore's model gives the operation's request (`SIDE_OF`), and `load` takes it from that table. This
script copies, for each operation, the first sentence as it stands, the example's resource and the two permissions it
lists, and each "you must also have" sentence of the note with the resource it names and the action it adds. A resource
is named in the page's words, the vendor, the service and the type ("Amazon EC2 instance"), which give the IAM namespace
and resource type the generators key on from the Service Reference document of the namespace of the action the same
sentence names: the document must name the service so (`ServiceName`, "EC2"), and the type is the one of the action's
resource types the last word names, in any case. A page naming a resource otherwise, wording either sentence otherwise,
or giving an action of another service than its resource's is refused, so a reworded page fails rather than giving
permissions. The permission a page gives as the operation's own is one the Service Reference links the operation to
(`AuthorizedActions` of its `Operations`), in the document of that permission's namespace, and is refused otherwise.
Nothing in the output is written by hand. The authorized-actions generator reads the first sentence to give each
operation an action on each entry chosen by the entry's resource type (`perEntry`, `byResourceType`), and the tagging
API actions generator reads the rest: the example as a check of what it generates, and each note as an action the entry
of the type it names may not leave out.

Run from anywhere in the repo:
    python3 tools/aws/fetch_tagging_api_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_tagging_api_permissions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

API_PAGE = "https://docs.aws.amazon.com/resourcegroupstagging/latest/APIReference/API_{operation}.html"
# The operations whose pages are read.
OPERATIONS = ("TagResources", "UntagResources")
# The sides of the tagging API actions table, each by what the request of a write on that side carries, as
# `tagging_api_members` of the authorized-actions generator finds it in botocore's model: tags to add, or the keys of
# tags to remove.
SIDE_OF = {"tags": "tag", "tagKeys": "untag"}
SIDES = tuple(SIDE_OF.values())
SOURCES = tuple(API_PAGE.format(operation=operation) for operation in OPERATIONS)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/tagging-api-permissions.json"
AUTHORIZED_ACTIONS = REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json"
FIELDS = ("operations",)
# The Service Reference document of the namespace of an action a page names, which places the resource it names.
SERVICE = "https://servicereference.us-east-1.amazonaws.com/v1/{namespace}/{namespace}.json"

# A resource as the pages name it: the vendor, the service as the Service Reference names it, and the type.
RESOURCE_RE = re.compile(r"^(?:Amazon|AWS) (?P<service>\S+) (?P<type>[A-Za-z0-9-]+)$")
ACTION = r"[a-z0-9-]+:[A-Za-z0-9]+"
MINIMUM_RE = re.compile(rf"^In addition to the (?P<own>{ACTION}) permission required by this operation, you must "
                        rf"also have the [a-z ]+ permission defined by the service that created the resource\.$")
EXAMPLE_RE = re.compile(r"^For example, to (?:tag|remove the tags from) an? (?P<resource>[A-Za-z0-9 ]+?) using the "
                        r"(?P<operation>[A-Za-z]+) operation, you must have both of the following permissions:$")
NOTE_RE = re.compile(r"^In addition, some services might have specific requirements for (?:tagging|untagging) some "
                     r"types of resources\.$")
ALSO_RE = re.compile(rf"^For example, to (?:tag|untag) (?:an? )?(?P<resource>[A-Za-z0-9 ]+?), you must also have the "
                     rf"(?P<action>{ACTION}) permission\.$")
# The section the sentences are read from: "Minimum permissions" up to the request syntax.
SECTION_RE = re.compile(r"<b>\s*Minimum permissions\s*</b>(?P<body>.*?)<h2\b", re.S)
SENTENCE_END_RE = re.compile(r"(?<=[.:])\s+(?=[A-Z])")


def text(fragment: str) -> str:
    """A fragment of the page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def blocks(page: str, url: str) -> list[str]:
    """The text of each paragraph and list item of the page's minimum permissions, in order."""
    found = SECTION_RE.search(page)
    if found is None:
        raise ValueError(f"{url} has no Minimum permissions section: its layout changed")
    marked = re.sub(r"<(?:p|li|div)\b[^>]*>", "\0", found.group("body"))
    return [line for line in (text(raw) for raw in marked.split("\0")) if line]


def resource(words: str, action: str, document: dict, url: str) -> tuple[str, str]:
    """The namespace and resource type of a resource the page names in its words beside `action`: the action's
    namespace, whose Service Reference `document` names the service as the words do, and the one of the action's
    resource types their last word names, in any case."""
    namespace, name = action.split(":", 1)
    named = RESOURCE_RE.match(words)
    if named is None or named.group("service") != document.get("ServiceName"):
        raise ValueError(f"{url} names '{words}' beside {action}, which is no resource of the service the Service "
                         f"Reference names {namespace} for ({document.get('ServiceName')!r})")
    listed = next((each for each in document.get("Actions") or [] if each.get("Name") == name), None)
    types = [kind.get("Name") for kind in (listed or {}).get("Resources") or []
             if str(kind.get("Name")).lower() == named.group("type").lower()]
    if len(types) != 1:
        raise ValueError(f"{url} names '{words}' beside {action}, whose resource types in the Service Reference do not "
                         f"include one '{named.group('type')}'")
    return namespace, types[0]


def read_operation(operation: str, page: str, document_of) -> dict:
    """What the operation's page says it needs beside its own permission, each resource it names placed by the Service
    Reference document of its action's namespace, which `document_of` reads as JSON text by namespace."""
    url = API_PAGE.format(operation=operation)
    parsed = _parse_operation(operation, page)
    own, example, also = parsed["action"], parsed["example"], parsed["also"]
    if own not in authorized_actions(json.loads(document_of(own.split(":", 1)[0])), operation):
        raise ValueError(f"{url} gives {own} as {operation}'s own permission, which the Service Reference does not "
                         f"list among the actions {operation} is authorized by")

    def place(words: str, action: str) -> tuple[str, str]:
        return resource(words, action, json.loads(document_of(action.split(":", 1)[0])), url)

    namespace, kind = place(example["resource"], example["permissions"][1])
    return {"operation": operation, "action": own, "sentence": parsed["sentence"],
            "example": {"namespace": namespace, "type": kind, "permissions": example["permissions"],
                        "sentence": example["sentence"]},
            "also": [dict(zip(("namespace", "type"), place(each["resource"], each["action"])), action=each["action"],
                          sentence=each["sentence"]) for each in also]}


def authorized_actions(document: dict, operation: str) -> set[str]:
    """The actions the Service Reference `document` links the operation to (`AuthorizedActions`), as the
    authorized-actions generator reads them; none for an operation it does not list."""
    from regen_iam_authorized_actions import _authorized_actions
    return {f"{service}:{name}" for listed in document.get("Operations") or [] if listed.get("Name") == operation
            for service, name in _authorized_actions(document.get("Name"), listed)}


def _parse_operation(operation: str, page: str) -> dict:
    """The sentences of the operation's page, with the resources they name in its words and the actions they give."""
    url = API_PAGE.format(operation=operation)
    lines = blocks(page, url)
    sentences = [sentence for line in lines for sentence in SENTENCE_END_RE.split(line)]
    minimum = [found for found in map(MINIMUM_RE.match, sentences) if found]
    if len(minimum) != 1:
        raise ValueError(f"{url} no longer says in one sentence what {operation}'s own permission needs beside it: its "
                         f"wording changed")
    own = minimum[0].group("own")
    examples = [found for found in map(EXAMPLE_RE.match, sentences) if found]
    if len(examples) != 1 or examples[0].group("operation") != operation:
        raise ValueError(f"{url} no longer gives one example of the permissions {operation} needs: its wording changed")
    example = examples[0]
    at = next(index for index, line in enumerate(lines) if line.endswith(example.group(0)))
    following = lines[at + 1:at + 3]
    if len(following) != 2 or following[0] != own or not re.fullmatch(ACTION, following[1]):
        raise ValueError(f"{url} no longer lists {own} and one other action after its example: its layout changed")
    also = []
    notes = [index for index, sentence in enumerate(sentences) if NOTE_RE.match(sentence)]
    if len(notes) != 1:
        raise ValueError(f"{url} no longer has one note on the requirements of some types of resources: its wording "
                         f"changed")
    for sentence in sentences[notes[0] + 1:]:
        found = ALSO_RE.match(sentence)
        if found is None:
            if "you must also have" in sentence:
                raise ValueError(f"{url} says '{sentence}', in a wording this script does not read: its wording "
                                 f"changed")
            continue
        also.append({"resource": found.group("resource"), "action": found.group("action"), "sentence": sentence})
    if not also:
        raise ValueError(f"{url} no longer names any action a type of resource also needs: its wording changed")
    return {"action": own, "sentence": minimum[0].group(0),
            "example": {"resource": example.group("resource"), "permissions": following,
                        "sentence": example.group(0)},
            "also": also}


def own_namespace(permissions: dict) -> str:
    """The tagging API's own IAM namespace, the one of the action each page names as its operation's own, from the
    vendored file (`permissions`): the authorized-actions generator keys the operations' rows by it, and the tagging
    API actions generator gives it no entry."""
    found = {entry["action"].split(":", 1)[0] for entry in permissions["operations"]}
    if len(found) != 1:
        raise ValueError(f"the pages' operations have actions of their own in {sorted(found)}, not in one namespace")
    return found.pop()


def load(source: Path = OUTPUT, authorized: Path = AUTHORIZED_ACTIONS) -> dict:
    """The vendored file with the side of each operation (`side`), the one the operation's row of the authorized-actions
    table chooses an action on each entry from (`byResourceType`). An operation without such a row is refused."""
    permissions = json.loads(source.read_text(encoding="utf-8"))
    rows = json.loads(authorized.read_text(encoding="utf-8"))["perEntry"].get(own_namespace(permissions), {})
    sides = {operation: row["byResourceType"] for operation, needed in rows.items() for row in needed
             if "byResourceType" in row}
    missing = [entry["operation"] for entry in permissions["operations"] if entry["operation"] not in sides]
    if missing:
        raise ValueError(f"the authorized-actions table chooses no action by resource type for {missing}: run make "
                         f"iam-authorized-actions-sync")
    return {**permissions, "operations": [{**entry, "side": sides[entry["operation"]]}
                                          for entry in permissions["operations"]]}


def _namespaces(page: str, operation: str) -> set[str]:
    """The namespaces of the actions the operation's page names, its own among them."""
    parsed = _parse_operation(operation, page)
    return {action.split(":", 1)[0] for action in [*parsed["example"]["permissions"],
                                                   *(each["action"] for each in parsed["also"])]}


def read_all(fetch) -> dict[str, str]:
    """Each operation's API reference page, and the Service Reference document of each namespace an action they name is
    of, by URL."""
    pages = {url: fetch(url) for url in SOURCES}
    namespaces = sorted({namespace for operation in OPERATIONS
                         for namespace in _namespaces(pages[API_PAGE.format(operation=operation)], operation)})
    return {**pages, **{SERVICE.format(namespace=namespace): fetch(SERVICE.format(namespace=namespace))
                        for namespace in namespaces}}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each operation's sentence saying it also needs the owning service's tagging permission, its "
                    "example's resource and permissions, and each resource type its note says also needs another "
                    "action, copied as they stand.",
        },
        "operations": [read_operation(operation, fetch(API_PAGE.format(operation=operation)),
                                      lambda namespace: fetch(SERVICE.format(namespace=namespace)))
                       for operation in OPERATIONS],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """Each operation's API reference page and the Service Reference documents they lead to, by URL."""
    return (read_all(fetch),)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the Resource Groups Tagging API reference and the Service Reference",
                                "iam-authorized-actions-sync iam-tagging-api-actions-sync",
                                lambda built: f"{len(built['operations'])} operations")


if __name__ == "__main__":
    sys.exit(main())
