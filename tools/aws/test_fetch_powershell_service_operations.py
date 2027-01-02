#!/usr/bin/env python3
"""Tests for fetch_powershell_service_operations.py, on configurations written as AWS Tools for PowerShell writes its
own."""
from __future__ import annotations

import json

import pytest

import fetch_powershell_service_operations as f

EC2 = '''<?xml version="1.0" encoding="utf-8"?>
<ConfigModel xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
    <C2jFilename>ec2</C2jFilename>
    <ServiceNounPrefix>EC2</ServiceNounPrefix>
    <ServiceId>EC2</ServiceId>
    <VerbMappings>
        <Map From="Run" To="New" />
    </VerbMappings>
    <NounMappings />
    <Params />
    <ServiceOperations>
        <ServiceOperation MethodName="RunInstances" OutputProperty="Reservation" Verb="New" Noun="Instance">
            <Params />
        </ServiceOperation>
        <ServiceOperation MethodName="BundleInstance" OutputProperty="BundleTask" Verb="New" Noun="InstanceBundle"
                          ShouldProcessTarget="InstanceId" />
    </ServiceOperations>
</ConfigModel>
'''
EMPTY = '''<ConfigModel><ServiceId></ServiceId><ServiceOperations /></ConfigModel>'''
VERBS = '''# Approved Verbs for PowerShell Commands

## Common Verbs

| Verb (alias) | Action | Synonyms to avoid |
| ------------ | ------ | ----------------- |
| [`Add`][04] (`a`) | Adds a resource to a container. This verb is paired with `Remove`. | `Append`, `Attach` |
| [`New`][17] (`n`) | Creates a resource. (The `Set` verb can also be used ...) | `Create`, `Generate` |

## Other Verbs

| Verb (alias) | Action | Synonyms to avoid |
| ------------ | ------ | ----------------- |
| [`Use`][102] (`u`) | Uses or includes a resource to do something. | |

[04]: xref:System.Management.Automation.VerbsCommon.Add
'''
PAGES = {
    f.LISTING: json.dumps([{"name": "ec2.xml", "type": "file"}, {"name": "empty.xml", "type": "file"},
                           {"name": "README.md", "type": "file"}, {"name": "old", "type": "dir"}]),
    f.RAW + "ec2.xml": EC2,
    f.RAW + "empty.xml": EMPTY,
    f.VERB_SOURCE: VERBS,
}


def test_every_configuration_of_the_directory_is_read_and_nothing_else():
    assert f.configurations(PAGES.__getitem__) == ["ec2.xml", "empty.xml"]
    assert set(f.fetch_all(PAGES.__getitem__)) == set(PAGES)


def test_each_operation_is_vendored_with_every_attribute_as_written_beside_the_service_it_belongs_to():
    built = f.build(PAGES)["services"]
    assert built["ec2.xml"] == {
        "C2jFilename": "ec2", "ServiceNounPrefix": "EC2", "ServiceId": "EC2", "verbMappings": {"Run": "New"},
        "operations": {
            "BundleInstance": {"OutputProperty": "BundleTask", "Verb": "New", "Noun": "InstanceBundle",
                               "ShouldProcessTarget": "InstanceId"},
            "RunInstances": {"OutputProperty": "Reservation", "Verb": "New", "Noun": "Instance"},
        },
    }
    assert built["empty.xml"] == {"operations": {}}


def test_each_approved_verb_is_vendored_with_its_table_s_heading_alias_action_and_synonyms():
    assert f.build(PAGES)["verbs"] == {
        "Add": {"group": "Common Verbs", "alias": "a",
                "action": "Adds a resource to a container. This verb is paired with Remove.",
                "avoid": ["Append", "Attach"]},
        "New": {"group": "Common Verbs", "alias": "n",
                "action": "Creates a resource. (The Set verb can also be used ...)", "avoid": ["Create", "Generate"]},
        "Use": {"group": "Other Verbs", "alias": "u", "action": "Uses or includes a resource to do something.",
                "avoid": []},
    }


def test_a_verb_given_twice_or_a_page_giving_none_fails_the_read():
    row = "| [`New`][17] (`n`) | Creates a resource. | `Create` |"
    with pytest.raises(ValueError, match="gives the verb New twice"):
        f.verbs(f"{row}\n{row}\n")
    with pytest.raises(ValueError, match="gives no verb"):
        f.verbs("# Approved Verbs\n")


def test_an_operation_without_a_name_or_given_twice_fails_the_read():
    with pytest.raises(ValueError, match="no MethodName"):
        f.configuration('<ConfigModel><ServiceOperation Verb="New" /></ConfigModel>', "x.xml")
    with pytest.raises(ValueError, match="twice"):
        f.configuration('<ConfigModel><ServiceOperation MethodName="A" /><ServiceOperation MethodName="A" />'
                        '</ConfigModel>', "x.xml")


def test_an_empty_listing_fails_the_read():
    with pytest.raises(ValueError, match="lists nothing"):
        f.configurations(lambda url: "[]")


def test_the_file_has_a_line_to_each_operation_and_loads_as_what_was_built():
    built = f.build(PAGES)
    text = f.dumps(built)
    assert json.loads(text) == built
    assert ('    "RunInstances": {"OutputProperty": "Reservation", "Verb": "New", "Noun": "Instance"}'
            in text.splitlines())
    used = {"group": "Other Verbs", "alias": "u", "action": "Uses or includes a resource to do something.", "avoid": []}
    assert f'  "Use": {json.dumps(used)}' in text.splitlines()


def test_the_vendored_file_is_stale_when_a_configuration_changes_and_not_for_its_date():
    vendored = json.loads(f.dumps(f.build(PAGES)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, f.RAW + "ec2.xml": EC2.replace('Noun="Instance"', 'Noun="Instances"')})
    assert f.stale(vendored, {**PAGES, f.VERB_SOURCE: VERBS.replace("Creates a resource.", "Makes a resource.")})


def test_the_vendored_file_reads_as_the_fetcher_builds_it():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert f.OUTPUT.read_text(encoding="utf-8") == f.dumps(vendored)
    assert vendored["services"]["ec2.xml"]["operations"]["RunInstances"]["Verb"] == "New"
    assert vendored["verbs"]["New"]["action"].startswith("Creates a resource.")
