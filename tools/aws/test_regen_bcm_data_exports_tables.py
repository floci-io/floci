#!/usr/bin/env python3
"""Tests for regen_bcm_data_exports_tables.py, on pages in the Data Exports user guide's Markdown."""
from __future__ import annotations

import json

import pytest

import regen_bcm_data_exports_tables as r

TOC = {"contents": [{"title": "Data Exports", "href": "what-is.html", "contents": [
    {"title": "Data Exports table dictionary", "href": r.DICTIONARY, "contents": [
        {"title": "CUR 2.0", "href": "cur2.html", "contents": [{"title": "Line item", "href": "cur2-line-item.html"}]},
        {"title": "Dashboard", "href": "dashboard.html"}]}]}]}

CUR2 = r"""
# Cost and Usage Report (CUR) 2.0

The SQL table name for CUR 2.0 is `COST_AND_USAGE_REPORT`.

| Configuration name | Description | Valid values | 
| --- | --- | --- | 
| TIME\_GRANULARITY | Changes the line items. | HOURLY, <br />DAILY | 
| INCLUDE\_RESOURCES | Adds rows and adds the "line\_item\_resource\_id" column to the table schema. | TRUE, FALSE | 
| INCLUDE\_DISCOUNTS | Adds [discounts](https://docs.aws.amazon.com/). | TRUE, FALSE | 
| FILTER | Filters rows. | Any JSON string that is valid. | 
"""

LINE_ITEM = r"""
# Line item columns

| Column name | Description | Data type | 
| --- | --- | --- | 
| line\_item\_resource\_id | The **resource**. | string | 
| line\_item \_type | The type:<br />+  `Usage` <br />+  Tax | string | 
| discount | **Table configuration:** Added by: `INCLUDE DISCOUNTS`<br />Any discounts. | map <string, double> | 

| Map key | Description | 
| --- | --- | 
| provider | The provider. | 
"""

DASHBOARD = """
# Cost and usage dashboard

The SQL table name for cost and usage dashboard is `COST_AND_USAGE_DASHBOARD`.

The Cost and Usage Dashboard does not have any modifiable table configurations.

| Column name | Description | 
| --- | --- | 
| service | The name of the AWS service. | 
"""

SAMPLE = """
#### Sample Response
<a name="Example_2_Response"></a>

```
{"Tables": [
  {"Description": "A view over CUR", "TableName": "COST_AND_USAGE_DASHBOARD", "TableProperties": [{}]},
  {"Description": "Cost and Usage Report", "TableName": "COST_AND_USAGE_REPORT", "TableProperties": [
    {"DefaultValue": "HOURLY", "Description": "The granularity.", "Name": "TIME_GRANULARITY",
     "ValidValues": ["DAILY", "HOURLY"]},
    {"Description": "The billing view.", "Name": "BILLING_VIEW_ARN", "ValidValues": []}]}]}
```
"""


def pages(**changed: str) -> dict[str, str]:
    named = {"cur2": CUR2, "cur2-line-item": LINE_ITEM, "dashboard": DASHBOARD, **changed}
    return {r.TOC_PAGE: json.dumps(TOC), r.SAMPLE_PAGE: changed.get("sample", SAMPLE),
            **{f"{r.GUIDE}{name}.md": page for name, page in named.items()}}


def built(**changed: str) -> dict[str, dict]:
    return {table["name"]: table for table in r.build(pages(**changed).__getitem__)["tables"]}


def test_a_table_has_its_configurations_with_what_the_sample_gives_of_them():
    report = built()["COST_AND_USAGE_REPORT"]
    assert report["description"] == "Cost and Usage Report"
    assert report["properties"] == [
        {"name": "TIME_GRANULARITY", "description": "The granularity.", "defaultValue": "HOURLY",
         "validValues": ["HOURLY", "DAILY"]},
        {"name": "INCLUDE_RESOURCES", "description": 'Adds rows and adds the "line_item_resource_id" column to the '
                                                     'table schema.', "validValues": ["TRUE", "FALSE"]},
        {"name": "INCLUDE_DISCOUNTS", "description": "Adds discounts.", "validValues": ["TRUE", "FALSE"]},
        {"name": "FILTER", "description": "Filters rows.", "validValues": []},
        {"name": "BILLING_VIEW_ARN", "description": "The billing view.", "validValues": []}]


def test_a_column_has_its_type_and_the_configuration_it_depends_on():
    assert built()["COST_AND_USAGE_REPORT"]["columns"] == [
        {"name": "line_item_resource_id", "type": "string", "addedBy": "INCLUDE_RESOURCES", "description": "The resource."},
        {"name": "line_item_type", "type": "string", "description": "The type:\n+ Usage\n+ Tax"},
        {"name": "discount", "type": "map <string, double>", "addedBy": "INCLUDE_DISCOUNTS",
         "description": "Any discounts."}]


def test_a_table_can_have_no_configurations_and_columns_without_a_type():
    dashboard = built()["COST_AND_USAGE_DASHBOARD"]
    assert dashboard["properties"] == []
    assert dashboard["columns"] == [{"name": "service", "description": "The name of the AWS service."}]


def test_a_long_description_keeps_the_lines_that_fit():
    assert r.described("a" * 1000 + "\n" + "b" * 23) == "a" * 1000 + "\n" + "b" * 23
    assert r.described("a" * 1000 + "\n" + "b" * 24) == "a" * 1000
    with pytest.raises(ValueError, match="first line over"):
        r.described("a" * 1025)


@pytest.mark.parametrize("changed, message", [
    ({"cur2": CUR2.replace("The SQL table name for", "The SQL table name of")}, "names 0 SQL tables"),
    ({"cur2": CUR2.replace("Configuration name", "Setting")}, "0 tables of configurations"),
    ({"cur2": CUR2.replace("line\\_item\\_resource", "other")}, "lacks one a configuration adds"),
    ({"cur2-line-item": LINE_ITEM.replace("INCLUDE DISCOUNTS", "INCLUDE OTHERS")}, "not one of its configurations"),
    ({"cur2-line-item": LINE_ITEM.replace("| discount |", "| line\\_item\\_type |")}, "one twice"),
    ({"dashboard": DASHBOARD.replace("| service | ", "| ")}, "a row of other cells"),
    ({"sample": SAMPLE.replace('"DAILY"', '"WEEKLY"')}, "other values"),
    ({"sample": SAMPLE.replace("COST_AND_USAGE_DASHBOARD", "NEW_TABLE")}, "no page for"),
    ({"dashboard": "# Dashboard\n\nIts table is `COST_AND_USAGE_DASHBOARD`.\n"}, "names 0 SQL tables"),
    ({"sample": SAMPLE.replace('"BILLING_VIEW_ARN", "ValidValues": []', '"BILLING_VIEW_ARN", "DefaultValue": "A"')},
     "without its values or description"),
    ({"sample": SAMPLE.replace('"Description": "The billing view.", ', "")}, "without its values or description"),
    ({"sample": "# ListTables\n"}, "no sample response"),
])
def test_a_reworded_page_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        built(**changed)


def test_the_file_is_written_checked_and_verified(tmp_path):
    output = tmp_path / "tables.json"
    arguments = ["--output", str(output)]
    assert r.main(arguments, pages().__getitem__) == 0
    assert r.main([*arguments, "--check"]) == 0
    assert r.main([*arguments, "--verify"], pages().__getitem__) == 0
    changed = pages(dashboard=DASHBOARD.replace("The name of", "The full name of"))
    assert r.main([*arguments, "--verify"], changed.__getitem__) == 1


def test_a_malformed_file_is_reported():
    table = {"name": "T", "description": "d", "properties": [], "columns": [{"name": "c", "description": "d"}]}
    assert r.check({"tables": [table]}) == []
    assert r.check({"tables": []}) == ["the file lists no table"]
    assert r.check({"tables": [{**table, "columns": []}]})
    assert r.check({"tables": [{**table, "columns": [{"name": "c", "description": "d", "addedBy": "X"}]}]})
    assert r.check({"tables": [{**table, "properties": [{"name": "P", "description": "d", "defaultValue": "A",
                                                         "validValues": ["B"]}]}]})
    named = {"name": "P", "description": "d", "validValues": []}
    assert r.check({"tables": [{**table, "properties": [named]}]}) == []
    assert r.check({"tables": [{**table, "properties": [{"description": "d", "validValues": []}]}]})
    assert r.check({"tables": [{**table, "properties": [named, named]}]})
    assert r.check({"tables": [{**table, "columns": table["columns"] * 2}]})
    assert r.check({"tables": [table, table]})


def test_the_vendored_file_is_well_formed():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
