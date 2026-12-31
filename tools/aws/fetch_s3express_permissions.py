#!/usr/bin/env python3
"""Vendor what the Amazon S3 User Guide and API reference say each directory bucket operation is authorized by into
tools/aws/sources/s3express-permissions.json, a source of the IAM tables.

The Service Reference publishes S3 Express One Zone's actions under the `s3express` namespace but lists no operation for
them: its `s3express` document has no `Operations` section. The user guide's page on authenticating and authorizing
requests to directory buckets gives the operations in a table:

    The following table lists authentication and authorization information for directory bucket API operations. For
    each API operation, the table shows the API operation name, IAM policy action, endpoint type (Regional or Zonal),
    and authorization mechanism (IAM or session-based).

    API                                  Endpoint type   IAM action                          Cross-account access
    DeleteBucketInventoryConfiguration   Regional        s3express:PutInventoryConfiguration No
    PutObject                            Zonal           s3express:CreateSession             Yes

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-express-authenticating-authorizing.html

and the API reference's page of each operation says it too, of operations the table leaves out:

    Directory bucket permissions - To grant access to this API operation, you must have the
    s3express:PutEncryptionConfiguration permission in an IAM identity-based policy instead of a bucket policy.

    https://docs.aws.amazon.com/AmazonS3/latest/API/API_DeleteBucketEncryption.html

This script copies every row of the table, and every sentence of the page of every operation the API reference's
Amazon S3 and Amazon S3 Control operations pages link to that names an `s3express` action the Service Reference
publishes, with the operation, the client whose operations page links to it, the action and the sentence. A copy's
sentences say which of its buckets the action is needed on ("If the source object that you want to copy is in a
directory bucket, you must have the s3express:CreateSession permission in the Action element of a policy to read the
object"), and a request element's sentence the element it is needed for ("the s3express:TagResource permission to
create a directory bucket with tags", CreateBucket's Tags). A sentence naming an action in any wording the pages have
not used is refused, so a reworded page fails rather than dropping a check; one naming only the action of its own
operation's name (the CreateSession page's) is read and left out. A row the pages say another action of is refused.

It also copies, for each action the Service Reference publishes that neither the table nor a page pairs with an
operation, the clients whose operations page links to an operation of its name (`namesakes`): the access point
operations, which the user guide says "are S3 API operations that operate on the accesspoint resource type. For
example, CreateAccessPoint, DeleteAccessPoint, and GetAccessPointPolicy", and whose pages name no action. The guide's
page on authorizing directory bucket operations with IAM says an action is the operation of its name, with the sentence
copied (`sameName`), and without it no action is paired by name:

    When you use an action in a policy, you usually allow or deny access to the API operation with the same name.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-express-security-iam.html

And it copies what the guide's pages on tagging directory buckets and their access points say a policy must include to
allow tagging during an operation (`tagOnCreate`), as `fetch_s3_access_points.py` copies the access points page's for
S3, each sentence with its operation and actions; a page saying none, or naming an action the Service Reference does
not publish, fails the run:

    To allow tagging during the CreateAccessPoint API operation, you must create a policy that includes both the
    s3express:TagResource and s3express:CreateAccessPoint actions.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-db-tagging.html

Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3express_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_s3express_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import json
import re
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import vendored_sources
from fetch_s3_access_points import TAG_ON_CREATE_RE, paragraphs, sentences
from fetch_s3_api_permissions import ELEMENT_RE, PARAGRAPH_RE, body, fetch_url, text

REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/s3express/s3express.json"
GUIDE_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-express-authenticating-authorizing.html"
IAM_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-express-security-iam.html"
# The guide's pages on tagging directory buckets and their access points.
TAGGING_PAGES = ("https://docs.aws.amazon.com/AmazonS3/latest/userguide/directory-buckets-tagging.html",
                 "https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-db-tagging.html")
SAME_NAME = ("When you use an action in a policy, you usually allow or deny access to the API operation with the same "
             "name.")
API_ROOT = "https://docs.aws.amazon.com/AmazonS3/latest/API/"
# The API reference's operations page of each client whose operations a directory bucket's requests are.
INDEXES = {
    "s3": API_ROOT + "API_Operations_Amazon_Simple_Storage_Service.html",
    "s3control": API_ROOT + "API_Operations_AWS_S3_Control.html",
}
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3express-permissions.json"
NAMESPACE = "s3express"
FETCH_WORKERS = 6
FIELDS = ("table", "permissions", "sameName", "namesakes", "tagOnCreate")
# The tables read from the file, each generator reading it through `fetch_references` and request condition keys
# through the request resource table, in the order they are synced.
SYNC = ("iam-authorized-actions-sync iam-passed-roles-sync iam-passed-network-connectors-sync iam-tag-on-create-sync "
        "iam-request-resources-sync request-condition-keys-sync")

ACTION = rf"{NAMESPACE}:[A-Z][A-Za-z]+"
NAMED_RE = re.compile(rf"\b{ACTION}\b")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
# The table of the guide's page, its header row naming the columns read.
TABLE_RE = re.compile(r"<table[^>]*>(?P<table>.*?)</table>", re.S)
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<t[hd][^>]*>(?P<cell>.*?)</t[hd]>", re.S)
COLUMNS = ["API", "Endpoint type", "IAM action", "Cross-account access"]
ENDPOINTS = ("Regional", "Zonal")
CROSS_ACCOUNT = {"Yes": True, "No": False}
# The link of an operations page to an operation's page, the name after the client's prefix.
LINK_RE = re.compile(r'href="\./API_(?P<page>[A-Za-z0-9_]+)\.html"')
PAGE_PREFIXES = {"s3": "", "s3control": "control_"}

# What an operation's page says it is authorized by.
REQUIRED_RES = (
    # GetObject, PutObject and the other Zonal operations, RenameObject, CreateSession
    re.compile(rf"^Specifically, you grant (?:the )?(?P<action>{ACTION}) permission to "
               rf"(?:the directory bucket|a bucket) in a bucket policy or an IAM identity-based policy\.$"),
    # CreateBucket, the bucket policy, encryption, inventory, lifecycle and metrics operations
    re.compile(rf"^Directory bucket permissions - (?:To grant access to this API operation, )?[Yy]ou must have the "
               rf"(?P<action>{ACTION}) permission in an IAM identity-based policy (?:instead of a bucket policy|to use "
               rf"this operation)\.$"),
    # HeadBucket
    re.compile(rf"^Directory bucket permissions - You must have the (?P<action>{ACTION}) permission in the Action "
               rf"element of a policy\.$"),
    # ListDirectoryBuckets
    re.compile(rf"^You must have the (?P<action>{ACTION}) permission in an IAM identity-based policy instead of a "
               rf"bucket policy\.$"),
    # S3 Control's access point scope operations and ListAccessPointsForDirectoryBuckets
    re.compile(rf"^To use this operation, you must have the permission to perform the (?P<action>{ACTION}) action\.$"),
    # S3 Control's tagging operations
    re.compile(rf"^For directory buckets, you must have the (?P<action>{ACTION}) permission to use this operation\.$"),
)
# What a copy's page says each of its buckets needs.
COPY_RES = (
    ("source", re.compile(rf"^If the source object that you want to copy is in a directory bucket, you must have the "
                          rf"(?P<action>{ACTION}) permission in the Action element of a policy to read the object\.$")),
    ("target", re.compile(rf"^If the copy destination is a directory bucket, you must have the (?P<action>{ACTION}) "
                          rf"permission in the Action element of a policy to write the object to the destination\.$")),
)
# What a request element says a directory bucket's request setting it needs (CreateBucket's Tags).
ELEMENT_RES = (
    re.compile(rf"^You must have the s3:[A-Z][A-Za-z]+ permission to create a general purpose bucket with tags or the "
               rf"(?P<action>{ACTION}) permission to create a directory bucket with tags\.$"),
)


def actions(reference: dict) -> set[str]:
    """The actions the Service Reference publishes for the namespace."""
    found = {f"{NAMESPACE}:{action['Name']}" for action in reference.get("Actions") or []}
    if not found:
        raise ValueError(f"{REFERENCE} lists no action")
    return found


def condition_keys(reference: dict) -> set[str]:
    """The condition keys the Service Reference publishes for the namespace, a templated one by the name before its
    `/`: a page naming one names no action."""
    return {key["Name"].split("/", 1)[0] for key in reference.get("ConditionKeys") or []
            if key["Name"].startswith(f"{NAMESPACE}:")}


def read_table(guide: str, published: set[str]) -> list[dict]:
    """Every row of the guide page's table of directory bucket operations, in its order."""
    tables = [match.group("table") for match in TABLE_RE.finditer(body(guide))
              if [text(cell) for cell in CELL_RE.findall(ROW_RE.search(match.group("table")).group("row"))] == COLUMNS]
    if len(tables) != 1:
        raise ValueError(f"{GUIDE_PAGE} has {len(tables)} tables headed {COLUMNS}, not one: its layout changed")
    rows = []
    for row in ROW_RE.findall(tables[0])[1:]:
        cells = [text(cell) for cell in CELL_RE.findall(row)]
        if (len(cells) != len(COLUMNS) or not re.fullmatch(r"[A-Z][A-Za-z0-9]+", cells[0])
                or cells[1] not in ENDPOINTS or cells[2] not in published or cells[3] not in CROSS_ACCOUNT):
            raise ValueError(f"{GUIDE_PAGE} has a row the table's columns do not read: {cells}")
        rows.append({"operation": cells[0], "endpoint": cells[1], "action": cells[2],
                     "crossAccount": CROSS_ACCOUNT[cells[3]]})
    if not rows:
        raise ValueError(f"{GUIDE_PAGE}'s table has no row")
    return rows


def listed(index: str, client: str) -> list[str]:
    """The operations a client's operations page links to, in its order."""
    prefix = PAGE_PREFIXES[client]
    found = [page[len(prefix):] for page in dict.fromkeys(LINK_RE.findall(body(index)))
             if page.startswith(prefix) and re.fullmatch(r"[A-Z][A-Za-z0-9]+", page[len(prefix):])]
    if not found:
        raise ValueError(f"{INDEXES[client]} links to no operation: its layout changed")
    return found


def page_url(client: str, operation: str) -> str:
    return f"{API_ROOT}API_{PAGE_PREFIXES[client]}{operation}.html"


def _element_at(page: str, position: int) -> str | None:
    """The request element whose description holds `position` on the page, if any."""
    for match in ELEMENT_RE.finditer(page):
        if match.group("side") == "request" and match.start("description") <= position < match.end("description"):
            return match.group("element")
    return None


def read_page(client: str, operation: str, page: str, published: set[str], keys: set[str]) -> list[dict]:
    """Each sentence of an operation's page naming an action, read: what it says the operation is authorized by, the
    bucket of a copy it is needed on, or the request element it is needed for. One naming only the action of the
    operation's own name is left out; one naming an action the Service Reference does not publish, or in any other
    wording, is refused. A condition key it publishes (`keys`) is no action."""
    content = body(page)
    found = []
    for paragraph in PARAGRAPH_RE.finditer(content):
        for sentence in SENTENCE_RE.split(text(paragraph.group("paragraph"))):
            named = set(NAMED_RE.findall(sentence)) - keys
            if named - published:
                raise ValueError(f"{page_url(client, operation)} names {sorted(named - published)}, which {REFERENCE} "
                                 f"does not publish: {sentence}")
            if not named:
                continue
            entry = {"operation": operation, "client": client}
            required = next((match for each in REQUIRED_RES if (match := each.fullmatch(sentence))), None)
            copied = next(((bucket, match) for bucket, each in COPY_RES if (match := each.fullmatch(sentence))), None)
            element = next((match for each in ELEMENT_RES if (match := each.fullmatch(sentence))), None)
            if required:
                entry["action"] = required["action"]
            elif copied:
                entry.update({"action": copied[1]["action"], "copy": copied[0]})
            elif element and _element_at(content, paragraph.start()):
                entry.update({"action": element["action"], "element": _element_at(content, paragraph.start())})
            elif named == {f"{NAMESPACE}:{operation}"}:
                continue
            else:
                raise ValueError(f"{page_url(client, operation)} names {sorted(named)} in a sentence no wording "
                                 f"reads: {sentence}")
            found.append({**entry, "says": sentence})
    return found


def namesakes(published: set[str], paired: set[str], indexes: dict[str, list[str]]) -> dict[str, list[str]]:
    """For each published action neither the table nor a page pairs with an operation, the clients whose operations page
    links to an operation of its name."""
    return {action: [client for client, operations in sorted(indexes.items())
                     if action.split(":", 1)[1] in operations]
            for action in sorted(published - paired)}


def same_name(page: str) -> str:
    """The IAM page's sentence saying an action is the operation of its name."""
    found = [sentence for paragraph in PARAGRAPH_RE.finditer(body(page))
             for sentence in SENTENCE_RE.split(text(paragraph.group("paragraph"))) if sentence == SAME_NAME]
    if len(found) != 1:
        raise ValueError(f"{IAM_PAGE} no longer says once: {SAME_NAME}")
    return found[0]


def tag_on_create(url: str, page: str, published: set[str]) -> list[dict]:
    """What a tagging page says a policy must include to allow tagging during an operation, each sentence with its
    operation and actions."""
    found = [{"page": url, "sentence": sentence, "operation": said.group("operation"),
              "actions": [said.group("first"), said.group("second")]}
             for paragraph in paragraphs(page) for sentence in sentences(paragraph)
             if (said := TAG_ON_CREATE_RE.match(sentence)) is not None]
    if not found or any(action not in published for row in found for action in row["actions"]):
        raise ValueError(f"{url} says nothing of tagging during an operation, or names an action {REFERENCE} does not "
                         f"publish: its layout changed")
    return found


def build(get: Callable[[str], str]) -> dict:
    """The vendored file, from the pages `get` gives by URL (`read_all`)."""
    reference = json.loads(get(REFERENCE))
    published, keys = actions(reference), condition_keys(reference)
    table = read_table(get(GUIDE_PAGE), published)
    listings = {client: listed(get(index), client) for client, index in INDEXES.items()}
    permissions = [entry for client, operations in listings.items() for operation in operations
                   for entry in read_page(client, operation, get(page_url(client, operation)), published, keys)]
    said: dict[str, set[str]] = {}
    for entry in permissions:
        if "copy" not in entry and "element" not in entry:
            said.setdefault(entry["operation"], set()).add(entry["action"])
    for row in table:
        if row["operation"] not in {operation for operations in listings.values() for operation in operations}:
            raise ValueError(f"{GUIDE_PAGE} lists {row['operation']}, which no operations page links to")
        if said.get(row["operation"], {row["action"]}) != {row["action"]}:
            raise ValueError(f"{GUIDE_PAGE} gives {row['operation']} {row['action']}, its page "
                             f"{sorted(said[row['operation']])}")
    paired = {row["action"] for row in table} | {entry["action"] for entry in permissions}
    sentence = same_name(get(IAM_PAGE))
    tagging = [row for url in TAGGING_PAGES for row in tag_on_create(url, get(url), published)]
    return {
        "_source": {
            "pages": [REFERENCE, GUIDE_PAGE, IAM_PAGE, *TAGGING_PAGES, *INDEXES.values(),
                      "and the page of each operation they link to"],
            "fetcher": Path(__file__).resolve().relative_to(REPO_ROOT).as_posix(),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each row of the user guide's table of directory bucket operations, with its endpoint type, IAM "
                    "action and cross-account access; each sentence of the page of each operation the API reference's "
                    "Amazon S3 and Amazon S3 Control operations pages link to that names an s3express action, with the "
                    "operation, the client whose operations page links to it, the action, the bucket of a copy it is "
                    "needed on or the request element it is needed for, and the sentence; and the IAM page's sentence "
                    "saying an action is the operation of its name, with, for each action the Service Reference "
                    "publishes that neither pairs with an operation, the clients whose operations page links to an "
                    "operation of its name; and the tagging pages' sentences on what a policy must include to allow "
                    "tagging during an operation, with the operation and the actions.",
        },
        "table": table,
        "permissions": permissions,
        "sameName": sentence,
        "namesakes": namesakes(published, paired, listings),
        "tagOnCreate": tagging,
    }


def read_all(fetch: Callable[[str], str]) -> dict[str, str]:
    """The Service Reference, the guide's page, each client's operations page and the page of each operation it links
    to, by URL."""
    read = {url: fetch(url) for url in (REFERENCE, GUIDE_PAGE, IAM_PAGE, *TAGGING_PAGES, *INDEXES.values())}
    wanted = [page_url(client, operation) for client, index in INDEXES.items()
              for operation in listed(read[index], client)]
    with ThreadPoolExecutor(max_workers=FETCH_WORKERS) as pool:
        read.update(zip(wanted, pool.map(fetch, wanted)))
    return read


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[dict[str, str]]:
    """The pages as they stand, for a generator verifying the vendored file (`stale`)."""
    return (read_all(fetch),)


def stale(vendored: dict, read: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def read_pages(fetch: Callable[[str], str] = fetch_url) -> dict[str, str]:
    """The pages as they stand, for regen_iam_tag_on_create.py verifying the tagging rows (`problems`)."""
    return read_all(fetch)


def problems(read: dict[str, str]) -> list[str]:
    """Where the vendored file no longer says what the pages, as read, do."""
    if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), read):
        return [f"{OUTPUT.relative_to(REPO_ROOT)} no longer says what the S3 user guide and API reference do: run "
                f"tools/aws/fetch_s3express_permissions.py and then make {SYNC}"]
    return []


def counted(document: dict) -> str:
    return (f"{len(document['table'])} rows, {len(document['permissions'])} sentences, "
            f"{len(document['namesakes'])} actions by name")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the S3 user guide and API reference", SYNC, counted)


if __name__ == "__main__":
    sys.exit(main())
