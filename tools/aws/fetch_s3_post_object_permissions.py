#!/usr/bin/env python3
"""Vendor the access a browser POST upload needs, and the policy actions each ACL permission maps to, into
tools/aws/sources/s3-post-object-permissions.json, a source of the IAM tables.

A POST Object carries its credential in the form body rather than in a header, so no operation of the Service
Reference or of botocore names the action it is checked as. The Amazon S3 developer guide's POST Object page says the
access it needs, as an ACL permission: "To add an object to a bucket, you must have WRITE access on the bucket." The
Amazon S3 user guide's ACL overview maps each ACL permission to the access policy permissions it corresponds to, on a
bucket and on an object ("Mapping of ACL permissions and access policy permissions"): WRITE on a bucket is
s3:PutObject. Every row of that table is vendored, a permission the table defines as others (FULL_CONTROL, "Equivalent
to granting READ, WRITE, READ_ACP, and WRITE_ACP ACL permissions") as theirs together. The overview's table of what
each permission allows says what a grant of one lets its grantee do that the mapping does not: WRITE on a bucket
"Allows grantee to create new objects in the bucket. For the bucket and object owners of existing objects, also allows
deletions and overwrites of those objects", so a grantee owning neither may only create; that row is vendored as the
grant whose actions create new objects only (`newObjectsOnly`). The mapping table names no action for the deletions it
allows the owners. The API reference's DeleteObject page names the one every deletion of an object needs: "To delete
an object from a bucket, you must always have the s3:DeleteObject permission." That sentence and its action are
vendored with the grant as its `deletions`.

The POST Object page also says whose request headers its form fields are: "Parameters that are passed to PUT through
HTTP headers are instead passed as form fields to POST", each field its Form Fields section describes by the API
reference page it links to ("For more information, see PutObject"). That operation is vendored as the POST's
`fields`, the one whose request the upload is served as.

The tags of the object are not a header parameter there: the page describes them as a form field of their own, a
`Tagging` document of `TagSet` holding `Tag`s ("To add tags, use the following encoding scheme"). That field and the
document it holds are vendored as the POST's `tagging`, with the header the S3 user guide's object tagging page says
PUT Object takes the tags in, where it says POST Object takes them in the body.
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, text

POST_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/developerguide/RESTObjectPOST.html"
ACL_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/acl-overview.html"
TAGGING_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-tagging.html"
DELETE_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/API/API_DeleteObject.html"
SOURCES = (POST_PAGE, ACL_PAGE, TAGGING_PAGE, DELETE_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-post-object-permissions.json"
FIELDS = ("postObject", "aclPermissions", "newObjectsOnly")
ACCESS_RE = re.compile(r"To add an object to a bucket, you must have (?P<permission>[A-Z_]+) access on the "
                       r"(?P<on>bucket|object)\.")
MAPPING_HEADING = "Mapping of ACL permissions and access policy permissions"
CODE_RE = re.compile(r'<code class="code">([^<]+)</code>')
ACTION_RE = re.compile(r"s3:[A-Za-z]+")
PERMISSION_RE = re.compile(r"[A-Z][A-Z_]*")
EQUIVALENT_RE = re.compile(r"Equivalent to granting (?P<permissions>[A-Z_, ]+?(?:,? and [A-Z_]+)?) ACL permissions\.")
NOT_APPLICABLE = "Not applicable"
FIELDS_SENTENCE = ("Parameters that are passed to PUT through HTTP headers are instead passed as form fields to POST")
FORM_FIELDS_RE = re.compile(r"<h(?P<level>[1-6])[^>]*>\s*Form Fields\s*</h(?P=level)>")
HEADING_RE = re.compile(r"<h(?P<level>[1-6])[^>]*>")
TAGGING_RE = re.compile(r"(?:^|\s)(?P<field>[A-Za-z][A-Za-z0-9_-]*) The specified set of tags to add to the object\. "
                        r"To add tags, use the following encoding scheme\. <(?P<document>[A-Za-z]+)>")
TAGGING_HEADER_RE = re.compile(r"PUT Object and Initiate Multipart Upload - You can specify tags when you create "
                               r"objects\. You specify tags using the (?P<header>[A-Za-z][A-Za-z0-9-]*) request header\.")
TAGGING_POST_SENTENCE = "POST Object - You can specify tags in your POST request."
API_LINK_RE = re.compile(r'href="[^"]*/API/API_(?P<operation>[A-Za-z0-9]+)\.html"')
ALLOWS_HEADINGS = ("Permission", "When granted on a bucket", "When granted on an object")
NEW_OBJECTS_RE = re.compile(r"Allows grantee to create new objects in the (?P<on>bucket)\. For the bucket and object "
                            r"owners of existing objects, also allows deletions and overwrites of those objects")
DELETION_RE = re.compile(r"To delete an object from a bucket, you must always have the (?P<action>s3:[A-Za-z]+) "
                         r"permission\.")


def read_access(page: str) -> dict[str, str]:
    """The ACL permission the POST Object page says adding an object needs, and what it is needed on."""
    found = [match for match in ACCESS_RE.finditer(text(page))]
    if len(found) != 1:
        raise ValueError(f"{POST_PAGE} says the access adding an object needs {len(found)} times, not once: its "
                         f"wording changed")
    return {"permission": found[0].group("permission"), "on": found[0].group("on")}


def read_fields(page: str) -> str:
    """The operation whose request headers the POST Object page says its form fields are: the one API reference page
    its Form Fields section links its fields to, where the page says parameters passed to PUT as headers are passed to
    POST as form fields."""
    if text(page).count(FIELDS_SENTENCE) != 1:
        raise ValueError(f"{POST_PAGE} no longer says once that PUT's header parameters are POST's form fields: its "
                         f"wording changed")
    heading = FORM_FIELDS_RE.search(page)
    if heading is None:
        raise ValueError(f"{POST_PAGE} has no Form Fields section: its layout changed")
    level = int(heading.group("level"))
    end = next((match.start() for match in HEADING_RE.finditer(page, heading.end())
                if int(match.group("level")) <= level), len(page))
    operations = sorted({match.group("operation") for match in API_LINK_RE.finditer(page[heading.end():end])})
    if len(operations) != 1:
        raise ValueError(f"{POST_PAGE}'s Form Fields section links its fields to {operations or 'no'} API reference "
                         f"page, not one operation: its layout changed")
    return operations[0]


def read_tagging(page: str) -> dict[str, str]:
    """The form field the POST Object page gives an object's tags in, and the document it holds."""
    found = list(TAGGING_RE.finditer(text(page)))
    if len(found) != 1:
        raise ValueError(f"{POST_PAGE} describes the form field of an object's tags {len(found)} times, not once: "
                         f"its wording changed")
    return {"field": found[0].group("field"), "document": found[0].group("document")}


def read_tagging_header(page: str) -> str:
    """The request header PUT Object takes an object's tags in, which the object tagging page says POST Object takes in
    the body: "POST Object: You can specify tags in your POST request", its tags the ones PUT Object sends there."""
    body = text(page).replace("\u2013", "-")
    found = list(TAGGING_HEADER_RE.finditer(body))
    if len(found) != 1 or body.count(TAGGING_POST_SENTENCE) != 1:
        raise ValueError(f"{TAGGING_PAGE} no longer says once that PUT Object takes the tags in a request header and "
                         f"POST Object in its body: its wording changed")
    return found[0].group("header")


def _cell_actions(cell: str) -> list[str] | None:
    """The actions a cell of the mapping table names, before any paragraph saying more about them; None for a cell
    defining its permission as others."""
    paragraphs = re.findall(r"<p>(.*?)</p>", cell, re.S)
    lead = paragraphs[0] if paragraphs else cell
    named = [code.strip() for code in CODE_RE.findall(lead)]
    actions = [code for code in named if ACTION_RE.fullmatch(code)]
    if actions and len(actions) == len(named):
        return actions
    if text(cell) == NOT_APPLICABLE:
        return []
    if EQUIVALENT_RE.search(text(cell)):
        return None
    raise ValueError(f"{ACL_PAGE} maps an ACL permission to '{text(cell)}', in a wording this script does not read")


def read_acl_permissions(page: str) -> dict[str, dict[str, list[str]]]:
    """Each ACL permission of the ACL overview's mapping table, with the access policy permissions it corresponds to
    when granted on a bucket and on an object."""
    start = page.find(MAPPING_HEADING)
    table = re.search(r"<table.*?</table>", page[start:], re.S) if start >= 0 else None
    if table is None:
        raise ValueError(f"{ACL_PAGE} has no table under '{MAPPING_HEADING}': its layout changed")
    rows = [re.findall(r"<td[^>]*>(.*?)</td>", row, re.S) for row in re.findall(r"<tr>(.*?)</tr>", table.group(0),
                                                                                  re.S)]
    rows = [cells for cells in rows if cells]
    if not rows or any(len(cells) != 3 for cells in rows):
        raise ValueError(f"{ACL_PAGE}'s mapping table is not one ACL permission, its bucket and its object column to "
                         f"a row: its layout changed")
    mapped: dict[str, dict[str, list[str] | None]] = {}
    equivalents: dict[str, dict[str, list[str]]] = {}
    for permission_cell, bucket, obj in rows:
        permission = text(permission_cell)
        if not PERMISSION_RE.fullmatch(permission):
            raise ValueError(f"{ACL_PAGE}'s mapping table has a row for '{permission}', which is no ACL permission")
        mapped[permission] = {}
        for on, cell in (("bucket", bucket), ("object", obj)):
            actions = _cell_actions(cell)
            mapped[permission][on] = actions
            if actions is None:
                equivalents.setdefault(permission, {})[on] = PERMISSION_RE.findall(
                    EQUIVALENT_RE.search(text(cell)).group("permissions"))
    for permission, columns in equivalents.items():
        for on, others in columns.items():
            if any(other not in mapped or mapped[other][on] is None for other in others):
                raise ValueError(f"{ACL_PAGE} defines {permission} on a {on} as {others}, one of which the table "
                                 f"does not map to actions")
            mapped[permission][on] = sorted({action for other in others for action in mapped[other][on]})
    return {permission: {on: list(actions) for on, actions in columns.items()}
            for permission, columns in mapped.items()}


def read_new_objects_only(page: str) -> dict[str, str]:
    """The ACL permission, and what it is granted on, that the overview's table of what each permission allows says lets
    its grantee create new objects, and delete or overwrite existing ones only as the bucket or the object's owner, with
    that sentence."""
    tables = [table for table in re.findall(r"<table.*?</table>", page, re.S)
              if [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", table, re.S)] == list(ALLOWS_HEADINGS)]
    if len(tables) != 1:
        raise ValueError(f"{ACL_PAGE} has {len(tables)} tables of what each ACL permission allows, not one: its layout "
                         f"changed")
    found = []
    for row in re.findall(r"<tr>(.*?)</tr>", tables[0], re.S):
        cells = [text(cell) for cell in re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)]
        if len(cells) != 3:
            continue
        for on, cell in (("bucket", cells[1]), ("object", cells[2])):
            match = NEW_OBJECTS_RE.fullmatch(cell)
            if match and match.group("on") == on:
                found.append({"permission": cells[0], "on": on, "sentence": cell})
    if len(found) != 1:
        raise ValueError(f"{ACL_PAGE} says {len(found)} times which grant creates new objects only, not once: its "
                         f"wording changed")
    return found[0]


def read_deletions(page: str) -> dict:
    """The sentence of the DeleteObject page naming the permission every deletion of an object needs, with that
    action."""
    found = list(DELETION_RE.finditer(text(page)))
    if len(found) != 1:
        raise ValueError(f"{DELETE_PAGE} names the permission deleting an object needs {len(found)} times, not once: "
                         f"its wording changed")
    return {"sentence": found[0].group(0), "actions": [found[0].group("action")]}


def build(fetch) -> dict:
    post_page = fetch(POST_PAGE)
    post_object = {**read_access(post_page), "fields": read_fields(post_page),
                   "tagging": {**read_tagging(post_page), "header": read_tagging_header(fetch(TAGGING_PAGE))}}
    acl_page = fetch(ACL_PAGE)
    acl_permissions = read_acl_permissions(acl_page)
    new_objects_only = {**read_new_objects_only(acl_page), "deletions": read_deletions(fetch(DELETE_PAGE))}
    if new_objects_only["permission"] not in acl_permissions:
        raise ValueError(f"{ACL_PAGE} says a {new_objects_only['permission']} grant creates new objects only, which "
                         f"its mapping table does not map to access policy permissions")
    if post_object["permission"] not in acl_permissions:
        raise ValueError(f"{POST_PAGE} says adding an object needs {post_object['permission']} access, which "
                         f"{ACL_PAGE} maps to no access policy permission")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The ACL permission the POST Object page says adding an object needs and what it is needed on, "
                    "the operation whose request headers its form fields are, the form field and request "
                    "header of an object's tags, each ACL permission with the access policy permissions it "
                    "maps to on a bucket and on an object, and the grant that lets its grantee create new "
                    "objects only, with the action the DeleteObject page says deleting an object needs, for the "
                    "deletions the grant allows the bucket and object owners of existing objects.",
        },
        "postObject": post_object,
        "aclPermissions": acl_permissions,
        "newObjectsOnly": new_objects_only,
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The POST Object page, the ACL overview, the object tagging page and the DeleteObject page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon S3 developer guide, user guide and API reference",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['aclPermissions'])} ACL permissions")


if __name__ == "__main__":
    sys.exit(main())
