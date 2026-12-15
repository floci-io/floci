#!/usr/bin/env python3
"""Vendor what the AWS CodeArtifact user guide says a request is checked on, where neither botocore nor the Service
Reference says it, into tools/aws/sources/codeartifact-permissions.json, a source of the IAM tables.

The guide's page on copying packages gives the permissions CopyPackageVersions is checked as, each on the repository
of the request it names:

    The user calling copy-package-versions must have the ReadFromRepository permission on the source repository and
    the CopyPackageVersions permission on the destination repository.

    https://docs.aws.amazon.com/codeartifact/latest/ug/copy-package.html

The Service Reference lists `package` and `repository` for CopyPackageVersions and `repository` for
ReadFromRepository, but not which repository of the request each is checked on, and botocore does not say it as data
either. Its page on repository policies gives the ARN of a package that has no namespace, which the Service
Reference's `package` format, `package/${DomainName}/${RepositoryName}/${PackageFormat}/${PackageNamespace}/
${PackageName}`, leaves to the request:

    The ARN for an npm package without a scope has the empty string for the namespace field. For example, the
    following is the ARN for a package without a scope and with name react in the my_repo repository in domain
    my_domain.
    arn:aws:codeartifact:region-id:111122223333:package/my_domain/my_repo/npm//react

    https://docs.aws.amazon.com/codeartifact/latest/ug/repo-policies.html

The same page gives the action a publish of a package version is checked for, on the package, and what a publish of
some formats' package versions needs beside it:

    The codeartifact:PublishPackageVersion action is used to control permission to publish new versions of a package.
    The resource used with this action must be a package.
    ...
    To grant permission to publish Maven and NuGet package versions, add the following permissions in addition to
    codeartifact:PublishPackageVersion.
      1. NuGet: codeartifact:ReadFromRepository and specify the repository resource
      2. Maven: codeartifact:PutPackageMetadata

Its permissions reference gives, for each operation, the actions it needs, each with the sentences saying what it is
required for, and the resources they are checked on. Some actions are no operation of botocore's, as a package
manager's requests to a repository's endpoint are no API call:

    | ReadFromRepository | codeartifact:ReadFromRepository                                           | ...repository/... |
    |                    | Required to read from a repository using a package manager client.        |                   |

    https://docs.aws.amazon.com/codeartifact/latest/ug/auth-and-access-control-permissions-reference.html

This script copies each sentence of the first kind as it stands, with the operation its command calls and each
permission it names and the resource it names it on, each example ARN of the second page with the paragraph it
follows, the publish sentence of the second page with its action and resource and each item of the list after the
sentence leading it with its format, its action and the resource it names where it names one, and each row of the
third page: its operation, each action with the sentences saying what it is required for
(and the sentence leading them, where one does), and each resource's ARN as the page writes it. Nothing in the output
is written by hand: tools/aws/regen_iam_request_resources.py reads the first sentences and the example ARNs against
botocore's requests, and tools/aws/regen_iam_authorized_actions.py reads the publish permissions and the third page
against the Service Reference's actions and botocore's package formats.

Run from anywhere in the repo:
    python3 tools/aws/fetch_codeartifact_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_codeartifact_permissions.py --verify  # online: the file still says what the pages do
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

COPY_PAGE = "https://docs.aws.amazon.com/codeartifact/latest/ug/copy-package.html"
POLICIES_PAGE = "https://docs.aws.amazon.com/codeartifact/latest/ug/repo-policies.html"
REFERENCE_PAGE = "https://docs.aws.amazon.com/codeartifact/latest/ug/auth-and-access-control-permissions-reference.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/codeartifact-permissions.json"

# A sentence giving the permissions the command it names is checked as, each on a resource of its request.
CALLER_RE = re.compile(r"^The user calling (?P<command>[a-z]+(?:-[a-z]+)+) must have (?P<clauses>.+)\.$")
# One permission of such a sentence and the resource it is checked on.
CLAUSE_RE = re.compile(r"^the (?P<action>[A-Z][A-Za-z]+) permission on the (?P<resource>[a-z]+(?: [a-z]+)*)$")
# A paragraph saying the code block after it is the ARN of something.
ARN_LEAD_RE = re.compile(r"\bthe following is the ARN for\b")
# The permissions reference's table of operations: its header row names the operations, their actions and resources.
REFERENCE_HEADER_RE = re.compile(r"<th>\s*AWS CodeArtifact API operations\s*</th>")
# A paragraph naming one action and nothing else, of any namespace: GetAuthorizationToken's row names
# sts:GetServiceBearerToken beside codeartifact:GetAuthorizationToken.
ACTION_RE = re.compile(r"^[a-z0-9][a-z0-9-]*:[A-Z][A-Za-z]+$")
# A paragraph and the code block right after it.
# "The codeartifact:PublishPackageVersion action is used to control permission to publish new versions of a package. The
# resource used with this action must be a package.", the page setting a code span apart with a space before a period.
PUBLISH_RE = re.compile(r"^(?P<sentence>The (?P<action>[a-z0-9-]+:[A-Z][A-Za-z]+) action is used to control permission "
                        r"to publish new versions of a package ?\. The resource used with this action must be an? "
                        r"(?P<resource>[a-z][a-z-]*) ?\.)")
# "To grant permission to publish Maven and NuGet package versions, add the following permissions in addition to
# codeartifact:PublishPackageVersion."
FORMAT_LEAD_RE = re.compile(r"^To grant permission to publish (?P<formats>[A-Za-z]+(?:(?:,| and|, and) [A-Za-z]+)*) "
                            r"package versions, add the following permissions in addition to "
                            r"(?P<action>[a-z0-9-]+:[A-Z][A-Za-z]+) ?\.$")
# "NuGet: codeartifact:ReadFromRepository and specify the repository resource", "Maven: codeartifact:PutPackageMetadata"
FORMAT_ITEM_RE = re.compile(r"^(?P<format>[A-Za-z]+): (?P<action>[a-z0-9-]+:[A-Z][A-Za-z]+)"
                            r"(?: and specify the (?P<resource>[a-z][a-z-]*) resource)?$")
# A paragraph and the ordered list right after it.
LIST_RE = re.compile(r"<p>(?P<lead>(?:(?!</p>).)*)</p>\s*<div class=\"orderedlist\">\s*<ol>(?P<items>.*?)</ol>", re.S)
EXAMPLE_RE = re.compile(r"<p>(?P<lead>(?:(?!</p>).)*?)</p>\s*<pre[^>]*>(?P<code>.*?)</pre>", re.S)


def text(fragment: str) -> str:
    """A fragment of the page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def code(fragment: str) -> str:
    """A code block as the text it shows, the page's copy button left out and nothing put between its parts."""
    fragment = re.sub(r'<div class="code-btn-container">.*?</div></div>', "", fragment, flags=re.S)
    return html.unescape(re.sub(r"<[^>]+>", "", re.sub(r"<!--.*?-->", "", fragment, flags=re.S))).strip()


def operation_of(command: str) -> str:
    """The API operation a CLI command calls: `copy-package-versions` calls CopyPackageVersions."""
    return "".join(word.capitalize() for word in command.split("-"))


def read_caller_permissions(page: str) -> list[dict]:
    """Each sentence of the page giving the permissions a command is checked as, with the operation it calls and each
    permission it names, as an action of the namespace, and the resource of the request it names it on."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S):
        sentence = text(paragraph)
        match = CALLER_RE.match(sentence)
        if match is None:
            continue
        clauses = [CLAUSE_RE.match(clause) for clause in match.group("clauses").split(" and ")]
        if not all(clauses):
            raise ValueError(f"{COPY_PAGE} says '{sentence}', which does not name each permission and its "
                             f"resource as it did: its layout changed")
        found.append({"operation": operation_of(match.group("command")), "sentence": sentence,
                      "permissions": [{"action": "codeartifact:" + clause.group("action"),
                                       "resource": clause.group("resource")} for clause in clauses]})
    if not found:
        raise ValueError(f"{COPY_PAGE} says no permissions a command is checked as: its layout changed")
    return found


def read_arn_examples(page: str) -> list[dict]:
    """Each ARN the page gives in a code block after a paragraph saying what it is the ARN for, with that paragraph."""
    found = [{"paragraph": text(match.group("lead")), "arn": code(match.group("code"))}
             for match in EXAMPLE_RE.finditer(page) if ARN_LEAD_RE.search(text(match.group("lead")))]
    found = [example for example in found if example["arn"].startswith("arn:")]
    if not found:
        raise ValueError(f"{POLICIES_PAGE} gives no example ARN after a paragraph saying what it is for: its "
                         f"layout changed")
    return found


def read_publish_permissions(page: str) -> dict:
    """The action a publish of a package version is checked for and the resource it is checked on, from the one sentence
    giving them, and what a publish of some formats' package versions needs beside it, from the one sentence leading
    a list of them: each item with its format, its action and the resource it names, where it names one. A page giving
    either sentence other than once, or an item of the list in other words, is refused as a layout change."""
    said = [match for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S)
            if (match := PUBLISH_RE.match(text(paragraph)))]
    lists = [(match, lead) for match in LIST_RE.finditer(page)
             if FORMAT_LEAD_RE.match(lead := text(match.group("lead")))]
    if len(said) != 1 or len(lists) != 1:
        raise ValueError(f"{POLICIES_PAGE} gives the action a publish is checked for {len(said)} times and the "
                         f"permissions a format's publish needs beside it {len(lists)} times, not once each: its "
                         f"layout changed")
    permissions = []
    for item in re.findall(r"<li>(.*?)</li>", lists[0][0].group("items"), re.S):
        sentence = text(item)
        match = FORMAT_ITEM_RE.match(sentence)
        if match is None:
            raise ValueError(f"{POLICIES_PAGE} says '{sentence}', which does not give a format and the permission its "
                             f"publish needs as it did: its layout changed")
        permissions.append({"sentence": sentence, "format": match.group("format"), "action": match.group("action"),
                            **({"resource": match.group("resource")} if match.group("resource") else {})})
    if not permissions:
        raise ValueError(f"{POLICIES_PAGE} lists no permission a format's publish needs: its layout changed")
    return {"sentence": said[0].group("sentence"), "action": said[0].group("action"),
            "resource": said[0].group("resource"), "formats": {"lead": lists[0][1], "permissions": permissions}}


def read_permissions_reference(page: str) -> list[dict]:
    """Each row of the permissions reference's table of operations: the operation, each action it names with the
    sentences after it saying what it is required for, the sentence leading them where one does, and each resource's
    ARN as the page writes it. A row naming no action or no resource, or a sentence before its first action that is
    not the one lead, is refused as a layout change rather than read short."""
    tables = [table for table in re.findall(r"<table[^>]*>.*?</table>", page, re.S) if REFERENCE_HEADER_RE.search(table)]
    if len(tables) != 1:
        raise ValueError(f"{REFERENCE_PAGE} has {len(tables)} tables of operations, not one: its layout changed")
    found = []
    for row in re.findall(r"<tr>(.*?)</tr>", tables[0], re.S):
        cells = re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)
        if not cells:
            continue
        if len(cells) != 3:
            raise ValueError(f"{REFERENCE_PAGE} has a row of {len(cells)} cells, not an operation, its actions and "
                             f"its resources: its layout changed")
        operation = text(cells[0])
        lead, permissions = [], []
        for paragraph in re.findall(r"<p>(.*?)</p>", cells[1], re.S):
            said = text(paragraph)
            if ACTION_RE.match(said):
                permissions.append({"action": said, "sentences": []})
            elif permissions:
                permissions[-1]["sentences"].append(said)
            else:
                lead.append(said)
        # A cell giving one ARN may give it bare, with no paragraph around it.
        resources = [code(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", cells[2], re.S)
                     or ([cells[2]] if text(cells[2]) else [])]
        if not permissions or not resources or len(lead) > 1:
            raise ValueError(f"{REFERENCE_PAGE} gives {operation} {len(permissions)} actions, {len(resources)} "
                             f"resources and {len(lead)} leading sentences: its layout changed")
        found.append({"operation": operation, **({"lead": lead[0]} if lead else {}), "permissions": permissions,
                      "resources": resources})
    if not found:
        raise ValueError(f"{REFERENCE_PAGE} lists no operation: its layout changed")
    return found


def build(copy_page: str, policies_page: str, reference_page: str) -> dict:
    return {
        "_source": {
            "pages": [COPY_PAGE, POLICIES_PAGE, REFERENCE_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of the copy page giving the permissions a command is checked as, copied as it "
                    "stands, with the operation its command calls and each permission it names and the resource it "
                    "names it on; each example ARN of the repository policies page with the paragraph it follows; its "
                    "sentence giving the action a publish is checked for and the resource it is on, with the action "
                    "and the resource, and each item of the list after the sentence leading what a format's publish "
                    "needs beside it, with its format, its action and the resource it names where it names one; and "
                    "each row of the permissions reference, its operation, each action with the sentences saying what "
                    "it is required for, and each resource's ARN as the page writes it.",
        },
        "callerPermissions": read_caller_permissions(copy_page),
        "arnExamples": read_arn_examples(policies_page),
        "publishPermissions": read_publish_permissions(policies_page),
        "permissionsReference": read_permissions_reference(reference_page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, str, str]:
    """The copy page, the repository policies page and the permissions reference."""
    return fetch(COPY_PAGE), fetch(POLICIES_PAGE), fetch(REFERENCE_PAGE)


def stale(vendored: dict, copy_page: str, policies_page: str, reference_page: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(copy_page, policies_page, reference_page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the AWS CodeArtifact documentation ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what {COPY_PAGE}, {POLICIES_PAGE} and "
                  f"{REFERENCE_PAGE} do: run tools/aws/fetch_codeartifact_permissions.py and then make "
                  f"iam-request-resources-sync iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches {COPY_PAGE}, {POLICIES_PAGE} and {REFERENCE_PAGE}")
        return 0
    built = build(*pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['callerPermissions'])} operations' permissions, "
          f"{len(built['arnExamples'])} example ARNs, "
          f"{len(built['publishPermissions']['formats']['permissions'])} formats' publish permissions, "
          f"{len(built['permissionsReference'])} operations of the permissions reference)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
