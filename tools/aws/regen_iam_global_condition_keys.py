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
- `valueFrom`, what the request gives its value: `requesterAddress`, the requester's IP address, `sentOverTls`,
  whether the request was sent using TLS, or `regionCalled`, the Region called in the request. An entry giving two is
  refused;
- `forwardedCallValue` and `directCallValue`, its value on a call a service makes with forward access sessions, and on
  one the principal makes directly.

and `principalTypes`, the `aws:PrincipalType` the principal key values table gives each principal it has a row for,
named as its row names it, and `calledInResourceRegion`, the services that serve a resource only at the endpoint of the
Region it is in, so that the Region a request they serve was called in is its resource's.

Nothing here reads a sentence: the fetcher picks each fact out of its key's entry. `--check` is offline: the file is
what the vendored source gives.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_global_condition_keys.py          # rewrite the generated file
    python3 tools/aws/regen_iam_global_condition_keys.py --check  # offline: the file is what its source gives
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-global-condition-keys.json"
SOURCE = REPO_ROOT / "tools/aws/sources/iam-global-condition-keys.json"
NOT_PRESENT = "(not present)"
VALUE_SOURCES = ("requesterAddress", "sentOverTls", "regionCalled")
CALL_VALUES = ("forwardedCallValue", "directCallValue")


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
        sources = [name for name in VALUE_SOURCES if name in entry]
        if len(sources) > 1:
            raise ValueError(f"{key}'s entry says it takes its value from each of {sources}")
        if sources:
            out["valueFrom"] = sources[0]
        for name in CALL_VALUES:
            if name in entry:
                out[name] = entry[name]["value"]
        found[key] = out
    return found


def build(source: dict, generator: str) -> dict:
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": source["_source"]["pages"],
            "generator": generator,
            "note": "Every AWS global condition key the IAM user guide describes. `always` marks one always included "
                    "in the request context; `anonymous` says whether anonymous requests include it, where the guide "
                    "says; `anonymousValue` is its value for one; `redactedOnServiceCalls` marks one a call a service "
                    "makes on a caller's behalf has redacted; `header` is the HTTP header the caller provides it in; "
                    "`valueFrom` is what the request gives its value, the requester's IP address, whether it was "
                    "sent using TLS or the Region called; `forwardedCallValue` and `directCallValue` are its value on "
                    "a call a service makes with forward access sessions and on one the principal makes directly. "
                    "`principalTypes` is the aws:PrincipalType the principal key values table gives each principal, "
                    "named as its row names it. `calledInResourceRegion` names the services that serve a resource "
                    "only in its own Region.",
        },
        "keys": global_keys(source),
        "principalTypes": principal_types(source),
        "calledInResourceRegion": sorted(source["calledInResourceRegion"]),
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
