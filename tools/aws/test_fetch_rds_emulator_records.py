#!/usr/bin/env python3
"""Tests for fetch_rds_emulator_records.py, on a store written as AWS's emulator of Amazon RDS writes its own."""
from __future__ import annotations

import json

import pytest

import fetch_rds_emulator_records as f

ROOT_MODULE = '''
/// The whole store.
pub struct ComAmazonawsRdsAmazonrdsv19State {
    /// DB snapshots by `(region, DBSnapshotIdentifier)`. Ordered, for the same reason.
    pub db_snapshots: BTreeMap<RegionalKey, DbSnapshotRecord>,
}

pub struct RegionalKey(String, String);
'''
SNAPSHOTS = '''
// A comment holding a struct is no struct: struct Hidden { pub field: String }
#[derive(Debug, Clone)]
pub struct DbSnapshotRecord {
    pub snapshot_identifier: String,
    /// `DBInstanceClass` of the instance the snapshot was taken from, which is what a
    /// restore of this snapshot provisions when the request names no class of its own
    /// ("Default: The same DBInstanceClass as the original DB instance, see: {a, b}").
    pub db_instance_class: String,
    #[serde(default)]
    pub tags: Vec<(String, String)>,
    pending: Option<fn(i32) -> Result<(), String>>,
}
'''
NESTED = '''
pub(crate) struct ExportObject<T: Clone> where T: Default {
    pub key: String,
}
'''


def listing(*entries: tuple[str, str]) -> str:
    return json.dumps([{"name": name, "type": kind} for name, kind in entries])


PAGES = {
    f.listing_url("state"): listing(("snapshots.rs", "file"), ("export_tasks", "dir"), ("README.md", "file")),
    f.listing_url("state/export_tasks"): listing(("objects.rs", "file")),
    f.RAW + "state.rs": ROOT_MODULE,
    f.RAW + "state/snapshots.rs": SNAPSHOTS,
    f.RAW + "state/export_tasks/objects.rs": NESTED,
}


def test_every_module_of_the_store_is_read_at_any_depth_and_nothing_else():
    assert f.modules(PAGES.__getitem__) == ["state.rs", "state/export_tasks/objects.rs", "state/snapshots.rs"]
    assert set(f.fetch_all(PAGES.__getitem__)) == set(PAGES)


def test_each_struct_is_vendored_with_each_fields_name_type_and_documentation_as_written():
    built = f.build(PAGES)

    assert built["modules"]["state/snapshots.rs"] == [{"name": "DbSnapshotRecord", "fields": [
        {"name": "snapshot_identifier", "type": "String"},
        {"name": "db_instance_class", "type": "String",
         "doc": "`DBInstanceClass` of the instance the snapshot was taken from, which is what a restore of this "
                "snapshot provisions when the request names no class of its own (\"Default: The same DBInstanceClass "
                "as the original DB instance, see: {a, b}\")."},
        {"name": "tags", "type": "Vec<(String, String)>"},
        {"name": "pending", "type": "Option<fn(i32) -> Result<(), String>>"}]}]
    # A tuple struct has no named field, and a generic one with a where clause is read all the same.
    assert built["modules"]["state.rs"] == [{"name": "ComAmazonawsRdsAmazonrdsv19State", "fields": [
        {"name": "db_snapshots", "type": "BTreeMap<RegionalKey, DbSnapshotRecord>",
         "doc": "DB snapshots by `(region, DBSnapshotIdentifier)`. Ordered, for the same reason."}]}]
    assert built["modules"]["state/export_tasks/objects.rs"] == [
        {"name": "ExportObject", "fields": [{"name": "key", "type": "String"}]}]
    assert built["_source"]["pages"] == [f.PAGE]


def test_a_listing_naming_nothing_or_a_struct_holding_no_named_field_is_refused():
    with pytest.raises(ValueError):
        f.modules({**PAGES, f.listing_url("state"): "[]"}.__getitem__)
    with pytest.raises(ValueError):
        f.structures("pub struct Broken {\n    pub fn held(&self) -> bool,\n}\n")


def test_the_file_is_stale_once_the_store_declares_otherwise_its_date_aside():
    built = f.build(PAGES)

    assert not f.stale({**built, "_source": {"retrieved": "2000-01-01"}}, PAGES)
    changed = {**PAGES, f.RAW + "state/snapshots.rs": SNAPSHOTS.replace("db_instance_class", "instance_class")}
    assert f.stale(built, changed)


def test_the_file_is_written_from_the_store_and_then_verified_against_it(monkeypatch, tmp_path, capsys):
    output = tmp_path / "rds-emulator-records.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=PAGES.__getitem__) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["modules"] == f.build(PAGES)["modules"]
    assert f.main(["--verify"], fetch=PAGES.__getitem__) == 0
    changed = {**PAGES, f.RAW + "state.rs": ROOT_MODULE.replace("db_snapshots", "snapshots")}
    assert f.main(["--verify"], fetch=changed.__getitem__) == 1


def test_an_unreachable_store_fails_with_its_own_status_and_writes_nothing(monkeypatch, tmp_path):
    output = tmp_path / "rds-emulator-records.json"
    monkeypatch.setattr(f, "OUTPUT", output)

    def refused(url: str) -> str:
        raise OSError("refused")

    assert f.main([], fetch=refused) == 2
    assert not output.exists()
