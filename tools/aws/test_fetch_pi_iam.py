import pytest

import fetch_pi_iam as pi


def api_fields(page, **members):
    return "\n".join(
        f' ** {field} ** <a name="performanceinsights-{page}-{field}"></a>\n{body}'
        for field, body in members.items()
    )


def pages():
    return {
        "DimensionGroup": (
            "A logical grouping of Performance Insights metrics for a related subject area. "
            "For example, the `db.sql` dimension group consists of the following dimensions:\n"
            "+ `db.sql.id` - The SQL statement ID.\n"
            "+ `db.sql.db_id` - The native database ID.\n"
            "+ `db.sql.statement` - The full text.\n"
            "+ `db.sql_tokenized.id` - The SQL digest ID.\n\n"
            "## Contents\n"
        ) + api_fields(
            "Type-DimensionGroup",
            Group="The name of the dimension group.\n+ `db.application`\n+ `db.query_tokenized`\n"
                  "+ `db.sql`\n+ `db.user`",
            Dimensions="If absent, it signifies that all of the dimensions in the group were requested.\n"
                       "+ `db.query.tokenized.id`\n+ `db.sql.statement`\n+ `db.sql.tokenized_id` - "
                       "Amazon RDS returns `db.sql.tokenized_id` from the `db.sql` dimension group.\n+ `db.user.name`",
        ),
        "MetricQuery": api_fields(
            "Type-MetricQuery",
            Scope="Type: [DimensionGroup](API_DimensionGroup.md) object",
            Filters="A single filter for any other dimension.\nType: String to string map",
        ),
        "GetResourceMetrics": api_fields(
            "GetResourceMetrics-request",
            Queries="Type: Array of [MetricQuery](API_MetricQuery.md) objects",
        ),
        "DescribeDimensionKeys": api_fields(
            "DescribeDimensionKeys-request",
            GroupBy="Type: [DimensionGroup](API_DimensionGroup.md) object",
            PartitionBy="Type: [DimensionGroup](API_DimensionGroup.md) object",
            Filter="A single filter for any other dimension.\nType: String to string map",
        ),
        "GetDimensionKeyDetails": api_fields(
            "GetDimensionKeyDetails-request",
            Group="The name of the dimension group.",
            GroupIdentifier="The ID of the dimension group from which to retrieve dimension details.\n"
                            "+ `db.sql.id` for dimension group `db.sql` (Aurora and RDS only)\n"
                            "+ `db.execution_plan.id` for dimension group `db.execution_plan` (Aurora and RDS only)\n"
                            "+ `db.query.id` for dimension group `db.query` (DocumentDB only)\n"
                            "+ For the dimension group `db.lock_snapshot`, the `GroupIdentifier` is the epoch "
                            "timestamp.",
            RequestedDimensions="If absent, Performance Insights returns all dimension data within the specified "
                                "dimension group.\n+ `db.sql` - Use `db.sql.statement` or `statement`.\n"
                                "+ `db.execution_plan` - Use `db.execution_plan.raw_plan` or `raw_plan`.\n"
                                "+ `db.lock_snapshot` - Use `db.lock_snapshot.lock_trees` or `lock_trees`.\n"
                                "+ `db.query` - Use `db.query.statement` or `statement`.",
        ),
        "ListAvailableResourceDimensions": api_fields(
            "ListAvailableResourceDimensions-request",
            Scope="Returns the dimensions common for all the actions.\nValid Values: `GetDimensionKeyDetails`",
        ) + """
## Response Syntax
#### Sample Response
```
HTTP/1.1 200 OK

{"MetricDimensions": [{"Groups": [
    {"Group": "db.user", "Dimensions": [{"Identifier": "db.user.id"}, {"Identifier": "db.user.name"}]},
    ...
]}]}
```
""",
        "Policies": """
Use the `Scope` parameter in `ListAvailableResourceDimensions`. Values are as follows:
+ `GetDimensionKeyDetails`

{"Resource": "arn:aws:pi:us-east-1:123456789012:metrics/rds/db-EXAMPLE",
 "Condition": {"pi:Dimensions": ["db.sql.statement"]}}

// Request
{"ServiceType": "RDS", "Identifier": "db-EXAMPLE"}
// Response
{"MetricDimensions": [{"Groups": [
    {"Group": "db.application", "Dimensions": [
        // Removed by the policy in this example
        // {"Identifier": "db.application.name"}, // denied
    ]},
    ...
]}]}
```
""",
    }


def test_reads_documented_members_for_groups_filters_and_discovery():
    documented = pi.read_pages(pages())
    assert documented["reads"]["GetResourceMetrics"] == [
        {"at": ["Queries", "*", "Scope"], "type": "group"},
        {"at": ["Queries", "*", "Filters"], "type": "keys"},
    ]
    assert documented["details"]["dimensions"] == {
        "db.sql": ["db.sql.statement", "statement"], "db.query": ["db.query.statement", "statement"],
        "db.execution_plan": ["db.execution_plan.raw_plan", "raw_plan"],
        "db.lock_snapshot": ["db.lock_snapshot.lock_trees", "lock_trees"]}
    assert documented["discovery"]["member"] == "Scope"
    assert documented["arnExample"]["request"] == {"ServiceType": "RDS", "Identifier": "db-EXAMPLE"}


def test_uses_only_explicit_memberships_from_the_discovery_examples_and_api_prose():
    documented = pi.read_pages(pages())
    # The details page describes a `db.lock_snapshot` ID as a timestamp and names no dimension for it.
    assert documented["dimensions"]["membersByGroup"] == {
        "db.application": ["db.application.name"],
        "db.execution_plan": ["db.execution_plan.id"],
        "db.query": ["db.query.id"],
        "db.sql": ["db.sql.db_id", "db.sql.id", "db.sql.statement", "db.sql.tokenized_id", "db.sql_tokenized.id"],
        "db.user": ["db.user.id", "db.user.name"],
    }


def test_the_details_page_gives_the_id_of_each_group_it_lists():
    source = pages()
    source["GetDimensionKeyDetails"] = source["GetDimensionKeyDetails"].replace(
        "+ `db.execution_plan` - Use `db.execution_plan.raw_plan` or `raw_plan`.\n", "")
    with pytest.raises(ValueError, match="a dimension group it does not list"):
        pi.read_pages(source)
    source["GetDimensionKeyDetails"] = source["GetDimensionKeyDetails"].replace(" for dimension group ", " of ")
    with pytest.raises(ValueError, match="no longer lists the ID of each dimension group"):
        pi.read_pages(source)


def test_refuses_a_disagreement_between_the_example_policy_and_the_api():
    source = pages()
    source["Policies"] = source["Policies"].replace("+ `GetDimensionKeyDetails`", "+ `GetResourceMetrics`")
    with pytest.raises(ValueError, match="disagree on response action selection"):
        pi.read_pages(source)
