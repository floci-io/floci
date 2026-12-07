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

- a first sentence saying the tags go to what the operation makes (`ATTACHES_RE`), or saying they are tags of
  something else (`OTHER_RES`). A description saying neither is refused, so new wording fails rather than guessing.
- a first sentence saying the list holds the keys of the tags the operation removes (`KEYS_RES`), or something else
  (`OTHER_KEYS_RES`), refused when it says neither.
- a sentence saying the tags need either of two tagging actions (`EITHER_RE`). A member none of whose sentences says
  it gives nothing, and the generator refuses the operation until a page does.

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

# A description whose first sentence gives the tags to what the operation makes or changes.
ATTACHES_RE = re.compile(r"^(?:An optional list of |A list of |The |Optional )?(?:[Tt]ags|tag keys and values|"
                         r"(?:tag )?key-value pairs) (?:(?:to assign to|to attach to|to associate with|"
                         r"that are assigned to|associated with|to be added to|to add to) \S|to add or update\.)")
# A description whose first sentence gives the tags to something else: what may use the resource, or what it allows.
OTHER_RES = (
    re.compile(r"^Tags that are required for resources that \S"),
    re.compile(r"^The list of tags that an? [\w ]+ uses to restrict access to \S"),
    re.compile(r"^Tags to apply to [\w ]+ issued through this \S"),
    re.compile(r"^The [\w -]+ tags on which to filter\.$"),
)
# A description whose first sentence lists the keys of the tags the operation removes.
KEYS_RES = (
    re.compile(r"^(?:A list of |The )?tag keys(?:\.$| to remove\.$| that are associated with the resource \S| associated "
               r"with tags that need to be removed from \S)"),
    re.compile(r"^(?:Specifies the|The) keys (?:in|of) the tags (?:that you want to remove|to be removed)\.$"),
    re.compile(r"^The key that's associated with the tag\.$"),
    re.compile(r"^Tags to remove from this \w+\.$"),
)
# A description whose first sentence lists something other than tag keys.
OTHER_KEYS_RES = (
    re.compile(r"^A list of request parameters whose values [\w ]+ caches\.$"),
    re.compile(r"^The list of resources that an? [\w ]+ applies tag restrictions to in [\w ]+\.$"),
    re.compile(r"^A list of public keys to be used by [\w ]+ for authentication\.$"),
    re.compile(r"^A list of tags keys that [\w ]+ copy to [\w ]+\.$"),
    re.compile(r"^A list of keys for session tags that you want to set as transitive\.$"),
)
# A sentence saying the tags a create carries need either of two tagging actions.
EITHER_RE = re.compile(r"^To assign tags when you create an? (?P<resource>[\w ]+), you must have either the "
                       r"(?P<first>[a-z0-9-]+:[A-Za-z]+) or (?P<second>[a-z0-9-]+:[A-Za-z]+) permission\.$")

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


def answer(request: dict, page: str) -> dict | None:
    """What the page says to `request`'s question about its parameter: whether the tags go to what the operation
    makes (`attaches`), or which tagging actions the tags need (`eitherOf`); None where a page gives no tagging
    actions."""
    operation, parameter, url = request["operation"], request["parameter"], request["page"]
    described = parameters(page, url, operation.split(":", 1)[1]).get(parameter)
    if not described:
        raise ValueError(f"{url} describes no parameter {parameter}")
    head = {"operation": operation, "parameter": parameter, "page": url}
    if request["question"] == "keys":
        first = sentences(described[0])[0] if described[0] else ""
        if any(pattern.match(first) for pattern in KEYS_RES):
            return {**head, "keys": True, "sentence": first}
        if any(pattern.match(first) for pattern in OTHER_KEYS_RES):
            return {**head, "keys": False, "sentence": first}
        raise ValueError(f"{url} says neither that {parameter} lists the keys of the tags {operation} removes nor that "
                         f"it lists something else: {first!r}")
    if request["question"] == "attaches":
        first = sentences(described[0])[0] if described[0] else ""
        if ATTACHES_RE.match(first):
            return {**head, "attaches": True, "sentence": first}
        if any(pattern.match(first) for pattern in OTHER_RES):
            return {**head, "attaches": False, "sentence": first}
        raise ValueError(f"{url} says neither that {parameter} holds the tags of what {operation} makes nor that it "
                         f"holds tags of something else: {first!r}")
    for paragraph in described:
        for sentence in sentences(paragraph):
            found = EITHER_RE.match(sentence)
            if found is not None:
                return {**head, "eitherOf": list(dict.fromkeys((found.group("first"), found.group("second")))),
                        "sentence": sentence}
    return None


def build(requests: list[dict], fetch) -> dict:
    """The answers of every request, each page read once."""
    pages: dict[str, str] = {}
    answers: dict[str, list[dict]] = {"attaches": [], "keys": [], "eitherOf": []}
    for request in sorted(requests, key=lambda item: (item["operation"], item["parameter"], item["question"])):
        if request["page"] not in pages:
            pages[request["page"]] = fetch(request["page"])
        found = answer(request, pages[request["page"]])
        if found is not None:
            answers[request["question"]].append(found)
    return {
        "_source": {
            "pages": sorted(pages),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence of each tag member's API reference description saying whether it holds the tags "
                    "of what the operation makes, whether it lists the keys of the tags the operation removes, or "
                    "which tagging actions the tags need, copied as it stands.",
        },
        "requests": [{key: request[key] for key in ("operation", "parameter", "question", "page")}
                     for request in sorted(requests, key=lambda item: (item["operation"], item["parameter"],
                                                                       item["question"]))],
        "members": answers["attaches"],
        "keys": answers["keys"],
        "tagging": answers["eitherOf"],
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


def stale(vendored: dict, fetch) -> bool:
    """Whether the pages now answer the vendored requests otherwise than the file, its date aside."""
    built = build(vendored.get("requests", []), fetch)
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
          f"tag keys, {len(built['tagging'])} operation(s) needing either of two tagging actions)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
