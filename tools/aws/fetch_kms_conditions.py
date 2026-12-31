#!/usr/bin/env python3
"""Vendor what the Service Authorization Reference and the KMS developer guide say each KMS condition key holds into
tools/aws/sources/kms-condition-keys.json, a source of the request condition key table.

AWS's Service Reference lists the keys each KMS action takes, and botocore models each request, but neither says what
a key holds when no request member is named as it is. The Service Authorization Reference's table of the keys KMS
defines says it in words:

    kms:CallerAccount  Filters access to specified AWS KMS operations based on the AWS account ID of the caller. You
    can use this condition key to allow or deny access to all IAM users and roles in an AWS account in a single policy
    statement

    kms:EncryptionContext:${EncryptionContextKey}  Filters access to a symmetric AWS KMS key based on the encryption
    context in a cryptographic operation. This condition evaluates the key and value in each key-value encryption
    context pair

    kms:EncryptionContextKeys  Filters access to a symmetric AWS KMS key based on the encryption context in a
    cryptographic operation. This condition key evaluates only the key in each key-value encryption context pair

    kms:KeySpec  Filters access to an API operation based on the KeySpec property of the AWS KMS key that is created
    by or used in the operation. Use it to qualify authorization of the CreateKey operation or any operation that is
    authorized for a KMS key resource

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html

The developer guide's page of KMS condition keys gives each key a section, with a table of the operations it applies to,
and says in words which parameter of the request it reads, where it is not named as the key:

    You can use this condition key to control access to the GenerateDataKeyPair and GenerateDataKeyPairWithoutPlaintext
    operations based on the value of the KeyPairSpec parameter in the request.

    You can use this condition key to limit the values that principals can specify in the PendingWindowInDays parameter
    of a ScheduleKeyDeletion request.

    You can use this condition key to control access to the CreateGrant operation based on the SourceArn value in the
    Constraints parameter of the request.

    To satisfy this condition, the value of the KeyId parameter in the request must be a matching alias name or alias
    ARN. [...] the value of the KeyId parameter in the request is alias/finance-key or an alias ARN with that alias
    name, such as arn:aws:kms:us-west-2:111122223333:alias/finance-key.

    The grant constraint can be one of two types: EncryptionContextEquals or EncryptionContextSubset. You can use this
    condition key to check that the request contains one type or the other.

    If the request doesn't include the PolicyName parameter, the value of the condition key is default.

    You can use this condition key to control access to the ReEncrypt operation based on whether the request specifies
    a destination KMS key that is the same one used for the original encryption.

    The kms:TrailingDaysWithoutKeyUsage condition key represents the number of trailing days without cryptographic
    operations on a KMS key, [...] The trailing days value is always rounded down. [...] For keys created on or after
    the TrackingStartDate that have not been used since tracking started: Formula: Present Date - KeyCreationDate [...]
    For keys that have been used since tracking started, irrespective of when the key was created: Formula: Present
    Date - Timestamp of KeyLastUsage

    https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html

The guide's page on a key's last usage lists the operations whose use the record those formulas read holds, and says
which of them records its use for two keys:

    Only the following successful cryptographic operations are tracked and recorded for reporting the last usage
    information. [...] The ReEncrypt operation uses two keys: a source key for decryption and a destination key for
    encryption. Last usage information is recorded for both keys independently [...]

    https://docs.aws.amazon.com/kms/latest/developerguide/monitoring-keys-determining-usage.html

This script copies every row of the reference's table of condition keys as it stands (`rows`), and what a row says its
key holds where no request member is named as the key (`keys`): a key "based on the AWS account ID of the caller" holds
the caller's account (`callerAccount`), and a key that "evaluates only the key in each key-value <pair> pair" holds the
key of each pair the key whose row says it "evaluates the key and value in each key-value <pair> pair" is read from
(`keysOf`). From the guide it reads, for each key whose section names the parameter it reads (`member`), with the
operations its sentence names, or else every operation its table gives (`operations`):

  - a parameter whose value has to be "a matching <kind> name or <kind> ARN", where the key holds the name: the start
    of the name its example gives, up to its first slash (`prefix`, `alias/`);
  - the types a request "contains one type or the other" of, where the key holds the name of each type the request
    has (`names`), the member holding them left to the request's model;
  - the value of the key when the request does not include the parameter (`default`), and, where the section says
    "These operations use only [...] the <value> algorithm" of the operations its table gives beyond the ones its
    sentence names, those operations, which always give the key that value (`always`).

And for a key whose section reads no parameter but whether the request specifies a resource "that is the same one
used for" another, with the operations its sentence names, that the key holds whether the resources the operation is
checked on are the same one (`same`), which ones being left to the request resource table. For a key whose section
says it "represents the number of trailing <unit>s" since a date, with the operations its sentence names, the unit, the
way the value is rounded, and each formula giving the date: the member of a record it takes the date from, whether it
is for a key that "have been used since tracking started" or for one that has not, and, for the latter, whether the key
was created on or after, or before, the date it compares the creation with (`since`), which record being left to the
request condition key table; with the operations the page on a key's last usage lists as those whose use is tracked,
and each it says uses two keys, recording its use for both (`tracked`).

And for a key whose row says it holds what is "associated with the AWS KMS key" an operation is authorized for, the
kind of thing it names, and what of each the key holds, which the key's section of the guide says a policy names it by
(`associations`):

    kms:ResourceAliases  Filters access to specified AWS KMS operations based on aliases associated with the AWS KMS
    key

    To specify the alias in this policy condition, use an alias name, such as alias/project-alpha, or an alias name
    pattern, such as alias/*test*. You cannot specify an alias ARN in the value of this condition key.

The guide's page on creating a kind of KMS key names the key that allows or denies creating it, the operation and the
value of the parameter that create it, and AWS's sample of that request with the KMS key it answers:

    You can use the kms:MultiRegionKeyType condition key to allow or deny permission to create multi-Region primary
    keys. [...] To create a multi-Region primary key, use the CreateKey operation. Use the MultiRegion parameter with a
    value of True. [...] $ aws kms create-key --multi-region { "KeyMetadata": { [...] "MultiRegionConfiguration": {
    "MultiRegionKeyType": "PRIMARY", [...]

    https://docs.aws.amazon.com/kms/latest/developerguide/create-primary-keys.html

For a key whose row says it holds a property of the KMS key an operation creates, it reads that the key holds the value
the sample answers for that property on a request giving that parameter that value (`given`, `value`), with the
operation and the parameter (`operations`, `member`): `kms:MultiRegionKeyType` is PRIMARY on a CreateKey whose
MultiRegion is True. The sample's command has to be the operation's, giving the parameter as a flag, and its answer one
value of the property.

A key read from the KMS key an operation acts on, a property or what is associated with it, also keeps the policy type
its section's table gives it on "KMS key resource operations" (`policyType`): "Key policies and IAM policies" for a
property, "IAM policies only" for `kms:ResourceAliases`. A table gives one type for all its operations, or one for each.

The guide's page on ABAC gives, in a table, the policy type each condition key on tags or aliases is read in and the
operations it applies to (`abac`), the global keys on tags among them, which the reference's table of the keys KMS
defines does not list:

    ABAC condition key  Description                                     Policy type      AWS KMS operations
    aws:ResourceTag     Tag (key and value) on the KMS key matches the  IAM policy only  KMS key resource operations
                        tag (key and value) or tag pattern in the
                        policy

    https://docs.aws.amazon.com/kms/latest/developerguide/abac.html

Each row is kept as it stands, the footnote marks aside, its operations one item each.

The guide's section on `kms:CallerAccount` gives a statement of the key policy of an AWS managed key, and its section
on `kms:ViaService` says what every AWS managed key's policy holds, then lists each service's ViaService name:

    For example, the following key policy statement demonstrates how to use the kms:CallerAccount condition key. This
    policy statement is in the key policy for the AWS managed key for Amazon EBS. [...] { "Sid": "Allow access through
    EBS for all principals in the account that are authorized to use EBS", "Effect": "Allow", "Principal": {"AWS":
    "*"}, "Condition": { "StringEquals": { "kms:CallerAccount": "111122223333", "kms:ViaService":
    "ec2.us-west-2.amazonaws.com" } }, "Action": [ ... ], "Resource": "*" }

    All AWS managed keys use a kms:ViaService condition key in their key policy document. This condition allows the
    KMS key to be used only for requests that come from the service that created the KMS key.

    Service name                                   AWS KMS ViaService name
    Amazon EC2 Systems Manager (SSM)               ssm.AWS_region.amazonaws.com

and the guide's page on its concepts names the service of each AWS managed key in its alias:

    You can also identify AWS managed keys by their aliases, which have the format aws/service-name, such as
    aws/redshift.

    https://docs.aws.amazon.com/kms/latest/developerguide/concepts.html

It copies the statement, the sentences saying whose it is and what every AWS managed key's policy holds, the alias
format, and each row of the table as it stands (`managedKeys`).

A key's section of the guide says when the key applies only to a call an AWS service makes for a principal, and, for a
Boolean one, the value its example statement allows integrated services with:

    Allows or denies permission for the CreateGrant, ListGrants, or RevokeGrant operations only when an AWS service
    integrated with AWS KMS calls the operation on the user's behalf. This condition key only applies for Forward
    access sessions. [...] It allows AWS services that are integrated with AWS KMS, such as Amazon EBS, to create
    grants on this KMS key on behalf of the specified principal. [...]
    "Condition": { "Bool": { "kms:GrantIsForAWSResource": true } }

Each such key (`forwarded`) has the condition type its table gives, the operations its first sentence names, and, for a
Boolean one, the value of its example's `Bool` condition and the sentence saying that statement allows the services.

Each entry keeps the sentences it is read from. Nothing in the output is written by hand;
regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kms_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_kms_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html"
GUIDE = "https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html"
USAGE = "https://docs.aws.amazon.com/kms/latest/developerguide/monitoring-keys-determining-usage.html"
CREATE_PRIMARY = "https://docs.aws.amazon.com/kms/latest/developerguide/create-primary-keys.html"
ABAC = "https://docs.aws.amazon.com/kms/latest/developerguide/abac.html"
CONCEPTS = "https://docs.aws.amazon.com/kms/latest/developerguide/concepts.html"
# The pages, in the order `stale` takes them.
PAGES = (PAGE, GUIDE, USAGE, CREATE_PRIMARY, ABAC, CONCEPTS)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kms-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "rows", "properties", "associations", "abac", "managedKeys", "forwarded")

KEY_RE = re.compile(r"^kms:\S+$")
# The section of the page holding its table of condition keys, after the tables of its actions and resource types.
KEYS_SECTION_RE = re.compile(r'<h2 id="[^"]*-policy-keys">')
CALLER_RE = re.compile(r"\bbased on the AWS account ID of the caller\b")
# A row giving its key a property of the key an operation creates or uses, on any operation authorized for a key.
PROPERTY_RE = re.compile(r"\bbased on the (?P<property>[A-Z]\w+) property of the AWS KMS key (?:that is )?"
                         r"created by or used in the operation\b")
ANY_KEY_RE = re.compile(r"\bany operation that is authorized for a KMS key\b")
# A row naming a property of the key at all, which PROPERTY_RE must then read whole.
PROPERTY_MENTION_RE = re.compile(r"\bproperty of the AWS KMS key\b")
# A row giving its key the things of a kind associated with the key an operation is authorized for, and a row naming
# such things at all, which ASSOCIATED_RE must then read whole.
ASSOCIATED_RE = re.compile(r"\bbased on (?P<plural>[a-z]+) associated with the AWS KMS key\b")
ASSOCIATED_MENTION_RE = re.compile(r"\bassociated with the AWS KMS key\b")
# Where the key's section of the guide says what of each such thing a policy names it by: "use an alias name".
HELD_RE = re.compile(r"^To specify the (?P<kind>[a-z]+) in this policy condition, use an? (?P=kind) (?P<held>[a-z]+)\b")
KEYS_ONLY_RE = re.compile(r"\bevaluates only the key in each key-value (?P<pair>[a-z]+(?: [a-z]+)*) pair\b")
KEY_AND_VALUE = r"\bevaluates the key and value in each key-value {pair} pair\b"

# The guide's section of a key: its heading names the key, and its table's fourth column the operations it applies to.
GUIDE_SECTION_RE = re.compile(r'<h2 id="conditions-kms-[^"]*">(?P<key>[^<]*)</h2>(?P<body>.*?)(?=<h2 |\Z)', re.S)
TABLE_RE = re.compile(r"<table.*?</table>", re.S)
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z]+$")
# The operations of a table every operation authorized for a KMS key stands for.
RESOURCE_OPERATIONS = "KMS key resource operations"
# The page on creating a kind of KMS key: the key allowing or denying it, and the operation and parameter value making
# it.
PERMIT_CREATE_RE = re.compile(r"\bYou can use the (?P<key>kms:\w+) condition key to allow or deny permission to create "
                              r"(?P<kind>[\w-]+(?: [\w-]+)*) keys\.$")
CREATE_WITH_RE = re.compile(r"^To create an? (?P<kind>[\w-]+(?: [\w-]+)*) key, use the (?P<operation>[A-Z]\w+) "
                            r"operation\.$")
PARAMETER_VALUE_RE = re.compile(r"^Use the (?P<member>[A-Z]\w+) parameter with a value of (?P<given>\w+)\.$")
MAIN_BODY_RE = re.compile(r'<h1 class="topictitle".*?(?=<div class="prev-next"|\Z)', re.S)
SAMPLE_RE = re.compile(r"<pre[^>]*>(?P<sample>.*?)</pre>", re.S)
# Where a section names the parameter its key reads.
VALUE_OF_RE = re.compile(r"\bbased on the value of the (?P<member>[A-Z]\w+) parameter\b")
SPECIFY_IN_RE = re.compile(r"\blimit the values that principals can specify in the (?P<member>[A-Z]\w+) parameter of "
                           r"an? (?P<operation>[A-Z]\w+) request\b")
VALUE_IN_RE = re.compile(r"\bbased on the (?P<field>[A-Z]\w+) value in the (?P<member>[A-Z]\w+) parameter of the "
                         r"request\b")
PARAMETER_RE = re.compile(r"\bthe (?P<member>[A-Z]\w+) parameter\b")
MATCHING_RE = re.compile(r"\bthe value of the (?P<member>[A-Z]\w+) parameter in the request must be a matching "
                         r"(?P<kind>[a-z]+) name or (?P=kind) ARN\b")
EXAMPLE_NAME_RE = r"\bis (?P<name>[a-z]+/\S+) or an? {kind} ARN with that {kind} name, such as (?P<arn>arn:\S+?)\.?$"
TYPES_RE = re.compile(r"\bcan be one of \w+ types: (?P<names>[A-Z]\w+(?:, [A-Z]\w+)*,? or [A-Z]\w+)\. You can use this "
                      r"condition key to check that the request contains one type or the other\b")
DEFAULT_RE = re.compile(r"\bIf the request doesn't include the (?P<member>[A-Z]\w+) parameter, the value of the "
                        r"condition key is (?P<value>[\w-]+)\b")
DEFAULT_VALUE_RE = re.compile(r"\bthe (?P<value>[A-Z][A-Z0-9_]+) \w+, which might not be specified in a request "
                              r"because it's the default value\b")
ALWAYS_RE = re.compile(r"\bThese operations use only [^.]* the (?P<value>[A-Z][A-Z0-9_]+) \w+\.")
# Where a section's key holds whether two resources a request names are the same one.
SAME_RE = re.compile(r"\bbased on whether the request specifies an? [a-z]+ [\w ]+? that is the same one used for the "
                     r"[a-z]+ [a-z]+\.")
# Where a section's key holds the number of whole units of time since a date a record of the resource holds.
TRAILING_RE = re.compile(r"\brepresents the number of trailing (?P<unit>[a-z]+)s without\b")
ROUNDED_RE = re.compile(r"\bThe trailing [a-z]+ value is always rounded (?P<rounding>down|up)\.")
CONTROL_RE = re.compile(r"\bto control access to the [A-Z]\w+(?: and [A-Z]\w+)* operations\b")
# The usage page's list of the operations whose use is tracked, and its words of one recording it for two keys.
ABAC_SECTION_RE = re.compile(r'<h2 id="about-abac-kms">(?P<body>.*?)(?=<h2 |\Z)', re.S)
ABAC_COLUMNS = ["ABAC condition key", "Description", "Policy type", "AWS KMS operations"]
ABAC_KEY_RE = re.compile(r"^(?:aws|kms):\S+$")
# What the guide says of an AWS managed key's key policy, and the concepts page of its alias.
MANAGED_STATEMENT_RE = re.compile(r"\bThis policy statement is in the key policy for the AWS managed key for "
                                  r"(?P<service>[A-Z][\w ]+?)\.")
MANAGED_VIA_RE = re.compile(r"\bAll AWS managed keys use a kms:ViaService condition key in their key policy "
                            r"document\. This condition allows the KMS key to be used only for requests that come "
                            r"from the service that created the KMS key\.")
# A key's section saying the key applies only to a call a service makes for a principal, and a sentence naming such
# calls in other words, which is refused.
FORWARDED_ONLY_RE = re.compile(r"^This condition key only applies for Forward access sessions\.$")
FORWARDED_MENTION_RE = re.compile(r"\bForward access sessions?\b", re.I)
# The sentence saying an example statement allows the services integrated with AWS KMS to call for a principal.
ALLOWS_SERVICES_RE = re.compile(r"^It allows AWS services that are integrated with AWS KMS\b.*\bon behalf of the "
                                r"specified principal\.$")
ALIAS_FORMAT_RE = re.compile(r"\bYou can also identify AWS managed keys by their aliases, which have the format "
                             r"(?P<format>aws/ ?service-name), such as aws/\w+\.")
VIA_TABLE_RE = re.compile(r'<h3 id="viaService_table">.*?(?P<table><table.*?</table>)', re.S)
VIA_COLUMNS = ["Service name", "AWS KMS ViaService name"]
TRACKED_SECTION_RE = re.compile(r'<h3 id="tracked-crypto-operations">[^<]*</h3>(?P<body>.*?)(?=<h3 |\Z)', re.S)
TRACKED_RE = re.compile(r"\bOnly the following successful cryptographic operations are tracked\b")
LISTED_RE = re.compile(r'<li class="listitem">\s*<p><code class="code">(?P<operation>[^<]*)</code></p>\s*</li>')
TWO_KEYS_RE = re.compile(r"\bThe (?P<operation>[A-Z]\w+) operation uses two keys\b")
BOTH_KEYS_RE = re.compile(r"^Last usage information is recorded for both keys\b")
# A formula ends at its member: what follows is the end of the text or the next sentence, so a formula given a term
# after its member (a "+ 1", an "of" another record) is not read as the one it was.
FORMULA_RE = re.compile(r"\bFor keys (?:(?P<used>that have been used)|created (?P<order>on or after|before) the "
                        r"(?P<than>[A-Z]\w+) that have not been used) since tracking started\b[^:]*: Formula: Present "
                        r"Date - (?P<field>[A-Z]\w+)(?: of (?P<record>[A-Z]\w+))?(?=\s*$|\s+[A-Z][a-z]+\s)")


def keys_section(page: str) -> str:
    """The page from the heading of its table of condition keys on."""
    found = KEYS_SECTION_RE.search(page)
    if found is None:
        raise ValueError(f"{PAGE} has no section of condition keys: its layout changed")
    return page[found.start():]


def prose(fragment: str) -> str:
    """A fragment of the guide as text without its examples, no space before a mark of punctuation."""
    found = text(re.sub(r"<pre.*?</pre>", " ", fragment, flags=re.S))
    return re.sub(r"\( ", "(", re.sub(r" (?=[,.;:)])", "", found))


def sentences(fragment: str) -> list[str]:
    return re.split(r"(?<=\.)\s+(?=[A-Z])", prose(fragment))


def guide_sections(page: str) -> list[tuple[str, list[str], list[str]]]:
    """Each key's section of the guide: the key, the operations its table names, each in its own cell, and the
    sentences after the table."""
    found = []
    for section in GUIDE_SECTION_RE.finditer(page):
        key = text(section.group("key"))
        table = TABLE_RE.search(section.group("body"))
        if not KEY_RE.match(key) or table is None:
            continue
        rows = re.findall(r"<tr>(.*?)</tr>", table.group(0), re.S)
        cells = re.findall(r"<td[^>]*>(.*?)</td>", rows[-1], re.S) if rows else []
        if len(cells) != 5 or text(cells[0]) != key:
            raise ValueError(f"{GUIDE} gives {key} a table of {len(cells)} columns, not the key, its condition and "
                             f"value types, its operations and its policy types: its layout changed")
        operations = [text(cell) for cell in re.findall(r"<p>(.*?)</p>", cells[3], re.S)]
        found.append((key, [name for name in operations if OPERATION_RE.match(name)],
                      sentences(section.group("body")[table.end():])))
    if not found:
        raise ValueError(f"{GUIDE} has no section of a condition key: its layout changed")
    return found


def cell_items(cell: str) -> list[str]:
    """The items of a cell of a key's table: each paragraph, or the cell's text where it has none."""
    items = [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", cell, re.S)]
    return items or ([text(cell)] if text(cell) else [])


def policy_types(page: str) -> dict[str, dict[str, str]]:
    """Each key's policy type on each of the operations its section's table gives, by key: one type for all of them, or
    one for each, in order. A table giving another number of types is refused."""
    found = {}
    for section in GUIDE_SECTION_RE.finditer(page):
        key = text(section.group("key"))
        table = TABLE_RE.search(section.group("body"))
        if not KEY_RE.match(key) or table is None:
            continue
        rows = re.findall(r"<tr>(.*?)</tr>", table.group(0), re.S)
        cells = re.findall(r"<td[^>]*>(.*?)</td>", rows[-1], re.S) if rows else []
        if len(cells) != 5:
            continue
        operations, types = cell_items(cells[3]), cell_items(cells[4])
        if len(types) == 1:
            types = types * len(operations)
        if len(types) != len(operations):
            raise ValueError(f"{GUIDE} gives {key} {len(types)} policy types for {len(operations)} operations: its "
                             f"layout changed")
        found[key] = dict(zip(operations, types))
    return found


def with_policy_type(entries: list[dict], types: dict[str, dict[str, str]]) -> list[dict]:
    """Each entry with the policy type its key's section gives it on KMS key resource operations; a key whose section
    gives it none there is refused."""
    for entry in entries:
        policy = types.get(entry["key"], {}).get(RESOURCE_OPERATIONS)
        if policy is None:
            raise ValueError(f"{GUIDE} gives {entry['key']} no policy type on {RESOURCE_OPERATIONS}: its layout "
                             f"changed")
        entry["policyType"] = policy
    return entries


def named_operations(sentence: str, operations: list[str]) -> list[str]:
    """The operations of a key's table `sentence` names, or every one when it names none."""
    named = [name for name in operations if re.search(rf"\b{name}\b", sentence)]
    return sorted(named or operations)


def since_entry(key: str, operations: list[str], said: list[str], sentence: str, unit: str) -> dict:
    """What a section saying its key "represents the number of trailing <unit>s" since a date gives (`since`): the
    operations its sentence of access names, the rounding, and each formula's member and case."""
    rounded = [(other, match) for other in said for match in [ROUNDED_RE.search(other)] if match is not None]
    control = [other for other in said if CONTROL_RE.search(other)]
    formulas = [match for other in said for match in FORMULA_RE.finditer(other)]
    since = []
    for formula in formulas:
        member = (f"{formula.group('record')}.{formula.group('field')}" if formula.group("record")
                  else formula.group("field"))
        case = {"member": member, "used": formula.group("used") is not None}
        if formula.group("order"):
            case["created"], case["than"] = formula.group("order"), formula.group("than")
        since.append({**case, "sentence": formula.string})
    cases = sorted((case["used"], case.get("created")) for case in since)
    if len(rounded) != 1 or len(control) != 1 or cases != [(False, "before"), (False, "on or after"), (True, None)] \
            or len({case["than"] for case in since if not case["used"]}) != 1:
        raise ValueError(f"{GUIDE} gives {key} no one rounding, sentence of the operations it controls, and formula "
                         f"for a key used, created before and created on or after the date it compares: its wording "
                         f"changed")
    return {"key": key, "since": since, "unit": unit, "rounding": rounded[0][1].group("rounding"),
            "operations": named_operations(control[0], operations), "sentence": sentence,
            "roundingSentence": rounded[0][0], "operationsSentence": control[0]}


def tracked(page: str) -> dict:
    """What the page on a key's last usage says its record holds the use of: the operations its section of them
    lists, and each operation it says uses two keys whose use is recorded for both, with those sentences."""
    section = TRACKED_SECTION_RE.search(page)
    body = section.group("body") if section is not None else ""
    lead = [sentence for sentence in sentences(body) if TRACKED_RE.search(sentence)]
    # Every item of the list is an operation's name alone: one marked up otherwise is refused, not left out.
    items = re.findall(r"<li\b.*?</li>", body, re.S)
    listed = [text(found.group("operation")) for item in items for found in [LISTED_RE.fullmatch(item)]
              if found is not None]
    if len(lead) != 1 or not listed or len(listed) != len(items) \
            or not all(OPERATION_RE.match(name) for name in listed):
        raise ValueError(f"{USAGE} lists no operations whose use it tracks: its layout or wording changed")
    said = sentences(page[section.start():])
    two = {found.group("operation"): f"{first} {second}" for first, second in zip(said, said[1:])
           for found in [TWO_KEYS_RE.search(first)] if found is not None and BOTH_KEYS_RE.search(second)}
    if not two or not set(two) <= set(listed):
        raise ValueError(f"{USAGE} says no operation it tracks records its use for both of the two keys it uses: its "
                         f"wording changed")
    return {"operations": sorted(listed), "sentence": lead[0], "twoKeys": dict(sorted(two.items()))}


def guide_entry(key: str, operations: list[str], said: list[str]) -> dict | None:
    """What a key's section of the guide says its key reads, or None where it names no parameter and no resources."""
    for sentence in said:
        trailing = TRAILING_RE.search(sentence)
        if trailing is not None:
            return since_entry(key, operations, said, sentence, trailing.group("unit"))
    for sentence in said:
        if SAME_RE.search(sentence):
            return {"key": key, "same": True, "operations": named_operations(sentence, operations),
                    "sentence": sentence}
    for sentence in said:
        matching = MATCHING_RE.search(sentence)
        if matching is None:
            continue
        example_re = EXAMPLE_NAME_RE.format(kind=re.escape(matching.group("kind")))
        examples = [found for found in (re.search(example_re, other) for other in said) if found is not None]
        if len(examples) != 1 or not examples[0].group("arn").endswith(":" + examples[0].group("name")):
            raise ValueError(f"{GUIDE} gives {key} a {matching.group('kind')} name or ARN without one example of "
                             f"both: its wording changed")
        name = examples[0].group("name")
        return {"key": key, "member": matching.group("member"), "prefix": name[:name.index("/") + 1],
                "sentence": sentence, "example": examples[0].string}
    # The types and what the key checks of them are two sentences.
    types = TYPES_RE.search(" ".join(said))
    if types is not None:
        return {"key": key, "names": re.split(r",? or |, ", types.group("names")),
                "operations": named_operations(said[0], operations), "sentence": types.group(0) + ".",
                "operationsSentence": said[0]}
    found = [(sentence, match) for sentence in said
             for match in (VALUE_IN_RE.search(sentence), SPECIFY_IN_RE.search(sentence), VALUE_OF_RE.search(sentence))
             if match is not None]
    if not found:
        named = {match.group("member") for sentence in said for match in PARAMETER_RE.finditer(sentence)}
        if len(named) != 1:
            return None
        found = [(sentence, match) for sentence in said for match in [PARAMETER_RE.search(sentence)]
                 if match is not None][:1]
    members = {match.group("field") and f"{match.group('member')}.{match.group('field')}"
               if "field" in match.re.groupindex else match.group("member") for _, match in found}
    if len(members) != 1:
        raise ValueError(f"{GUIDE} gives {key} the parameters {sorted(members)}, not one: its wording changed")
    sentence = found[0][0]
    entry = {"key": key, "member": members.pop(), "operations": named_operations(sentence, operations),
             "sentence": sentence}
    defaults = [(other, match) for other in said
                for match in [DEFAULT_RE.search(other) or DEFAULT_VALUE_RE.search(other)] if match is not None]
    if defaults:
        other, match = defaults[0]
        if "member" in match.re.groupindex and match.group("member") != entry["member"]:
            raise ValueError(f"{GUIDE} gives {key} a default for {match.group('member')}, not "
                             f"{entry['member']}: its wording changed")
        entry["default"], entry["defaultSentence"] = match.group("value"), other
    always = [(other, match) for other in said for match in [ALWAYS_RE.search(other)] if match is not None]
    others = sorted(set(operations) - set(entry["operations"]))
    if always and others:
        other, match = always[0]
        if entry.get("default", match.group("value")) != match.group("value"):
            raise ValueError(f"{GUIDE} gives {key} the default {entry['default']} and {match.group('value')} on "
                             f"{', '.join(others)}: its wording changed")
        entry["always"], entry["alwaysValue"], entry["alwaysSentence"] = others, match.group("value"), other
    return entry


def abac_keys(page: str) -> list[dict]:
    """Each row of the ABAC page's table of condition keys: the key, its description, the policy type it is read in
    (`policyType`) and the operations it applies to, each item of the cell, as they stand, footnote marks aside. A table
    with other columns, a row of another key or another number of cells, or no row is refused, so a page reworded loses
    no key unseen."""
    section = ABAC_SECTION_RE.search(page)
    table = TABLE_RE.search(section.group("body")) if section is not None else None
    if table is None:
        raise ValueError(f"{ABAC} has no table of ABAC condition keys: its layout changed")
    columns = [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", table.group(0), re.S)]
    if columns != ABAC_COLUMNS:
        raise ValueError(f"{ABAC} gives its table of ABAC condition keys the columns {columns}: its layout changed")
    rows = []
    for found in re.findall(r"<tr>(.*?)</tr>", table.group(0), re.S):
        # A cell's markup is inline (`aws:RequestTag/<em>tag-key</em>`, each operation a link): it splits no word.
        cells = [text(re.sub(r"<[^>]+>", "", re.sub(r"<sup>.*?</sup>", "", cell, flags=re.S)))
                 for cell in re.findall(r"<td[^>]*>(.*?)</td>", found, re.S)]
        if not cells:
            continue
        if len(cells) != len(ABAC_COLUMNS) or not ABAC_KEY_RE.match(cells[0]):
            raise ValueError(f"{ABAC} gives a row of its table of ABAC condition keys as {cells}: its layout changed")
        key, description, policy, operations = cells
        rows.append({"key": key, "description": description, "policyType": policy,
                     "operations": [item.strip() for item in operations.split(",")]})
    if not rows:
        raise ValueError(f"{ABAC} gives no ABAC condition key: its layout changed")
    return sorted(rows, key=lambda entry: entry["key"])


def forwarded_keys(page: str) -> list[dict]:
    """Each key whose section of the guide says it "only applies for Forward access sessions": a call an AWS service
    makes for a principal, never the principal's own. It has the condition type its table gives, the operations its
    first sentence names, the sentence saying so, and, for a Boolean one, the value the `Bool` condition of its
    section's one example gives it, with the sentence saying the example allows the services integrated with AWS KMS.
    A section naming such calls in other words, a Boolean key whose example is not one such statement, or a page with
    no such key, is refused."""
    found = []
    for section in GUIDE_SECTION_RE.finditer(page):
        key = text(section.group("key"))
        table = TABLE_RE.search(section.group("body"))
        if not KEY_RE.match(key) or table is None:
            continue
        body = section.group("body")[table.end():]
        said = sentences(body)
        only = [sentence for sentence in said if FORWARDED_ONLY_RE.match(sentence)]
        if not only:
            if any(FORWARDED_MENTION_RE.search(sentence) for sentence in said):
                raise ValueError(f"{GUIDE} names forward access sessions in {key}'s section in words it does not read: "
                                 f"its wording changed")
            continue
        rows = re.findall(r"<tr>(.*?)</tr>", table.group(0), re.S)
        cells = re.findall(r"<td[^>]*>(.*?)</td>", rows[-1], re.S) if rows else []
        if len(cells) != 5 or text(cells[0]) != key:
            raise ValueError(f"{GUIDE} gives {key} a table of {len(cells)} columns, not the key, its condition and "
                             f"value types, its operations and its policy types: its layout changed")
        operations = [text(cell) for cell in re.findall(r"<p>(.*?)</p>", cells[3], re.S)]
        operations = [name for name in operations if OPERATION_RE.match(name)]
        entry = {"key": key, "conditionType": text(cells[1]),
                 "operations": named_operations(said[0], operations) if operations else [],
                 "operationsSentence": said[0], "sentence": only[0]}
        if entry["conditionType"] == "Boolean":
            allows = [sentence for sentence in said if ALLOWS_SERVICES_RE.match(sentence)]
            samples = SAMPLE_RE.findall(body)
            if len(allows) != 1 or len(samples) != 1:
                raise ValueError(f"{GUIDE} gives the Boolean {key}, which applies only for forward access sessions, "
                                 f"{len(samples)} examples and {len(allows)} sentences saying one allows the services: "
                                 f"its wording changed")
            try:
                statement = json.loads(html.unescape(re.sub(r"<[^>]+>", "", samples[0])))
            except json.JSONDecodeError as e:
                raise ValueError(f"{GUIDE} gives {key}'s example as no JSON ({e}): its layout changed")
            value = statement.get("Condition", {}).get("Bool", {}).get(key) if isinstance(statement, dict) else None
            if statement.get("Effect") != "Allow" or not isinstance(value, bool):
                raise ValueError(f"{GUIDE} gives {key}'s example as no allowing statement with a Bool condition on "
                                 f"it: its layout changed")
            entry["value"], entry["valueSentence"] = str(value).lower(), allows[0]
        found.append(entry)
    if not found:
        raise ValueError(f"{GUIDE} gives no key that only applies for forward access sessions: its wording changed")
    return sorted(found, key=lambda entry: entry["key"])


def managed_keys(guide_page: str, concepts: str) -> dict:
    """What the guide says of an AWS managed key's key policy: the statement its `kms:CallerAccount` section says is in
    the key policy of one, with that sentence; the `kms:ViaService` section's sentence on what every one's policy holds;
    each row of the table of ViaService names, as it stands; and the format of an AWS managed key's alias the concepts
    page gives. A page saying any of it otherwise, or a statement that is not one JSON statement, is refused."""
    caller = next((section for section in GUIDE_SECTION_RE.finditer(guide_page)
                   if text(section.group("key")) == "kms:CallerAccount"), None)
    said = MANAGED_STATEMENT_RE.search(prose(caller.group("body"))) if caller is not None else None
    if said is None:
        raise ValueError(f"{GUIDE} says no statement is in the key policy of an AWS managed key: its wording changed")
    samples = SAMPLE_RE.findall(caller.group("body"))
    if len(samples) != 1:
        raise ValueError(f"{GUIDE} gives the kms:CallerAccount section {len(samples)} samples, not the one statement: "
                         f"its layout changed")
    try:
        statement = json.loads(html.unescape(re.sub(r"<[^>]+>", "", samples[0])))
    except json.JSONDecodeError as e:
        raise ValueError(f"{GUIDE} gives the AWS managed key's statement as no JSON ({e}): its layout changed")
    if not isinstance(statement, dict) or statement.get("Effect") != "Allow":
        raise ValueError(f"{GUIDE} gives the AWS managed key's statement as no allowing statement: its layout changed")
    via = MANAGED_VIA_RE.search(prose(guide_page))
    if via is None:
        raise ValueError(f"{GUIDE} no longer says what every AWS managed key's policy holds: its wording changed")
    table = VIA_TABLE_RE.search(guide_page)
    if table is None:
        raise ValueError(f"{GUIDE} has no table of ViaService names: its layout changed")
    columns = [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", table.group("table"), re.S)]
    if columns != VIA_COLUMNS:
        raise ValueError(f"{GUIDE} gives its table of ViaService names the columns {columns}: its layout changed")
    rows = []
    for found in re.findall(r"<tr[^>]*>(.*?)</tr>", table.group("table"), re.S):
        # A cell's markup is inline (`ssm.<em>AWS_region</em>.amazonaws.com`): it splits no word.
        cells = [text(re.sub(r"<[^>]+>", "", cell)) for cell in re.findall(r"<td[^>]*>(.*?)</td>", found, re.S)]
        if not cells:
            continue
        if len(cells) != len(VIA_COLUMNS):
            raise ValueError(f"{GUIDE} gives a row of its table of ViaService names as {cells}: its layout changed")
        rows.append({"service": cells[0], "viaService": cells[1]})
    if not rows:
        raise ValueError(f"{GUIDE} gives no ViaService name: its layout changed")
    alias = ALIAS_FORMAT_RE.search(prose(concepts))
    if alias is None:
        raise ValueError(f"{CONCEPTS} no longer gives the format of an AWS managed key's alias: its wording changed")
    return {"service": said.group("service"), "statementSentence": said.group(0), "statement": statement,
            "viaServiceSentence": via.group(0), "viaServices": rows, "aliasSentence": alias.group(0),
            # The page sets the service's name in italics, which the text reads as a word of its own.
            "aliasFormat": alias.group("format").replace(" ", "")}


def build(fetch) -> dict:
    rows = key_rows(keys_section(fetch(PAGE)), KEY_RE, PAGE)
    keys = []
    for key, row in rows:
        caller = CALLER_RE.search(row)
        if caller is not None:
            keys.append({"key": key, "callerAccount": True, "row": row})
        keys_only = KEYS_ONLY_RE.search(row)
        if keys_only is None:
            continue
        paired = [other for other, other_row in rows
                  if re.search(KEY_AND_VALUE.format(pair=re.escape(keys_only.group("pair"))), other_row)]
        if len(paired) != 1:
            raise ValueError(f"{PAGE} gives {key} the key of each {keys_only.group('pair')} pair, and {len(paired)} "
                             f"keys the key and value of each such pair: its wording changed")
        keys.append({"key": key, "keysOf": paired[0], "row": row,
                     "pairedRow": next(other_row for other, other_row in rows if other == paired[0])})
    if not any(entry.get("callerAccount") for entry in keys):
        raise ValueError(f"{PAGE} gives no key the caller's account: its wording changed")
    if not any("keysOf" in entry for entry in keys):
        raise ValueError(f"{PAGE} gives no key the key of each pair another key holds: its wording changed")
    properties = key_properties(rows)
    given = {entry["key"] for entry in keys}
    guide_page = fetch(GUIDE)
    sections = guide_sections(guide_page)
    types = policy_types(guide_page)
    properties = with_policy_type(properties, types)
    associations = with_policy_type(key_associations(rows, sections), types)
    for key, operations, said in sections:
        entry = guide_entry(key, operations, said)
        if entry is not None and key not in given:
            keys.append(entry)
    created = created_entry(fetch(CREATE_PRIMARY), properties)
    if created["key"] in {entry["key"] for entry in keys}:
        raise ValueError(f"{CREATE_PRIMARY} and {GUIDE} both say what {created['key']} reads: their wording changed")
    keys.append(created)
    abac = abac_keys(fetch(ABAC))
    for entry in keys:
        if "since" in entry:
            entry["tracked"] = tracked(fetch(USAGE))
    for kind in ("prefix", "names", "default", "always", "same", "since", "given"):
        if not any(kind in entry for entry in keys):
            raise ValueError(f"{GUIDE} gives no key a {kind}: its wording changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the reference's table of KMS condition keys, copied as it stands, each key whose row "
                    "says it holds the caller's account, or the key of each pair another key's row says it holds "
                    "the key and value of, with that key, and each key whose section of the guide names the "
                    "parameter it reads, the resources it compares, or the dates it counts the time since, with "
                    "the operations the page on a key's last usage tracks, and the sentences it is read from; "
                    "each key whose row says it holds a property of the KMS key an operation uses, with the "
                    "property; and each key whose row says it holds what is associated with the KMS key, with the "
                    "kind of thing and what of each its section of the guide says a policy names it by; each of "
                    "those two with the policy type its section's table gives it on KMS key resource operations; "
                    "and the key the page on creating a kind of KMS key says allows creating it, with the "
                    "operation, the parameter value and the value AWS's sample answers for the key's property; and "
                    "each row of the ABAC page's table of condition keys, with the policy type it is read in and the "
                    "operations it applies to; and the statement the guide says is in the key policy of an AWS "
                    "managed key, what it says every one's policy holds, each row of its table of ViaService names "
                    "and the format of an AWS managed key's alias the concepts page gives; and each key whose section "
                    "of the guide says it applies only for forward access sessions, with its condition type, the "
                    "operations its first sentence names and, for a Boolean one, the value its example allows the "
                    "services integrated with AWS KMS with.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
        "rows": [{"key": key, "row": row} for key, row in sorted(rows)],
        "properties": properties,
        "associations": associations,
        "abac": abac,
        "managedKeys": managed_keys(guide_page, fetch(CONCEPTS)),
        "forwarded": forwarded_keys(guide_page),
    }


def key_properties(rows: list[tuple[str, str]]) -> list[dict]:
    """Each key whose row says it holds a property of the KMS key an operation creates or uses, on any operation
    authorized for a key, with the property its row names and the row. A row naming a property of the key in other
    words is refused, so a page reworded in one row loses no key unseen."""
    properties = []
    for key, row in rows:
        found = PROPERTY_RE.search(row)
        if found is None:
            if PROPERTY_MENTION_RE.search(row):
                raise ValueError(f"{PAGE} gives {key} a property of the AWS KMS key in words it does not read: its "
                                 f"wording changed")
            continue
        if ANY_KEY_RE.search(row) is None:
            raise ValueError(f"{PAGE} gives {key} a property of the KMS key without the operations it holds it on: its "
                             f"wording changed")
        properties.append({"key": key, "property": found.group("property"), "row": row})
    if not properties:
        raise ValueError(f"{PAGE} gives no key a property of the KMS key an operation uses: its wording changed")
    return sorted(properties, key=lambda entry: entry["key"])


def key_associations(rows: list[tuple[str, str]], sections: list[tuple[str, list[str], list[str]]]) -> list[dict]:
    """Each key whose row says it holds the things of a kind associated with the KMS key an operation is authorized
    for (`plural`, "aliases"), with the kind its section of the guide names (`kind`, "alias") and what of each it says a
    policy names it by (`held`, "name"), the row and that sentence. A row naming such things in other words, or whose
    key's section does not say once what of each a policy names, is refused, so a page reworded loses no key unseen."""
    said = {key: sentences_of for key, _, sentences_of in sections}
    associations = []
    for key, row in rows:
        found = ASSOCIATED_RE.search(row)
        if found is None:
            if ASSOCIATED_MENTION_RE.search(row):
                raise ValueError(f"{PAGE} gives {key} what is associated with the AWS KMS key in words it does not "
                                 f"read: its wording changed")
            continue
        held = [(sentence, match) for sentence in said.get(key, []) for match in [HELD_RE.search(sentence)]
                if match is not None]
        plural = found.group("plural")
        if len(held) != 1 or plural not in (held[0][1].group("kind") + "s", held[0][1].group("kind") + "es"):
            raise ValueError(f"{GUIDE} does not say once what of each of the {plural} {key} holds a policy names: its "
                             f"wording changed")
        sentence, match = held[0]
        associations.append({"key": key, "plural": plural, "kind": match.group("kind"), "held": match.group("held"),
                             "row": row, "sentence": sentence})
    if not associations:
        raise ValueError(f"{PAGE} gives no key what is associated with the AWS KMS key: its wording changed")
    return sorted(associations, key=lambda entry: entry["key"])


def kebab(name: str) -> str:
    """A name of botocore's as the AWS CLI spells it: `CreateKey` is `create-key`, `MultiRegion` `multi-region`."""
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])", "-", name).lower()


def created_entry(page: str, properties: list[dict]) -> dict:
    """What the page on creating a kind of KMS key says its key holds on the request creating it: the key the page says
    allows or denies creating that kind, which a row has to give a property of the KMS key an operation creates
    (`properties`), the operation and the value of the parameter the page says create it, and the value the property
    has in the answer to AWS's sample of that request, a command of the operation giving the parameter as a flag. A
    page saying any of it in other words, or a sample of another request or answering the property other than once, is
    refused."""
    body = MAIN_BODY_RE.search(page)
    if body is None:
        raise ValueError(f"{CREATE_PRIMARY} has no body: its layout changed")
    page = re.sub(r"<(script|style)\b.*?</\1>", " ", body.group(0), flags=re.S)
    said = sentences(page)
    permits = [match for sentence in said for match in [PERMIT_CREATE_RE.search(sentence)] if match is not None]
    creates = [(index, match) for index, sentence in enumerate(said)
               for match in [CREATE_WITH_RE.match(sentence)] if match is not None]
    if len(permits) != 1 or len(creates) != 1 or permits[0].group("kind") != creates[0][1].group("kind") \
            or creates[0][0] + 1 >= len(said):
        raise ValueError(f"{CREATE_PRIMARY} does not say once which key allows creating a kind of KMS key and which "
                         f"operation creates it: its wording changed")
    permit, (index, create) = permits[0], creates[0]
    parameter = PARAMETER_VALUE_RE.match(said[index + 1])
    if parameter is None:
        raise ValueError(f"{CREATE_PRIMARY} does not give the parameter creating a {create.group('kind')} key: its "
                         f"wording changed")
    key, operation, member = permit.group("key"), create.group("operation"), parameter.group("member")
    held = [entry["property"] for entry in properties if entry["key"] == key]
    if not held:
        raise ValueError(f"{PAGE} gives {key} no property of the KMS key an operation creates: its wording changed")
    command = f"aws kms {kebab(operation)} --{kebab(member)}"
    values = []
    for sample in SAMPLE_RE.finditer(page):
        lines = html.unescape(re.sub(r"<[^>]+>", "", sample.group("sample"))).strip().split("\n", 1)
        if lines[0].removeprefix("$ ").strip() != command or len(lines) != 2:
            continue
        values += _values_of(json.loads(lines[1], object_pairs_hook=_unrepeated), held[0])
    if len(values) != 1 or not isinstance(values[0], str):
        raise ValueError(f"{CREATE_PRIMARY} has no one sample of {command} answering the {held[0]} of the key it "
                         f"creates: its layout changed")
    return {"key": key, "member": member, "operations": [operation], "given": parameter.group("given"),
            "value": values[0], "sentence": permit.string, "createSentence": f"{create.string} {parameter.string}",
            "command": command}


def _unrepeated(pairs: list[tuple[str, object]]) -> dict:
    """A JSON object of a sample, refused where it names a member twice, which a decoder would keep only the last of."""
    names = [name for name, _ in pairs]
    if len(set(names)) != len(names):
        raise ValueError(f"{CREATE_PRIMARY} has a sample naming a member twice in one object: its layout changed")
    return dict(pairs)


def _values_of(node, name: str) -> list:
    """Every value of a member `name` at any depth of a JSON answer."""
    if isinstance(node, dict):
        return [value for member, child in node.items()
                for value in ([child] if member == name else []) + _values_of(child, name)]
    if isinstance(node, list):
        return [value for child in node for value in _values_of(child, name)]
    return []


def stale(vendored: dict, page: str, guide: str, usage: str, create_primary: str, abac: str, concepts: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build({PAGE: page, GUIDE: guide, USAGE: usage,
                                                   CREATE_PRIMARY: create_primary, ABAC: abac,
                                                   CONCEPTS: concepts}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and five pages of the KMS developer guide",
                                "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys, {len(built['rows'])} rows")


if __name__ == "__main__":
    sys.exit(main())

