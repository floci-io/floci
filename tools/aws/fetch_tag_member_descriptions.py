#!/usr/bin/env python3
"""Vendor what each operation's API reference says of the tag members its request carries into
tools/aws/sources/tag-member-descriptions.json, a source of the IAM tag-on-create table.

The tag-on-create table reads a request member as the tags an operation attaches by its name and shape alone. Two
questions about such a member are not in the Service Reference or in botocore's model, and its API reference page
answers both, in the member's own description:

- Whether a member named other than a bare tag name (`ResourceTags`, `AllocationResourceTag`) holds the tags of the
  resource the operation makes, or of the one a tagging operation tags. Most do: "The tags to assign to the backup
  plan.", Cost Explorer's TagResource "A list of tag key-value pairs to be added to the resource." Some hold tags of
  something else: CreateIpamPool's `AllocationResourceTag` holds "Tags that are required for resources that use CIDRs
  from this IPAM pool", CreateSecurityProfile's `AllowedAccessControlTags` "The list of tags that a security profile
  uses to restrict access to resources", and CreateAcmeEndpoint's `CertificateTags` "Tags to apply to certificates
  issued through this ACME endpoint."
- Whether a list of strings named other than a bare tag-keys name (`Keys`, `TagsToRemove`), in the request of an
  operation carrying no tags, lists the keys of the tags the operation removes. Glue's UntagResource `TagsToRemove`
  says "Tags to remove from this resource."
- Which of several tagging actions the Service Reference lists for an operation the tags it carries need. CreateLogGroup's
  `tags` says: "To assign tags when you create a log group, you must have either the logs:TagResource or logs:TagLogGroup
  permission."

The tag-on-create generator says which members of which operations ask either question
(`regen_iam_tag_on_create.description_requests`), from the Service Reference and the pinned botocore, and the
botocore model's `uid` gives each operation's page: https://docs.aws.amazon.com/goto/WebAPI/<uid>/<Operation> is the
link the AWS SDKs' own documentation points at. This script copies, for each member asked about, the sentence of its
description that answers the question, as it stands:

- a first sentence saying the tags go to what the operation makes (`ATTACHES_RES`), or saying they are tags of
  something else (`OTHER_RES`). A description saying neither is refused, so new wording fails rather than guessing.
- a first sentence saying the list holds the keys of the tags the operation removes (`KEYS_RES`), or something else
  (`OTHER_KEYS_RES`), refused when it says neither.
- a sentence saying the tags need either of two tagging actions (`EITHER_RE`). A member none of whose sentences says
  it gives nothing, and the generator refuses the operation until a page does.
- a sentence saying the tags a create carries need a tagging action (`NEEDS_RE`), asked of the tag members of every
  operation of a namespace the generator grants (`regen_iam_tag_on_create.STATED_TAGGING_NAMESPACES`): CreateBucket's
  `Tags` says "You must have the s3:TagResource permission to create a general purpose bucket with tags or the
  s3express:TagResource permission to create a directory bucket with tags." Every action the sentence names is copied,
  and a member none of whose sentences says it gives nothing.

Where an operation's API reference does not say whether a member holds the tags of what the request creates, the
guide page `GUIDE_PAGES` gives for the operation may, in a sentence it copies the same way (`GUIDE_ATTACHES_RE`).
StartChangeSet's `ChangeSetTags` says only "A list of objects specifying each key name and value for the
ChangeSetTags property.", and the AWS Marketplace Catalog API's access control page says "This request adds a tag to
the change set that's created with this request by including the tag in the ChangeSetTags property."

Where no guide does either, the CloudFormation schema of what the operation creates may (`SCHEMAS`), as AWS's own
statement of the property that holds a resource's tags: CreateInvoiceUnit's `ResourceTags` says only "The tag structure
that contains a tag key and value.", and the schema of `AWS::Invoicing::InvoiceUnit`, whose create handler calls
`invoicing:CreateInvoiceUnit`, tags it on creation through `/properties/ResourceTags`. The property is copied as
`tagProperty`.

A tagging action the Service Reference lists for an operation may be checked only for one member of its request, which
its API reference does not say either. Each page in `SCOPED_PAGES` is read for a paragraph saying so (`SCOPED_RE`),
copied as it stands, each operation it names given that action and member (`scopedTagging`): the Batch User Guide's
"batch:SetCapacityTags is a permission-only action. It is not a standalone API operation. Instead, AWS Batch evaluates
it as an additional authorization check whenever a CreateComputeEnvironment or UpdateComputeEnvironment request
includes capacityTags. If the request does not include capacityTags, the check is not performed." A page saying it of
no action is refused.

A page about another operation, or naming no such parameter, is refused. Nothing in the output is written by hand: the
generator takes each answer as it stands, checked against the Service Reference's tagging actions.

Run from anywhere in the repo:
    python3 tools/aws/fetch_tag_member_descriptions.py           # rewrite the vendored file
    python3 tools/aws/fetch_tag_member_descriptions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/tag-member-descriptions.json"
# The link to an operation's API reference page, by its botocore model's uid.
GOTO = "https://docs.aws.amazon.com/goto/WebAPI/{uid}/{operation}"

# A description whose first sentence gives the tags to what the operation makes or changes: Route 53's
# ChangeTagsForResource says "A complex type that contains a list of the tags that you want to add to the specified
# health check, health check source, or hosted zone".
ATTACHES_RES = (
    re.compile(r"^(?:An optional list of |A list of |The |Optional )?(?:[Tt]ags|tag keys and values|"
               r"(?:tag )?key-value pairs) (?:(?:to assign to|to attach to|to associate with|"
               r"that are assigned to|associated with|to be added to|to add to) \S|to add(?: or update)?\.)"),
    re.compile(r"^A complex type that contains a list of the tags that you want to add to the specified \S"),
    re.compile(r"^The tags to apply to (?:the|this) [\w ]+ resource(?: for [\w ]+)?\.$"),
    re.compile(r"^A list of key value map specifying tags associated to the [\w ]+ being created\.$"),
    re.compile(r"^A list of tag key value pairs that are associated with the resource\.$"),
    re.compile(r"^Adds a tag to a resource\.$"),
    re.compile(r"^The key-value pairs that can be used to tag and organize the \w+\.$"),
)
# A description whose first sentence gives the tags to something else: what may use the resource, or what it allows.
OTHER_RES = (
    re.compile(r"^Tags that are required for resources that \S"),
    re.compile(r"^The list of tags that an? [\w ]+ uses to restrict access to \S"),
    re.compile(r"^Tags to apply to [\w ]+ issued through this \S"),
    re.compile(r"^The [\w -]+ tags on which to filter\.$"),
    re.compile(r"^The tags to apply when the resource provider's resource targets are created\.$"),
    re.compile(r"^The tags to apply to the IAM roles provisioned in \S"),
    re.compile(r"^A set of tags to be associated with all resources created in the replication staging area\b"),
    re.compile(r"^Request to configure Staging Area tags during [\w ]+ creation\.$"),
    re.compile(r"^The tags that Image Builder applies to the Image Builder image resource that this pipeline's \S"),
    re.compile(r"^Tags that are applied to the AMI that Image Builder creates \S"),
    re.compile(r"^The metadata tags to assign to the Amazon EC2 instance that Image Builder launches \S"),
    re.compile(r"^A map of the key-value pairs of the tag or tags to assign to the newly created devices for \S"),
    # Application Migration Service's network migration definitions hold these beside the `tags` "to assign to the
    # network migration definition".
    re.compile(r"^Scope tags for the [\w ]+ to control access and organization\.$"),
)
# A description whose first sentence lists the keys of the tags the operation removes.
KEYS_RES = (
    re.compile(r"^(?:A list of |The (?:list of )?)?tag keys(?:\.$| to remove\.$| that are associated with the "
               r"resource \S| associated with tags that need to be removed from \S)"),
    re.compile(r"^(?:Specifies the|The) keys (?:in|of) the tags (?:that you want to remove|to be removed|"
               r"to remove from the [\w ]+ resource)\.$"),
    re.compile(r"^Keys for the tags to be removed\.$"),
    re.compile(r"^Tag keys that you remove from a resource\.$"),
    re.compile(r"^The key that's associated with the tag\.$"),
    re.compile(r"^(?:The t|T)ags to remove(?: from (?:this|the) \w+)?\.$"),
    re.compile(r"^A complex type that contains a list of the tags that you want to delete from the specified \S"),
)
# A description that says of a list of tag keys what it says of the tags themselves, as Billing's UntagResource does of
# its `resourceTagKeys`. It lists the keys of the tags removed only for an operation that untags, in a member named as
# tag keys (`UNTAGS_RE`, `NAMED_KEYS_RE`).
PAIRS_RE = re.compile(r"^A list of tag key value pairs that are associated with the resource\.$")
UNTAGS_RE = re.compile(r"^Untag[A-Z]")
NAMED_KEYS_RE = re.compile(r"[Tt]agKeys$")
# A description whose first sentence lists something other than tag keys.
OTHER_KEYS_RES = (
    re.compile(r"^A list of request parameters whose values [\w ]+ caches\.$"),
    re.compile(r"^The list of resources that an? [\w ]+ applies tag restrictions to in [\w ]+\.$"),
    re.compile(r"^A list of public keys to be used by [\w ]+ for authentication\.$"),
    re.compile(r"^A list of tags keys that [\w ]+ copy to [\w ]+\.$"),
    re.compile(r"^A list of keys for session tags that you want to set as transitive\.$"),
    re.compile(r"^Enter the existing custom tag keys for custom applications in your system\.$"),
    re.compile(r"^The tag keys whose values are synchronized from external resources to their resource targets\.$"),
    re.compile(r"^The public key portion of one or more key pairs used for SSH access to \S"),
    re.compile(r"^The tags keys to propagate to the S3 objects associated with \S"),
    re.compile(r"^To have the tags that you apply to this \w+ also be applied to the \S"),
)
# A sentence saying the tags a create carries need either of two tagging actions.
EITHER_RE = re.compile(r"^To assign tags when you create an? (?P<resource>[\w ]+), you must have either the "
                       r"(?P<first>[a-z0-9-]+:[A-Za-z]+) or (?P<second>[a-z0-9-]+:[A-Za-z]+) permission\.$")
# A sentence saying the tags a create carries need a tagging action, or one for each kind of what it creates.
NEEDS_RE = re.compile(r"^You must have the (?P<first>[a-z0-9-]+:[A-Za-z]+) permission to create an? [\w ]+ with tags"
                      r"(?: or the (?P<second>[a-z0-9-]+:[A-Za-z]+) permission to create an? [\w ]+ with tags)?\.$")

# The guide page that says whether a member holds the tags of what the request creates where an operation's API
# reference does not, by the operation it is about.
GUIDE_PAGES = {
    "aws-marketplace:StartChangeSet":
        "https://docs.aws.amazon.com/marketplace/latest/developerguide/catalog-api-access-control.html",
}
# The CloudFormation schema of the resource an operation creates, which names the property holding the resource's tags,
# where neither the operation's API reference nor a guide says whether a member holds them.
SCHEMAS = {
    "invoicing:CreateInvoiceUnit":
        "https://schema.cloudformation.us-east-1.amazonaws.com/aws-invoicing-invoiceunit.json",
}
# The guide pages saying a tagging action is checked only when a request carries one member.
SCOPED_PAGES = (
    "https://docs.aws.amazon.com/batch/latest/userguide/capacity-tags-access-policy.html",
)
# A guide's sentence saying a request's member holds the tags of what the request creates.
GUIDE_ATTACHES_RE = re.compile(r"^This request adds a tag to the (?P<resource>[\w ]+) that['\u2019]s created with this "
                               r"request by including the tag in the (?P<parameter>\w+) property\.$")
# A guide's paragraph saying a tagging action is checked only when a request carries one member.
SCOPED_RE = re.compile(r"^(?P<action>[a-z0-9-]+:[A-Za-z]+) is a permission-only action\. It is not a standalone API "
                       r"operation\. Instead, [\w ]+ evaluates it as an additional authorization check whenever an? "
                       r"(?P<operations>[A-Z]\w+(?: or [A-Z]\w+)*) request includes (?P<member>\w+)\. If the request "
                       r"does not include (?P=member), the check is not performed\.$")
MAIN_RE = re.compile(r'<div id="main-col-body">(.*?)<div id="(?:js_error_message|footer)', re.S)
GUIDE_PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(.*?)</p>", re.S)
CODE_SPACE_RE = re.compile(r" (?=[.,;:])")

TITLE_RE = re.compile(r'<h1 class="topictitle"[^>]*>\s*([^<]+?)\s*</h1>')
HEADING_RE = re.compile(r"<h2[^>]*>\s*([^<]+?)\s*</h2>")
ENTRY_RE = re.compile(r"<dt[^>]*>(?P<term>.*?)</dt>\s*<dd>(?P<description>.*?)</dd>", re.S)
TERM_RE = re.compile(r"<b>(.*?)</b>", re.S)
PARAGRAPH_RE = re.compile(r"<p>(.*?)</p>", re.S)
# The end of a sentence: a period followed by a space and a capital letter.
SENTENCE_END_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")


def text(fragment: str) -> str:
    return " ".join(html.unescape(re.sub(r"<[^>]+>", " ", fragment)).split())


def parameters(page: str, url: str, operation: str) -> dict[str, list[str]]:
    """Each request parameter of the API reference page on `operation`, by the name its first part goes by
    (`AllocationResourceTag.N` as `AllocationResourceTag`), with its description's paragraphs."""
    title = TITLE_RE.search(page)
    if title is None or title.group(1) != operation:
        raise ValueError(f"{url} is about {title.group(1) if title else 'no operation'}, not {operation}")
    headings = [(match.start(), match.group(1)) for match in HEADING_RE.finditer(page)]
    # A REST API's page splits them into its URI's parameters and its body's. They end at the next heading, the
    # response's, or its errors' where the operation returns nothing (Elastic Beanstalk's UpdateTagsForResource).
    request = [heading.endswith("Request Parameters") or heading == "Request Body" for _at, heading in headings]
    start = next((at for (at, _heading), part in zip(headings, request) if part), None)
    end = next((at for (at, heading), part in zip(headings, request)
                if start is not None and at > start and not part and (heading.startswith("Response")
                                                                       or heading == "Errors")), None)
    if start is None or end is None:
        raise ValueError(f"{url} has no request parameters before its response or errors: its layout changed")
    found = {}
    for entry in ENTRY_RE.finditer(page, start, end):
        term = TERM_RE.search(entry.group("term"))
        if term is None:
            continue
        name = text(term.group(1)).split(".", 1)[0]
        found.setdefault(name, [text(paragraph) for paragraph in PARAGRAPH_RE.findall(entry.group("description"))])
    if not found:
        raise ValueError(f"{url} describes no request parameters: its layout changed")
    return found


def sentences(paragraph: str) -> list[str]:
    return [sentence for sentence in SENTENCE_END_RE.split(paragraph) if sentence]


def guide_paragraphs(page: str, url: str) -> list[str]:
    """The paragraphs of a guide page's body, as text, without the space a code span leaves before the punctuation
    after it (`includes <code>capacityTags</code>.`)."""
    body = MAIN_RE.search(page)
    if body is None:
        raise ValueError(f"{url} has no body: its layout changed")
    return [CODE_SPACE_RE.sub("", text(paragraph)) for paragraph in GUIDE_PARAGRAPH_RE.findall(body.group(1))]


def guide_attaches(operation: str, parameter: str, page: str, url: str) -> str | None:
    """The guide's sentence saying `parameter` of a request for `operation` holds the tags of what it creates."""
    name = operation.split(":", 1)[1]
    for paragraph in guide_paragraphs(page, url):
        if name not in paragraph:
            continue
        for sentence in sentences(paragraph):
            found = GUIDE_ATTACHES_RE.match(sentence)
            if found is not None and found.group("parameter") == parameter:
                return sentence
    return None


def schema_attaches(operation: str, parameter: str, schema: str) -> str | None:
    """The property AWS's CloudFormation schema tags its resource through on creation, where it goes by `parameter`'s
    name and the schema's create handler calls `operation`."""
    described = json.loads(schema)
    tagging = described.get("tagging", {})
    created = operation in described.get("handlers", {}).get("create", {}).get("permissions", [])
    if created and tagging.get("tagOnCreate") is True and tagging.get("tagProperty") == f"/properties/{parameter}":
        return tagging["tagProperty"]
    return None


def scoped_tagging(page: str, url: str) -> list[dict]:
    """The tagging actions the guide says are checked only when a request carries one member, for each operation it
    names, in the action's namespace; a page saying it of none is refused."""
    scoped = []
    for paragraph in guide_paragraphs(page, url):
        found = SCOPED_RE.match(paragraph)
        if found is None:
            continue
        namespace = found.group("action").split(":", 1)[0]
        for name in found.group("operations").split(" or "):
            scoped.append({"operation": f"{namespace}:{name}", "action": found.group("action"),
                           "member": found.group("member"), "page": url, "sentence": paragraph})
    if not scoped:
        raise ValueError(f"{url} no longer says a tagging action is checked only for one member: its wording changed")
    return scoped


def elsewhere(operation: str) -> str | None:
    """The page that answers for `operation` what its API reference does not, a guide's or a schema, if it has one."""
    return GUIDE_PAGES.get(operation) or SCHEMAS.get(operation)


def answer(request: dict, page: str, guide: str | None = None) -> dict | None:
    """What the page says to `request`'s question about its parameter: whether the tags go to what the operation
    makes (`attaches`), which tagging actions the tags need either of (`eitherOf`), or which they need (`needs`); None
    where a page gives no tagging actions. Where the API reference says neither of `attaches`, the guide page of the
    operation (`GUIDE_PAGES`), or the schema of what it creates (`SCHEMAS`), given as `guide`, may say it holds
    them."""
    operation, parameter, url = request["operation"], request["parameter"], request["page"]
    described = parameters(page, url, operation.split(":", 1)[1]).get(parameter)
    if not described:
        raise ValueError(f"{url} describes no parameter {parameter}")
    head = {"operation": operation, "parameter": parameter, "page": url}
    if request["question"] == "keys":
        first = sentences(described[0])[0] if described[0] else ""
        if (any(pattern.match(first) for pattern in KEYS_RES)
                or (PAIRS_RE.match(first) and UNTAGS_RE.match(operation.split(":", 1)[1])
                    and NAMED_KEYS_RE.search(parameter))):
            return {**head, "keys": True, "sentence": first}
        if any(pattern.match(first) for pattern in OTHER_KEYS_RES):
            return {**head, "keys": False, "sentence": first}
        raise ValueError(f"{url} says neither that {parameter} lists the keys of the tags {operation} removes nor that "
                         f"it lists something else: {first!r}")
    if request["question"] == "attaches":
        first = sentences(described[0])[0] if described[0] else ""
        if any(pattern.match(first) for pattern in ATTACHES_RES):
            return {**head, "attaches": True, "sentence": first}
        if any(pattern.match(first) for pattern in OTHER_RES):
            return {**head, "attaches": False, "sentence": first}
        if guide is not None and operation in SCHEMAS:
            tagged = schema_attaches(operation, parameter, guide)
            if tagged is not None:
                return {**head, "page": SCHEMAS[operation], "attaches": True, "tagProperty": tagged}
        said = (guide_attaches(operation, parameter, guide, GUIDE_PAGES[operation])
                if guide is not None and operation in GUIDE_PAGES else None)
        if said is not None:
            return {**head, "page": GUIDE_PAGES[operation], "attaches": True, "sentence": said}
        raise ValueError(f"{url} says neither that {parameter} holds the tags of what {operation} makes nor that it "
                         f"holds tags of something else: {first!r}")
    if request["question"] == "needs":
        for paragraph in described:
            for sentence in sentences(paragraph):
                found = NEEDS_RE.match(sentence)
                if found is not None:
                    named = (found.group("first"), found.group("second"))
                    return {**head, "needs": list(dict.fromkeys(action for action in named if action)),
                            "sentence": sentence}
        return None
    for paragraph in described:
        for sentence in sentences(paragraph):
            found = EITHER_RE.match(sentence)
            if found is not None:
                return {**head, "eitherOf": list(dict.fromkeys((found.group("first"), found.group("second")))),
                        "sentence": sentence}
    return None


def build(requests: list[dict], fetch, scoped_pages: tuple[str, ...] = SCOPED_PAGES) -> dict:
    """The answers of every request, and what each of `scoped_pages` says, each page read once."""
    pages: dict[str, str] = {}
    answers: dict[str, list[dict]] = {"attaches": [], "keys": [], "eitherOf": [], "needs": []}
    for request in sorted(requests, key=lambda item: (item["operation"], item["parameter"], item["question"])):
        if request["page"] not in pages:
            pages[request["page"]] = fetch(request["page"])
        guide = elsewhere(request["operation"])
        if guide is not None and guide not in pages:
            pages[guide] = fetch(guide)
        found = answer(request, pages[request["page"]], None if guide is None else pages[guide])
        if found is not None:
            answers[request["question"]].append(found)
    scoped = []
    for url in scoped_pages:
        if url not in pages:
            pages[url] = fetch(url)
        scoped += scoped_tagging(pages[url], url)
    return {
        "_source": {
            "pages": sorted(pages),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence of each tag member's API reference description saying whether it holds the tags "
                    "of what the operation makes, whether it lists the keys of the tags the operation removes, which "
                    "tagging actions the tags need either of, or which they need, copied as it stands, and the guide "
                    "pages' sentences and the CloudFormation schema's tag property answering what an API reference does not.",
        },
        "requests": [{key: request[key] for key in ("operation", "parameter", "question", "page")}
                     for request in sorted(requests, key=lambda item: (item["operation"], item["parameter"],
                                                                       item["question"]))],
        "members": answers["attaches"],
        "keys": answers["keys"],
        "tagging": answers["eitherOf"],
        "needs": answers["needs"],
        "scopedTagging": scoped,
    }


def cached(fetch):
    pages: dict[str, str] = {}

    def read(url: str) -> str:
        if url not in pages:
            pages[url] = fetch(url)
        return pages[url]
    return read


def page_for(operation: str, uid: str) -> str:
    """The API reference page of the operation, by its botocore model's uid."""
    return GOTO.format(uid=uid, operation=operation.split(":", 1)[1])


def fetch_all(fetch=fetch_url) -> tuple:
    """The page reader `stale` reads the vendored requests' pages with, each once."""
    return (cached(fetch),)


def stale(vendored: dict, fetch, scoped_pages: tuple[str, ...] = SCOPED_PAGES) -> bool:
    """Whether the pages now answer the vendored requests otherwise than the file, its date aside."""
    built = build(vendored.get("requests", []), fetch, scoped_pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def requests_from_generator() -> list[dict]:
    """The members the tag-on-create generator asks about, each with its operation's page."""
    import regen_iam_tag_on_create as generator
    from regen_iam_authorized_actions import fetch_references
    from regen_partitions import resolve_botocore_data
    documents, _ = fetch_references(None)
    data, _ = resolve_botocore_data(None)
    return [{"operation": request["operation"], "parameter": request["parameter"], "question": request["question"],
             "page": page_for(request["operation"], request["uid"])}
            for request in generator.description_requests(documents, data)]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        if args.verify:
            vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
            if stale(vendored, cached(fetch)):
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the API reference does: run "
                      f"tools/aws/fetch_tag_member_descriptions.py and then make iam-tag-on-create-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the API reference")
            return 0
        built = build(requests_from_generator(), cached(fetch))
    except OSError as e:
        print(f"error: could not read the API reference ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['members'])} member(s), {len(built['keys'])} list(s) of "
          f"tag keys, {len(built['tagging'])} operation(s) needing either of two tagging actions, "
          f"{len(built['needs'])} needing a tagging action)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
