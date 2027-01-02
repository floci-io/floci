"""The credential scopes and RPC v2 service names Floci's service catalog serves, and every IAM namespace AWS's Service
Reference has.

Each `descriptor(...)` call in `ResolvedServiceCatalog` names the credential scopes the service's requests are signed
with (its `credentialScopes` argument, the second `Set.of(...)` of the call, after its target prefixes), which
`credential_scopes` reads rather than a list by hand (regen_sdk_models). The sets around it name the services a Smithy
RPC v2 request may be routed to, which `rpc_v2_services` reads.

The IAM tables of passed roles, tag on create and request resources read every namespace AWS has, served by Floci or
not (`reference_namespaces`), so a service Floci adds finds its data already there.
"""
from __future__ import annotations

import json
import re
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
CATALOG = REPO_ROOT / "src/main/java/io/floci/aws/core/common/ResolvedServiceCatalog.java"
REFERENCE_NAMESPACES = REPO_ROOT / "src/main/resources/aws/iam-service-namespaces.json"

# A `descriptor(` call: not the method's own declaration, `ServiceDescriptor descriptor(`.
DESCRIPTOR_CALL_RE = re.compile(r"(?<!ServiceDescriptor )\bdescriptor\(")
# A `Set.of(...)` argument holding no call of its own.
SET_OF_RE = re.compile(r"\bSet\.of\(([^()]*)\)")
STRING_RE = re.compile(r'"([^"\\]*)"')


def descriptor_sets(java_source: str) -> list[tuple[str, list[str]]]:
    """Each `descriptor(...)` call in `java_source`, in source order, with what its `Set.of(...)` arguments hold."""
    starts = [match.end() for match in DESCRIPTOR_CALL_RE.finditer(java_source)]
    calls = [java_source[start:end] for start, end in zip(starts, [*starts[1:], len(java_source)])]
    return [(call, SET_OF_RE.findall(call)) for call in calls]


def credential_scopes(java_source: str) -> list[set[str]]:
    """The credential scopes of each `descriptor(...)` call in `java_source`, in source order. A call whose scopes are
    not a `Set.of` of string literals fails rather than being read as serving none."""
    found = []
    for call, sets in descriptor_sets(java_source):
        if len(sets) < 2:
            raise ValueError(f"the descriptor at {call[:60]!r} gives no credential scopes as a Set.of after its "
                             f"target prefixes")
        literals = STRING_RE.findall(sets[1])
        rest = STRING_RE.sub("", sets[1]).replace(",", "").strip()
        if rest:
            raise ValueError(f"the descriptor at {call[:60]!r} gives credential scopes that are not string literals: "
                             f"{sets[1]!r}")
        found.append(set(literals))
    if not found:
        raise ValueError("the service catalog has no descriptor(...) call")
    return found


def rpc_v2_services(java_source: str) -> set[str]:
    """The names `ServiceCatalog` routes a Smithy RPC v2 request by: the set after the credential scopes, and the target
    prefixes without their dot."""
    names: set[str] = set()
    for _, sets in descriptor_sets(java_source):
        names.update(prefix.removesuffix(".") for prefix in STRING_RE.findall(sets[0]))
        names.update(STRING_RE.findall(sets[2]) if len(sets) > 2 else ())
    return names


def reference_namespaces(path: Path = REFERENCE_NAMESPACES) -> tuple[str, ...]:
    """Every namespace the Service Reference has, served by Floci or not, from its vendored index."""
    return tuple(json.loads(path.read_text(encoding="utf-8"))["serviceNamespaces"])
