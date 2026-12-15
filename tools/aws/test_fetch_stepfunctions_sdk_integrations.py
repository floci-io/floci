#!/usr/bin/env python3
"""Tests for fetch_stepfunctions_sdk_integrations.py, on a page in the layout of the Step Functions Developer Guide."""
from __future__ import annotations

import json

import pytest

import fetch_stepfunctions_sdk_integrations as f
import vendored_sources

PAGE = '''# Learning to use AWS service SDK integrations in Step Functions

## Using AWS SDK service integrations

Unsupported operations are listed under each service.

## Supported AWS SDK service integrations
<a name="supported-services-awssdk-list"></a>

 The *Task state resource* (Resource) shows the syntax to call a specific API action for the service.

**Important**  
New actions and updates to already supported actions, such as new parameters, will not be immediately available after service SDK updates.

**Amazon A2I**  
Task state resource: `arn:aws:states:::aws-sdk:sagemakera2iruntime:{{[apiAction]}}`  
Exception prefix: `SageMakerA2IRuntime`

**AWS Application Discovery Service**  
Task state resource: `arn:aws:states:::aws-sdk:applicationdiscovery:{{[apiAction]}}`  
Exception prefix: `ApplicationDiscovery`  
**Unsupported operations:** `DescribeExportConfigurations`, `ExportConfigurations`

**AWS Security Token Service**  
Task state resource: `arn:aws:states:::aws-sdk:sts:{{[apiAction]}}`  
Exception prefix: `Sts`  
**Unsupported operations:** `AssumeRole`, `AssumeRoleWithSAML`, `AssumeRoleWithWebIdentity`

**AWS Signer**  
Task state resource: `arn:aws:states:::aws-sdk:signer:{{[apiAction]}}`  
Exception prefix: `Signer`
'''


def test_the_services_and_their_unsupported_operations_are_read():
    built = f.build(lambda url: PAGE)
    assert built["services"] == ["applicationdiscovery", "sagemakera2iruntime", "signer", "sts"]
    assert built["unsupportedOperations"] == {
        "applicationdiscovery": ["DescribeExportConfigurations", "ExportConfigurations"],
        "sts": ["AssumeRole", "AssumeRoleWithSAML", "AssumeRoleWithWebIdentity"]}
    assert built["_source"]["pages"] == [f.PAGE]


def test_the_note_before_the_list_and_the_last_service_are_not_mistaken():
    services, unsupported = f.integrations(PAGE)
    assert "signer" in services
    assert "signer" not in unsupported


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace(f.LIST_HEADING, "## Services"), "no '## Supported AWS SDK service integrations'"),
    (lambda page: page.replace("Task state resource: `arn:aws:states:::aws-sdk:signer:{{[apiAction]}}`  \n", ""),
     "no task state resource"),
    (lambda page: page.replace("aws-sdk:signer:", "aws-sdk:sts:"), "twice"),
    (lambda page: page.replace("`AssumeRole`, `AssumeRoleWithSAML`", "`AssumeRole` and `AssumeRoleWithSAML`"),
     "in a layout it did not use"),
    (lambda page: page.replace("**AWS Signer**  \n", "**AWS Signer**\n"), "outside a service heading"),
    (lambda page: page + "\n**Unsupported operations:** `Chat`\n", "outside a service"),
    (lambda page: page.split(f.LIST_HEADING)[0] + f.LIST_HEADING + "\n", "lists no service"),
])
def test_a_page_laid_out_otherwise_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.integrations(changed(PAGE))


def test_the_vendored_file_is_stale_once_the_page_says_something_else():
    vendored = json.loads(json.dumps(f.build(lambda url: PAGE)))
    assert not vendored_sources.stale(vendored, f.build(lambda url: PAGE), f.FIELDS)
    assert vendored_sources.stale(vendored, f.build(lambda url: PAGE.replace("`AssumeRole`, ", "")), f.FIELDS)
    assert vendored_sources.stale(vendored, f.build(lambda url: PAGE.replace("aws-sdk:signer:", "aws-sdk:sign:")),
                                  f.FIELDS)
