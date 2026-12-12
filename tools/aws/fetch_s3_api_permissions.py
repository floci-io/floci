#!/usr/bin/env python3
"""Vendor what the Amazon S3 API reference says a request or a response needs a permission for into
tools/aws/sources/s3-api-permissions.json, a source of the IAM tables.

The Service Reference lists the actions an operation is authorized by, such as s3:PutBucketOwnershipControls beside
s3:CreateBucket, without saying when each is needed, and botocore's model is not a source the generators read sentences
from. The operation's page in the API reference says it, of the request headers it lists under "the following
permissions are required ... when your CreateBucket request includes specific headers":

    S3 Object Ownership - If your CreateBucket request includes the x-amz-object-ownership header, then the
    s3:PutBucketOwnershipControls permission is required.

    https://docs.aws.amazon.com/AmazonS3/latest/API/API_CreateBucket.html

of a request element:

    x-amz-object-annotation-directive
    ... When set to COPY, you must have s3:GetObjectAnnotation permission on the source object and
    s3:PutObjectAnnotation permission on the destination.

and of a response element:

    x-amz-object-lock-mode
    ... This header is only returned if the requester has the s3:GetObjectRetention permission.

This script reads the Service Reference for the operations it lists as authorized by an action of the namespace beside
their own, keeps those the API reference's S3 operations page lists, and copies from each operation's page every
sentence of its request and response elements, and of its list of the permissions specific headers need, that names an
action of the namespace, with what it says: the element, header or words naming what the request sets, the values it
must have, the value a request not sending the element is taken to have where the element's description gives one
("If this header isn't specified, COPY is the default behavior."), and whether the action is needed on the source
object a copy reads rather than on its target. A sentence
naming an action in any wording the reference has not used is refused, so a reworded page fails rather than dropping a
check; those its wordings name and that need no permission beside the operation's own (the version choice, which
tools/aws/fetch_s3_required_actions.py copies from the user guide, and the operation's own action) are read and left
out. Nothing in the output is written by hand, and the generators read it against the Service Reference's authorized
actions and botocore's requests and responses.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_api_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_s3_api_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json"
OPERATIONS_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/API/API_Operations_Amazon_Simple_Storage_Service.html"
API_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/API/API_{operation}.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-api-permissions.json"
NAMESPACE = "s3"

ACTION = rf"{NAMESPACE}:[A-Z][A-Za-z]+"
HEADER = r"x-amz-[a-z0-9-]+"
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z]|s3:)")
# A request or response element of an operation's page: where it is, the member it is, and its description up to the
# next element.
ELEMENT_RE = re.compile(r'<dt id="AmazonS3-(?P<operation>[A-Za-z0-9]+)-(?P<side>request|response)-'
                        r'(?:(?:header|uri-querystring|uri-uri)-)?(?P<element>[A-Za-z0-9]+)">.*?</dt>\s*'
                        r'<dd>(?P<description>.*?)</dd>', re.S)
# The paragraph an operation's page opens its list of the permissions specific request headers need with.
HEADER_LIST_RE = re.compile(r"[Tt]he following permissions are required in (?:your policies|a policy) when your "
                            r"[A-Za-z]+ request includes specific headers")
PARAGRAPH_RE = re.compile(r"<p>(?P<paragraph>.*?)</p>", re.S)
ITEM_RE = re.compile(r'<li class="listitem">\s*<p>(?P<item>.*?)</p>', re.S)

# What a request element says it needs, and what each part of its wording names.
REQUEST_ELEMENT_RES = (
    # x-amz-object-annotation-directive (CopyObject)
    re.compile(rf"^When set to (?P<values>[A-Z]+), you must have (?P<source>{ACTION}) permission on the source object "
               rf"and (?P<action>{ACTION}) permission on the destination\.$"),
    # Tags (CreateBucket)
    re.compile(rf"^You must have the (?P<action>{ACTION}) permission to create a general purpose bucket with tags or "
               rf"the s3express:[A-Za-z]+ permission to create a directory bucket with tags\.$"),
)
# What a header list's item says a header needs, and what each part of its wording names.
HEADER_ITEM_RES = (
    # Access control lists (ACLs) (CreateBucket)
    re.compile(rf"^Access control lists \(ACLs\) - In your [A-Za-z]+ request, if you specify an access control list "
               rf"\((?P<when>[A-Z]+)\) and set it to (?P<values>[a-z-]+(?:, [a-z-]+)*), or if you explicitly specify "
               rf"any other custom ACLs, both {ACTION} and (?P<action>{ACTION}) permissions are required\.$"),
    # Object Lock (CreateBucket)
    re.compile(rf"^Object Lock - In your [A-Za-z]+ request, if you set (?P<header>{HEADER}) to (?P<values>[a-z]+), the "
               rf"(?P<actions>{ACTION}(?: and {ACTION})*) permissions are required\.$"),
    # S3 Object Ownership (CreateBucket)
    re.compile(rf"^S3 Object Ownership - If your [A-Za-z]+ request includes the (?P<header>{HEADER}) header, then the "
               rf"(?P<action>{ACTION}) permission is required\.$"),
    # s3:PutObjectAcl, s3:PutObjectTagging (PutObject)
    re.compile(rf"^{ACTION} - To successfully change the objects (?P<when>[A-Z]+) of your [A-Za-z]+ request, you must "
               rf"have the (?P<action>{ACTION})\.$"),
    re.compile(rf"^{ACTION} - To successfully set the (?P<when>[a-z-]+) with your [A-Za-z]+ request, you must have "
               rf"the (?P<action>{ACTION})\.$"),
)
# What a request element says a request not sending it is taken to set (CopyObject's AnnotationDirective).
DEFAULT_RE = re.compile(r"^If this header isn't specified, (?P<default>[A-Z][A-Za-z0-9-]*) is the default behavior\.$")
RESPONSE_ELEMENT_RE = re.compile(rf"^This header is only returned if the requester has the (?P<action>{ACTION}) "
                                 rf"permission\.$")
# Sentences naming an action that need no permission beside the operation's own, read so a reworded one is refused:
NOT_A_CONDITION_RES = (
    # the operation's own action, which every request of it needs;
    re.compile(rf"^{ACTION} - To successfully complete the [A-Za-z]+ request, you must always have the {ACTION} "
               rf"permission on a bucket to add an object to it\.$"),
    re.compile(rf"^{ACTION} - To delete an object from a bucket, you must always (?:have|specify) the {ACTION} "
               rf"permission\.$"),
    # the permission of another operation an item sends the reader to (CreateBucket's S3 Block Public Access item,
    # on DeletePublicAccessBlock);
    re.compile(rf"^To use this operation, you must have the {ACTION} permission\.$"),
    # the request that needs nothing more, set against the one that does, in the item before it;
    re.compile(rf"^In your [A-Za-z]+ request, if you set the ACL to private, or if you don't specify any ACLs, only the "
               rf"{ACTION} permission is required\.$"),
    # the version choice, which the user guide's Either rows give;
    re.compile(rf"^{ACTION} - To delete a specific version of an object from a versioning-enabled bucket, you must "
               rf"(?:have|specify) the {ACTION} permission\.$"),
    re.compile(rf"^(?:Note )?If you include a versionId in your request header, you must have the {ACTION} permission "
               rf"to access a specific version of an object\.$"),
    re.compile(rf"^If you request the current version of an object without a specific versionId in the request "
               rf"header, only the {ACTION} permission is required\.$"),
    re.compile(rf"^The {ACTION} permission is not required in this scenario\.$"),
    # and the bypass header's own permission. S3 asks for it only of a request overriding governance mode, which the
    # user guide's rows say ("Required if you want to delete an object that's protected by governance mode") and its
    # note on the console bears out: "By default, the Amazon S3 console includes the
    # x-amz-bypass-governance-retention:true header. If you try to delete objects protected by governance mode and
    # have the s3:BypassGovernanceRetention permission, the operation will succeed."
    re.compile(rf"^To use this header, you must have the {ACTION} permission\.$"),
)


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;:)])", "", re.sub(r"\( ", "(", collapsed))


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def listed(index: str) -> set[str]:
    """The operations the API reference's S3 operations page links to."""
    found = set(re.findall(r'href="\./API_([A-Za-z0-9]+)\.html"', body(index)))
    if not found:
        raise ValueError(f"{OPERATIONS_PAGE} links to no operation: its layout changed")
    return found


def operations(reference: dict, index: str) -> list[str]:
    """The operations the Service Reference lists as authorized by an action of the namespace beside their own and
    the API reference's S3 operations page documents."""
    documented = listed(index)
    found = []
    for operation in reference.get("Operations", []):
        actions = {f"{action['Service']}:{action['Name']}" for action in operation.get("AuthorizedActions") or []}
        if operation["Name"] in documented and any(action.startswith(NAMESPACE + ":")
                                                   and action != f"{NAMESPACE}:{operation['Name']}"
                                                   for action in actions):
            found.append(operation["Name"])
    return sorted(set(found))


def sentences(fragment: str) -> list[str]:
    """The sentences of a fragment of a page."""
    return [sentence for sentence in SENTENCE_RE.split(text(fragment)) if sentence]


def _refused(operation: str, where: str, sentence: str) -> ValueError:
    return ValueError(f"{API_PAGE.format(operation=operation)} says of {where} '{sentence}', which names an action in no "
                      f"wording it used: its wording changed")


def _names_an_action(sentence: str, actions: set[str]) -> bool:
    """Whether the sentence names one of the namespace's actions, not one of its condition keys
    (`s3:BucketTag`)."""
    return any(name in actions for name in re.findall(rf"\b{ACTION}\b", sentence))


def _not_a_condition(sentence: str) -> bool:
    return any(pattern.match(sentence) for pattern in NOT_A_CONDITION_RES)


def _permissions(matched: re.Match, member: str | None = None, default: str | None = None) -> list[dict]:
    """What a matched wording says is needed: each action, with the member, header or words naming what the request
    sets, the values it must have and the value a request not sending the member is taken to have (`default`, where
    the wording names values), and whether the action is needed on the source object a copy reads."""
    named = {"member": member} if member else {}
    groups = matched.groupdict()
    if groups.get("header"):
        named = {"header": groups["header"]}
    elif groups.get("when"):
        named = {"when": groups["when"]}
    values = {"values": groups["values"].split(", ")} if groups.get("values") else {}
    if values and default:
        values["default"] = default
    actions = re.findall(ACTION, groups["actions"]) if groups.get("actions") else [groups["action"]]
    found = [{"action": action, **named, **values} for action in actions]
    if groups.get("source"):
        found.insert(0, {"action": groups["source"], **named, **values, "source": True})
    return found


def read_page(operation: str, page: str, actions: set[str]) -> tuple[list[dict], list[dict]]:
    """What the operation's page says its requests need beside its own action, and what its responses return only
    with a permission. Each sentence of a request or response element, or of the list of the permissions specific
    headers need, that names one of the namespace's `actions` has to say it in a wording the reference has used."""
    content = body(page)
    required: list[dict] = []
    returned: list[dict] = []
    for element in ELEMENT_RE.finditer(content):
        if element.group("operation") != operation:
            raise ValueError(f"{API_PAGE.format(operation=operation)} lists the element {element.group('element')} of "
                             f"{element.group('operation')}: its layout changed")
        where = f"{element.group('side')} element {element.group('element')}"
        described = sentences(element.group("description"))
        default = next((m for m in map(DEFAULT_RE.match, described) if m), None)
        for sentence in described:
            if not _names_an_action(sentence, actions) or _not_a_condition(sentence):
                continue
            if element.group("side") == "response":
                matched = RESPONSE_ELEMENT_RE.match(sentence)
                if matched is None:
                    raise _refused(operation, where, sentence)
                returned.append({"operation": operation, "element": element.group("element"), "sentence": sentence,
                                 "action": matched.group("action")})
                continue
            matched = next((m for m in (pattern.match(sentence) for pattern in REQUEST_ELEMENT_RES) if m), None)
            if matched is None:
                raise _refused(operation, where, sentence)
            defaulted = default if default and matched.groupdict().get("values") else None
            required.append({"operation": operation, "sentence": sentence,
                             **({"defaultSentence": defaulted.group(0)} if defaulted else {}),
                             "permissions": _permissions(matched, element.group("element"),
                                                         defaulted.group("default") if defaulted else None)})
    for paragraph in PARAGRAPH_RE.finditer(content):
        # The list is the page's own operation's, whichever it names: DeleteObject's says "when your DeleteObjects
        # request includes specific headers".
        if not HEADER_LIST_RE.search(text(paragraph.group("paragraph"))):
            continue
        start = content.find("<ul", paragraph.end())
        items = _list_at(content, start) if start >= 0 else ""
        if not ITEM_RE.search(items):
            raise ValueError(f"{API_PAGE.format(operation=operation)} lists no item under the permissions specific "
                             f"headers need: its layout changed")
        for item in ITEM_RE.finditer(items):
            for sentence in sentences(item.group("item")):
                if not _names_an_action(sentence, actions) or _not_a_condition(sentence):
                    continue
                matched = next((m for m in (pattern.match(sentence) for pattern in HEADER_ITEM_RES) if m), None)
                if matched is None:
                    raise _refused(operation, "a header's permissions", sentence)
                required.append({"operation": operation, "sentence": sentence, "permissions": _permissions(matched)})
    return required, returned


def _list_at(content: str, start: int) -> str:
    """The list opening at `start`, up to the tag closing it, the lists inside it kept."""
    depth = 0
    for tag in re.finditer(r"<(/?)ul\b", content[start:]):
        depth += -1 if tag.group(1) else 1
        if depth == 0:
            return content[start:start + tag.end()]
    raise ValueError("a list of the permissions specific headers need is never closed: the page's layout changed")


def reference_actions(reference: dict) -> set[str]:
    """The namespace's actions the Service Reference lists."""
    found = {f"{NAMESPACE}:{action['Name']}" for action in reference.get("Actions", [])}
    if not found:
        raise ValueError(f"{REFERENCE} lists no action: its layout changed")
    return found


def build(reference: dict, index: str, pages: dict[str, str]) -> dict:
    named = operations(reference, index)
    actions = reference_actions(reference)
    required: list[dict] = []
    returned: list[dict] = []
    for operation in named:
        found = read_page(operation, pages[operation], actions)
        required += found[0]
        returned += found[1]
    return {
        "_source": {
            "pages": [REFERENCE, OPERATIONS_PAGE, *(API_PAGE.format(operation=operation) for operation in named)],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence the API reference page of an operation the Service Reference lists as authorized by "
                    "an action beside its own says a request needs an action beside its own in, with the element, "
                    "header or words naming what the request sets, the values it must have, the value a request not "
                    "sending the element is taken to have where the element says so (with that sentence), and whether "
                    "the action is needed on the source object a copy reads; and each response element it says is "
                    "returned only with a permission, with the sentence that says so and the action.",
        },
        "required": required,
        "returnedOnlyIf": returned,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[dict, str, dict[str, str]]:
    """The Service Reference, the operations page and the page of each operation `operations` keeps."""
    reference = json.loads(fetch(REFERENCE))
    index = fetch(OPERATIONS_PAGE)
    return reference, index, {operation: fetch(API_PAGE.format(operation=operation))
                              for operation in operations(reference, index)}


def stale(vendored: dict, reference: dict, index: str, pages: dict[str, str]) -> bool:
    """Whether the reference and the pages now give something other than the vendored file, its date aside."""
    built = build(reference, index, pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        reference, index, pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon S3 API reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, reference, index, pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon S3 API reference does: run "
                  f"tools/aws/fetch_s3_api_permissions.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon S3 API reference")
        return 0
    built = build(reference, index, pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['required'])} request sentences, "
          f"{len(built['returnedOnlyIf'])} response elements)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
