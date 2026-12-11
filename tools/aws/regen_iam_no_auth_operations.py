#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-no-auth-operations.json from botocore's models.

Under IAM enforcement, `IamEnforcementFilter` refuses an unsigned request on a JSON, CBOR or Query
endpoint, as an unauthenticated call on a management API, unless AWS itself serves its operation
without credentials: signing up or in to a Cognito user pool, and `AssumeRoleWithWebIdentity`, happen
before the caller holds any. botocore marks such an operation `authtype: none`, Smithy's `noAuth`
(`auth: ["smithy.api#noAuth"]`), and this file keeps every operation of every model so marked, by what
an unsigned request names it with:

- `targets`: for a model whose requests name their operation in `X-Amz-Target` (`json`), the model's
  target prefix and its operations. The prefix is what the request carries, so `GetUser` is served
  unsigned under `AWSCognitoIdentityProviderService` and signed everywhere else, and no other model's
  operation of the same name is opened: SSO Admin's JSON target is `SWBExternalService`, and the `sso`
  portal client serving unsigned `ListAccounts` is a REST one.
- `query`: for a model whose requests name it in the `Action` form parameter (`query`), the operations
  alone, since an unsigned Query request has no credential scope to name its service. The generation
  fails when another model whose requests name their operation that way (`query`, `ec2`) has an
  operation of the same name that it signs, as the name would no longer say which one a request is.
- `rest`: for a REST model (`rest-json`, `rest-xml`), its operations, by botocore client. The filter
  refuses an unsigned request whose vendored route (`rest-routes.json`) is an operation of a model's, the
  client its route names, unless it is one of these: the SSO portal's `ListAccounts` is served unsigned,
  its own bearer token in a header of its own.
- `bearer`: for a REST model, the operations AWS also serves to a request authenticated by a bearer token in
  its `Authorization` header, by botocore client: those whose `auth`, or their model's when they give none,
  names Smithy's `httpBearerAuth`, as a Bedrock API key is sent, and every operation of a model signed
  `bearer`. The filter leaves a `Bearer` header on such a request alone, and refuses one on any other route a
  model's operation takes, as a header that does not start with an algorithm name.

A model serving an unsigned operation over another protocol (`ec2`, `smithy-rpc-v2-cbor`) fails the
generation, since the filter would refuse every unsigned request for it, and so does a model taking a bearer
token over a protocol other than REST, since the filter refuses a JSON or Query request carrying one.

The models are botocore's `<model>/<apiVersion>/service-2.json` (Apache-2.0,
https://github.com/boto/botocore), every API version botocore ships of each, an older one's operations being
what an SDK built on it still sends, located, in order, at
`--botocore-data`, the `local/aws/botocore` checkout, then the installed `botocore` package, which
`requirements.txt` pins so CI regenerates the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_no_auth_operations.py            # rewrite the vendored file in place
    python3 tools/aws/regen_iam_no_auth_operations.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from regen_partitions import latest_version, resolve_botocore_data, strip_source
from regen_query_services import client_of, versioned_models

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-no-auth-operations.json"

TARGET_PROTOCOLS = {"json"}
QUERY_PROTOCOLS = {"query"}
REST_PROTOCOLS = {"rest-json", "rest-xml"}
# The protocols whose requests name their operation in the `Action` form parameter.
ACTION_PROTOCOLS = {"query", "ec2"}


def served_unsigned(operation: dict) -> bool:
    """Whether botocore marks the operation as served without credentials: `authtype: none`, Smithy's `noAuth`
    alone."""
    return operation.get("authtype") == "none" or operation.get("auth") == ["smithy.api#noAuth"]


def takes_bearer(model: dict, operation: dict) -> bool:
    """Whether AWS serves the operation to a request carrying a bearer token: its `auth`, or its model's when it gives
    none, names Smithy's `httpBearerAuth`, or the model is signed `bearer`."""
    metadata = model["metadata"]
    auth = operation.get("auth") or metadata.get("auth") or []
    return ("smithy.api#httpBearerAuth" in auth or operation.get("authtype") == "bearer"
            or metadata.get("signatureVersion") == "bearer")


def protocols(model: dict) -> list[str]:
    metadata = model["metadata"]
    return list(metadata.get("protocols") or [metadata["protocol"]])


def build(models: dict[str, dict], provenance: str) -> dict:
    """The vendored document from every model, by its botocore client name, or `<client>@<apiVersion>` for an older API
    version of the client's (`versioned_models`)."""
    targets: dict[str, list[str]] = {}
    query: dict[str, str] = {}
    rest: dict[str, list[str]] = {}
    bearer: dict[str, list[str]] = {}
    # Each table names an operation by its client and name alone, whatever API version a request declares, so every
    # version of a client must serve the operation alike.
    for client in sorted(models):
        for name, operation in sorted(models[client]["operations"].items()):
            unsigned_elsewhere = sorted(other for other in models if client_of(other) == client_of(client)
                                        and served_unsigned(models[other]["operations"].get(name, {})))
            if unsigned_elsewhere and not served_unsigned(operation):
                raise ValueError(f"{', '.join(unsigned_elsewhere)} serves {name} unsigned and {client} signs it, which "
                                 f"a request naming the operation alone cannot be told apart by")
            bearer_elsewhere = sorted(other for other in models if client_of(other) == client_of(client)
                                      and name in models[other]["operations"]
                                      and takes_bearer(models[other], models[other]["operations"][name]))
            if bearer_elsewhere and not takes_bearer(models[client], operation):
                raise ValueError(f"{', '.join(bearer_elsewhere)} takes a bearer token for {name} and {client} does "
                                 f"not, which a request naming the operation alone cannot be told apart by")
    for client in sorted(models):
        model = models[client]
        spoken = protocols(model)
        bearer_taken = sorted(name for name, operation in model["operations"].items() if takes_bearer(model, operation))
        if bearer_taken and not REST_PROTOCOLS & set(spoken):
            raise ValueError(f"{client} takes a bearer token for {', '.join(bearer_taken)} over {', '.join(spoken)}, "
                             f"which IamEnforcementFilter refuses a request carrying one of")
        if bearer_taken:
            bearer[client_of(client)] = sorted(set(bearer.get(client_of(client), [])) | set(bearer_taken))
        unsigned = sorted(name for name, operation in model["operations"].items() if served_unsigned(operation))
        if not unsigned:
            continue
        unread = sorted(set(spoken) - TARGET_PROTOCOLS - QUERY_PROTOCOLS - REST_PROTOCOLS)
        if unread:
            raise ValueError(f"{client} serves {', '.join(unsigned)} unsigned over {', '.join(unread)}, which "
                             f"IamEnforcementFilter does not match an unsigned request of")
        if TARGET_PROTOCOLS & set(spoken):
            prefix = model["metadata"].get("targetPrefix")
            if not prefix:
                raise ValueError(f"{client} names no target prefix for its JSON requests")
            targets[prefix] = sorted(set(targets.get(prefix, [])) | set(unsigned))
        if QUERY_PROTOCOLS & set(spoken):
            query.update({name: client_of(client) for name in unsigned})
        if REST_PROTOCOLS & set(spoken):
            rest[client_of(client)] = sorted(set(rest.get(client_of(client), [])) | set(unsigned))
    for client in sorted(models):
        model = models[client]
        if not ACTION_PROTOCOLS & set(protocols(model)):
            continue
        for name in sorted(set(query) & set(model["operations"])):
            if query[name] != client_of(client) and not served_unsigned(model["operations"][name]):
                raise ValueError(f"{query[name]} serves {name} unsigned, and {client} signs an operation of the same "
                                 f"name, which an unsigned Query request cannot be told from")
    return {
        "_source": {
            "generator": "tools/aws/regen_iam_no_auth_operations.py",
            "botocore": provenance,
        },
        "targets": dict(sorted(targets.items())),
        "query": sorted(query),
        "rest": dict(sorted(rest.items())),
        "bearer": dict(sorted(bearer.items())),
    }


def load_models(data: Path) -> dict[str, dict]:
    """Every API version of every model botocore holds (`versioned_models`): its latest by its client name, each older
    one under `<client>@<apiVersion>`."""
    return {key: model for directory in sorted(path for path in data.iterdir() if path.is_dir())
            if latest_version(directory) is not None
            for key, model in versioned_models(data, directory.name).items()}


def render(doc: dict) -> str:
    return json.dumps(doc, indent=2, sort_keys=False) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true",
                        help="exit 1 when the vendored file differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    data, provenance = resolve_botocore_data(args.botocore_data)
    fresh = render(build(load_models(data), provenance))

    if args.check:
        current = args.output.read_text(encoding="utf-8") if args.output.exists() else ""
        if strip_source(current) != strip_source(fresh):
            print(f"{args.output} is stale (generated from {provenance}).", file=sys.stderr)
            return 1
        return 0

    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} from {provenance}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
