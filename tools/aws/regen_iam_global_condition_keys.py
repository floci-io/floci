#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-global-condition-keys.json, every AWS global condition key and what the IAM
user guide says of when a request carries it and what it takes its value from, from
tools/aws/sources/iam-global-condition-keys.json.

The vendored source (fetch_iam_global_condition_keys.py) copies every key entry of the IAM user guide's global
condition keys page, with the sentence stating each fact the entry gives, the policy variables page's principal key
values table, the header the Athena ODBC driver's release notes say a key is matched against, and the services whose
pages say they serve a resource only in the Region it is in. This file takes, for each key:

- `section`, `type` and `valueType`, the section the page describes it under and the data and value types it gives;
- `always`, when its entry says it is always included in the request context;
- `anonymous`, whether anonymous requests include it, when its entry says;
- `anonymousValue`, its value for an anonymous request: the one its entry gives, or the one the principal key values
  table gives the anonymous caller, the table's "(not present)" giving none. Two values that differ, or a value for a
  key anonymous requests do not include, are refused;
- `redactedOnServiceCalls`, when its entry says a call a service makes on a caller's behalf has it redacted;
- `header`, the HTTP header the caller provides it in, when its entry says it is provided in one and names it, or the
  release notes name the header it is matched against. A key the notes name a header for that its entry does not say
  the caller provides in one, or names another header for, is refused;
- `valueFrom`, what gives its value, one of the value sources the vendored source lists (`valueSources`): of the
  request, such as `requesterAddress`, the requester's IP address, `regionCalled`, the Region called in the request,
  or `requestTime`, its date and time; of the VPC endpoint it was made through, such as `endpointId` or
  `endpointVpcArn`; of the principal that made it, such as `principalArn`; of the service principal calling on a
  resource's behalf, such as `sourceArn`; of its temporary credentials, such as `tokenIssueTime`; and of the resource
  it acts on, such as `resourceAccount`. An entry giving two is refused;
- `tagKeyPrefix`, for the key of one tag (`aws:RequestTag/tag-key`), the key's name before the tag's key;
- `forwardedCallValue` and `directCallValue`, its value on a call a service makes with forward access sessions, and on
  one the principal makes directly;
- `throughEndpoint`, `only` for a key in the context of a request made through a VPC endpoint only, `never` for one
  left out of it. A key taking its value from the endpoint that is not `only` is refused;
- `supportedNamespaces` and `exceptActions`, the IAM service namespaces of the services its entry says support it, and
  the actions of them it says do not. An excepted action of another service than the one it is listed under is
  refused.

and `principalTypes`, the `aws:PrincipalType` the principal key values table gives each principal it has a row for,
named as its row names it; `calledInResourceRegion`, the services that serve a resource only at the endpoint of the
Region it is in, so that the Region a request they serve was called in is its resource's; `gatewayEndpointServiceNames`,
the endpoint service each gateway endpoint page names, by the IAM service namespace (iam-service-namespaces.json) its
last label names, the Region label filled in at `{region}`, since a gateway endpoint serves only the Region it was
created in. A name without exactly one Region label, second to last, or whose last label is no IAM service namespace,
and a namespace given two names, are refused. And `defaultEndpointPolicy`, the policy of an endpoint given none, and
`endpointArnTypes`, the resource type of the ARN each value an endpoint gives as an ARN is (`endpointVpcArn`, the
ARN of the endpoint's VPC): the one ARN format of the request resources table (iam-request-resources.json) the example
value of its keys' entries matches. A key with no example value, an example no format or two formats match, and two
keys of one value whose examples differ in type, are refused.

Nothing here reads a sentence: the fetcher picks each fact out of its key's entry. `--check` is offline: the file is
what the vendored source gives.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_global_condition_keys.py          # rewrite the generated file
    python3 tools/aws/regen_iam_global_condition_keys.py --check  # offline: the file is what its source gives
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-global-condition-keys.json"
SOURCE = REPO_ROOT / "tools/aws/sources/iam-global-condition-keys.json"
# The IAM service namespaces, which a gateway endpoint's service name ends with.
NAMESPACES = REPO_ROOT / "src/main/resources/aws/iam-service-namespaces.json"
# The ARN format of every resource type, which an endpoint key's example value is an ARN of.
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
# The data type the page gives a key whose value is an ARN.
ARN_TYPE = "ARN"
FORMAT_VARIABLE_RE = re.compile(r"(\$\{[^}]+\})")
NOT_PRESENT = "(not present)"
# The label a gateway endpoint page names the Region by in its endpoint service's name, and what it is written as here.
REGION_LABEL = "region"
REGION_PLACEHOLDER = "{region}"
CALL_VALUES = ("forwardedCallValue", "directCallValue")
# A key of one tag, as the guide writes it: the key of each tag is its name with `tag-key` the tag's key ("There is one
# context key for each tag key-value pair"), the same reading regen_iam_request_resources.py gives `tag-key`.
TAG_KEY_RE = re.compile(r"^(aws:\w+/)tag-key$")


def anonymous_values(source: dict) -> dict[str, str]:
    """Each key's value for an anonymous request: its entry's, or the anonymous caller's row of the principal key
    values table, a value the table gives as not present left out."""
    values = {key: value for key, value in source["principalValues"]["anonymousCaller"]["values"].items()
              if value != NOT_PRESENT}
    for key, entry in source["keys"].items():
        given = entry.get("anonymousValue", {}).get("value")
        if given is None:
            continue
        if values.get(key, given) != given:
            raise ValueError(f"{key} has the anonymous value {given!r} on its entry and {values[key]!r} in the "
                             "principal key values table")
        values[key] = given
    return values


def matched_headers(source: dict) -> dict[str, str]:
    """The header the release notes say each key is matched against, a key named twice with two headers refused."""
    headers: dict[str, str] = {}
    for named in source["headerKeys"]:
        key, header = named["key"], named["header"]
        if key not in source["keys"]:
            raise ValueError(f"the release notes match {key} against {header}, but the page has no entry for it")
        if headers.setdefault(key, header) != header:
            raise ValueError(f"the release notes match {key} against both {headers[key]} and {header}")
    return headers


def principal_types(source: dict) -> dict[str, str]:
    """The `aws:PrincipalType` of each principal the principal key values table has a row for, as the row gives it.
    A row without one, or two rows of one principal that give two, are refused."""
    types: dict[str, str] = {}
    for row in source["principalValues"]["rows"]:
        principal, value = row["principal"], row["values"].get("aws:PrincipalType")
        if not value or value == NOT_PRESENT:
            raise ValueError(f"the principal key values table gives {principal!r} no aws:PrincipalType")
        if types.setdefault(principal, value) != value:
            raise ValueError(f"the principal key values table gives {principal!r} both {types[principal]!r} and "
                             f"{value!r} as its aws:PrincipalType")
    return dict(sorted(types.items()))


def global_keys(source: dict) -> dict[str, dict]:
    """Every key, with what the source says of when a request carries it and what it takes its value from."""
    anonymous = anonymous_values(source)
    unknown = sorted(set(anonymous) - set(source["keys"]))
    if unknown:
        raise ValueError(f"the principal key values table gives {unknown} values, which the page has no entry for")
    matched = matched_headers(source)
    value_sources = [name for group in source["valueSources"].values() for name in group]
    found = {}
    for key, entry in sorted(source["keys"].items()):
        out: dict = {"section": entry["section"]}
        for field in ("dataType", "valueType"):
            if field in entry:
                out["type" if field == "dataType" else field] = entry[field]
        if "always" in entry:
            out["always"] = True
        if "anonymous" in entry:
            out["anonymous"] = entry["anonymous"]["included"]
        if key in anonymous:
            if out.get("anonymous") is False:
                raise ValueError(f"{key} has an anonymous value, but its entry says anonymous requests do not "
                                 "include it")
            out["anonymousValue"] = anonymous[key]
        if "redactedOnServiceCalls" in entry:
            out["redactedOnServiceCalls"] = True
        header = entry.get("fromHeader", {}).get("header")
        if key in matched:
            if "fromHeader" not in entry or header not in (None, matched[key]):
                raise ValueError(f"the release notes match {key} against {matched[key]}, which its entry does not say "
                                 "the caller provides it in")
            header = matched[key]
        if header:
            out["header"] = header
        sources = [name for name in value_sources if name in entry]
        if len(sources) > 1:
            raise ValueError(f"{key}'s entry says it takes its value from each of {sources}")
        if sources:
            out["valueFrom"] = sources[0]
        tagged = TAG_KEY_RE.match(key)
        if tagged:
            out["tagKeyPrefix"] = tagged.group(1)
        for name in CALL_VALUES:
            if name in entry:
                out[name] = entry[name]["value"]
        if "throughEndpoint" in entry:
            out["throughEndpoint"] = "only" if entry["throughEndpoint"]["included"] else "never"
        if out.get("valueFrom") in source["valueSources"]["endpoint"] and out.get("throughEndpoint") != "only":
            raise ValueError(f"{key} takes its value from the VPC endpoint a request is made through, but its entry "
                             "does not say it is included only in such a request")
        if "supportedServices" in entry:
            out.update(supported_services(key, entry["supportedServices"]["services"]))
        found[key] = out
    return found


def supported_services(key: str, services: list[dict]) -> dict:
    """The namespaces of the services an entry lists as supporting its key, and the actions of them it says do not;
    an action outside its own service's namespace is refused."""
    namespaces, excepted = set(), set()
    for service in services:
        namespaces.add(service["prefix"])
        for action in service["exceptActions"]:
            if action.split(":", 1)[0] != service["prefix"]:
                raise ValueError(f"{key}'s list excepts {action} from {service['item']!r}, another service's action")
            excepted.add(action)
    out: dict = {"supportedNamespaces": sorted(namespaces)}
    if excepted:
        out["exceptActions"] = sorted(excepted)
    return out


def gateway_service_names(source: dict, namespaces: set[str]) -> dict[str, str]:
    """The endpoint service name each gateway endpoint page gives its service, with the Region's label as the
    placeholder the name is filled in with, by the IAM service namespace its last label names. A name with no Region
    label, or two, or whose label after the Region is no IAM service namespace, and two names of one namespace, are
    refused."""
    names: dict[str, str] = {}
    for service in source["gatewayEndpoints"]["services"]:
        labels = service["serviceName"].split(".")
        if labels.count(REGION_LABEL) != 1 or labels[-2] != REGION_LABEL:
            raise ValueError(f"{service['page']} names {service['serviceName']}, with no one '{REGION_LABEL}' label "
                             "before its last")
        if labels[-1] not in namespaces:
            raise ValueError(f"{service['page']} names {service['serviceName']}, whose last label is no IAM service "
                             "namespace")
        named = ".".join(REGION_PLACEHOLDER if label == REGION_LABEL else label for label in labels)
        if names.setdefault(labels[-1], named) != named:
            raise ValueError(f"the gateway endpoint pages name both {names[labels[-1]]} and {named} for "
                             f"{labels[-1]}")
    return dict(sorted(names.items()))


def format_pattern(arn_format: str) -> re.Pattern:
    """An ARN format as a pattern matching the ARNs it gives, each variable one segment of a resource name."""
    return re.compile("".join("[^:/]+" if FORMAT_VARIABLE_RE.fullmatch(part) else re.escape(part)
                              for part in FORMAT_VARIABLE_RE.split(arn_format)))


def endpoint_arn_types(source: dict, keys: dict[str, dict], formats: dict[str, dict[str, str]]) -> dict[str, dict]:
    """The resource type of the ARN each value a VPC endpoint gives as an ARN is: the one ARN format the example value
    of its keys' entries matches, by its IAM service namespace and type. A key with no example value, an example that
    no format or two formats match, and two keys of one value whose examples are ARNs of different types, are
    refused."""
    found: dict[str, dict] = {}
    for key, out in sorted(keys.items()):
        if out.get("valueFrom") not in source["valueSources"]["endpoint"] or out.get("type") != ARN_TYPE:
            continue
        example = source["keys"][key].get("example")
        if not example:
            raise ValueError(f"{key} takes an ARN from the VPC endpoint, but its entry gives no example value")
        matched = [{"namespace": namespace, "type": name} for namespace, types in sorted(formats.items())
                   for name, arn_format in sorted(types.items()) if format_pattern(arn_format).fullmatch(example)]
        if len(matched) != 1:
            raise ValueError(f"{key}'s example value {example} matches {len(matched)} ARN formats, not one")
        value = out["valueFrom"]
        if found.setdefault(value, matched[0]) != matched[0]:
            raise ValueError(f"the examples of the keys taking {value} are ARNs of {found[value]} and {matched[0]}")
    return dict(sorted(found.items()))


def arn_formats() -> dict[str, dict[str, str]]:
    """The ARN format of every resource type the request resources table gives, by namespace and type."""
    return json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))["arnFormats"]


def service_namespaces() -> set[str]:
    """The IAM service namespaces the generated namespace table lists."""
    return set(json.loads(NAMESPACES.read_text(encoding="utf-8"))["serviceNamespaces"])


def build(source: dict, generator: str, namespaces: set[str] | None = None,
          formats: dict[str, dict[str, str]] | None = None) -> dict:
    keys = global_keys(source)
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "namespaces": str(NAMESPACES.relative_to(REPO_ROOT)),
            "requestResources": str(REQUEST_RESOURCES.relative_to(REPO_ROOT)),
            "pages": source["_source"]["pages"],
            "generator": generator,
            "note": "Every AWS global condition key the IAM user guide describes. `always` marks one always included "
                    "in the request context; `anonymous` says whether anonymous requests include it, where the guide "
                    "says; `anonymousValue` is its value for one; `redactedOnServiceCalls` marks one a call a service "
                    "makes on a caller's behalf has redacted; `header` is the HTTP header the caller provides it in; "
                    "`valueFrom` is what gives its value: the request, the VPC endpoint it was made through, the "
                    "principal that made it, the service principal calling on a resource's behalf, its temporary "
                    "credentials or the resource it acts on; `tagKeyPrefix` is the name of the key of one tag before "
                    "the tag's key; `forwardedCallValue` and `directCallValue` are its value on "
                    "a call a service makes with forward access sessions and on one the principal makes directly. "
                    "`principalTypes` is the aws:PrincipalType the principal key values table gives each principal, "
                    "named as its row names it. `calledInResourceRegion` names the services that serve a resource "
                    "only in its own Region. `throughEndpoint` says a key is in the context of a request made "
                    "through a VPC endpoint `only`, or `never`; `supportedNamespaces` lists the services the guide "
                    "says support one, and `exceptActions` the actions of them it says do not. "
                    "`gatewayEndpointServiceNames` are the endpoint services the gateway endpoint pages name, by the "
                    "IAM service namespace their last label names, the Region filled in at `{region}`, and "
                    "`defaultEndpointPolicy` is the policy of an endpoint given none. `endpointArnTypes` is the "
                    "resource type of the ARN each value an endpoint gives as an ARN is, the one ARN format its keys' "
                    "example value matches.",
        },
        "keys": keys,
        "principalTypes": principal_types(source),
        "calledInResourceRegion": sorted(source["calledInResourceRegion"]),
        "gatewayEndpointServiceNames": gateway_service_names(
            source, service_namespaces() if namespaces is None else namespaces),
        "defaultEndpointPolicy": source["endpointPolicy"]["defaultPolicy"],
        "endpointArnTypes": endpoint_arn_types(source, keys, arn_formats() if formats is None else formats),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its source gives")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        fresh = render(build(source, generator_name(__file__)))
        current = args.output.read_text(encoding="utf-8") if args.check else None
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        if current != fresh:
            print(f"error: {args.output} is not what its source gives; run make iam-global-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{args.output.name}: matches the vendored pages")
        return 0
    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(json.loads(fresh)['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
