#!/usr/bin/env python3
"""Tests for fetch_ec2_conditions.py, on a page in the Service Authorization Reference's markup."""
from __future__ import annotations

import pytest

import fetch_ec2_conditions as f


def row(key: str, description: str, kind: str = "String") -> str:
    return f'<tr><td><a id="{key}"></a>{key}</td><td>{description}</td><td>{kind}</td></tr>'


ARN_OF = row("ec2:LaunchTemplate", "Filters access by the ARN of a launch template", "ARN")
SPECIFIED_IN = row("ec2:IsLaunchTemplateResource",
                   "Filters access by whether users are able to override resources that are specified in the launch "
                   "template", "Bool")
ALIASES = row("ec2:Owner",
              "Filters access by the owner of the resource (amazon, aws-marketplace, or an AWS account ID)")
SERVICE_ALIASES = row("ec2:VpceServiceOwner",
                      "Filters access by the service owner of the VPC endpoint service (amazon, aws-marketplace, or an "
                      "AWS account ID)")
# "the ARN of the <thing>" names the thing a resource is of, not one a request uses: what the key holds.
OF_THE = row("ec2:Subnet", "Filters access by the ARN of the subnet", "ARN")
OTHER = row("ec2:InstanceType", "Filters access by the type of the instance")
# The page doubles the article on one row.
DOUBLED = row("ec2:VolumeIops", "Filters access by the the number of input/output operations per second (IOPS) "
                                "provisioned for the volume", "Numeric")
VALUES = row("ec2:PlacementGroupStrategy", "Filters access by the instance placement strategy used by the placement "
                                           "group (cluster, spread, or partition)")
TWO_VALUES = row("ec2:MetadataHttpTokens", "Filters access by whether tokens are required when calling the instance "
                                           "metadata service (optional or required)")
NO_FORM = row("ec2:Encrypted", "Filters access by whether the EBS volume is encrypted", "Bool")
ROWS = ARN_OF + SPECIFIED_IN + ALIASES + SERVICE_ALIASES + OF_THE + OTHER + DOUBLED + VALUES + TWO_VALUES + NO_FORM


def action(name: str, description: str, rowspan: int = 1) -> str:
    return (f'<tr><td rowspan="{rowspan}"><p><span id="list_ec2-action-{name}"></span><a href="#">{name}</a></p></td>'
            f'<td rowspan="{rowspan}"><p>{description}</p></td><td><p>fleet*</p></td><td></td><td>Write</td></tr>')


FLEET_SAYS = ("Grants permission to launch an EC2 Fleet. Resource-level permissions for this action do not include the "
              "resources specified in a launch template. To specify resource-level permissions for resources specified "
              "in a launch template, you must include the resources in the RunInstances action statement")
FLEET = action("CreateFleet", FLEET_SAYS, rowspan=2) + "<tr><td><p>instance*</p></td><td></td></tr>"
PLAIN = action("CreateVpc", "Grants permission to create a VPC with a specified CIDR block")


def page(rows: str = ROWS, actions: str = FLEET + PLAIN) -> str:
    return (f"<table><tr><th>Actions</th><th>Description</th><th>Resource types (*required)</th>"
            f"<th>Condition keys</th><th>Dependent actions</th></tr>{actions}</table>"
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>")


LISTS = ("<p>The following example restricts permissions to the tag <code>purpose=testing</code>. It also gives users "
         "access to the resources specified in a launch template: AMIs, instance types, volumes, key pairs, network "
         "interfaces, and security groups. For more information, see the guide.</p>"
         "<p>To specify resource-level permissions for resources specified in a launch template, you must include the "
         "resources in the RunInstances action statement. It also gives users access to the resources specified in a "
         "launch template: network interfaces, key pairs, and volumes.</p>")


def pages(reference: str | None = None, listing: str = LISTS):
    """A fetch of the Service Authorization Reference's page and the Auto Scaling guide's."""
    return lambda url: listing if url == f.LISTING_PAGE else (page() if reference is None else reference)


def test_a_key_on_the_arn_of_a_thing_a_request_uses_is_read_with_the_thing():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:LaunchTemplate"] == {"key": "ec2:LaunchTemplate", "arnOf": "launch template",
                                          "row": "Filters access by the ARN of a launch template"}


def test_a_key_on_whether_a_resource_is_one_a_thing_specifies_is_read_with_the_thing():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:IsLaunchTemplateResource"]["specifiedIn"] == "launch template"
    assert "arnOf" not in keys["ec2:IsLaunchTemplateResource"]


def test_a_key_holding_an_alias_or_an_account_is_read_with_the_aliases():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:Owner"] == {"key": "ec2:Owner", "aliases": ["amazon", "aws-marketplace"],
                                 "row": "Filters access by the owner of the resource (amazon, aws-marketplace, or an "
                                        "AWS account ID)"}
    # The thing's words may be capitalized.
    assert keys["ec2:VpceServiceOwner"]["aliases"] == ["amazon", "aws-marketplace"]


def test_a_key_of_a_few_values_is_read_with_the_values():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:PlacementGroupStrategy"] == {
        "key": "ec2:PlacementGroupStrategy", "values": ["cluster", "spread", "partition"],
        "row": "Filters access by the instance placement strategy used by the placement group (cluster, spread, or "
               "partition)"}
    # Two values, with no comma.
    assert keys["ec2:MetadataHttpTokens"]["values"] == ["optional", "required"]
    # An alias row's values are its aliases alone.
    assert "values" not in keys["ec2:Owner"]


def test_a_key_saying_what_it_holds_is_read_with_that_past_the_article():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:InstanceType"] == {"key": "ec2:InstanceType", "describes": "type of the instance",
                                        "row": "Filters access by the type of the instance"}
    assert keys["ec2:Subnet"]["describes"] == "ARN of the subnet"
    # The article the page doubles is dropped with the other.
    assert keys["ec2:VolumeIops"]["describes"] == ("number of input/output operations per second (IOPS) provisioned "
                                                   "for the volume")


def test_a_row_in_no_form_is_not_read():
    keys = {entry["key"] for entry in f.build(pages())["keys"]}
    assert "ec2:Encrypted" not in keys


def test_an_action_whose_launch_templates_resources_are_checked_as_another_is_read_with_both():
    assert f.build(pages())["actions"] == [
        {"action": "CreateFleet", "thing": "launch template", "checkedAs": "RunInstances", "row": FLEET_SAYS}]


def test_an_action_saying_it_in_other_words_is_refused():
    changed = FLEET_SAYS.replace("you must include the resources in the RunInstances action statement",
                                 "include the resources in a RunInstances statement")
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages(page(actions=action("CreateFleet", changed) + PLAIN)))


def test_each_list_of_the_resources_a_thing_specifies_is_read_with_the_thing_as_it_stands():
    assert f.build(pages())["specified"] == [
        {"thing": "launch template", "resources": ["AMIs", "instance types", "volumes", "key pairs",
                                                   "network interfaces", "security groups"],
         "row": "It also gives users access to the resources specified in a launch template: AMIs, instance types, "
                "volumes, key pairs, network interfaces, and security groups."},
        {"thing": "launch template", "resources": ["network interfaces", "key pairs", "volumes"],
         "row": "It also gives users access to the resources specified in a launch template: network interfaces, key "
                "pairs, and volumes."}]


def test_a_list_in_other_words_is_refused():
    changed = LISTS.replace("key pairs, and volumes.", "key pairs; and volumes.")
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages(listing=changed))


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table"):
        f.build(pages("<table><tr><th>Key</th></tr></table>"))
    for left_out in (ARN_OF, SPECIFIED_IN, ALIASES + SERVICE_ALIASES, VALUES + TWO_VALUES,
                     OF_THE + OTHER + DOUBLED):
        with pytest.raises(ValueError, match="gives no key"):
            f.build(pages(page(ROWS.replace(left_out, ""))))
    with pytest.raises(ValueError, match="gives no action"):
        f.build(pages(page(actions=PLAIN)))
    with pytest.raises(ValueError, match="lists no resources"):
        f.build(pages(listing="<p>Launch templates.</p>"))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, page(), LISTS)
    assert f.stale(vendored, page(ROWS.replace("a launch template", "a launch configuration")), LISTS)
    assert f.stale(vendored, page(ROWS.replace("aws-marketplace, ", "")), LISTS)
    assert f.stale(vendored, page(ROWS.replace("spread, or partition", "or spread")), LISTS)
    assert f.stale(vendored, page(ROWS.replace("type of the instance", "type of an instance")), LISTS)
    assert f.stale(vendored, page(actions=action("CreateFleet", FLEET_SAYS.replace("RunInstances", "CreateFleet"))),
                   LISTS)
    assert f.stale(vendored, page(), LISTS.replace("network interfaces, key pairs, and volumes",
                                                   "key pairs and volumes"))
