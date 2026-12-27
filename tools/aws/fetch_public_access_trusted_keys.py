#!/usr/bin/env python3
"""Vendor the condition keys each service's block public access page trusts, with the data type AWS gives each key, and
the calls its settings refuse, into tools/aws/sources/public-access-trusted-keys.json, the source of
regen_public_access_trusted_keys.py.

A resource policy that allows everyone is public unless its condition pins the caller with a key the service trusts.
Botocore and the Service Reference say nothing of which keys those are; each service's guide lists them:

    To be considered non-public, a bucket policy must grant access only to fixed values (...) for one or more of the
    following: ... aws:SourceArn ... s3:DataAccessPointArn
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-control-block-public-access.html

    Constrain one of the following condition keys to a fixed value. ... lambda:SourceFunctionArn
    https://docs.aws.amazon.com/lambda/latest/dg/web-functions-permissions.html

    ... the following trusted condition keys are used to complete the evaluation of a resource-based policy for
    non-public access: aws:PrincipalAccount ...
    https://docs.aws.amazon.com/aurora-dsql/latest/userguide/rbp-block-public-access.html

The S3 page names its principal keys only by example ("An AWS principal, user, role, or service principal (e.g.
aws:PrincipalOrgID)"); the IAM user guide names the ones S3 Block Public Access reads:

    In a policy that allows "Principal": "*", also include aws:PrincipalOrgID, aws:PrincipalAccount, or
    aws:PrincipalArn. S3 Block Public Access decides whether a policy is public from a fixed list of condition keys
    like these, ...
    https://docs.aws.amazon.com/IAM/latest/UserGuide/workload-identity-control-access.html

The S3 page lists where an access point policy is read otherwise:

    The rules that Amazon S3 applies to determine when an access point policy is public are generally the same for
    access points as for buckets, except in the following situations: An access point that has a VPC network origin
    is always considered non-public, ... An access point policy that grants access to a set of access points using
    s3:DataAccessPointArn is considered public.

Each service's settings table says which call each setting refuses, and set where:

    PutBucketAcl and PutObjectAcl calls fail if the specified access control list (ACL) is public.
    Setting this option to TRUE for a bucket also causes Amazon S3 to reject calls to PutAccessPointPolicy for all of
    the bucket's same-account access points if the specified policy allows public access.

and AWS's emulator of the service refuses those calls, and more, in the handler of each:

    if crate::state::settings_in_force(bucket.public_access_block(), account_block)
        .block_public_policy
        && crate::state::policy_grants_public_access(&input.policy)
    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-s3-amazons3 (CC0-1.0)

This script copies each list item as it stands, with the keys it names and, for an item whose note says its value
"can contain a wildcard ... as long as the account ID is fixed", that sentence; each sentence elsewhere that names
more of a service's keys, with the keys; each item of a service's access point exceptions, with the network origin
an item says is never public or the keys it says grant a set of access points publicly; and the data type of every
key named: an `aws:` key's from the IAM user guide's global condition keys page ("Data type – ARN"), a service key's
from the Service Reference. From each service's settings table, it copies each sentence of each setting as it stands,
with what it says: the calls that fail (`operations`), the level the setting is applied at where the sentence names
one, and, in the sentence's words, the access points a bucket's setting reaches or the access point a call is made
through (`scope`); that an access point's setting acts as its bucket's for a request made through it (`passthrough`);
and the calls a setting still allows where it names another setting rejecting them. After the table, the calls said to
return the effective permissions. A sentence naming a call in a way none of these reads is refused, so a new rule is
read before it is trusted. From the page's section on what makes an ACL public, it copies the sentence with the
predefined groups it names in code, and, from the list of predefined groups it links to, the URI each group is
represented by:

    Amazon S3 considers a bucket or object ACL public if it grants any permissions to members of the predefined
    AllUsers or AuthenticatedUsers groups.
    All Users group - Represented by http://acs.amazonaws.com/groups/global/AllUsers.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/acl-overview.html

From AWS's emulator, for each setting the table says refuses a call, it records the handlers, by file, of each crate
serving the service that refuse a request on it: a handler whose code joins a term naming the setting
(`block_public_policy`, or a binding of one) with `&&` to a call whose name says `public`
(`policy_grants_public_access`), or that calls a function of the crate doing so, read through the functions calling
one. Where such a handler words its refusal with a text constant of the crate naming the setting, the message is that
constant's text, recorded by the handler:

    pub const BLOCK_PUBLIC_ACLS_ON_AN_INITIATION_MESSAGE: &str =
        "public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public Access.";

A page whose list or sentence is gone or reworded is refused, so a reworded page fails rather than dropping a key.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_public_access_trusted_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_public_access_trusted_keys.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from urllib.parse import urldefrag, urljoin
from pathlib import Path

S3_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-control-block-public-access.html"
LAMBDA_PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/web-functions-permissions.html"
DSQL_PAGE = "https://docs.aws.amazon.com/aurora-dsql/latest/userguide/rbp-block-public-access.html"
IAM_WORKLOAD_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/workload-identity-control-access.html"
GLOBAL_KEYS_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/{namespace}/{namespace}.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/public-access-trusted-keys.json"

# Each service's list of trusted keys: the page and the words of the paragraph the list follows.
LISTS = {
    "dsql": (DSQL_PAGE, "the following trusted condition keys are used to complete the evaluation of a resource-based "
                        "policy for non-public access"),
    "lambda": (LAMBDA_PAGE, "Constrain one of the following condition keys to a fixed value."),
    "s3": (S3_PAGE, "To be considered non-public, a bucket policy must grant access only to fixed values"),
}
# Each service's list of where an access point policy is read otherwise: the page and the words of the paragraph the
# list follows.
ACCESS_POINT_EXCEPTIONS = {
    "s3": (S3_PAGE, "The rules that Amazon S3 applies to determine when an access point policy is public are generally "
                    "the same for access points as for buckets, except in the following situations"),
}
# Each sentence elsewhere naming more of a service's trusted keys: the page and the words of the sentence.
NAMED = {
    "s3": [(IAM_WORKLOAD_PAGE, "S3 Block Public Access decides whether a policy is public from a fixed list of "
                               "condition keys")],
}
# Each service's table of its block public access settings: the page.
SETTINGS = {"s3": S3_PAGE}
# Each service's section saying which grantees make an ACL public: the page and the id of the section.
PUBLIC_ACLS = {"s3": (S3_PAGE, "public-acls")}
# The crates of AWS's emulator serving each service whose settings table is read, by the botocore service of each.
EMULATOR = "https://github.com/aws/aws-emulator"
EMULATOR_CRATES = {
    "s3": {"s3": "services/service-com-amazonaws-s3-amazons3",
           "s3control": "services/service-com-amazonaws-s3control-awss3controlservicev20180820"},
}
# The directories of a crate whose files are read: its handlers (`ops`), one file each, and the modules of its code.
CRATE_DIRECTORIES = ("src", "src/ops", "src/service", "src/state")
HANDLERS = "src/ops"
LISTING = "https://api.github.com/repos/aws/aws-emulator/contents/{path}"
RAW = "https://raw.githubusercontent.com/aws/aws-emulator/main/{path}"

PARAGRAPH_RE = re.compile(r"<p>(.*?)</p>", re.S)
LIST_RE = re.compile(r'\s*<div class="itemizedlist">\s*<ul class="itemizedlist">(.*?)</ul>', re.S)
ITEM_RE = re.compile(r'<li class="listitem">(.*?)</li>', re.S)
NOTE_RE = re.compile(r'<div class="awsdocs-note-text">(.*?)</div>', re.S)
CODE_RE = re.compile(r'<code class="code">([^<]*)</code>')
KEY_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")
FIXED_ACCOUNT_RE = re.compile(r"[^.]*\bcan contain a wildcard\b[^.]*\bas long as the account ID is fixed\.")
NON_PUBLIC_ORIGIN_RE = re.compile(r"^An access point that has an? (?P<origin>[A-Za-z]+) network origin is always "
                                  r"considered non-public\b")
PUBLIC_SET_RE = re.compile(r"^An access point policy that grants access to a set of access points using "
                           r"(?P<key>[a-z0-9-]+:[A-Za-z0-9]+) is considered public\.")
SECTION_RE = re.compile(r'id="condition-keys-([a-z0-9]+)"')
DATA_TYPE_RE = re.compile(r"<p><b>(?:<a[^>]*>)?Data type(?:</a>)?</b>\s*(?:&ndash;|–|-)\s*(.*?)</p>", re.S)
ROW_RE = re.compile(r'<tr>\s*<td[^>]*>\s*<code class="code">(?P<setting>[A-Za-z]+)</code>\s*</td>\s*<td[^>]*>'
                    r'(?P<cell>.*?)</td>\s*</tr>', re.S)
SENTENCE_RE = re.compile(r"(?<=[.:])\s+(?=[A-Z])")
FAIL_RE = re.compile(r"^(?:If this setting is applied to an? (?P<level>account|bucket|access point), then )?"
                     r"(?P<operations>.+?) calls fail if .+\.$")
REJECT_RE = re.compile(r"^Setting this option to TRUE for an? (?P<level>account|bucket|access point) (?:also )?causes "
                       r"Amazon S3 to reject calls to (?P<operations>.+?)(?: (?P<scope>for all of the bucket's "
                       r"same-account access points|that are made through the access point))? if the specified .+? "
                       r"allows public access\.$")
PASSTHROUGH_RE = re.compile(r"^If an access point has this setting enabled, requests made through the access point "
                            r"behave as though the underlying bucket has this setting enabled\b")
ALLOWING_RE = re.compile(r"\bwhile still allowing (?P<operations>.+?) calls that include a public ACL \(as opposed to "
                         r"(?P<setting>\w+), which rejects (?P<rejected>.+?) calls that include a public ACL\)")
EFFECTIVE_RE = re.compile(r"^Calls to (?P<operations>.+?) always return the effective permissions in place for the "
                          r"specified bucket or object\.$")
PUBLIC_ACL_RE = re.compile(r"^Amazon S3 considers a bucket or object ACL public if it grants any permissions to "
                           r"members of the predefined (?P<groups>.+?) groups\.")
LINK_RE = re.compile(r'<a href="(?P<href>[^"]+)"')
UL_RE = re.compile(r'<ul class="itemizedlist">(.*?)</ul>', re.S)
REPRESENTED_RE = re.compile(r'\bRepresented by\s*<code class="code">(?P<uri>[^<]+)</code>')
LIST_SPLIT_RE = re.compile(r",? and |, ")
# The values a settings table names in code, which are no call.
VALUES = {"TRUE", "FALSE"}
# A comment, a string literal or a character literal of Rust, whose text the reading of the emulator never looks into.
RUST_TOKEN_RE = re.compile(r'//[^\n]*|/\*.*?\*/|r#".*?"#|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])\'', re.S)
RUST_FUNCTION_RE = re.compile(r"\bfn (\w+)\s*(?:<[^{;]*?>)?\s*\(")
# A Rust string literal's escape: a line continued with a backslash, an ASCII byte, a Unicode scalar, or one character.
RUST_ESCAPE_RE = re.compile(r"\\(?:\n\s*|x(?P<byte>[0-7][0-9a-fA-F])|u\{(?P<scalar>[0-9a-fA-F][0-9a-fA-F_]{0,5})\}"
                            r"|(?P<char>.))", re.S)
# The characters the Rust reference's quote escapes and ASCII escapes give one character each.
RUST_ESCAPES = {"n": "\n", "r": "\r", "t": "\t", "\\": "\\", "0": "\0", "'": "'", '"': '"'}
RUST_BINDING_RE = re.compile(r"\blet (?:mut )?(\w+)\s*(?::[^=;]+)?=\s*([^;]*);", re.S)
RUST_CALL_RE = re.compile(r"\b(\w+)\s*(?:::<[^>]*>)?\s*\(")
# A text constant of a crate: its name, then the one string literal it is.
RUST_TEXT_CONSTANT_RE = re.compile(r'\bconst\s+(?P<name>[A-Z][A-Z0-9_]*)\s*:\s*&(?:\'static\s+)?str\s*=\s*'
                                   r'"(?P<text>(?:\\.|[^"\\])*)"\s*;')


def text(fragment: str) -> str:
    """A fragment of a page as text: inline markup dropped, other tags read as a space, spaces collapsed."""
    inline = re.sub(r"</?(?:a|b|code|em|i|span|strong|awsui-icon)\b[^>]*>", "", fragment)
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", inline))).strip()


def keys_in(fragment: str) -> list[str]:
    """The condition keys a fragment names in code, in the order it names them."""
    found = []
    for code in CODE_RE.findall(fragment):
        name = html.unescape(code).strip()
        if KEY_RE.match(name) and name not in found:
            found.append(name)
    return found


def read_list(page: str, url: str, intro: str) -> dict:
    """The list right after the paragraph of the given words, each item as it stands with the keys it names."""
    for paragraph in PARAGRAPH_RE.finditer(page):
        sentence = text(paragraph.group(1))
        if intro not in sentence:
            continue
        listed = LIST_RE.match(page, paragraph.end())
        if listed is None or "<ul" in listed.group(1):
            raise ValueError(f"{url} gives no list of keys right after '{intro}': its layout changed")
        items = []
        for item in ITEM_RE.findall(listed.group(1)):
            first = PARAGRAPH_RE.search(item)
            if first is None:
                raise ValueError(f"{url} lists an item with no paragraph after '{intro}': its layout changed")
            entry = {"text": text(first.group(1)), "keys": keys_in(first.group(1))}
            for note in NOTE_RE.findall(item):
                fixed = FIXED_ACCOUNT_RE.search(text(note))
                if fixed:
                    entry["fixedAccount"] = fixed.group(0).strip()
            items.append(entry)
        if not any(item["keys"] for item in items):
            raise ValueError(f"{url}'s list after '{intro}' names no condition key: its layout changed")
        return {"page": url, "sentence": sentence, "items": items}
    raise ValueError(f"{url} has no paragraph saying '{intro}': it was reworded")


def read_exceptions(page: str, url: str, intro: str) -> dict:
    """The list of where an access point policy is read otherwise, each item as it stands with what it says: the network
    origin it says is never public (`nonPublicOrigin`), or the keys it says grant a set of access points publicly
    (`publicSet`). An item saying anything else is refused, so a new exception is read before it is trusted."""
    listed = read_list(page, url, intro)
    for item in listed["items"]:
        origin = NON_PUBLIC_ORIGIN_RE.match(item["text"])
        public = PUBLIC_SET_RE.match(item["text"])
        if origin:
            item["nonPublicOrigin"] = origin.group("origin")
        elif public and public.group("key") in item["keys"]:
            item["publicSet"] = [public.group("key")]
        else:
            raise ValueError(f"{url} lists an access point exception it does not say how to read: {item['text']!r}")
    return listed


def read_named(page: str, url: str, words: str) -> dict:
    """The paragraph holding the given words, as it stands, with the keys it names."""
    for paragraph in PARAGRAPH_RE.finditer(page):
        sentence = text(paragraph.group(1))
        if words in sentence:
            keys = keys_in(paragraph.group(1))
            if not keys:
                raise ValueError(f"{url}'s paragraph saying '{words}' names no condition key: it was reworded")
            return {"page": url, "sentence": sentence, "keys": keys}
    raise ValueError(f"{url} has no paragraph saying '{words}': it was reworded")


def listed(words: str) -> list[str]:
    """The names a sentence lists ("PutBucketAcl and PutObjectAcl", "A, B, and C"), as it spells them."""
    return [name.strip() for name in LIST_SPLIT_RE.split(words) if name.strip()]


def read_setting_sentence(sentence: str, codes: list[str], settings: list[str], url: str) -> dict:
    """A sentence of a setting's description as it stands, with what it says of the calls the setting refuses or still
    allows, or that an access point's setting acts as its bucket's. A sentence naming a call in code that none of these
    reads is refused."""
    read: dict = {"text": sentence}
    named: set[str] = set()
    refused = FAIL_RE.match(sentence) or REJECT_RE.match(sentence)
    allowing = ALLOWING_RE.search(sentence)
    if refused:
        read["operations"] = listed(refused["operations"])
        if refused["level"]:
            read["level"] = refused["level"]
        if refused.groupdict().get("scope"):
            read["scope"] = refused["scope"]
        named = set(read["operations"])
    elif PASSTHROUGH_RE.match(sentence):
        read["passthrough"] = True
    elif allowing:
        read["allows"] = listed(allowing["operations"])
        read["opposedTo"] = {"setting": allowing["setting"], "rejects": listed(allowing["rejected"])}
        named = set(read["allows"]) | set(read["opposedTo"]["rejects"])
    unread = [code for code in codes
              if code in sentence and code not in VALUES and code not in settings and code not in named]
    if unread:
        raise ValueError(f"{url} names {unread} in a sentence it does not read: {sentence!r}")
    return read


def read_settings(page: str, url: str) -> dict:
    """Each row of a service's settings table, each sentence of its description as it stands with what it says, and the
    calls a paragraph after the table says return the effective permissions."""
    rows = list(ROW_RE.finditer(page))
    if not rows:
        raise ValueError(f"{url} has no table of settings: its layout changed")
    settings = [row["setting"] for row in rows]
    read = []
    for row in rows:
        sentences = []
        for paragraph in PARAGRAPH_RE.finditer(row["cell"]):
            codes = [html.unescape(code).strip() for code in CODE_RE.findall(paragraph.group(1))]
            sentences += [read_setting_sentence(sentence, codes, settings, url)
                          for sentence in SENTENCE_RE.split(text(paragraph.group(1)))]
        read.append({"setting": row["setting"], "sentences": sentences})
    if not any("operations" in sentence for row in read for sentence in row["sentences"]):
        raise ValueError(f"{url}'s table of settings names no call a setting refuses: it was reworded")
    end = page.find("</table>", rows[-1].end())
    section_end = page.find("<h2", end)
    effective = []
    for paragraph in PARAGRAPH_RE.finditer(page, end, section_end if section_end >= 0 else len(page)):
        said = text(paragraph.group(1))
        for sentence in SENTENCE_RE.split(said):
            found = EFFECTIVE_RE.match(sentence)
            if found:
                named = [code for code in CODE_RE.findall(paragraph.group(1)) if code in settings]
                effective.append({"text": said, "operations": listed(found["operations"]), "settings": named})
    return {"page": url, "rows": read, "effective": effective}


def read_public_acls(fetch, url: str, section: str) -> dict:
    """The sentence opening a page's section on what makes an ACL public, as it stands, with the predefined groups it
    names in code, and each URI the list of predefined groups it links to says a group is represented by."""
    page = fetch(url)
    start = page.find(f'id="{section}"')
    paragraph = PARAGRAPH_RE.search(page, start) if start >= 0 else None
    said = PUBLIC_ACL_RE.match(text(paragraph.group(1))) if paragraph else None
    if said is None:
        raise ValueError(f"{url} has no section {section} saying which grantees make an ACL public: it was reworded")
    groups = [html.unescape(code).strip() for code in CODE_RE.findall(paragraph.group(1))]
    if not groups or any(group not in said["groups"] for group in groups):
        raise ValueError(f"{url} names the groups making an ACL public in no code: {text(paragraph.group(1))!r}")
    link = LINK_RE.search(paragraph.group(1))
    if link is None:
        raise ValueError(f"{url} links no list of predefined groups from {section}: its layout changed")
    linked, anchor = urldefrag(urljoin(url, html.unescape(link["href"])))
    groups_page = fetch(linked)
    at = groups_page.find(f'id="{anchor}"')
    listed = UL_RE.search(groups_page, at) if anchor and at >= 0 else None
    represented = [REPRESENTED_RE.search(item) for item in ITEM_RE.findall(listed.group(1))] if listed else []
    uris = [html.unescape(found["uri"]).strip() for found in represented if found]
    if not uris:
        raise ValueError(f"{linked} gives no URI a predefined group is represented by after {anchor}: its layout "
                         f"changed")
    return {"page": url, "text": said.group(0), "groups": groups,
            "predefinedGroups": {"page": f"{linked}#{anchor}", "uris": uris}}


def rust_code(source: str) -> str:
    """Rust source with its comments and literals blanked, the same length, so nothing in a string is read as code."""
    return RUST_TOKEN_RE.sub(lambda token: " " * len(token[0]), source)


def rust_comments_blanked(source: str) -> str:
    """Rust source with its comments blanked and its literals kept, so a constant a comment quotes is not read."""
    return RUST_TOKEN_RE.sub(lambda token: " " * len(token[0]) if token[0].startswith("/") else token[0], source)


def rust_text(literal: str) -> str:
    """What a Rust string literal's body says, its escapes decoded as the Rust reference gives them: a line it continues
    with a backslash joined, `\\n`, `\\r`, `\\t`, `\\0`, `\\\\` and an escaped quote as the character they stand for,
    `\\x` an ASCII byte and `\\u{...}` a Unicode scalar; an escape Rust does not give fails the fetch."""
    def decoded(escape: re.Match) -> str:
        if escape["byte"] is not None:
            return chr(int(escape["byte"], 16))
        if escape["scalar"] is not None:
            return chr(int(escape["scalar"].replace("_", ""), 16))
        if escape["char"] is None:
            return ""
        if escape["char"] not in RUST_ESCAPES:
            raise ValueError(f"the emulator's text {literal!r} holds the escape \\{escape['char']}, which Rust does "
                             "not give")
        return RUST_ESCAPES[escape["char"]]
    return RUST_ESCAPE_RE.sub(decoded, literal)


def rust_block(source: str, start: int) -> str:
    """What the braces opening at `start` hold."""
    depth = 0
    for at in range(start, len(source)):
        depth += {"{": 1, "}": -1}.get(source[at], 0)
        if depth == 0:
            return source[start + 1:at]
    raise ValueError("a block of the emulator's code is never closed")


def rust_functions(source: str) -> dict[str, list[str]]:
    """The bodies of the functions a file defines, by name; a declaration with no body is none."""
    found: dict[str, list[str]] = {}
    for function in RUST_FUNCTION_RE.finditer(source):
        brace = source.find("{", function.end())
        ends = source.find(";", function.end())
        if brace >= 0 and not 0 <= ends < brace:
            found.setdefault(function[1], []).append(rust_block(source, brace))
    return found


def guards(body: str, setting: str, guarding: set[str]) -> bool:
    """Whether code refuses a request on `setting` (snake case, `block_public_policy`): a statement of it joins a term
    naming the setting, or a binding of one, with `&&` to a call whose name says `public`, or it calls a function of
    `guarding`."""
    term = re.compile(rf"\bblocks?_{setting.removeprefix('block_')}\w*")
    bindings = [name for name, value in RUST_BINDING_RE.findall(body) if term.search(value)]
    for statement in re.split(r"[;{}]", body):
        if "&&" not in statement:
            continue
        names = term.search(statement) or any(re.search(rf"\b{name}\b", statement) for name in bindings)
        tests = [call for call in RUST_CALL_RE.findall(statement)
                 if "public" in call and not term.fullmatch(call) and not call.endswith("public_access_block")]
        if names and tests:
            return True
    return any(call in guarding for call in RUST_CALL_RE.findall(body))


def refusing_handlers(files: dict[str, str], setting: str) -> list[str]:
    """The handlers' files of a crate, by name, that refuse a request on `setting` (snake case), read through the
    functions of the crate that do, and those calling one."""
    bodies: dict[str, list[str]] = {}
    for path, source in files.items():
        if not path.startswith(HANDLERS + "/"):
            for name, found in rust_functions(source).items():
                bodies.setdefault(name, []).extend(found)
    guarding: set[str] = set()
    while True:
        more = {name for name, found in bodies.items()
                if name not in guarding and any(guards(body, setting, guarding) for body in found)}
        if not more:
            break
        guarding |= more
    return sorted(path.removeprefix(HANDLERS + "/") for path, source in files.items()
                  if path.startswith(HANDLERS + "/") and guards(source, setting, guarding))


def read_crate(fetch, crate: str, constants: dict[str, str] | None = None) -> dict[str, str]:
    """The Rust files of a crate's directories read, by their path in the crate, comments and literals blanked; the
    text of each text constant they define is added to `constants`, by its name, where it is given."""
    files = {}
    for directory in CRATE_DIRECTORIES:
        entries = json.loads(fetch(LISTING.format(path=f"{crate}/{directory}")))
        if not isinstance(entries, list):
            raise ValueError(f"{LISTING.format(path=f'{crate}/{directory}')} lists no files: {str(entries)[:200]}")
        for entry in entries:
            if entry.get("type") == "file" and entry["name"].endswith(".rs") and entry["name"] != "mod.rs":
                path = f"{directory}/{entry['name']}"
                source = fetch(RAW.format(path=f"{crate}/{path}"))
                if constants is not None:
                    constants.update((found["name"], rust_text(found["text"]))
                                     for found in RUST_TEXT_CONSTANT_RE.finditer(rust_comments_blanked(source)))
                files[path] = rust_code(source)
    if not any(path.startswith(HANDLERS + "/") for path in files):
        raise ValueError(f"{EMULATOR}'s {crate} has no handlers: its layout changed")
    return files


def snake_case(name: str) -> str:
    """A setting's name as the emulator's Rust names its field (`BlockPublicPolicy`, block_public_policy)."""
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])", "_", name).lower()


def read_emulator(fetch, service: str, settings: dict) -> dict:
    """For each setting the service's table says refuses a call, the handlers of each crate serving the service that
    refuse a request on it, by the botocore service of the crate; and the message each such handler words its refusal
    with, where it names a text constant of the crate naming the setting, by the handler."""
    refusing = sorted({row["setting"] for row in settings["rows"]
                       if any("operations" in sentence for sentence in row["sentences"])})
    crates = EMULATOR_CRATES[service]
    constants: dict[str, dict[str, str]] = {client: {} for client in crates}
    files = {client: read_crate(fetch, crate, constants[client]) for client, crate in sorted(crates.items())}
    found = {setting: {client: refusing_handlers(files[client], snake_case(setting)) for client in sorted(files)}
             for setting in refusing}
    if not any(handlers for clients in found.values() for handlers in clients.values()):
        raise ValueError(f"{EMULATOR} refuses no request on {refusing}: its code changed")
    messages: dict[str, dict[str, dict[str, str]]] = {}
    for setting, clients in found.items():
        for client, handlers in clients.items():
            for handler in handlers:
                named = {constants[client][name] for name in re.findall(r"\b[A-Z][A-Z0-9_]*\b",
                                                                        files[client][f"{HANDLERS}/{handler}"])
                         if name in constants[client] and re.search(rf"\b{setting}\b", constants[client][name])}
                if len(named) > 1:
                    raise ValueError(f"{EMULATOR}'s {client} handler {handler} names {sorted(named)}, not one "
                                     f"message of {setting}")
                if named:
                    messages.setdefault(setting, {}).setdefault(client, {})[handler] = named.pop()
    return {"repository": EMULATOR, "crates": crates, "refuses": found, "messages": messages}


def global_data_types(page: str) -> dict[str, str | None]:
    """Each section of the IAM user guide's global condition keys page, by its name in lower case, with the data type
    it gives, None for a section that gives none."""
    sections = list(SECTION_RE.finditer(page))
    types: dict[str, str | None] = {}
    for index, section in enumerate(sections):
        end = sections[index + 1].start() if index + 1 < len(sections) else len(page)
        found = DATA_TYPE_RE.search(page, section.end(), end)
        types[section.group(1)] = text(found.group(1)) if found else None
    if not any(types.values()):
        raise ValueError(f"{GLOBAL_KEYS_PAGE} gives no key a data type: its layout changed")
    return types


def reference_data_types(reference: dict) -> dict[str, str]:
    """Each of a service's condition keys with the one type the Service Reference gives it."""
    types = {}
    for key in reference.get("ConditionKeys", []):
        given = key.get("Types", [])
        if len(given) == 1:
            types[key["Name"]] = given[0]
    return types


def build(fetch) -> dict:
    lists = {service: read_list(fetch(url), url, intro) for service, (url, intro) in sorted(LISTS.items())}
    named = {service: [read_named(fetch(url), url, words) for url, words in sentences]
             for service, sentences in sorted(NAMED.items())}
    exceptions = {service: read_exceptions(fetch(url), url, intro)
                  for service, (url, intro) in sorted(ACCESS_POINT_EXCEPTIONS.items())}
    settings = {service: read_settings(fetch(url), url) for service, url in sorted(SETTINGS.items())}
    public_acls = {service: read_public_acls(fetch, url, section)
                   for service, (url, section) in sorted(PUBLIC_ACLS.items())}
    emulator = {service: read_emulator(fetch, service, settings[service]) for service in sorted(EMULATOR_CRATES)}
    keys = sorted({key for listed in lists.values() for item in listed["items"] for key in item["keys"]}
                  | {key for sentences in named.values() for sentence in sentences for key in sentence["keys"]})
    global_types = global_data_types(fetch(GLOBAL_KEYS_PAGE))
    references: dict[str, dict[str, str]] = {}
    data_types = {}
    undocumented = []
    for key in keys:
        namespace, name = key.split(":", 1)
        if namespace == "aws":
            if name.lower() not in global_types:
                undocumented.append(key)
            elif global_types[name.lower()] is None:
                raise ValueError(f"{GLOBAL_KEYS_PAGE} gives {key} a section but no data type: its layout changed")
            else:
                data_types[key] = {"type": global_types[name.lower()], "source": GLOBAL_KEYS_PAGE}
            continue
        if namespace not in references:
            references[namespace] = reference_data_types(json.loads(fetch(REFERENCE.format(namespace=namespace))))
        if key not in references[namespace]:
            raise ValueError(f"the Service Reference gives {key} no single type")
        data_types[key] = {"type": references[namespace][key], "source": REFERENCE.format(namespace=namespace)}
    return {
        "_source": {
            "pages": sorted({url for url, _ in LISTS.values()} | {url for url, _ in ACCESS_POINT_EXCEPTIONS.values()}
                            | {url for sentences in NAMED.values() for url, _ in sentences} | set(SETTINGS.values())
                            | {urldefrag(read["predefinedGroups"]["page"])[0] for read in public_acls.values()}
                            | {GLOBAL_KEYS_PAGE}),
            "emulator": EMULATOR,
            "license": "CC0-1.0 (the emulator)",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each service's list of the condition keys its block public access page trusts, each item as it "
                    "stands with the keys it names, each sentence elsewhere naming more of a service's keys, and the "
                    "data type AWS gives each key: the IAM user guide's for an aws: key, the Service Reference's for "
                    "a service key. `accessPointExceptions` lists where a service reads an access point policy "
                    "otherwise, each item with the network origin it says is never public or the keys it says grant "
                    "a set of access points publicly. `undocumented` lists the aws: keys the IAM user guide gives no "
                    "section, which have no data type here. `settings` gives each service's table of its block "
                    "public access settings, each sentence of each setting with the calls it says fail, at the level "
                    "and in the scope it names, that an access point's setting acts as its bucket's (`passthrough`), "
                    "the calls it still allows, and the calls said to return the effective permissions. "
                    "`publicAcls` gives each service's sentence saying which predefined groups make an ACL public, "
                    "with the groups it names and the URI of each predefined group the list it links to gives. "
                    "`emulator` gives, for each setting that table says refuses a call, the "
                    "handlers of AWS's emulator that refuse a request on it, by the botocore service of their crate, "
                    "and under `messages` the text constant naming the setting a handler words its refusal with.",
        },
        "lists": lists,
        "named": named,
        "accessPointExceptions": exceptions,
        "settings": settings,
        "publicAcls": public_acls,
        "emulator": emulator,
        "dataTypes": data_types,
        "undocumented": undocumented,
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
                  f"tools/aws/fetch_public_access_trusted_keys.py and then make public-access-trusted-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['lists'])} lists, {len(built['dataTypes'])} data types)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
