"""The IAM namespaces Floci serves, read from its service catalog rather than listed by hand.

Each `descriptor(...)` call in `ResolvedServiceCatalog` names the credential scopes the service's requests are signed
with (its `credentialScopes` argument, the second `Set.of(...)` of the call, after its target prefixes). Each scope is
read as the namespace the vendored `scopeNamespaces` of iam-authorized-actions.json authorizes it under, as
`ResolvedServiceCatalog.canonicalCredentialScope` reads it at run time (`IamAuthorizedActions.namespaceOf`):
CloudWatch's `monitoring` as `cloudwatch`, the IoT data plane's `iotdata` as `iot`.

A client of a served scope may sign an operation of its own for another service, whose endpoint serves it
(rest-routes.json's `signedElsewhere`, from botocore's endpoint rules: S3's WriteGetObjectResponse, signed for
`s3-object-lambda`). Each such name is read as well, as its scope is, so the operations a served client makes through
that service are read too, served or not.

The IAM tables that read the namespaces Floci serves (tag-on-create, passed roles) read these, so a service
Floci adds is read as soon as the tables are regenerated, and their `--check` fails until they are. The request
resources table reads every namespace AWS has instead (`reference_namespaces`).
"""
from __future__ import annotations

import json
import re
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
CATALOG = REPO_ROOT / "src/main/java/io/floci/aws/core/common/ResolvedServiceCatalog.java"
AUTHORIZED_ACTIONS = REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json"
REST_ROUTES = REPO_ROOT / "src/main/resources/aws/rest-routes.json"
REFERENCE_NAMESPACES = REPO_ROOT / "src/main/resources/aws/iam-service-namespaces.json"

# A `descriptor(` call: not the method's own declaration, `ServiceDescriptor descriptor(`.
DESCRIPTOR_CALL_RE = re.compile(r"(?<!ServiceDescriptor )\bdescriptor\(")
# A `Set.of(...)` argument holding no call of its own.
SET_OF_RE = re.compile(r"\bSet\.of\(([^()]*)\)")
STRING_RE = re.compile(r'"([^"\\]*)"')


def credential_scopes(java_source: str) -> list[set[str]]:
    """The credential scopes of each `descriptor(...)` call in `java_source`, in source order. A call whose scopes are
    not a `Set.of` of string literals fails rather than being read as serving none."""
    starts = [match.end() for match in DESCRIPTOR_CALL_RE.finditer(java_source)]
    found = []
    for index, start in enumerate(starts):
        call = java_source[start:starts[index + 1] if index + 1 < len(starts) else len(java_source)]
        sets = SET_OF_RE.findall(call)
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


def served_namespaces(catalog: Path = CATALOG, authorized: Path = AUTHORIZED_ACTIONS,
                      routes: Path = REST_ROUTES) -> tuple[str, ...]:
    """The namespaces Floci serves, sorted: every descriptor's credential scopes, and each name a client of one signs
    an operation of its own for (`signedElsewhere`), each as the namespace the vendored `scopeNamespaces` authorizes it
    under, or as itself."""
    scopes = json.loads(authorized.read_text(encoding="utf-8")).get("scopeNamespaces") or {}
    served = {scope for named in credential_scopes(catalog.read_text(encoding="utf-8")) for scope in named}
    models = json.loads(routes.read_text(encoding="utf-8"))["models"].values()
    served |= {name for model in models if model.get("credentialScope") in served
               for name in (model.get("signedElsewhere") or {}).values()}
    return tuple(sorted({scopes.get(scope, scope) for scope in served}))


def reference_namespaces(path: Path = REFERENCE_NAMESPACES) -> tuple[str, ...]:
    """Every namespace the Service Reference has, served by Floci or not, from its vendored index."""
    return tuple(json.loads(path.read_text(encoding="utf-8"))["serviceNamespaces"])
