"""Tests for fetch_cloudcontrol_handler_calls.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import pytest

import fetch_cloudcontrol_handler_calls as f

HEAD = '''
/// The `TypeName`: "{" in a comment is no brace.
pub const TYPE_NAME: &str = "AWS::Test::Thing";
const DESCRIBE_CALL: &str = "test:DescribeThings";
const SDK_CLIENT: &str = "Test";
'''
CALLS = '''
    fn handler_calls(&self, operation: &str) -> &'static [&'static str] {
        // The write, which create and update both make.
        const WRITE: &[&str] = &["test:PutThing"];
        const DESCRIBE: &[&str] = &[DESCRIBE_CALL];
        match operation {
            crate::state::OPERATION_CREATE | crate::state::OPERATION_UPDATE => WRITE,
            crate::state::ACTION_READ => DESCRIBE,
            _ => &[],
        }
    }
'''
CLIENT = '''
    fn relayed_client(&self) -> Option<&'static str> {
        Some(SDK_CLIENT)
    }
'''


def provider(body: str, type_name: str = "TYPE_NAME") -> str:
    return (HEAD + "impl NativeResourceProvider for ThingProvider {\n    fn type_name(&self) -> &'static str {\n"
            f"        {type_name}\n    }}\n{body}}}\n")


def pages(source: str) -> dict:
    return {
        f.PROVIDERS: "mod things;\npub mod role_permissions;\n",
        f.RAW + "native/things.rs": source,
        f.RAW + "native/role_permissions.rs": "// impl NativeResourceProvider for Nothing {}\n",
        f.ARCHIVE_URL: '[{"typeName": "AWS::Test::Thing", "primaryIdentifier": ["/properties/Name"], '
                       '"properties": {"Name": {}, "Size": {}, "Arn": {}}, "readOnlyProperties": ["/properties/Arn"], '
                       '"required": ["Size"]}]',
    }


def test_each_operation_has_its_calls_and_the_type_the_properties_a_request_may_set():
    built = f.build(pages(provider(CALLS)).__getitem__)

    assert built["types"] == {"AWS::Test::Thing": {
        "calls": {"create": ["test:PutThing"], "update": ["test:PutThing"], "read": ["test:DescribeThings"]},
        "identifier": ["Name"], "properties": ["Name", "Size"], "required": ["Size"]}}
    assert built["unread"] == []


def test_a_relayed_client_is_recorded():
    found, _ = f.providers("things", provider(CALLS + CLIENT))

    assert found["AWS::Test::Thing"]["client"] == "Test"


def test_a_provider_whose_type_is_no_constant_is_unread():
    assert f.providers("things", provider(CALLS, "self.kind.type_name()")) == ({}, ["things.rs ThingProvider"])


def test_a_provider_publishing_no_call_is_left_out():
    assert f.providers("things", provider("")) == ({}, [])


@pytest.mark.parametrize("written, instead", [
    ("OPERATION_CREATE | crate::state::OPERATION_UPDATE => WRITE", "OPERATION_CREATE => self.calls()"),
    ('&["test:PutThing"]', '&["PutThing"]'),
    ("match operation", "calls_of"),
])
def test_calls_given_another_way_fail_rather_than_go_missing(written, instead):
    source = provider(CALLS.replace(written, instead))

    with pytest.raises(ValueError):
        f.providers("things", source)


def test_a_nested_primary_identifier_is_refused():
    with pytest.raises(ValueError):
        f.top_level("AWS::Test::Thing", ["/properties/Settings/Name"])


def test_no_provider_at_all_fails():
    with pytest.raises(ValueError):
        f.build(pages("").__getitem__)


def test_an_unreadable_source_is_told_apart_from_a_stale_file():
    def unreadable(url):
        raise OSError("offline")

    assert f.main(["--verify"], fetch=unreadable) == 2
