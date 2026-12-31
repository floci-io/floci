#!/usr/bin/env python3
"""Regenerate CloudFormation replacement and primary identifier metadata from the published resource schemas.

`CfnCreateOnlyProperties` answers, for a change set, whether editing a property replaces the resource.
For a resource type with an entry the answer is the type's `createOnlyProperties` in the CloudFormation
registry, so the file states, for every resource type in `supported-resource-types.tsv`, that list with
the `/properties/` prefix stripped:

    { "<resource type>": ["<property or nested path such as HealthCheckConfig/Type>", ...] }

Types are sorted, each list keeps the order the schema gives it, and an empty list means the schema has
no create-only property (the class treats an empty entry as authoritative, not as a missing one). A type
with no schema in the archive has no entry and is declared in SCHEMALESS, which is the set
`regen_cfn_schema_surface.py` holds; any other inventory type without a schema fails the run by name.

`conditional-create-only-properties.json` keeps conditional pointers separately for provisioners
that implement their replacement semantics. Other conditional schema pointers do not automatically
force replacement in Floci.

`primary-identifiers.json` lists each type's non-empty `primaryIdentifier` in schema order,
excluding types whose identifier includes a member of `readOnlyProperties`.

`update-rules.json` holds what `CfnUpdateRules` judges a Cloud Control `UpdateResource` patch by, per type: the
whole `primaryIdentifier`, the `readOnlyProperties` and `writeOnlyProperties` pointers, the `required`
properties and, where the schema gives a property one JSON type, that type. An empty list is left out.

The schemas are the ones AWS publishes for us-east-1, the same `describe-type` returns:

    https://schema.cloudformation.us-east-1.amazonaws.com/CloudformationSchema.zip

The archive is live and keeps no older copy, so, as with `regen_cfn_property_types.py`, `--verify` is
online and exits 2 when the archive cannot be read.

Run from anywhere in the repo:
    python3 tools/aws/regen_cfn_create_only.py            # fetch and rewrite the vendored files
    python3 tools/aws/regen_cfn_create_only.py --verify   # check that the vendored files match AWS
    python3 tools/aws/regen_cfn_create_only.py --source-dir <dir of aws-<service>-<type>.json>
"""
from __future__ import annotations

import argparse
import http.client
import io
import json
import sys
import zipfile
from pathlib import Path

import vendored_sources
from regen_cfn_schema_surface import SCHEMALESS, file_name, inventory_types

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/cloudformation/create-only-properties.json"
CONDITIONAL_OUTPUT = REPO_ROOT / "src/main/resources/cloudformation/conditional-create-only-properties.json"
PRIMARY_OUTPUT = REPO_ROOT / "src/main/resources/cloudformation/primary-identifiers.json"
UPDATE_RULES_OUTPUT = REPO_ROOT / "src/main/resources/cloudformation/update-rules.json"
INVENTORY = REPO_ROOT / "src/test/resources/cloudformation/supported-resource-types.tsv"
ARCHIVE_URL = "https://schema.cloudformation.us-east-1.amazonaws.com/CloudformationSchema.zip"
FETCH_TIMEOUT_SECONDS = 60
POINTER_PREFIX = "/properties/"
DEFINITION_PREFIX = "#/definitions/"
# Conditional pointers require resource-specific replacement semantics, so only the types whose
# provisioner replaces on them are listed: None takes every conditional pointer of the type, a set
# only those paths. SES replaces a destination when its name changes; RDS replaces a DB cluster
# when its AvailabilityZones change, but not on its other conditional properties.
CONDITIONAL_REPLACEMENT_TYPES: dict[str, set[str] | None] = {
    "AWS::RDS::DBCluster": {"AvailabilityZones"},
    "AWS::SES::ConfigurationSetEventDestination": None,
}


def property_paths(schema: dict, key: str) -> list[str]:
    """The schema's property pointers without the `/properties/` prefix, in schema order."""
    pointers = schema.get(key, [])
    if not isinstance(pointers, list):
        raise ValueError(f"{key!r} is not a list")
    names = []
    for pointer in pointers:
        if not isinstance(pointer, str) or not pointer.startswith(POINTER_PREFIX) \
                or pointer == POINTER_PREFIX or pointer.endswith("/"):
            raise ValueError(f"expected a '{POINTER_PREFIX}<name>' pointer, found {pointer!r}")
        names.append(pointer[len(POINTER_PREFIX):])
    return names


def create_only(schema: dict) -> list[str]:
    return property_paths(schema, "createOnlyProperties")


def check_schema(resource_type: str, schema: object) -> None:
    """Refuse a schema that is not the one for `resource_type`, so a stub or renamed file cannot pass as empty."""
    if not isinstance(schema, dict):
        raise ValueError(f"the schema for {resource_type} is not an object")
    if schema.get("typeName") != resource_type:
        raise ValueError(f"the schema for {resource_type} has typeName {schema.get('typeName')!r}")
    if not isinstance(schema.get("properties"), dict):
        raise ValueError(f"the schema for {resource_type} has no 'properties' object")


def fetch_schemas(resource_types: list[str], source_dir: Path | None) -> tuple[dict[str, dict], str]:
    """The schema of every resource type that has one, and where they came from."""
    schemas: dict[str, dict] = {}
    if source_dir is not None:
        for resource_type in resource_types:
            path = source_dir / file_name(resource_type)
            if path.exists():
                schemas[resource_type] = json.loads(path.read_text(encoding="utf-8"))
        return schemas, f"--source-dir {source_dir}"
    archive = zipfile.ZipFile(io.BytesIO(vendored_sources.fetch_bytes(ARCHIVE_URL, timeout=FETCH_TIMEOUT_SECONDS)))
    names = set(archive.namelist())
    for resource_type in resource_types:
        if file_name(resource_type) in names:
            schemas[resource_type] = json.loads(archive.read(file_name(resource_type)).decode("utf-8"))
    return schemas, ARCHIVE_URL


def render(schemas: dict[str, dict]) -> str:
    document = {resource_type: create_only(schemas[resource_type]) for resource_type in sorted(schemas)}
    return json.dumps(document, indent=2) + "\n"


def conditional_paths(resource_type: str, schema: dict) -> list[str]:
    """The type's conditional pointers its provisioner replaces on, in schema order."""
    paths = property_paths(schema, "conditionalCreateOnlyProperties")
    selected = CONDITIONAL_REPLACEMENT_TYPES[resource_type]
    if selected is None:
        return paths
    missing = sorted(selected - set(paths))
    if missing:
        raise ValueError(f"{resource_type} has no conditional create-only {', '.join(missing)}")
    return [path for path in paths if path in selected]


def render_conditional(schemas: dict[str, dict]) -> str:
    document = {resource_type: conditional_paths(resource_type, schemas[resource_type])
                for resource_type in sorted(schemas) if resource_type in CONDITIONAL_REPLACEMENT_TYPES}
    return json.dumps(document, indent=2) + "\n"


def render_primary(schemas: dict[str, dict]) -> str:
    document = {}
    for resource_type, schema in sorted(schemas.items()):
        primary = property_paths(schema, "primaryIdentifier")
        if primary and set(primary).isdisjoint(property_paths(schema, "readOnlyProperties")):
            document[resource_type] = primary
    return json.dumps(document, indent=2) + "\n"


def property_type(schema: dict, declared: object) -> str | None:
    """The one JSON type the schema gives a property, through the definitions it refers to, or None."""
    seen = set()
    while isinstance(declared, dict) and "$ref" in declared:
        reference = declared["$ref"]
        if not isinstance(reference, str) or not reference.startswith(DEFINITION_PREFIX) or reference in seen:
            return None
        seen.add(reference)
        declared = schema.get("definitions", {}).get(reference[len(DEFINITION_PREFIX):])
    found = declared.get("type") if isinstance(declared, dict) else None
    return found if isinstance(found, str) else None


def update_rules(schema: dict) -> dict:
    required = schema.get("required", [])
    if not isinstance(required, list) or not all(isinstance(name, str) for name in required):
        raise ValueError("'required' is not a list of property names")
    types = {name: property_type(schema, declared) for name, declared in sorted(schema["properties"].items())}
    rules = {
        "primaryIdentifier": property_paths(schema, "primaryIdentifier"),
        "readOnly": property_paths(schema, "readOnlyProperties"),
        "writeOnly": property_paths(schema, "writeOnlyProperties"),
        "required": required,
        "types": {name: found for name, found in types.items() if found is not None},
    }
    return {name: rule for name, rule in rules.items() if rule}


def render_update_rules(schemas: dict[str, dict]) -> str:
    """One rule to a line, so that a schema change shows as the rule it changes."""
    entries = []
    for resource_type in sorted(schemas):
        rules = ",\n".join(f"    {json.dumps(name)}: {json.dumps(rule)}"
                           for name, rule in update_rules(schemas[resource_type]).items())
        entries.append(f"  {json.dumps(resource_type)}: {{\n{rules}\n  }}")
    return "{\n" + ",\n".join(entries) + "\n}\n"


def _shown(path: Path) -> Path:
    try:
        return path.resolve().relative_to(REPO_ROOT)
    except ValueError:
        return path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--verify", action="store_true", help="check the vendored files against AWS's schemas")
    parser.add_argument("--source-dir", type=Path, default=None,
                        help="read saved aws-<service>-<type>.json schemas instead of fetching the archive")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    parser.add_argument("--conditional-output", type=Path, default=None, help=argparse.SUPPRESS)
    parser.add_argument("--primary-output", type=Path, default=None, help=argparse.SUPPRESS)
    parser.add_argument("--update-rules-output", type=Path, default=None, help=argparse.SUPPRESS)
    parser.add_argument("--inventory", type=Path, default=INVENTORY, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    conditional_output = args.conditional_output or args.output.with_name(CONDITIONAL_OUTPUT.name)
    primary_output = args.primary_output or args.output.with_name(PRIMARY_OUTPUT.name)
    update_rules_output = args.update_rules_output or args.output.with_name(UPDATE_RULES_OUTPUT.name)

    resource_types = inventory_types(args.inventory)
    try:
        schemas, provenance = fetch_schemas(resource_types, args.source_dir)
    except (OSError, ValueError, zipfile.BadZipFile, http.client.HTTPException) as e:
        # The gate could not run, which CI has to tell apart from having found a difference.
        print(f"error: could not read the CloudFormation resource schemas ({e})", file=sys.stderr)
        return 2
    schemaless = [t for t in resource_types if t not in schemas]
    undeclared = [t for t in schemaless if t not in SCHEMALESS]
    if undeclared:
        shown = ", ".join(undeclared[:5]) + (f" and {len(undeclared) - 5} more" if len(undeclared) > 5 else "")
        print(f"error: no schema for {shown} in {provenance}; nothing was written or verified. "
              f"Fix the directory, or declare a type with no schema in SCHEMALESS.", file=sys.stderr)
        return 1
    try:
        for resource_type in sorted(schemas):
            check_schema(resource_type, schemas[resource_type])
        outputs = {args.output: render(schemas), conditional_output: render_conditional(schemas),
                   primary_output: render_primary(schemas), update_rules_output: render_update_rules(schemas)}
    except (AttributeError, TypeError, ValueError) as e:
        print(f"error: could not read the CloudFormation resource schemas ({e})", file=sys.stderr)
        return 2

    for path, document in outputs.items():
        if args.verify:
            if not path.exists() or path.read_text(encoding="utf-8") != document:
                print(f"error: {_shown(path)} no longer matches {provenance}; run "
                      f"'make cfn-create-only-sync' and commit the result.", file=sys.stderr)
                return 1
        else:
            path.write_text(document, encoding="utf-8")
    paths = ", ".join(str(_shown(path)) for path in outputs)
    action = "verified" if args.verify else "wrote"
    print(f"{action} {paths} ({len(schemas)} types, from {provenance}); "
          f"no schema: {', '.join(schemaless) if schemaless else 'none'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
