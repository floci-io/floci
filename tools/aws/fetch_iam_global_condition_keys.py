#!/usr/bin/env python3
"""Vendor every AWS global condition key the IAM user guide describes, with what its entry says of when a request
carries it and what it takes its value from, into tools/aws/sources/iam-global-condition-keys.json, the source of
regen_iam_global_condition_keys.py.

Botocore and the Service Reference say nothing of the global condition keys; the IAM user guide's page does, one
entry per key, each under the section of the request it describes:

    aws:SecureTransport ... Availability – This key is always included in the request context.
    aws:PrincipalAccount ... For anonymous requests, the request context returns anonymous.
    aws:SourceIp ... When AWS services make calls to other AWS services on your behalf (service-to-service calls),
        certain network-specific authorization context is redacted.
    aws:referer ... The aws:referer request context value is provided by the caller in an HTTP header. The Referer
        header is included in a web browser request when you select a link on a web page.
    aws:SourceIp ... Use this key to compare the requester's IP address with the IP address that you specify in the
        policy.
    aws:SecureTransport ... Use this key to check whether the request was sent using TLS.
    aws:RequestedRegion ... Use this key to compare the AWS Region that was called in the request with the Region that
        you specify in the policy.
    aws:ViaAWSService ... The request context key returns true when a service uses forward access sessions to make a
        request on behalf of the original IAM principal. The request context key also returns false when the
        principal makes the call directly.
    aws:SourceVpce ... This key is included in the request context only if the requester uses a VPC endpoint to make
        the request. ... Use this key to compare the VPC endpoint identifier of the request with the endpoint ID that
        you specify in the policy.
    aws:SourceIp ... This key is included in the request context, except when the requester uses a VPC endpoint to
        make the request.
    aws:SourceVpcArn ... The following services support this key: ...
    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html

and the policy variables page gives each kind of principal's values for three of them:

    Principal | aws:username | aws:userid | aws:PrincipalType
    Anonymous caller (Amazon SQS, Amazon SNS, and Amazon S3 only) | (not present) | anonymous | Anonymous
    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_variables.html#principaltable

The entry of aws:UserAgent says the caller provides it in an HTTP header without naming the header; the Athena ODBC
driver's release notes name it:

    This release changes the driver User-Agent header for Athena, AWS Glue, Amazon S3, and supported identity provider
    requests. ... If you match the driver's User-Agent in IAM aws:UserAgent policy conditions, log filters, or
    identity provider sign-on rules, update the pattern to *lib/AmazonAthenaODBC#*.
    https://docs.aws.amazon.com/athena/latest/ug/odbc-v2-driver-release-notes.html

and Amazon S3's user guide says it serves a bucket only at the endpoint of the Region the bucket is in, so the Region
a request S3 serves was called in is its bucket's:

    If you try to access a bucket with the legacy global endpoint or another endpoint that is different than the one
    for the Region where the bucket resides, you receive an HTTP response code 301 Permanent Redirect error ...
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/VirtualHosting.html

The IAM user guide's page on forward access sessions names the keys a call a service makes with them holds the
principal of that service in:

    When FAS requests are made, aws:CalledVia, aws:CalledViaFirst, and aws:CalledViaLast condition keys are populated
        with the service principal of the service that initiated the FAS call.
    https://docs.aws.amazon.com/IAM/latest/UserGuide/access_forward_access_sessions.html

and which keys of the initial request such a call carries, whose names the Condition element page says match whatever
their case:

    When a FAS request is made after an initial request is made through a VPC endpoint, the condition key values for
        aws:SourceVpce, aws:SourceVpc, and aws:VpcSourceIp from the initial request are not used in FAS requests.
    A FAS request can occur after an initial request reaches a public AWS service endpoint. In this case, subsequent
        FAS requests use the same aws:SourceIP condition key value.
    https://docs.aws.amazon.com/IAM/latest/UserGuide/access_forward_access_sessions.html
    Context key names are not case-sensitive. For example, including the aws:SourceIP context key is equivalent to
        testing for AWS:SourceIp.
    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_elements_condition.html

and the global condition keys page's entry of each says which of the services in the chain that made requests on the
principal's behalf it holds:

    The aws:CalledVia key contains an ordered list of each service in the chain that made requests on the principal's
        behalf.
    Use this key to compare the services in the policy with the first service that made a request on behalf of the
        IAM principal (user or role).
    Use this key to compare the services in the policy with the last service that made a request on behalf of the IAM
        principal (user or role).
    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html

The IAM user guide's policy simulator page lists the principal and organization context keys the simulator fills in
itself, among them a key the global condition keys page has no entry for:

    The simulator populates the following principal and organization context keys for the evaluation:
    Organization context: aws:PrincipalOrgID, aws:PrincipalOrgMasterAccountId, aws:PrincipalOrgPaths
    https://docs.aws.amazon.com/IAM/latest/UserGuide/access_policies_testing-policies.html

The AWS PrivateLink guide's gateway endpoint pages name the endpoint service a gateway endpoint serves, and say where
it serves and whose requests it sends; its access page says how an endpoint's policy decides, and gives the default
one:

    If your Amazon S3 data is stored in general purpose buckets, select com.amazonaws.region.s3.
    Considerations A gateway endpoint is available only in the Region where you created it.
    The source IPv4 or IPv6 addresses from instances in your affected subnets as received by Amazon S3 change from
        public addresses to the private addresses in your VPC.
    https://docs.aws.amazon.com/vpc/latest/privatelink/vpc-endpoints-s3.html
    All instances in the subnets associated with a route table associated with a gateway endpoint automatically use
        the gateway endpoint to access the service.
    https://docs.aws.amazon.com/vpc/latest/privatelink/gateway-endpoints.html
    An endpoint policy does not override or replace identity-based policies or resource-based policies.
    The default endpoint policy grants full access to the endpoint.
    https://docs.aws.amazon.com/vpc/latest/privatelink/vpc-endpoints-access.html

This script copies every key entry of the first page, all of them: its section, and its availability, data type, value
type and example value as they stand. Of each entry it also copies the sentence that states each of these, when the
entry has one, in the words the guide uses for it: that the key is always in the request context; that anonymous
requests include it, or do not; the value it has for an anonymous request; that a call a service makes on a caller's
behalf has it redacted; that the caller provides it in an HTTP header, with the header the entry names; that it takes
the requester's IP address, whether the request was sent using TLS, or the Region called in the request; and the value
it returns on a call a service makes with forward access sessions, and on one the principal makes directly; that it is
in the context of a request made through a VPC endpoint only, or never; what it takes from the endpoint, its identifier,
its VPC, that VPC's ARN, the requester's address in the VPC, or the account, organization or organization path owning
it, every value source listed under `valueSources` with the words it is read by; and the services the entry says support
it, with the actions of them it says do not. Of the second page it copies every row of the principal key values table as
it stands, and the row of the anonymous caller. Of the release notes it copies each sentence naming the header a key is
matched against, with the sentence calling that a header, and of each service page granted below the sentence saying it
serves a resource only in its own Region. Of the forward access sessions page it copies the sentence saying which keys a
call made with them holds the service principal of the service that made it in, with every key it names, each of which
the first page must describe. Of the simulator page it copies the sentence saying which context keys the
simulator fills in, and every list of keys after it, by the name it gives the context ("Organization"). Of the PrivateLink pages it copies each sentence naming a gateway endpoint's
service, every one each page names, with the sentences saying a gateway endpoint serves its own Region, routes the
instances of its route tables' subnets, and has S3 see their addresses in the VPC; and the sentence saying an endpoint
policy decides beside the others, with the default policy, the first example after the sentence calling it the default,
parsed as JSON. A page whose entries, table, row or sentence is gone, or that no longer says one of these facts of any
key, is refused, so a reworded page fails rather than dropping a key. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_global_condition_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_iam_global_condition_keys.py --verify  # online: the file still says what the pages do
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

GLOBAL_KEYS_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html"
VARIABLES_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_variables.html"
HEADER_KEYS_PAGE = "https://docs.aws.amazon.com/athena/latest/ug/odbc-v2-driver-release-notes.html"
SIMULATOR_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/access_policies_testing-policies.html"
FAS_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/access_forward_access_sessions.html"
CONDITION_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_elements_condition.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-global-condition-keys.json"

# The words the guide states each fact of a key's entry in.
ALWAYS = "This key is always included in the request context."
ANONYMOUS_INCLUDED = "including anonymous requests"
ANONYMOUS_EXCLUDED_RE = re.compile(r"^Anonymous requests\b.*\bdo not include this key\.$")
ANONYMOUS_VALUE_RE = re.compile(r"^For anonymous requests, the request context returns (\S+?)\.$")
REDACTED = "certain network-specific authorization context is redacted"
FROM_HEADER = "is provided by the caller in an HTTP header"
HEADER_RE = re.compile(r"^The (\S+) header is included in\b")
REQUESTER_ADDRESS = "Use this key to compare the requester's IP address with "
SENT_OVER_TLS = "Use this key to check whether the request was sent using TLS."
REGION_CALLED = "Use this key to compare the AWS Region that was called in the request with "
ENDPOINT_ID = "Use this key to compare the VPC endpoint identifier of the request with "
ENDPOINT_VPC = "Use this key to check whether the request travels through the VPC that the VPC endpoint is attached to."
ENDPOINT_VPC_ARN = "This key returns the ARN of the VPC to which the VPC endpoint is attached."
ENDPOINT_REQUESTER_ADDRESS = "Use this key to compare the IP address from which a request was made with "
ENDPOINT_OWNER = ("Use this key to compare the AWS account ID that owns the VPC endpoint through which the request was "
                  "made with ")
ENDPOINT_OWNER_ORGANIZATION = ("Use this key to compare the identifier of the organization in AWS Organizations that "
                               "owns the VPC endpoint from which the request was made with ")
ENDPOINT_OWNER_ORGANIZATION_PATH = ("Use this key to compare the AWS Organizations path for the VPC endpoint from "
                                    "which the request was made with ")
# The words an entry says its key is in the request context of a request made through a VPC endpoint alone, and of
# every request but one made through a VPC endpoint.
THROUGH_ENDPOINT_RE = re.compile(r"^This key is included in the request context (?:only if the requester uses a VPC "
                                 r"endpoint to make the request|only if the request is made using a VPC endpoint|"
                                 r"(?:for supported services )?when a request is made through a VPC endpoint)\b")
NOT_THROUGH_ENDPOINT_RE = re.compile(r"^This key is included in the request context, except when the requester uses "
                                     r"a VPC endpoint to make the request\.$")
# The words an entry introduces the list of the services that support its key in, and those of a list item naming a
# service's prefix and an action of it that does not.
SUPPORTED_SERVICES = "The following services support this key:"
SERVICE_PREFIX_RE = re.compile(r"\(prefix: (\S+?)\)$")
SERVICE_EXCEPT_RE = re.compile(r"\(except for the (\S+) action\)")
FORWARDED_CALL_RE = re.compile(r"^The request context key (?:also )?returns (\S+?) when a service uses forward access "
                               r"sessions to make a request on behalf of the original IAM principal\.$")
DIRECT_CALL_RE = re.compile(r"^The request context key (?:also )?returns (\S+?) when the principal makes the call "
                            r"directly\.$")
# The facts an entry's sentence gives in those words, each of which some key's entry must still give.
# What a key's entry says the request gives its value, and what it says the VPC endpoint it was made through does.
REQUEST_VALUE_SOURCES = (("requesterAddress", REQUESTER_ADDRESS), ("sentOverTls", SENT_OVER_TLS),
                         ("regionCalled", REGION_CALLED))
ENDPOINT_VALUE_SOURCES = (("endpointId", ENDPOINT_ID), ("endpointVpc", ENDPOINT_VPC),
                          ("endpointVpcArn", ENDPOINT_VPC_ARN),
                          ("endpointRequesterAddress", ENDPOINT_REQUESTER_ADDRESS),
                          ("endpointOwner", ENDPOINT_OWNER), ("endpointOwnerOrganization", ENDPOINT_OWNER_ORGANIZATION),
                          ("endpointOwnerOrganizationPath", ENDPOINT_OWNER_ORGANIZATION_PATH))
# What a key's entry says the principal that made the request gives its value, the service principal calling on a
# resource's behalf and that resource, the temporary credentials of the request, and the resource it acts on.
PRINCIPAL_VALUE_SOURCES = (
    ("principalArn", "Use this key to compare the Amazon Resource Name (ARN) of the principal that made the request "
                     "with "),
    ("principalAccount", "Use this key to compare the account to which the requesting principal belongs with "),
    ("principalOrgId", "Use this key to compare the identifier of the organization in AWS Organizations to which the "
                       "requesting principal belongs with "),
    ("principalOrgPaths", "Use this key to compare the AWS Organizations path for the principal who is making the "
                          "request to "),
    ("principalTag", "Use this key to compare the tag attached to the principal making the request with "),
    ("principalType", "Use this key to compare the type of principal making the request with "),
    ("principalId", "Use this key to compare the requester's principal identifier with "),
    ("userName", "Use this key to compare the requester's user name with "))
SERVICE_CALL_VALUE_SOURCES = (
    ("servicePrincipal", "Use this key to check whether the call to your resource is being made directly by an AWS "
                         "service principal."),
    ("servicePrincipalName", "Use this key to compare the service principal name in the policy with the service "
                             "principal that is making requests to your resources."),
    ("servicePrincipalNames", "This key provides a list of all service principal names that belong to the service."),
    ("sourceAccount", "Use this key to compare the account ID of the resource making a service-to-service request "
                      "with "),
    ("sourceArn", "Use this key to compare the Amazon Resource Name (ARN) of the resource making a service-to-service "
                  "request with "))
SESSION_VALUE_SOURCES = (
    ("tokenIssueTime", "Use this key to compare the date and time that temporary security credentials were issued "
                       "with "),
    ("mfaAge", "Use this key to compare the number of seconds since the requesting principal was authorized using MFA "
               "with "),
    ("mfaPresent", "Use this key to check whether multi-factor authentication (MFA) was used to validate the temporary "
                   "security credentials that made the request."),
    ("sourceIdentity", "Use this key to compare the source identity that was set by the principal with "))
CALL_VALUE_SOURCES = (
    ("requestTime", "Use this key to compare the date and time of the request with "),
    ("requestEpochTime", "Use this key to compare the date and time of the request in epoch or Unix time with "),
    ("requestTag", "Use this key to compare the tag key-value pair that was passed in the request with "),
    ("requestTagKeys", "Use this key to compare the tag keys in a request with "))
RESOURCE_VALUE_SOURCES = (
    ("resourceAccount", "Use this key to compare the requested resource owner's AWS account ID with "),
    ("resourceTag", "Use this key to compare the tag key-value pair that you specify in the policy with the key-value "
                    "pair attached to the resource."))
# Each group of value sources under the name the vendored file gives it.
VALUE_SOURCE_GROUPS = (("request", REQUEST_VALUE_SOURCES + CALL_VALUE_SOURCES), ("endpoint", ENDPOINT_VALUE_SOURCES),
                       ("principal", PRINCIPAL_VALUE_SOURCES), ("serviceCall", SERVICE_CALL_VALUE_SOURCES),
                       ("session", SESSION_VALUE_SOURCES), ("resource", RESOURCE_VALUE_SOURCES))
VALUE_SOURCES = tuple(source for _, group in VALUE_SOURCE_GROUPS for source in group)
CALL_VALUES = (("forwardedCallValue", FORWARDED_CALL_RE), ("directCallValue", DIRECT_CALL_RE))
# The release notes' words naming the header a key is matched against, and calling it a header.
HEADER_KEY_RE = re.compile(r"\bmatch the driver's (\S+) in IAM (aws:\w+) policy conditions\b")
HEADER_NAMED_RE = r"\bthe driver {} header\b"
# The page each service says on that it serves a resource only at the endpoint of the Region the resource is in, and
# its words.
RESOURCE_REGION_PAGES = {
    "s3": ("https://docs.aws.amazon.com/AmazonS3/latest/userguide/VirtualHosting.html",
           "another endpoint that is different than the one for the Region where the bucket resides, you receive an "
           "HTTP response code 301 Permanent Redirect error"),
}
# The AWS PrivateLink guide's pages of each gateway endpoint, the words each names its service's endpoint service in
# and says an endpoint serves its own Region in, and those saying its route tables send the requests of the
# instances in their subnets through it and S3 sees their addresses in the VPC.
GATEWAY_ENDPOINT_PAGES = ("https://docs.aws.amazon.com/vpc/latest/privatelink/vpc-endpoints-s3.html",
                          "https://docs.aws.amazon.com/vpc/latest/privatelink/vpc-endpoints-ddb.html")
GATEWAY_ROUTING_PAGE = "https://docs.aws.amazon.com/vpc/latest/privatelink/gateway-endpoints.html"
GATEWAY_SERVICE_NAME_RE = re.compile(r"\bselect (\S+\.region\.[a-z0-9-]+)\.$")
GATEWAY_REGION = "A gateway endpoint is available only in the Region where you created it."
GATEWAY_ROUTE_TABLES = ("All instances in the subnets associated with a route table associated with a gateway endpoint "
                        "automatically use the gateway endpoint to access the service.")
GATEWAY_ADDRESSES_IN_VPC = "change from public addresses to the private addresses in your VPC"
# The page saying an endpoint policy is checked beside the caller's policies, and giving the default one.
ENDPOINT_POLICY_PAGE = "https://docs.aws.amazon.com/vpc/latest/privatelink/vpc-endpoints-access.html"
ENDPOINT_POLICY_BESIDE = ("An endpoint policy does not override or replace identity-based policies or resource-based "
                          "policies.")
DEFAULT_ENDPOINT_POLICY = "The default endpoint policy grants full access to the endpoint."
PRE_RE = re.compile(r"<pre[^>]*>(.*?)</pre>", re.S)
# The principal key values table: its heading's anchor, and the words of the row of the anonymous caller.
PRINCIPAL_TABLE = "principaltable"
SIMULATOR_POPULATES = "The simulator populates the following principal and organization context keys for the evaluation:"
PARAGRAPH_RE = re.compile(r"<p>(.*?)</p>", re.S)
LIST_RE = re.compile(r"<ul\b.*?</ul>", re.S)
ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
CONTEXT_ITEM_RE = re.compile(r"^(\w[\w ]*) context: (aws:\w+(?:, aws:\w+)*)$")
ANONYMOUS_ROW = "Anonymous caller"

SECTION_RE = re.compile(r'<h2 id="condition-keys-([a-z0-9-]+)">(.*?)</h2>', re.S)
ENTRY_RE = re.compile(r'<h3 id="condition-keys-[a-z0-9-]+">(.*?)</h3>', re.S)
FIELD_RE = re.compile(r"<p><b>(?:<a[^>]*>)?(Availability|Data type|Value type|Example values?)(?:</a>)?</b>\s*"
                      r"(?:(?:&ndash;|–|-)\s*)?(.*?)</p>", re.S)
FIELDS = {"Availability": "availability", "Data type": "dataType", "Value type": "valueType",
          "Example value": "example", "Example values": "example"}
TABLE_RE = re.compile(r"<table.*?</table>", re.S)
ROW_RE = re.compile(r"<tr>(.*?)</tr>", re.S)
# The words the forward access sessions page names the keys a call made with them holds the principal of the service
# that made it in, and a key's name among them.
FORWARDED_CALL_SERVICE_RE = re.compile(r"\bWhen FAS requests are made, (.+?) condition keys are populated with the "
                                       r"service principal of the service that initiated the FAS call\.$")
KEY_NAME_RE = re.compile(r"\baws:\w+")
# The words the forward access sessions page says which keys of the initial request a call made with them carries:
# none of the VPC keys of one made through a VPC endpoint, and the same values of the keys of one that reached a public
# endpoint, said in a sentence after the one saying that it did.
FORWARDED_NOT_USED_RE = re.compile(r"^When a FAS request is made after an initial request is made through a VPC "
                                   r"endpoint, the condition key values for (.+?) from the initial request are not "
                                   r"used in FAS requests\.$")
FORWARDED_PUBLIC = "A FAS request can occur after an initial request reaches a public AWS service endpoint."
FORWARDED_SAME_RE = re.compile(r"^In this case, subsequent FAS requests use the same (.+?) condition key values?\.$")
# The sentence of the Condition element page saying a key's name matches whatever its case, which the forward access
# sessions page's aws:SourceIP is read through.
KEY_NAME_CASE = "Context key names are not case-sensitive."
# The words a key's entry says which of the services in the chain that made requests on the principal's behalf it
# holds in: all of them in order, the first or the last. Each must still be said of some key.
CHAIN_POSITIONS = (
    ("chain", re.compile(r"\bcontains an ordered list of each service in the chain that made requests on the "
                         r"principal's behalf\b")),
    ("first", re.compile(r"\bwith the first service that made a request on behalf of the IAM principal\b")),
    ("last", re.compile(r"\bwith the last service that made a request on behalf of the IAM principal\b")),
)
CELL_RE = re.compile(r"<t[hd][^>]*>(.*?)</t[hd]>", re.S)
SENTENCE_RE = re.compile(r"(?<=[.:])\s+(?=[A-Z])")
LABEL_RE = re.compile(r"^(?:Availability|Data type|Value type) (?:–|-) ")


def text(fragment: str) -> str:
    """A fragment of a page as text: inline markup dropped, other tags read as a space, spaces collapsed."""
    inline = re.sub(r"</?(?:a|b|code|em|i|span|strong|awsui-icon)\b[^>]*>", "", fragment)
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", inline))).strip()


def sentences(fragment: str) -> list[str]:
    """The sentences of a fragment, paragraph by paragraph, a field's label ("Availability –") left out."""
    found = []
    for paragraph in re.split(r"</p>|</li>|</div>", fragment):
        said = LABEL_RE.sub("", text(paragraph))
        found.extend(part.strip() for part in SENTENCE_RE.split(said) if part.strip())
    return found


def read_entry(key: str, section: str, body: str) -> dict:
    """A key's entry: its section, its fields as they stand and the sentences stating each fact it gives."""
    entry: dict = {"section": section}
    for name, value in FIELD_RE.findall(body):
        entry[FIELDS[name]] = text(value)
    said = sentences(body)
    for sentence in said:
        if sentence == ALWAYS:
            entry["always"] = sentence
        if ANONYMOUS_INCLUDED in sentence:
            entry["anonymous"] = {"included": True, "sentence": sentence}
        elif ANONYMOUS_EXCLUDED_RE.match(sentence):
            entry["anonymous"] = {"included": False, "sentence": sentence}
        value = ANONYMOUS_VALUE_RE.match(sentence)
        if value:
            entry["anonymousValue"] = {"value": value.group(1), "sentence": sentence}
        if REDACTED in sentence:
            entry["redactedOnServiceCalls"] = sentence
        if FROM_HEADER in sentence:
            entry.setdefault("fromHeader", {"sentence": sentence})
        for name, words in VALUE_SOURCES:
            if sentence.startswith(words):
                entry[name] = sentence
        for name, pattern in CALL_VALUES:
            value = pattern.match(sentence)
            if value:
                entry[name] = {"value": value.group(1), "sentence": sentence}
        if THROUGH_ENDPOINT_RE.match(sentence):
            entry["throughEndpoint"] = {"included": True, "sentence": sentence}
        elif NOT_THROUGH_ENDPOINT_RE.match(sentence):
            entry["throughEndpoint"] = {"included": False, "sentence": sentence}
        if sentence == SUPPORTED_SERVICES:
            entry["supportedServices"] = {"sentence": sentence, "services": read_supported_services(key, body)}
        for position, pattern in CHAIN_POSITIONS:
            if pattern.search(sentence):
                if entry.get("chainPosition", {}).get("position") not in (None, position):
                    raise ValueError(f"{GLOBAL_KEYS_PAGE} says {key} holds both the "
                                     f"{entry['chainPosition']['position']} and the {position} of the services in "
                                     "the chain that made requests: it was reworded")
                entry["chainPosition"] = {"position": position, "sentence": sentence}
    if "fromHeader" in entry:
        for sentence in said:
            named = HEADER_RE.match(sentence)
            if named:
                entry["fromHeader"].update({"header": named.group(1), "headerSentence": sentence})
                break
    return entry


def read_supported_services(key: str, body: str) -> list[dict]:
    """Each service of the list an entry gives after its words introducing the services that support its key: the
    item as it stands, the prefix it names and each action of it the item says does not."""
    start = body.find(SUPPORTED_SERVICES)
    opened = body.find("<ul", start)
    closed = body.find("</ul>", opened)
    if start < 0 or opened < 0 or closed < 0:
        raise ValueError(f"{GLOBAL_KEYS_PAGE} lists no services after {key}'s '{SUPPORTED_SERVICES}': its layout "
                         "changed")
    services = []
    for item in re.findall(r"<li[^>]*>(.*?)</li>", body[opened:closed], re.S):
        said = text(item)
        prefix = SERVICE_PREFIX_RE.search(said)
        if prefix is None:
            raise ValueError(f"{GLOBAL_KEYS_PAGE} lists '{said}' among the services supporting {key} without its "
                             "prefix: its layout changed")
        services.append({"item": said, "prefix": prefix.group(1), "exceptActions": SERVICE_EXCEPT_RE.findall(said)})
    if not services:
        raise ValueError(f"{GLOBAL_KEYS_PAGE} lists no services after {key}'s '{SUPPORTED_SERVICES}': its layout "
                         "changed")
    return services


def read_keys(page: str) -> dict[str, dict]:
    """Every key entry of the global condition keys page, under the section it is in."""
    sections = list(SECTION_RE.finditer(page))
    keys: dict[str, dict] = {}
    for index, section in enumerate(sections):
        end = sections[index + 1].start() if index + 1 < len(sections) else len(page)
        entries = list(ENTRY_RE.finditer(page, section.end(), end))
        for position, found in enumerate(entries):
            stop = entries[position + 1].start() if position + 1 < len(entries) else end
            key = text(found.group(1))
            if key in keys:
                raise ValueError(f"{GLOBAL_KEYS_PAGE} describes {key} twice: its layout changed")
            keys[key] = read_entry(key, text(section.group(2)), page[found.end():stop])
    if not keys:
        raise ValueError(f"{GLOBAL_KEYS_PAGE} gives no key entry: its layout changed")
    described = [key for key, entry in keys.items() if "availability" in entry]
    if len(described) < len(keys) / 2:
        raise ValueError(f"{GLOBAL_KEYS_PAGE} gives most keys no availability: its layout changed")
    if not any("always" in entry for entry in keys.values()):
        raise ValueError(f"{GLOBAL_KEYS_PAGE} says of no key '{ALWAYS}': it was reworded")
    for name, words in VALUE_SOURCES + CALL_VALUES:
        if not any(name in entry for entry in keys.values()):
            said = words if isinstance(words, str) else words.pattern
            raise ValueError(f"{GLOBAL_KEYS_PAGE} says of no key '{said}': it was reworded")
    for included, pattern in ((True, THROUGH_ENDPOINT_RE), (False, NOT_THROUGH_ENDPOINT_RE)):
        if not any(entry.get("throughEndpoint", {}).get("included") is included for entry in keys.values()):
            raise ValueError(f"{GLOBAL_KEYS_PAGE} says of no key '{pattern.pattern}': it was reworded")
    if not any("supportedServices" in entry for entry in keys.values()):
        raise ValueError(f"{GLOBAL_KEYS_PAGE} says of no key '{SUPPORTED_SERVICES}': it was reworded")
    for position, pattern in CHAIN_POSITIONS:
        if not any(entry.get("chainPosition", {}).get("position") == position for entry in keys.values()):
            raise ValueError(f"{GLOBAL_KEYS_PAGE} says of no key '{pattern.pattern}': it was reworded")
    return keys


def read_header_keys(page: str) -> list[dict]:
    """Each key the release notes say a header is matched against, with the header and the sentences saying so."""
    said = sentences(page)
    found: dict[tuple[str, str], dict] = {}
    for sentence in said:
        named = HEADER_KEY_RE.search(sentence)
        if named is None or (named.group(2), named.group(1)) in found:
            continue
        header, key = named.group(1), named.group(2)
        called = next((other for other in said if re.search(HEADER_NAMED_RE.format(re.escape(header)), other)), None)
        if called is None:
            raise ValueError(f"{HEADER_KEYS_PAGE} matches {key} against the driver's {header}, but no longer calls "
                             "that a header: it was reworded")
        found[(key, header)] = {"key": key, "header": header, "sentence": sentence, "headerSentence": called}
    if not found:
        raise ValueError(f"{HEADER_KEYS_PAGE} no longer names the header a key is matched against: it was reworded")
    return list(found.values())


def read_resource_regions(fetch) -> dict[str, dict]:
    """The sentence of each granted service's page saying it serves a resource only in the Region it is in."""
    regions = {}
    for namespace, (url, words) in RESOURCE_REGION_PAGES.items():
        said = next((sentence for sentence in sentences(fetch(url)) if words in sentence), None)
        if said is None:
            raise ValueError(f"{url} no longer says '{words}': it was reworded")
        regions[namespace] = {"page": url, "sentence": said}
    return regions


def said_on(url: str, page: str, words: str) -> dict:
    """The sentence of `page` holding `words`, refused when none does."""
    said = next((sentence for sentence in sentences(page) if words in sentence), None)
    if said is None:
        raise ValueError(f"{url} no longer says '{words}': it was reworded")
    return {"page": url, "sentence": said}


def read_gateway_endpoints(fetch) -> dict:
    """The endpoint service each gateway endpoint page names its service's, with the sentence naming it and the one
    saying the endpoint serves its own Region; the sentence saying a gateway endpoint's route tables send the requests
    of the instances in their subnets through it; and the one saying S3 sees their addresses in the VPC."""
    services, regions = [], []
    for url in GATEWAY_ENDPOINT_PAGES:
        page = fetch(url)
        named = [(sentence, GATEWAY_SERVICE_NAME_RE.search(sentence)) for sentence in sentences(page)]
        named = [{"page": url, "sentence": sentence, "serviceName": found.group(1)} for sentence, found in named
                 if found]
        if not named:
            raise ValueError(f"{url} names no endpoint service as 'select <name>.region.<service>.': it was "
                             "reworded")
        services.extend(named)
        regions.append(said_on(url, page, GATEWAY_REGION))
    return {
        "services": services,
        "region": regions,
        "routeTables": said_on(GATEWAY_ROUTING_PAGE, fetch(GATEWAY_ROUTING_PAGE), GATEWAY_ROUTE_TABLES),
        "addressesInVpc": said_on(GATEWAY_ENDPOINT_PAGES[0], fetch(GATEWAY_ENDPOINT_PAGES[0]),
                                  GATEWAY_ADDRESSES_IN_VPC),
    }


def read_endpoint_policy(page: str) -> dict:
    """The sentence saying an endpoint policy is checked beside the caller's policies, and the default policy, the
    document the page gives after saying the default grants full access."""
    beside = said_on(ENDPOINT_POLICY_PAGE, page, ENDPOINT_POLICY_BESIDE)
    start = page.find(DEFAULT_ENDPOINT_POLICY)
    block = PRE_RE.search(page, start) if start >= 0 else None
    if block is None:
        raise ValueError(f"{ENDPOINT_POLICY_PAGE} no longer gives a policy after '{DEFAULT_ENDPOINT_POLICY}': it was "
                         "reworded")
    try:
        document = json.loads(html.unescape(re.sub(r"<[^>]+>", "", block.group(1))))
    except json.JSONDecodeError as e:
        raise ValueError(f"{ENDPOINT_POLICY_PAGE}'s default endpoint policy is no JSON: {e}") from e
    return {"page": ENDPOINT_POLICY_PAGE, "beside": beside["sentence"], "defaultSentence": DEFAULT_ENDPOINT_POLICY,
            "defaultPolicy": document}


def read_principal_values(page: str) -> dict:
    """The principal key values table, row by row as it stands, and the row of the anonymous caller."""
    anchor = page.find(f'id="{PRINCIPAL_TABLE}"')
    table = TABLE_RE.search(page, anchor) if anchor >= 0 else None
    if table is None:
        raise ValueError(f"{VARIABLES_PAGE} has no principal key values table: its layout changed")
    rows = [[text(cell) for cell in CELL_RE.findall(row)] for row in ROW_RE.findall(table.group(0))]
    header, body = rows[0], rows[1:]
    if not header or header[0] != "Principal" or any(len(row) != len(header) for row in body):
        raise ValueError(f"{VARIABLES_PAGE}'s principal key values table changed its columns")
    values = [{"principal": row[0], "values": dict(zip(header[1:], row[1:]))} for row in body]
    anonymous = [row for row in values if row["principal"].startswith(ANONYMOUS_ROW)]
    if len(anonymous) != 1:
        raise ValueError(f"{VARIABLES_PAGE}'s principal key values table has no one row of '{ANONYMOUS_ROW}'")
    return {"page": f"{VARIABLES_PAGE}#{PRINCIPAL_TABLE}", "rows": values, "anonymousCaller": anonymous[0]}


def read_forwarded_call_service(page: str, keys: dict[str, dict]) -> dict:
    """The sentence of the forward access sessions page naming the keys a call made with them holds the service
    principal of the service that made it in, with every key it names; a key the global condition keys page does not
    describe is refused."""
    for sentence in sentences(page):
        found = FORWARDED_CALL_SERVICE_RE.search(sentence)
        if found is None:
            continue
        named = KEY_NAME_RE.findall(found.group(1))
        if not named:
            raise ValueError(f"{FAS_PAGE} names no key a forward access session's call holds the service principal "
                             "of the service that made it in: it was reworded")
        unknown = [key for key in named if key not in keys]
        if unknown:
            raise ValueError(f"{FAS_PAGE} says a forward access session's call holds the service principal of the "
                             f"service that made it in {unknown}, which {GLOBAL_KEYS_PAGE} does not describe")
        return {"page": FAS_PAGE, "sentence": sentence[found.start():], "keys": named}
    raise ValueError(f"{FAS_PAGE} no longer says which keys a forward access session's call holds the service "
                     "principal of the service that made it in: it was reworded")


def read_key_name_case(page: str) -> dict:
    """The Condition element page's sentence saying a key's name matches whatever its case: "Context key names are not
    case-sensitive. For example, including the aws:SourceIP context key is equivalent to testing for AWS:SourceIp"."""
    if KEY_NAME_CASE not in sentences(page):
        raise ValueError(f"{CONDITION_PAGE} no longer says '{KEY_NAME_CASE}': it was reworded")
    return {"page": CONDITION_PAGE, "sentence": KEY_NAME_CASE}


def read_forwarded_connection(page: str, keys: dict[str, dict]) -> dict:
    """The forward access sessions page's sentences saying which keys of the initial request a call made with them
    carries, each with the keys it names, spelled as the global condition keys page spells them, whose names match
    whatever their case (`read_key_name_case`): "the condition key values for aws:SourceVpce, aws:SourceVpc, and
    aws:VpcSourceIp from the initial request are not used in FAS requests" of an initial request made through a VPC
    endpoint (`notUsed`), and "A FAS request can occur after an initial request reaches a public AWS service endpoint.
    In this case, subsequent FAS requests use the same aws:SourceIP condition key value." (`same`). A page saying
    either no longer, or naming a key the global condition keys page does not describe, or one key in both, is
    refused."""
    by_case = {key.casefold(): key for key in keys}
    said = sentences(page)

    def named(where: str, names: str) -> list[str]:
        found = KEY_NAME_RE.findall(names)
        unknown = [name for name in found if name.casefold() not in by_case]
        if not found or unknown:
            raise ValueError(f"{FAS_PAGE} says {where} of {found}, of which {GLOBAL_KEYS_PAGE} does not describe "
                             f"{unknown}")
        return [by_case[name.casefold()] for name in found]

    not_used = [(sentence, match) for sentence in said for match in [FORWARDED_NOT_USED_RE.match(sentence)] if match]
    same = [(said[index + 1], match) for index, sentence in enumerate(said[:-1]) if sentence == FORWARDED_PUBLIC
            for match in [FORWARDED_SAME_RE.match(said[index + 1])] if match]
    if len(not_used) != 1 or len(same) != 1:
        raise ValueError(f"{FAS_PAGE} no longer says once which keys of the initial request a forward access "
                         "session's call carries: it was reworded")
    out = {"page": FAS_PAGE,
           "notUsed": {"sentence": not_used[0][0],
                       "keys": named("the keys a call after a request through a VPC endpoint does not use",
                                     not_used[0][1].group(1))},
           "same": {"sentence": f"{FORWARDED_PUBLIC} {same[0][0]}",
                    "keys": named("the keys a call after a request to a public endpoint uses the same values of",
                                  same[0][1].group(1))}}
    both = set(out["notUsed"]["keys"]) & set(out["same"]["keys"])
    if both:
        raise ValueError(f"{FAS_PAGE} says a forward access session's call both uses and does not use {sorted(both)}")
    return out


def read_simulator_context(page: str) -> dict:
    """The sentence of the policy simulator page saying which context keys it fills in itself, and every list of keys
    the list after it gives, by the name each gives its context ("Organization context:", Organization), as they
    stand."""
    said = next((found for found in PARAGRAPH_RE.finditer(page) if text(found.group(1)) == SIMULATOR_POPULATES), None)
    listed = LIST_RE.search(page, said.end()) if said is not None else None
    if listed is None:
        raise ValueError(f"{SIMULATOR_PAGE} no longer says '{SIMULATOR_POPULATES}' before a list: it was reworded")
    contexts = {}
    for item in ITEM_RE.findall(listed.group(0)):
        matched = CONTEXT_ITEM_RE.match(text(item))
        if matched is None:
            raise ValueError(f"{SIMULATOR_PAGE} lists '{text(item)}' as no context of keys: it was reworded")
        if matched.group(1) in contexts:
            raise ValueError(f"{SIMULATOR_PAGE} lists the {matched.group(1)} context twice: it was reworded")
        contexts[matched.group(1)] = matched.group(2).split(", ")
    if not contexts:
        raise ValueError(f"{SIMULATOR_PAGE} lists no context the simulator fills in: it was reworded")
    return {"page": SIMULATOR_PAGE, "sentence": SIMULATOR_POPULATES, "contexts": contexts}


def build(fetch) -> dict:
    keys = read_keys(fetch(GLOBAL_KEYS_PAGE))
    return {
        "_source": {
            "pages": [GLOBAL_KEYS_PAGE, f"{VARIABLES_PAGE}#{PRINCIPAL_TABLE}", HEADER_KEYS_PAGE, FAS_PAGE,
                      CONDITION_PAGE, SIMULATOR_PAGE,
                      *(url for url, _words in RESOURCE_REGION_PAGES.values()), *GATEWAY_ENDPOINT_PAGES,
                      GATEWAY_ROUTING_PAGE, ENDPOINT_POLICY_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every key entry of the IAM user guide's global condition keys page, with its section, "
                    "availability, data type and value type as they stand, and the sentence stating each fact the "
                    "entry gives: always in the request context, included or not for anonymous requests, its value "
                    "for one, redacted on a call a service makes on a caller's behalf, provided by the caller in an "
                    "HTTP header and which one, taking the requester's IP address, whether the request was sent "
                    "using TLS or the Region called, and its value on a call a service makes with forward access "
                    "sessions and on one the principal makes directly. Then every row of the policy variables page's "
                    "principal key values table, and the row of the anonymous caller; each header the Athena ODBC "
                    "driver's release notes say a key is matched against; and the sentence of each granted service's "
                    "page saying it serves a resource only at the endpoint of the Region the resource is in. Then the "
                    "forward access sessions page's sentence naming the keys a call made with them holds the service "
                    "principal of the service that made it in, with each key it names, and its sentences saying "
                    "which keys of the initial request such a call carries, with each key they name, read through the "
                    "Condition element page's sentence saying a key's name matches whatever its case. Then the policy "
                    "simulator "
                    "page's sentence saying which context keys it fills in itself, with every list "
                    "of them by its context. Then, of "
                    "the AWS PrivateLink guide, the endpoint service each gateway endpoint page names, with the "
                    "sentences saying a gateway endpoint serves its own Region, sends the requests of the instances in "
                    "the subnets of its route tables and has S3 see their addresses in the VPC; and the sentence "
                    "saying an endpoint policy is checked beside the caller's policies, with the default one.",
        },
        "keys": keys,
        "principalValues": read_principal_values(fetch(VARIABLES_PAGE)),
        "headerKeys": read_header_keys(fetch(HEADER_KEYS_PAGE)),
        "forwardedCallService": read_forwarded_call_service(fetch(FAS_PAGE), keys),
        "keyNameCase": read_key_name_case(fetch(CONDITION_PAGE)),
        "forwardedConnection": read_forwarded_connection(fetch(FAS_PAGE), keys),
        "simulatorContext": read_simulator_context(fetch(SIMULATOR_PAGE)),
        "calledInResourceRegion": read_resource_regions(fetch),
        "gatewayEndpoints": read_gateway_endpoints(fetch),
        "endpointPolicy": read_endpoint_policy(fetch(ENDPOINT_POLICY_PAGE)),
        "valueSources": {name: dict(group) for name, group in VALUE_SOURCE_GROUPS},
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, built: dict) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        built = build(fetch)
    except OSError as e:
        print(f"error: could not read a page ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, built):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the pages do: run "
                  f"tools/aws/fetch_iam_global_condition_keys.py and then make iam-global-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys, "
          f"{len(built['principalValues']['rows'])} principal rows)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
