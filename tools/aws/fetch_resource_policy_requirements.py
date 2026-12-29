#!/usr/bin/env python3
"""Vendor the resource types whose own policy must allow a request, which identity policies cannot grant without it,
those whose grants allow their grantees, the permissions a type's policy does not give, the services whose resources
take no resource-based policy, the actions a service's resource-based policy alone gives and the services whose
resource-based policies do not restrict the root of the account owning the resource, into
src/main/resources/aws/resource-policy-requirements.json, which the IAM enforcement reads.

Within one account a request is allowed when either the caller's identity policies or the resource's policy allow it
(IAM User Guide, "Policy evaluation logic"). A KMS key is the exception, as its developer guide's "Key policies in AWS
KMS" page says in the paragraph this script copies as it stands:

    Unless the key policy explicitly allows it, you cannot use IAM policies to allow access to a KMS key. Without
    permission from the key policy, IAM policies that allow permissions have no effect.

    https://docs.aws.amazon.com/kms/latest/developerguide/key-policies.html

AWS's emulator evaluation suite asserts the same against real AWS, a user whose identity policy alone allows
kms:Encrypt being refused "because no resource-based policy allows the kms:Encrypt action" until the key policy
delegates the action to the account (behavioral/iam__kms).

The actions that policy must allow are those the guide's "Default key policy" page says it gives on the key, so another
service's action checked on a key, as kinesis:StartStreamEncryption is on the one it names, is the identity policies'
to allow:

    The key policy statement shown above gives the AWS account that owns the key permission to use IAM policies, as
    well as key policies, to allow all actions (kms:*) on the KMS key.

    https://docs.aws.amazon.com/kms/latest/developerguide/key-policy-default.html

A grant on a KMS key allows its grantee what neither policy does, as the guide's "Grants in AWS KMS" page says:

    When you create a grant for a KMS key, the grant allows the grantee principal to call the specified grant
    operations on the KMS key provided that all conditions specified in the grant are met.

    https://docs.aws.amazon.com/kms/latest/developerguide/grants.html

and one permission is not the key policy's to give, as its "Retiring and revoking grants" page says, the grant itself
naming who may retire it:

    Principals specified in the grant can retire a grant without the kms:RetireGrant permission. [...] The
    kms:RetireGrant permission is not effective in a key policy or resource control policy.

    https://docs.aws.amazon.com/kms/latest/developerguide/grant-delete.html

The access control list of an S3 bucket or object grants accounts and groups access in the same way, as the S3 user
guide's "Access control list (ACL) overview" says:

    Each bucket and object has an ACL attached to it as a subresource. It defines which AWS accounts or groups are
    granted access and the type of access. When a request is received against a resource, Amazon S3 checks the
    corresponding ACL to verify that the requester has the necessary access permissions.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/acl-overview.html

Each page is granted for the resource types it speaks of, by the namespace and types the Service Reference names them
with, which the IAM request resources table must give an ARN format; a permission a page says the type's policy does
not give is read from its sentence, and must be one the table has an operation of that type's ask for, and so is
whether the principals a grant names need it (givenByGrant). A page whose paragraph no longer says every sentence is
refused rather than read short. Nothing in the output is written by hand.

Across accounts a request is allowed only when the resource's policy allows it too ("To allow cross-account access,
you attach a resource-based policy to the resource that you want to share", IAM User Guide, "Cross-account policy
evaluation logic"). A service whose resources take no such policy shares them by its own means, which no policy
evaluation reads: Systems Manager's and Amazon Redshift's guides say so of their service

    Systems Manager doesn't support resource-based policies.

    https://docs.aws.amazon.com/systems-manager/latest/userguide/security_iam_service-with-iam.html

and the IAM User Guide's table of the services that work with IAM gives each service's "Resource-based policies",
read here from the row of each service named. The AWS Organizations user guide lists the actions its one
resource-based policy, the delegation policy, gives ("The following actions are supported for delegation policy:"),
each read as the action the IAM request resources table authorizes the operation as; the table must have every one.
Amazon Managed Service for Prometheus's API Reference says the same of a workspace's resource-based policy, and links
the page listing the APIs it gives:

    Only Prometheus-compatible APIs can be used for workspace sharing. You can add non-Prometheus-compatible APIs to
    the policy, but they will be ignored. For more information, see Prometheus-compatible APIs in the Amazon Managed
    Service for Prometheus User Guide.

    https://docs.aws.amazon.com/prometheus/latest/APIReference/API_PutResourcePolicy.html

That page's list is read as tools/aws/regen_aps_prometheus_apis.py reads it, each API as the action the vendored file
of the endpoint serving it authorizes its page as (tools/aws/regen_rest_routes.py's routed sources, joined by the
page's URL), which the IAM request resources table must have. A page no longer saying so, a row no longer giving "No",
a list no longer following its sentence and a sentence linking another page are refused.

The root user of the account owning a resource is decided by the resource's policy as any other principal is ("you can
specify the root user as the principal in a resource-based policy or an ACL", IAM User Guide, "Policies and the root
user"), except in a service whose guide says its resource-based policies do not restrict that root. Aurora DSQL's is
the one guide of a service saying so, in the warning this script copies as it stands:

    The AWS account root user of the account that owns the cluster always retains full access to its own resources,
    regardless of resource-based policy conditions, including VPC source restrictions. Resource-based policies don't
    restrict access for the root user.

    https://docs.aws.amazon.com/aurora-dsql/latest/userguide/resource-based-policies.html

Run from anywhere in the repo:
    python3 tools/aws/fetch_resource_policy_requirements.py           # rewrite the vendored file
    python3 tools/aws/fetch_resource_policy_requirements.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import regen_aps_prometheus_apis
import vendored_sources
from fetch_eks_conditions import fetch_url
from regen_rest_routes import routed_sources

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/resource-policy-requirements.json"
# The Service Reference's ARN formats, which a granted type must have one of.
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
KEY_POLICIES = "https://docs.aws.amazon.com/kms/latest/developerguide/key-policies.html"
DEFAULT_KEY_POLICY = "https://docs.aws.amazon.com/kms/latest/developerguide/key-policy-default.html"
GRANTS = "https://docs.aws.amazon.com/kms/latest/developerguide/grants.html"
RETIRING = "https://docs.aws.amazon.com/kms/latest/developerguide/grant-delete.html"
SERVICES_TABLE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_aws-services-that-work-with-iam.html"
SSM_IAM = "https://docs.aws.amazon.com/systems-manager/latest/userguide/security_iam_service-with-iam.html"
REDSHIFT_IAM = "https://docs.aws.amazon.com/redshift/latest/mgmt/redshift-iam-authentication-access-control.html"
DELEGATION = "https://docs.aws.amazon.com/organizations/latest/userguide/orgs-policy-delegate.html"
PUT_RESOURCE_POLICY = "https://docs.aws.amazon.com/prometheus/latest/APIReference/API_PutResourcePolicy.html"
ACL_OVERVIEW = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/acl-overview.html"
DSQL_POLICIES = "https://docs.aws.amazon.com/aurora-dsql/latest/userguide/resource-based-policies.html"
# The sections of the output: the types whose own policy must allow a request, the types whose grants allow their
# grantees, and the permissions a type's policy does not give.
REQUIREMENTS, GRANTED, NOT_EFFECTIVE = "requirements", "grants", "notEffective"
# The services whose resources take no resource-based policy, and those whose resource-based policy gives only the
# actions a page lists.
UNSUPPORTED, GIVEN_ONLY = "unsupported", "givenOnly"
# The services whose resource-based policies do not restrict the root of the account owning the resource.
ROOT_UNRESTRICTED = "rootUnrestricted"
# Each page, granted for the types its paragraph speaks of, in the section it speaks to, with the sentences that
# paragraph must say.
PAGES = {
    KEY_POLICIES: {
        "section": REQUIREMENTS,
        "namespace": "kms",
        "resourceTypes": ("key",),
        "says": (
            "Unless the key policy explicitly allows it, you cannot use IAM policies to allow access to a KMS key.",
            "Without permission from the key policy, IAM policies that allow permissions have no effect.",
        ),
        "actionsOn": DEFAULT_KEY_POLICY,
        "actionsSay": "The key policy statement shown above gives the AWS account that owns the key permission to use "
                      "IAM policies, as well as key policies, to allow all actions (kms:*) on the KMS key.",
    },
    GRANTS: {
        "section": GRANTED,
        "namespace": "kms",
        "resourceTypes": ("key",),
        "says": (
            "When you create a grant for a KMS key, the grant allows the grantee principal to call the specified "
            "grant operations on the KMS key provided that all conditions specified in the grant are met.",
        ),
    },
    RETIRING: {
        "section": NOT_EFFECTIVE,
        "namespace": "kms",
        "resourceTypes": ("key",),
        "says": (
            "Principals specified in the grant can retire a grant without the kms:RetireGrant permission.",
            "The kms:RetireGrant permission is not effective in a key policy or resource control policy.",
        ),
    },
    ACL_OVERVIEW: {
        "section": GRANTED,
        "namespace": "s3",
        "resourceTypes": ("bucket", "object"),
        "says": (
            "Each bucket and object has an ACL attached to it as a subresource.",
            "It defines which AWS accounts or groups are granted access and the type of access.",
            "When a request is received against a resource, Amazon S3 checks the corresponding ACL to verify that "
            "the requester has the necessary access permissions.",
        ),
    },
}
# Each service whose resources take no resource-based policy, by its namespace, with the page saying so: the sentences
# of a paragraph of its own guide, or its row of the IAM User Guide's table of the services that work with IAM.
UNSUPPORTING = {
    "identitystore": {"page": SERVICES_TABLE, "row": "IAM Identity Center Identity Store"},
    "ram": {"page": SERVICES_TABLE, "row": "AWS Resource Access Manager (AWS RAM)"},
    "redshift": {
        "page": REDSHIFT_IAM,
        "says": (
            "Other services, such as Amazon S3, also support resource-based permissions policies.",
            "Amazon Redshift doesn't support resource-based policies.",
        ),
    },
    "ssm": {"page": SSM_IAM, "says": ("Systems Manager doesn't support resource-based policies.",)},
}
# Each service whose resource-based policy gives only the actions of the list following the paragraph saying `says`,
# or, where the paragraph saying it links the page listing them (`listedOn`), of the APIs that page lists, read by its
# own reader (`lists`).
GIVING_ONLY = {
    "organizations": {"page": DELEGATION, "says": "The following actions are supported for delegation policy:"},
    "aps": {"page": PUT_RESOURCE_POLICY, "says": "Only Prometheus-compatible APIs can be used for workspace sharing.",
            "listedOn": regen_aps_prometheus_apis.INDEX_PAGE, "lists": regen_aps_prometheus_apis.read_index},
}
# Each service whose resource-based policies do not restrict the root of the account owning the resource, by its
# namespace, with the sentences of the paragraph of its own guide saying so.
UNRESTRICTING = {
    "dsql": {
        "page": DSQL_POLICIES,
        "says": (
            "The AWS account root user of the account that owns the cluster always retains full access to its own "
            "resources, regardless of resource-based policy conditions, including VPC source restrictions.",
            "Resource-based policies don't restrict access for the root user.",
        ),
    },
}
SOURCES = tuple(dict.fromkeys([*PAGES, *(entry["actionsOn"] for entry in PAGES.values() if "actionsOn" in entry),
                               *(entry["page"] for entry in (*UNSUPPORTING.values(), *GIVING_ONLY.values(),
                                                              *UNRESTRICTING.values())),
                               *(entry["listedOn"] for entry in GIVING_ONLY.values() if "listedOn" in entry)]))
# What --verify compares, the file's date aside.
FIELDS = (REQUIREMENTS, GRANTED, NOT_EFFECTIVE, UNSUPPORTED, GIVEN_ONLY, ROOT_UNRESTRICTED)
PARAGRAPH = re.compile(r"<p>(.*?)</p>", re.S)
# The services table: the column giving whether a service's resources take a resource-based policy.
COLUMN = "Resource-based policies"
TABLE = re.compile(r"<table\b[^>]*>(.*?)</table>", re.S)
ROW = re.compile(r"<tr\b[^>]*>(.*?)</tr>", re.S)
HEADING = re.compile(r"<th\b[^>]*>(.*?)</th>", re.S)
CELL = re.compile(r"<td\b[^>]*>(.*?)</td>", re.S)
ITEM = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
# The sentence of a page saying which permission a type's policy does not give.
NOT_EFFECTIVE_SENTENCE = re.compile(r"^The (\S+:\S+) permission is not effective in a ")
# The sentence of the same page saying the principals a grant names need no permission to do what it does.
BY_GRANT_SENTENCE = re.compile(r"^Principals specified in the grant can .+ without the (\S+:\S+) permission\.$")
# The sentence of a page saying which actions a type's policy gives on it.
ALL_ACTIONS_SENTENCE = re.compile(r"to allow all actions \((\S+:\*)\) on the ")


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,)])", r"\1", plain).replace("( ", "(")


def paragraph(url: str, page: str, says: tuple[str, ...]) -> str:
    """The one paragraph of the page saying every one of `says`."""
    found = [words for words in (text(body) for body in PARAGRAPH.findall(page)) if all(said in words for said in says)]
    if len(found) != 1:
        raise ValueError(f"{url} says {list(says)} in {len(found)} paragraphs, not one: its wording changed")
    return found[0]


def row_value(url: str, page: str, row: str) -> str:
    """What the one row of the page's one services table naming `row` gives in its resource-based policies column."""
    tables = [table for table in TABLE.findall(page) if COLUMN in [text(head) for head in HEADING.findall(table)]]
    if len(tables) != 1:
        raise ValueError(f"{url} has {len(tables)} tables with a {COLUMN} column, not one: its layout changed")
    headings = [text(head) for head in HEADING.findall(tables[0])]
    rows = [cells for cells in ([text(cell) for cell in CELL.findall(each)] for each in ROW.findall(tables[0]))
            if cells and cells[0] == row]
    if len(rows) != 1:
        raise ValueError(f"{url} has {len(rows)} rows for {row}, not one: its wording changed")
    if len(rows[0]) != len(headings):
        raise ValueError(f"{url} gives {row} {len(rows[0])} cells under {len(headings)} headings: its layout changed")
    return rows[0][headings.index(COLUMN)]


def listed_after(url: str, page: str, says: str) -> list[str]:
    """The items of the list following the one paragraph of the page saying `says` and nothing else."""
    found = [match for match in PARAGRAPH.finditer(page) if text(match.group(1)) == says]
    if len(found) != 1:
        raise ValueError(f"{url} says {says!r} in {len(found)} paragraphs, not one: its wording changed")
    listed = re.match(r"\s*(?:<div\b[^>]*>\s*)?<ul\b[^>]*>(.*?)</ul>", page[found[0].end():], re.S)
    if listed is None or re.search(r"<ul\b", listed.group(1)):
        raise ValueError(f"{url} follows {says!r} with no list of its own: its layout changed")
    items = [text(item) for item in ITEM.findall(listed.group(1))]
    if not items or not all(re.fullmatch(r"[A-Za-z0-9]+", item) for item in items):
        raise ValueError(f"{url} lists {items} after {says!r}, not operations")
    return items


def unsupported(fetch, request_resources: dict) -> list[dict]:
    """Each service whose resources take no resource-based policy, with what its page says, which must be a namespace
    the IAM request resources table gives ARN formats of."""
    entries = []
    for namespace, source in UNSUPPORTING.items():
        url = source["page"]
        known_namespace(url, namespace, request_resources)
        entry = {"namespace": namespace, "page": url}
        if "row" in source:
            value = row_value(url, fetch(url), source["row"])
            if value != "No":
                raise ValueError(f"{url} gives {source['row']} {value!r} {COLUMN}, not No")
            entry.update(row=source["row"], column=COLUMN, value=value)
        else:
            entry.update(paragraph=paragraph(url, fetch(url), source["says"]), says=list(source["says"]))
        entries.append(entry)
    return entries


def root_unrestricted(fetch, request_resources: dict) -> list[dict]:
    """Each service whose resource-based policies do not restrict the root of the account owning the resource, with
    the paragraph of its page saying so, which must be a namespace the IAM request resources table gives ARN formats
    of."""
    entries = []
    for namespace, source in UNRESTRICTING.items():
        url = source["page"]
        known_namespace(url, namespace, request_resources)
        entries.append({"namespace": namespace, "page": url, "paragraph": paragraph(url, fetch(url), source["says"]),
                        "says": list(source["says"])})
    return entries


def known_namespace(url: str, namespace: str, request_resources: dict) -> None:
    """Refuses a page read for a namespace the IAM request resources table gives no ARN format of."""
    if namespace not in formats(request_resources):
        raise ValueError(f"{url} is read for {namespace}, which the IAM request resources table gives no ARN "
                         f"format of")


def given_only(fetch, request_resources: dict, routed: dict[str, dict] | None = None) -> list[dict]:
    """Each service whose resource-based policy gives only the actions its page lists, each the action the IAM request
    resources table authorizes the listed operation as, or the APIs the page it links lists (`linked_actions`)."""
    operations = request_resources.get("operations", {})
    entries = []
    for namespace, source in GIVING_ONLY.items():
        url = source["page"]
        if "listedOn" in source:
            entries.append(linked_actions(namespace, source, fetch, operations,
                                          routed_sources() if routed is None else routed))
            continue
        actions = []
        for item in listed_after(url, fetch(url), source["says"]):
            operation = operations.get(f"{namespace}:{item}")
            if operation is None or not operation.get("action"):
                raise ValueError(f"{url} lists {item}, which the IAM request resources table has no {namespace} "
                                 f"operation of")
            actions.append(operation["action"])
        entries.append({"namespace": namespace, "page": url, "paragraph": source["says"], "actions": actions})
    return entries


def linked_actions(namespace: str, source: dict, fetch, operations: dict, routed: dict[str, dict]) -> dict:
    """The one paragraph of the page saying `says`, whose one link must be to the page listing the APIs, and the action
    of each API that page lists: the action the vendored file of an endpoint whose routes a fetcher vendors
    (`routed`, regen_rest_routes.routed_sources) authorizes the API's page as, which must be one of the namespace the
    IAM request resources table has."""
    url, says, listed_on = source["page"], source["says"], source["listedOn"]
    found = [match.group(1) for match in PARAGRAPH.finditer(fetch(url)) if says in text(match.group(1))]
    if len(found) != 1:
        raise ValueError(f"{url} says {says!r} in {len(found)} paragraphs, not one: its wording changed")
    links = re.findall(r'<a href="(https://[^"#]+)"', found[0])
    if links != [listed_on]:
        raise ValueError(f"{url} links {links} where it says {says!r}, not {listed_on}: its wording changed")
    authorized = {api["page"]: api["action"] for vendored in routed.values()
                  for api in vendored["authorized"].get("apis", [])}
    actions = []
    for name, page in source["lists"](fetch(listed_on)):
        action = authorized.get(page)
        if action is None or not action.startswith(namespace + ":") or action not in operations:
            raise ValueError(f"{listed_on} lists {name}, whose page no endpoint's vendored routes authorize as a "
                             f"{namespace} action the IAM request resources table has")
        actions.append(action)
    return {"namespace": namespace, "page": url, "paragraph": text(found[0]), "listedOn": listed_on,
            "actions": actions}


def formats(document: dict) -> dict[str, dict[str, str]]:
    return document.get("arnFormats", {})


def not_effective_action(url: str, says: tuple[str, ...], resource_type: str, request_resources: dict) -> str:
    """The permission `says` gives as one the type's policy does not give, which must be one the IAM request resources
    table has an operation of `resource_type` ask for."""
    actions = [found.group(1) for found in map(NOT_EFFECTIVE_SENTENCE.match, says) if found]
    if len(actions) != 1:
        raise ValueError(f"{url} names {len(actions)} permissions a policy does not give, not one")
    operation = request_resources.get("operations", {}).get(actions[0], {})
    if resource_type not in operation.get("types", []):
        raise ValueError(f"{url} says {actions[0]} is not effective in a policy of {resource_type}, which no "
                         f"operation the IAM request resources table has asks {actions[0]} on")
    return actions[0]


def required_actions(grant: dict, fetch) -> dict:
    """The actions the type's policy must allow, all of its namespace's (`kms:*`), with the paragraph of the page
    saying the policy gives them."""
    url, says = grant["actionsOn"], grant["actionsSay"]
    said = paragraph(url, fetch(url), (says,))
    named = ALL_ACTIONS_SENTENCE.findall(says)
    if named != [f"{grant['namespace']}:*"]:
        raise ValueError(f"{url} is read for the actions of {grant['namespace']}, and says {named}")
    return {"actions": named[0], "actionsPage": url, "actionsParagraph": said}


def given_by_grant(url: str, says: tuple[str, ...], action: str) -> bool:
    """Whether `says` gives `action`, the permission it speaks of, to the principals a grant names without it."""
    actions = [found.group(1) for found in map(BY_GRANT_SENTENCE.match, says) if found]
    if actions not in ([], [action]):
        raise ValueError(f"{url} gives those a grant names {actions}, not {action}, which no policy gives")
    return bool(actions)


def build(fetch, request_resources: dict | None = None, routed: dict[str, dict] | None = None) -> dict:
    if request_resources is None:
        request_resources = json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))
    known = formats(request_resources)
    sections: dict[str, list[dict]] = {section: [] for section in FIELDS}
    for url, grant in PAGES.items():
        namespace = grant["namespace"]
        said = paragraph(url, fetch(url), grant["says"])
        for resource_type in grant["resourceTypes"]:
            if resource_type not in known.get(namespace, {}):
                raise ValueError(f"{url} is granted for {namespace}'s {resource_type}, which the IAM request "
                                 f"resources table gives no ARN format")
            entry = {
                "namespace": namespace,
                "resourceType": resource_type,
                "page": url,
                "paragraph": said,
                "says": list(grant["says"]),
            }
            if grant["section"] == NOT_EFFECTIVE:
                entry["action"] = not_effective_action(url, grant["says"], resource_type, request_resources)
                entry["givenByGrant"] = given_by_grant(url, grant["says"], entry["action"])
            if grant["section"] == REQUIREMENTS:
                entry.update(required_actions(grant, fetch))
            sections[grant["section"]].append(entry)
    sections[UNSUPPORTED] = unsupported(fetch, request_resources)
    sections[GIVEN_ONLY] = given_only(fetch, request_resources, routed)
    sections[ROOT_UNRESTRICTED] = root_unrestricted(fetch, request_resources)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "By the Service Reference's namespace and type, with the paragraph of the AWS page saying so, "
                    "copied as it stands: each resource type whose own policy must allow a request, which identity "
                    "policies cannot grant without it within the account either, with the actions its policy gives "
                    "(requirements); each whose grants allow their grantees what policies do not (grants); each "
                    "permission a type's policy does not give, and whether a grant gives it to the principals it "
                    "names (notEffective); by the Service Reference's namespace, each service whose resources "
                    "take no resource-based policy, with its page's sentence or its row of the IAM User Guide's "
                    "table (unsupported); each service whose resource-based policy gives only the actions its "
                    "page lists (givenOnly); and each service whose resource-based policies do not restrict the root "
                    "of the account owning the resource (rootUnrestricted).",
        },
        **sections,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS pages", None,
                                lambda built: ", ".join(f"{len(built[section])} {section}" for section in FIELDS))


if __name__ == "__main__":
    sys.exit(main())
