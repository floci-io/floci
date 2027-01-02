#!/usr/bin/env python3
"""Tests for fetch_redshift_glue_catalog_policies.py, on a page in the layout of the Amazon Redshift Database Developer
Guide's page on IAM policies for Redshift Spectrum."""
from __future__ import annotations

import pytest

import fetch_redshift_glue_catalog_policies as f

GRANTS = ("If you use AWS Glue for your data catalog, you can apply fine-grained access control to the AWS Glue Data "
          "Catalog with your IAM policy.")
QUERY = "The following example query drops an existing table."
PERMISSIONS = "The following IAM policy gives the minimum permissions required to drop an existing table."
POLICY = '''```
{
    "Version": "2012-10-17",
    "Statement": [
        {
            "Sid": "DropTable",
            "Effect": "Allow",
            "Action": [
                "glue:DeleteTable"
            ],
            "Resource": [
                "arn:aws:glue:us-west-2:{{111122223333}}:catalog",
                "arn:aws:glue:us-west-2:{{111122223333}}:table/example_db/example_tbl0"
            ]
        }
    ]
}
```'''
PAGE = f'''# IAM policies for Amazon Redshift Spectrum

## Amazon S3 permissions

Something else.

## Controlling access to the AWS Glue Data Catalog

{GRANTS} For example, you might want to expose only a few databases and tables to a specific IAM role.

### Policy for table operations

{QUERY}

```
DROP TABLE example_db.example_tbl0;
```

{PERMISSIONS}

{POLICY}

The following example queries add two partitions.

```
ALTER TABLE example_db.example_tbl0 ADD PARTITION (part=0) LOCATION 's3://test/part=0/';
ALTER TABLE example_db.example_t ADD PARTITION (part=1) LOCATION 's3://test/part=1/';
```

The following IAM policy gives the minimum permissions required to add partitions.

{POLICY}

## Related topics

Nothing here is read.
'''


def test_each_statement_of_the_section_is_read_with_its_queries_and_policy():
    built = f.build({f.PAGE: PAGE}.__getitem__)
    assert built["grants"] == GRANTS
    policy = [{"actions": ["glue:DeleteTable"],
               "resources": ["arn:aws:glue:us-west-2:111122223333:catalog",
                             "arn:aws:glue:us-west-2:111122223333:table/example_db/example_tbl0"]}]
    assert built["examples"] == [
        {"section": "Policy for table operations", "query": QUERY,
         "statements": ["DROP TABLE example_db.example_tbl0;"], "permissions": PERMISSIONS, "policy": policy},
        {"section": "Policy for table operations", "query": "The following example queries add two partitions.",
         "statements": ["ALTER TABLE example_db.example_tbl0 ADD PARTITION (part=0) LOCATION 's3://test/part=0/';\n"
                        "ALTER TABLE example_db.example_t ADD PARTITION (part=1) LOCATION 's3://test/part=1/';"],
         "permissions": "The following IAM policy gives the minimum permissions required to add partitions.",
         "policy": policy}]
    assert built["_source"]["pages"] == [f.PAGE]


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("## Controlling access to the AWS Glue Data Catalog", "## The Data Catalog"),
     "has no section"),
    (lambda page: page.replace(GRANTS, "Glue is used."),
     "no longer says the Data Catalog's access is controlled by the IAM policy"),
    (lambda page: page.replace(PERMISSIONS + "\n\n" + POLICY, ""),
     "before the policy of"),
    (lambda page: page.replace("\n\n" + POLICY + "\n\n## Related topics", "\n\n## Related topics"),
     "gives no policy after"),
    (lambda page: page.replace('"Effect": "Allow"', '"Effect": "Deny"', 1),
     "allows no list of actions on a list of resources"),
    (lambda page: page.replace('"Statement": [', '"Statement": [,', 1),
     "does not parse"),
    (lambda page: page.replace("```\nDROP TABLE", "```sql\nDROP TABLE"),
     "gives a sql block as a query"),
    (lambda page: page.replace(QUERY + "\n\n```\nDROP TABLE example_db.example_tbl0;\n```\n\n", ""),
     "after no query"),
    (lambda page: page.split("### Policy for table operations")[0],
     "gives no statement and policy"),
])
def test_a_page_of_another_layout_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build({f.PAGE: changed(PAGE)}.__getitem__)


def test_stale_compares_everything_but_the_date():
    vendored = f.build({f.PAGE: PAGE}.__getitem__)
    assert not f.stale(vendored, {f.PAGE: PAGE})
    assert f.stale(vendored, {f.PAGE: PAGE.replace("example_tbl0;", "example_tbl1;")})
    assert not f.stale({**vendored, "_source": {**vendored["_source"], "retrieved": "2000-01-01"}}, {f.PAGE: PAGE})
