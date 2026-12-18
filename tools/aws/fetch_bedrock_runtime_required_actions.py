#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock API reference says each Bedrock Runtime operation is authorized as into
tools/aws/sources/bedrock-runtime-required-actions.json, a source of the IAM tables.

The Service Reference lists Converse as authorized by bedrock:ApplyGuardrail, bedrock:CallWithBearerToken,
bedrock:InvokeModel and bedrock:InvokeTool, and publishes no bedrock:Converse action, without saying which of them the
call is checked as. The operation's page in the API reference does, in a sentence of its own:

    This operation requires permission for the bedrock:InvokeModel action on both the inference target and the
    project.

    https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_Converse.html

The sentence after it, where the request may leave out the member naming a resource the operation acts on, says what
a request leaving it out acts on:

    If you omit projectIdentifier or specify default, this includes permission on the default project for your
    account.

and a note on the page says which member names the inference target those actions are checked on:

    To deny all inference access to resources that you specify in the modelId field, you need to deny access to the
    bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions.

InvokeModel's and InvokeModelWithResponseStream's pages say the same of their own action, their project and their
modelId, and InvokeModelWithBidirectionalStream's and StartAsyncInvoke's of their modelId.

The Bedrock user guide's page on making inference requests says which of the inference APIs need no project:

    The Converse, Invoke, and Chat Completions APIs don't require a project resource.

    https://docs.aws.amazon.com/bedrock/latest/userguide/inference.html

and the page it links for each of those APIs names the operations the API is, in a list after a paragraph ("Amazon
Bedrock offers the following API operations for carrying out model inference with the Invoke API:", each item opening
with an operation's API reference link) or in a sentence ("To use the Converse API, you use the Converse or
ConverseStream (for streaming responses) operations to send messages to a model."). Chat Completions' page links no
operation of the client, so it names none.

The guide's page on viewing an inference profile says which member of a GetInferenceProfile request names the profile
it reads, by its ARN or its ID:

    To get information about an inference profile, send a GetInferenceProfile request with an Amazon Bedrock control
    plane endpoint and specify the Amazon Resource Name (ARN) or ID of the inference profile in the
    inferenceProfileIdentifier field.

    https://docs.aws.amazon.com/bedrock/latest/userguide/inference-profiles-view.html

Each model's page in the guide, as the guide's table of contents lists them, may say in a note what a request naming
one of the model's cross-Region inference profiles needs besides the profile. GPT-5.5's names its two profiles on
bedrock-runtime, us.openai.gpt-5.5 and global.openai.gpt-5.5, then says:

    This model is not available for in-Region inference on that endpoint. Your IAM identity also needs
    bedrock:InvokeModel on your account's default project (arn:aws:bedrock:{region}:{account-id}:project/default) in
    addition to the inference profile.

    https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-openai-gpt-55.html

It copies each such note, in that wording, in that wording with a GovCloud profile and project, or in the one saying
the identity "needs bedrock:InvokeModel permission for both resources", with the endpoint, the profiles, the action
and the project it names. A note of a model page naming IAM, a Bedrock action or the default project in another
wording is refused, and so is a guide whose model pages give no such note. A note a page no longer gives is no longer
AWS's word, so the file follows the page: --verify reports it as a change.

This script reads the Service Reference for the operations of the bedrock-runtime client. For those that no action of
their own name authorizes and that it lists several actions for, it copies the sentence saying the action required as it
stands, with the action it names. For every one, it copies the sentence after that one saying what a request leaving a
member out acts on, with the member, the value it stands for and the type it names, and the note's sentence, with the
member and the actions it names. For each operation of an API the user guide's sentence names, it copies that sentence,
with the API and the type it says the API needs no resource of, and the view page's sentence, with the operation of the
bedrock client and the member it names. A page of the first kind giving no such sentence, or any page giving a sentence
saying the operation requires a permission, what a request leaving a member out acts on, or which member names what
those actions deny, in any other wording, is refused, and so is a guide page giving no sentence saying which APIs need
no resource or one in another wording, a view page giving no sentence on the member a request names what it reads in,
one in another wording or one naming an operation the client does not have, or an API page linking operations of the
client but naming them in neither wording, so a reworded page fails rather than leaving the operation checked as an
action AWS does not publish, or on resources other than AWS's. Nothing in the output is written by hand, and the
generators read it against the Service Reference's authorized actions and the resources botocore gives the request.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_runtime_required_actions.py           # rewrite the vendored file
    python3 tools/aws/fetch_bedrock_runtime_required_actions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/bedrock/bedrock.json"
API_PAGE = "https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_{operation}.html"
GUIDE_PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/inference.html"
VIEW_PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/inference-profiles-view.html"
PROFILES_PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/inference-profiles.html"
PREREQUISITES_PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/inference-profiles-prereq.html"
GEOGRAPHIC_PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/geographic-cross-region-inference.html"
GLOBAL_PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/global-cross-region-inference.html"
GUIDE_ROOT = "https://docs.aws.amazon.com/bedrock/latest/userguide/"
TOC_PAGE = GUIDE_ROOT + "toc-contents.json"
MODEL_PAGE_PREFIX = "model-card-"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-runtime-required-actions.json"
NAMESPACE = "bedrock"
CLIENT = "bedrock-runtime"
CONTROL_CLIENT = "bedrock"

ACTION = rf"{NAMESPACE}:[A-Za-z]+"
# A sentence saying what the operation requires, and the wording the reference gives it in.
REQUIRES_RE = re.compile(r"^This operation requires\b")
REQUIRED_RE = re.compile(rf"^This operation requires permission for the (?P<action>{ACTION}) action"
                         rf"(?: on [^.]+)?\.$")
# A sentence after it saying what a request leaving a member out acts on, and the wording the reference gives it in.
OMITS_RE = re.compile(r"^If you omit\b")
OMITTED_RE = re.compile(r"^If you omit (?P<member>[A-Za-z][A-Za-z0-9]*) or specify (?P<value>[A-Za-z0-9_-]+), this "
                        r"includes permission on the default (?P<type>[a-z][a-z-]*) for your account\.$")
# A sentence saying which member names the resources actions deny inference on, and the wording the reference gives it
# in.
SPECIFIES_RE = re.compile(r"^To deny all inference access\b")
SPECIFIED_RE = re.compile(rf"^To deny all inference access to resources that you specify in the "
                          rf"(?P<member>[A-Za-z][A-Za-z0-9]*) field, you need to deny access to the "
                          rf"(?P<actions>{ACTION}(?: and {ACTION})*) actions\.$")
# A sentence of the user guide saying an inference API needs no resource of a type, in any of the wordings a negated
# requirement takes, and the wording the guide gives it in.
UNREQUIRES_RE = re.compile(r"^The\b.*\bAPIs?\b.*\b(?:don['\u2019]t|do not|doesn['\u2019]t|does not)\s+"
                           r"(?:require|need)\b")
API_NAME = r"[A-Z][A-Za-z]*(?: [A-Z][A-Za-z]*)*"
UNREQUIRED_RE = re.compile(rf"^The (?P<apis>{API_NAME}(?:, {API_NAME})*,? and {API_NAME}) APIs don['\u2019]t require "
                           rf"an? (?P<type>[a-z][a-z-]*) resource\.$")
# The sentences of an API's page in the guide naming the operations the API is, and the wordings the guide gives them
# in: a paragraph the list of them follows, or a sentence naming them.
LISTS_RE = re.compile(rf"^Amazon Bedrock offers the following API operations for carrying out model inference with "
                      rf"the (?P<api>{API_NAME}) API:$")
USES_RE = re.compile(rf"^To use the (?P<api>{API_NAME}) API, you use the (?P<operations>[A-Za-z]+(?: \([^)]*\))?"
                     rf"(?: or [A-Za-z]+(?: \([^)]*\))?)*) operations\b")
# A sentence of the user guide saying which member of a control plane request names what it acts on, and the wording
# the guide gives it in.
IDENTIFIES_RE = re.compile(r"^To\b.*\bsend an? [A-Z][A-Za-z]+ request\b.*\bspecify\b")
IDENTIFIED_RE = re.compile(r"^To get information about an? (?P<thing>[a-z][a-z ]*[a-z]), send an? "
                           r"(?P<operation>[A-Z][A-Za-z]+) request with an Amazon Bedrock control plane endpoint and "
                           r"specify the Amazon Resource Name \(ARN\) or ID of the (?P=thing) in the "
                           r"(?P<member>[a-z][A-Za-z0-9]*) field\.$")
RUNTIME_LINK_RE = re.compile(r'href="[^"]*/API_runtime_(?P<operation>[A-Za-z]+)\.html"')
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
# The sentences of the user guide's pages on inference profiles saying what a request using one is checked on, and the
# wordings the guide gives them in: each opening a sentence of its kind, in any wording, and the one the guide uses.
WORDS = r"[a-z][a-z ]*[a-z]"
KEY = r"[a-z0-9-]+:[A-Za-z]+"
# The kind of profile the cross-Region ones are ("Cross Region (system-defined) inference profiles").
KINDS_RE = re.compile(r"^Cross[- ]Region\b[^–]*\binference profiles\b")
KIND_RE = re.compile(r"^Cross Region \((?P<kind>[a-z][a-z-]*)\) inference profiles – Inference profiles that are "
                     r"predefined in Amazon Bedrock and include multiple Regions to which requests for a model can be "
                     r"routed\.$")
# What the ARN of each kind of profile begins with, after the ARN's own parts.
PREFIXES_RE = re.compile(r"^System-defined inference profiles\b")
PREFIXED_RE = re.compile(r"^(?P<first>System-defined) inference profiles begin with (?P<firstType>[a-z][a-z-]*) and "
                         r"(?P<second>application) inference profiles begin with (?P<secondType>[a-z][a-z-]*)\.$")
# What else a policy granting a profile has to grant.
ASSOCIATES_RE = re.compile(r"^When you specify an inference profile\b")
ASSOCIATED_RE = re.compile(rf"^When you specify an inference profile in the Resource field in the first statement, you "
                           rf"must also specify the (?P<reached>{WORDS}) in each Region associated with it\.$")
# The key a policy limits the models reached through a profile with.
RESTRICTS_RE = re.compile(r"^To restrict user access\b")
RESTRICTED_RE = re.compile(rf"^To restrict user access such that they can invoke an? (?P<reached>{WORDS}) only through "
                           rf"an inference profile, add a Condition field and use the (?P<key>{KEY}) condition key\.$")
# What a request using a cross-Region profile is evaluated on.
EVALUATES_RE = re.compile(r"^When a request uses an? [A-Za-z]+ cross-Region inference profile\b")
EVALUATED_RE = re.compile(rf"^When a request uses an? (?P<profile>[A-Z][a-z]+) cross-Region inference profile, Amazon "
                          rf"Bedrock evaluates authorization for the inference profile resource, the "
                          rf"(?P<source>{WORDS}) in the source Region, and (?:the (?P<destination>{WORDS}) in each "
                          rf"candidate destination Region|the Region-agnostic global (?P<agnostic>{WORDS}) ARN "
                          rf"(?P<arn>arn:[^ ,]+), for which (?P<key>{KEY}) is (?P<value>[a-z]+))\.$")
# Which of those evaluations a key is given in.
KEYS_RE = re.compile(rf"^The {KEY} condition key is\b")
KEYED_RE = re.compile(rf"^The (?P<key>{KEY}) condition key is populated for the (?P<reached>{WORDS}) resource "
                      rf"evaluations, but not for the (?P<named>{WORDS}) resource evaluation\.$")
# The Region the evaluations of what a profile reaches carry, and the one the profile's own carries.
CARRIES_RE = re.compile(r"^Because the\b.*\bresource evaluations? carr(?:y|ies)\b")
CARRIED_RE = re.compile(rf"^Because the (?P<reached>{WORDS}) resource evaluations? carr(?:y|ies) (?:the "
                        rf"(?P<regions>destination) Regions|(?P<value>[a-z]+)), you can use (?P<key>{KEY}) in a "
                        rf"Region-deny SCP to exempt cross-Region routing without adding (?:those destination "
                        rf"Regions|(?P=value)) to the Region allowlist for other services and actions\.$")
SOURCES_RE = re.compile(r"^The\b[^.]*\bresource evaluation carries\b")
SOURCED_RE = re.compile(rf"^The (?P<named>{WORDS}) resource evaluation carries the (?P<region>source) Region and "
                        rf"doesn['’]t include (?P<key>{KEY})\.$")
# The key a model's evaluation carries its destination Region in, and what it carries for a model of no Region.
SETS_RE = re.compile(r"^For this evaluation, the service sets\b")
SET_RE = re.compile(rf"^For this evaluation, the service sets (?P<key>{KEY}) to (?P<value>[a-z]+) rather than the actual "
                    rf"(?P<region>destination) AWS Region\.$")
# The models in a profile's destination Regions ("listed in the geographic profile").
LISTS_MODELS_RE = re.compile(rf"^The {WORDS} in all\b")
LISTED_RE = re.compile(rf"^The (?P<reached>{WORDS}) in all destination Regions listed in the (?P<profile>[a-z]+) "
                       rf"profile$")
# The ARN of a global profile and of the models a request using it is checked on, each with what it grants.
PATTERNS_RE = re.compile(r"^The (?:Regional|global) [A-Za-z ]+? (?:follows the pattern|uses|requires) arn:")
PATTERN_RE = re.compile(rf"^The (?:Regional inference profile ARN follows the pattern|Regional FM uses|global FM "
                        rf"requires) (?P<arn>arn:\S+)\. Use this ARN to grant access to the (?P<granted>{WORDS}|FM) "
                        rf"in (?P<where>the source AWS Region|different global AWS Regions)\.$")

# A model page's note on what a request naming the model's profiles needs besides the profile, in either wording the
# guide uses: "Your IAM identity also needs bedrock:InvokeModel on your account's default project (arn:aws:bedrock:
# {region}:{account-id}:project/default) in addition to the inference profile.", with a GovCloud profile and project
# where the page gives them, or "Your IAM identity needs bedrock:InvokeModel permission for both resources: The
# inference profile. Your AWS account's default project: ...".
PROFILE_ID = r"[a-z][a-z-]*\.[a-z0-9][a-z0-9.-]*[a-z0-9]"
PROJECT_ARN = r"arn:[a-z-]+:bedrock:\{region\}:\{account-id\}:project/default"
# A note saying anything of permissions: one naming IAM, a Bedrock action, or the default project or its ARN. No note of
# a model page names any of them but those saying what a request naming the model's profiles also needs.
NEEDS_RE = re.compile(r"\bIAM\b|\bbedrock:[A-Z]|\bdefault project\b|:project/default\b")
NEEDED_RE = re.compile(rf"^On (?P<endpoint>[a-z][a-z-]*), name a cross-Region inference profile as the model \u2014 "
                       rf"(?P<profile>{PROFILE_ID}) or (?P<other>{PROFILE_ID})(?: \(in the AWS GovCloud \(US\) Regions, "
                       rf"(?P<govProfile>{PROFILE_ID})\))?\. This model is not available for in-Region inference on "
                       rf"that endpoint\. Your IAM identity also needs (?P<action>{ACTION}) on your account's default "
                       rf"project \((?P<project>{PROJECT_ARN})(?:, or (?P<govProject>{PROJECT_ARN}) in the AWS GovCloud "
                       rf"\(US\) Regions)?\) in addition to the inference profile\.$")
BOTH_RE = re.compile(rf"^On (?P<endpoint>[a-z][a-z-]*), use a cross-Region inference profile as the model: "
                     rf"(?P<profile>{PROFILE_ID}) or (?P<other>{PROFILE_ID})\. This model does not support in-Region "
                     rf"calls on this endpoint\. Your IAM identity needs (?P<action>{ACTION}) permission for both "
                     rf"resources: The inference profile\. Your AWS account's default project: "
                     rf"(?P<project>{PROJECT_ARN})\.$")
INLINE_TAG_RE = re.compile(r"</?(?:span|code|a|b|i|em|strong)\b[^>]*>")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;:)])", "", re.sub(r"\( ", "(", collapsed))


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def client_operations(reference: dict, client: str) -> list[str]:
    """Every operation the Service Reference lists for the client alone."""
    return sorted(operation["Name"] for operation in reference.get("Operations", [])
                  if {sdk.get("Name") for sdk in operation.get("SDK") or []} == {client})


def runtime_operations(reference: dict) -> list[str]:
    """Every operation of the bedrock-runtime client, whose page may say what a request leaving a member out acts on
    and which member names what inference actions deny."""
    return client_operations(reference, CLIENT)


def operations(reference: dict) -> list[str]:
    """The operations of the bedrock-runtime client the Service Reference lists as authorized by several actions, no
    action of their own name among its actions."""
    own = {action["Name"].lower() for action in reference.get("Actions", [])}
    found = []
    for operation in reference.get("Operations", []):
        clients = {sdk.get("Name") for sdk in operation.get("SDK") or []}
        if (clients == {CLIENT} and operation["Name"].lower() not in own
                and len(operation.get("AuthorizedActions") or []) > 1):
            found.append(operation["Name"])
    return sorted(found)


def requirement(operation: str, page: str) -> list[str]:
    """The operation's sentence saying the action it requires permission for, and the sentences after it in its
    paragraph."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        sentences = SENTENCE_RE.split(text(paragraph))
        for at, sentence in enumerate(sentences):
            if not REQUIRES_RE.match(sentence):
                continue
            if REQUIRED_RE.match(sentence) is None:
                raise ValueError(f"{API_PAGE.format(operation=operation)} says '{sentence}', which gives what the "
                                 f"operation requires in no wording it used: its wording changed")
            found.append(sentences[at:])
    if len(found) != 1:
        raise ValueError(f"{API_PAGE.format(operation=operation)} gives {len(found)} sentences saying the action the "
                         f"operation requires, not one: its layout changed")
    return found[0]


def read_required(operation: str, page: str) -> dict:
    """The operation's sentence saying the action it requires permission for, and that action."""
    sentence = requirement(operation, page)[0]
    return {"operation": operation, "sentence": sentence, "action": REQUIRED_RE.match(sentence).group("action")}


def read_omitted(operation: str, page: str) -> list[dict]:
    """The page's sentences saying what a request leaving a member out acts on, in any paragraph, each with the member,
    the value the sentence says leaving it out stands for, and the type it names: "If you omit projectIdentifier or
    specify default, this includes permission on the default project for your account.". A sentence opening as one
    does in another wording is refused, so a page moving or rewording it never drops the default it gives."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        for sentence in SENTENCE_RE.split(text(paragraph)):
            if not OMITS_RE.match(sentence):
                continue
            said = omitted(sentence)
            if said is None:
                raise ValueError(f"{API_PAGE.format(operation=operation)} says '{sentence}', which gives what a "
                                 f"request leaving a member out acts on in no wording it used: its wording changed")
            found.append({"operation": operation, "sentence": sentence, **said})
    return found


def read_specified(operation: str, page: str) -> list[dict]:
    """The page's sentences saying which member names the resources actions deny inference on, each with the member
    and the actions: "To deny all inference access to resources that you specify in the modelId field, you need to
    deny access to the bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions."."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        for sentence in SENTENCE_RE.split(text(paragraph)):
            if not SPECIFIES_RE.match(sentence):
                continue
            said = specified(sentence)
            if said is None:
                raise ValueError(f"{API_PAGE.format(operation=operation)} says '{sentence}', which gives the member "
                                 f"naming what inference actions deny in no wording it used: its wording changed")
            found.append({"operation": operation, "sentence": sentence, **said})
    return found


def omitted(sentence: str) -> dict | None:
    """What a sentence on a member left out says, as `read_omitted` reads it; None in another wording."""
    matched = OMITTED_RE.match(sentence)
    return None if matched is None else matched.groupdict()


def specified(sentence: str) -> dict | None:
    """What a sentence on the member naming what inference actions deny says, as `read_specified` reads it; None in
    another wording."""
    matched = SPECIFIED_RE.match(sentence)
    return None if matched is None else {"member": matched.group("member"),
                                         "actions": matched.group("actions").split(" and ")}


def unrequired(sentence: str) -> dict | None:
    """What the guide's sentence on the APIs needing no resource of a type says, the APIs and the type; None in another
    wording."""
    matched = UNREQUIRED_RE.match(sentence)
    return None if matched is None else {"apis": re.split(r",? and |, ", matched.group("apis")),
                                         "type": matched.group("type")}


def read_unrequired_sentences(guide: str) -> list[tuple[str, dict]]:
    """The guide page's sentences saying which inference APIs need no resource of a type, each with what it says:
    "The Converse, Invoke, and Chat Completions APIs don't require a project resource.". A sentence saying so in
    another wording is refused, and so is a page giving none, so a reworded or removed sentence never quietly checks
    an operation on a resource the guide said it needs none of."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(guide), re.S):
        for sentence in SENTENCE_RE.split(text(paragraph)):
            if not UNREQUIRES_RE.match(sentence):
                continue
            said = unrequired(sentence)
            if said is None:
                raise ValueError(f"{GUIDE_PAGE} says '{sentence}', which gives the inference APIs needing no "
                                 f"resource in no wording it used: its wording changed")
            found.append((sentence, said))
    if not found:
        raise ValueError(f"{GUIDE_PAGE} gives no sentence saying which inference APIs need no resource: its wording "
                         f"changed")
    return found


def api_page(guide: str, api: str) -> str:
    """The page the guide page links for an API ("Inference using Invoke API", "Chat Completions API")."""
    urls = sorted({urllib.parse.urljoin(GUIDE_PAGE, href)
                   for href, label in re.findall(r'<a href="([^"#]+)"[^>]*>(.*?)</a>', body(guide), re.S)
                   if text(label) in (f"{api} API", f"Inference using {api} API")})
    if len(urls) != 1:
        raise ValueError(f"{GUIDE_PAGE} links {len(urls)} pages for the {api} API, not one: its layout changed")
    return urls[0]


def api_pages(guide: str) -> list[str]:
    """The page the guide page links for each API its sentences on the APIs needing no resource name."""
    return list(dict.fromkeys(api_page(guide, api) for _, said in read_unrequired_sentences(guide)
                              for api in said["apis"]))


def api_operations(api: str, url: str, page: str, operations: list[str]) -> list[str]:
    """The operations of the client an API's page says the API is: those linked in the list after the paragraph naming
    them ("Amazon Bedrock offers the following API operations for carrying out model inference with the Invoke API:"),
    or those a sentence names ("To use the Converse API, you use the Converse or ConverseStream (for streaming
    responses) operations"). A page naming them in neither wording names none, unless it links an operation of the
    client, which is refused, as is a page naming them twice or naming an operation the client does not have."""
    content = body(page)
    named = []
    for paragraph in re.finditer(r"<p>(.*?)</p>", content, re.S):
        for sentence in SENTENCE_RE.split(text(paragraph.group(1))):
            listed, used = LISTS_RE.match(sentence), USES_RE.match(sentence)
            if listed is not None and listed.group("api") == api:
                items = re.match(r'\s*<div class="itemizedlist">\s*<ul[^>]*>(.*?)</ul>', content[paragraph.end():],
                                 re.S)
                if items is None:
                    raise ValueError(f"{url} says '{sentence}' with no list after it: its layout changed")
                named.append([link.group("operation") for link in RUNTIME_LINK_RE.finditer(items.group(1))])
            elif used is not None and used.group("api") == api:
                named.append([re.sub(r" \(.*", "", operation)
                              for operation in used.group("operations").split(" or ")])
    if not named:
        linked = sorted({link.group("operation") for link in RUNTIME_LINK_RE.finditer(content)} & set(operations))
        if linked:
            raise ValueError(f"{url} links {', '.join(linked)} but names the operations of the {api} API in no "
                             f"wording it used: its wording changed")
        return []
    found = list(dict.fromkeys(named[0]))
    if len(named) > 1 or not found or [operation for operation in found if operation not in operations]:
        raise ValueError(f"{url} names {named} as the operations of the {api} API, not once operations of the "
                         f"{CLIENT} client: its layout changed")
    return found


def identified(sentence: str) -> dict | None:
    """What the guide's sentence on the member a control plane request names what it acts on in says, the operation
    and the member; None in another wording."""
    matched = IDENTIFIED_RE.match(sentence)
    return None if matched is None else {"operation": matched.group("operation"), "member": matched.group("member")}


def read_identified(reference: dict, pages: dict[str, str]) -> list[dict]:
    """The guide page's sentences on the member a request of the control plane names what it acts on in, each with the
    operation and the member: "To get information about an inference profile, send a GetInferenceProfile request with
    an Amazon Bedrock control plane endpoint and specify the Amazon Resource Name (ARN) or ID of the inference profile
    in the inferenceProfileIdentifier field.". A sentence saying so in another wording, or naming an operation the
    client does not have, is refused, and so is a page giving none."""
    if VIEW_PAGE not in pages:
        raise ValueError(f"{VIEW_PAGE} was not read")
    known = client_operations(reference, CONTROL_CLIENT)
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(pages[VIEW_PAGE]), re.S):
        for sentence in SENTENCE_RE.split(text(paragraph)):
            if not IDENTIFIES_RE.match(sentence):
                continue
            said = identified(sentence)
            if said is None:
                raise ValueError(f"{VIEW_PAGE} says '{sentence}', which gives the member a request names what it acts "
                                 f"on in in no wording it used: its wording changed")
            if said["operation"] not in known:
                raise ValueError(f"{VIEW_PAGE} names {said['operation']}, not an operation of the {CONTROL_CLIENT} "
                                 f"client")
            found.append({"operation": said["operation"], "sentence": sentence, "member": said["member"]})
    if not found:
        raise ValueError(f"{VIEW_PAGE} gives no sentence saying which member a request names what it acts on in: its "
                         f"wording changed")
    return found


def read_unrequired(reference: dict, pages: dict[str, str]) -> list[dict]:
    """Each operation of an API the guide page says needs no resource of a type, with the sentence, the API and what
    the sentence says."""
    if GUIDE_PAGE not in pages:
        raise ValueError(f"{GUIDE_PAGE} was not read")
    stated = runtime_operations(reference)
    found = []
    for sentence, said in read_unrequired_sentences(pages[GUIDE_PAGE]):
        for api in said["apis"]:
            url = api_page(pages[GUIDE_PAGE], api)
            found += [{"operation": operation, "sentence": sentence, "api": api, **said}
                      for operation in api_operations(api, url, pages[url], stated)]
    return found


def said(wording: re.Pattern, sentence: str) -> dict | None:
    """The parts a sentence gives in the wording `wording` reads, those it leaves out aside; None in another wording."""
    matched = wording.match(sentence)
    return None if matched is None else {part: value for part, value in matched.groupdict().items()
                                         if value is not None}


# The sentences of the guide's pages on inference profiles saying what a request using one is checked on, by kind: the
# pages giving them, the wording opening one in any wording, the guide's wording, what it says, and whether the
# sentences of a paragraph are read together (a global profile's ARN, and what it grants, in the sentence after it).
PROFILE_SENTENCES = {
    "kinds": ((PROFILES_PAGE,), KINDS_RE, KIND_RE, "which kind the cross-Region inference profiles are", False),
    "prefixes": ((PREREQUISITES_PAGE,), PREFIXES_RE, PREFIXED_RE,
                 "what the ARN of each kind of inference profile begins with", False),
    "associated": ((PREREQUISITES_PAGE,), ASSOCIATES_RE, ASSOCIATED_RE,
                   "what else a policy granting an inference profile has to grant", False),
    "restricted": ((PREREQUISITES_PAGE,), RESTRICTS_RE, RESTRICTED_RE,
                   "the key limiting the models invoked through an inference profile", False),
    "evaluated": ((GEOGRAPHIC_PAGE, GLOBAL_PAGE), EVALUATES_RE, EVALUATED_RE,
                  "what a request using the profile is evaluated on", False),
    "keyed": ((GEOGRAPHIC_PAGE, GLOBAL_PAGE), KEYS_RE, KEYED_RE, "which evaluations a key is given in", False),
    "carried": ((GEOGRAPHIC_PAGE, GLOBAL_PAGE), CARRIES_RE, CARRIED_RE,
                "the Region the evaluations of what the profile reaches carry", False),
    "sourced": ((GEOGRAPHIC_PAGE, GLOBAL_PAGE), SOURCES_RE, SOURCED_RE,
                "the Region the evaluation of the profile carries", False),
    "set": ((GLOBAL_PAGE,), SETS_RE, SET_RE, "the key a model's evaluation carries its destination Region in", False),
    "listed": ((GEOGRAPHIC_PAGE,), LISTS_MODELS_RE, LISTED_RE, "the models in the profile's destination Regions",
               False),
    "patterns": ((GLOBAL_PAGE,), PATTERNS_RE, PATTERN_RE, "the ARN of the profile or of a model it reaches", True),
}


def read_profile_sentences(kind: str, pages: dict[str, str]) -> list[dict]:
    """Each sentence of a kind (`PROFILE_SENTENCES`) the guide's pages on inference profiles give, with the page and
    the parts it gives: "The bedrock:InferenceProfileArn condition key is populated for the foundation model resource
    evaluations, but not for the inference profile resource evaluation.". A sentence opening as one does in another
    wording is refused, and so is a page giving none, so a reworded or removed sentence never quietly changes what a
    request using a profile is checked on."""
    urls, opens, wording, what, whole = PROFILE_SENTENCES[kind]
    found = []
    for url in urls:
        if url not in pages:
            raise ValueError(f"{url} was not read")
        read = []
        for paragraph in re.findall(r"<p>(.*?)</p>", body(pages[url]), re.S):
            for sentence in [text(paragraph)] if whole else SENTENCE_RE.split(text(paragraph)):
                if not opens.match(sentence):
                    continue
                parts = said(wording, sentence)
                if parts is None:
                    raise ValueError(f"{url} says '{sentence}', which gives {what} in no wording it used: its wording "
                                     f"changed")
                read.append({"page": url, "sentence": sentence, **parts})
        if not read:
            raise ValueError(f"{url} gives no sentence saying {what}: its wording changed")
        found += read
    return found


def model_pages(toc: str) -> list[str]:
    """The user guide's page on each model, as its table of contents lists them, in its order."""
    found: list[str] = []
    pending = [json.loads(toc)]
    while pending:
        node = pending.pop(0)
        if isinstance(node, dict):
            href = node.get("href")
            if isinstance(href, str) and href.startswith(MODEL_PAGE_PREFIX) and GUIDE_ROOT + href not in found:
                found.append(GUIDE_ROOT + href)
            pending[:0] = list(node.values())
        elif isinstance(node, list):
            pending[:0] = node
    return found


def notes(page: str) -> list[str]:
    """The text of each note of a page, its lists read as sentences and its inline marks as part of the words they
    set (an ARN set as code with each placeholder in a span reads as one ARN)."""
    found = []
    for start in re.finditer(r'<div class="awsdocs-note-text">', page):
        depth, at = 1, start.end()
        for tag in re.finditer(r"<(/?)div\b", page[at:]):
            depth += -1 if tag.group(1) else 1
            if depth == 0:
                found.append(text(INLINE_TAG_RE.sub("", page[at:at + tag.start()])))
                break
    return found


def needed(note: str) -> dict | None:
    """The endpoint, the model's profiles, the action and the project a model page's note says a request naming one
    of them needs besides it, in either wording the guide uses; None in another wording."""
    return said(NEEDED_RE, note) or said(BOTH_RE, note)


def read_needed(pages: dict[str, str]) -> list[dict]:
    """Each model page's note saying what a request naming one of its profiles also needs, with the page and the parts
    it gives, every model page the guide's table of contents lists read: GPT-5.5's names us.openai.gpt-5.5 and
    global.openai.gpt-5.5, then "Your IAM identity also needs bedrock:InvokeModel on your account's default project
    (...) in addition to the inference profile.". A note naming IAM, a Bedrock action or the default project in
    another wording is refused, and so is a guide whose model pages give none, so a reworded note never quietly drops
    a project from what a request is checked on. One a page no longer gives is dropped, as AWS no longer says it, and
    `stale` reports the change."""
    if TOC_PAGE not in pages:
        raise ValueError(f"{TOC_PAGE} was not read")
    found = []
    for url in model_pages(pages[TOC_PAGE]):
        if url not in pages:
            raise ValueError(f"{url} was not read")
        for note in notes(body(pages[url])):
            if not NEEDS_RE.search(note):
                continue
            parts = needed(note)
            if parts is None:
                raise ValueError(f"{url} says '{note}', which gives what a request naming the model's profiles also "
                                 f"needs in no wording it used: its wording changed")
            found.append({"page": url, "sentence": note, **parts})
    if not found:
        raise ValueError(f"no model page {TOC_PAGE} lists gives a note saying what a request naming the model's "
                         f"profiles also needs: their wording changed")
    return found


# Each page giving sentences of those kinds, in the order the kinds name them.
PROFILE_PAGES = tuple(dict.fromkeys(url for urls, _, _, _, _ in PROFILE_SENTENCES.values() for url in urls))


# How the generators read each kind of the file's sentences again, and the keys of a row each leaves to the fetcher
# unless the sentence says it.
SENTENCES = {"omitted": omitted, "specified": specified, "unrequired": unrequired, "identified": identified,
             **{kind: (lambda sentence, wording=wording: said(wording, sentence))
                for kind, (_, _, wording, _, _) in PROFILE_SENTENCES.items()},
             "needed": needed}
ROW_KEYS = ("operation", "sentence", "api", "page")


def build(reference: dict, pages: dict[str, str]) -> dict:
    named = operations(reference)
    stated = runtime_operations(reference)
    needs = read_needed(pages)
    return {
        "_source": {
            "pages": [REFERENCE, *(API_PAGE.format(operation=operation) for operation in stated), GUIDE_PAGE,
                      *api_pages(pages[GUIDE_PAGE]), VIEW_PAGE, *PROFILE_PAGES, TOC_PAGE,
                      *dict.fromkeys(row["page"] for row in needs)],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence of each Bedrock Runtime operation's API reference page saying the action it "
                    "requires permission for, for the operations the Service Reference lists as authorized by "
                    "several actions, none of their own name, copied as it stands with the action it names, and, "
                    "for every Bedrock Runtime operation, the sentence saying what a request leaving a member out "
                    "acts on, with the member, the value it stands for and the type it names, and the "
                    "note saying which member names the resources inference actions deny, with the member and the "
                    "actions; and, for each operation of an API the user guide's page on inference says needs no "
                    "resource of a type, that sentence, with the API, the APIs it names and the type; and the user "
                    "guide's sentence on the member a control plane request names the inference profile it reads in, "
                    "with the operation and the member; and the guide's sentences on inference profiles saying what a "
                    "request using one is checked on, by kind, each with its page and the parts it gives; and the note "
                    "of each model page the guide's table of contents lists saying what a request naming the model's "
                    "profiles also needs, with its page and the parts it gives.",
        },
        "required": [read_required(operation, pages[operation]) for operation in named],
        "omitted": [found for operation in stated for found in read_omitted(operation, pages[operation])],
        "specified": [found for operation in stated for found in read_specified(operation, pages[operation])],
        "unrequired": read_unrequired(reference, pages),
        "identified": read_identified(reference, pages),
        **{kind: read_profile_sentences(kind, pages) for kind in PROFILE_SENTENCES},
        "needed": needs,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[dict, dict[str, str]]:
    """The Service Reference, the page of each operation of the bedrock-runtime client, the guide's page on inference
    and the page it links for each API it says needs no resource, its page on viewing an inference profile, and its
    pages on inference profiles saying what a request using one is checked on, its table of contents and the page on
    each model it lists, by URL."""
    reference = json.loads(fetch(REFERENCE))
    pages = {operation: fetch(API_PAGE.format(operation=operation)) for operation in runtime_operations(reference)}
    pages[GUIDE_PAGE] = fetch(GUIDE_PAGE)
    for url in api_pages(pages[GUIDE_PAGE]):
        pages[url] = fetch(url)
    pages[VIEW_PAGE] = fetch(VIEW_PAGE)
    for url in PROFILE_PAGES:
        pages[url] = fetch(url)
    pages[TOC_PAGE] = fetch(TOC_PAGE)
    for url in model_pages(pages[TOC_PAGE]):
        pages[url] = fetch(url)
    return reference, pages


def stale(vendored: dict, reference: dict, pages: dict[str, str]) -> bool:
    """Whether the reference and the pages now give something other than the vendored file, its date aside."""
    built = build(reference, pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        reference, pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon Bedrock API reference or user guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, reference, pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon Bedrock API reference does: "
                  f"run tools/aws/fetch_bedrock_runtime_required_actions.py and then make iam-authorized-actions-sync "
                  f"and iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Bedrock API reference")
        return 0
    built = build(reference, pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['required'])} operations)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
