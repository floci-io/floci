#!/usr/bin/env python3
"""Generate and check the service-linked role table in src/main/resources/iam.

CreateServiceLinkedRole has to know three things per service principal that cannot be
derived from the principal: the role name AWS mints, whether the service takes a
CustomSuffix, and the AWS managed policies the new role starts with. Capitalising the
principal gets the name wrong for most of the services covered here, the API Reference
says only that "some services do not support the CustomSuffix parameter" without listing
them, and neither botocore nor the Service Reference says which policy a service's role
carries. The counts live in the generated table's own header, where this script keeps
them right; quoting them here only creates a second number to go stale.

Four sources:

  recording         tools/slr/recordings.json: the service-role tests of LocalStack's
                    AWS-validated IAM snapshot, copied unchanged by --fetch. These are
                    recorded create responses, so the role name is what AWS actually
                    returned, the test parameterisation says whether the suffix was
                    accepted, and the ListAttachedRolePolicies recorded after the create
                    names the policies AWS attached. Highest authority, and the only
                    source for the suffix and policies columns.
  policy-documents  src/main/resources/iam/managed-policy-documents.json, which is
                    vendored AWS data. Role ARNs there carry the principal and the role
                    name together. Names only: a policy document says nothing about
                    suffix support or about the policies a role starts with.
  docs              tools/slr/docs.json: what AWS's service-linked role pages state,
                    copied by tools/slr/fetch_slr_docs.py. A page states that a role
                    "trusts the following services to assume the role" and names the AWS
                    managed policy the role carries, and Application Auto Scaling's lists
                    its roles' ARNs. It names the role of a principal neither source above
                    names, and the policies of a row no recording covers. It is prose, so
                    a name can be cased other than AWS mints it: the page of
                    ec2-instance-connect writes AWSServiceRoleForEC2InstanceConnect, where
                    the recorded create returns AWSServiceRoleForEc2InstanceConnect.
  emulator          tools/slr/emulator.json: the role name AWS's emulator gives each
                    principal, every row of its table, copied by
                    tools/aws/fetch_slr_emulator_names.py. It names the role of a principal
                    no source above names: AWS's pages call AWSServiceRoleForAmazonElasticsearchService
                    only "a legacy service-linked role", and the emulator gives it to
                    es.amazonaws.com. A name only, as the documentation's is.

Beside the table it writes src/main/resources/iam/service-linked-role-arn-reference.json:
the rows of Application Auto Scaling's "Service-linked role ARN reference", from the same
vendored documentation. The table says which role IAM mints for a principal; the reference
says which namespaces the service scales through a service-linked role (see
arn_reference_roles()).

--check runs offline and is the CI gate: it rebuilds the table from the vendored
recordings, policy documents and documentation and fails on any row that differs, and holds
the table to its own rules (a suffix state only on a recording row, sorted, no duplicate).

--refresh rebuilds the table from the vendored files. --fetch copies the snapshot's
service-role tests into tools/slr/recordings.json first, and --verify fails when that copy
no longer matches the snapshot, so pulling in new AWS evidence is a deliberate act rather
than a side effect of running the tool. tools/slr/fetch_slr_docs.py does the same for the
documentation.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import urllib.request
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
TABLE = REPO_ROOT / "src/main/resources/iam/service-linked-roles.tsv"
POLICY_DOCUMENTS = REPO_ROOT / "src/main/resources/iam/managed-policy-documents.json"
RECORDINGS = REPO_ROOT / "tools/slr/recordings.json"
DOCS = REPO_ROOT / "tools/slr/docs.json"
EMULATOR = REPO_ROOT / "tools/slr/emulator.json"
SERVICE_ROLE_PATH = "/aws-service-role/"

# The AWS-validated snapshot the recordings are copied from, and the file that says which of
# its tests were validated against AWS and when.
UPSTREAM = "https://raw.githubusercontent.com/localstack/localstack/main/tests/aws/services/iam/"
SNAPSHOT_URL = UPSTREAM + "test_iam.snapshot.json"
VALIDATION_URL = UPSTREAM + "test_iam.validation.json"

# The snapshot's service-role tests, one per parameterised principal: the plain create, the
# create with a CustomSuffix, and the create a service refuses a suffix on.
RECORDED_TEST_RE = re.compile(
    r"::test_service_role_lifecycle(?:_custom_suffix(?:_not_allowed)?)?\[[a-z0-9.\-]+\.amazonaws\.com\]$"
)

# The vendored file's own entry: where the recordings came from, the digest of the snapshot
# they were copied out of, and each test's AWS validation date. Not a test, so never read as one.
SOURCE_KEY = "_source"

# A recorded attached policy's ARN, whose partition the snapshot replaces with a placeholder.
# What follows `policy` is the path and the name, which is what names the policy in every
# partition's catalog.
MANAGED_POLICY_ARN_RE = re.compile(r"^arn:[^:]+:iam::aws:policy(?P<path_and_name>/\S+)$")

# The policies column of a row with none: every row that is not a recording, and a recording
# whose create AWS answered with no attached policy. Policies are joined by a space, which
# neither an IAM path nor a policy name can hold.
NO_POLICIES = "-"

ROLE_PREFIX = "AWSServiceRoleFor"

# A role ARN inside a policy document. Two shapes have to be rejected rather than read.
#
# The principal path is required: a wildcard like
# role/*AWSServiceRoleForAmazonGuardDutyMalwareProtection names a role without saying which
# principal mints it, and guessing from those once gave GuardDuty the MalwareProtection
# role's name.
#
# And a name followed by `*` is a prefix pattern, not a name. email.cognito-idp proves it:
# the policy writes AWSServiceRoleForAmazonCognitoIdpEmail* where the recorded create
# returns AWSServiceRoleForAmazonCognitoIdpEmailService. Reading the prefix as a name
# invents a role AWS never mints, so the terminator is captured and checked.
ROLE_ARN_RE = re.compile(
    r"aws-service-role/(?P<principal>[A-Za-z0-9.\-]+)/(?P<role>AWSServiceRoleFor[A-Za-z0-9_\-]*)"
    r"(?P<terminator>.?)"
)

SUFFIX_ALLOWED = "allowed"
SUFFIX_REFUSED = "refused"
SUFFIX_UNKNOWN = "unknown"

# Where both sources name a service and disagree, the recording wins: it is an actual
# create response, where a policy document may reference a related or superseded role.
# Listed rather than silently resolved, so a new disagreement is a failure and not a
# preference.
# Empty, and worth staying that way. The one entry this held was never a disagreement between
# sources: the policy wrote AWSServiceRoleForAmazonCognitoIdpEmail* and the prefix was being read
# as a name, where the recorded create returns AWSServiceRoleForAmazonCognitoIdpEmailService.
# Skipping wildcard patterns removed the cause. A genuine disagreement still belongs here.
KNOWN_SOURCE_CONFLICTS: dict[str, tuple[str, str]] = {}

def names_from_policy_documents(path: Path) -> dict[str, str]:
    """Principal to role name, from the vendored AWS managed policy documents."""
    raw = path.read_text()
    names: dict[str, str] = {}
    for match in ROLE_ARN_RE.finditer(raw):
        if match.group("terminator") == "*":
            # A prefix pattern. The real name is this and something, and nothing here says what.
            continue
        principal = match.group("principal")
        # A policy matching suffixed roles writes the prefix as `...AmazonConnect_*`, so
        # the captured name can carry a trailing separator. An underscore inside a name
        # is real, though: ApplicationAutoScaling_CassandraTable is the whole name, and
        # splitting on the separator would truncate it.
        role = match.group("role").rstrip("_")
        names.setdefault(principal, role)
    return names


def load_docs(path: Path) -> dict:
    """The vendored documentation, or nothing when there is no file."""
    return json.loads(path.read_text()) if path.exists() else {}


def load_emulator(path: Path) -> dict[str, str]:
    """Principal to role name, from the vendored table of AWS's emulator, or nothing when there is no file."""
    return json.loads(path.read_text())["roles"] if path.exists() else {}


def names_from_docs(docs: dict) -> tuple[dict[str, str], list[str]]:
    """Principal to role name, from the vendored documentation, and anything worth saying.

    A statement names a principal's role when it names one role trusted by one principal, or
    the roles of a statement trusting principals "respectively", each by its own; Application
    Auto Scaling's ARN reference names each principal's role by its ARN. A statement naming
    one role trusted by several principals says nothing of which one owns the role: Oracle
    Database@AWS's AWSServiceRoleForODB trusts odb.amazonaws.com and vpc-lattice.amazonaws.com,
    whose own create mints AWSServiceRoleForVpcLattice. And a principal two documented roles
    trust gets neither, as rds.amazonaws.com is trusted by AWSServiceRoleForRDS,
    AWSServiceRoleForRDSBeta and AWSServiceRoleForRDSPreview, and a role documented for two
    principals goes to neither.
    """
    claimed: dict[str, set[str]] = {}
    for statements in docs.get("pages", {}).values():
        for statement in statements:
            roles, principals = statement["roles"], statement["principals"]
            if statement.get("respectively") and len(roles) == len(principals):
                pairs = list(zip(principals, roles))
            elif len(roles) == 1 and len(principals) == 1:
                pairs = [(principals[0], roles[0])]
            else:
                continue
            for principal, role in pairs:
                claimed.setdefault(principal, set()).add(role)
    for row in docs.get("arnReference", {}).get("rows", []):
        claimed.setdefault(row["principal"], set()).add(row["role"])
    notes = [f"{principal}: the documentation names {', '.join(sorted(roles))}, so it names none of them."
             for principal, roles in sorted(claimed.items()) if len(roles) > 1]
    names = {principal: next(iter(roles)) for principal, roles in claimed.items() if len(roles) == 1}
    owners: dict[str, list[str]] = {}
    for principal, role in names.items():
        owners.setdefault(role, []).append(principal)
    for role, principals in sorted(owners.items()):
        if len(principals) > 1:
            notes.append(f"{role}: the documentation names it for {', '.join(sorted(principals))}, so it "
                         f"names it for none of them.")
            for principal in principals:
                del names[principal]
    return names, notes


def policies_from_docs(docs: dict) -> dict[str, tuple[str, ...]]:
    """Role name to the AWS managed policy its role starts with, from the vendored documentation:
    the one policy of the service-role path the sections of the role's statements name, where a
    statement names that role alone. A role whose sections name two policies has neither, since
    a section can name another role's policy."""
    named: dict[str, set[str]] = {}
    for statements in docs.get("pages", {}).values():
        for statement in statements:
            if len(statement["roles"]) == 1:
                named.setdefault(statement["roles"][0], set()).update(
                    policy["policy"] for policy in statement["policies"])
    return {role: (SERVICE_ROLE_PATH + next(iter(policies)),)
            for role, policies in named.items() if len(policies) == 1}


def rows_from_snapshot(path: Path) -> dict[str, tuple[str | None, str]]:
    """Principal to (role name, suffix support), from one AWS-validated snapshot."""
    snapshot = json.loads(path.read_text())
    names: dict[str, str] = {}
    suffix: dict[str, str] = {}
    for key, value in snapshot.items():
        principal = re.search(r"\[([a-z0-9.\-]+\.amazonaws\.com)\]", key)
        if not principal:
            continue
        service = principal.group(1)
        if "custom_suffix_not_allowed[" in key:
            suffix[service] = SUFFIX_REFUSED
        elif "lifecycle_custom_suffix[" in key:
            suffix[service] = SUFFIX_ALLOWED
        for body in (value.get("recorded-content") or {}).values():
            if not isinstance(body, dict) or not isinstance(body.get("Role"), dict):
                continue
            role = body["Role"].get("RoleName")
            if role:
                # Only the custom-suffix test appends the placeholder.
                names.setdefault(service, re.sub(r"_<suffix>$", "", role))
    return {
        service: (names.get(service), suffix.get(service, SUFFIX_UNKNOWN))
        for service in set(names) | set(suffix)
    }


def policies_from_snapshot(path: Path) -> tuple[dict[str, tuple[str, ...]], list[str]]:
    """Principal to the policies AWS attached to its new role, and anything that needs a human.

    Each policy is its path and name, read off the PolicyArn the recorded
    ListAttachedRolePolicies returned. A principal recorded with no attached policy maps to an
    empty tuple. Two recordings of one principal that disagree are a problem, not a choice.
    """
    snapshot = json.loads(path.read_text())
    policies: dict[str, tuple[str, ...]] = {}
    problems: list[str] = []
    for key, value in snapshot.items():
        principal = re.search(r"\[([a-z0-9.\-]+\.amazonaws\.com)\]", key)
        if key == SOURCE_KEY or not principal:
            continue
        service = principal.group(1)
        for body in (value.get("recorded-content") or {}).values():
            if not isinstance(body, dict) or not isinstance(body.get("AttachedPolicies"), list):
                continue
            attached: list[str] = []
            for policy in body["AttachedPolicies"]:
                match = MANAGED_POLICY_ARN_RE.match(policy.get("PolicyArn") or "")
                if match is None:
                    problems.append(
                        f"{service}: the recording attaches {policy.get('PolicyArn')}, which is not an "
                        f"AWS managed policy ARN."
                    )
                    continue
                attached.append(match.group("path_and_name"))
            recorded = tuple(sorted(attached))
            previous = policies.setdefault(service, recorded)
            if previous != recorded:
                problems.append(
                    f"{service}: one recording attaches {', '.join(previous) or 'nothing'} and another "
                    f"{', '.join(recorded) or 'nothing'}."
                )
    return policies, problems


def select_recordings(snapshot: dict, validation: dict, digest: str) -> tuple[dict, list[str]]:
    """The vendored recordings: each AWS-validated service-role test of the snapshot, unchanged.

    A test the validation file gives no date for was not recorded against AWS, so it is left
    out and said so. `digest` is the sha256 of the snapshot file, which the table's header
    repeats so a later fetch can say whether the evidence moved.
    """
    notes: list[str] = []
    selected: dict[str, dict] = {}
    validated: dict[str, str] = {}
    for key in sorted(snapshot):
        if not RECORDED_TEST_RE.search(key):
            continue
        date = (validation.get(key) or {}).get("last_validated_date")
        if not date:
            notes.append(f"{key} is left out: the snapshot says nothing of validating it against AWS.")
            continue
        selected[key] = snapshot[key]
        validated[key] = date
    source = {"snapshot": SNAPSHOT_URL, "validation": VALIDATION_URL, "sha256": digest,
              "validated": validated}
    return {SOURCE_KEY: source, **selected}, notes


def recordings_digest(path: Path) -> str:
    """The snapshot digest a vendored recordings file names, or "none" for no file."""
    if not path.exists():
        return "none"
    return json.loads(path.read_text())[SOURCE_KEY]["sha256"]


def derived_name(principal: str) -> str:
    """What CreateServiceLinkedRole falls back to when the table does not cover a service."""
    core = principal
    for suffix in (".amazonaws.com",):
        if core.endswith(suffix):
            core = core[: -len(suffix)]
    return ROLE_PREFIX + "".join(
        part[0].upper() + part[1:] for part in re.split(r"[.\-]", core) if part
    )


class Row:
    """One service: its principal, the role name AWS mints, suffix support, provenance, and
    the managed policies (path and name) the new role starts with."""

    __slots__ = ("principal", "role", "suffix", "source", "policies")

    def __init__(self, principal: str, role: str, suffix: str, source: str,
                 policies: tuple[str, ...] = ()) -> None:
        self.principal = principal
        self.role = role
        self.suffix = suffix
        self.source = source
        self.policies = policies

    def as_tsv(self) -> str:
        return "\t".join((self.principal, self.role, self.suffix, self.source,
                          " ".join(self.policies) or NO_POLICIES))


def build(policy_documents: Path, snapshot: Path | None,
          conflicts: dict[str, tuple[str, str]] | None = None,
          docs: dict | None = None,
          emulator: dict[str, str] | None = None) -> tuple[list[Row], list[str], list[str]]:
    """The table, anything that needs a human, and anything worth saying out loud.

    The conflicts and the documentation are parameters rather than read off the module, so
    that a caller working from a small fixture does not see every real conflict reported as
    stale, or a documented name appear in a table built from two synthetic sources. The
    emulator's names are read only when given, for the same reason; main() always gives them.

    A name comes from the recording, else the policy documents, else the documentation, else
    AWS's emulator: a role ARN is data AWS's own policies act on, where a page is prose, and the
    emulator's table is a copy of what the pages name. The policies of a recording row are the
    recorded ones, and of any other row the one the documentation names for its role.
    """
    if conflicts is None:
        conflicts = KNOWN_SOURCE_CONFLICTS
    if docs is None:
        docs = load_docs(DOCS)
    problems: list[str] = []
    vendored = names_from_policy_documents(policy_documents)
    recorded = rows_from_snapshot(snapshot) if snapshot else {}
    recorded_policies, policy_problems = policies_from_snapshot(snapshot) if snapshot else ({}, [])
    problems.extend(policy_problems)
    documented, notes = names_from_docs(docs)
    documented_policies = policies_from_docs(docs)
    emulated = emulator or {}

    # Each principal's candidate names, strongest first, with the policies that go with each.
    candidates: dict[str, list[Row]] = {}
    for principal in sorted(set(vendored) | set(recorded) | set(documented) | set(emulated)):
        recorded_name, suffix = recorded.get(principal, (None, SUFFIX_UNKNOWN))
        vendored_name = vendored.get(principal)
        documented_name = documented.get(principal)

        if recorded_name and vendored_name and recorded_name != vendored_name:
            expected = conflicts.get(principal)
            if expected != (vendored_name, recorded_name):
                problems.append(
                    f"{principal}: the sources disagree and the conflict is not recorded. "
                    f"policy documents say {vendored_name}, the recording says {recorded_name}. "
                    f"The recording is an actual create response, so it should win, but add the "
                    f"pair to KNOWN_SOURCE_CONFLICTS so the next disagreement still fails."
                )

        # Suffix support stays on the recording's own row: a row another source names says
        # `unknown`, as check() holds, even where a recording refused a suffix without
        # naming the role.
        found = []
        if recorded_name:
            found.append(Row(principal, recorded_name, suffix, "recording",
                             recorded_policies.get(principal, ())))
        if vendored_name:
            found.append(Row(principal, vendored_name, SUFFIX_UNKNOWN, "policy-documents",
                             documented_policies.get(vendored_name, ())))
        if documented_name:
            found.append(Row(principal, documented_name, SUFFIX_UNKNOWN, "docs",
                             documented_policies.get(documented_name, ())))
        if emulated.get(principal):
            found.append(Row(principal, emulated[principal], SUFFIX_UNKNOWN, "emulator",
                             documented_policies.get(emulated[principal], ())))
        candidates[principal] = found

    # A role name is unique within an account, and createServiceLinkedRole refuses a name
    # already taken, so two principals cannot share one. The sources hand out collisions
    # anyway. A policy document references the parent's role under a child principal path, as
    # with maintenance.elasticbeanstalk pointing at AWSServiceRoleForElasticBeanstalk, whose
    # page names its own AWSServiceRoleForElasticBeanstalkMaintenance. A page says a role
    # another principal owns trusts its service, as DocumentDB's says AWSServiceRoleForRDS
    # trusts docdb.amazonaws.com. Taken at face value that makes the sibling's create fail as a
    # duplicate, so the weaker claim gives way to the principal's next source, or to the
    # derived fallback when it has none, rather than asserting a name that would collide.
    AUTHORITY = {"recording": 0, "policy-documents": 1, "docs": 2, "emulator": 3}
    chosen = {principal: 0 for principal in candidates}
    while True:
        by_name: dict[str, list[Row]] = {}
        for principal, index in chosen.items():
            row = candidates[principal][index]
            by_name.setdefault(row.role, []).append(row)
        collided = False
        unsettled = []
        for role, sharing in by_name.items():
            if len(sharing) == 1:
                continue
            ranked = sorted(sharing, key=lambda row: AUTHORITY[row.source])
            keep, rest = ranked[0], ranked[1:]
            if AUTHORITY[rest[0].source] == AUTHORITY[keep.source]:
                unsettled.append(
                    f"{role} is claimed by {', '.join(row.principal for row in sharing)}, all on "
                    f"{keep.source} evidence, and a role name cannot be shared, nor does any "
                    f"stronger source say which principal owns it."
                )
                continue
            for row in rest:
                collided = True
                following = candidates[row.principal][chosen[row.principal] + 1:]
                fallback = (f"its {following[0].source} evidence's {following[0].role} applies"
                            if following else "the derived fallback applies")
                notes.append(f"{row.principal}: its {row.source} evidence names {role}, which "
                             f"{keep.principal} owns on {keep.source} evidence, so {fallback}.")
                if following:
                    chosen[row.principal] += 1
                else:
                    del chosen[row.principal]
        if not collided:
            problems.extend(unsettled)
            break
    rows = [candidates[principal][index] for principal, index in sorted(chosen.items())]
    for row in rows:
        if documented.get(row.principal, row.role) != row.role:
            notes.append(f"{row.principal}: the documentation names {documented[row.principal]}, the "
                         f"{row.source} {row.role}, which is stronger.")
        elif emulated.get(row.principal, row.role) != row.role:
            notes.append(f"{row.principal}: AWS's emulator names {emulated[row.principal]}, the "
                         f"{row.source} {row.role}, which is stronger.")

    for principal in conflicts:
        if principal not in {row.principal for row in rows}:
            problems.append(
                f"{principal} is listed in KNOWN_SOURCE_CONFLICTS but is in no source, so the "
                f"entry is stale and should come out."
            )
    return rows, problems, notes


HEADER = """\
# Service-linked roles: the role name AWS mints for a principal, whether the service
# takes a CustomSuffix, and the AWS managed policies the new role starts with.
#
# Columns: principal, role name, suffix support, source, policies.
#
# Generated by tools/slr/service_linked_roles.py. Do not hand-edit: run
# `make slr-table` to regenerate, or `make slr-check` to see what drifted.
#
# None of these can be derived from the principal. Capitalising the principal gives the
# wrong name for {wrong} of these {total} services, and the API Reference says only that
# "some services do not support the CustomSuffix parameter" without listing which.
#
# Suffix support is only ever known from a recorded create: `unknown` means no recording
# covers it, and CreateServiceLinkedRole keeps taking a suffix there rather than refusing
# on an inference. The policies are the path and name of each policy the new role starts
# with, separated by a space: on a recording row those the recorded
# ListAttachedRolePolicies returned, on any other the one AWS's page of the role names,
# and `-` where neither gives one. Source is where the role name comes from, the first of
# these that names the principal:
#
#   recording         an AWS-validated create response, and the only source for suffix
#   policy-documents  a role ARN in vendored AWS managed policy documents
#   docs              AWS's service-linked role page stating the role's trust, copied
#                     into tools/slr/docs.json by tools/slr/fetch_slr_docs.py
#   emulator          the table of role names of AWS's emulator, copied into
#                     tools/slr/emulator.json by tools/aws/fetch_slr_emulator_names.py
#
# {counts}
# {recordings}
"""


RECORDINGS_RE = re.compile(r"^#\s*recordings: (?P<digest>[0-9a-f]{64}|none) ")


def snapshot_fingerprint(data: bytes) -> str:
    """sha256 of the snapshot file a fetch copies the recordings out of.

    The vendored recordings carry it as their source, and the table's header repeats it. It
    covers the whole upstream file, so it names where the copy came from rather than what the
    copy holds: --verify leaves it out (see evidence()).
    """
    return hashlib.sha256(data).hexdigest()


def fingerprint_in(table: Path) -> str | None:
    """The digest a table records, or None when it has none or does not exist."""
    if not table.exists():
        return None
    for line in table.read_text().splitlines():
        match = RECORDINGS_RE.match(line.strip())
        if match:
            return match.group("digest")
    return None


def render(rows: list[Row], recordings: str = "none") -> str:
    wrong = sum(1 for row in rows if derived_name(row.principal) != row.role)
    by_source: dict[str, int] = {}
    by_suffix: dict[str, int] = {}
    for row in rows:
        by_source[row.source] = by_source.get(row.source, 0) + 1
        by_suffix[row.suffix] = by_suffix.get(row.suffix, 0) + 1
    with_policies = sum(1 for row in rows if row.policies)
    counts = (
        f"{len(rows)} services: "
        + ", ".join(f"{count} {source}" for source, count in sorted(by_source.items()))
        + " / suffix "
        + ", ".join(f"{count} {state}" for state, count in sorted(by_suffix.items()))
        + f" / {with_policies} with policies"
    )
    recordings_line = (
        f"recordings: {recordings} "
        + ("(no snapshot was given, so no row here rests on a recording)"
           if recordings == "none"
           else "(sha256 of the LocalStack tests/aws/services/iam/test_iam.snapshot.json "
                "that tools/slr/recordings.json was copied from)")
    )
    header = HEADER.format(wrong=wrong, total=len(rows), counts=counts,
                           recordings=recordings_line)
    return header + "\n".join(row.as_tsv() for row in rows) + "\n"


def parse_table(path: Path) -> list[Row]:
    rows = []
    for line in path.read_text().splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        principal, role, suffix, source, policies = stripped.split("\t")
        rows.append(Row(principal, role, suffix, source,
                        () if policies == NO_POLICIES else tuple(policies.split(" "))))
    return rows


def check(table: Path, policy_documents: Path,
          docs: dict | None = None,
          recordings: Path | None = None,
          emulator: dict[str, str] | None = None) -> list[str]:
    """What CI can verify offline: the table's own rules, and, given the vendored recordings,
    that rebuilding the table from them, the policy documents and the documentation gives it
    back row for row.

    `docs` is a parameter for the same reason it is on build(): a caller checking a two-row
    fixture should not see every real documented principal reported missing from it. For the
    same reason `recordings` is only read when given; main() always gives it.
    """
    if docs is None:
        docs = load_docs(DOCS)
    if not table.exists():
        return [f"{table} is missing; run `make slr-table`."]

    rows = parse_table(table)
    problems: list[str] = []

    seen: dict[str, Row] = {}
    for row in rows:
        if row.principal in seen:
            problems.append(f"{row.principal} appears twice in the table.")
        seen[row.principal] = row
        if not row.role.startswith(ROLE_PREFIX):
            problems.append(f"{row.principal}: {row.role} does not start with {ROLE_PREFIX}.")
        if row.suffix not in (SUFFIX_ALLOWED, SUFFIX_REFUSED, SUFFIX_UNKNOWN):
            problems.append(f"{row.principal}: {row.suffix} is not a suffix state.")
        if row.source not in ("recording", "policy-documents", "docs", "emulator"):
            problems.append(f"{row.principal}: {row.source} is not a source.")
        if row.source != "recording" and row.suffix != SUFFIX_UNKNOWN:
            problems.append(
                f"{row.principal}: suffix support is {row.suffix} on a {row.source} row, but only "
                f"a recording can establish it."
            )

    documented, _notes = names_from_docs(docs)
    documented_policies = policies_from_docs(docs)
    for row in rows:
        expected_policies = documented_policies.get(row.role, ())
        if row.source != "recording" and row.policies != expected_policies:
            problems.append(
                f"{row.principal}: policies {' '.join(row.policies) or NO_POLICIES} on a {row.source} row, "
                f"where the documentation names {' '.join(expected_policies) or 'none'} for {row.role}; "
                f"regenerate the table."
            )

    if sorted(seen) != [row.principal for row in rows]:
        problems.append("the table is not sorted by principal; regenerate it.")

    for row in rows:
        if row.source != "docs":
            continue
        current = documented.get(row.principal)
        if current is None:
            problems.append(
                f"{row.principal} is a docs row but the vendored documentation no longer names its "
                f"role; regenerate the table."
            )
        elif current != row.role:
            problems.append(
                f"{row.principal}: the table says {row.role}, the vendored documentation says "
                f"{current}; regenerate the table."
            )

    emulated = emulator or {}
    for row in rows:
        if row.source != "emulator":
            continue
        current = emulated.get(row.principal)
        if current is None:
            problems.append(
                f"{row.principal} is an emulator row but the vendored table of AWS's emulator no longer "
                f"names its role; regenerate the table."
            )
        elif current != row.role:
            problems.append(
                f"{row.principal}: the table says {row.role}, the vendored table of AWS's emulator says "
                f"{current}; regenerate the table."
            )

    # The half that can be re-derived offline.
    vendored = names_from_policy_documents(policy_documents)
    for row in rows:
        if row.source != "policy-documents":
            continue
        current = vendored.get(row.principal)
        if current is None:
            problems.append(
                f"{row.principal} is a policy-documents row but no longer appears in "
                f"{policy_documents.name}; regenerate the table."
            )
        elif current != row.role:
            problems.append(
                f"{row.principal}: the table says {row.role}, the vendored policy documents now "
                f"say {current}; regenerate the table."
            )
    # A table that has quietly lost its digest is a table whose recording rows have no stated
    # source.
    recorded_digest = fingerprint_in(table)
    if recorded_digest is None:
        problems.append(
            f"{table.name} has no `recordings:` line, so nothing says which snapshot its "
            f"recording rows came from; regenerate it."
        )
    elif recorded_digest == "none" and any(row.source == "recording" for row in rows):
        problems.append(
            f"{table.name} says it was built from no snapshot, yet carries recording rows; "
            f"regenerate it from the snapshot those came from."
        )

    # The recording half, re-derived from the vendored copy of the snapshot: every row and the
    # digest have to come back exactly as build() writes them.
    if recordings is not None and not recordings.exists():
        problems.append(f"{recordings} is missing, so the recording rows have nothing to rest on; "
                        f"run `make slr-fetch`.")
    elif recordings is not None:
        expected_rows, build_problems, _notes = build(policy_documents, recordings, docs=docs,
                                                      emulator=emulator)
        problems.extend(build_problems)
        expected = {row.principal: row.as_tsv() for row in expected_rows}
        actual = {row.principal: row.as_tsv() for row in rows}
        for principal in sorted(set(expected) | set(actual)):
            if expected.get(principal) != actual.get(principal):
                problems.append(
                    f"{principal}: the table has {actual.get(principal) or 'no row'!r}, "
                    f"{recordings.name}, the policy documents and the documentation give "
                    f"{expected.get(principal) or 'no row'!r}; regenerate the table."
                )
        vendored_digest = recordings_digest(recordings)
        if recorded_digest is not None and recorded_digest != vendored_digest:
            problems.append(
                f"{table.name} names snapshot {recorded_digest}, {recordings.name} was copied from "
                f"{vendored_digest}; regenerate the table."
            )

    owners = {row.role: row.principal for row in rows}
    for source, names in (("policy documents", vendored), ("documentation", documented),
                          ("table of AWS's emulator", emulated)):
        for principal, role in names.items():
            if principal in seen:
                continue
            if owners.get(role) not in (None, principal):
                # Dropped by build()'s collision guard: the source points this principal at a
                # role another one owns, so it falls back to the derived name rather than
                # claiming a name that would make the sibling's create fail as a duplicate.
                continue
            problems.append(
                f"{principal} is in the vendored {source} ({role}) but not in the table; "
                f"regenerate it so the new service is covered."
            )
    return problems


def audit(rows: list[Row]) -> str:
    lines = [f"{'principal':52} {'role name':58} {'suffix':8} {'source':16} policies", "-" * 160]
    for row in rows:
        marker = "" if derived_name(row.principal) == row.role else "  (not derivable)"
        lines.append(f"{row.principal:52} {row.role:58} {row.suffix:8} {row.source:16} "
                     f"{' '.join(row.policies) or NO_POLICIES}{marker}")
    return "\n".join(lines)


def read_upstream(location: str | Path) -> bytes:
    """A snapshot file's bytes, from its upstream URL or from a local copy."""
    if isinstance(location, Path):
        return location.read_bytes()
    with urllib.request.urlopen(location, timeout=60) as response:
        return response.read()


def upstream_recordings(snapshot: str | Path, validation: str | Path) -> tuple[dict, list[str]]:
    """What the vendored recordings would be if they were copied from the snapshot now."""
    data = read_upstream(snapshot)
    return select_recordings(json.loads(data), json.loads(read_upstream(validation)),
                             snapshot_fingerprint(data))


def evidence(recordings: dict) -> dict[str, tuple[dict, str | None]]:
    """Each vendored test with the date AWS validated it: what --verify holds the copy to.

    The snapshot digest is left out. It covers the whole upstream file, so an edit to any other
    IAM test moves it while every service-role recording stays exactly as it was.
    """
    validated = (recordings.get(SOURCE_KEY) or {}).get("validated", {})
    return {key: (value, validated.get(key)) for key, value in recordings.items() if key != SOURCE_KEY}


def write_recordings(path: Path, recordings: dict) -> None:
    path.write_text(json.dumps(recordings, indent=2, ensure_ascii=False) + "\n")


def shown(path: Path) -> Path:
    return path.relative_to(REPO_ROOT) if path.is_relative_to(REPO_ROOT) else path


ARN_REFERENCE_NAME = "service-linked-role-arn-reference.json"


def arn_reference_file(table: Path) -> Path:
    """Where the roles of Application Auto Scaling's ARN reference are written: beside the table."""
    return table.with_name(ARN_REFERENCE_NAME)


def arn_reference_roles(docs: dict) -> dict:
    """The roles Application Auto Scaling's "Service-linked role ARN reference" lists, principal to role, as the
    vendored documentation copied them: the service-linked roles the service scales a namespace through.

    The table answers a different question, the role IAM mints for a principal, and can name the role of a principal
    the reference does not list: AWS's emulator names one for elasticmapreduce.application-autoscaling.amazonaws.com,
    where the API Reference says RoleARN "is required for services that do not support service-linked roles (such as
    Amazon EMR)". So what the service scales through is read from the reference, not from the table.
    """
    reference = docs.get("arnReference") or {}
    return {
        "_source": {
            "generator": "tools/slr/service_linked_roles.py",
            "documentation": "tools/slr/docs.json",
            "page": reference.get("page"),
            "note": "`roles`: each row of the page's Service-linked role ARN reference, principal to role. "
                    "make slr-check holds this file to the vendored documentation.",
        },
        "roles": dict(sorted((row["principal"], row["role"]) for row in reference.get("rows", []))),
    }


def render_arn_reference(docs: dict) -> str:
    return json.dumps(arn_reference_roles(docs), indent=2) + "\n"


def arn_reference_problems(path: Path, docs: dict) -> list[str]:
    """What is wrong with the written ARN reference: missing, or not what the vendored documentation gives."""
    if not path.exists():
        return [f"{shown(path)} is missing; run `make slr-table`."]
    if path.read_text() != render_arn_reference(docs):
        return [f"{shown(path)} is not the ARN reference the vendored documentation gives; run `make slr-table`."]
    return []


def refresh(table: Path, policy_documents: Path, recordings: Path, docs: Path = DOCS,
            emulator: Path = EMULATOR) -> int:
    """Rebuild the table from the vendored recordings, policy documents, documentation and table of AWS's
    emulator."""
    documentation = load_docs(docs)
    rows, problems, notes = build(policy_documents, recordings, docs=documentation,
                                  emulator=load_emulator(emulator))
    for note in notes:
        print(f"note: {note}", file=sys.stderr)
    if problems:
        print("\n".join(f"error: {problem}" for problem in problems), file=sys.stderr)
        return 1
    previous = fingerprint_in(table)
    current = recordings_digest(recordings)
    table.write_text(render(rows, current))
    arn_reference_file(table).write_text(render_arn_reference(documentation))
    if previous is None:
        print(f"recordings: {current} (the table recorded none before this)")
    elif previous == current:
        print(f"recordings: {current} (unchanged, so any difference came from the "
              f"vendored policy documents, documentation or table of AWS's emulator)")
    else:
        print(f"recordings: {previous} -> {current} (the snapshot moved; the recording rows "
              f"may have changed with it)")
    print(f"wrote {shown(table)} with {len(rows)} services")
    print(f"wrote {shown(arn_reference_file(table))}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true",
                      help="exit 1 when the table drifted from the vendored data (CI gate)")
    mode.add_argument("--refresh", action="store_true",
                      help="regenerate the table from the vendored recordings, policy documents and "
                           "documentation")
    mode.add_argument("--fetch", action="store_true",
                      help="copy the snapshot's service-role tests into the vendored recordings, "
                           "then regenerate the table")
    mode.add_argument("--verify", action="store_true",
                      help="exit 1 when the vendored recordings no longer match the snapshot")
    mode.add_argument("--adopt-docs", type=Path, metavar="FETCHED",
                      help="regenerate the table from a fetched documentation file, then make it the "
                           "vendored one")
    mode.add_argument("--audit", action="store_true", help="print the table (the default)")
    parser.add_argument("--snapshot", type=Path, default=None,
                        help="a local copy of the snapshot, instead of fetching it")
    parser.add_argument("--validation", type=Path, default=None,
                        help="a local copy of the snapshot's validation file, instead of fetching it")
    parser.add_argument("--table", type=Path, default=TABLE, help=argparse.SUPPRESS)
    parser.add_argument("--policy-documents", type=Path, default=POLICY_DOCUMENTS,
                        help=argparse.SUPPRESS)
    parser.add_argument("--recordings", type=Path, default=RECORDINGS, help=argparse.SUPPRESS)
    parser.add_argument("--docs", type=Path, default=DOCS, help=argparse.SUPPRESS)
    parser.add_argument("--emulator", type=Path, default=EMULATOR, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    snapshot = args.snapshot or SNAPSHOT_URL
    validation = args.validation or VALIDATION_URL

    if args.fetch:
        recordings, notes = upstream_recordings(snapshot, validation)
        for note in notes:
            print(f"note: {note}", file=sys.stderr)
        # Staged beside the vendored copy, which is replaced only once the table builds from the
        # new one, so a fetch the table cannot be built from leaves both files as they were.
        staged = args.recordings.with_name(args.recordings.name + ".fetched")
        write_recordings(staged, recordings)
        status = refresh(args.table, args.policy_documents, staged, args.docs, args.emulator)
        if status != 0:
            staged.unlink()
            return status
        staged.replace(args.recordings)
        print(f"wrote {shown(args.recordings)} with {len(recordings) - 1} recorded tests")
        return 0

    if args.adopt_docs is not None:
        # The documentation fetch stages its file the same way: the vendored one is replaced only
        # once the table builds from the new one, and a file the table cannot be built from goes.
        status = refresh(args.table, args.policy_documents, args.recordings, args.adopt_docs, args.emulator)
        if status != 0:
            args.adopt_docs.unlink()
            return status
        args.adopt_docs.replace(args.docs)
        print(f"wrote {shown(args.docs)}")
        return 0

    if args.verify:
        expected_recordings, _notes = upstream_recordings(snapshot, validation)
        expected = evidence(expected_recordings)
        vendored = evidence(json.loads(args.recordings.read_text()) if args.recordings.exists() else {})
        moved = sorted(key for key in set(expected) | set(vendored)
                       if expected.get(key) != vendored.get(key))
        if moved:
            print("\n".join(f"error: {key} differs from the snapshot" for key in moved),
                  file=sys.stderr)
            print("       Run 'make slr-fetch' and commit the result.", file=sys.stderr)
            return 1
        print(f"{shown(args.recordings)} matches the snapshot")
        return 0

    if args.refresh:
        return refresh(args.table, args.policy_documents, args.recordings, args.docs, args.emulator)

    if args.check:
        documentation = load_docs(args.docs)
        problems = check(args.table, args.policy_documents, docs=documentation,
                         recordings=args.recordings, emulator=load_emulator(args.emulator))
        problems += arn_reference_problems(arn_reference_file(args.table), documentation)
        if problems:
            print("\n".join(f"error: {problem}" for problem in problems), file=sys.stderr)
            return 1
        print(f"{shown(args.table)} matches the vendored data")
        return 0

    print(audit(parse_table(args.table)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
