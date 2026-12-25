#!/usr/bin/env python3
"""Vendor what AWS's pages say about the types and actions the Service Reference alone does not decide for the tagging
API action table into tools/aws/sources/tagging-api-exceptions.json, a source of that table.

The tagging API action generator reads the types each tagging-only action is listed for from the Service Reference,
which does not say whether the action tags or untags them. For the services of these pages, the documentation says it,
and what else the reference leaves open, and this script copies the sentences that do, each as a record of one kind:

- `anyOf`: the actions that each tag (`side`: `tag`) or untag (`untag`) one type ("Adds or updates tags for the
  specified Kinesis data stream."), so a type with several candidates on a side is one a page decides;
- `notCandidate`: an action the reference lists for a type it does not tag, with the one that does, both of `side`
  ("Adds one or more tags to a signaling channel only. Note : To tag streams, use the TagStream API instead.");
- `candidate`: an action that tags or untags a type beside those of that side ("To use this operation, you must have
  permission to perform the s3:PutBucketTagging action.", of DeleteBucketTagging);
- `also`: an action a type needs on top of its candidates ("To update the tags for a resource, the user must have
  PATCH permissions for that resource.");
- `operation`: the operation that tags or untags the resources of a namespace that authorizes its operations by HTTP
  method ("Adds or updates a tag on a given resource.", of API Gateway's TagResource).

Each record is read from its page in markdown, as text with its links, emphasis and code marks dropped: the page's
title where it is the operation's own name, and each sentence matched by its pattern exactly once. The sentences give
everything a record says, and nothing is typed beside them: the groups of a pattern give the actions a sentence names
(`action`), the one it says to use instead (`instead`), the permission its operation needs (`permission`), the one a
type also needs (`also`), the resource it is about (`type`, as the page words it) and the verb that tags or untags it
(`verb`). The record's side is the one its verb gives (`VERB_SIDES`), its type the noun the page words it with, and its
kind the role of the sentence: one that says to use another action instead is a `notCandidate`, one that names the
permission its operation needs a `candidate`, one that names what a type also needs an `also`, one about a type an
`anyOf`, and one about no type the `operation` of the namespace. A sentence that gives no verb or type its kind needs
is refused, as is a page worded otherwise or naming an action in another way, so a reworded page fails rather than
changing what the table gives. A page that does not say them has no spec, so its type is checked for the `tag:`
permission alone, as it is without a record.

Run from anywhere in the repo:
    python3 tools/aws/fetch_tagging_api_exceptions.py           # rewrite the vendored file
    python3 tools/aws/fetch_tagging_api_exceptions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/tagging-api-exceptions.json"
# What --verify compares, the file's date aside.
FIELDS = ("exceptions",)
KINDS = ("anyOf", "notCandidate", "candidate", "also", "operation")

S3_API = "https://docs.aws.amazon.com/AmazonS3/latest/API/{0}.md"
LOGS_API = "https://docs.aws.amazon.com/AmazonCloudWatchLogs/latest/APIReference/{0}.md"
KINESIS_API = "https://docs.aws.amazon.com/kinesis/latest/APIReference/{0}.md"
EFS_API = "https://docs.aws.amazon.com/efs/latest/APIReference/{0}.md"
KVS_API = "https://docs.aws.amazon.com/kinesisvideostreams/latest/APIReference/{0}.md"
APIGATEWAY_API = "https://docs.aws.amazon.com/apigateway/latest/api/{0}.md"
APIGATEWAY_GUIDE = "https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-tagging-iam-policy.md"
OPERATION = r"[A-Z][A-Za-z]+"
ACTION = r"[a-z0-9-]+:[A-Za-z]+"

# The sides each verb a page's sentence says of a resource's tags gives: what it does to them, an update being either.
VERB_SIDES = {"adds": ["tag"], "assign": ["tag"], "create": ["tag"], "creates": ["tag"], "sets": ["tag"],
              "update": ["tag", "untag"], "remove": ["untag"], "removes": ["untag"], "deletes": ["untag"]}
# The type a page's word for the resource its sentence is about gives where the word names no type: any resource.
GENERIC_TYPES = {"resource": "*"}
# What Kinesis Data Streams' TagResource and UntagResource each say they tag.
KINESIS_RESOURCE = r"The Kinesis resource can be a data (?P<type>stream), a queue, or an enhanced fan-out consumer\."
# The permission S3's TagResource and UntagResource each say a bucket needs.
S3_CONTROL_PERMISSION = (rf"For general purpose (?P<type>bucket)s, access points for general purpose buckets, Storage "
                         rf"Lens groups, and S3 Access Grants, you must have the (?P<action>{ACTION}) permission to "
                         rf"use this operation\.")

# Each record: its page, its namespace, and the pattern of each sentence it copies. `own` reads the page's title as an
# operation of the namespace, and a pattern's groups give what the sentence says (the module's text): the verb, the
# type and the actions that make the record's side, type, kind and actions.
SPECS: tuple[dict, ...] = (
    {"url": S3_API.format("API_PutBucketTagging"), "namespace": "s3", "own": True,
     "patterns": [r"(?P<verb>Sets) the tags for a general purpose (?P<type>bucket) if attribute based access control "
                  r"\(ABAC\) is not enabled for the bucket\.",
                  r"When you enable ABAC for a general purpose bucket, you can no longer use this operation for that "
                  r"bucket and must use the TagResource or UntagResource operations instead\."]},
    {"url": S3_API.format("API_control_TagResource"), "namespace": "s3",
     "patterns": [r"(?P<verb>Creates) a new user-defined tag or updates an existing tag\.", S3_CONTROL_PERMISSION]},
    {"url": S3_API.format("API_control_UntagResource"), "namespace": "s3",
     "patterns": [r"This operation (?P<verb>removes) the specified user-defined tags from an S3 resource\.",
                  S3_CONTROL_PERMISSION]},
    {"url": LOGS_API.format("API_CreateLogGroup"), "namespace": "logs",
     "patterns": [rf"To (?P<verb>assign) tags when you create a (?P<type>log group), you must have either the "
                  rf"(?P<action>{ACTION}) or (?P<action2>{ACTION}) permission\."]},
    {"url": LOGS_API.format("API_UntagLogGroup"), "namespace": "logs", "own": True,
     "patterns": [r"(?P<verb>Removes) the specified tags from the specified (?P<type>log group)\.",
                  rf"The UntagLogGroup operation is on the path to deprecation\. We recommend that you use "
                  rf"(?P<action>{OPERATION}) instead\."]},
    {"url": KINESIS_API.format("API_TagResource"), "namespace": "kinesis", "own": True,
     "patterns": [r"(?P<verb>Adds) or updates tags for the specified Kinesis resource\.", KINESIS_RESOURCE]},
    {"url": KINESIS_API.format("API_UntagResource"), "namespace": "kinesis", "own": True,
     "patterns": [r"(?P<verb>Removes) tags from the specified Kinesis resource\.", KINESIS_RESOURCE]},
    {"url": KINESIS_API.format("API_AddTagsToStream"), "namespace": "kinesis", "own": True,
     "patterns": [r"(?P<verb>Adds) or updates tags for the specified Kinesis data (?P<type>stream)\."]},
    {"url": KINESIS_API.format("API_RemoveTagsFromStream"), "namespace": "kinesis", "own": True,
     "patterns": [r"(?P<verb>Removes) tags from the specified Kinesis data (?P<type>stream)\."]},
    {"url": EFS_API.format("API_CreateTags"), "namespace": "elasticfilesystem", "own": True,
     "patterns": [rf"DEPRECATED - CreateTags is deprecated and not maintained\. To (?P<verb>create) tags for EFS "
                  rf"resources, use the (?P<action>{OPERATION}) API action\.",
                  r"(?P<verb>Creates) or overwrites tags associated with a (?P<type>file system)\."]},
    {"url": EFS_API.format("API_DeleteTags"), "namespace": "elasticfilesystem", "own": True,
     "patterns": [rf"DEPRECATED - DeleteTags is deprecated and not maintained\. To (?P<verb>remove) tags from EFS "
                  rf"resources, use the (?P<action>{OPERATION}) API action\.",
                  r"(?P<verb>Deletes) the specified tags from a (?P<type>file system)\."]},
    {"url": KVS_API.format("API_TagResource"), "namespace": "kinesisvideo", "own": True,
     "patterns": [rf"(?P<verb>Adds) one or more tags to a signaling channel only\. Note : To tag (?P<type>stream)s, "
                  rf"use the (?P<instead>{OPERATION}) API instead\."]},
    {"url": KVS_API.format("API_UntagResource"), "namespace": "kinesisvideo", "own": True,
     "patterns": [rf"(?P<verb>Removes) one or more tags from a signaling channel only\. Note : To remove tags from "
                  rf"(?P<type>stream)s, use the (?P<instead>{OPERATION}) API instead\."]},
    {"url": S3_API.format("API_DeleteBucketTagging"), "namespace": "s3", "own": True,
     "patterns": [r"(?P<verb>Deletes) tags from the general purpose (?P<type>bucket) if attribute based access "
                  r"control \(ABAC\) is not enabled for the bucket\.",
                  rf"To use this operation, you must have permission to perform the (?P<permission>{ACTION}) "
                  rf"action\."]},
    {"url": APIGATEWAY_GUIDE, "namespace": "apigateway",
     "patterns": [r"To (?P<verb>update) the tags for a (?P<type>resource), the user must have (?P<also>[A-Z]+) "
                  r"permissions for that resource\."]},
    {"url": APIGATEWAY_API.format("API_TagResource"), "namespace": "apigateway", "own": True,
     "patterns": [r"(?P<verb>Adds) or updates a tag on a given resource\."]},
    {"url": APIGATEWAY_API.format("API_UntagResource"), "namespace": "apigateway", "own": True,
     "patterns": [r"(?P<verb>Removes) a tag from a given resource\."]},
)
SOURCES = tuple(dict.fromkeys(spec["url"] for spec in SPECS))

TITLE_RE = re.compile(r"\A\s*# (?P<title>[^\n]+)\n")
LINK_RE = re.compile(r"\[([^\]]*)\]\([^)\s]*\)")
ITALIC_RE = re.compile(r"(?<![\w*])\*(?=\S)([^*\n]+?)\*(?![\w*])")


def plain(markdown: str) -> str:
    """A page as text: each link its text, its emphasis and code marks dropped, spaces collapsed within each line."""
    text = ITALIC_RE.sub(r"\1", LINK_RE.sub(r"\1", markdown).replace("**", "").replace("`", ""))
    return "\n".join(re.sub(r"\s+", " ", line).strip() for line in text.splitlines())


def _qualified(value: str, namespace: str) -> str:
    return value if ":" in value else f"{namespace}:{value}"


def _words(named: list[tuple[str, str]], role: str) -> list[str]:
    """What the groups of a role matched, `action` and `action2` being of the role `action`."""
    return [value for group, value in named if group.rstrip("0123456789") == role]


def _type_of(word: str) -> str:
    """The type a page's word names: the word with its spaces hyphenated, as the types of a service are, or any type
    for a word that names none."""
    return GENERIC_TYPES.get(word.lower(), word.lower().replace(" ", "-"))


def _kind_of(named: list[tuple[str, str]], types: set[str]) -> str:
    if _words(named, "instead"):
        return "notCandidate"
    if _words(named, "permission"):
        return "candidate"
    if _words(named, "also"):
        return "also"
    return "anyOf" if types else "operation"


def read(spec: dict, page: str) -> dict:
    """The record a spec gives, read from its page."""
    url, namespace = spec["url"], spec["namespace"]
    lines = plain(page).splitlines()
    own = None
    if spec.get("own"):
        title = TITLE_RE.match(page)
        if title is None or not re.fullmatch(OPERATION, title.group("title").strip()):
            raise ValueError(f"{url} is no longer titled with its operation's name: its layout changed")
        own = title.group("title").strip()
    sentences, named = [], []
    for pattern in spec["patterns"]:
        # A sentence is matched wherever it starts and ends on a line.
        matched = [found for line in lines for found in re.finditer(rf"(?:^|(?<=[.:] )){pattern}(?= |$)", line)]
        if len(matched) != 1:
            raise ValueError(f"{url} says {len(matched)} times, not once, what '{pattern[:60]}...' reads: its wording "
                             f"changed")
        sentences.append(matched[0].group(0))
        named += [(group, value) for group, value in matched[0].groupdict().items() if value]
    verbs = _words(named, "verb")
    sides = {tuple(VERB_SIDES.get(verb.lower(), [])) for verb in verbs}
    if len(sides) != 1 or () in sides:
        raise ValueError(f"{url} gives no one side by the verbs {verbs}, which {sorted(VERB_SIDES)} give a side")
    types = {_type_of(word) for word in _words(named, "type")}
    if len(types) > 1:
        raise ValueError(f"{url} names several types ({sorted(types)}), so which one it is about is not known")
    kind = _kind_of(named, types)
    if kind != "operation" and not types:
        raise ValueError(f"{url} names no type for its {kind} record")
    side = list(next(iter(sides)))
    if kind != "also" and len(side) != 1:
        raise ValueError(f"{url} gives its {kind} record both sides by the verbs {verbs}")
    if kind in ("notCandidate", "candidate", "operation") and own is None:
        raise ValueError(f"{url} gives its {kind} record no operation of its own: its spec reads no title")
    record: dict = {"kind": kind, "namespace": namespace}
    if types:
        record["type"] = next(iter(types))
    record["sides" if kind == "also" else "side"] = side if kind == "also" else side[0]
    if kind == "anyOf":
        record["actions"] = ([_qualified(own, namespace)] if own else []) + [
            _qualified(value, namespace) for value in _words(named, "action")]
    elif kind == "notCandidate":
        record["action"] = _qualified(own, namespace)
        record["instead"] = _qualified(_words(named, "instead")[0], namespace)
    elif kind == "operation":
        record["operation"] = own
    else:
        record["action"] = _qualified(_words(named, "permission" if kind == "candidate" else "also")[0], namespace)
        if own:
            record["operation"] = own
    record.update({"url": url, "sentences": sentences})
    return record


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of AWS's documentation the tagging API action table reads beside the Service "
                    "Reference, as a record of what it says of a type, an action or an operation, copied as it "
                    "stands.",
        },
        "exceptions": [read(spec, fetch(spec["url"])) for spec in SPECS],
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "AWS's documentation pages", "iam-tagging-api-actions-sync",
                                lambda built: f"{len(built['exceptions'])} records")


if __name__ == "__main__":
    sys.exit(main())
