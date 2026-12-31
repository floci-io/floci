#!/usr/bin/env python3
"""Tests for fetch_tag_policy_resource_types.py."""
from __future__ import annotations

import pytest

import fetch_tag_policy_resource_types as f

HEAD = ("<thead><tr><th><code></code></th><th></th><th></th><th colspan=\"2\">Basic Compliance Rules</th>"
        "<th colspan=\"2\"> Required Tag Keys </th></tr><tr>"
        + "".join(f"<th><code>{name}</code></th>" for name in f.HEADERS[1]) + "</tr></thead>")


def row(resource_type: str, aliases: list[str], *answers: str, service: str | None = None) -> str:
    cells = [] if service is None else [f'<td rowspan="2" tabindex="-1"><code>{service}</code></td>']
    cells += [f'<td tabindex="-1"><code>{resource_type}</code></td>',
              "<td><ul>" + "".join(f"<li><p>{alias}</p></li>" for alias in aliases) + "</ul></td>"]
    return "<tr>" + "".join(cells + [f"<td>\n <code>{answer}</code></td>" for answer in answers]) + "</tr>"


def page(*rows: str, head: str = HEAD) -> str:
    return f'<table id="t">{head}{"".join(rows)}</table>'


BUCKET = row("s3:bucket", ["AWS::S3::Bucket"], "Yes", "Yes", "Yes", "Yes", service="Amazon S3 [s3]")


def built(*rows: str, head: str = HEAD) -> dict:
    return f.build(lambda url: page(*rows, head=head))


def test_every_row_is_copied_with_its_cloudformation_types_and_modes():
    found = built(BUCKET, row("s3:ALL_SUPPORTED", ["N/A"], "No", "Yes", "Yes", "Yes"),
                  row("appsync:apis", ["AWS::AppSync::Api", "AWS::AppSync::GraphQLApi"], "Yes", "No", "No", "No",
                      service="AWS AppSync [appsync]"),
                  row("AWS::GuardDuty::PublishingDestination", ["AWS::GuardDuty::PublishingDestination"], "Yes", "No",
                      "No", "No"))
    assert found["cloudFormationTypes"] == {
        "AWS::GuardDuty::PublishingDestination": ["AWS::GuardDuty::PublishingDestination"],
        "appsync:apis": ["AWS::AppSync::Api", "AWS::AppSync::GraphQLApi"],
        "s3:ALL_SUPPORTED": [],
        "s3:bucket": ["AWS::S3::Bucket"],
    }
    assert found["complianceReporting"] == ["AWS::GuardDuty::PublishingDestination", "appsync:apis", "s3:bucket"]
    for field in f.MODES[1:]:
        assert found[field] == ["s3:ALL_SUPPORTED", "s3:bucket"]


def test_a_yes_with_an_asterisk_is_listed_as_limited_too():
    found = built(row("iam:role", ["AWS::IAM::Role"], "No", "No", "Yes *", "Yes", service="AWS IAM [iam]"), BUCKET)
    assert found["requiredTagReporting"] == ["iam:role", "s3:bucket"]
    assert found[f.IAC_ONLY] == ["iam:role"]


@pytest.mark.parametrize("rows, head", [
    ([BUCKET, BUCKET], HEAD),
    ([row("s3:bucket", ["AWS::S3::Bucket"], "Yes", "Maybe", "Yes", "Yes")], HEAD),
    ([row("s3:bucket", ["AWS::S3::Bucket"], "Yes *", "Yes", "Yes", "Yes")], HEAD),
    ([row("s3:bucket", ["AWS::S3::Bucket"], "Yes", "Yes", "Yes")], HEAD),
    ([row("s3:bucket", ["a bucket"], "Yes", "Yes", "Yes", "Yes")], HEAD),
    ([row("s3:bucket", [], "Yes", "Yes", "Yes", "Yes")], HEAD),
    ([row("buckets", ["AWS::S3::Bucket"], "Yes", "Yes", "Yes", "Yes")], HEAD),
    ([BUCKET], HEAD.replace("Enforcement Mode", "Enforcement")),
    ([], HEAD),
])
def test_a_page_laid_out_otherwise_is_refused(rows, head):
    with pytest.raises(ValueError, match="its layout changed"):
        built(*rows, head=head)


def test_the_vendored_file_is_what_the_fetcher_writes():
    vendored = f.vendored_sources.json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert set(vendored) == {"_source", *f.FIELDS}
    assert set(vendored["requiredTagReporting"]) <= set(vendored["cloudFormationTypes"])
