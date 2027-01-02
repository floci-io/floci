"""Shared generator for the vendored request shapes a service's request check reads.

`regen_dynamodb_shapes.py`, `regen_sesv2_shapes.py`, `regen_apigateway_shapes.py`,
`regen_ecs_shapes.py`, `regen_eks_shapes.py`, `regen_codebuild_shapes.py`, `regen_ssm_shapes.py`,
`regen_secretsmanager_shapes.py`, `regen_memorydb_shapes.py`, `regen_organizations_shapes.py` and
`regen_events_shapes.py` each name a botocore model and an output file and hand the rest to `main()`. The output keeps
only what `RequestShapeModel` reads: the input shape of every operation, reduced to the members carried in the JSON
body, and for every shape reachable from one, its type and the shapes of its members, list elements or map values.
`regen_emr_serverless_shapes.py` keeps every operation's output shape too, with `outputs=True`.
`regen_dynamodb_shapes.py` keeps the members each structure requires too, with `required=True`.
`regen_iam_cloudtrail_shapes.py` keeps what a CloudTrail record reads of every call: each operation's
result shape and the element it is wrapped in with `results=True`, the shapes the model marks
`sensitive` with `sensitive=True`, and the shape each modeled error code is answered by with
`errors=True`, holding every shape it keeps to what the record can read through `check`, which
`record_check` builds for any service's CloudTrail shapes; `regen_sts_cloudtrail_shapes.py` keeps the
same for STS but its errors.
A generator that names its operations instead switches `main()` to `build_constraints()`, as
`regen_iam_shapes.py`, `regen_sts_shapes.py`, `regen_ecr_shapes.py`, `regen_resource_groups_shapes.py`,
`regen_logs_delivery_shapes.py` and `regen_wafv2_shapes.py` do, and so does one passing `constraints=True` for every operation with an input.
A generator adds a reading of its own model beside the shapes with `extend`, as `regen_kms_shapes.py` adds the key
members KMS refuses an alias in.

Members bound to the URI, the query string or a header are left out: they never reach the body.
A model without such members, as DynamoDB's, comes out whole.
"""
from __future__ import annotations

import argparse
import json
import sys
from collections.abc import Callable, Iterable
from pathlib import Path

from regen_partitions import load_model as load_json_model
from regen_partitions import resolve_botocore_data, service_model, strip_source

REPO_ROOT = Path(__file__).resolve().parents[2]


def load_model(data: Path, model: Path) -> dict:
    """The `service-2.json` in the botocore version directory `model`, plain or gzipped."""
    source = service_model(data / model)
    if source is None:
        raise SystemExit(f"error: no service model found in {data / model}")
    return load_json_model(source)


def input_members(model: dict):
    """Each member of each operation's input, as (operation, member, member spec), operations in name order."""
    shapes = model["shapes"]
    for name, operation in sorted(model["operations"].items()):
        if "input" not in operation:
            continue
        for member, spec in shapes[operation["input"]["shape"]].get("members", {}).items():
            yield name, member, spec


def errors_from(model: dict) -> dict[str, str]:
    """Every error the model declares, from the code the service answers it with to its shape's name."""
    found: dict[str, str] = {}
    for name, shape in model["shapes"].items():
        if not shape.get("exception"):
            continue
        code = shape.get("error", {}).get("code", name)
        if code in found:
            raise ValueError(f"{found[code]} and {name} both answer {code}")
        found[code] = name
    return dict(sorted(found.items()))


# The shape types a CloudTrail record reads (`CloudTrailShapes`). Any other is one it would pass over
# or misread, so a generator checking with `record_check` stops rather than vendoring it.
RECORD_TYPES = {"structure", "list", "map", "string", "integer", "long", "boolean", "timestamp", "blob",
                "double", "float"}


def record_check(member_traits: set[str]) -> Callable[[str, dict], None]:
    """A `check` for the shapes a CloudTrail record reads: it raises for a type the record does not
    read, or for a member trait outside `member_traits`, such as a `locationName` that would rename
    the member on the wire, since the record would misname that member."""

    def readable(name: str, shape: dict) -> None:
        if shape["type"] not in RECORD_TYPES:
            raise ValueError(f"{name} is a {shape['type']}, which the record does not read")
        for member, spec in shape.get("members", {}).items():
            extra = set(spec) - member_traits
            if extra:
                raise ValueError(f"{name}.{member} carries {sorted(extra)}, which the record does not read")

    return readable


def referred(shape: dict, keys: bool = False) -> list[str]:
    """The shapes `shape` names: those of its members, of its elements, or of its values and, with `keys`, its keys."""
    if shape["type"] == "structure":
        return [spec["shape"] for spec in shape.get("members", {}).values()]
    if shape["type"] == "list":
        return [shape["member"]["shape"]]
    if shape["type"] == "map":
        return [shape[side]["shape"] for side in (("key", "value") if keys else ("value",))]
    return []


def reached(roots: Iterable[str], follow: Callable[[str], Iterable[str]]) -> list[str]:
    """`roots` and every shape one leads to, each named once. `follow` gives the shapes a shape leads to."""
    seen: dict[str, None] = {}
    pending = list(roots)
    while pending:
        name = pending.pop()
        if name not in seen:
            seen[name] = None
            pending.extend(follow(name))
    return list(seen)


def reachable(model: dict, operations: Iterable[str]) -> list[str]:
    """The names of the shapes the inputs of `operations` reach, sorted."""
    return sorted(reached((model["operations"][name]["input"]["shape"] for name in operations),
                          lambda name: referred(model["shapes"][name], keys=True)))


def build(model: dict, provenance: str, generator: str, outputs: bool = False, required: bool = False,
          results: bool = False, sensitive: bool = False, errors: bool = False,
          check: Callable[[str, dict], None] | None = None) -> dict:
    """The input shape of every operation and every shape reachable from one, reduced to its type and
    the shapes of its members, list elements or map values.

    `outputs` keeps each operation's output shape too. `results` does as well, and names it with the
    element its result is wrapped in, under `results`. `required` keeps the members each structure
    requires, `sensitive` marks the shapes the model marks `sensitive`, and `errors` adds the shape
    each modeled error code is answered by. `check` sees every shape kept, by name and as the model
    declares it, and raises for one the file's reader cannot read."""
    shapes = model["shapes"]
    operations = {}
    wrapped = {}
    roots: list[str] = []
    for name, operation in sorted(model["operations"].items()):
        if "input" in operation:
            operations[name] = operation["input"]["shape"]
            roots.append(operation["input"]["shape"])
        if (outputs or results) and "output" in operation:
            roots.append(operation["output"]["shape"])
        if results and "output" in operation:
            wrapped[name] = {"shape": operation["output"]["shape"],
                             "resultWrapper": operation["output"].get("resultWrapper")}

    def members(name: str) -> dict[str, str]:
        return {member: spec["shape"] for member, spec in shapes[name].get("members", {}).items()
                if not (name in roots and "location" in spec)}

    def follow(name: str) -> Iterable[str]:
        led = members(name).values() if shapes[name]["type"] == "structure" else referred(shapes[name])
        for child in led:
            if child in roots and len(members(child)) != len(shapes[child].get("members", {})):
                raise ValueError(f"{name} holds {child}, whose members outside the body are left out")
        return led

    def entry(name: str) -> dict:
        shape = shapes[name]
        if check is not None:
            check(name, shape)
        kind = shape["type"]
        kept: dict = {"type": kind}
        if sensitive and shape.get("sensitive"):
            kept["sensitive"] = True
        if kind == "structure":
            if required and "required" in shape:
                kept["required"] = [member for member in shape["required"] if member in members(name)]
            kept["members"] = members(name)
        elif kind == "list":
            kept["member"] = shape["member"]["shape"]
        elif kind == "map":
            kept["value"] = shape["value"]["shape"]
        return kept

    kept = {name: entry(name) for name in reached(roots, follow)}

    document = {
        "_source": {
            "generator": generator,
            "botocore": provenance,
        },
        "operations": operations,
    }
    if results:
        document["results"] = wrapped
    document["shapes"] = dict(sorted(kept.items()))
    if errors:
        document["errors"] = errors_from(model)
    return document


def query_members(model: dict, operations: tuple[str, ...]) -> dict[str, list[str]]:
    """The members each of `operations` carries in the query string, by operation, for those that carry any.

    A member is named there as it is in the input, which is how a reader of the file looks one up, so a model
    sending one under another name fails the generation."""
    found: dict[str, list[str]] = {}
    for name in operations:
        members = model["shapes"][model["operations"][name]["input"]["shape"]].get("members", {})
        located = []
        for member, spec in members.items():
            if spec.get("location") != "querystring":
                continue
            if spec.get("locationName", member) != member:
                raise ValueError(f"{name} sends {member} in the query string as {spec['locationName']}")
            located.append(member)
        if located:
            found[name] = located
    return found


def build_constraints(model: dict, operations: tuple[str, ...], provenance: str, generator: str,
                      sensitive: bool = False, query: bool = False, union: bool = False) -> dict:
    """The input shapes of `operations` with the constraints `RequestConstraintCheck` reads: for every
    shape reachable from one, its type, required members, min, max, pattern, the pattern a violation
    quotes where that is not the one matched on, and enum, and the shapes of its members, list
    elements or map keys and values. `sensitive` marks the shapes the model marks `sensitive`, and
    `union` the structures it marks `union`, of which a request sets exactly one member.
    Unlike `build`, it keeps members bound to
    the URI, query string or headers, so it suits the JSON protocols, whose members all travel in
    the body. `query` names, under `query`, the members each operation carries in the query string
    (`query_members`), for a service that also answers the REST protocol its model gives."""
    shapes = model["shapes"]

    def entry(name: str) -> dict:
        shape = shapes[name]
        kept = {k: shape[k] for k in ("type", "required", "min", "max", "pattern", "quotedPattern", "enum")
                if k in shape}
        if sensitive and shape.get("sensitive"):
            kept["sensitive"] = True
        if union and shape.get("union"):
            kept["union"] = True
        if shape["type"] == "structure":
            kept["members"] = {k: v["shape"] for k, v in shape.get("members", {}).items()}
        elif shape["type"] == "list":
            kept["member"] = shape["member"]["shape"]
        elif shape["type"] == "map":
            for side in ("key", "value"):
                kept[side] = shape[side]["shape"]
        return kept

    inputs = {name: model["operations"][name]["input"]["shape"] for name in operations}
    kept = {name: entry(name) for name in reached(inputs.values(), lambda name: referred(shapes[name], keys=True))}
    document = {"_source": {"generator": generator, "botocore": provenance}, "operations": inputs}
    if query:
        document["query"] = query_members(model, operations)
    document["shapes"] = dict(sorted(kept.items()))
    return document


def output_bounds(model: dict, document: dict) -> None:
    """Adds `outputBounds` to `document`: by operation, each top-level member of its output whose shape declares a
    least or a greatest value or length, with those bounds, for a service that holds what it answers to them."""
    found: dict[str, dict[str, dict[str, int]]] = {}
    for name, operation in sorted(model["operations"].items()):
        if "output" not in operation:
            continue
        for member, spec in sorted(model["shapes"][operation["output"]["shape"]].get("members", {}).items()):
            bounds = {trait: model["shapes"][spec["shape"]][trait] for trait in ("min", "max")
                      if trait in model["shapes"][spec["shape"]]}
            if bounds:
                found.setdefault(name, {})[member] = bounds
    document["outputBounds"] = found


# The partition the model writes in its ARN patterns, and the one the service writes in
# every partition it serves.
COMMERCIAL = "arn:aws:"
EVERY_PARTITION = "arn:aws[a-z0-9-]*:"
# MWAA's model takes one further part, which fits `aws-cn` and not `aws-us-gov`.
ONE_PART_PARTITION = "arn:aws(-[a-z]+)?:"

# The region the model writes in its ARN patterns and on `Region`, which fits the commercial
# partition's two-part prefix alone, and the one that fits every published region: `us-gov-west-1`
# has a further part and `eusc-de-east-1` a longer prefix.
COMMERCIAL_REGION = "[a-z]{2}-[a-z]{1,16}-[0-9]+"
EVERY_REGION = "[a-z]{2,4}(-[a-z]{1,16})+-[0-9]+"
# The same region as MWAA's model writes it.
SHORT_COMMERCIAL_REGION = r"[a-z]{2}-[a-z]+-\d:"


def widen_partition_and_region(model: dict) -> dict:
    """The model's patterns, with the partition and the region they name widened to every partition's.

    The model writes the commercial partition and regions of its shape, as the service's own model
    need not name the others, but the service mints and takes the ARN of the partition and the
    region a key is in, so the check must not refuse the ARN of a key outside the commercial one.
    """
    for shape in model["shapes"].values():
        pattern = shape.get("pattern")
        if pattern:
            for narrow, every in ((COMMERCIAL, EVERY_PARTITION), (ONE_PART_PARTITION, EVERY_PARTITION),
                                  (COMMERCIAL_REGION, EVERY_REGION), (SHORT_COMMERCIAL_REGION, EVERY_REGION + ":")):
                pattern = pattern.replace(narrow, every)
            shape["pattern"] = pattern
    return model


def name_members_as_sent(model: dict) -> dict:
    """The model, with every structure member under the `locationName` it is sent by. It suits a REST JSON model whose
    members have names of their own, such as `AppId` for the `appId` of the path and the body."""
    for shape in model["shapes"].values():
        if shape["type"] != "structure":
            continue
        members = shape.get("members", {})
        sent = {member: spec.get("locationName", member) for member, spec in members.items()}
        if len(set(sent.values())) != len(sent):
            raise ValueError(f"two members are sent by one name: {sent}")
        shape["members"] = {sent[member]: spec for member, spec in members.items()}
        if "required" in shape:
            shape["required"] = [sent[member] for member in shape["required"]]
    return model


def order_enum_values(model: dict, order: dict[str, list[str]], names: Iterable[str]) -> None:
    """Puts the values of each enum among the shapes `names` in the `order` AWS lists them in. An enum with no order,
    or whose values the model changed, stops the generator."""
    for name in names:
        shape = model["shapes"][name]
        if "enum" not in shape:
            continue
        if name not in order:
            raise SystemExit(f"error: no measured order for the values of {name}: {shape['enum']}")
        if sorted(order[name]) != sorted(shape["enum"]):
            raise SystemExit(f"error: the model's values of {name} are {shape['enum']}, not the measured {order[name]}")
        shape["enum"] = list(order[name])


def java_hash(text: str) -> int:
    """`String.hashCode` of `text`, as an unsigned 32-bit integer."""
    value = 0
    data = text.encode("utf-16-be")
    for index in range(0, len(data), 2):
        value = (value * 31 + int.from_bytes(data[index:index + 2], "big")) & 0xFFFFFFFF
    return value


def table_size(count: int) -> int:
    """The bucket count of a default `java.util.HashMap` holding `count` entries."""
    size = 16
    while count > size * 3 // 4:
        size *= 2
    return size


def hash_order(members: list[str], first: Iterable[str] = ()) -> list[str]:
    """`members` in the iteration order of a `java.util.HashMap` keyed by each name with a lower-case
    first letter. Names that share a bucket come in alphabetical order, one of `first` before the others."""
    size = table_size(len(members))

    def bucket(member: str) -> int:
        code = java_hash(member[0].lower() + member[1:])
        return (code ^ (code >> 16)) & (size - 1)

    return sorted(members, key=lambda member: (bucket(member), member not in first, member[0].lower() + member[1:]))


def order_members_as_hash_map(model: dict, measured: dict[str, list[str]] | None = None,
                              first: Iterable[str] = ()) -> None:
    """Puts every structure's members in `hash_order`, the order a service that keeps its checks in a `HashMap`
    answers in, or in the `measured` order of a structure that does not follow it."""
    for name, shape in model["shapes"].items():
        if shape["type"] != "structure" or not shape.get("members"):
            continue
        members = shape["members"]
        order = (measured or {}).get(name) or hash_order(list(members), first)
        if sorted(order) != sorted(members):
            raise SystemExit(f"error: the measured members of {name} are {order}, the model's are {list(members)}")
        shape["members"] = {member: members[member] for member in order}


def drop_blob_and_timestamp_members(model: dict) -> dict:
    """The model, with every structure member whose shape is a blob or a timestamp dropped.

    `RequestConstraintCheck` parses neither wire type, so a present value is left to the service's
    handler. The structure still lists a dropped member as required, so a request without it is refused.
    """
    return drop_members_of_types(model, {"blob", "timestamp"})


def drop_timestamp_members(model: dict) -> dict:
    """The model, with every structure member whose shape is a timestamp dropped and blobs kept.

    `RequestConstraintCheck` checks that a blob is a binary value and nothing more.
    """
    return drop_members_of_types(model, {"timestamp"})


def drop_members_of_types(model: dict, types: set[str]) -> dict:
    for shape in model["shapes"].values():
        if shape["type"] != "structure":
            continue
        for member, spec in list(shape.get("members", {}).items()):
            if model["shapes"][spec["shape"]]["type"] in types:
                del shape["members"][member]
    return model


def render(doc: dict) -> str:
    return json.dumps(doc, indent=2, sort_keys=False) + "\n"


def generator_name(script: str) -> str:
    """The script's path from the repository root, as the vendored file's `_source` records it, or
    its file name when it runs from outside the repository."""
    path = Path(script).resolve()
    return path.relative_to(REPO_ROOT).as_posix() if path.is_relative_to(REPO_ROOT) else path.name


def body_members(operations: tuple[str, ...]) -> Callable[[dict], dict]:
    """A `prepare` for `main` that keeps only the JSON body members of `operations`' inputs: URI, query
    and header members are transport inputs, outside the body a handler checks."""
    def prepare(model: dict) -> dict:
        for operation in operations:
            shape = model["shapes"][model["operations"][operation]["input"]["shape"]]
            shape["members"] = {name: member for name, member in shape["members"].items()
                                if "location" not in member}
            shape["required"] = [name for name in shape.get("required", []) if name in shape["members"]]
        return model
    return prepare


def only_member(operation: str, member: str) -> Callable[[dict], dict]:
    """A `prepare` for `main` that keeps only `member` of `operation`'s input, and requires none: for a
    service whose handler checks that member against the model and the rest of the request itself."""
    def prepare(model: dict) -> dict:
        shape = model["shapes"][model["operations"][operation]["input"]["shape"]]
        shape["members"] = {member: shape["members"][member]}
        shape["required"] = []
        return model
    return prepare


def main(argv: list[str] | None, *, script: str, model: Path, output: Path,
         description: str | None = None,
         outputs: bool = False, required: bool = False, operations: tuple[str, ...] | None = None,
         constraints: bool = False,
         prepare: Callable[[dict], dict] | None = None,
         results: bool = False, sensitive: bool = False, errors: bool = False,
         check: Callable[[str, dict], None] | None = None, query: bool = False,
         extend: Callable[[dict, dict], None] | None = None, union: bool = False, examples: bool = False) -> int:
    """Drives one generator: parse the flags, read the model, write or check the vendored file.

    `operations` picks the constraints flavour, keeping those operations' declared constraints
    through `build_constraints` where the default keeps every operation's member types through
    `build`. The two vendor different things and are driven the same way, which is why the
    Query-protocol generators share this too rather than each repeating the flags and the
    staleness check.

    `constraints=True` keeps constraints for every operation with an input, without maintaining
    a separate operation list.

    `prepare` is the one thing a generator may do to the model before any of that, for an operation
    it vendors in part: IAM reduces a paged request to its paging members, the rest of it keeping
    the reading it has today.

    `results`, `errors` and `check` are `build`'s, for a generator that keeps every
    operation's member types. `sensitive` is `build`'s and `build_constraints`'s, `query` and `union` are
    `build_constraints`'s. `extend` sees the model and the document built from it, and adds the
    generator's own reading of the model to the document before it is written or checked. `examples` gives that
    model the requests and responses of botocore's `examples-1.json` beside it, by operation, as `examples`."""
    parser = argparse.ArgumentParser(description=description, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="exit 1 when the vendored file differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=output, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    data, provenance = resolve_botocore_data(args.botocore_data)
    loaded = load_model(data, model)
    if examples:
        source = service_model(data / model, "examples-1.json")
        if source is None:
            raise SystemExit(f"error: no examples-1.json found in {data / model}")
        loaded = {**loaded, "examples": load_json_model(source)["examples"]}
    if prepare is not None:
        loaded = prepare(loaded)
    if constraints and operations is None:
        operations = tuple(name for name, operation in sorted(loaded["operations"].items()) if "input" in operation)
    generator = generator_name(script)
    document = (build_constraints(loaded, operations, provenance, generator, sensitive=sensitive, query=query,
                                  union=union)
                if operations is not None
                else build(loaded, provenance, generator, outputs, required,
                           results=results, sensitive=sensitive, errors=errors, check=check))
    if extend is not None:
        extend(loaded, document)
    fresh = render(document)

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
