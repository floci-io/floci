"""Tests for the service-linked role table generator.

The traps here are all ones the real data walked into, so each has a case: an underscore
that is part of a role name rather than a suffix separator, a policy that matches
suffixed roles with a trailing separator, and a wildcard ARN that names a role without
saying which principal mints it.

Every fixture key has the shape of a real snapshot key; the snapshot's partition
placeholder is spelled out the way the recordings carry it.
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

import service_linked_roles as slr


def write(tmp_path: Path, name: str, text: str) -> Path:
    path = tmp_path / name
    path.write_text(text)
    return path


def policy_documents(tmp_path: Path, *arns: str) -> Path:
    statements = ",".join(f'{{"Resource":"{arn}"}}' for arn in arns)
    return write(tmp_path, "documents.json", f'{{"P":[{statements}]}}')


def snapshot(tmp_path: Path, entries: dict[str, dict]) -> Path:
    return write(tmp_path, "snap.json", json.dumps(entries))


def lifecycle(service: str, role: str) -> tuple[str, dict]:
    key = f"tests/aws/services/iam/test_iam.py::T::test_service_role_lifecycle[{service}]"
    return key, {"recorded-content": {"describe-response": {"Role": {"RoleName": role}}}}


def with_suffix(service: str, role: str) -> tuple[str, dict]:
    key = (f"tests/aws/services/iam/test_iam.py::T::"
           f"test_service_role_lifecycle_custom_suffix[{service}]")
    return key, {"recorded-content": {"describe-response": {"Role": {"RoleName": role}}}}


def attached(service: str, role: str, *policies: str) -> tuple[str, dict]:
    """A plain create whose recorded ListAttachedRolePolicies returned `policies` (path and name)."""
    key, value = lifecycle(service, role)
    value["recorded-content"]["attached-role-policies"] = {"AttachedPolicies": [
        {"PolicyName": policy.rsplit("/", 1)[-1], "PolicyArn": "arn:<partition>:iam::aws:policy" + policy}
        for policy in policies]}
    return key, value


def vendored(tmp_path: Path, entries: dict[str, dict], digest: str = "b" * 64) -> Path:
    """A vendored recordings file: the selected tests under the source entry --fetch writes."""
    source = {"snapshot": slr.SNAPSHOT_URL, "validation": slr.VALIDATION_URL, "sha256": digest,
              "validated": {key: "2025-03-13T08:30:00+00:00" for key in entries}}
    return write(tmp_path, "recordings.json", json.dumps({slr.SOURCE_KEY: source, **entries}))


def suffix_refused(service: str) -> tuple[str, dict]:
    key = (f"tests/aws/services/iam/test_iam.py::T::"
           f"test_service_role_lifecycle_custom_suffix_not_allowed[{service}]")
    return key, {"recorded-content": {"custom-suffix-not-allowed": {"Error": {"Code": "InvalidInput"}}}}


class TestPolicyDocumentExtraction:
    def test_an_underscore_inside_a_role_name_survives(self, tmp_path):
        path = policy_documents(tmp_path, "arn:aws:iam::*:role/aws-service-role/"
                                "cassandra.application-autoscaling.amazonaws.com/"
                                "AWSServiceRoleForApplicationAutoScaling_CassandraTable")
        names = slr.names_from_policy_documents(path)
        assert names["cassandra.application-autoscaling.amazonaws.com"] == (
            "AWSServiceRoleForApplicationAutoScaling_CassandraTable")

    def test_a_trailing_separator_from_a_wildcard_policy_is_dropped(self, tmp_path):
        path = policy_documents(tmp_path, "arn:aws:iam::*:role/aws-service-role/"
                                "connect.amazonaws.com/AWSServiceRoleForAmazonConnect_")
        assert slr.names_from_policy_documents(path) == {
            "connect.amazonaws.com": "AWSServiceRoleForAmazonConnect"}

    def test_a_wildcard_arn_with_no_principal_path_is_ignored(self, tmp_path):
        """This one matters: guessing from it once gave GuardDuty another role's name."""
        path = policy_documents(
            tmp_path, "arn:aws:iam::*:role/*AWSServiceRoleForAmazonGuardDutyMalwareProtection")
        assert slr.names_from_policy_documents(path) == {}


class TestSnapshotExtraction:
    def test_a_name_and_a_refusal_come_out_of_one_pass(self, tmp_path):
        path = snapshot(tmp_path, dict([lifecycle("ecs.amazonaws.com", "AWSServiceRoleForECS"),
                                        suffix_refused("ecs.amazonaws.com")]))
        assert slr.rows_from_snapshot(path) == {
            "ecs.amazonaws.com": ("AWSServiceRoleForECS", slr.SUFFIX_REFUSED)}

    def test_the_suffix_placeholder_is_stripped_from_a_suffixed_create(self, tmp_path):
        path = snapshot(tmp_path, dict([
            with_suffix("autoscaling.amazonaws.com", "AWSServiceRoleForAutoScaling_<suffix>")]))
        assert slr.rows_from_snapshot(path) == {
            "autoscaling.amazonaws.com": ("AWSServiceRoleForAutoScaling", slr.SUFFIX_ALLOWED)}

    def test_a_service_with_no_recording_is_unknown_rather_than_permitted_or_refused(self, tmp_path):
        path = snapshot(tmp_path, dict([lifecycle("acm.amazonaws.com",
                                                  "AWSServiceRoleForCertificateManager")]))
        assert slr.rows_from_snapshot(path)["acm.amazonaws.com"][1] == slr.SUFFIX_UNKNOWN


class TestBuild:
    def test_a_recording_outranks_a_policy_document(self, tmp_path):
        documents = policy_documents(tmp_path, "arn:aws:iam::*:role/aws-service-role/"
                                     "x.amazonaws.com/AWSServiceRoleForFromDocuments")
        snap = snapshot(tmp_path, dict([lifecycle("x.amazonaws.com",
                                                  "AWSServiceRoleForFromRecording")]))
        rows, problems, _notes = slr.build(documents, snap, docs={}, conflicts={
            "x.amazonaws.com": ("AWSServiceRoleForFromDocuments",
                                "AWSServiceRoleForFromRecording")})
        assert problems == []
        assert [(r.role, r.source) for r in rows] == [("AWSServiceRoleForFromRecording", "recording")]

    def test_an_unrecorded_disagreement_is_a_problem_rather_than_a_silent_preference(self, tmp_path):
        documents = policy_documents(tmp_path, "arn:aws:iam::*:role/aws-service-role/"
                                     "y.amazonaws.com/AWSServiceRoleForOne")
        snap = snapshot(tmp_path, dict([lifecycle("y.amazonaws.com", "AWSServiceRoleForTwo")]))
        rows, problems, _notes = slr.build(documents, snap, conflicts={}, docs={})
        assert len(problems) == 1
        assert "the sources disagree" in problems[0]

    def test_a_stale_conflict_entry_is_reported(self, tmp_path):
        _, problems, _notes = slr.build(policy_documents(tmp_path), None, docs={},
                                conflicts={"gone.amazonaws.com": ("a", "b")})
        assert any("is in no source" in problem for problem in problems)


class TestDerivedName:
    @pytest.mark.parametrize("principal,expected", [
        ("batch.amazonaws.com", "AWSServiceRoleForBatch"),
        ("access-analyzer.amazonaws.com", "AWSServiceRoleForAccessAnalyzer"),
        ("ops.apigateway.amazonaws.com", "AWSServiceRoleForOpsApigateway"),
    ])
    def test_the_fallback_matches_what_the_service_derives(self, principal, expected):
        assert slr.derived_name(principal) == expected


def table(tmp_path: Path, *rows: str, recordings: str = "none") -> Path:
    header = ("# generated, do not hand-edit\n"
              f"# recordings: {recordings} (fixture)\n")
    return write(tmp_path, "table.tsv", header + "".join(row + "\n" for row in rows))


def ROW(principal: str, role: str, suffix: str, source: str, policies: str = slr.NO_POLICIES) -> str:
    return "\t".join((principal, role, suffix, source, policies))


class TestCheck:
    """The CI gate. These were probed by hand first; a gate nothing tests is not a gate."""

    def clean(self, tmp_path: Path) -> tuple[Path, Path]:
        documents = policy_documents(
            tmp_path,
            "arn:aws:iam::*:role/aws-service-role/aaa.amazonaws.com/AWSServiceRoleForAaa",
            "arn:aws:iam::*:role/aws-service-role/bbb.amazonaws.com/AWSServiceRoleForBbb")
        return table(
            tmp_path,
            ROW("aaa.amazonaws.com", "AWSServiceRoleForAaa", "unknown", "policy-documents"),
            ROW("bbb.amazonaws.com", "AWSServiceRoleForBbb", "unknown", "policy-documents"),
        ), documents

    def test_a_table_matching_the_vendored_data_has_no_problems(self, tmp_path):
        tsv, documents = self.clean(tmp_path)
        assert slr.check(tsv, documents, docs={}) == []

    def test_a_hand_edited_name_on_a_policy_documents_row_is_caught(self, tmp_path):
        _, documents = self.clean(tmp_path)
        tsv = table(tmp_path,
                    ROW("aaa.amazonaws.com", "AWSServiceRoleForEdited", "unknown", "policy-documents"),
                    ROW("bbb.amazonaws.com", "AWSServiceRoleForBbb", "unknown", "policy-documents"))
        problems = slr.check(tsv, documents, docs={})
        assert any("the vendored policy documents now say" in problem for problem in problems)

    def test_a_vendored_service_missing_from_the_table_is_caught(self, tmp_path):
        _, documents = self.clean(tmp_path)
        tsv = table(tmp_path,
                    ROW("aaa.amazonaws.com", "AWSServiceRoleForAaa", "unknown", "policy-documents"))
        problems = slr.check(tsv, documents, docs={})
        assert any("but not in the table" in problem for problem in problems)

    def test_suffix_support_claimed_without_a_recording_is_caught(self, tmp_path):
        """Only a recorded create can establish it, so any other source must say unknown."""
        _, documents = self.clean(tmp_path)
        tsv = table(tmp_path,
                    ROW("aaa.amazonaws.com", "AWSServiceRoleForAaa", "refused", "policy-documents"),
                    ROW("bbb.amazonaws.com", "AWSServiceRoleForBbb", "unknown", "policy-documents"))
        problems = slr.check(tsv, documents, docs={})
        assert any("only" in problem and "recording" in problem for problem in problems)

    def test_an_unsorted_table_is_caught(self, tmp_path):
        _, documents = self.clean(tmp_path)
        tsv = table(tmp_path,
                    ROW("bbb.amazonaws.com", "AWSServiceRoleForBbb", "unknown", "policy-documents"),
                    ROW("aaa.amazonaws.com", "AWSServiceRoleForAaa", "unknown", "policy-documents"))
        assert any("not sorted" in problem for problem in slr.check(tsv, documents, docs={}))

    def test_a_duplicated_principal_is_caught(self, tmp_path):
        _, documents = self.clean(tmp_path)
        tsv = table(tmp_path,
                    ROW("aaa.amazonaws.com", "AWSServiceRoleForAaa", "unknown", "policy-documents"),
                    ROW("aaa.amazonaws.com", "AWSServiceRoleForAaa", "unknown", "policy-documents"),
                    ROW("bbb.amazonaws.com", "AWSServiceRoleForBbb", "unknown", "policy-documents"))
        assert any("appears twice" in problem for problem in slr.check(tsv, documents, docs={}))

    def test_a_name_without_the_aws_prefix_is_caught(self, tmp_path):
        _, documents = self.clean(tmp_path)
        tsv = table(tmp_path,
                    ROW("aaa.amazonaws.com", "NotAServiceLinkedRole", "unknown", "policy-documents"),
                    ROW("bbb.amazonaws.com", "AWSServiceRoleForBbb", "unknown", "policy-documents"))
        assert any("does not start with" in problem for problem in slr.check(tsv, documents, docs={}))

    def test_an_unknown_source_or_suffix_state_is_caught(self, tmp_path):
        _, documents = self.clean(tmp_path)
        tsv = table(tmp_path,
                    ROW("aaa.amazonaws.com", "AWSServiceRoleForAaa", "maybe", "policy-documents"),
                    ROW("bbb.amazonaws.com", "AWSServiceRoleForBbb", "unknown", "hearsay"))
        problems = slr.check(tsv, documents, docs={})
        assert any("is not a suffix state" in problem for problem in problems)
        assert any("is not a source" in problem for problem in problems)

    def test_a_missing_table_says_how_to_make_one(self, tmp_path):
        _, documents = self.clean(tmp_path)
        problems = slr.check(tmp_path / "absent.tsv", documents, docs={})
        assert len(problems) == 1
        assert "slr-table" in problems[0]


class TestRoundTrip:
    def test_what_render_writes_parse_table_reads_back(self, tmp_path):
        documents = policy_documents(
            tmp_path, "arn:aws:iam::*:role/aws-service-role/aaa.amazonaws.com/AWSServiceRoleForAaa")
        snap = snapshot(tmp_path, dict([lifecycle("zzz.amazonaws.com", "AWSServiceRoleForZzz"),
                                        suffix_refused("zzz.amazonaws.com")]))
        rows, problems, _notes = slr.build(documents, snap, conflicts={}, docs={})
        assert problems == []

        rendered = write(tmp_path, "rendered.tsv", slr.render(rows))
        read_back = slr.parse_table(rendered)
        assert [(r.principal, r.role, r.suffix, r.source, r.policies) for r in read_back] == [
            (r.principal, r.role, r.suffix, r.source, r.policies) for r in rows]

    def test_two_policies_come_back_as_two(self, tmp_path):
        snap = snapshot(tmp_path, dict([attached("zzz.amazonaws.com", "AWSServiceRoleForZzz",
                                                 "/aws-service-role/One", "/aws-service-role/Two")]))
        rows, problems, _notes = slr.build(policy_documents(tmp_path), snap, conflicts={}, docs={})
        assert problems == []
        read_back = slr.parse_table(write(tmp_path, "rendered.tsv", slr.render(rows)))
        assert read_back[0].policies == ("/aws-service-role/One", "/aws-service-role/Two")

    def test_the_header_counts_what_it_wrote(self, tmp_path):
        """The header states totals, and a header that counts wrong is how a table starts lying."""
        documents = policy_documents(
            tmp_path,
            "arn:aws:iam::*:role/aws-service-role/aaa.amazonaws.com/AWSServiceRoleForAaa",
            "arn:aws:iam::*:role/aws-service-role/bbb.amazonaws.com/AWSServiceRoleForBbb")
        rows, _p, _n = slr.build(documents, None, conflicts={}, docs={})
        rendered = slr.render(rows)
        assert f"{len(rows)} services:" in rendered
        assert f"{len(rows)} policy-documents" in rendered


class TestWildcardSuffix:
    """
    A name followed by `*` is a prefix pattern, not a name. email.cognito-idp is the proof: the
    policy writes AWSServiceRoleForAmazonCognitoIdpEmail* where the recorded create returns
    AWSServiceRoleForAmazonCognitoIdpEmailService, so reading the prefix invents a role.
    """

    def test_a_wildcard_suffixed_arn_is_not_read_as_a_name(self, tmp_path):
        path = policy_documents(
            tmp_path, "arn:aws:iam::*:role/aws-service-role/email.cognito-idp.amazonaws.com/"
                      "AWSServiceRoleForAmazonCognitoIdpEmail*")
        assert slr.names_from_policy_documents(path) == {}

    def test_an_exact_arn_beside_a_wildcard_one_still_counts(self, tmp_path):
        path = policy_documents(
            tmp_path,
            "arn:aws:iam::*:role/aws-service-role/aaa.amazonaws.com/AWSServiceRoleForAaa*",
            "arn:aws:iam::*:role/aws-service-role/aaa.amazonaws.com/AWSServiceRoleForAaaExact")
        assert slr.names_from_policy_documents(path) == {
            "aaa.amazonaws.com": "AWSServiceRoleForAaaExact"}


class TestNameCollisions:
    """
    A role name is unique per account and createServiceLinkedRole refuses one already taken, so
    two principals sharing a name makes the second principal's create fail as a duplicate. The
    policy documents produce exactly that, pointing maintenance.elasticbeanstalk at the parent's
    AWSServiceRoleForElasticBeanstalk.
    """

    def test_the_weaker_row_is_dropped_rather_than_asserting_a_colliding_name(self, tmp_path):
        documents = policy_documents(
            tmp_path,
            "arn:aws:iam::*:role/aws-service-role/parent.amazonaws.com/AWSServiceRoleForShared",
            "arn:aws:iam::*:role/aws-service-role/child.parent.amazonaws.com/AWSServiceRoleForShared")
        snap = snapshot(tmp_path, dict([lifecycle("parent.amazonaws.com", "AWSServiceRoleForShared")]))
        rows, problems, notes = slr.build(documents, snap, conflicts={}, docs={})

        assert problems == []
        assert [r.principal for r in rows] == ["parent.amazonaws.com"]
        assert any(note.startswith("child.parent.amazonaws.com: its policy-documents evidence names "
                                   "AWSServiceRoleForShared") and "derived fallback" in note for note in notes)

    def test_a_collision_between_equal_sources_is_a_problem_for_a_human(self, tmp_path):
        documents = policy_documents(
            tmp_path,
            "arn:aws:iam::*:role/aws-service-role/one.amazonaws.com/AWSServiceRoleForShared",
            "arn:aws:iam::*:role/aws-service-role/two.amazonaws.com/AWSServiceRoleForShared")
        _, problems, _ = slr.build(documents, None, conflicts={}, docs={})
        assert any("cannot be shared" in problem for problem in problems)

    def test_an_unsettled_collision_is_reported_once_while_another_one_settles(self, tmp_path):
        """Settling one collision takes another pass over the names, which must not report the
        other a second time."""
        documents = policy_documents(
            tmp_path,
            "arn:aws:iam::*:role/aws-service-role/one.amazonaws.com/AWSServiceRoleForShared",
            "arn:aws:iam::*:role/aws-service-role/two.amazonaws.com/AWSServiceRoleForShared",
            "arn:aws:iam::*:role/aws-service-role/child.parent.amazonaws.com/AWSServiceRoleForParent")
        snap = snapshot(tmp_path, dict([lifecycle("parent.amazonaws.com", "AWSServiceRoleForParent")]))
        _, problems, _ = slr.build(documents, snap, conflicts={}, docs={})
        assert [problem for problem in problems if "cannot be shared" in problem] == [
            "AWSServiceRoleForShared is claimed by one.amazonaws.com, two.amazonaws.com, all on policy-documents "
            "evidence, and a role name cannot be shared, nor does any stronger source say which principal owns it."]

    def test_check_does_not_demand_a_principal_the_collision_guard_dropped(self, tmp_path):
        """Otherwise the gate asks for a row build() deliberately refuses to emit, forever."""
        documents = policy_documents(
            tmp_path,
            "arn:aws:iam::*:role/aws-service-role/parent.amazonaws.com/AWSServiceRoleForShared",
            "arn:aws:iam::*:role/aws-service-role/child.parent.amazonaws.com/AWSServiceRoleForShared")
        tsv = table(tmp_path,
                    ROW("parent.amazonaws.com", "AWSServiceRoleForShared", "unknown", "policy-documents"))
        assert slr.check(tsv, documents, docs={}) == []


def statement(role: str | list[str], principal: str | list[str], *policies: str,
              respectively: bool = False) -> dict:
    """A trust statement as tools/slr/fetch_slr_docs.py vendors it."""
    roles = [role] if isinstance(role, str) else role
    principals = [principal] if isinstance(principal, str) else principal
    read = {"sentence": f"The {' and '.join(roles)} service-linked role trusts the following services to "
                        f"assume the role: {' '.join(principals)}",
            "roles": roles, "principals": principals,
            "policies": [{"policy": policy, "sentence": f"The role permissions policy named {policy}."}
                         for policy in policies]}
    if respectively:
        read["respectively"] = True
    return read


def docs(*statements: dict, arns: tuple[tuple[str, str], ...] = ()) -> dict:
    """Vendored documentation: each statement on a page of its own, and the ARN reference's rows."""
    return {"pages": {f"https://docs.aws.amazon.com/page{index}.html": [read]
                      for index, read in enumerate(statements)},
            "arnReference": {"rows": [{"principal": principal, "role": role} for principal, role in arns]}}


class TestDocs:
    """What the vendored documentation names: a principal's role, and the policy a role starts with."""

    def test_a_statement_of_one_role_trusted_by_one_principal_names_it(self):
        names, notes = slr.names_from_docs(docs(statement("AWSServiceRoleForX", "x.amazonaws.com")))
        assert names == {"x.amazonaws.com": "AWSServiceRoleForX"}
        assert notes == []

    def test_a_respectively_statement_names_each_role_by_its_principal(self):
        names, _ = slr.names_from_docs(docs(statement(
            ["AWSServiceRoleForWAFLogging", "AWSServiceRoleForWAFRegionalLogging"],
            ["waf.amazonaws.com", "waf-regional.amazonaws.com"], respectively=True)))
        assert names == {"waf.amazonaws.com": "AWSServiceRoleForWAFLogging",
                         "waf-regional.amazonaws.com": "AWSServiceRoleForWAFRegionalLogging"}

    def test_a_role_trusted_by_several_principals_names_none_of_them(self):
        """AWSServiceRoleForODB trusts vpc-lattice.amazonaws.com, whose own create mints another role."""
        names, _ = slr.names_from_docs(docs(
            statement("AWSServiceRoleForODB", ["odb.amazonaws.com", "vpc-lattice.amazonaws.com"]),
            statement("AWSServiceRoleForVpcLattice", "vpc-lattice.amazonaws.com")))
        assert names == {"vpc-lattice.amazonaws.com": "AWSServiceRoleForVpcLattice"}

    def test_a_principal_two_documented_roles_trust_names_neither(self):
        names, notes = slr.names_from_docs(docs(statement("AWSServiceRoleForRDS", "rds.amazonaws.com"),
                                                statement("AWSServiceRoleForRDSBeta", "rds.amazonaws.com")))
        assert names == {}
        assert any("rds.amazonaws.com" in note for note in notes)

    def test_a_role_documented_for_two_principals_names_neither(self):
        names, notes = slr.names_from_docs(docs(statement("AWSServiceRoleForShared", "one.amazonaws.com"),
                                                statement("AWSServiceRoleForShared", "two.amazonaws.com")))
        assert names == {}
        assert any("AWSServiceRoleForShared" in note for note in notes)

    def test_the_arn_reference_names_each_principal_its_role(self):
        names, _ = slr.names_from_docs(docs(arns=(
            ("ecs.application-autoscaling.amazonaws.com", "AWSServiceRoleForApplicationAutoScaling_ECSService"),)))
        assert names == {
            "ecs.application-autoscaling.amazonaws.com": "AWSServiceRoleForApplicationAutoScaling_ECSService"}

    def test_the_written_arn_reference_is_each_row_by_principal(self):
        written = slr.arn_reference_roles(docs(arns=(
            ("rds.application-autoscaling.amazonaws.com", "AWSServiceRoleForApplicationAutoScaling_RDSCluster"),
            ("ecs.application-autoscaling.amazonaws.com", "AWSServiceRoleForApplicationAutoScaling_ECSService"))))
        assert list(written["roles"].items()) == [
            ("ecs.application-autoscaling.amazonaws.com", "AWSServiceRoleForApplicationAutoScaling_ECSService"),
            ("rds.application-autoscaling.amazonaws.com", "AWSServiceRoleForApplicationAutoScaling_RDSCluster")]

    def test_a_principal_only_the_emulator_names_is_in_the_table_but_not_the_arn_reference(self, tmp_path):
        tsv, vendored_docs = tmp_path / "table.tsv", tmp_path / "docs.json"
        vendored_docs.write_text(json.dumps(docs(arns=(
            ("ecs.application-autoscaling.amazonaws.com", "AWSServiceRoleForApplicationAutoScaling_ECSService"),))))
        emulator = write(tmp_path, "emulator.json", json.dumps({"roles": {
            "elasticmapreduce.application-autoscaling.amazonaws.com":
                "AWSServiceRoleForApplicationAutoScaling_EMRInstanceGroup"}}))
        assert slr.refresh(tsv, policy_documents(tmp_path), vendored(tmp_path, {}), vendored_docs, emulator) == 0
        assert "elasticmapreduce.application-autoscaling.amazonaws.com" in {r.principal for r in slr.parse_table(tsv)}
        written = json.loads(slr.arn_reference_file(tsv).read_text())
        assert written["roles"] == {
            "ecs.application-autoscaling.amazonaws.com": "AWSServiceRoleForApplicationAutoScaling_ECSService"}
        assert slr.arn_reference_problems(slr.arn_reference_file(tsv), json.loads(vendored_docs.read_text())) == []

    def test_a_missing_or_stale_arn_reference_is_a_problem(self, tmp_path):
        documentation = docs(arns=(
            ("ecs.application-autoscaling.amazonaws.com", "AWSServiceRoleForApplicationAutoScaling_ECSService"),))
        written = tmp_path / slr.ARN_REFERENCE_NAME
        assert any("missing" in problem for problem in slr.arn_reference_problems(written, documentation))
        written.write_text(slr.render_arn_reference(docs()))
        assert any("not the ARN reference" in problem
                   for problem in slr.arn_reference_problems(written, documentation))

    def test_a_role_whose_sections_name_one_policy_starts_with_it(self):
        assert slr.policies_from_docs(docs(
            statement("AWSServiceRoleForX", "x.amazonaws.com", "XServiceRolePolicy", "XServiceRolePolicy"),
            statement("AWSServiceRoleForX", "x.amazonaws.com"))) == {
            "AWSServiceRoleForX": ("/aws-service-role/XServiceRolePolicy",)}

    def test_a_role_whose_sections_name_two_policies_starts_with_neither(self):
        assert slr.policies_from_docs(docs(
            statement("AWSServiceRoleForX", "x.amazonaws.com", "XServiceRolePolicy"),
            statement("AWSServiceRoleForX", "x.amazonaws.com", "OtherServiceRolePolicy"))) == {}

    def test_a_statement_of_two_roles_gives_neither_a_policy(self):
        """Its section can name each role's policy, which it does not say is which."""
        assert slr.policies_from_docs(docs(statement(
            ["AWSServiceRoleForA", "AWSServiceRoleForB"], ["a.amazonaws.com", "b.amazonaws.com"],
            "APolicy", respectively=True))) == {}

    def test_a_documented_principal_no_other_source_names_is_a_docs_row_with_its_policy(self, tmp_path):
        rows, problems, _ = slr.build(policy_documents(tmp_path), None, conflicts={}, docs=docs(
            statement("AWSServiceRoleForX", "x.amazonaws.com", "XServiceRolePolicy")))
        assert problems == []
        assert [(r.principal, r.role, r.source, r.policies) for r in rows] == [
            ("x.amazonaws.com", "AWSServiceRoleForX", "docs", ("/aws-service-role/XServiceRolePolicy",))]

    def test_a_policy_documents_row_takes_the_policy_its_page_names(self, tmp_path):
        documents = policy_documents(
            tmp_path, "arn:aws:iam::*:role/aws-service-role/x.amazonaws.com/AWSServiceRoleForX")
        rows, _, _ = slr.build(documents, None, conflicts={}, docs=docs(
            statement("AWSServiceRoleForX", "x.amazonaws.com", "XServiceRolePolicy")))
        assert [(r.source, r.policies) for r in rows] == [
            ("policy-documents", ("/aws-service-role/XServiceRolePolicy",))]

    def test_a_recording_outranks_the_documentation_name_and_policies(self, tmp_path):
        """The page of ec2-instance-connect writes EC2 where the recorded create returns Ec2."""
        snap = snapshot(tmp_path, dict([attached("x.amazonaws.com", "AWSServiceRoleForEc2X",
                                                 "/aws-service-role/Recorded")]))
        rows, problems, notes = slr.build(policy_documents(tmp_path), snap, conflicts={}, docs=docs(
            statement("AWSServiceRoleForEC2X", "x.amazonaws.com", "Documented")))
        assert problems == []
        assert [(r.role, r.source, r.policies) for r in rows] == [
            ("AWSServiceRoleForEc2X", "recording", ("/aws-service-role/Recorded",))]
        assert any("the documentation names AWSServiceRoleForEC2X" in note for note in notes)

    def test_a_row_named_without_a_recorded_create_passes_its_own_check(self, tmp_path):
        """A recording that refused a suffix but named no role leaves the docs row's suffix unknown."""
        snap = snapshot(tmp_path, dict([suffix_refused("x.amazonaws.com")]))
        documents = policy_documents(tmp_path)
        rows, problems, _ = slr.build(documents, snap, conflicts={}, docs=docs(
            statement("AWSServiceRoleForX", "x.amazonaws.com")))
        assert problems == []
        assert [(r.role, r.suffix, r.source) for r in rows] == [("AWSServiceRoleForX", slr.SUFFIX_UNKNOWN, "docs")]
        tsv = write(tmp_path, "table.tsv", slr.render(rows))
        assert slr.check(tsv, documents, docs=docs(statement("AWSServiceRoleForX", "x.amazonaws.com"))) == []

    def test_a_policy_document_outranks_the_documentation_name(self, tmp_path):
        """A role ARN is data AWS's own policies act on: CloudWatch Logs' page says
        AWSServiceRoleForLogDelivery trusts logs.amazonaws.com, AWS's policies put it under
        delivery.logs.amazonaws.com."""
        documents = policy_documents(tmp_path, "arn:aws:iam::*:role/aws-service-role/"
                                               "delivery.logs.amazonaws.com/AWSServiceRoleForLogDelivery")
        rows, problems, notes = slr.build(documents, None, conflicts={}, docs=docs(
            statement("AWSServiceRoleForLogDelivery", "logs.amazonaws.com")))
        assert problems == []
        assert [(r.principal, r.source) for r in rows] == [("delivery.logs.amazonaws.com", "policy-documents")]
        assert any("logs.amazonaws.com: its docs evidence names AWSServiceRoleForLogDelivery" in note
                   for note in notes)

    def test_a_principal_whose_stronger_name_collides_takes_its_documented_one(self, tmp_path):
        """maintenance.elasticbeanstalk's policy document names the parent's role, its page its own."""
        documents = policy_documents(
            tmp_path, "arn:aws:iam::*:role/aws-service-role/maintenance.elasticbeanstalk.amazonaws.com/"
                      "AWSServiceRoleForElasticBeanstalk")
        snap = snapshot(tmp_path, dict([lifecycle("elasticbeanstalk.amazonaws.com",
                                                  "AWSServiceRoleForElasticBeanstalk")]))
        rows, problems, _ = slr.build(documents, snap, conflicts={}, docs=docs(statement(
            "AWSServiceRoleForElasticBeanstalkMaintenance", "maintenance.elasticbeanstalk.amazonaws.com")))
        assert problems == []
        assert [(r.principal, r.role, r.source) for r in rows] == [
            ("elasticbeanstalk.amazonaws.com", "AWSServiceRoleForElasticBeanstalk", "recording"),
            ("maintenance.elasticbeanstalk.amazonaws.com", "AWSServiceRoleForElasticBeanstalkMaintenance", "docs")]

    def test_a_documented_name_another_principal_owns_falls_back_to_the_derived_one(self, tmp_path):
        """DocumentDB's page says AWSServiceRoleForRDS trusts docdb.amazonaws.com."""
        snap = snapshot(tmp_path, dict([lifecycle("rds.amazonaws.com", "AWSServiceRoleForRDS")]))
        rows, problems, notes = slr.build(policy_documents(tmp_path), snap, conflicts={}, docs=docs(
            statement("AWSServiceRoleForRDS", "docdb.amazonaws.com")))
        assert problems == []
        assert [r.principal for r in rows] == ["rds.amazonaws.com"]
        assert any("docdb.amazonaws.com" in note and "derived fallback" in note for note in notes)

    def test_a_docs_row_disagreeing_with_the_documentation_is_caught(self, tmp_path):
        tsv = table(tmp_path, ROW("x.amazonaws.com", "AWSServiceRoleForEdited", "unknown", "docs"))
        problems = slr.check(tsv, policy_documents(tmp_path),
                             docs=docs(statement("AWSServiceRoleForReal", "x.amazonaws.com")))
        assert any("the vendored documentation says AWSServiceRoleForReal" in problem for problem in problems)

    def test_a_docs_row_the_documentation_no_longer_names_is_caught(self, tmp_path):
        tsv = table(tmp_path, ROW("x.amazonaws.com", "AWSServiceRoleForX", "unknown", "docs"))
        problems = slr.check(tsv, policy_documents(tmp_path), docs={})
        assert any("no longer names its role" in problem for problem in problems)

    def test_a_documented_service_missing_from_the_table_is_caught(self, tmp_path):
        problems = slr.check(table(tmp_path), policy_documents(tmp_path),
                             docs=docs(statement("AWSServiceRoleForX", "x.amazonaws.com")))
        assert any("is in the vendored documentation" in problem and "but not in the table" in problem
                   for problem in problems)


class TestEmulator:
    """AWS's emulator's table names roles the other sources name without a principal: the OpenSearch
    Service developer guide calls AWSServiceRoleForAmazonElasticsearchService only a legacy role, and the
    emulator gives it to es.amazonaws.com."""

    def test_a_principal_only_the_emulator_names_is_an_emulator_row_with_its_documented_policy(self, tmp_path):
        rows, problems, _ = slr.build(policy_documents(tmp_path), None, conflicts={}, docs=docs(
            statement("AWSServiceRoleForX", ["x.amazonaws.com", "y.amazonaws.com"], "XServiceRolePolicy")),
            emulator={"x.amazonaws.com": "AWSServiceRoleForX"})
        assert problems == []
        assert [(r.principal, r.role, r.suffix, r.source, r.policies) for r in rows] == [
            ("x.amazonaws.com", "AWSServiceRoleForX", slr.SUFFIX_UNKNOWN, "emulator",
             ("/aws-service-role/XServiceRolePolicy",))]

    def test_the_documentation_outranks_the_emulator(self, tmp_path):
        rows, problems, notes = slr.build(policy_documents(tmp_path), None, conflicts={}, docs=docs(
            statement("AWSServiceRoleForDocumented", "x.amazonaws.com")),
            emulator={"x.amazonaws.com": "AWSServiceRoleForEmulated"})
        assert problems == []
        assert [(r.role, r.source) for r in rows] == [("AWSServiceRoleForDocumented", "docs")]
        assert any("AWS's emulator names AWSServiceRoleForEmulated" in note for note in notes)

    def test_an_emulated_name_another_principal_owns_falls_back_to_the_derived_one(self, tmp_path):
        snap = snapshot(tmp_path, dict([lifecycle("x.amazonaws.com", "AWSServiceRoleForX")]))
        rows, problems, notes = slr.build(policy_documents(tmp_path), snap, conflicts={}, docs={},
                                          emulator={"y.amazonaws.com": "AWSServiceRoleForX"})
        assert problems == []
        assert [r.principal for r in rows] == ["x.amazonaws.com"]
        assert any("y.amazonaws.com: its emulator evidence" in note and "derived fallback" in note
                   for note in notes)

    def test_an_emulator_row_round_trips_through_its_check(self, tmp_path):
        emulator = {"x.amazonaws.com": "AWSServiceRoleForX"}
        documents = policy_documents(tmp_path)
        rows, _, _ = slr.build(documents, None, conflicts={}, docs={}, emulator=emulator)
        tsv = write(tmp_path, "table.tsv", slr.render(rows))
        assert slr.check(tsv, documents, docs={}, emulator=emulator) == []

    def test_an_emulator_row_the_emulator_no_longer_names_or_names_otherwise_is_caught(self, tmp_path):
        tsv = table(tmp_path, ROW("x.amazonaws.com", "AWSServiceRoleForX", "unknown", "emulator"))
        assert any("no longer names its role" in problem
                   for problem in slr.check(tsv, policy_documents(tmp_path), docs={}, emulator={}))
        problems = slr.check(tsv, policy_documents(tmp_path), docs={},
                             emulator={"x.amazonaws.com": "AWSServiceRoleForOther"})
        assert any("AWS's emulator says AWSServiceRoleForOther" in problem for problem in problems)

    def test_an_emulated_service_missing_from_the_table_is_caught(self, tmp_path):
        problems = slr.check(table(tmp_path), policy_documents(tmp_path), docs={},
                             emulator={"x.amazonaws.com": "AWSServiceRoleForX"})
        assert any("is in the vendored table of AWS's emulator" in problem for problem in problems)

    def test_the_vendored_table_is_read_by_principal(self, tmp_path):
        path = write(tmp_path, "emulator.json", json.dumps({"_source": {}, "roles": {
            "es.amazonaws.com": "AWSServiceRoleForAmazonElasticsearchService"}}))
        assert slr.load_emulator(path) == {"es.amazonaws.com": "AWSServiceRoleForAmazonElasticsearchService"}
        assert slr.load_emulator(tmp_path / "absent.json") == {}


class TestSnapshotFingerprint:
    """
    A digest in the header names the snapshot the vendored recordings were copied from, so the
    next fetch is a diff against a known source rather than an act of faith.
    """

    def test_the_header_records_the_digest_of_the_snapshot_it_was_built_from(self, tmp_path):
        snap = snapshot(tmp_path, dict([lifecycle("x.amazonaws.com", "AWSServiceRoleForX")]))
        rows, _, _ = slr.build(policy_documents(tmp_path), snap, conflicts={}, docs={})
        digest = slr.snapshot_fingerprint(snap.read_bytes())
        assert len(digest) == 64
        assert f"recordings: {digest} " in slr.render(rows, digest)

    def test_a_different_snapshot_gives_a_different_digest(self, tmp_path):
        one = snapshot(tmp_path, dict([lifecycle("x.amazonaws.com", "AWSServiceRoleForX")]))
        two = write(tmp_path, "other.json", one.read_text() + " ")
        assert slr.snapshot_fingerprint(one.read_bytes()) != slr.snapshot_fingerprint(two.read_bytes())

    def test_no_snapshot_is_recorded_as_none_rather_than_a_made_up_digest(self):
        assert slr.recordings_digest(Path("/nonexistent/recordings.json")) == "none"

    def test_the_digest_is_read_back_out_of_a_table(self, tmp_path):
        digest = "a" * 64
        tsv = table(tmp_path, ROW("a.amazonaws.com", "AWSServiceRoleForA", "unknown", "docs"),
                    recordings=digest)
        assert slr.fingerprint_in(tsv) == digest

    def test_a_table_that_lost_its_recordings_line_is_caught(self, tmp_path):
        tsv = write(tmp_path, "nodigest.tsv",
                    "# generated\n"
                    + ROW("a.amazonaws.com", "AWSServiceRoleForA", "unknown", "policy-documents")
                    + "\n")
        documents = policy_documents(
            tmp_path, "arn:aws:iam::*:role/aws-service-role/a.amazonaws.com/AWSServiceRoleForA")
        problems = slr.check(tsv, documents, docs={})
        assert any("no `recordings:` line" in problem for problem in problems)

    def test_recording_rows_with_no_snapshot_recorded_is_caught(self, tmp_path):
        """Otherwise the suffix column rests on a source the table does not name."""
        tsv = table(tmp_path,
                    ROW("a.amazonaws.com", "AWSServiceRoleForA", "refused", "recording"),
                    recordings="none")
        problems = slr.check(tsv, policy_documents(tmp_path), docs={})
        assert any("built from no snapshot" in problem for problem in problems)


class TestPolicyExtraction:
    """The policies column: what the recorded ListAttachedRolePolicies returned after each create."""

    def test_the_recorded_policy_is_read_as_its_path_and_name(self, tmp_path):
        path = snapshot(tmp_path, dict([attached("ecs.amazonaws.com", "AWSServiceRoleForECS",
                                                 "/aws-service-role/AmazonECSServiceRolePolicy")]))
        assert slr.policies_from_snapshot(path) == (
            {"ecs.amazonaws.com": ("/aws-service-role/AmazonECSServiceRolePolicy",)}, [])

    def test_a_create_recorded_with_no_attached_policy_records_none(self, tmp_path):
        path = snapshot(tmp_path, dict([attached("ecs.amazonaws.com", "AWSServiceRoleForECS")]))
        assert slr.policies_from_snapshot(path) == ({"ecs.amazonaws.com": ()}, [])

    def test_two_recordings_that_disagree_are_a_problem_rather_than_a_choice(self, tmp_path):
        key, plain = attached("ecs.amazonaws.com", "AWSServiceRoleForECS", "/aws-service-role/One")
        suffixed_key, suffixed = with_suffix("ecs.amazonaws.com", "AWSServiceRoleForECS_<suffix>")
        suffixed["recorded-content"]["attached-role-policies"] = {"AttachedPolicies": [
            {"PolicyName": "Two", "PolicyArn": "arn:<partition>:iam::aws:policy/aws-service-role/Two"}]}
        _, problems = slr.policies_from_snapshot(snapshot(tmp_path, {key: plain, suffixed_key: suffixed}))
        assert any("one recording attaches" in problem for problem in problems)

    def test_an_attached_policy_that_is_not_aws_managed_is_a_problem(self, tmp_path):
        key, value = lifecycle("ecs.amazonaws.com", "AWSServiceRoleForECS")
        value["recorded-content"]["attached-role-policies"] = {"AttachedPolicies": [
            {"PolicyName": "Mine", "PolicyArn": "arn:<partition>:iam::111122223333:policy/Mine"}]}
        _, problems = slr.policies_from_snapshot(snapshot(tmp_path, {key: value}))
        assert any("not an AWS managed policy ARN" in problem for problem in problems)

    def test_a_row_neither_a_recording_nor_the_documentation_covers_carries_no_policy(self, tmp_path):
        documents = policy_documents(
            tmp_path, "arn:aws:iam::*:role/aws-service-role/aaa.amazonaws.com/AWSServiceRoleForAaa")
        snap = snapshot(tmp_path, dict([attached("ecs.amazonaws.com", "AWSServiceRoleForECS",
                                                 "/aws-service-role/AmazonECSServiceRolePolicy")]))
        rows, problems, _notes = slr.build(documents, snap, conflicts={}, docs={})
        assert problems == []
        assert [(r.principal, r.policies) for r in rows] == [
            ("aaa.amazonaws.com", ()),
            ("ecs.amazonaws.com", ("/aws-service-role/AmazonECSServiceRolePolicy",))]


class TestCheckAgainstTheRecordings:
    """With the vendored recordings, the gate rebuilds the table and holds every row to it."""

    def built(self, tmp_path: Path) -> tuple[Path, Path, Path]:
        documents = policy_documents(
            tmp_path, "arn:aws:iam::*:role/aws-service-role/aaa.amazonaws.com/AWSServiceRoleForAaa")
        recordings = vendored(tmp_path, dict([attached("ecs.amazonaws.com", "AWSServiceRoleForECS",
                                                       "/aws-service-role/AmazonECSServiceRolePolicy")]))
        rows, _p, _n = slr.build(documents, recordings, conflicts={}, docs={})
        tsv = write(tmp_path, "table.tsv", slr.render(rows, slr.recordings_digest(recordings)))
        return tsv, documents, recordings

    def test_a_table_rebuilt_from_the_recordings_has_no_problems(self, tmp_path):
        tsv, documents, recordings = self.built(tmp_path)
        assert slr.check(tsv, documents, docs={}, recordings=recordings) == []

    def test_a_hand_edited_policy_is_caught(self, tmp_path):
        tsv, documents, recordings = self.built(tmp_path)
        tsv.write_text(tsv.read_text().replace("AmazonECSServiceRolePolicy", "AdministratorAccess"))
        problems = slr.check(tsv, documents, docs={}, recordings=recordings)
        assert any(problem.startswith("ecs.amazonaws.com:") for problem in problems)

    def test_policies_on_a_row_that_is_not_a_recording_are_held_to_the_documentation(self, tmp_path):
        documents = policy_documents(
            tmp_path, "arn:aws:iam::*:role/aws-service-role/aaa.amazonaws.com/AWSServiceRoleForAaa")
        tsv = table(tmp_path, ROW("aaa.amazonaws.com", "AWSServiceRoleForAaa", "unknown",
                                  "policy-documents", "/aws-service-role/SomePolicy"))
        problems = slr.check(tsv, documents, docs={})
        assert any("where the documentation names none" in problem for problem in problems)
        documented = docs(statement("AWSServiceRoleForAaa", "aaa.amazonaws.com", "SomePolicy"))
        assert slr.check(tsv, documents, docs=documented) == []

    def test_missing_recordings_say_how_to_fetch_them(self, tmp_path):
        tsv, documents, recordings = self.built(tmp_path)
        problems = slr.check(tsv, documents, docs={}, recordings=tmp_path / "absent.json")
        assert len(problems) == 1
        assert "slr-fetch" in problems[0]

    def test_a_table_naming_another_snapshot_is_caught(self, tmp_path):
        tsv, documents, recordings = self.built(tmp_path)
        tsv.write_text(tsv.read_text().replace(slr.recordings_digest(recordings), "c" * 64))
        problems = slr.check(tsv, documents, docs={}, recordings=recordings)
        assert any("was copied from" in problem for problem in problems)


class TestVendoring:
    """--fetch copies the snapshot's AWS-validated service-role tests unchanged; --verify compares."""

    def upstream(self, tmp_path: Path) -> tuple[Path, Path]:
        recorded = dict([attached("ecs.amazonaws.com", "AWSServiceRoleForECS",
                                  "/aws-service-role/AmazonECSServiceRolePolicy"),
                         suffix_refused("ecs.amazonaws.com"),
                         lifecycle("acm.amazonaws.com", "AWSServiceRoleForCertificateManager")])
        other = "tests/aws/services/iam/test_iam.py::T::test_service_specific_credential_lifecycle[codecommit.amazonaws.com]"
        snap = snapshot(tmp_path, {**recorded, other: {"recorded-content": {}}})
        validation = {key: {"last_validated_date": "2025-03-13T08:30:00+00:00"} for key in recorded}
        # acm's create was never validated against AWS.
        del validation[lifecycle("acm.amazonaws.com", "x")[0]]
        validation[other] = {"last_validated_date": "2025-03-13T08:30:00+00:00"}
        return snap, write(tmp_path, "validation.json", json.dumps(validation))

    def test_only_validated_service_role_tests_are_copied_and_unchanged(self, tmp_path):
        snap, validation = self.upstream(tmp_path)
        upstream = json.loads(snap.read_text())
        recordings, notes = slr.select_recordings(upstream, json.loads(validation.read_text()), "d" * 64)
        copied = {key for key in recordings if key != slr.SOURCE_KEY}
        assert copied == {lifecycle("ecs.amazonaws.com", "x")[0], suffix_refused("ecs.amazonaws.com")[0]}
        assert all(recordings[key] == upstream[key] for key in copied)
        assert recordings[slr.SOURCE_KEY]["sha256"] == "d" * 64
        assert set(recordings[slr.SOURCE_KEY]["validated"]) == copied
        assert any("acm.amazonaws.com" in note for note in notes)

    def test_fetch_writes_the_recordings_and_the_table_check_then_passes(self, tmp_path):
        snap, validation = self.upstream(tmp_path)
        documents = policy_documents(tmp_path)
        recordings, tsv = tmp_path / "vendored.json", tmp_path / "table.tsv"
        common = ["--snapshot", str(snap), "--validation", str(validation), "--recordings", str(recordings),
                  "--table", str(tsv), "--policy-documents", str(documents)]
        assert slr.main(["--fetch", *common]) == 0
        assert slr.recordings_digest(recordings) == slr.snapshot_fingerprint(snap.read_bytes())
        written = {r.principal: (r.source, r.policies) for r in slr.parse_table(tsv)}
        assert written["ecs.amazonaws.com"] == ("recording", ("/aws-service-role/AmazonECSServiceRolePolicy",))
        # The real documented and emulated rows come along, as they do for the real table.
        assert slr.check(tsv, documents, recordings=recordings, emulator=slr.load_emulator(slr.EMULATOR)) == []

    def test_verify_fails_once_the_snapshot_moves(self, tmp_path):
        snap, validation = self.upstream(tmp_path)
        recordings = tmp_path / "vendored.json"
        common = ["--snapshot", str(snap), "--validation", str(validation), "--recordings", str(recordings),
                  "--table", str(tmp_path / "table.tsv"), "--policy-documents", str(policy_documents(tmp_path))]
        assert slr.main(["--fetch", *common]) == 0
        assert slr.main(["--verify", *common]) == 0
        snap.write_text(snap.read_text().replace("AmazonECSServiceRolePolicy", "AmazonECSServiceRolePolicyV2"))
        assert slr.main(["--verify", *common]) == 1

    def test_verify_ignores_a_change_to_another_test_of_the_snapshot(self, tmp_path):
        """The digest covers the whole upstream file, so it moves with tests nothing here copies."""
        snap, validation = self.upstream(tmp_path)
        recordings = tmp_path / "vendored.json"
        common = ["--snapshot", str(snap), "--validation", str(validation), "--recordings", str(recordings),
                  "--table", str(tmp_path / "table.tsv"), "--policy-documents", str(policy_documents(tmp_path))]
        assert slr.main(["--fetch", *common]) == 0
        upstream = json.loads(snap.read_text())
        other = next(key for key in upstream if "specific_credential" in key)
        upstream[other] = {"recorded-content": {"changed": True}}
        snap.write_text(json.dumps(upstream))
        assert slr.main(["--verify", *common]) == 0

    def test_adopting_fetched_documentation_replaces_the_vendored_file_and_the_table(self, tmp_path):
        tsv, documents, vendored_docs = tmp_path / "table.tsv", policy_documents(tmp_path), tmp_path / "docs.json"
        vendored_docs.write_text(json.dumps(docs()))
        fetched = write(tmp_path, "docs.json.fetched",
                        json.dumps(docs(statement("AWSServiceRoleForX", "x.amazonaws.com"))))
        common = ["--table", str(tsv), "--policy-documents", str(documents), "--docs", str(vendored_docs),
                  "--recordings", str(vendored(tmp_path, {}))]
        assert slr.main(["--adopt-docs", str(fetched), *common]) == 0
        assert not fetched.exists()
        assert json.loads(vendored_docs.read_text()) == docs(statement("AWSServiceRoleForX", "x.amazonaws.com"))
        assert ("x.amazonaws.com", "AWSServiceRoleForX") in {(r.principal, r.role) for r in slr.parse_table(tsv)}

    def test_fetched_documentation_the_table_cannot_be_built_from_changes_neither_file(self, tmp_path):
        tsv, vendored_docs = tmp_path / "table.tsv", tmp_path / "docs.json"
        vendored_docs.write_text(json.dumps(docs()))
        common = ["--table", str(tsv), "--docs", str(vendored_docs), "--recordings", str(vendored(tmp_path, {}))]
        first = write(tmp_path, "first.fetched", json.dumps(docs()))
        assert slr.main(["--adopt-docs", str(first), "--policy-documents", str(policy_documents(tmp_path)),
                         *common]) == 0
        before = (vendored_docs.read_text(), tsv.read_text())
        # Two principals claiming one role on equal evidence is a problem the table is not written with.
        colliding = write(tmp_path, "colliding.json", json.dumps({"P": [
            {"Resource": "arn:aws:iam::*:role/aws-service-role/one.amazonaws.com/AWSServiceRoleForShared"},
            {"Resource": "arn:aws:iam::*:role/aws-service-role/two.amazonaws.com/AWSServiceRoleForShared"}]}))
        fetched = write(tmp_path, "docs.json.fetched",
                        json.dumps(docs(statement("AWSServiceRoleForX", "x.amazonaws.com"))))
        assert slr.main(["--adopt-docs", str(fetched), "--policy-documents", str(colliding), *common]) == 1
        assert (vendored_docs.read_text(), tsv.read_text()) == before
        assert not fetched.exists()

    def test_a_fetch_the_table_cannot_be_built_from_changes_neither_file(self, tmp_path):
        snap, validation = self.upstream(tmp_path)
        recordings, tsv = tmp_path / "vendored.json", tmp_path / "table.tsv"
        common = ["--snapshot", str(snap), "--validation", str(validation), "--recordings", str(recordings),
                  "--table", str(tsv), "--policy-documents", str(policy_documents(tmp_path))]
        assert slr.main(["--fetch", *common]) == 0
        before = (recordings.read_text(), tsv.read_text())

        # The suffix-refused recording of the same principal now names another policy.
        upstream = json.loads(snap.read_text())
        refused = suffix_refused("ecs.amazonaws.com")[0]
        upstream[refused]["recorded-content"]["attached-role-policies"] = {"AttachedPolicies": [
            {"PolicyName": "Other", "PolicyArn": "arn:<partition>:iam::aws:policy/aws-service-role/Other"}]}
        snap.write_text(json.dumps(upstream))

        assert slr.main(["--fetch", *common]) == 1
        assert (recordings.read_text(), tsv.read_text()) == before
        assert not recordings.with_name(recordings.name + ".fetched").exists()
