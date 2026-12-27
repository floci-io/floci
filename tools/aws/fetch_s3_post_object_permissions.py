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
`fields`, the one whose request the upload is served as. The section's tables name every field the operation can use
("This operation can use the following form fields."), its checksum and server-side encryption fields among them, each
in the first cell of its row; every name is vendored, as the page writes it, as the POST's `formFields`, so a header
of that operation whose name is no form field (`If-None-Match`, `x-amz-acl`) is not read from the form.

The tags of the object are not a header parameter there: the page describes them as a form field of their own, a
`Tagging` document of `TagSet` holding `Tag`s ("To add tags, use the following encoding scheme"). That field and the
document it holds are vendored as the POST's `tagging`, with the header the S3 user guide's object tagging page says
PUT Object takes the tags in, where it says POST Object takes them in the body.

The ACL overview also says what an ACL holds before any grant is given: "When you create a bucket or an object, Amazon
S3 creates a default ACL that grants the resource owner full control over the resource", with a sample ACL whose one
grant gives the owner it names `FULL_CONTROL`. That sentence and the permissions the sample grants its owner are
vendored as `defaultAcl`. Its canned ACL table gives each canned ACL, what it applies to and the "Permissions added to
ACL" ("Owner gets FULL_CONTROL. The AllUsers group [...] gets READ access."), and the page says "When Amazon S3
receives a request with a canned ACL in the request, it adds the predefined grants to the ACL of the resource"; each
row, as it stands, and that sentence are vendored as `cannedAcls`. Its list of predefined groups gives each group the
URI it is "Represented by" and says what a grant to it lets in ("However, all requests must be signed
(authenticated)", "The requests can be signed (authenticated) or unsigned (anonymous)"); each group, its URI and the
sentences describing it are vendored as `predefinedGroups`.

The user guide's Object Ownership page lists the settings a bucket's Object Ownership can have, under whether each
leaves ACLs enabled or disables them ("Bucket owner preferred - The bucket owner owns and has full control over new
objects that other accounts write to the bucket with the bucket-owner-full-control canned ACL."), and says what a
bucket whose ACLs are disabled still accepts: "After you disable ACLs, your bucket accepts only PUT requests that do
not specify an ACL or PUT requests with bucket owner full control ACLs, for example, the bucket-owner-full-control
canned ACL or equivalent forms of this ACL expressed in XML." Each setting, the title of the list it is in and its
sentences, and that sentence, are vendored as `objectOwnership`.
"""
from __future__ import annotations

import html
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from xml.etree import ElementTree

import vendored_sources
from fetch_eks_conditions import fetch_url, text

POST_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/developerguide/RESTObjectPOST.html"
ACL_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/acl-overview.html"
TAGGING_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-tagging.html"
DELETE_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/API/API_DeleteObject.html"
OWNERSHIP_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/about-object-ownership.html"
SOURCES = (POST_PAGE, ACL_PAGE, TAGGING_PAGE, DELETE_PAGE, OWNERSHIP_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-post-object-permissions.json"
FIELDS = ("postObject", "aclPermissions", "newObjectsOnly", "defaultAcl", "cannedAcls", "predefinedGroups",
          "objectOwnership")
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
FORM_FIELDS_SENTENCE = "This operation can use the following form fields."
TABLE_RE = re.compile(r"<table.*?</table>", re.S)
ROW_RE = re.compile(r"<tr>(.*?)</tr>", re.S)
CELL_RE = re.compile(r"<td[^>]*>(.*?)</td>", re.S)
CODE_RE = re.compile(r'<code class="code">(.*?)</code>', re.S)
ALLOWS_HEADINGS = ("Permission", "When granted on a bucket", "When granted on an object")
NEW_OBJECTS_RE = re.compile(r"Allows grantee to create new objects in the (?P<on>bucket)\. For the bucket and object "
                            r"owners of existing objects, also allows deletions and overwrites of those objects")
DELETION_RE = re.compile(r"To delete an object from a bucket, you must always have the (?P<action>s3:[A-Za-z]+) "
                         r"permission\.")
DEFAULT_ACL_RE = re.compile(r"When you create a bucket or an object, Amazon S3 creates a default ACL that grants the "
                            r"resource owner full control over the resource\.")
CANNED_HEADINGS = ("Canned ACL", "Applies to", "Permissions added to ACL")
CANNED_ADDS_RE = re.compile(r"When Amazon S3 receives a request with a canned ACL in the request, it adds the "
                            r"predefined grants to the ACL of the resource\.")
GROUPS_RE = re.compile(r"Amazon S3 provides the following predefined groups:$")
REPRESENTED_RE = re.compile(r"^(?P<group>.+?) \u2013 Represented by (?P<uri>\S+?)\.$")
# A paragraph and the list right after it.
LISTED_RE = re.compile(r"<p>((?:(?!</p>).)*?)</p>\s*<div class=\"itemizedlist\">\s*<ul[^>]*>(.*?)</ul>",
                       re.S)
# A note or warning box inside a list item, which says something about the item rather than what it is.
NOTE_RE = re.compile(r'<div class="awsdocs-note[^"]*">.*?<div class="awsdocs-note-text">.*?</div></div>', re.S)
# A titled list of the Object Ownership page: "ACLs disabled", then its items.
TITLED_LIST_RE = re.compile(r'<h6 class="awsdocs-block-title">(?P<title>.*?)</h6>\s*<ul[^>]*>(?P<items>.*?)</ul>', re.S)
OWNERSHIP_TITLE_RE = re.compile(r"^ACLs (?:disabled|enabled)$")
OWNERSHIP_SETTING_RE = re.compile(r"^<p>\s*<b>(?P<setting>[^<]+)</b>\s*\u2013\s*(?P<says>.*)</p>$", re.S)
ACLS_DISABLED_RE = re.compile(r"After you disable ACLs, your bucket accepts only PUT requests that do not specify an "
                              r"ACL or PUT requests with bucket owner full control ACLs, for example, the [a-z-]+ "
                              r"canned ACL or equivalent forms of this ACL expressed in XML\.")


def read_access(page: str) -> dict[str, str]:
    """The ACL permission the POST Object page says adding an object needs, and what it is needed on."""
    found = [match for match in ACCESS_RE.finditer(text(page))]
    if len(found) != 1:
        raise ValueError(f"{POST_PAGE} says the access adding an object needs {len(found)} times, not once: its "
                         f"wording changed")
    return {"permission": found[0].group("permission"), "on": found[0].group("on")}


def form_fields_section(page: str) -> str:
    """The POST Object page's Form Fields section, its subsections included, up to the next heading of its level or
    above."""
    heading = FORM_FIELDS_RE.search(page)
    if heading is None:
        raise ValueError(f"{POST_PAGE} has no Form Fields section: its layout changed")
    level = int(heading.group("level"))
    end = next((match.start() for match in HEADING_RE.finditer(page, heading.end())
                if int(match.group("level")) <= level), len(page))
    return page[heading.end():end]


def read_fields(page: str) -> str:
    """The operation whose request headers the POST Object page says its form fields are: the one API reference page
    its Form Fields section links its fields to, where the page says parameters passed to PUT as headers are passed to
    POST as form fields."""
    if text(page).count(FIELDS_SENTENCE) != 1:
        raise ValueError(f"{POST_PAGE} no longer says once that PUT's header parameters are POST's form fields: its "
                         f"wording changed")
    operations = sorted({match.group("operation") for match in API_LINK_RE.finditer(form_fields_section(page))})
    if len(operations) != 1:
        raise ValueError(f"{POST_PAGE}'s Form Fields section links its fields to {operations or 'no'} API reference "
                         f"page, not one operation: its layout changed")
    return operations[0]


def read_form_fields(page: str) -> list[str]:
    """Every form field the POST Object page's Form Fields section says the operation can use, as the page writes it:
    each name in the first cell of a row of the section's tables, its checksum and server-side encryption subsections
    included, sorted."""
    section = form_fields_section(page)
    if text(section).count(FORM_FIELDS_SENTENCE) != 1:
        raise ValueError(f"{POST_PAGE}'s Form Fields section no longer says once that the operation can use the form "
                         f"fields it lists: its wording changed")
    names = set()
    for table in TABLE_RE.findall(section):
        for row in ROW_RE.findall(table):
            cells = CELL_RE.findall(row)
            if cells:
                names.update(html.unescape(name).strip() for name in CODE_RE.findall(cells[0]))
    if not names:
        raise ValueError(f"{POST_PAGE}'s Form Fields section names no field in its tables: its layout changed")
    return sorted(names)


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


def inline_text(fragment: str) -> str:
    """A fragment of a page as text, its inline markup dropped with nothing in its place (`<code>READ</code>.` is
    `READ.`), spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def sentences(fragment: str) -> list[str]:
    """Each sentence of a paragraph, as text."""
    return re.split(r"(?<=\.)\s+(?=[A-Z])", inline_text(fragment))


def read_default_acl(page: str) -> dict:
    """The sentence of the ACL overview saying what ACL S3 creates with a bucket or an object, and the permissions the
    sample ACL after it grants the owner it names."""
    paragraphs = [match for match in re.finditer(r"<p>(.*?)</p>", page, re.S)
                  if DEFAULT_ACL_RE.search(text(match.group(1)))]
    if len(paragraphs) != 1:
        raise ValueError(f"{ACL_PAGE} says what ACL S3 creates with a bucket or an object {len(paragraphs)} times, "
                         f"not once: its wording changed")
    sample = re.search(r"<pre[^>]*>(.*?)</pre>", page[paragraphs[0].end():], re.S)
    written = html.unescape(re.sub(r"<[^>]+>", "", sample.group(1))).strip() if sample else ""
    permissions = owner_permissions(written)
    if not permissions:
        raise ValueError(f"{ACL_PAGE} gives no sample ACL granting its owner a permission after saying what ACL S3 "
                         f"creates: its layout changed")
    return {"sentence": DEFAULT_ACL_RE.search(text(paragraphs[0].group(1))).group(0), "owner": permissions}


def mapped_actions(acl_permissions: dict, permissions) -> set[str]:
    """The access policy permissions the ACL overview's mapping table maps `permissions` to, on a bucket or an
    object."""
    return {action for permission in permissions for actions in acl_permissions[permission].values()
            for action in actions}


def owner_permissions(written: str) -> list[str]:
    """The permissions a sample ACL, as XML, grants the owner it names; none where it is not XML or names no owner."""
    try:
        policy = ElementTree.fromstring(written)
    except ElementTree.ParseError:
        return []
    owner = policy.findtext("{*}Owner/{*}ID")
    return [grant.findtext("{*}Permission") for grant in policy.iterfind("{*}AccessControlList/{*}Grant")
            if owner is not None and grant.findtext("{*}Grantee/{*}ID") == owner and grant.findtext("{*}Permission")]


def read_canned_acls(page: str) -> dict:
    """Each row of the ACL overview's canned ACL table, as it stands, its permissions as their sentences, with the
    sentence saying S3 adds their grants to the ACL of the resource."""
    tables = [table for table in re.findall(r"<table.*?</table>", page, re.S)
              if [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", table, re.S)] == list(CANNED_HEADINGS)]
    if len(tables) != 1:
        raise ValueError(f"{ACL_PAGE} has {len(tables)} canned ACL tables, not one: its layout changed")
    rows = []
    for row in re.findall(r"<tr>(.*?)</tr>", tables[0], re.S):
        cells = re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)
        if not cells:
            continue
        if len(cells) != len(CANNED_HEADINGS):
            raise ValueError(f"{ACL_PAGE}'s canned ACL table has a row of {[inline_text(cell) for cell in cells]}, not "
                             f"one canned ACL, what it applies to and the permissions it adds: its layout changed")
        rows.append({"acl": inline_text(cells[0]), "appliesTo": inline_text(cells[1]),
                     "permissions": sentences(cells[2])})
    adds = CANNED_ADDS_RE.findall(text(page))
    if not rows or len(adds) != 1:
        raise ValueError(f"{ACL_PAGE} gives {len(rows)} canned ACLs and says {len(adds)} times that S3 adds their "
                         f"grants to the ACL of the resource: its layout changed")
    return {"sentence": adds[0], "rows": rows}


def read_predefined_groups(page: str) -> dict:
    """Each predefined group the ACL overview lists, with the URI it is represented by and each sentence describing
    it, a note or warning on it aside, and the sentence introducing the list."""
    found = []
    for intro, items in LISTED_RE.findall(page):
        last = sentences(intro)[-1]
        if not GROUPS_RE.search(last):
            continue
        for item in re.findall(r"<li[^>]*>(.*?)</li>", items, re.S):
            paragraphs = re.findall(r"<p>(.*?)</p>", NOTE_RE.sub("", item), re.S)
            named = REPRESENTED_RE.match(inline_text(paragraphs[0])) if paragraphs else None
            if named is None:
                raise ValueError(f"{ACL_PAGE} lists a predefined group as {text(item)[:80]!r}, not by the URI it is "
                                 f"represented by: its layout changed")
            found.append({"group": named.group("group"), "uri": named.group("uri"),
                          "sentences": [sentence for paragraph in paragraphs[1:] for sentence in sentences(paragraph)]})
        return {"sentence": last, "groups": found}
    raise ValueError(f"{ACL_PAGE} lists no predefined groups: its layout changed")


def read_object_ownership(page: str) -> dict:
    """Each setting the Object Ownership page lists, with the title of its list ("ACLs disabled", "ACLs enabled") and
    the sentences saying what it does, and the sentence saying what a bucket whose ACLs are disabled still accepts."""
    settings = []
    for listed in TITLED_LIST_RE.finditer(page):
        title = inline_text(listed.group("title"))
        if not OWNERSHIP_TITLE_RE.match(title):
            continue
        for item in re.findall(r"<li[^>]*>(.*?)</li>", listed.group("items"), re.S):
            named = OWNERSHIP_SETTING_RE.match(item.strip())
            if named is None:
                raise ValueError(f"{OWNERSHIP_PAGE} lists an Object Ownership setting as {inline_text(item)[:80]!r}, "
                                 f"not by its name and what it does: its layout changed")
            settings.append({"setting": inline_text(named.group("setting")), "acls": title,
                             "sentences": sentences(named.group("says"))})
    accepts = ACLS_DISABLED_RE.findall(text(page))
    if not settings or len(accepts) != 1:
        raise ValueError(f"{OWNERSHIP_PAGE} lists {len(settings)} Object Ownership settings and says {len(accepts)} "
                         f"times what a bucket whose ACLs are disabled accepts: its layout changed")
    return {"settings": settings, "aclsDisabled": accepts[0]}


def build(fetch) -> dict:
    post_page = fetch(POST_PAGE)
    post_object = {**read_access(post_page), "fields": read_fields(post_page),
                   "formFields": read_form_fields(post_page),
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
    default_acl = read_default_acl(acl_page)
    if any(permission not in acl_permissions for permission in default_acl["owner"]):
        raise ValueError(f"{ACL_PAGE}'s sample default ACL grants its owner {default_acl['owner']}, which its mapping "
                         f"table does not map to access policy permissions")
    if mapped_actions(acl_permissions, default_acl["owner"]) != mapped_actions(acl_permissions, acl_permissions):
        raise ValueError(f"{ACL_PAGE} says the default ACL grants the owner full control, but its sample grants "
                         f"{default_acl['owner']}, not every access policy permission its mapping table maps")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The ACL permission the POST Object page says adding an object needs and what it is needed on, "
                    "the operation whose request headers its form fields are, every form field its Form Fields "
                    "section names, the form field and request header of an object's tags, each ACL permission "
                    "with the access policy permissions it "
                    "maps to on a bucket and on an object, and the grant that lets its grantee create new "
                    "objects only, with the action the DeleteObject page says deleting an object needs, for the "
                    "deletions the grant allows the bucket and object owners of existing objects; the default ACL "
                    "S3 creates and what its sample grants the owner, each canned ACL as the table gives it with the "
                    "sentence on adding its grants, and each predefined group with its URI and the sentences "
                    "describing it; each Object Ownership setting with the title of its list and its sentences, and "
                    "the sentence saying what a bucket whose ACLs are disabled accepts.",
        },
        "postObject": post_object,
        "aclPermissions": acl_permissions,
        "newObjectsOnly": new_objects_only,
        "defaultAcl": default_acl,
        "cannedAcls": read_canned_acls(acl_page),
        "predefinedGroups": read_predefined_groups(acl_page),
        "objectOwnership": read_object_ownership(fetch(OWNERSHIP_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The POST Object page, the ACL overview, the object tagging page, the DeleteObject page and the Object Ownership
    page, by URL."""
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
