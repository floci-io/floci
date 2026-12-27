#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-access-denied-forms.json, the form each API words an access denied message in
where AWS's evaluation suite records it agreeing, from tools/aws/sources/access-denied-forms.json and botocore.

The vendored source records each message a check of the suite compares an answer with, as the form it words the caller,
the action, the resource and the reason in, for the API answering it (tools/aws/fetch_access_denied_forms.py), and each
vendored source in REFUSAL_SOURCES records the refusals a published measurement on AWS took, read the same way. This
gives an API a form for a refusal on `*`, and one for a refusal on any other resource, where every message recorded of
the API answering on such a resource is worded in that form. Where two disagree, it gives each action of the API the
form every message recorded of that action on such a resource is worded in, a message whose action is a value its check
formats in being any action's. A message names its resource as `*`, or as an ARN or a value its check formats in; one
naming none is a refusal on `*` where the Service Reference gives its action no resource type, and may be on either
otherwise, so it must agree with the form of each. A message naming no reason agrees with the same form naming one, and
the form taken is that one: a check may drop the reason before comparing ("the policy-evaluation clause dropped:
neither is part of the refusal's contract", the suite's check of an S3 refusal through API Gateway). A message the table
cannot give the form of keeps out every form it may disagree with: one worded in no form read, one naming its resource
in words, and one naming the caller's account in the caller's place ("User with accountId: <account>", CloudWatch
Logs' refusal of an account by a destination's access policy), as the table words a refusal of the caller. An API's
own form names the action, so where every message on a resource says "this operation" each action takes its own. An API
in MEASURED_MESSAGES answers every refusal with the one message it gives.

Each API is named as botocore names it, with what a request tells it apart by: its signing name, its protocol and its
API version, and those of every other API botocore gives that signs as it does. Floci reads no API version from a JSON
or CBOR request, so an API of theirs signed as another takes its endpoint prefix too, where no other signed so has the
same. Nothing in the output is written by hand but the messages in MEASURED_MESSAGES.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_access_denied_forms.py          # rewrite the table
    python3 tools/aws/regen_iam_access_denied_forms.py --check  # exit 1 when the table differs from a fresh one
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from pathlib import Path

import fetch_ses_address_conditions
from fetch_access_denied_forms import form
from regen_partitions import latest_version, load_model, resolve_botocore_data, service_model

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE = REPO_ROOT / "tools/aws/sources/access-denied-forms.json"
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-access-denied-forms.json"
# The vendored sources recording the refusals a published measurement on AWS took, beside the suite's: each module's
# `refusals` gives, from the file it vendors (its OUTPUT), each refusal's API, as botocore names it, the page recording
# it and its message.
REFUSAL_SOURCES = (fetch_ses_address_conditions,)
# An API that answers every refusal with one message, naming neither the caller nor the action, so no form is read from
# it: the message as measured on AWS, and the evidence, which holds an https:// link to the measurement.
MEASURED_MESSAGES = {
    "eventbridgev2": ("Access denied.", "all 26 operations, by a role with no permission and by one an explicit Deny "
                                        "refuses, https://github.com/floci-io/floci/pull/12526"),
}
# The resource a refusal is on, as the table tells forms apart by.
ANY = "*"
NAMED = "arn"
# What a message naming its resource in words, rather than as `*`, an ARN or a value, records it on.
WORDS = "named"
# The protocols Floci reads no API version from a request of.
UNVERSIONED = ("json", "smithy-rpc-v2-cbor", "smithy-rpc-v2-json")
# How a form ends that names the reason.
REASON = " {reason}"
# The parts of a form naming the caller and the action.
CALLER = "{caller}"
ACTION = "{action}"


def kinds(observation: dict) -> tuple[tuple[str, ...], tuple[str, ...]]:
    """What the refusal `observation` records is on, and what it may be on: `*` or another resource where the message
    names it, or names none and the Service Reference gives its action no resource type; and either where it names
    none otherwise, or is worded in no form read."""
    resource = observation["resource"]
    if observation["form"] is not None and resource == ANY:
        return (ANY,), (ANY,)
    if observation["form"] is not None and resource in (NAMED, WORDS):
        return (NAMED,), (NAMED,)
    if observation["form"] is not None and resource is None and observation["actionHasResourceType"] is False:
        return (ANY,), (ANY,)
    return (), (ANY, NAMED)


def usable(observation: dict) -> str | None:
    """The form of the refusal `observation` records, or None where the table cannot give it: a message worded in no
    form read, naming its resource in words, or naming no caller, as the table words a refusal of the caller."""
    worded = observation["form"]
    return None if observation["resource"] == WORDS or worded is None or CALLER not in worded else worded


def one(found: set[str | None]) -> str | None:
    """The form `found` agrees on: the one they all are, a form naming no reason agreeing with the same form naming one,
    which it is; None where two disagree, or one is a form the table cannot give."""
    if not found or None in found or len({form.removesuffix(REASON) for form in found}) != 1:
        return None
    return max(found, key=len)


def forms(observations: list[dict]) -> dict[str, dict[str, dict]]:
    """Each API's forms. Under `forms`, its form for a refusal on each resource every message recorded of it on such a
    resource agrees on, at least one message being on it, and every message naming no action of its own that may be
    on it agreeing too. Under `actions`, each action's form for it every message of that action that may be on it
    agrees on, with every message naming no action of its own that may be, where it disagrees with the API's. A form
    the table cannot give agrees with none."""
    recorded: dict[str, list[dict]] = defaultdict(list)
    for observation in observations:
        if observation["api"] is not None:
            recorded[observation["api"]].append(observation)
    agreed: dict[str, dict[str, dict]] = {}
    for api, seen in sorted(recorded.items()):
        whole: dict[str, str] = {}
        actions: dict[str, dict[str, str]] = defaultdict(dict)
        for kind in (ANY, NAMED):
            on = [observation for observation in seen if kind in kinds(observation)[0]]
            maybe = [observation for observation in seen if kind in kinds(observation)[1]]
            anyone = {usable(observation) for observation in maybe if observation["action"] is None}
            found = {usable(observation) for observation in on} | anyone
            if on and one(found) is not None and ACTION in one(found):
                whole[kind] = one(found)
            named: dict[str, set[str | None]] = defaultdict(set)
            spelled: dict[str, set[str]] = defaultdict(set)
            for observation in maybe:
                if observation["action"] is not None:
                    named[observation["action"].lower()].add(usable(observation))
                    spelled[observation["action"].lower()].add(observation["action"])
            for action, own in named.items():
                every = one(own | anyone)
                if every is not None and (kind not in whole or one({every, whole[kind]}) != whole[kind]):
                    actions[min(spelled[action])][kind] = every
        if whole or actions:
            agreed[api] = {"forms": whole, "actions": {action: actions[action] for action in sorted(actions)}}
    return agreed


def refused(sources: tuple | None = None) -> list[dict]:
    """The refusals each of `sources` (REFUSAL_SOURCES by default) records, as the suite's messages are recorded."""
    observed = []
    for module in REFUSAL_SOURCES if sources is None else sources:
        vendored = json.loads(Path(module.OUTPUT).read_text(encoding="utf-8"))
        for refusal in module.refusals(vendored):
            read = form(refusal["message"])
            if read is None:
                raise SystemExit(f"error: {Path(module.OUTPUT).name} records a refusal worded in no form read: "
                                 f"{refusal['message']!r}")
            observed.append({"check": refusal["page"], "api": refusal["api"], "action": read["action"],
                             "resource": read["resource"], "actionHasResourceType": None, "form": read["form"]})
    return observed


def apis(data: Path) -> dict[str, dict]:
    """Each botocore API's signing name, protocol and API version, by its name."""
    read = {}
    for model_dir in sorted(path for path in data.iterdir() if path.is_dir()):
        version = latest_version(model_dir)
        if version is None:
            continue
        metadata = load_model(service_model(version))["metadata"]
        protocols = metadata.get("protocols") or [metadata["protocol"]]
        read[model_dir.name] = {"signingName": metadata.get("signingName") or metadata["endpointPrefix"],
                                "protocol": protocols[0], "apiVersion": metadata["apiVersion"],
                                "endpoint": metadata["endpointPrefix"]}
    return read


def endpoint(api: str, botocore: dict[str, dict], alike: list[str]) -> dict[str, str]:
    """The endpoint prefix that tells `api` from `alike`, the others signed as it is, where Floci reads no API version
    from its requests and none of them has the same."""
    own = botocore[api]["endpoint"]
    if botocore[api]["protocol"] not in UNVERSIONED or not alike or own in {botocore[o]["endpoint"] for o in alike}:
        return {}
    return {"endpoint": own}


def fixed(messages: dict[str, tuple[str, str]], agreed: dict[str, dict]) -> dict[str, dict]:
    """The forms of each API `messages` gives one message for every refusal."""
    given = {}
    for api, (message, evidence) in messages.items():
        if "https://" not in evidence:
            raise SystemExit(f"error: the measured message of {api} cites no https:// link")
        if "{" in message or not message:
            raise SystemExit(f"error: the measured message of {api} names a part of the refusal: {message!r}")
        if api in agreed:
            raise SystemExit(f"error: the measured message of {api} is not needed, its refusals are recorded")
        given[api] = {"forms": {ANY: message, NAMED: message}, "actions": {}}
    return given


def build(source: dict, botocore: dict[str, dict], provenance: str, measured: list[dict] | None = None,
          messages: dict[str, tuple[str, str]] | None = None) -> dict:
    agreed = forms(source["observations"] + (measured or []))
    agreed |= fixed(messages or {}, agreed)
    unknown = sorted(api for api in agreed if api not in botocore)
    if unknown:
        raise SystemExit(f"error: {SOURCE.relative_to(REPO_ROOT)} records APIs botocore does not model: {unknown}")
    signing: dict[str, list[str]] = defaultdict(list)
    for name, api in sorted(botocore.items()):
        signing[api["signingName"]].append(name)
    alike = {api: [other for other in signing[botocore[api]["signingName"]] if other != api] for api in agreed}
    return {
        "_source": {
            "generator": "tools/aws/regen_iam_access_denied_forms.py",
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "suite": source["_source"]["suite"],
            "commit": source["_source"]["commit"],
            "botocore": provenance,
            "refusals": sorted(Path(module.OUTPUT).resolve().relative_to(Path(module.__file__).resolve().parents[2])
                               .as_posix() for module in REFUSAL_SOURCES),
            "note": "Each API's form of an access denied message where every one AWS's evaluation suite, or a "
                    "published measurement on AWS (`refusals`), records it answering agrees, and is worded in a form "
                    "read: under `forms`, `*` for a refusal on `*` and `arn` for one on another resource, the caller "
                    "as `{caller}`, the action as `{action}`, the resource as `{resource}` and the reason as "
                    "`{reason}`; under `actions`, where those of the API disagree, each action's where those of the "
                    "action agree, a form saying \"this operation\" naming no action. A form with no part is the "
                    "message of every refusal of the API, measured on AWS and written by hand in the generator "
                    "(`MEASURED_MESSAGES`), not read from the suite or `refusals`. `signedAlike` gives the protocol and API version of each "
                    "other API botocore gives signing as it does, and `endpoint` the endpoint prefix that tells the "
                    "API from them where Floci reads no API version from its requests.",
        },
        "apis": {api: {**{key: botocore[api][key] for key in ("signingName", "protocol", "apiVersion")},
                       **endpoint(api, botocore, alike[api]),
                       "signedAlike": sorted({f"{botocore[other]['protocol']}/{botocore[other]['apiVersion']}"
                                              for other in alike[api]}),
                       "forms": agreed[api]["forms"],
                       **({"actions": agreed[api]["actions"]} if agreed[api]["actions"] else {})}
                 for api in sorted(agreed)},
    }


def render(document: dict) -> str:
    return json.dumps(document, indent=2, ensure_ascii=False) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="exit 1 when the table differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    args = parser.parse_args(argv)
    data, provenance = resolve_botocore_data(args.botocore_data)
    document = build(json.loads(SOURCE.read_text(encoding="utf-8")), apis(data), provenance, refused(),
                     MEASURED_MESSAGES)
    relative = OUTPUT.relative_to(REPO_ROOT)
    if args.check:
        if not OUTPUT.exists() or json.loads(OUTPUT.read_text(encoding="utf-8"))["apis"] != document["apis"]:
            print(f"error: {relative} is out of date: run tools/aws/regen_iam_access_denied_forms.py",
                  file=sys.stderr)
            return 1
        print(f"{relative} is up to date")
        return 0
    OUTPUT.write_text(render(document), encoding="utf-8")
    print(f"wrote {relative} ({len(document['apis'])} APIs)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
