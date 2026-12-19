"""Tests for regen_managed_policies.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json
import subprocess
import urllib.error
from pathlib import Path

import pytest

import regen_managed_policies as m

# Read before the autouse fixture below narrows it for the fixture dataset.
REAL_RETAINED = m.RETAINED

READ_ONLY = {"Statement": [{"Action": "s3:Get*", "Effect": "Allow", "Resource": "*"}], "Version": "2012-10-17"}
SERVICE_ROLE = {"Statement": [{"Action": "ec2:Describe*", "Effect": "Allow", "Resource": "*"}], "Version": "2012-10-17"}
NEW_POLICY = {"Statement": [{"Action": "sqs:*", "Effect": "Allow", "Resource": "*"}], "Version": "2012-10-17"}
LEGACY = {"Statement": [{"Action": "lambda:*", "Effect": "Allow", "Resource": "*"}], "Version": "2012-10-17"}


def write_dataset(root: Path, policies: list[dict], documents: dict[str, dict]) -> Path:
    (root / "aws/managedpolicies").mkdir(parents=True)
    (root / "aws/managed_policies.json").write_text(json.dumps({"policies": policies}))
    for name, document in documents.items():
        (root / f"aws/managedpolicies/{name}.json").write_text(json.dumps({"name": name, "document": document}))
    return root


def policy(name: str, path: str = "/", version: str = "v1", created: str = "2020-01-01T00:00:00+00:00",
           updated: str | None = "2020-01-01T00:00:00+00:00", deprecated: bool = False) -> dict:
    return {"name": name, "arn": None if deprecated else f"arn:aws:iam::aws:policy{path}{name}",
            "version": version, "createdate": created, "updatedate": updated, "deprecated": deprecated}


@pytest.fixture(autouse=True)
def retained_fixture_policy(monkeypatch):
    # The fixture dataset models one retained policy; the real list names policies it does not carry.
    monkeypatch.setattr(m, "RETAINED", ("AWSLambdaFullAccess",))


@pytest.fixture(autouse=True)
def no_network(monkeypatch):
    # A regeneration reads the reference page of every policy new to the catalog; keep that local.
    def offline(request, timeout):
        raise urllib.error.URLError("network disabled in tests")

    monkeypatch.setattr(m.urllib.request, "urlopen", offline)


@pytest.fixture
def dataset(tmp_path: Path) -> Path:
    return write_dataset(tmp_path / "iam-dataset", [
        policy("AmazonS3ReadOnlyAccess", version="v3", created="2023-08-10T21:31:39+00:00",
               updated="2023-08-10T21:31:39+00:00"),
        policy("AmazonEC2RoleforSSM", path="/service-role/"),
        policy("AWSLambdaFullAccess", version="v8", created="2017-11-27T23:22:38Z", updated=None, deprecated=True),
        policy("RetiredPolicy", deprecated=True),
    ], {"AmazonS3ReadOnlyAccess": READ_ONLY, "AmazonEC2RoleforSSM": SERVICE_ROLE,
        "AWSLambdaFullAccess": LEGACY, "RetiredPolicy": LEGACY})


@pytest.fixture
def vendored(tmp_path: Path) -> Path:
    resources = tmp_path / "resources"
    resources.mkdir()
    catalog = [{"name": "AWSLambdaFullAccess", "path": "/"},
               {"name": "AmazonEC2RoleforSSM", "path": "/service-role/"},
               {"name": "AmazonS3ReadOnlyAccess", "path": "/", "description": "Provides read only access to S3."}]
    versions = {"AWSLambdaFullAccess": {"defaultVersionId": "v8", "createDate": "2015-02-06T18:40:00Z",
                                        "updateDate": "2017-11-27T23:22:38Z"},
                "AmazonEC2RoleforSSM": {"defaultVersionId": "v1", "updateDate": "2020-01-01T00:00:00Z"},
                "AmazonS3ReadOnlyAccess": {"defaultVersionId": "v3", "createDate": "2015-02-06T18:40:00Z",
                                           "updateDate": "2023-08-10T21:31:39Z"}}
    documents = {"AWSLambdaFullAccess": LEGACY, "AmazonEC2RoleforSSM": SERVICE_ROLE, "AmazonS3ReadOnlyAccess": READ_ONLY}
    for name, text in m.render(catalog, documents, versions).items():
        (resources / name).write_text(text)
    return resources


def generate(dataset: Path, resources: Path, fetch=None) -> dict[str, str]:
    catalog, _, versions = m.read_vendored(resources)
    return m.render(*m.build(dataset, catalog, versions, fetch))


# --------------------------------------------------------------------------- #
# Parsers
# --------------------------------------------------------------------------- #
def test_name_and_path_split_the_arn():
    assert m.name_and_path("arn:aws:iam::aws:policy/service-role/AmazonEC2RoleforSSM") == (
        "AmazonEC2RoleforSSM", "/service-role/")
    assert m.name_and_path("arn:aws:iam::aws:policy/AdministratorAccess") == ("AdministratorAccess", "/")


def test_instant_normalises_offsets_to_z():
    assert m.instant("2026-02-12T17:57:39+00:00") == "2026-02-12T17:57:39Z"
    assert m.instant("2017-11-27T23:22:38Z") == "2017-11-27T23:22:38Z"
    assert m.instant(None) is None


def test_creation_time_is_read_from_the_reference_page():
    html = "<p><b>Creation time</b> : February 06, 2015, 18:40 UTC </p><p>Edited time: August 10, 2023, 21:31 UTC</p>"
    assert m.parse_creation_time(html) == "2015-02-06T18:40:00Z"
    assert m.parse_creation_time("<p>no dates here</p>") is None


def test_an_unreadable_reference_page_leaves_the_policy_undated(monkeypatch, capsys):
    def not_found(request, timeout):
        raise urllib.error.HTTPError(request.full_url, 404, "Not Found", None, None)

    monkeypatch.setattr(m.urllib.request, "urlopen", not_found)
    assert m.fetch_creation_time("RetiredPolicy") is None
    assert "no creation date for RetiredPolicy" in capsys.readouterr().err


def test_attachability_is_read_from_the_reference_page():
    refused = ("<p>This policy is attached to a service-linked role that allows the service to perform actions on\n"
               " your behalf. You cannot attach this policy to your users, groups, or roles.</p>")
    allowed = "<h2>Using this policy</h2><p>You can attach AmazonS3ReadOnlyAccess to your users, groups, and roles.</p>"
    assert m.parse_attachability(refused) is False
    assert m.parse_attachability(allowed) is True
    assert m.parse_attachability("<p>Nothing about attaching here</p>") is None


def test_an_unreadable_reference_page_leaves_the_attachability_unknown(monkeypatch, capsys):
    def not_found(request, timeout):
        raise urllib.error.HTTPError(request.full_url, 404, "Not Found", None, None)

    monkeypatch.setattr(m.urllib.request, "urlopen", not_found)
    assert m.fetch_attachability("RetiredPolicy") is None
    assert "no attachability for RetiredPolicy" in capsys.readouterr().err


def test_catalog_round_trips_through_render_and_parse():
    catalog = [{"name": "A", "path": "/"}, {"name": "B", "path": "/x/", "description": 'Says "hi".'},
               {"name": "C", "path": "/aws-service-role/", "attachable": False},
               {"name": "D", "path": "/aws-service-role/", "attachable": False, "description": "Linked."}]
    rendered = m.render_catalog(catalog)
    assert rendered.startswith(m.HEADER)
    assert m.parse_catalog(rendered) == catalog


# --------------------------------------------------------------------------- #
# Generation
# --------------------------------------------------------------------------- #
def test_regeneration_reproduces_the_vendored_files(dataset: Path, vendored: Path):
    for name, text in generate(dataset, vendored).items():
        assert (vendored / name).read_text() == text, name


def test_deprecated_policies_leave_the_catalog_except_the_retained_ones(dataset: Path, vendored: Path):
    catalog, documents, _ = m.build(dataset, *m.read_vendored(vendored)[::2])
    names = [entry["name"] for entry in catalog]
    assert "RetiredPolicy" not in names
    assert "AWSLambdaFullAccess" in names
    assert documents["AWSLambdaFullAccess"] == LEGACY


def test_a_new_v1_policy_takes_the_dataset_date_as_its_creation_date(tmp_path: Path, vendored: Path):
    dataset = write_dataset(tmp_path / "ds", [
        policy("AmazonS3ReadOnlyAccess", version="v3", updated="2023-08-10T21:31:39+00:00"),
        policy("AmazonEC2RoleforSSM", path="/service-role/"),
        policy("AWSLambdaFullAccess", version="v8", created="2017-11-27T23:22:38Z", updated=None, deprecated=True),
        policy("AmazonSQSFullAccess", created="2026-09-01T10:00:00+00:00", updated="2026-09-01T10:00:00+00:00"),
    ], {"AmazonS3ReadOnlyAccess": READ_ONLY, "AmazonEC2RoleforSSM": SERVICE_ROLE,
        "AWSLambdaFullAccess": LEGACY, "AmazonSQSFullAccess": NEW_POLICY})
    versions = json.loads(generate(dataset, vendored)[m.VERSIONS])
    assert versions["AmazonSQSFullAccess"] == {"defaultVersionId": "v1", "createDate": "2026-09-01T10:00:00Z",
                                               "updateDate": "2026-09-01T10:00:00Z"}


def test_a_new_policy_past_v1_gets_its_creation_date_only_from_the_reference_page(tmp_path: Path, vendored: Path):
    dataset = write_dataset(tmp_path / "ds", [
        policy("AmazonS3ReadOnlyAccess", version="v3", updated="2023-08-10T21:31:39+00:00"),
        policy("AmazonEC2RoleforSSM", path="/service-role/"),
        policy("AWSLambdaFullAccess", version="v8", created="2017-11-27T23:22:38Z", updated=None, deprecated=True),
        policy("AmazonSQSFullAccess", version="v2", updated="2026-09-01T10:00:00+00:00"),
    ], {"AmazonS3ReadOnlyAccess": READ_ONLY, "AmazonEC2RoleforSSM": SERVICE_ROLE,
        "AWSLambdaFullAccess": LEGACY, "AmazonSQSFullAccess": NEW_POLICY})
    offline = json.loads(generate(dataset, vendored)[m.VERSIONS])
    assert "createDate" not in offline["AmazonSQSFullAccess"]
    fetched = []
    online = json.loads(generate(dataset, vendored, lambda name: fetched.append(name) or "2014-11-11T00:00:00Z")[m.VERSIONS])
    assert fetched == ["AmazonSQSFullAccess"]
    assert online["AmazonSQSFullAccess"]["createDate"] == "2014-11-11T00:00:00Z"


def test_a_vendored_policy_past_v1_without_a_creation_date_is_filled_in_by_a_later_fetch(tmp_path: Path, vendored: Path):
    dataset = write_dataset(tmp_path / "ds", [
        policy("AmazonS3ReadOnlyAccess", version="v3", updated="2023-08-10T21:31:39+00:00"),
        policy("AmazonEC2RoleforSSM", path="/service-role/"),
        policy("AWSLambdaFullAccess", version="v8", created="2017-11-27T23:22:38Z", updated=None, deprecated=True),
        policy("AmazonSQSFullAccess", version="v2", updated="2026-09-01T10:00:00+00:00"),
    ], {"AmazonS3ReadOnlyAccess": READ_ONLY, "AmazonEC2RoleforSSM": SERVICE_ROLE,
        "AWSLambdaFullAccess": LEGACY, "AmazonSQSFullAccess": NEW_POLICY})
    for name, text in generate(dataset, vendored).items():
        (vendored / name).write_text(text)
    assert "createDate" not in json.loads((vendored / m.VERSIONS).read_text())["AmazonSQSFullAccess"]

    fetched = []
    online = json.loads(generate(dataset, vendored, lambda name: fetched.append(name) or "2014-11-11T00:00:00Z")[m.VERSIONS])
    assert fetched == ["AmazonSQSFullAccess"]
    assert online["AmazonSQSFullAccess"]["createDate"] == "2014-11-11T00:00:00Z"
    assert "createDate" not in online["AmazonEC2RoleforSSM"]


def test_a_document_or_version_change_is_picked_up_and_curated_fields_are_kept(tmp_path: Path, vendored: Path):
    revised = {"Statement": [{"Action": ["s3:Get*", "s3:List*"], "Effect": "Allow", "Resource": "*"}],
               "Version": "2012-10-17"}
    dataset = write_dataset(tmp_path / "ds", [
        policy("AmazonS3ReadOnlyAccess", version="v4", updated="2026-09-10T00:00:00+00:00"),
        policy("AmazonEC2RoleforSSM", path="/service-role/"),
        policy("AWSLambdaFullAccess", version="v8", created="2017-11-27T23:22:38Z", updated=None, deprecated=True),
    ], {"AmazonS3ReadOnlyAccess": revised, "AmazonEC2RoleforSSM": SERVICE_ROLE, "AWSLambdaFullAccess": LEGACY})
    out = generate(dataset, vendored)
    assert json.loads(out[m.DOCUMENTS])["AmazonS3ReadOnlyAccess"] == revised
    assert json.loads(out[m.VERSIONS])["AmazonS3ReadOnlyAccess"] == {
        "defaultVersionId": "v4", "createDate": "2015-02-06T18:40:00Z", "updateDate": "2026-09-10T00:00:00Z"}
    assert {"name": "AmazonS3ReadOnlyAccess", "path": "/", "description": "Provides read only access to S3."} in \
        m.parse_catalog(out[m.CATALOG])


def test_a_fetch_records_which_policies_cannot_be_attached(dataset: Path, vendored: Path):
    answers = {"AmazonEC2RoleforSSM": False, "AmazonS3ReadOnlyAccess": True, "AWSLambdaFullAccess": None}
    catalog, _, versions = m.read_vendored(vendored)
    fresh, _, _ = m.build(dataset, catalog, versions, fetch_attachable=answers.get, refetch_attachability=True)
    assert [entry.get("attachable", True) for entry in fresh] == [True, False, True]


def test_a_regeneration_reads_the_attachability_of_new_policies_only(tmp_path: Path, vendored: Path):
    dataset = write_dataset(tmp_path / "iam-dataset", [
        policy("AmazonS3ReadOnlyAccess", version="v3", created="2023-08-10T21:31:39+00:00",
               updated="2023-08-10T21:31:39+00:00"),
        policy("AmazonEC2RoleforSSM", path="/service-role/"),
        policy("AWSLambdaFullAccess", version="v8", created="2017-11-27T23:22:38Z", updated=None, deprecated=True),
        policy("NewServiceRolePolicy", path="/aws-service-role/"),
    ], {"AmazonS3ReadOnlyAccess": READ_ONLY, "AmazonEC2RoleforSSM": SERVICE_ROLE,
        "AWSLambdaFullAccess": LEGACY, "NewServiceRolePolicy": NEW_POLICY})
    asked = []

    def refused(name):
        asked.append(name)
        return False

    catalog, _, versions = m.read_vendored(vendored)
    fresh, _, _ = m.build(dataset, catalog, versions, fetch_attachable=refused)
    assert asked == ["NewServiceRolePolicy"]
    assert [entry["name"] for entry in fresh if entry.get("attachable") is False] == ["NewServiceRolePolicy"]


def test_a_recorded_attachability_survives_regeneration_and_an_unreadable_page(dataset: Path, vendored: Path):
    catalog, _, versions = m.read_vendored(vendored)
    catalog[1]["attachable"] = False
    without_fetch, _, _ = m.build(dataset, catalog, versions)
    unreadable, _, _ = m.build(dataset, catalog, versions, fetch_attachable=lambda name: None,
                               refetch_attachability=True)
    assert without_fetch[1]["attachable"] is False
    assert unreadable[1]["attachable"] is False
    assert "attachable" not in without_fetch[0] and "attachable" not in without_fetch[2]


def test_a_policy_with_no_document_fails_the_generation(tmp_path: Path, vendored: Path):
    dataset = write_dataset(tmp_path / "ds", [policy("AWSLambdaFullAccess", deprecated=True),
                                              policy("NoDocument")], {"AWSLambdaFullAccess": LEGACY})
    with pytest.raises(ValueError, match="no document for NoDocument"):
        generate(dataset, vendored)


# --------------------------------------------------------------------------- #
# The --check gate
# --------------------------------------------------------------------------- #
def test_check_passes_on_a_fresh_generation(dataset: Path, vendored: Path, capsys):
    assert m.main(["--check", "--dataset", str(dataset), "--resources", str(vendored)]) == 0
    assert "up to date (3 policies)" in capsys.readouterr().out


def test_check_fails_on_a_hand_edit(dataset: Path, vendored: Path, capsys):
    versions = json.loads((vendored / m.VERSIONS).read_text())
    versions["AmazonS3ReadOnlyAccess"]["defaultVersionId"] = "v9"
    (vendored / m.VERSIONS).write_text(m.render_versions(versions))
    assert m.main(["--check", "--dataset", str(dataset), "--resources", str(vendored)]) == 1
    assert "differ from a fresh generation" in capsys.readouterr().out


def test_a_failing_check_names_what_the_dataset_adds_removes_and_changes(dataset: Path, vendored: Path, capsys):
    policies = json.loads((dataset / "aws/managed_policies.json").read_text())["policies"]
    policies = [p for p in policies if p["name"] != "AmazonEC2RoleforSSM"] + [policy("BrandNewPolicy")]
    (dataset / "aws/managed_policies.json").write_text(json.dumps({"policies": policies}))
    (dataset / "aws/managedpolicies/BrandNewPolicy.json").write_text(
        json.dumps({"name": "BrandNewPolicy", "document": NEW_POLICY}))
    (dataset / "aws/managedpolicies/AmazonS3ReadOnlyAccess.json").write_text(
        json.dumps({"name": "AmazonS3ReadOnlyAccess", "document": NEW_POLICY}))

    assert m.main(["--check", "--dataset", str(dataset), "--resources", str(vendored)]) == 1

    out = capsys.readouterr().out
    assert "1 added, 1 removed, 1 changed" in out
    assert "added: BrandNewPolicy" in out
    assert "removed: AmazonEC2RoleforSSM" in out
    assert "changed: AmazonS3ReadOnlyAccess" in out


def test_a_failing_check_names_a_policy_whose_path_alone_changed(dataset: Path, vendored: Path, capsys):
    policies = json.loads((dataset / "aws/managed_policies.json").read_text())["policies"]
    for entry in policies:
        if entry["name"] == "AmazonEC2RoleforSSM":
            entry["arn"] = "arn:aws:iam::aws:policy/moved/AmazonEC2RoleforSSM"
    (dataset / "aws/managed_policies.json").write_text(json.dumps({"policies": policies}))

    assert m.main(["--check", "--dataset", str(dataset), "--resources", str(vendored)]) == 1

    out = capsys.readouterr().out
    assert "0 added, 0 removed, 1 changed" in out
    assert "changed: AmazonEC2RoleforSSM" in out


def test_a_dataset_that_is_not_its_own_checkout_has_no_commit(tmp_path: Path):
    repository = tmp_path / "repository"
    copied = repository / "local/aws/iam-dataset"
    copied.mkdir(parents=True)
    subprocess.run(["git", "init", "-q", str(repository)], check=True)
    subprocess.run(["git", "-C", str(repository), "-c", "user.name=t", "-c", "user.email=t@example.com",
                    "commit", "-q", "--allow-empty", "-m", "enclosing"], check=True)

    assert m.dataset_commit(copied) is None
    assert m.dataset_commit(repository) is not None


def test_the_retained_policies_include_every_deprecated_policy_floci_served():
    assert {"AWSLambdaFullAccess", "AWSIoTEventsFullAccess", "AWSIoTEventsReadOnlyAccess"} <= set(REAL_RETAINED)


def test_refresh_preserves_the_deprecated_sms_service_role_policy(tmp_path: Path, monkeypatch):
    monkeypatch.setattr(m, "RETAINED", REAL_RETAINED)
    name = "AWSServiceRoleForSMS"
    policies = [policy(other) for other in REAL_RETAINED if other != name]
    policies.append(policy(name, version="v10", created="2020-10-15T17:28:13Z", updated=None, deprecated=True))
    dataset = write_dataset(tmp_path, policies, {row["name"]: SERVICE_ROLE for row in policies})
    previous_entry = {"name": name, "path": "/aws-service-role/", "attachable": False}
    created = "2019-08-06T18:39:00Z"

    catalog, documents, versions = m.build(dataset, [previous_entry], {name: {"createDate": created}})

    assert previous_entry in catalog
    assert documents[name] == SERVICE_ROLE
    assert versions[name] == {"defaultVersionId": "v10", "createDate": created, "updateDate": "2020-10-15T17:28:13Z"}


def test_check_without_the_dataset_verifies_shape_only(tmp_path: Path, vendored: Path, capsys):
    assert m.main(["--check", "--dataset", str(tmp_path / "absent"), "--resources", str(vendored)]) == 0
    assert "shape verified only" in capsys.readouterr().out


def test_shape_check_catches_files_that_disagree(vendored: Path):
    documents = json.loads((vendored / m.DOCUMENTS).read_text())
    del documents["AmazonEC2RoleforSSM"]
    (vendored / m.DOCUMENTS).write_text(m.render_documents(documents))
    assert any("no entry for ['AmazonEC2RoleforSSM']" in p for p in m.self_check(vendored))


def test_shape_check_catches_malformed_values(vendored: Path):
    versions = json.loads((vendored / m.VERSIONS).read_text())
    versions["AmazonS3ReadOnlyAccess"]["defaultVersionId"] = "3"
    versions["AmazonEC2RoleforSSM"]["updateDate"] = "yesterday"
    (vendored / m.VERSIONS).write_text(m.render_versions(versions))
    problems = m.self_check(vendored)
    assert any("AmazonS3ReadOnlyAccess has a malformed defaultVersionId" in p for p in problems)
    assert any("AmazonEC2RoleforSSM.updateDate is not an ISO-8601 instant" in p for p in problems)


def test_shape_check_catches_an_entry_out_of_the_generated_layout(vendored: Path):
    text = (vendored / m.CATALOG).read_text().replace('    path: "/service-role/"\n', "    path: /service-role/\n")
    (vendored / m.CATALOG).write_text(text)
    assert any("do not have the generated layout" in p for p in m.self_check(vendored))


def test_shape_check_catches_content_outside_the_policy_entries(vendored: Path):
    with (vendored / m.CATALOG).open("a") as catalog:
        catalog.write("unclosed: [\n")
    assert any("content other than the generated header and policy entries" in p for p in m.self_check(vendored))


def test_the_vendored_catalog_passes_the_shape_check():
    assert m.self_check(m.RESOURCES) == []
