#!/usr/bin/env python3
"""Tests for fetch_rds_conditions.py, on pages in AWS's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_rds_conditions as f

ROWS = {
    "rds:DatabaseClass": "Filters access by the type of DB instance class",
    "rds:DatabaseName": "Filters access by the user-defined name of the database on the DB instance",
    "rds:MultiAz": "Filters access by the value that specifies whether the DB instance runs in multiple Availability "
                   "Zones. To indicate that the DB instance is using Multi-AZ, specify true",
    "rds:Piops": "Filters access by the value that contains the number of Provisioned IOPS (PIOPS) that the instance "
                 "supports. To indicate a DB instance that does not have PIOPS enabled, specify 0",
    "rds:StorageEncrypted": "Filters access by the value that specifies whether the DB instance storage should be "
                            "encrypted. To enforce storage encryption, specify true",
    "rds:StorageSize": "Filters access by the storage volume size (in GB)",
    "rds:Vpc": "Filters access by the value that specifies whether the DB instance runs in an Amazon Virtual Private "
               "Cloud (Amazon VPC). To indicate that the DB instance runs in an Amazon VPC, specify true",
    "rds:pg-tag/${TagKey}": "Filters access by the tag attached to a DB parameter group",
    "rds:req-tag/${TagKey}": "Filters access by the set of tag keys and values that can be used to tag a resource"}
INSTANCE = {"DBInstanceClass": "The name of the class.", "DBName": "The initial database name that you provided.",
            "MultiAZ": "Indicates.", "Iops": "The Provisioned IOPS.", "StorageEncrypted": "Indicates.",
            "AllocatedStorage": "The amount of storage in gibibytes (GiB) allocated.", "Port": "The port."}
REQUESTS = {"CreateDBInstance": [*INSTANCE], "DeleteDBInstance": ["DBInstanceIdentifier"],
            "CreateDBCluster": ["DBClusterInstanceClass", "DatabaseName", "Iops"],
            "CreateBlueGreenDeployment": ["TargetDBInstanceClass"], "ModifyDBInstance": ["DBInstanceClass", "Engine"],
            "CreateDBClusterGroup": ["DeletionProtection", "BackupRetentionPeriod"],
            "RestoreDBClusterGroupFromSnapshot": ["DeletionProtection", "BackupRetentionPeriod"]}
# The rows of the keys of a database cluster group, which the Service Reference lists on no DB instance.
GROUP_ROWS = {"rds:BackupRetentionPeriod": "Filters access by the backup retention period",
              "rds:DeletionProtection": "Filters access by the deletion protection setting"}
DELETION = {"Statement": [{"Effect": "Deny", "Action": ["rds:CreateDBClusterGroup",
                                                        "rds:RestoreDBClusterGroupFromSnapshot"],
                           "Resource": "*", "Condition": {"Bool": {"rds:DeletionProtection": "false"}}}]}
RETENTION = {"Statement": [{"Effect": "Deny", "Action": "rds:CreateDBClusterGroup", "Resource": "*",
                            "Condition": {"NumericLessThan": {"rds:BackupRetentionPeriod": 8}}}]}
GROUP_PAGE = (
    "<p><b>Require deletion protection on every new group.</b> The following policy denies a create or restore "
    "request that sets deletion protection to <code class=\"code\">false</code>. Amazon RDS evaluates an omitted "
    "setting as <code class=\"code\">false</code>, so the policy also denies a request that leaves the setting out."
    f"</p><pre class=\"programlisting\"><code class=\"json \">{json.dumps(DELETION)}</code></pre>"
    "<p><b>Require a minimum backup retention period.</b> A create request that leaves out <code class=\"code\">"
    "BackupRetentionPeriod</code> keeps backups for 1 day, but IAM evaluates the <code class=\"code\">"
    "rds:BackupRetentionPeriod</code> key as 7 for that request.</p><pre class=\"programlisting\"><code "
    f"class=\"json \">{json.dumps(RETENTION)}</code></pre>")
DOCUMENTED = {"StorageEncrypted": "<p>By default, it isn't encrypted.</p>",
              "Engine": "<p>The target Oracle DB engine when you convert a non-CDB to a CDB.</p>"}
MODEL = {
    "operations": {name: {"input": {"shape": name + "Message"}} for name in REQUESTS},
    "shapes": {"DBInstance": {"members": {name: {"documentation": f"<p>{doc}</p>"} for name, doc in INSTANCE.items()}},
               **{name + "Message": {"members": {member: {"documentation": DOCUMENTED.get(member, "")}
                                                 for member in members}} for name, members in REQUESTS.items()}}}
CREATE = {"Statement": [{"Effect": "Allow", "Action": ["rds:CreateDBInstance"], "Resource": [
    "arn:aws:rds:*:123456789012:db:test*", "arn:aws:rds:*:123456789012:subgrp:default"],
    "Condition": {"StringEquals": {"rds:DatabaseClass": "db.t2.micro"}}}]}
NOT_MULTI_AZ = {"Statement": [{"Effect": "Allow", "Action": "rds:CreateDBInstance", "Resource": "*",
                               "Condition": {"Bool": {"rds:MultiAz": False}}}]}


def pages(rows: dict[str, str] = ROWS) -> dict[str, str]:
    listed = [key for key in ROWS if "/" not in key]
    reference = {"Resources": [{"Name": "db", "ConditionKeys": ["aws:ResourceTag/${TagKey}", *listed]}], "Actions": [
        {"Name": "CreateDBInstance", "Resources": [{"Name": "db"}]},
        {"Name": "DeleteDBInstance", "Resources": [{"Name": "db"}]},
        {"Name": "CreateDBCluster", "ActionConditionKeys": ["rds:DatabaseClass", "rds:Piops"], "Resources": []},
        {"Name": "CreateBlueGreenDeployment", "Resources": [{"Name": "db"}]},
        {"Name": "CreateDBClusterGroup", "Resources": [],
         "ActionConditionKeys": ["rds:BackupRetentionPeriod", "rds:DeletionProtection"]},
        {"Name": "RestoreDBClusterGroupFromSnapshot", "Resources": [],
         "ActionConditionKeys": ["rds:DeletionProtection"]}]}
    return {
        f.KEYS_PAGE: "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>String</td></tr>"
                                         for key, row in {**rows, **GROUP_ROWS}.items()) + "</table>",
        f.REFERENCE: json.dumps(reference),
        f.CREATE_PAGE: f"<pre><code class=\"json\">{json.dumps(CREATE)}</code></pre>",
        f.CONDITIONS_PAGE: "<h3>Example 1: Grant permission to create a DB instance that uses a specific DB engine and "
                           f"isn't MultiAZ</h3><pre><code class=\"json\">{json.dumps(NOT_MULTI_AZ)}</code></pre>",
        f.VPC_PAGE: "<p>Your DB instance is in a virtual private cloud (VPC). A VPC is a network.</p>",
        f.CLUSTER_GROUP_PAGE: GROUP_PAGE}


def test_each_key_is_read_at_the_member_its_row_names():
    built = f.build(pages(), MODEL)
    assert {entry["key"]: entry["member"] for entry in built["storedKeys"]} == {
        "rds:DatabaseClass": "DBInstanceClass", "rds:DatabaseName": "DBName", "rds:MultiAz": "MultiAZ",
        "rds:Piops": "Iops", "rds:StorageEncrypted": "StorageEncrypted", "rds:StorageSize": "AllocatedStorage"}
    assert [entry.get("unset") for entry in built["storedKeys"] if entry["key"] == "rds:Piops"] == ["0"]
    read = {(entry["key"], entry["path"]): entry["operations"] for entry in built["keys"] if "path" in entry}
    # A cluster's request takes the keys the reference lists on its action alone, under its own names.
    assert read[("rds:DatabaseClass", "DBClusterInstanceClass")] == ["CreateDBCluster"]
    assert read[("rds:DatabaseClass", "TargetDBInstanceClass")] == ["CreateBlueGreenDeployment"]
    assert read[("rds:Piops", "Iops")] == ["CreateDBCluster", "CreateDBInstance"]
    assert read[("rds:DatabaseName", "DBName")] == ["CreateDBInstance"]
    assert ("rds:DatabaseName", "DatabaseName") not in read


def test_a_create_leaving_a_member_out_has_the_value_aws_says():
    built = f.build(pages(), MODEL)
    assert {entry["key"]: (entry["default"], entry["defaultOperations"]) for entry in built["keys"]
            if "default" in entry} == {
        "rds:MultiAz": ("false", ["CreateDBInstance"]), "rds:Piops": ("0", ["CreateDBInstance"]),
        "rds:StorageEncrypted": ("false", ["CreateDBInstance"]),
        # The cluster group page's sentences, on the operations of the policy after each that condition the key.
        "rds:DeletionProtection": ("false", ["CreateDBClusterGroup", "RestoreDBClusterGroupFromSnapshot"]),
        "rds:BackupRetentionPeriod": ("7", ["CreateDBClusterGroup"])}
    retention, = [entry for entry in built["keys"] if entry["key"] == "rds:BackupRetentionPeriod"]
    assert retention == {"key": "rds:BackupRetentionPeriod", "path": "BackupRetentionPeriod",
                         "operations": ["CreateDBClusterGroup"], "row": GROUP_ROWS["rds:BackupRetentionPeriod"],
                         "default": "7", "defaultSentence": "A create request that leaves out BackupRetentionPeriod "
                                                            "keeps backups for 1 day, but IAM evaluates the "
                                                            "rds:BackupRetentionPeriod key as 7 for that request",
                         "defaultOperations": ["CreateDBClusterGroup"]}
    vpc, = [entry for entry in built["keys"] if entry["key"] == "rds:Vpc"]
    assert vpc["operationValues"] == {"CreateBlueGreenDeployment": "true", "CreateDBInstance": "true",
                                      "DeleteDBInstance": "true"}


def test_a_cluster_group_page_reworded_is_refused():
    given = pages()
    given[f.CLUSTER_GROUP_PAGE] = given[f.CLUSTER_GROUP_PAGE].replace("evaluates an omitted setting", "reads a")
    given[f.CLUSTER_GROUP_PAGE] = given[f.CLUSTER_GROUP_PAGE].replace("IAM evaluates the", "IAM reads the")
    with pytest.raises(ValueError, match="no longer says what a key holds on a request leaving its setting out"):
        f.build(given, MODEL)


REPLICA = {
    "DBInstanceClass": "<p>The compute and memory capacity of the read replica.</p> <p>Default: Inherits the value "
                       "from the source DB instance.</p>",
    "SourceDBInstanceIdentifier": "<p>The identifier of the DB instance that will act as the source for the read "
                                  "replica.</p>",
    "SourceDBClusterIdentifier": "<p>The identifier of the Multi-AZ DB cluster that will act as the source for the "
                                 "read replica.</p>",
    "DBInstanceIdentifier": "<p>The DB instance identifier of the read replica.</p>"}
RESTORE = {
    "Engine": "<p>The database engine to use for the new instance.</p> <p>Default: The same as source</p> "
              "<p>Constraint: Must be compatible with the engine of the source.</p>",
    "Iops": "<p>Specifies the amount of provisioned IOPS for the DB instance.</p> <p>If this parameter isn't "
            "specified, the IOPS value is taken from the backup.</p>",
    "DBSnapshotIdentifier": "<p>The identifier for the DB snapshot to restore from.</p>",
    "SourceDbiResourceId": "<p>The resource ID of the source DB instance from which to restore.</p>"}


def documented(members: dict[str, str]) -> dict[str, dict]:
    return {name: {"documentation": doc} for name, doc in members.items()}


def test_a_restore_or_a_replica_leaving_a_member_out_takes_it_from_what_it_names():
    # The members naming what the sentence names alone, a source DB instance and not a Multi-AZ DB cluster.
    assert f.source_default(documented(REPLICA), "DBInstanceClass") == {
        "sentence": "Default: Inherits the value from the source DB instance",
        "from": [{"member": "SourceDBInstanceIdentifier", "by": "identifier", "thing": "DB instance"}]}
    # A sentence naming none of them takes it from each, the paragraph after it no part of it.
    restore = documented(RESTORE)
    assert f.source_default(restore, "Engine") == {"sentence": "Default: The same as source", "from": [
        {"member": "DBSnapshotIdentifier", "by": "identifier", "thing": "DB snapshot"},
        {"member": "SourceDbiResourceId", "by": "resource ID", "thing": "source DB instance"}]}
    assert f.source_default(restore, "Iops")["sentence"] == "the IOPS value is taken from the backup"
    assert f.source_default(documented(REPLICA), "DBInstanceIdentifier") is None
    with pytest.raises(ValueError, match="naming no member it takes it from: its wording changed"):
        f.source_default(documented({"Engine": RESTORE["Engine"]}), "Engine")


def test_each_operation_taking_a_member_from_its_source_is_given_with_the_instances_member():
    model = json.loads(json.dumps(MODEL))
    model["operations"]["RestoreDBInstanceFromDBSnapshot"] = {"input": {"shape": "RestoreMessage"}}
    model["shapes"]["RestoreMessage"] = {"members": documented(RESTORE)}
    built = pages()
    reference = json.loads(built[f.REFERENCE])
    reference["Actions"].append({"Name": "RestoreDBInstanceFromDBSnapshot", "Resources": [{"Name": "db"}]})
    built[f.REFERENCE] = json.dumps(reference)
    built[f.EMULATOR_CODE + "restore_db_instance_from_db_snapshot.rs"] = "iops: input.iops.or(source.iops),"
    piops, = [entry for entry in f.build(built, model)["keys"] if entry["key"] == "rds:Piops" and "sources" in entry]
    assert piops["sources"] == [{"operation": "RestoreDBInstanceFromDBSnapshot",
                                 "sentence": "the IOPS value is taken from the backup",
                                 "from": [{"member": "DBSnapshotIdentifier", "by": "identifier",
                                           "thing": "DB snapshot"},
                                          {"member": "SourceDbiResourceId", "by": "resource ID",
                                           "thing": "source DB instance"}],
                                 "recorded": "Iops", "unset": "0"}]


CLUSTER_RESTORE = {
    "SnapshotIdentifier": "<p>The identifier for the DB snapshot or DB cluster snapshot to restore from.</p>",
    "DBClusterInstanceClass": "<p>The compute and memory capacity of the each DB instance.</p>",
    "Iops": "<p>The amount of Provisioned IOPS.</p>", "KmsKeyId": "<p>The KMS key identifier.</p>"}
RESTORED_CLUSTER = """
        let restored = DbCluster {
            iops: input.iops.or(source.iops),
            // `AllocatedStorage` is not a member of this operation: the restored cluster
            // starts with the storage the snapshot holds.
            allocated_storage: source.allocated_storage,
            db_cluster_instance_class: input
                .db_cluster_instance_class
                .clone()
                .or(source.db_cluster_instance_class)
                .filter(|_| multi_az_cluster),
            storage_encrypted: input.kms_key_id.is_some() || source.storage_encrypted,
        };
"""
REPLICATED = """
            db_instance_class: input.db_instance_class.clone().unwrap_or(source.db_instance_class.clone()),
            multi_az: input.multi_az.unwrap_or(false),
            iops: input.iops.or(source.iops),
"""


def emulated() -> tuple[dict[str, str], dict]:
    """Pages and a model with a cluster restore and a read replica, and AWS's emulator's code of each."""
    model = json.loads(json.dumps(MODEL))
    replica = {**REPLICA, "MultiAZ": "<p>Whether the read replica is in a Multi-AZ deployment.</p>",
               "Iops": "<p>The amount of Provisioned IOPS.</p>"}
    for name, members in (("RestoreDBClusterFromSnapshot", CLUSTER_RESTORE), ("CreateDBInstanceReadReplica", replica)):
        model["operations"][name] = {"input": {"shape": name + "Message"}}
        model["shapes"][name + "Message"] = {"members": documented(members)}
    built = pages()
    reference = json.loads(built[f.REFERENCE])
    reference["Actions"] += [
        {"Name": "RestoreDBClusterFromSnapshot", "Resources": [],
         "ActionConditionKeys": ["rds:DatabaseClass", "rds:Piops", "rds:StorageEncrypted", "rds:StorageSize"]},
        {"Name": "CreateDBInstanceReadReplica", "Resources": [{"Name": "db"}]}]
    built[f.REFERENCE] = json.dumps(reference)
    built[f.EMULATOR_CODE + "restore_db_cluster_from_snapshot.rs"] = RESTORED_CLUSTER
    built[f.EMULATOR_CODE + "create_db_instance_read_replica.rs"] = REPLICATED
    return built, model


def test_what_botocore_documents_no_default_of_is_taken_as_aws_s_emulator_builds_it(monkeypatch):
    given, model = emulated()
    built = f.build(given, model)
    taken = {(entry["key"], source["operation"]): source for entry in built["keys"]
             for source in entry.get("sources", [])}
    snapshot = [{"member": "SnapshotIdentifier", "by": "identifier", "thing": "DB snapshot or DB cluster snapshot"}]
    assert taken[("rds:Piops", "RestoreDBClusterFromSnapshot")] == {
        "operation": "RestoreDBClusterFromSnapshot", "code": "iops: input.iops.or(source.iops)", "given": "Iops",
        "from": snapshot, "recorded": "Iops", "unset": "0"}
    # The class of the cluster's instances is the cluster's own member, its comments and line breaks left out.
    assert taken[("rds:DatabaseClass", "RestoreDBClusterFromSnapshot")] == {
        "operation": "RestoreDBClusterFromSnapshot",
        "code": "db_cluster_instance_class: input.db_cluster_instance_class.clone()"
                ".or(source.db_cluster_instance_class).filter(|_| multi_az_cluster)",
        "given": "DBClusterInstanceClass", "from": snapshot, "recorded": "DBClusterInstanceClass"}
    # botocore's sentence goes before the emulator's code, and a source each member names gives it.
    assert taken[("rds:DatabaseClass", "CreateDBInstanceReadReplica")]["sentence"] == (
        "Default: Inherits the value from the source DB instance")
    assert [named["member"] for named in taken[("rds:Piops", "CreateDBInstanceReadReplica")]["from"]] == [
        "SourceDBClusterIdentifier", "SourceDBInstanceIdentifier"]
    # A key the request carries no member of is taken from the source always.
    assert built["sourceKeys"] == [{"key": "rds:StorageSize", "row": ROWS["rds:StorageSize"], "sources": [
        {"operation": "RestoreDBClusterFromSnapshot", "code": "allocated_storage: source.allocated_storage",
         "given": None, "from": snapshot, "recorded": "AllocatedStorage"}]}]
    # An expression giving more than the source's value is not read as it.
    assert not [source for (key, _), source in taken.items() if key == "rds:StorageEncrypted"]
    multi_az, = [entry for entry in built["keys"] if entry["key"] == "rds:MultiAz" and "default" in entry]
    assert multi_az["defaultOperations"] == ["CreateDBInstance", "CreateDBInstanceReadReplica"]
    assert multi_az["defaultCode"] == {"CreateDBInstanceReadReplica": "multi_az: input.multi_az.unwrap_or(false)"}
    # The emulator's code is fetched with the pages, after them, and read as they are.
    monkeypatch.setattr(f, "rds_model", lambda: model)
    urls = f.page_urls(model)
    assert urls[len(f.PAGES):] == (f.EMULATOR_CODE + "create_db_instance_read_replica.rs",
                                   f.EMULATOR_CODE + "restore_db_cluster_from_snapshot.rs")
    assert f.fetch_all(given.__getitem__) == tuple(given[url] for url in urls)
    assert not f.stale(built, *(given[url] for url in urls))


CLONED = """
            let mut green = source.clone();
            green.identifier = crate::state::green_identifier(&source_identifier, mint, 63);
            if let Some(class) = &input.target_db_instance_class {
                green.db_instance_class = class.clone();
            }
            if let Some(iops) = input.target_iops {
                green.iops = Some(iops);
            }
            green.multi_az = false;
"""


def test_what_a_copy_keeps_of_what_it_names_is_taken_from_it():
    model = json.loads(json.dumps(MODEL))
    model["shapes"]["CreateBlueGreenDeploymentMessage"]["members"] = documented({
        "Source": "<p>The Amazon Resource Name (ARN) of the source production database.</p> <p>Specify the database "
                  "that you want to clone. The blue/green deployment creates this database in the green "
                  "environment.</p>",
        "TargetDBInstanceClass": "<p>Specify the DB instance class for the databases in the green environment.</p>"})
    given = pages()
    given[f.EMULATOR_CODE + "create_blue_green_deployment.rs"] = CLONED
    built = f.build(given, model)
    source = [{"member": "Source", "by": "Amazon Resource Name (ARN)", "thing": "source production database"}]
    taken = {(entry["key"], source["operation"]): source for entry in built["keys"]
             for source in entry.get("sources", [])}
    # A field set only from the request's member, where it gives one, is the source's where it gives none.
    assert taken[("rds:DatabaseClass", "CreateBlueGreenDeployment")] == {
        "operation": "CreateBlueGreenDeployment", "code": "let mut green = source.clone();",
        "given": "TargetDBInstanceClass", "from": source, "recorded": "DBInstanceClass"}
    # A field the copy keeps, of a key the request has no member of, is the source's always; one it sets otherwise
    # (`multi_az`) is not.
    alone = {entry["key"]: entry["sources"] for entry in built["sourceKeys"]}
    assert alone["rds:DatabaseName"] == [{"operation": "CreateBlueGreenDeployment",
                                          "code": "let mut green = source.clone();", "given": None, "from": source,
                                          "recorded": "DBName"}]
    assert "rds:MultiAz" not in alone
    assert f.cloned(CLONED, "iops", "TargetIops") == "let mut green = source.clone();"
    assert f.cloned(CLONED, "iops", None) is None
    assert f.cloned("iops: source.iops,", "iops", None) is None


def test_an_emulator_giving_a_member_two_literals_is_refused():
    given, model = emulated()
    given[f.EMULATOR_CODE + "create_db_instance_read_replica.rs"] += "multi_az: input.multi_az.unwrap_or(true),\n"
    with pytest.raises(ValueError, match="two literals: its code changed"):
        f.build(given, model)


def test_the_tag_keys_are_those_attached_to_a_resource():
    built = f.build(pages(), MODEL)
    assert [(entry["prefix"], entry["resource"]) for entry in built["tagKeys"]] == [
        ("rds:pg-tag/", "DB parameter group")]


def test_the_request_tag_key_is_the_one_whose_row_says_what_can_tag_a_resource():
    row = ROWS["rds:req-tag/${TagKey}"]
    assert f.build(pages(), MODEL)["requestTagKey"] == {"prefix": "rds:req-tag/", "row": row}
    for rows in ({**ROWS, "rds:req-tag/${TagKey}": "Filters access by tags"}, {**ROWS, "rds:new-tag/${TagKey}": row}):
        with pytest.raises(ValueError, match="the tags of a request: its wording changed"):
            f.build(pages(rows), MODEL)


def test_the_keys_on_every_resource_are_those_the_guides_policies_need_there():
    assert f.build(pages(), MODEL)["everyResource"] == {"operation": "CreateDBInstance",
                                                        "keys": ["rds:DatabaseClass", "rds:MultiAz"]}
    # A resource without the key meets a negated deny, and not another one.
    denied = {"Statement": [{"Effect": "Deny", "Action": "rds:CreateDBInstance", "Resource": "*", "Condition": {
        "NumericNotEquals": {"rds:Piops": "0"}, "StringEquals": {"rds:StorageSize": "1"}}}]}
    page = f"<code>{json.dumps(denied)}</code>"
    assert f.every_resource(pages()[f.CREATE_PAGE], page)["keys"] == ["rds:DatabaseClass", "rds:Piops"]


def test_the_engine_a_modify_converts_to_is_not_the_instances():
    members = {"Engine": {"documentation": DOCUMENTED["Engine"]}}
    assert f.request_member("rds:DatabaseEngine", "Engine", members) is None
    assert f.request_member("rds:DatabaseEngine", "Engine", {"Engine": {"documentation": "The engine."}}) == "Engine"


@pytest.mark.parametrize("key", ["rds:DatabaseClass", "rds:StorageSize", "rds:Vpc"])
def test_a_row_reworded_to_name_no_member_is_refused(key):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages({**ROWS, key: "Filters access by something else"}), MODEL)


@pytest.mark.parametrize("page, old, new", [
    (f.CONDITIONS_PAGE, "isn't MultiAZ", "is small"), (f.CONDITIONS_PAGE, "false", "true"),
    (f.CREATE_PAGE, "CreateDBInstance", "DeleteDBInstance"), (f.VPC_PAGE, "is in a", "may be in a")])
def test_a_user_guide_reworded_is_refused(page, old, new):
    given = pages()
    assert old in given[page]
    with pytest.raises(ValueError, match="no longer"):
        f.build({**given, page: given[page].replace(old, new)}, MODEL)


def test_main_writes_the_file_and_verify_refuses_a_page_that_moved(tmp_path, monkeypatch):
    output = tmp_path / "rds-condition-keys.json"
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "build", lambda given, model: {"_source": {}, "keys": given[f.KEYS_PAGE], "storedKeys": [],
                                                          "tagKeys": []})
    monkeypatch.setattr(f, "rds_model", lambda: MODEL)
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_the_pages_are_taken_one_by_one_as_both_generators_give_them(monkeypatch):
    monkeypatch.setattr(f, "rds_model", lambda: MODEL)
    given = pages()
    vendored = f.build(given, MODEL)
    assert f.fetch_all(given.__getitem__) == tuple(given[page] for page in f.PAGES)
    assert not f.stale(vendored, *(given[page] for page in f.PAGES))
    assert f.stale({**vendored, "keys": []}, *(given[page] for page in f.PAGES))
