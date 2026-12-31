#!/usr/bin/env python3
"""Vendor the resource of another service each Amazon S3 condition key holds the ARN of into
tools/aws/sources/s3-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives PutObject, CopyObject and CreateMultipartUpload the key
`s3:x-amz-server-side-encryption-aws-kms-key-id`, typed as an ARN, and the request header of that name gives it, but
botocore documents the header as the KMS key "ID (Key ID, Key ARN, or Key Alias)". The Service Authorization
Reference's table of the keys S3 defines names the key without saying whose ARN it holds:

    s3:x-amz-server-side-encryption-aws-kms-key-id  Filters access by AWS KMS customer managed CMK for server-side
                                                    encryption

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazons3.html

The S3 user guide's page on SSE-KMS says it, with the format of that ARN, and says the key S3 uses is the one the policy
is checked on:

    To require that a particular AWS KMS key be used to encrypt the objects in a bucket, you can use the
    s3:x-amz-server-side-encryption-aws-kms-key-id condition key. To specify the KMS key, you must use a key Amazon
    Resource Name (ARN) that is in the arn:aws:kms:region:acct-id:key/key-id format.

    Regardless, the AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS key ID in the
    policy, otherwise Amazon S3 denies the request.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/UsingKMSEncryption.html

The format's service (`kms`) is a service the reference lists by its prefix, whose page gives the resource type whose
ARN the format is:

    AWS Key Management Service (kms)

    https://docs.aws.amazon.com/service-authorization/latest/reference/reference_policies_actions-resources-contextkeys.html

    key  arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html

The guide's page on S3 and IAM says, of every S3 key at once, what in a request gives it, and gives an example of a
key a query parameter gives:

    Each Amazon S3 condition key maps to the same name request header allowed by the API on which the condition can be
    set. Amazon S3-specific condition keys dictate the behavior of the same name request headers. For example, the
    condition key s3:VersionId used to grant conditional permission for the s3:GetObjectVersion permission defines
    behavior of the versionId query parameter that you set in a GET Object request.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/security_iam_service-with-iam.html

The guide's page on enforcing conditional writes says which operations a key exempts from a policy that requires the
conditional headers, which requests such a policy refuses without them, and gives the policies, whose statements
condition on the key's value:

    For multipart uploads you must specify the s3:ObjectCreationOperation condition key to exempt the
    CreateMultipartUpload, UploadPart, and UploadPartCopy operations, as these APIs don't accept conditional headers.

    CopyObject requests without an If-None-Match or If-Match HTTP header fail with a 403 Access Denied error.

    All PutObject and CompleteMultipartUpload requests to the specified bucket must include the if-match header to
    succeed.

    This policy also sets the s3:ObjectCreationOperation condition key which allows for multipart uploads using the
    CreateMultipartUpload, UploadPart, and UploadPartCopy APIs.

    "Effect": "Allow", ... "Condition": {"Bool": {"s3:ObjectCreationOperation": "false"}}
    "Effect": "Deny", ... "Condition": {"Null": {"s3:if-match": "true"}, "Bool": {"s3:ObjectCreationOperation": "true"}}

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes-enforce.html

The guide's page of example bucket policies says which permission's requests a key restricts the optional fields of,
and links the request member listing them in the API reference, on the page of the operation it belongs to:

    Some object metadata fields in S3 Inventory report configurations are optional, meaning that they're available by
    default but they can be restricted when you grant a user the s3:PutInventoryConfiguration permission. You can
    control whether users can include these optional metadata fields in their reports by using the
    s3:InventoryAccessibleOptionalFields condition key. For a list of the optional metadata fields available in S3
    Inventory, see OptionalFields in the Amazon Simple Storage Service API Reference.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/example-bucket-policies.html

This script copies, for each S3 key the guide gives such a format, the key's row, the format and the two sentences,
the service's name and prefix, and the one resource type whose ARN the format is, each its own variable standing for
a part the guide marks as a placeholder, with that ARN. A key the reference's table does not give, a format of a
service whose page this script does not read, or a format that is the ARN of no type, of several, or of one of more
than one variable of its own, fails the run, as does a page saying the sentences in other words. It copies the three
sentences of the page on S3 and IAM too, with the service the first names, the location it names, and the key, the
action, the query parameter and the request the example names, the key as the reference's table spells it; a service
other than the one of the reference's page, or an example key the table does not give, fails the run. It copies the
sentences of the page on enforcing conditional writes as well, with the value each operation gives the key they name:
the exempted operations the value its policies' Allow statements condition on, which the notes say allow them, and
the operations whose requests it says must carry a conditional header, or fail without one, the value of the Deny
statement refusing a request that carries none. A key the reference's table does not give, a sentence or a note
naming another key or other operations, an operation given two values, or statements giving the key other than one
value each way fails the run. It copies the example bucket policies page's sentences on the optional fields too, with
the key, the permission and the member they name and the operation whose API reference page the member's link opens;
a key the reference's table does not give, or a link to another page than an operation's request body, fails the
run.
Nothing in the
output is written by hand; regen_request_condition_keys.py reads it to give the key the ARN of the resource that
service finds by what the request gives, and to read every S3 key from a header, or a query parameter, of its name.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/"
PAGE = REFERENCE + "list_amazons3.html"
GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/UsingKMSEncryption.html"
INDEX = REFERENCE + "reference_policies_actions-resources-contextkeys.html"
# The page of each other service a format of GUIDE names, all read before the file is built.
SERVICE_PAGES = (REFERENCE + "list_kms.html",)
# The guide's page on S3 and IAM, saying what in a request gives every S3 key.
NAMED_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/security_iam_service-with-iam.html"
ENFORCE_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes-enforce.html"
POLICIES_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/example-bucket-policies.html"
PAGES = (PAGE, GUIDE, INDEX, *SERVICE_PAGES, NAMED_PAGE, ENFORCE_PAGE, POLICIES_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "sameName")

KEY_RE = re.compile(r"^s3:[A-Za-z0-9-]+$")
# The guide's sentence giving a key the format of the ARN a policy names it by, its placeholders marked replaceable.
FORMAT_RE = re.compile(
    r'you can use the <code class="code">(?P<key>s3:[A-Za-z0-9-]+)</code> condition key\. (?P<sentence>To specify the '
    r'KMS key, you must use a key Amazon Resource Name \(ARN\) that is in the <code class="code">'
    r'(?P<format>(?:[^<]|<code class="replaceable">[^<]+</code>)+)</code> format\.)')
# The guide's sentence saying the key S3 uses is the one checked against the policy.
USED_RE = re.compile(r"Regardless, the AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS "
                     r"key ID in the policy, otherwise Amazon S3 denies the request\.")
PLACEHOLDER_RE = re.compile(r'<code class="replaceable">([^<]+)</code>')
# The page on S3 and IAM's sentences: each key of a service is what the request member of its name, at a location,
# gives; the keys dictate the behaviour of those members; and the example, a key of an action a request's query
# parameter of its name gives.
SAME_NAME_RE = re.compile(r"Each (?P<service>[A-Z][A-Za-z0-9 ]*?) condition key maps to the same name request "
                          r"(?P<location>header) allowed by the API on which the condition can be set\.")
BEHAVIOUR_RE = re.compile(r"(?P<service>[A-Z][A-Za-z0-9 ]*?)\S?specific condition keys dictate the behavior of "
                          r"the same name request headers\.")
EXAMPLE_RE = re.compile(r"For example, the condition key (?P<key>[a-z0-9-]+:[A-Za-z0-9-]+) used to grant "
                        r"conditional permission for the (?P<action>[a-z0-9-]+:[A-Za-z0-9]+) permission defines "
                        r"behavior of the (?P<parameter>[A-Za-z0-9-]+) query parameter that you set in a "
                        r"(?P<request>[A-Z]+ [A-Za-z ]+?) request\.")
# Each service the reference lists, by its page, its name and its prefix.
# The page on enforcing conditional writes: the operations a key exempts, the note saying its policies allow them, the
# requests a policy refuses without a conditional header, and the policies themselves.
OPERATIONS = r"[A-Z][A-Za-z]+(?:, [A-Z][A-Za-z]+)*,? and [A-Z][A-Za-z]+"
EXEMPT_RE = re.compile(r"For multipart uploads you must specify the (?P<key>s3:[A-Za-z]+) condition key to exempt the "
                       rf"(?P<operations>{OPERATIONS}) operations, as these APIs don't accept conditional headers\.")
ALLOWS_RE = re.compile(r"This policy also sets the (?P<key>s3:[A-Za-z]+) condition key which allows for multipart "
                       rf"uploads using the (?P<operations>{OPERATIONS}) APIs\.")
BOUND_RE = re.compile(rf"All (?P<operations>{OPERATIONS}|[A-Z][A-Za-z]+) requests to the specified bucket must include "
                      r"the (?P<header>if-(?:none-)?match) header to succeed\.")
REFUSED_RE = re.compile(r"(?P<operations>[A-Z][A-Za-z]+) requests without an If-None-Match or If-Match HTTP header fail "
                        r"with a 403 Access Denied error\.")
# The example bucket policies page's sentences on the optional fields of a permission's requests, the member listing
# them linked to the request body on its operation's page of the API reference.
OPTIONAL_FIELDS_RE = re.compile(
    r"(?P<permission>Some object metadata fields in S3 Inventory report configurations are optional, meaning that "
    r"they're available by default but they can be restricted when you grant a user the "
    r'<code class="code">(?P<action>s3:[A-Za-z]+)</code> permission\.) (?P<sentence>You can control whether users can '
    r'include these optional metadata fields in their reports by using the <code class="code">(?P<key>s3:[A-Za-z]+)'
    r"</code> condition key\.) (?P<listed>For a list of the optional metadata fields available in S3 Inventory, see "
    r'<a href="https://docs\.aws\.amazon\.com/AmazonS3/latest/API/API_(?P<operation>[A-Za-z]+)\.html'
    r'#API_(?P=operation)_RequestBody">(?P<member>[A-Za-z]+)</a> in the <em>Amazon Simple Storage Service API '
    r"Reference</em>\.)")
POLICY_RE = re.compile(r'<pre class="programlisting"[^>]*>.*?<code[^>]*>(?P<policy>.*?)</code>\s*</pre>', re.S)
SERVICE_RE = re.compile(r'<a href="\./(?P<page>list_[a-z0-9-]+\.html)">(?P<name>[^<(]+?) \((?P<prefix>[a-z0-9-]+)\)</a>')
# The prefix a service's page gives itself.
PREFIX_RE = re.compile(r'service prefix: <code class="code">(?P<prefix>[a-z0-9-]+)</code>')
# A resource type, as the first cell of a row of a page's table of resource types names it, and a variable of its ARN;
# the partition, Region and account are no resource's own.
TYPE_RE = re.compile(r"^[a-z][A-Za-z0-9-]*$")
VARIABLE_RE = re.compile(r"\$\{(?P<name>[A-Za-z]+)\}")
PLACED = {"Partition", "Region", "Account"}


def typed(page: str, url: str, value: str) -> list[tuple[str, str]]:
    """Each resource type of a service's page whose ARN `value` is, each variable standing for any value that holds no
    `:` or `/`, with its ARN."""
    types = []
    for name, arn in key_rows(page, TYPE_RE, url):
        pattern = "".join(re.escape(part) if index % 2 == 0 else "[^:/]+"
                          for index, part in enumerate(re.split(r"(\$\{[A-Za-z]+\})", arn)))
        if arn.startswith("arn:") and re.fullmatch(pattern, value):
            types.append((name, arn))
    return types


def same_name(page: str, reference: str, rows: dict[str, str], services: dict[str, tuple[str, str]]) -> dict:
    """What the page on S3 and IAM says in a request gives each key of the service whose reference page is
    `reference`: the request member of the key's name at the location its first sentence names, with the sentences
    and what the example names, its key spelled as the reference's table of keys, `rows`, spells it."""
    named = text(page)
    same, behaviour, example = (pattern.search(named) for pattern in (SAME_NAME_RE, BEHAVIOUR_RE, EXAMPLE_RE))
    if same is None or behaviour is None or example is None:
        raise ValueError(f"{NAMED_PAGE} does not say what in a request gives each key, or gives no example: its "
                         f"layout changed")
    own = PREFIX_RE.search(reference)
    prefix = own.group("prefix") if own else None
    service = services.get(prefix, (None, None))[0]
    if not same.group("service") == behaviour.group("service") == service:
        raise ValueError(f"{NAMED_PAGE} says what gives each key of {same.group('service')}, not of {service}, the "
                         f"service of {PAGE}: their layout changed")
    spelled = {key.lower(): key for key in rows}
    key = spelled.get(example.group("key").lower())
    if key is None or example.group("action").split(":", 1)[0] != prefix:
        raise ValueError(f"{NAMED_PAGE}'s example names {example.group('key')} of {example.group('action')}, not a "
                         f"key {PAGE} gives of an action of {prefix}: their layout changed")
    return {"service": service, "namespace": prefix, "location": same.group("location"),
            "sentence": same.group(0), "behaviourSentence": behaviour.group(0),
            "example": {"key": key, "action": example.group("action"), "parameter": example.group("parameter"),
                        "request": example.group("request"), "sentence": example.group(0)}}


def row_of(key: str, rows: dict[str, str], page: str) -> str:
    """The reference's row of the key `page` names; a key the reference's table does not give fails the run."""
    if key not in rows:
        raise ValueError(f"{page} names {key}, which {PAGE} gives no row: their layout changed")
    return rows[key]


def named_operations(listed: str) -> list[str]:
    """The operations a sentence lists, "A, B, and C" or "A and B"."""
    return [name for name in re.split(r",? and |, ", listed) if name]


def operation_values(page: str, rows: dict[str, str]) -> dict:
    """What the page on enforcing conditional writes says of the key it names: the value each operation gives it, the
    operations it exempts the value its policies' Allow statements condition on, and the operations whose requests
    must carry a conditional header, or fail without one, the value of the Deny statement refusing one carrying none,
    with the sentences saying so."""
    said = re.sub(r" ([,.])", r"\1", text(page))
    exempt, allows = EXEMPT_RE.search(said), list(ALLOWS_RE.finditer(said))
    bound, refused = list(BOUND_RE.finditer(said)), list(REFUSED_RE.finditer(said))
    if exempt is None or not allows or not bound or not refused:
        raise ValueError(f"{ENFORCE_PAGE} does not say which operations a key exempts, that its policies allow them, "
                         f"or which requests must carry a conditional header: its layout changed")
    key = exempt.group("key")
    row = row_of(key, rows, ENFORCE_PAGE)
    exempted = named_operations(exempt.group("operations"))
    if any(note.group("key") != key or named_operations(note.group("operations")) != exempted for note in allows):
        raise ValueError(f"{ENFORCE_PAGE}'s notes allow other operations than the {exempted} it exempts with {key}")
    headers = {f"s3:{found.group('header')}" for found in bound}
    allowed, denied = set(), set()
    for found in POLICY_RE.finditer(page):
        for statement in json.loads(text(found.group("policy")))["Statement"]:
            condition = statement.get("Condition", {})
            value = condition.get("Bool", {}).get(key)
            if value is None:
                continue
            absent = condition.get("Null", {})
            if value not in ("true", "false"):
                raise ValueError(f"{ENFORCE_PAGE} gives {key} the value {value!r}, which a Bool condition does not "
                                 f"take: its layout changed")
            if statement["Effect"] == "Allow":
                allowed.add(value)
            elif statement["Effect"] == "Deny" and absent and set(absent) <= headers \
                    and all(null == "true" for null in absent.values()):
                # A Null condition of "true" holds when the request carries no such header.
                denied.add(value)
            else:
                raise ValueError(f"{ENFORCE_PAGE} denies on {key} other than for a request carrying no header it "
                                 f"names: its layout changed")
    if len(allowed) != 1 or len(denied) != 1 or allowed == denied:
        raise ValueError(f"{ENFORCE_PAGE}'s policies give {key} the values {sorted(allowed)} to allow and "
                         f"{sorted(denied)} to deny, not one of each: its layout changed")
    values = {operation: next(iter(allowed)) for operation in exempted}
    for operation in [named for found in bound + refused for named in named_operations(found.group("operations"))]:
        if values.get(operation, next(iter(denied))) != next(iter(denied)):
            raise ValueError(f"{ENFORCE_PAGE} gives {operation} two values of {key}")
        values[operation] = next(iter(denied))
    return {"key": key, "row": row, "operationValues": dict(sorted(values.items())),
            "exemptSentence": exempt.group(0), "allowsSentence": allows[0].group(0),
            "boundSentences": sorted({found.group(0) for found in bound + refused})}


def optional_fields(page: str, rows: dict[str, str]) -> dict:
    """What the example bucket policies page says of the key restricting the optional fields of a permission's
    requests: the member listing them and the operation whose request body the API reference's link opens, with the
    permission and the sentences saying so."""
    found = list(OPTIONAL_FIELDS_RE.finditer(re.sub(r"\s+", " ", page)))
    if len(found) != 1:
        raise ValueError(f"{POLICIES_PAGE} has {len(found)} passages naming a key for the optional fields of a "
                         f"permission's requests, not one: its layout changed")
    said = found[0]
    key = said.group("key")
    return {"key": key, "row": row_of(key, rows, POLICIES_PAGE), "member": said.group("member"),
            "operations": [said.group("operation")], "action": said.group("action"),
            "sentences": [re.sub(r" ([,.])", r"\1", text(said.group(part)))
                          for part in ("permission", "sentence", "listed")]}


def build(fetch) -> dict:
    services = {found.group("prefix"): (found.group("name"), REFERENCE + found.group("page"))
                for found in SERVICE_RE.finditer(fetch(INDEX))}
    reference = fetch(PAGE)
    rows = dict(key_rows(reference, KEY_RE, PAGE))
    guide = re.sub(r"\s+", " ", fetch(GUIDE))
    used = USED_RE.search(guide)
    if not services or not rows or used is None:
        raise ValueError(f"{INDEX} lists no services, {PAGE} gives no keys, or {GUIDE} does not say the key S3 uses "
                         f"is the one the policy names: their layout changed")
    keys = []
    for found in FORMAT_RE.finditer(guide):
        key = found.group("key")
        if key not in rows:
            raise ValueError(f"{GUIDE} gives {key} a format, which {PAGE} gives no row: their layout changed")
        policy_format = text(PLACEHOLDER_RE.sub(r"\1", found.group("format")))
        prefix = policy_format.split(":")[2] if policy_format.count(":") >= 5 else None
        if prefix not in services:
            raise ValueError(f"{GUIDE} gives {key} the format {policy_format}, of no service {INDEX} lists")
        service, url = services[prefix]
        if url not in SERVICE_PAGES:
            raise ValueError(f"{GUIDE} gives {key} the ARN of a resource of {service}, whose page {url} this script "
                             f"does not read: add it to SERVICE_PAGES")
        other = fetch(url)
        given = PREFIX_RE.search(other)
        if given is None or given.group("prefix") != prefix:
            raise ValueError(f"{url} gives itself the prefix {given and given.group('prefix')}, not {prefix} as "
                             f"{INDEX} does: their layout changed")
        resources = typed(other, url, policy_format)
        own = [variable for variable in VARIABLE_RE.findall(resources[0][1]) if variable not in PLACED] \
            if resources else []
        if len(resources) != 1 or len(own) != 1:
            raise ValueError(f"{url} gives {len(resources)} resource types whose ARN {GUIDE}'s format for {key}, "
                             f"{policy_format}, is, not one ending in one variable: their layout changed")
        keys.append({"key": key, "service": service, "namespace": prefix, "type": resources[0][0],
                     "arn": resources[0][1], "row": rows[key], "policyFormat": policy_format,
                     "formatSentence": text(PLACEHOLDER_RE.sub(r"\1", found.group("sentence"))),
                     "usedSentence": used.group(0)})
    if not keys:
        raise ValueError(f"{GUIDE} gives no key the format of an ARN: its layout changed")
    keys.append(operation_values(fetch(ENFORCE_PAGE), rows))
    keys.append(optional_fields(fetch(POLICIES_PAGE), rows))
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each S3 key the S3 user guide gives the format of the ARN a policy names it by, with the key's row "
                    "of the Service Authorization Reference's table of condition keys, the guide's sentence giving "
                    "the format and its sentence saying the key S3 uses is the one the policy is checked on, the "
                    "service of the format's prefix as the reference's list gives it, and the resource type whose ARN "
                    "the format is, its page's table of resource types naming it with its ARN, each copied as it "
                    "stands; and the S3 and IAM page's sentences saying each key of the service is what the request "
                    "member of its name at a location gives, with that service, its prefix and the location, and "
                    "their example's key, action, query parameter and request; and the conditional writes page's "
                    "sentences naming the operations its key exempts, which its policies' Allow statements on the key "
                    "allow, and the requests that must carry a conditional header, which its Deny statement on the "
                    "key refuses without one, with the value those statements give the key for each operation.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
        "sameName": same_name(fetch(NAMED_PAGE), reference, rows, services),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, given in the order of PAGES, now give something other than the vendored file, its date
    aside: what regen_request_condition_keys.py --verify asks of every condition source."""
    read = dict(zip(PAGES, pages))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the S3 user guide",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
