#!/usr/bin/env python3
"""Vendor what AWS's API references and guides say of the request members the passed-roles rule reads wrong into
tools/aws/sources/<namespace>-roles.json, a source of the passed-roles table for each namespace below.

regen_iam_passed_roles.py reads a member of a request as a role it passes by the member's name, and the service its
role goes to from the Service Reference. Each page this script reads says one of three things the name and the
reference cannot:

- A member the rule reads names no role the request passes (`passesNone`): a role the request names for something
  else, as the roles a Budgets IAM action attaches its policy to ("A list of roles to be attached", beside "The Amazon
  Resource Name (ARN) of the policy to be attached"), one another role assumes ("This is assumed through the roleArn
  for the pipeline"), one held elsewhere (the Redshift cluster's, "The IAM role attached to your Redshift cluster", or
  one created "in every account that you want to target"), one the service's own role passes later ("The SageMaker AI
  execution role also has the special permission called iam:PassRole which allows SageMaker AI to pass temporary
  runtime execution roles", or the roles of the ECS task a pipe's target call starts, a call for which "EventBridge
  Pipes uses the IAM role that you specify on the pipe"), one the request takes away ("Zero or more IAM roles in ARN
  format to disassociate from the cluster"), one the request names as the default of the roles it holds ("the IAM role
  that was set as default for the cluster"), or a role that is no IAM role at all ("The Snowflake role you wish to
  configure", "The Amazon Redshift system-defined roles that an IdP group can grant", or a QuickSight data source's
  "DatabaseAccessControlRole", for which "the default Snowflake role is used"). A member holding others holds none
  when it is a list the request's own parameters are only compared with ("The API operation compares the
  DataSourceParameters structure that's in the request with the structures in the AlternateDataSourceParameters
  allow list"), every role under it left out.
- A member the rule does not read names one (`namesRole`), by its description ("This is the ARN of the IAM role in
  your AWS account that Amazon Cognito will use to send SMS messages"), the description of a key of the map it is
  ("The LAUNCH_ROLE key accepts role ARNs"), or a guide's page ("The IAM role that defines the view must have ... The
  iam:PassRole permission for AWS Glue and Lake Formation").
- A member the rule does not read names an instance profile, whose role is the one passed (`namesInstanceProfile`), by
  its description ("The Amazon Resource Name (ARN) of the instance profile") and the IAM user guide's "Use an instance
  profile to pass an IAM role to an EC2 instance".
- A member names an Automation runbook, whose assumeRole is the role passed (`namesRunbook`): a constant ARN, or the
  runbook parameter it names, as the request's parameters or else the runbook's default give it. The Systems Manager
  guide's Automation variables page names those two forms ("Constant ARN assumeRole at creation", "Runbook parameter
  supplied for AssumeRole when the automation is started"), its troubleshooting page says starting an automation needs
  iam:PassRole on that role ("The user attempting to start the automation doesn't have PassRole permission for the
  assume role"), and the members beside it give the runbook's version and parameters (`runbook`), each by its entry, with the path in
  a structured parameter value to the values it gives (Config's StaticValue.Values, "the ARN of the assumed role").
- A member the rule does not read names an ECS task definition, whose roles are the ones passed (`namesTaskDefinition`),
  by its description ("The family and revision (family:revision) or full ARN of the task definition to run") and the
  ECS developer guide's "you must add iam:PassRole permissions for each task execution role, task role, or task role
  override", with the services its roles go to as a member's whose role goes to a service (`trustedBy`).
- A member the rule does not read names a launch template, whose instance profile's roles are the ones passed
  (`namesLaunchTemplate`), by its description and the Auto Scaling user guide's "The iam:PassRole permission is needed
  on the IAM identity (user or role) that creates or updates an Auto Scaling group using a launch template that
  specifies an instance profile", with the service the iam:PassRole policy on that page lets the role go to
  (`passedToService`), the keys of the structure naming a template (`launchTemplate`), and the operations the guide
  names as checking it (`checks`: "When a user calls the CreateAutoScalingGroup , UpdateAutoScalingGroup , or
  StartInstanceRefresh APIs"). A refresh's desired template takes what it leaves out from its group's (`appliedTo`:
  "a new version of the current launch template").
- A member naming an instance, whose instance profile's roles are the ones passed (`namesInstance`), naming nothing
  while the request names a member a page says overrides what it takes (`unless`: "you can override the following
  attributes by specifying them as part of the same request: ... instance profile").
- A role a member names that the request passes no permission for (`exceptRoles`): the default an entry names ("By
  default, Amazon EC2 Auto Scaling uses a service-linked role named AWSServiceRoleForAutoScaling"), joined to the
  guide's "specify a custom suffix service-linked role in the request require the iam:PassRole permission".
- A member naming the role another operation's member does, described in the same words (`sameRoleAs`), whose
  service is the one the reference passes that operation's roles to.
- A role the request passes where a member names none (`absentRole`), by a guide sentence naming the member, the
  operations and the role ("Even when you don't specify the AdministrationRoleARN parameter, the IAM principal calling
  CreateStackSet or UpdateStackSet must have iam:PassRole permission for the AWSCloudFormationStackSetAdministrationRole
  role"), but not while another member holds a value its entry lists and says has the service make the roles itself
  (`absentUnless`: "With service-managed permissions, StackSets automatically creates the IAM roles required"), read on
  an update from the resource the request names (`heldBy`) where the entry says the update does not change it ("You
  cannot modify PermissionModel if there are stack instances associated with your stack set").
- A member holding a JSON document one of whose keys names a role (`document`): a CloudWatch Logs subscription
  filter policy's "RoleArn The ARN of an IAM role that grants CloudWatch Logs permissions to deliver ingested log
  events to the destination stream", and a Service Catalog launch constraint's `RoleArn` and `LocalRoleName`. A
  document its member's own sentence says may be YAML is read as YAML while another member of the request holds the
  value that member's entry lists for it, and as JSON otherwise (`documentYamlWhen`), as an SSM document's content
  ("The content for the new SSM document in JSON or YAML format") is in the format its `DocumentFormat` names ("The
  document format can be JSON, YAML, or TEXT. JSON is the default format."). Its Automation runbook's constant
  `assumeRole` is the role the Automation variables page says the request is checked for ("Constant ARN assumeRole at
  creation. An authorization check is performed to verify that the calling user is permitted to pass the given
  assumeRole").
- A member naming a role only when another member of the request holds a value its entry lists (`when`), as
  SetTopicAttributes' `AttributeValue` does when its `AttributeName` is one of the delivery status roles the
  AttributeName entry lists ("HTTPSuccessFeedbackRoleArn – Indicates successful message delivery status"), and, on
  an update naming a resource (`heldBy`), the other member being the resource's, as an update of a launch constraint,
  whose request names no type, goes by the type of "The identifier of the constraint". For a member of a structure the
  request holds, the other member is that structure's, and its value may be a row of a guide's table whose description
  says what the member names, as RDS's guide gives the option setting whose `Value` is a role: "IAM_ROLE_ARN ... The
  ARN of the IAM role that grants access to the S3 bucket where you want to store your audit logs."
- The service a member's role goes to, where the reference passes an operation's roles to several (`trustedBy`): the
  service principals the trust policies on the guide's page of that role name ("Create the CodePipeline service role
  (CLI)", `"Service": "codepipeline.amazonaws.com"`), for a member the rule reads or one it does not (`namesRole` with
  the role's page), as an Automation runbook's assumeRole goes to the service its page's trust policy names ("Use the
  following procedure to create a service role (or assume role) for Systems Manager Automation"). A page describing
  several roles gives each its trust policy in a section of its own (`roleSection`), as AppFlow's does, and a section
  whose sentence names the service using the role gives that service: Security Lake's "a partition updater AWS Lambda
  function".
- A service the reference passes a namespace's roles to that serves its preview environment at an endpoint of its own
  (`previews`): "To create an instance in the Database Preview Environment using the RDS API or the AWS CLI, use the
  following endpoint. rds-preview.us-east-2.amazonaws.com". The endpoint is the service's name, a Region and
  amazonaws.com, so the service is the name before the Region: `rds-preview`.
- The Automation runbooks AWS owns, whose content Floci holds no copy of, with the parameter naming the role each runs
  with (`ownedRunbooks`). The Systems Manager Automation Runbook Reference describes each, one page to a runbook its
  table of contents lists ("This reference includes topics that describe each of the Systems Manager runbooks that are
  owned by AWS, AWS Support, and AWS Config"). A runbook's role parameter is the one its page describes as the role
  that allows Automation to perform the actions on your behalf, as the Automation variables page's example runbook
  names the parameter it describes so in its `assumeRole` ("assumeRole: '{{AutomationAssumeRole}}'", "The ARN of the
  role that allows Automation to perform the actions on your behalf"). A page describing no parameter so names its
  role in the sentence its required permissions open with, the parameter other pages describe as their role: "The
  AutomationAssumeRole parameter requires the following actions to successfully use the runbook."
- The Automation system variables a runbook names the account and the partition it runs in by (`runbookVariables`),
  as the Automation variables page's table of system variables describes them ("global:ACCOUNT_ID: The AWS account ID
  of the user or role in which Automation runs").

Each member is declared below by the page and entry describing it (by the entry's id, or on a page whose entries carry
none, as the Redshift API reference's do, by the term it is listed under) and the literal sentence saying it, each
sentence a regular expression the page's text must match; a second page a sentence joins it to (`guide`) is declared
the same way. A sentence that no longer matches fails the script, as a page whose layout changed does. This script
copies each member's description as it stands, the sentences it matched, and the title and trust policies of the page
of its role. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_member_roles.py           # rewrite the vendored files from the pages
    python3 tools/aws/fetch_member_roles.py --verify  # online: the files still say what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urljoin, urlsplit

from fetch_aps_kms_permissions import section
from fetch_batch_roles import SERVICE_RE, body, code, statements, text, trusted_by
import vendored_sources

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCES = REPO_ROOT / "tools/aws/sources"

AMP = "https://docs.aws.amazon.com/prometheus/latest/APIReference/"
APPFLOW = "https://docs.aws.amazon.com/appflow/1.0/APIReference/"
APPFLOW_GUIDE = "https://docs.aws.amazon.com/appflow/latest/userguide/"
PARTNER_CENTRAL = "https://docs.aws.amazon.com/partner-central/latest/APIReference/"
QUICK_SETUP = "https://docs.aws.amazon.com/quick-setup/latest/APIReference/"
SECURITY_LAKE = "https://docs.aws.amazon.com/security-lake/latest/APIReference/"
SECURITY_LAKE_GUIDE = "https://docs.aws.amazon.com/security-lake/latest/userguide/"
AMP_GUIDE = "https://docs.aws.amazon.com/prometheus/latest/userguide/"
AUTOSCALING = "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/"
CLOUDFORMATION = "https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/"
CLOUDFORMATION_GUIDE = "https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/"
AUTOSCALING_GUIDE = "https://docs.aws.amazon.com/autoscaling/ec2/userguide/"
BUDGETS = "https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/"
CODEPIPELINE = "https://docs.aws.amazon.com/codepipeline/latest/APIReference/"
CONFIG = "https://docs.aws.amazon.com/config/latest/APIReference/"
CONFIG_GUIDE = "https://docs.aws.amazon.com/config/latest/developerguide/"
CODEPIPELINE_GUIDE = "https://docs.aws.amazon.com/codepipeline/latest/userguide/"
COGNITO = "https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/"
DMS = "https://docs.aws.amazon.com/dms/latest/APIReference/"
EC2 = "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/"
ECS = "https://docs.aws.amazon.com/AmazonECS/latest/APIReference/"
ECS_GUIDE = "https://docs.aws.amazon.com/AmazonECS/latest/developerguide/"
FIREHOSE = "https://docs.aws.amazon.com/firehose/latest/APIReference/"
LOGS = "https://docs.aws.amazon.com/AmazonCloudWatchLogs/latest/APIReference/"
MARKETPLACE = "https://docs.aws.amazon.com/marketplace-catalog/latest/api-reference/"
GLUE = "https://docs.aws.amazon.com/glue/latest/webapi/"
GLUE_GUIDE = "https://docs.aws.amazon.com/glue/latest/dg/"
IAM_GUIDE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/"
LAKE_FORMATION_GUIDE = "https://docs.aws.amazon.com/lake-formation/latest/dg/"
OPENSEARCH = "https://docs.aws.amazon.com/opensearch-service/latest/APIReference/"
OPENSEARCH_GUIDE = "https://docs.aws.amazon.com/opensearch-service/latest/developerguide/"
PIPES = "https://docs.aws.amazon.com/eventbridge/latest/pipes-reference/"
PIPES_GUIDE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/"
QUICK_GUIDE = "https://docs.aws.amazon.com/quick/latest/userguide/"
QUICKSIGHT = "https://docs.aws.amazon.com/quicksight/latest/APIReference/"
RDS = "https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/"
RDS_GUIDE = "https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/"
REDSHIFT = "https://docs.aws.amazon.com/redshift/latest/APIReference/"
REDSHIFT_DATABASE_GUIDE = "https://docs.aws.amazon.com/redshift/latest/dg/"
REDSHIFT_GUIDE = "https://docs.aws.amazon.com/redshift/latest/mgmt/"
REDSHIFT_SERVERLESS = "https://docs.aws.amazon.com/redshift-serverless/latest/APIReference/"
SAGEMAKER = "https://docs.aws.amazon.com/sagemaker/latest/APIReference/"
SAGEMAKER_GUIDE = "https://docs.aws.amazon.com/sagemaker/latest/dg/"
SERVICE_CATALOG = "https://docs.aws.amazon.com/servicecatalog/latest/APIReference/"
SNS = "https://docs.aws.amazon.com/sns/latest/api/"
SNS_GUIDE = "https://docs.aws.amazon.com/sns/latest/dg/"
SSM = "https://docs.aws.amazon.com/systems-manager/latest/APIReference/"
SSM_GUIDE = "https://docs.aws.amazon.com/systems-manager/latest/userguide/"
VPC_GUIDE = "https://docs.aws.amazon.com/vpc/latest/userguide/"

# What each kind of declaration says of its member.
READS = ("passesNone", "namesRole", "namesInstanceProfile", "namesTaskDefinition", "namesLaunchTemplate",
         "namesInstance", "namesRunbook", "sameRoleAs", "trustedBy")

# Each namespace's members, each by the request's own member of an operation (`operation`) or a member of a type a
# request holds (`type`), and for a map, the key whose value names the role (`key`): the page and entry describing it
# (`entry`, its id, or `term`, the term it is listed under on a page whose entries carry no id) and the sentence of
# that description saying what it `reads`. A `guide` is a second page, or another entry of the
# same page, whose sentence the first joins: its expression may name a group the first captures, as `{role}`. A map
# key described on another page must be listed among the valid keys of the member's own entry (`keysIn`). A member
# whose role goes to a service gives the page of that role (`rolePage`) and the title of that page (`roleTitle`) or its
# sentence (`roleSays`) joining the description to it.
LAUNCH_TEMPLATE_GUIDE = {"page": AUTOSCALING_GUIDE + "us-iam-role.html",
                         "says": r"The iam:PassRole permission is needed on the IAM identity \(user or role\) that creates "
                                 r"or updates an Auto Scaling group using a launch template that specifies an instance "
                                 r"profile\."}
STACK_SET_DEFAULT = {"page": CLOUDFORMATION_GUIDE + "stacksets-prereqs-self-managed.html",
                     "says": r"Even when you don't specify the (?P<member>[A-Za-z]+) parameter, the IAM principal calling "
                             r"(?P<operations>[A-Z][A-Za-z]+(?:,? (?:or )?[A-Z][A-Za-z]+)*) must have iam:PassRole "
                             r"permission for the (?P<role>[A-Za-z0-9+=,.@_-]+) role\.",
                     "unlessHolds": {"member": "PermissionModel", "value": "SERVICE_MANAGED", "term": "PermissionModel",
                                     "says": r"With service-managed permissions, StackSets automatically creates the IAM "
                                             r"roles required to deploy to accounts managed by AWS Organizations\."}}
# A runbook's assumeRole is the role a request running it passes: the Systems Manager guide's Automation variables page
# checks a constant ARN and takes a runbook parameter the request supplies, which the runbook declares.
RUNBOOK = {"page": SSM_GUIDE + "automation-variables.html",
           "constant": r"Constant ARN assumeRole at creation\.",
           "parameter": r"Runbook parameter supplied for AssumeRole when the automation is started\. Must be defined "
                        r"in the parameter list of the runbook\.",
           "check": {"page": SSM_GUIDE + "automation-troubleshooting.html",
                     "says": r"The user attempting to start the automation doesn't have PassRole permission for the "
                             r"assume role\."}}
DECLARATIONS: dict[str, tuple[dict, ...]] = {
    "appflow": tuple(
        {"type": "RedshiftConnectorProfileProperties", "member": member, "reads": "trustedBy",
         "page": APPFLOW + "API_RedshiftConnectorProfileProperties.html",
         "entry": f"appflow-Type-RedshiftConnectorProfileProperties-{member}", "says": says,
         "rolePage": APPFLOW_GUIDE + "security_iam_service-role-policies.html", "roleSection": anchor}
        for member, says, anchor in (
            ("dataApiRoleArn", r"see Allow Amazon AppFlow to access Amazon Redshift databases with the Data API ?\.",
             "access-redshift"),
            ("roleArn", r"see Allow Amazon Redshift to access your Amazon AppFlow data in Amazon S3 ?\.",
             "redshift-access-s3"))),
    "partnercentral": (
        {"operation": "PutSellingSystemSettings", "member": "ResourceSnapshotJobRoleIdentifier", "reads": "namesRole",
         "page": PARTNER_CENTRAL + "API_PutSellingSystemSettings.html",
         "entry": "AWSPartnerCentral-PutSellingSystemSettings-request-ResourceSnapshotJobRoleIdentifier",
         "says": r"Specifies the ARN of the IAM Role used for resource snapshot job executions\."},
    ),
    "securitylake": (
        {"type": "DataLakeReplicationConfiguration", "member": "roleArn", "reads": "trustedBy",
         "page": SECURITY_LAKE + "API_DataLakeReplicationConfiguration.html",
         "entry": "securitylake-Type-DataLakeReplicationConfiguration-roleArn",
         "says": r"Replication settings for the Amazon S3 buckets\.",
         "rolePage": SECURITY_LAKE_GUIDE + "add-rollup-region.html", "roleSection": "iam-role-replication"},
        {"operation": "CreateDataLake", "member": "metaStoreManagerRoleArn", "reads": "trustedBy",
         "page": SECURITY_LAKE + "API_CreateDataLake.html",
         "entry": "securitylake-CreateDataLake-request-metaStoreManagerRoleArn",
         "says": r"used to create and update the AWS Glue table\. This table contains partitions",
         "rolePage": SECURITY_LAKE_GUIDE + "add-rollup-region.html", "roleSection": "iam-role-partitions",
         "roleSays": r"This IAM role grants permissions for a partition updater AWS (?P<service>[A-Z][a-z]+) function "
                     r"used by Security Lake to register AWS Glue partitions"},
    ),
    "ssm-quicksetup": tuple(
        {**holder, "member": member, "entry": f"{entry}-{member}", **read}
        for holder, entry in (
            ({"type": "ConfigurationDefinitionInput", "page": QUICK_SETUP + "API_ConfigurationDefinitionInput.html"},
             "quicksetup-Type-ConfigurationDefinitionInput"),
            ({"operation": "UpdateConfigurationDefinition",
              "page": QUICK_SETUP + "API_UpdateConfigurationDefinition.html"},
             "quicksetup-UpdateConfigurationDefinition-request"))
        for member, read in (
            ("LocalDeploymentAdministrationRoleArn", {
                "reads": "trustedBy",
                "says": r"The ARN of the IAM role used to administrate local configuration deployments\.",
                "rolePage": SSM_GUIDE + "quick-setup-getting-started.html",
                "roleSection": "quick-setup-api-manual-onboarding",
                "roleSays": r"Create the required IAM roles for CloudFormation StackSets to use\. You must create an "
                            r"execution role and an administration role\."}),
            # The administration role assumes it, as its trust policy has it, so the request passes it to no service.
            ("LocalDeploymentExecutionRoleName", {
                "reads": "passesNone",
                "says": r"The name of the IAM role used to deploy local configurations\.",
                "guide": {"page": SSM_GUIDE + "quick-setup-getting-started.html",
                          "says": r"Create the execution role\. (?:(?!Create the administration role).)*"
                                  r'"Principal": \{{ "AWS": "arn:aws:iam:: ?\d+ ?:role/ ?administration role name ?"'}}))),
    "aps": (
        {"type": "RoleConfiguration", "member": "targetRoleArn", "reads": "passesNone",
         "page": AMP + "API_RoleConfiguration.html", "entry": "prometheus-Type-RoleConfiguration-targetRoleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the role used in the target account to enable cross-account "
                 r"scraping\.",
         "guide": {"page": AMP_GUIDE + "prom-opensearch-integration.html",
                   "says": r"add the following trust policy, which allows the source role to assume it\."}},
    ),
    "aws-marketplace": (
        # A single-AMI product's new version names the role AWS Marketplace reads each AMI with, deep in the details of
        # the change adding its delivery options, as the Catalog API's request example gives them, whether the change
        # gives its details as a string or as a JSON value.
        *({"type": "Change", "member": member, "reads": "namesRole", "page": MARKETPLACE + "API_Change.html",
           "entry": f"AWSMarketplaceService-Type-Change-{member}", "says": says, "document": key,
           "documentIn": {"page": MARKETPLACE + "ami-products.html",
                          "says": r"AccessRoleArn \(string\) – IAM role Amazon Resource Name \(ARN\) used by AWS "
                                  r"Marketplace ?to access the provided AMI\."},
           "when": {"member": "ChangeType", "value": "AddDeliveryOptions",
                    "example": {"page": MARKETPLACE + "ami-products.html", "document": "DetailsDocument"}}}
          for member, says in (
              ("Details", r"This object contains details specific to the change type of the requested change\."),
              ("DetailsDocument", r"Alternative field that accepts a JSON value instead of a string for ChangeType "
                                  r"details\."))
          for key in ("DeliveryOptions[].Details.AmiDeliveryOptionDetails.AmiSource.AccessRoleArn",
                      "DeliveryOptions[].Details.DeploymentTemplateDeliveryOptionDetails.TemplateSources[].AmiSource."
                      "AccessRoleArn")),
    ),
    "autoscaling": (
        {"operation": "CreateLaunchConfiguration", "member": "IamInstanceProfile", "reads": "namesInstanceProfile",
         "page": AUTOSCALING + "API_CreateLaunchConfiguration.html", "term": "IamInstanceProfile",
         "says": r"The name or the Amazon Resource Name \(ARN\) of the instance profile associated with the IAM role for "
                 r"the instance\.",
         "guide": {"page": IAM_GUIDE + "id_roles_use_switch-role-ec2_instance-profiles.html",
                   "says": r"Use an instance profile to pass an IAM role to an EC2 instance\."}},
        {"operation": "CreateLaunchConfiguration", "member": "InstanceId", "reads": "namesInstance",
         "page": AUTOSCALING + "API_CreateLaunchConfiguration.html", "term": "InstanceId",
         "says": r"The new launch configuration derives attributes from the instance, except for the block device "
                 r"mapping\.",
         "unless": {"member": "IamInstanceProfile", "page": AUTOSCALING_GUIDE + "create-lc-with-instanceID.html",
                    "says": r"When you create a launch configuration using a running instance, you can override the "
                            r"following attributes by specifying them as part of the same request: [^.]*\binstance "
                            r"profile\b[^.]*\."}},
        *({**holder, "reads": "namesLaunchTemplate", "guide": LAUNCH_TEMPLATE_GUIDE,
           "policyPage": LAUNCH_TEMPLATE_GUIDE["page"]}
          for holder in (
              {"operation": "CreateAutoScalingGroup", "member": "LaunchTemplate",
               "page": AUTOSCALING + "API_CreateAutoScalingGroup.html", "term": "LaunchTemplate",
               "says": r"Information used to specify the launch template and version to use to launch instances\."},
              {"operation": "UpdateAutoScalingGroup", "member": "LaunchTemplate",
               "page": AUTOSCALING + "API_UpdateAutoScalingGroup.html", "term": "LaunchTemplate",
               "says": r"The launch template and version to use to specify the updates\."},
              {"type": "LaunchTemplate", "member": "LaunchTemplateSpecification",
               "page": AUTOSCALING + "API_LaunchTemplate.html", "term": "LaunchTemplateSpecification",
               "says": r"The launch template\."},
              {"type": "LaunchTemplateOverrides", "member": "LaunchTemplateSpecification",
               "page": AUTOSCALING + "API_LaunchTemplateOverrides.html", "term": "LaunchTemplateSpecification",
               "says": r"Provides a launch template for the specified instance type or set of instance requirements\."},
              {"type": "DesiredConfiguration", "member": "LaunchTemplate",
               "page": AUTOSCALING + "API_DesiredConfiguration.html", "term": "LaunchTemplate",
               "says": r"Describes the launch template and the version of the launch template that Amazon EC2 Auto "
                       r"Scaling uses to launch Amazon EC2 instances\.",
               "appliedTo": {"member": "AutoScalingGroupName", "page": AUTOSCALING + "API_StartInstanceRefresh.html",
                             "term": "DesiredConfiguration",
                             "says": r"the desired configuration can specify a new launch template or a new version of "
                                     r"the current launch template\."}},
          )),
        *({"operation": operation, "member": "ServiceLinkedRoleARN", "reads": "trustedBy",
           "page": AUTOSCALING + f"API_{operation}.html", "term": "ServiceLinkedRoleARN",
           "says": r"The Amazon Resource Name \(ARN\) of the service-linked role that the Auto Scaling group uses to call "
                   r"other (?:AWS service|Amazon Web Services) on your behalf\.",
           "rolePage": AUTOSCALING_GUIDE + "autoscaling-service-linked-role.html",
           "roleSays": r"The service-linked role trusts the following service to assume the role: "
                       r"autoscaling\.amazonaws\.com",
           "except": {"page": AUTOSCALING + "API_CreateAutoScalingGroup.html", "term": "ServiceLinkedRoleARN",
                      "says": r"By default, Amazon EC2 Auto Scaling uses a service-linked role named "
                              r"(?P<role>[A-Za-z0-9+=,.@_-]+)\s*, which it creates if it does not exist\.",
                      "guide": {"page": AUTOSCALING_GUIDE + "security_iam_id-based-policy-examples.html",
                                "says": r"Users who create or update Auto Scaling groups and specify a custom suffix "
                                        r"service-linked role in the request require the iam:PassRole permission\."}}}
          for operation in ("CreateAutoScalingGroup", "UpdateAutoScalingGroup")),
        {"type": "LifecycleHookSpecification", "member": "RoleARN", "reads": "sameRoleAs",
         "page": AUTOSCALING + "API_LifecycleHookSpecification.html", "term": "RoleARN",
         "says": r"The ARN of the IAM role that allows the Auto Scaling group to publish to the specified notification "
                 r"target\.",
         "sameRoleAs": {"operation": "PutLifecycleHook", "page": AUTOSCALING + "API_PutLifecycleHook.html",
                        "term": "RoleARN"}},
    ),
    "budgets": (
        {"type": "IamActionDefinition", "member": "Roles", "reads": "passesNone",
         "page": BUDGETS + "API_budgets_IamActionDefinition.html",
         "entry": "awscostmanagement-Type-budgets_IamActionDefinition-Roles",
         "says": r"A list of roles to be attached\.",
         "guide": {"page": BUDGETS + "API_budgets_IamActionDefinition.html",
                   "entry": "awscostmanagement-Type-budgets_IamActionDefinition-PolicyArn",
                   "says": r"The Amazon Resource Name \(ARN\) of the policy to be attached\."}},
    ),
    "cloudformation": (
        *({"operation": operation, "member": "AdministrationRoleARN", "reads": "namesRole",
           "page": CLOUDFORMATION + f"API_{operation}.html", "term": "AdministrationRoleARN",
           "says": r"Specify an IAM role only if you are using customized administrator roles to control which users or "
                   r"groups can manage specific StackSets within the same administrator account\.",
           "default": STACK_SET_DEFAULT,
           # An update goes by the StackSet's own permission model, which it does not change.
           **({"heldBy": {"member": "StackSetName", "page": CLOUDFORMATION + "API_UpdateStackSet.html",
                          "term": "PermissionModel",
                          "says": r"You cannot modify PermissionModel if there are stack instances associated with your "
                                  r"stack set\."}} if operation == "UpdateStackSet" else {})}
          for operation in ("CreateStackSet", "UpdateStackSet")),
        *({"operation": operation, "member": "ExecutionRoleName", "reads": "passesNone",
           "page": CLOUDFORMATION + f"API_{operation}.html", "term": "ExecutionRoleName",
           "says": r"The name of the IAM execution role that CloudFormation uses for StackSet operations in your target "
                   r"accounts\.",
           "guide": {"page": CLOUDFORMATION_GUIDE + "stacksets-prereqs-self-managed.html",
                     "says": r"In each target account, create a service role named AWSCloudFormationStackSetExecutionRole "
                             r"that trusts the administrator account\."}}
          for operation in ("CreateStackSet", "UpdateStackSet")),
    ),
    "codepipeline": (
        {"type": "ActionDeclaration", "member": "roleArn", "reads": "passesNone",
         "page": CODEPIPELINE + "API_ActionDeclaration.html", "entry": "CodePipeline-Type-ActionDeclaration-roleArn",
         "says": r"This is assumed through the roleArn for the pipeline\."},
        {"type": "PipelineDeclaration", "member": "roleArn", "reads": "trustedBy",
         "page": CODEPIPELINE + "API_PipelineDeclaration.html",
         "entry": "CodePipeline-Type-PipelineDeclaration-roleArn",
         "says": r"The Amazon Resource Name \(ARN\) for CodePipeline to use",
         "rolePage": CODEPIPELINE_GUIDE + "pipelines-create-service-role-cli.html",
         "roleSays": r"you must create a CodePipeline service role for your pipeline"},
        {"type": "RuleDeclaration", "member": "roleArn", "reads": "trustedBy",
         "page": CODEPIPELINE + "API_RuleDeclaration.html", "entry": "CodePipeline-Type-RuleDeclaration-roleArn",
         "says": r"The pipeline role ARN associated with the rule\.",
         "rolePage": CODEPIPELINE_GUIDE + "pipelines-create-service-role-cli.html",
         "roleSays": r"you must create a CodePipeline service role for your pipeline"},
    ),
    "cognito-idp": (
        {"type": "SmsConfigurationType", "member": "SnsCallerArn", "reads": "namesRole",
         "page": COGNITO + "API_SmsConfigurationType.html",
         "entry": "CognitoUserPools-Type-SmsConfigurationType-SnsCallerArn",
         "says": r"This is the ARN of the IAM role in your AWS account that Amazon Cognito will use to send SMS "
                 r"messages\."},
        {"type": "EumsSmsConfigurationType", "member": "CallerArn", "reads": "namesRole",
         "page": COGNITO + "API_EumsSmsConfigurationType.html",
         "entry": "CognitoUserPools-Type-EumsSmsConfigurationType-CallerArn",
         "says": r"The ARN of the IAM role that Amazon Cognito assumes to send SMS messages"},
    ),
    "dms": (
        {"type": "KerberosAuthenticationSettings", "member": "KeyCacheSecretIamArn", "reads": "namesRole",
         "page": DMS + "API_KerberosAuthenticationSettings.html",
         "entry": "DMS-Type-KerberosAuthenticationSettings-KeyCacheSecretIamArn",
         "says": r"Specifies the Amazon Resource Name \(ARN\) of the IAM role that grants AWS DMS access to the secret "
                 r"containing key cache file for the kerberos authentication\."},
    ),
    "ec2": (
        *({"type": shape, "member": member, "reads": "namesInstanceProfile",
           "page": EC2 + f"API_{shape}.html", "term": member, "says": says,
           "guide": {"page": IAM_GUIDE + "id_roles_use_switch-role-ec2_instance-profiles.html",
                     "says": r"Use an instance profile to pass an IAM role to an EC2 instance\."}}
          for shape in ("IamInstanceProfileSpecification", "LaunchTemplateIamInstanceProfileSpecificationRequest")
          for member, says in (("Arn", r"The Amazon Resource Name \(ARN\) of the instance profile\."),
                               ("Name", r"The name of the instance profile\."))),
        {"operation": "CreateFlowLogs", "member": "DeliverCrossAccountRole", "reads": "passesNone",
         "page": EC2 + "API_CreateFlowLogs.html", "term": "DeliverCrossAccountRole",
         "says": r"The ARN of the IAM role that allows Amazon EC2 to publish flow logs across accounts\.",
         "guide": {"page": VPC_GUIDE + "firehose-cross-account-delivery.html",
                   "says": r"Ensure that this role has the following trust policy, which allows the role that you "
                           r"created in the source account to assume this role\."}},
        {"operation": "CreateFlowLogs", "member": "DeliverLogsPermissionArn", "reads": "namesRole",
         "page": EC2 + "API_CreateFlowLogs.html", "term": "DeliverLogsPermissionArn",
         "says": r"The ARN of the IAM role that allows Amazon EC2 to publish flow logs to the log destination\."},
    ),
    "ecs": (
        {"operation": "CreateExpressGatewayService", "member": "executionRoleArn", "reads": "trustedBy",
         "page": ECS + "API_CreateExpressGatewayService.html",
         "entry": "ECS-CreateExpressGatewayService-request-executionRoleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the task execution role",
         "rolePage": ECS_GUIDE + "task_execution_IAM_role.html",
         "roleTitle": r"^Amazon ECS task execution IAM role - "},
        {"operation": "CreateExpressGatewayService", "member": "infrastructureRoleArn", "reads": "trustedBy",
         "page": ECS + "API_CreateExpressGatewayService.html",
         "entry": "ECS-CreateExpressGatewayService-request-infrastructureRoleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the infrastructure role that grants Amazon ECS permission to "
                 r"create and manage AWS resources on your behalf for the Express service\.",
         "rolePage": ECS_GUIDE + "infrastructure_IAM_role.html",
         "roleSays": r"The infrastructure role allows Amazon ECS to provision and manage the infrastructure components "
                     r"required for Express Mode services"},
        {"operation": "CreateExpressGatewayService", "member": "taskRoleArn", "reads": "trustedBy",
         "page": ECS + "API_CreateExpressGatewayService.html",
         "entry": "ECS-CreateExpressGatewayService-request-taskRoleArn",
         "says": r"the task role is used by your application code running inside the container",
         "rolePage": ECS_GUIDE + "task-iam-roles.html",
         "roleTitle": r"^Amazon ECS task IAM role - "},
        {"operation": "UpdateExpressGatewayService", "member": "executionRoleArn", "reads": "trustedBy",
         "page": ECS + "API_UpdateExpressGatewayService.html",
         "entry": "ECS-UpdateExpressGatewayService-request-executionRoleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the task execution role for the Express service\.",
         "rolePage": ECS_GUIDE + "task_execution_IAM_role.html",
         "roleTitle": r"^Amazon ECS task execution IAM role - "},
        {"operation": "UpdateExpressGatewayService", "member": "taskRoleArn", "reads": "trustedBy",
         "page": ECS + "API_UpdateExpressGatewayService.html",
         "entry": "ECS-UpdateExpressGatewayService-request-taskRoleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the IAM role for containers in this task\.",
         "rolePage": ECS_GUIDE + "task-iam-roles.html",
         "roleSays": r"The permissions granted in the IAM role are vended to containers running in the task\."},
        *({"type": "TaskOverride", "member": member, "reads": "trustedBy", "page": ECS + "API_TaskOverride.html",
           "entry": f"ECS-Type-TaskOverride-{member}", "says": says, "rolePage": ECS_GUIDE + page, "roleTitle": title}
          for member, says, page, title in (
              ("executionRoleArn", r"The Amazon Resource Name \(ARN\) of the task execution role override for the task\.",
               "task_execution_IAM_role.html", r"^Amazon ECS task execution IAM role - "),
              ("taskRoleArn", r"The Amazon Resource Name \(ARN\) of the role that containers in this task can assume\.",
               "task-iam-roles.html", r"^Amazon ECS task IAM role - "))),
        {"operation": "CreateService", "member": "role", "reads": "trustedBy", "page": ECS + "API_CreateService.html",
         "entry": "ECS-CreateService-request-role",
         "says": r"The name or full Amazon Resource Name \(ARN\) of the IAM role that allows Amazon ECS to make calls to "
                 r"your load balancer on your behalf\.",
         "rolePage": ECS_GUIDE + "using-service-linked-roles-for-clusters.html",
         "roleSays": r"When using a load balancer with your Amazon ECS service, Amazon ECS manages the registration and "
                     r"deregistration of resources with the load balancer\."},
        {"type": "AdvancedConfiguration", "member": "roleArn", "reads": "trustedBy",
         "page": ECS + "API_AdvancedConfiguration.html", "entry": "ECS-Type-AdvancedConfiguration-roleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the IAM role that grants Amazon ECS permission to call the "
                 r"Elastic Load Balancing APIs for you\.",
         "rolePage": ECS_GUIDE + "AmazonECSInfrastructureRolePolicyForLoadBalancers.html",
         "roleTitle": r"^Amazon ECS infrastructure IAM role for load balancers - "},
        *({"type": shape, "member": "roleArn", "reads": "trustedBy", "page": ECS + f"API_{shape}.html",
           "entry": f"ECS-Type-{shape}-roleArn", "says": says, "rolePage": ECS_GUIDE + "infrastructure_IAM_role.html",
           "roleSays": role_says}
          for shape, says, role_says in (
              *((volumes, r"This is the Amazon ECS infrastructure IAM role that is used to manage your AWS "
                          r"infrastructure\.",
                 r"The infrastructure role allows Amazon ECS to manage Amazon EBS volumes for your tasks\.")
                for volumes in ("TaskManagedEBSVolumeConfiguration", "ServiceManagedEBSVolumeConfiguration")),
              ("ServiceConnectTlsConfiguration",
               r"The Amazon Resource Name \(ARN\) of the IAM role that's associated with the Service Connect TLS\.",
               r"You want to use Transport Layer Security \(TLS\) to encrypt traffic between your Amazon ECS Service "
               r"Connect services\."),
              ("VpcLatticeConfiguration",
               r"This is the Amazon ECS infrastructure IAM role that is used to manage your VPC Lattice "
               r"infrastructure\.",
               r"You want to create Amazon VPC Lattice target groups\."))),
        {"type": "DeploymentLifecycleHook", "member": "roleArn", "reads": "trustedBy",
         "page": ECS + "API_DeploymentLifecycleHook.html", "entry": "ECS-Type-DeploymentLifecycleHook-roleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the IAM role that grants Amazon ECS permission to call Lambda "
                 r"functions on your behalf\.",
         "rolePage": ECS_GUIDE + "blue-green-permissions.html",
         "roleTitle": r"^Permissions required for Lambda functions in Amazon ECS blue/green deployments - "},
        *({"operation": operation, "member": "taskDefinition", "reads": "namesTaskDefinition",
           "page": ECS + f"API_{operation}.html", "entry": f"ECS-{operation}-request-taskDefinition", "says": says,
           "guide": {"page": ECS_GUIDE + "CWE_IAM_role.html",
                     "says": r"If your scheduled tasks require the use of the task execution role, a task role, or a "
                             r"task role override, then you must add iam:PassRole permissions for each task execution "
                             r"role, task role, or task role override to the EventBridge IAM role\."},
           "rolePage": ECS_GUIDE + "task-iam-roles.html", "roleTitle": r"^Amazon ECS task IAM role - "}
          for operation, says in (
              ("RunTask", r"The family and revision \(\s*family:revision\s*\) or full ARN of the task definition to run\."),
              ("StartTask", r"The family and revision \(\s*family:revision\s*\) or full ARN of the task definition to "
                            r"start\."),
              ("CreateService", r"The family and revision \(\s*family:revision\s*\) or full ARN of the task definition "
                                r"to run in your service\."),
              ("UpdateService", r"The family and revision \(\s*family:revision\s*\) or full ARN of the task definition "
                                r"to run in your service\."),
              ("CreateTaskSet", r"The task definition for the tasks in the task set to use\."))),
        # A daemon runs the tasks of the daemon task definition it names, whose task execution role the daemon task
        # definition guide has the reader select as ecsTaskExecutionRole, the role the task execution role page creates.
        *({"operation": operation, "member": "daemonTaskDefinitionArn", "reads": "namesTaskDefinition",
           "page": ECS + f"API_{operation}.html", "entry": f"ECS-{operation}-request-daemonTaskDefinitionArn",
           "says": says,
           "guide": {"page": ECS_GUIDE + "managed-daemons-task-definitions.html",
                     "says": r"For Task execution role ?, select ecsTaskExecutionRole ?\."},
           "rolePage": ECS_GUIDE + "task_execution_IAM_role.html",
           "roleTitle": r"^Amazon ECS task execution IAM role - ",
           "roleSays": r"Create an IAM role named ecsTaskExecutionRole using the trust policy created in the previous "
                       r"step\."}
          for operation, says in (
              ("CreateDaemon", r"The Amazon Resource Name \(ARN\) of the daemon task definition to use for the "
                               r"daemon\."),
              ("UpdateDaemon", r"The Amazon Resource Name \(ARN\) of the daemon task definition to use for the "
                               r"updated daemon\."))),
    ),
    "es": (
        {"type": "SAMLOptionsInput", "member": "MasterBackendRole", "reads": "passesNone",
         "page": OPENSEARCH + "API_SAMLOptionsInput.html",
         "entry": "opensearchservice-Type-SAMLOptionsInput-MasterBackendRole",
         "says": r"The backend role that the SAML master user is mapped to\.",
         "guide": {"page": OPENSEARCH_GUIDE + "saml.html",
                   "says": r"If you add admins to the SAML master backend role field, any user that belongs to the "
                           r"admins group receives full permissions\."}},
        # An OpenSearch UI application's IAM Identity Center role, which the IAM policy reference passes to the
        # application.
        {"type": "IamIdentityCenterOptionsInput", "member": "iamRoleForIdentityCenterApplicationArn",
         "reads": "namesRole", "page": OPENSEARCH + "API_IamIdentityCenterOptionsInput.html",
         "entry": "opensearchservice-Type-IamIdentityCenterOptionsInput-iamRoleForIdentityCenterApplicationArn",
         "says": r"The ARN of the IAM role associated with the IAM Identity Center application\.",
         "guide": {"page": OPENSEARCH_GUIDE + "application-iam-policy-reference.html",
                   "says": r"iam:PassRole Pass the IAM role to the AWS IAM Identity Center application"}},
    ),
    "firehose": (
        {"type": "SnowflakeRoleConfiguration", "member": "SnowflakeRole", "reads": "passesNone",
         "page": FIREHOSE + "API_SnowflakeRoleConfiguration.html",
         "entry": "Firehose-Type-SnowflakeRoleConfiguration-SnowflakeRole",
         "says": r"The Snowflake role you wish to configure"},
    ),
    "glue": (
        {"type": "KinesisStreamingSourceOptions", "member": "RoleArn", "reads": "passesNone",
         "page": GLUE + "API_KinesisStreamingSourceOptions.html",
         "entry": "Glue-Type-KinesisStreamingSourceOptions-RoleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the role to assume using AWS Security Token Service \(AWS "
                 r"STS\)\."},
        {"type": "DDBELTConnectionOptions", "member": "DynamodbStsRoleArn", "reads": "passesNone",
         "page": GLUE + "API_DDBELTConnectionOptions.html",
         "entry": "Glue-Type-DDBELTConnectionOptions-DynamodbStsRoleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the AWS Security Token Service \(STS\) role to assume"},
        *({"type": node, "member": "TmpDirIAMRole", "reads": "passesNone",
           "page": GLUE + f"API_{node}.html", "entry": f"Glue-Type-{node}-TmpDirIAMRole",
           "says": r"The IAM role with permissions\.",
           "guide": {"page": GLUE_GUIDE + "aws-glue-programming-etl-connect-redshift-home.html",
                     "says": r"you can associate IAM roles with the Amazon Redshift cluster you want to connect to\. "
                             r"Your role should have a policy allowing read from and write to your Amazon S3 "
                             r"temporary directory\."}}
          for node in ("RedshiftSource", "RedshiftTarget")),
        *({"type": holder, "member": "ConnectionProperties", "key": "ROLE_ARN", "reads": "namesRole",
           "page": GLUE + "API_Connection.html", "entry": "Glue-Type-Connection-ConnectionProperties",
           "says": r"ROLE_ARN - The role to be used for running queries\.",
           "keysIn": {"page": GLUE + f"API_{holder}.html", "entry": f"Glue-Type-{holder}-ConnectionProperties"}}
          for holder in ("ConnectionInput", "TestConnectionInput")),
        {"type": "ViewDefinitionInput", "member": "Definer", "reads": "namesRole",
         "page": GLUE + "API_ViewDefinitionInput.html", "entry": "Glue-Type-ViewDefinitionInput-Definer",
         "says": r"The definer of a view in SQL\.",
         "guide": {"page": LAKE_FORMATION_GUIDE + "views-prereqs.html",
                   "says": r"The IAM role that defines the view must have the following permissions: .*? The "
                           r"iam:PassRole permission for AWS Glue and Lake Formation\."}},
    ),
    "logs": (
        {"operation": "CreateImportTask", "member": "importRoleArn", "reads": "trustedBy",
         "page": LOGS + "API_CreateImportTask.html", "entry": "CWL-CreateImportTask-request-importRoleArn",
         "says": r"The ARN of the IAM role that grants CloudWatch Logs permission to import from the CloudTrail Lake "
                 r"Event Data Store\.",
         "guide": {"page": LOGS + "API_CreateImportTask.html",
                   "says": r"The API caller must have permissions to access the data in the provided source and to "
                           r"perform iam:PassRole on the provided import role"},
         "rolePage": LOGS + "API_CreateImportTask.html",
         "roleSays": r'The provided IAM role must trust the "cloudtrail\.amazonaws\.com" principal'},
        {"operation": "PutAccountPolicy", "member": "policyDocument", "document": "RoleArn", "reads": "namesRole",
         "when": {"member": "policyType", "value": "SUBSCRIPTION_FILTER_POLICY",
                  "entry": "CWL-PutAccountPolicy-request-policyType"},
         "page": LOGS + "API_PutAccountPolicy.html", "entry": "CWL-PutAccountPolicy-request-policyDocument",
         "says": r"RoleArn The ARN of an IAM role that grants CloudWatch Logs permissions to deliver ingested log "
                 r"events to the destination stream\.",
         "guide": {"page": LOGS + "API_PutAccountPolicy.html",
                   "says": r"To perform a PutAccountPolicy subscription filter operation for any destination except a "
                           r"Lambda function or an OTLP endpoint, you must also have the iam:PassRole permission\."}},
    ),
    "pipes": tuple(
        {"type": "EcsTaskOverride", "member": member, "reads": "passesNone",
         "page": PIPES + "API_EcsTaskOverride.html", "entry": f"eventbridge-Type-EcsTaskOverride-{member}",
         "says": says,
         "guide": {"page": PIPES_GUIDE + "eb-pipes-permissions.html",
                   "says": r"EventBridge Pipes uses the IAM role that you specify on the pipe for enrichment and "
                           r"target calls using the IAM principal pipes\.amazonaws\.com ?\."}}
        for member, says in (
            ("ExecutionRoleArn", r"The Amazon Resource Name \(ARN\) of the task execution IAM role override for the "
                                 r"task\."),
            ("TaskRoleArn", r"The Amazon Resource Name \(ARN\) of the IAM role that containers in this task can "
                            r"assume\."))),
    "quicksight": (
        # A data source's database access control role is a role of the database it connects to, whose default the
        # database takes when the request names none.
        *({"type": f"{engine}Parameters", "member": "DatabaseAccessControlRole", "reads": "passesNone",
           "page": QUICKSIGHT + f"API_{engine}Parameters.html",
           "entry": f"QS-Type-{engine}Parameters-DatabaseAccessControlRole",
           "says": r"The database access control role\.",
           "guide": {"page": QUICK_GUIDE + f"connecting-to-{engine.lower()}.html",
                     "says": r"Tables are displayed based on the role used in the DatabaseAccessControlRole parameter "
                             r"that is passed in a CreateDataSource API call\. If this parameter is not defined when "
                             rf"the data source connection is created, the default {engine} role is used\."}}
          for engine in ("Snowflake", "Starburst")),
        # A cross-account Athena data source's consumer account role is one its RoleArn assumes.
        {"type": "AthenaParameters", "member": "ConsumerAccountRoleArn", "reads": "passesNone",
         "page": QUICKSIGHT + "API_AthenaParameters.html",
         "entry": "QS-Type-AthenaParameters-ConsumerAccountRoleArn",
         "says": r"Provide this along with RoleArn to enable role-chaining, where Amazon Quick Sight first assumes the "
                 r"RoleArn and then assumes the ConsumerAccountRoleArn to access Athena resources\."},
        # The alternate parameters of a data source's credentials are an allow list the request's own parameters are
        # compared with, so the roles in them are none the request passes.
        {"type": "CredentialPair", "member": "AlternateDataSourceParameters", "reads": "passesNone",
         "page": QUICKSIGHT + "API_CredentialPair.html",
         "entry": "QS-Type-CredentialPair-AlternateDataSourceParameters",
         "says": r"The API operation compares the DataSourceParameters structure that's in the request with the "
                 r"structures in the AlternateDataSourceParameters allow list\."},
    ),
    # The rule reads RDS's members itself; its source gives the service of its preview environment (PREVIEWS).
    "rds": (
        # An option's settings name a role in the value of the setting named IAM_ROLE_ARN, as SQL Server's audit and
        # native backup options do.
        {"type": "OptionSetting", "member": "Value", "reads": "namesRole", "page": RDS + "API_OptionSetting.html",
         "term": "Value", "says": r"The current value of the option setting\.",
         "when": {"member": "Name", "value": "IAM_ROLE_ARN", "page": RDS_GUIDE + "Appendix.SQLServer.Options.Audit.html",
                  "table": "rds-sql-server-audit-reference",
                  "says": r"The ARN of the IAM role that grants access to the S3 bucket where you want to store your "
                          r"audit logs\."}},
    ),
    "redshift": (
        *({"operation": operation, "member": "DefaultIamRoleArn", "reads": "passesNone",
           "page": REDSHIFT + f"API_{operation}.html", "term": "DefaultIamRoleArn",
           "says": r"The Amazon Resource Name \(ARN\) for the IAM role that was set as default for the cluster "
                   r"when the cluster was (?:created|last modified)(?: while it was restored from a snapshot)?\.",
           "guide": {"page": REDSHIFT_GUIDE + "default-iam-role.html",
                     "says": r"The following AWS CLI command adds myrole2 to the Amazon Redshift cluster and sets "
                             r"it as the default for the cluster\."}}
          for operation in ("CreateCluster", "ModifyClusterIamRoles", "RestoreFromClusterSnapshot")),
        {"operation": "ModifyClusterIamRoles", "member": "RemoveIamRoles", "reads": "passesNone",
         "page": REDSHIFT + "API_ModifyClusterIamRoles.html", "term": "RemoveIamRoles.IamRoleArn.N",
         "says": r"Zero or more IAM roles in ARN format to disassociate from the cluster\.",
         "guide": {"page": REDSHIFT_GUIDE + "copy-unload-iam-role-associating-with-clusters.html",
                   "says": r"To associate an IAM role with a cluster, a user must have iam:PassRole permission for "
                           r"that IAM role\."}},
        {"type": "SystemRolesFederationSetting", "member": "Roles", "reads": "passesNone",
         "page": REDSHIFT + "API_SystemRolesFederationSetting.html", "term": "Roles.SystemRoleName.N",
         "says": r"The Amazon Redshift system-defined roles that an IdP group can grant to a TIP for IAM federated "
                 r"user with groups\.",
         "guide": {"page": REDSHIFT_DATABASE_GUIDE + "r_roles-default.html",
                   "says": r"System-specific roles start with a sys: prefix\."}},
    ),
    "redshift-serverless": (
        {"type": "SystemRolesFederationSetting", "member": "roles", "reads": "passesNone",
         "page": REDSHIFT_SERVERLESS + "API_SystemRolesFederationSetting.html",
         "entry": "redshiftserverless-Type-SystemRolesFederationSetting-roles",
         "says": r"The Amazon Redshift system-defined roles that an IdP group can grant to a TIP for IAM federated "
                 r"user with groups\.",
         "guide": {"page": REDSHIFT_DATABASE_GUIDE + "r_roles-default.html",
                   "says": r"System-specific roles start with a sys: prefix\."}},
    ),
    "sagemaker": (
        {"type": "RedshiftDatasetDefinition", "member": "ClusterRoleArn", "reads": "passesNone",
         "page": SAGEMAKER + "API_RedshiftDatasetDefinition.html",
         "entry": "sagemaker-Type-RedshiftDatasetDefinition-ClusterRoleArn",
         "says": r"The IAM role attached to your Redshift cluster that Amazon SageMaker uses to generate datasets\."},
        {"type": "EmrSettings", "member": "AssumableRoleArns", "reads": "passesNone",
         "page": SAGEMAKER + "API_EmrSettings.html", "entry": "sagemaker-Type-EmrSettings-AssumableRoleArns",
         "says": r"of the IAM roles that the execution role of SageMaker can assume"},
        {"type": "EmrSettings", "member": "ExecutionRoleArns", "reads": "passesNone",
         "page": SAGEMAKER + "API_EmrSettings.html", "entry": "sagemaker-Type-EmrSettings-ExecutionRoleArns",
         "says": r"of the IAM roles used by the Amazon EMR cluster instances or job execution environments",
         "guide": {"page": SAGEMAKER_GUIDE + "studio-emr-serverless-permissions.html",
                   "says": r"These are the IAM roles used by the EMR Serverless job execution environments .*? The "
                           r"SageMaker AI execution role also has the special permission called iam:PassRole which "
                           r"allows SageMaker AI to pass temporary runtime execution roles to the EMR Serverless "
                           r"applications\."}},
        {"type": "RoleGroupAssignment", "member": "RoleName", "reads": "passesNone",
         "page": SAGEMAKER + "API_RoleGroupAssignment.html", "entry": "sagemaker-Type-RoleGroupAssignment-RoleName",
         "says": r"The name of the in-app role within the SageMaker Partner AI App\."},
        {"type": "ModelRegisterSettings", "member": "CrossAccountModelRegisterRoleArn", "reads": "passesNone",
         "page": SAGEMAKER + "API_ModelRegisterSettings.html",
         "entry": "sagemaker-Type-ModelRegisterSettings-CrossAccountModelRegisterRoleArn",
         "says": r"The Amazon Resource Name \(ARN\) of the SageMaker model registry account\. Required only to register "
                 r"model versions created by a different SageMaker Canvas AWS account than the AWS account in which "
                 r"SageMaker model registry is set up\.",
         "guide": {"page": IAM_GUIDE + "id_roles_use_passrole.html",
                   "says": r"You can only use the PassRole permission to pass an IAM role to a service that shares the "
                           r"same AWS account\."}},
    ),
    "servicecatalog": (
        {"operation": "CreateServiceAction", "member": "Definition", "key": "AssumeRole", "reads": "namesRole",
         "page": SERVICE_CATALOG + "API_CreateServiceAction.html",
         "entry": "servicecatalog-CreateServiceAction-request-Definition",
         "says": r"AssumeRole The Amazon Resource Name \(ARN\) of the role that performs the self-service actions on "
                 r"your behalf\."},
        {"operation": "UpdateServiceAction", "member": "Definition", "key": "AssumeRole", "reads": "namesRole",
         "page": SERVICE_CATALOG + "API_CreateServiceAction.html",
         "entry": "servicecatalog-CreateServiceAction-request-Definition",
         "says": r"AssumeRole The Amazon Resource Name \(ARN\) of the role that performs the self-service actions on "
                 r"your behalf\.",
         "keysIn": {"page": SERVICE_CATALOG + "API_UpdateServiceAction.html",
                    "entry": "servicecatalog-UpdateServiceAction-request-Definition"}},
        {"operation": "UpdateProvisionedProductProperties", "member": "ProvisionedProductProperties",
         "key": "LAUNCH_ROLE", "reads": "namesRole",
         "page": SERVICE_CATALOG + "API_UpdateProvisionedProductProperties.html",
         "entry": "servicecatalog-UpdateProvisionedProductProperties-request-ProvisionedProductProperties",
         "says": r"The LAUNCH_ROLE key accepts role ARNs\."},
        # A launch constraint's parameters name its launch role, by ARN or by a name the account holds; the syntax the
        # entry gives for each type has these keys for a launch constraint alone, so they are read only while the
        # constraint is one, by the type CreateConstraint names or, on an update, which names none, by the constraint's.
        *({"operation": operation, "member": "Parameters", "document": key, "reads": "namesRole",
           "page": SERVICE_CATALOG + f"API_{operation}.html", "entry": f"servicecatalog-{operation}-request-Parameters",
           "says": says,
           "when": {"member": "Type", "value": "LAUNCH", "page": SERVICE_CATALOG + "API_CreateConstraint.html",
                    "entry": "servicecatalog-CreateConstraint-request-Type"},
           **({"heldBy": {"member": "Id", "page": SERVICE_CATALOG + "API_UpdateConstraint.html",
                          "entry": "servicecatalog-UpdateConstraint-request-Id",
                          "says": r"The identifier of the constraint\."}} if operation == "UpdateConstraint" else {})}
          for operation in ("CreateConstraint", "UpdateConstraint")
          for key, says in (
              ("RoleArn", r'Specify the RoleArn property as follows: \{ "RoleArn" : "arn:aws:iam::123456789012:'
                          r'role/LaunchRole"\}'),
              ("LocalRoleName", r"If you specify the LocalRoleName property, when an account uses the launch "
                                r"constraint, the IAM role with that name in the account will be used\."))),
    ),
    "sns": (
        *({"operation": operation, "member": member, **reading, "reads": "namesRole",
           "page": SNS + f"API_{operation}.html", "term": term,
           "says": re.escape(role) + r" – Indicates (?:successful|failed) message delivery status for an Amazon SNS "
                                     r"topic that is subscribed to an? [^.]+ endpoint\.",
           "guide": {"page": SNS_GUIDE + "msg-status-sdk.html",
                     "says": r"The <ENDPOINT>SuccessFeedbackRoleArn and <ENDPOINT>FailureFeedbackRoleArn attributes "
                             r"are used to give Amazon SNS write access to use CloudWatch Logs on your behalf\."}}
          for role in (f"{endpoint}{outcome}FeedbackRoleArn"
                       for endpoint in ("Application", "Firehose", "HTTP", "Lambda", "SQS")
                       for outcome in ("Success", "Failure"))
          for operation, member, term, reading in (
              ("CreateTopic", "Attributes", "Attributes", {"key": role, "keyListed": True}),
              ("SetTopicAttributes", "AttributeValue", "AttributeName",
               {"when": {"member": "AttributeName", "value": role}}))),
        *({"operation": operation, "member": member, **reading, "reads": "namesRole",
           "page": SNS + f"API_{operation}.html", "term": term,
           "says": r"SubscriptionRoleArn – The ARN of the IAM role that has the following:"}
          for operation, member, term, reading in (
              ("Subscribe", "Attributes", "Attributes", {"key": "SubscriptionRoleArn", "keyListed": True}),
              ("SetSubscriptionAttributes", "AttributeValue", "AttributeName",
               {"when": {"member": "AttributeName", "value": "SubscriptionRoleArn"}}))),
        *({"operation": "SetPlatformApplicationAttributes", "member": "Attributes", "key": role, "keyListed": True,
           "reads": "namesRole", "page": SNS + "API_SetPlatformApplicationAttributes.html", "term": "Attributes",
           "says": re.escape(role) + r" – IAM role ARN used to give Amazon SNS write access to use CloudWatch "
                                     r"Logs on your behalf\."}
          for role in ("SuccessFeedbackRoleArn", "FailureFeedbackRoleArn")),
        # CreatePlatformApplication's attributes are SetPlatformApplicationAttributes': "For a list of attributes, see
        # SetPlatformApplicationAttributes".
        *({"operation": "CreatePlatformApplication", "member": "Attributes", "key": role, "keyListed": True,
           "keysIn": {"page": SNS + "API_SetPlatformApplicationAttributes.html", "term": "Attributes"},
           "reads": "namesRole", "page": SNS + "API_CreatePlatformApplication.html", "term": "Attributes",
           "says": r"For a list of attributes, see SetPlatformApplicationAttributes\s*\.",
           "guide": {"page": SNS_GUIDE + "sns-msg-status.html",
                     "says": r"The SuccessFeedbackRoleArn and FailureFeedbackRoleArn attributes are used to give "
                             r"Amazon SNS write access to use CloudWatch Logs on your behalf\."}}
          for role in ("SuccessFeedbackRoleArn", "FailureFeedbackRoleArn")),
        {"operation": "SetSMSAttributes", "member": "attributes", "key": "DeliveryStatusIAMRole", "keyListed": True,
         "reads": "namesRole", "page": SNS + "API_SetSMSAttributes.html", "term": "attributes",
         "says": r"DeliveryStatusIAMRole – The ARN of the IAM role that allows Amazon SNS to write logs about SMS "
                 r"deliveries in CloudWatch Logs\."},
    ),
    "config": (
        # A remediation runs the Automation runbook its TargetId names, with the static values its parameters give.
        {"type": "RemediationConfiguration", "member": "TargetId", "reads": "namesRunbook",
         "page": CONFIG + "API_RemediationConfiguration.html", "entry": "config-Type-RemediationConfiguration-TargetId",
         "says": r"Target ID is the name of the SSM document\.",
         "runbook": {"version": ("TargetVersion", r"Version of the target\. For example, version of the SSM "
                                                  r"document\."),
                     "parameters": ("Parameters", r"An object of the RemediationParameterValue\."),
                     "values": {"path": "StaticValue.Values", "page": CONFIG + "API_StaticValue.html",
                                "entry": "config-Type-StaticValue-Values",
                                "says": r"A list of values\. For example, the ARN of the assumed role\."}},
         "guide": {"page": CONFIG_GUIDE + "remediation.html",
                   "says": r"AWS Config applies remediation using AWS Systems Manager Automation documents ?\."}},
    ),
    "ssm": (
        # An automation runs the runbook its DocumentName names, and a change request each of its runbooks.
        {"operation": "StartAutomationExecution", "member": "DocumentName", "reads": "namesRunbook",
         "page": SSM + "API_StartAutomationExecution.html",
         "entry": "systemsmanager-StartAutomationExecution-request-DocumentName",
         "says": r"The name of the SSM document to run\.",
         "runbook": {"version": ("DocumentVersion", r"The version of the Automation runbook to use for this "
                                                    r"execution\."),
                     "parameters": ("Parameters", r"A key-value map of execution parameters, which match the declared "
                                                  r"parameters in the Automation runbook\.")},
         "guide": {"page": SSM_GUIDE + "automation-troubleshooting.html",
                   "says": r"The user attempting to start the automation doesn't have PassRole permission for the "
                           r"assume role\."}},
        {"type": "Runbook", "member": "DocumentName", "reads": "namesRunbook", "page": SSM + "API_Runbook.html",
         "entry": "systemsmanager-Type-Runbook-DocumentName",
         "says": r"The name of the Automation runbook used in a runbook workflow\.",
         "runbook": {"version": ("DocumentVersion", r"The version of the Automation runbook used in a runbook "
                                                    r"workflow\."),
                     "parameters": ("Parameters", r"The key-value map of execution parameters, which were supplied "
                                                  r"when calling StartChangeRequestExecution ?\.")}},
        # An Automation runbook's content names, as a constant ARN, the role it runs with, which creating the runbook is
        # checked for; its trust policy is for Systems Manager.
        {"operation": "CreateDocument", "member": "Content", "reads": "namesRole",
         "page": SSM + "API_CreateDocument.html", "entry": "systemsmanager-CreateDocument-request-Content",
         "says": r"The content for the new SSM document in JSON or YAML format\.", "document": "assumeRole",
         "documentIn": {"page": RUNBOOK["page"],
                        "says": r"Constant ARN assumeRole at creation\. An authorization check is performed to verify "
                                r"that the calling user is permitted to pass the given assumeRole ?\."},
         "when": {"member": "DocumentType", "value": "Automation",
                  "entry": "systemsmanager-CreateDocument-request-DocumentType"},
         "documentYamlWhen": {"member": "DocumentFormat", "value": "YAML",
                              "entry": "systemsmanager-CreateDocument-request-DocumentFormat",
                              "says": r"The document format can be JSON, YAML, or TEXT\. JSON is the default format\."},
         "rolePage": SSM_GUIDE + "automation-setup-iam.html",
         "roleSays": r"Use the following procedure to create a service role \(or assume role ?\) for Systems Manager "
                     r"Automation\."},
        # The Default Host Management Configuration's setting names the role EC2 instances are managed with, by name.
        {"operation": "UpdateServiceSetting", "member": "SettingValue", "reads": "namesRole",
         "page": SSM + "API_UpdateServiceSetting.html", "entry": "systemsmanager-UpdateServiceSetting-request-SettingValue",
         "says": r"For /ssm/managed-instance/default-ec2-instance-management-role ?, enter the name of an IAM role\.",
         "when": {"member": "SettingId", "value": "/ssm/managed-instance/default-ec2-instance-management-role",
                  "entry": "systemsmanager-UpdateServiceSetting-request-SettingId"},
         "guide": {"page": SSM_GUIDE + "fleet-manager-default-host-management-configuration.html",
                   "says": r"Additionally, you must have permissions for the iam:PassRole permission for the "
                           r"AWSSystemsManagerDefaultEC2InstanceManagementRole IAM role\."}},
        {"type": "TargetLocation", "member": "ExecutionRoleName", "reads": "passesNone",
         "page": SSM + "API_TargetLocation.html", "entry": "systemsmanager-Type-TargetLocation-ExecutionRoleName",
         "says": r"If not specified, the default value is (?P<role>[A-Za-z0-9+=,.@_-]+) \.",
         "guide": {"page": SSM_GUIDE + "running-automations-multiple-accounts-regions.html",
                   "says": r"This procedure also describes how to create the {role} role\. You must create this role "
                           r"in every account that you want to target to run multi-Region and multi-account "
                           r"automations\."}},
    ),
}


def entry_markup(page: str, url: str, entry: str | None = None, term: str | None = None) -> str:
    """The markup of an entry on the page, found by its id (`entry`) or, on a page whose entries carry none, by the term
    it is listed under (`term`): its `<dd>`, with any list nested in it whole."""
    start = (r'<dt id="' + re.escape(entry) + r'"[^>]*>' if term is None else
             r'<dt>\s*<span class="term">\s*<b>\s*' + re.escape(term) + r'\s*</b>'
             # The EC2 API reference follows the request's name with the response's: "Arn (request), arn (response)".
             r'[^<]*(?:<b>[^<]*</b>[^<]*)*</span>')
    match = re.search(start + r'.*?</dt>\s*<dd[^>]*>', page, re.S)
    entry = entry if term is None else term
    if match is None:
        raise ValueError(f"{url} has no entry {entry}: its layout changed")
    depth, position = 1, match.end()
    for tag in re.finditer(r"<(/?)dd\b[^>]*>", page[position:]):
        depth += -1 if tag.group(1) else 1
        if depth == 0:
            return page[position:position + tag.start()]
    raise ValueError(f"{url}'s entry {entry} does not end: its layout changed")


def description(page: str, url: str, entry: str | None = None, term: str | None = None) -> str:
    """The description of the entry, as text, its type and constraints left out."""
    return text(re.split(r"<p>\s*Type:", entry_markup(page, url, entry, term), maxsplit=1)[0])


def listed_values(page: str, url: str, entry: str | None = None, term: str | None = None) -> list[str]:
    """The values an entry lists: each name it gives with a dash, as SNS's AttributeName entry does, each list item
    that is a value alone, as CreateConstraint's Type entry lists LAUNCH and SSM's UpdateServiceSetting SettingId entry
    lists /ssm/managed-instance/default-ec2-instance-management-role, and those under its "Valid Keys" or "Valid
    Values"."""
    markup = entry_markup(page, url, entry, term)
    shown = text(markup)
    values = re.findall(r"(?<![A-Za-z0-9<>])([A-Za-z][A-Za-z0-9_]*) –", shown)
    values += re.findall(r"<li\b[^>]*>\s*<p>\s*<code\b[^>]*>([^<\s]+)</code>\s*</p>\s*</li>", markup)
    match = re.search(r"Valid (?:Keys|Values):\s*(?P<values>[A-Za-z0-9_]+(?:\s*\|\s*[A-Za-z0-9_]+)*)", shown)
    if match is not None:
        values += re.split(r"\s*\|\s*", match.group("values"))
    if not values:
        raise ValueError(f"{url}'s entry {entry or term} lists no values: its layout changed")
    return values


def valid_keys(page: str, url: str, entry: str | None = None, term: str | None = None,
               listed: bool = False) -> list[str]:
    """The keys the entry lists as valid for its map: under "Valid Keys", or, for an entry that lists each in its
    description as the name it takes and a dash (`listed`), as SNS's attribute maps do ("SubscriptionRoleArn – The ARN
    of the IAM role"), each name listed so."""
    shown = text(entry_markup(page, url, entry, term))
    if listed:
        keys = re.findall(r"(?<![A-Za-z0-9<>])([A-Za-z][A-Za-z0-9_]*) –", shown)
        if not keys:
            raise ValueError(f"{url}'s entry {entry or term} lists no names: its layout changed")
        return keys
    match = re.search(r"Valid Keys:\s*(?P<keys>[A-Za-z0-9_]+(?:\s*\|\s*[A-Za-z0-9_]+)*)", shown)
    if match is None:
        raise ValueError(f"{url}'s entry {entry or term} lists no valid keys: its layout changed")
    return re.split(r"\s*\|\s*", match.group("keys"))


def table_row(page: str, url: str, table: str, first: str) -> list[str]:
    """The cells, as text, of the one row of the page's table (by the id of the container holding it) whose first cell
    is `first`, as RDS's guide gives each option setting by its name, its valid values and its description."""
    container = re.search(r'<div class="table-container" id="' + re.escape(table) + r'">(?P<table>.*?)</table>', page,
                          re.S)
    if container is None:
        raise ValueError(f"{url} has no table {table}: its layout changed")
    rows = [[text(cell) for cell in re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)]
            for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", container.group("table"), re.S)]
    found = [cells for cells in rows if cells and cells[0] == first]
    if len(found) != 1:
        raise ValueError(f"{url}'s table {table} has {len(found)} rows for {first}, not one: its layout changed")
    return found[0]


def sentence(pattern: str, said: str, where: str) -> re.Match:
    """The one match of a declared sentence in the text it is said in."""
    found = list(re.finditer(pattern, said, re.S))
    if len(found) != 1:
        raise ValueError(f"{where} says {pattern!r} {len(found)} times, not once: its wording changed")
    return found[0]


# A namespace whose preview environment is served at an endpoint of its own, by the page giving that endpoint and the
# sentence giving it: the endpoint is the expression's `endpoint` group, a service's name, a Region and amazonaws.com,
# so the preview environment's service is the name before the Region.
PREVIEWS: dict[str, dict] = {
    "rds": {"page": RDS_GUIDE + "create-db-instance-in-preview-environment.html",
            "says": r"To create an instance in the Database Preview Environment using the RDS API or the AWS CLI, use "
                    r"the following endpoint\. (?P<endpoint>[a-z0-9-]+\.[a-z]{2}(?:-[a-z]+)+-\d+\.amazonaws\.com)"},
}
# An endpoint: the service's name, its Region and the domain.
ENDPOINT_RE = re.compile(r"^(?P<service>[a-z0-9-]+)\.[a-z]{2}(?:-[a-z]+)+-\d+\.amazonaws\.com$")


def read_preview(declared: dict, fetch) -> dict:
    """The endpoint the page says the preview environment is served at, and its service."""
    said = sentence(declared["says"], text(body(fetch(declared["page"]))), declared["page"])
    endpoint = said.group("endpoint")
    found = ENDPOINT_RE.match(endpoint)
    if found is None:
        raise ValueError(f"{declared['page']} gives {endpoint!r}, not a service's endpoint in a Region: its wording "
                         f"changed")
    return {"page": declared["page"], "sentence": said.group(0), "endpoint": endpoint,
            "service": found.group("service")}


def read_member(declared: dict, fetch) -> dict:
    """What the pages say of one declared member."""
    if declared["reads"] not in READS:
        raise ValueError(f"{declared['member']} is declared to read {declared['reads']!r}, none of {READS}")
    url = declared["page"]
    described = description(fetch(url), url, declared.get("entry"), declared.get("term"))
    said = sentence(declared["says"], described, f"{url}'s entry {declared.get('entry', declared.get('term'))}")
    scope = "operation" if "operation" in declared else "type"
    found: dict = {scope: declared[scope], "member": declared["member"]}
    if "key" in declared:
        found["key"] = declared["key"]
        keys = declared.get("keysIn", {"page": url, "entry": declared.get("entry"), "term": declared.get("term")})
        listed = declared.get("keyListed", False)
        if declared["key"] not in valid_keys(fetch(keys["page"]), keys["page"], keys.get("entry"), keys.get("term"),
                                             listed):
            raise ValueError(f"{keys['page']}'s entry {keys.get('entry') or keys.get('term')} does not list the key "
                             f"{declared['key']}")
        if "keysIn" in declared:
            found["keysPage"] = keys["page"]
    if "when" in declared:
        # The member is read when another member of the request holds a value an entry lists: the declared one, as
        # SetTopicAttributes' AttributeValue is when its AttributeName is one the AttributeName entry describes, or
        # the other member's own (`entry` or `term`), as PutAccountPolicy's policyType entry lists its Valid Values.
        # The other member's entry may be another operation's (`page`), as CreateConstraint's Type entry lists the
        # types an update of a constraint reads by the constraint's own. Or the value is a row of a guide's table
        # (`table`) whose description says what the member names, as RDS's guide gives the option setting
        # IAM_ROLE_ARN: "The ARN of the IAM role that grants access to the S3 bucket where you want to store your
        # audit logs."
        when = declared["when"]
        where = ({name: when[name] for name in ("entry", "term") if name in when}
                 or {name: declared[name] for name in ("entry", "term") if name in declared})
        listed = when.get("page", when.get("example", {}).get("page", url))
        if "example" in when:
            # The value is one a request example of the page gives the other member, in a structure whose document
            # member holds the member's key, as the Catalog API's AddDeliveryOptions example holds AccessRoleArn.
            example = when["example"]
            if declared.get("document") not in example_paths(fetch(listed), when["member"], when["value"],
                                                             example["document"], declared.get("document", "")):
                raise ValueError(f"{listed}'s request examples give no {when['member']} {when['value']} whose "
                                 f"{example['document']} holds {declared.get('document')}")
            found["whenExample"] = example["document"]
        elif "table" in when:
            row = table_row(fetch(listed), listed, when["table"], when["value"])
            found["whenSentence"] = sentence(when["says"], row[-1], f"{listed}'s table {when['table']} row "
                                             f"{when['value']}").group(0)
        elif when["value"] not in listed_values(fetch(listed), listed, where.get("entry"), where.get("term")):
            raise ValueError(f"{listed}'s entry {where.get('entry') or where.get('term')} does not list "
                             f"{when['value']}")
        found["when"] = {when["member"]: when["value"]}
        if listed != url:
            found["whenPage"] = listed
    if "heldBy" in declared:
        # The other member is the one of the resource another member of the request names, by its entry's sentence, as
        # an update of a constraint names it by "The identifier of the constraint".
        held = declared["heldBy"]
        shown = description(fetch(held["page"]), held["page"], held.get("entry"), held.get("term"))
        found.update({"heldBy": held["member"], "heldByPage": held["page"],
                      "heldBySentence": sentence(held["says"], shown, f"{held['page']}'s entry "
                                                 f"{held.get('entry', held.get('term'))}").group(0)})
    if "document" in declared:
        # The member holds a JSON document whose key names the role, as PutAccountPolicy's policyDocument does by
        # "RoleArn The ARN of an IAM role that grants CloudWatch Logs permissions"; the sentence names the key.
        # A key deep in the document may be one a page of the document's own describes (`documentIn`), as the Catalog
        # API's single-AMI page describes AccessRoleArn, its sentence then naming the key's last step.
        key = re.sub(r"\[[^\]]*\]|\{[^}]*\}", "", declared["document"].rsplit(".", 1)[-1])
        named = said.group(0)
        if "documentIn" in declared:
            within = declared["documentIn"]
            named = sentence(within["says"], text(body(fetch(within["page"]))), within["page"]).group(0)
            found.update({"documentPage": within["page"], "documentSentence": named})
        if re.search(r"(?<![A-Za-z0-9_])" + re.escape(key) + r"(?![A-Za-z0-9_])", named) is None:
            raise ValueError(f"{url}'s sentence {named!r} does not name the key {key}")
        found["document"] = declared["document"]
        if "documentYamlWhen" in declared:
            # The document is YAML while another member of the request holds the value its entry lists for that format,
            # and JSON otherwise, as an SSM document's content is in the format its DocumentFormat names: "The document
            # format can be JSON, YAML, or TEXT. JSON is the default format." The member's own sentence must say it may
            # be YAML: "The content for the new SSM document in JSON or YAML format".
            yaml_when = declared["documentYamlWhen"]
            where = f"{url}'s entry {yaml_when.get('entry', yaml_when.get('term'))}"
            shown = description(fetch(url), url, yaml_when.get("entry"), yaml_when.get("term"))
            said_format = sentence(yaml_when["says"], shown, where)
            if yaml_when["value"] not in listed_values(fetch(url), url, yaml_when.get("entry"), yaml_when.get("term")):
                raise ValueError(f"{where} does not list {yaml_when['value']}")
            if re.search(r"\bYAML\b", said.group(0)) is None:
                raise ValueError(f"{url}'s sentence {said.group(0)!r} does not say the document may be YAML")
            found.update({"documentYamlWhen": {yaml_when["member"]: yaml_when["value"]},
                          "documentYamlWhenSentence": said_format.group(0)})
    elif "documentYamlWhen" in declared:
        raise ValueError(f"{declared['member']} says when its document is YAML, but holds no document")
    if "unless" in declared:
        # The member names nothing while the request names another member a page says overrides what it takes, as a
        # launch configuration made from an instance takes the instance's profile unless it names one itself.
        unless = declared["unless"]
        found.update({"unless": [unless["member"]], "unlessPage": unless["page"],
                      "unlessSentence": sentence(unless["says"], text(body(fetch(unless["page"]))),
                                                 unless["page"]).group(0)})
    if "except" in declared:
        # A role the member names that the request passes no permission for: the default role an entry names, as
        # Auto Scaling's AWSServiceRoleForAutoScaling, joined to the guide's sentence on the roles it does pass.
        excepted, guide = declared["except"], declared["except"]["guide"]
        shown = description(fetch(excepted["page"]), excepted["page"], excepted.get("entry"), excepted.get("term"))
        named = sentence(excepted["says"], shown, f"{excepted['page']}'s entry "
                                                  f"{excepted.get('entry', excepted.get('term'))}")
        found.update({"exceptRoles": [named.group("role")], "exceptPage": excepted["page"],
                      "exceptSentence": named.group(0), "exceptGuidePage": guide["page"],
                      "exceptGuideSentence": sentence(guide["says"], text(body(fetch(guide["page"]))),
                                                      guide["page"]).group(0)})
    if "appliedTo" in declared:
        # What the member leaves out is taken from the resource another member of the request names, as a refresh's
        # desired configuration can name "a new version of the current launch template".
        applied = declared["appliedTo"]
        shown = description(fetch(applied["page"]), applied["page"], applied.get("entry"), applied.get("term"))
        found.update({"appliedTo": applied["member"], "appliedToPage": applied["page"],
                      "appliedToSentence": sentence(applied["says"], shown, f"{applied['page']}'s entry "
                                                    f"{applied.get('entry', applied.get('term'))}").group(0)})
    if "default" in declared:
        # A role the request passes where the member names none, by a guide's sentence naming the member, the operations
        # and the role, as CloudFormation's "Even when you don't specify the AdministrationRoleARN parameter, the IAM
        # principal calling CreateStackSet or UpdateStackSet must have iam:PassRole permission for the
        # AWSCloudFormationStackSetAdministrationRole role"; but not while another member holds a value its entry
        # lists and says has the service make the roles itself (`unlessHolds`), read on an update from the resource the
        # request names where the declaration says so (`heldBy`).
        default, unless = declared["default"], declared["default"]["unlessHolds"]
        said_default = sentence(default["says"], text(body(fetch(default["page"]))), default["page"])
        if said_default.group("member") != declared["member"] \
                or declared.get("operation") not in re.findall(r"[A-Z][A-Za-z]+", said_default.group("operations")):
            raise ValueError(f"{default['page']}'s sentence {said_default.group(0)!r} does not name "
                             f"{declared.get('operation')}'s {declared['member']}")
        if unless["value"] not in listed_values(fetch(url), url, unless.get("entry"), unless.get("term")):
            raise ValueError(f"{url}'s entry {unless.get('entry') or unless.get('term')} does not list "
                             f"{unless['value']}")
        shown = description(fetch(url), url, unless.get("entry"), unless.get("term"))
        found.update({"absentRole": said_default.group("role"), "absentPage": default["page"],
                      "absentSentence": said_default.group(0), "absentUnless": {unless["member"]: [unless["value"]]},
                      "absentUnlessSentence": sentence(unless["says"], shown, f"{url}'s entry "
                                                        f"{unless.get('entry', unless.get('term'))}").group(0)})
    if declared["reads"] == "sameRoleAs":
        # The member names the role another operation's member does, described in the same words, so it goes to the
        # service the reference passes that operation's roles to.
        same = declared["sameRoleAs"]
        other = description(fetch(same["page"]), same["page"], same.get("entry"), same.get("term"))
        sentence(declared["says"], other, f"{same['page']}'s entry {same.get('entry', same.get('term'))}")
        found.update({"sameRoleAs": {"operation": same["operation"]}, "sameRolePage": same["page"]})
    if "policyPage" in declared:
        # The service a policy on the guide's page lets the role go to, by its iam:PassedToService condition.
        services = policy_services(fetch(declared["policyPage"]))
        if not services:
            raise ValueError(f"{declared['policyPage']} gives no iam:PassRole policy naming a service: its layout "
                             f"changed")
        found.update({"policyPage": declared["policyPage"], "passedToService": sorted(services)})
    found.update({"page": url, "description": described, "sentence": said.group(0)})
    guide = declared.get("guide")
    if guide is not None:
        page = fetch(guide["page"])
        shown = description(page, guide["page"], guide["entry"]) if "entry" in guide else text(body(page))
        pattern = guide["says"].format(**{name: re.escape(value) for name, value in said.groupdict().items()})
        found.update({"guidePage": guide["page"], "guideSentence": sentence(pattern, shown, guide["page"]).group(0)})
    if declared["reads"] in ("trustedBy", "namesTaskDefinition") or "rolePage" in declared:
        # The services the role goes to, by the trust policies of its page: a member the rule reads by its name, one
        # naming a task definition, or one the rule does not read, as an Automation runbook's assumeRole.
        page = fetch(declared["rolePage"])
        title = re.search(r"<title>(?P<title>.*?)</title>", page, re.S)
        title = text(title.group("title")) if title else ""
        # A page describing several roles gives each one's trust policy in a section of its own.
        described_in = section(page, declared["roleSection"], declared["rolePage"]) if "roleSection" in declared \
            else body(page)
        role = sentence(declared["roleSays"], text(described_in), declared["rolePage"]) if "roleSays" in declared \
            else None
        if role is not None and "service" in role.groupdict():
            # The sentence itself names the service using the role, as Security Lake's "a partition updater AWS Lambda
            # function".
            services = {role.group("service").lower() + ".amazonaws.com"}
        else:
            services = trusted_by(described_in if "roleSection" in declared else page)
        if not services:
            raise ValueError(f"{declared['rolePage']} gives no trust policy naming a service: its layout changed")
        found.update({"rolePage": declared["rolePage"], "title": title})
        if "roleSection" in declared:
            found["roleSection"] = declared["roleSection"]
        if "roleTitle" in declared and not re.search(declared["roleTitle"], title):
            raise ValueError(f"{declared['rolePage']} is titled {title!r}, not {declared['roleTitle']!r}: its title "
                             f"changed")
        if role is not None:
            found["roleSentence"] = role.group(0)
        found["trustedBy"] = sorted(services)
    if ("runbook" in declared) != (declared["reads"] == "namesRunbook"):
        raise ValueError(f"{declared['member']} names a runbook without the members beside it giving its version and "
                         f"parameters, or gives them without naming one")
    if "runbook" in declared:
        found["runbook"] = read_runbook(declared, fetch)
    if declared["reads"] not in ("trustedBy", "sameRoleAs"):
        found[declared["reads"]] = True
    if declared["reads"] == "namesTaskDefinition":
        # The kind of task definition the member names, by the resource its name gives and its sentence says: RunTask's
        # taskDefinition a task-definition ("full ARN of the task definition to run"), CreateDaemon's
        # daemonTaskDefinitionArn a daemon-task-definition ("ARN of the daemon task definition").
        kind = "-".join(word.lower() for word in re.findall(r"[A-Z]?[a-z0-9]+", re.sub(r"Arn$", "",
                                                                                         declared["member"])))
        if re.search(r"\b" + kind.replace("-", " ") + r"\b", said.group(0)) is None:
            raise ValueError(f"{url}'s sentence for {declared['member']} does not name a {kind.replace('-', ' ')}: "
                             f"its wording changed")
        found["namesTaskDefinition"] = kind
    return found


PASSED_TO_SERVICE = "iam:PassedToService"


def policy_services(page: str) -> set[str]:
    """The services the iam:PassRole statements of the page's policies let a role go to, by the iam:PassedToService
    condition: those of the commercial partition, as "ec2.amazonaws.com" beside "ec2.amazonaws.com.cn"."""
    services: set[str] = set()
    for block in re.findall(r"<pre[^>]*>(.*?)</pre>", page, re.S):
        shown = code(block)
        if "iam:PassRole" not in shown or PASSED_TO_SERVICE not in shown:
            continue
        for statement in statements(json.loads(shown[shown.index("{"):shown.rindex("}") + 1])):
            actions = statement.get("Action")
            if "iam:PassRole" not in ([actions] if isinstance(actions, str) else actions or []):
                continue
            for condition in (statement.get("Condition") or {}).values():
                named = condition.get(PASSED_TO_SERVICE, []) if isinstance(condition, dict) else []
                services.update(service for service in ([named] if isinstance(named, str) else named)
                                if SERVICE_RE.fullmatch(service))
    return services


# A namespace whose requests name a launch template by a structure, by the page describing it and each key of it: the
# template's id, its name and its version, each with its sentence.
LAUNCH_TEMPLATES: dict[str, dict] = {
    "autoscaling": {"page": AUTOSCALING + "API_LaunchTemplateSpecification.html", "keys": {
        "id": ("LaunchTemplateId", r"The ID of the launch template\."),
        "name": ("LaunchTemplateName", r"The name of the launch template\."),
        "version": ("Version", r"The version number, \$Latest\s*, or \$Default\s*\."),
    }},
}
# A namespace whose guide names operations that check iam:PassRole for what a kind of member names (`reads`), which the
# Service Reference does not list with it, or not for that service: the sentence names them in its `operations` group,
# and a second sentence of the page says the check is iam:PassRole's.
CHECKS: dict[str, dict] = {
    "autoscaling": {"page": AUTOSCALING_GUIDE + "ec2-auto-scaling-launch-template-permissions.html",
                    "says": r"When a user calls the (?P<operations>[A-Z][A-Za-z]+(?:\s*,\s*(?:or\s+)?[A-Z][A-Za-z]+)+) "
                            r"APIs, Amazon EC2 Auto Scaling checks their permissions against the version of the launch "
                            r"template that is the latest or default version at that time before proceeding with the "
                            r"request\.",
                    "also": r"This validates permissions for actions to be completed when launching instances, such as "
                            r"the ec2:RunInstances and iam:PassRole actions\.",
                    "reads": "namesLaunchTemplate"},
}
# A namespace whose role source gives the Automation runbooks AWS owns, by the runbook reference describing each
# (`page`, `says`), one page to a runbook its table of contents (`contents`) lists: the parameter a runbook's page
# describes in a sentence matching `parameterSays`, which the example runbook on `rolePage` shows is the one its
# assumeRole names (`roleNamed`), describing it in a sentence matching `roleSays`.
RUNBOOK_REFERENCE = "https://docs.aws.amazon.com/systems-manager-automation-runbooks/latest/userguide/"
OWNED_RUNBOOKS: dict[str, dict] = {
    "ssm": {"contents": RUNBOOK_REFERENCE + "toc-contents.json",
            "page": RUNBOOK_REFERENCE + "automation-runbook-reference.html",
            "says": r"This reference includes topics that describe each of the Systems Manager runbooks that are owned "
                    r"by AWS, AWS Support, and AWS Config\.",
            "rolePage": RUNBOOK["page"],
            "roleNamed": r"assumeRole: '\{\{ ?(?P<parameter>[A-Za-z0-9_]+) ?\}\}'",
            "roleSays": r"The ARN of the role that allows Automation to perform the actions on your behalf\.",
            # The page's own words for that role, naming Systems Manager as AWS, SSM or neither, as the role or its ARN.
            "parameterSays": r"(?:The|Enter the) [^.]*?role (?:ARN )?(?:that allows (?:the )?(?:AWS )?"
                             r"(?:Systems Manager |SSM )?(?:\(Systems Manager\) )?Automation(?: runbook)? to perform"
                             r"|that (?:AWS )?(?:Systems Manager |SSM )?Automation uses to perform) "
                             r"(?:the )?actions on your behalf\.",
            # The sentence a page's required permissions open with, right after their heading, naming the parameter
            # those actions are for, ending where the page lists them or saying what they are for first.
            "permissionsSay": r"Required IAM [Pp]ermissions\s+(?P<sentence>The (?P<parameter>[A-Za-z][A-Za-z0-9_]*) "
                              r"parameter requires the following actions"
                              r"(?: to (?:use the runbook successfully|successfully use the runbook))?[.:])",
            # The system variables `rolePage` describes as the account and the partition a runbook runs in.
            "variables": {"account": r"The AWS account ID of the user or role in which Automation runs\.",
                          "partition": r"The partition that the resource is in\."}},
}
# A heading naming a runbook parameter, as a parameter list or a page's instructions give it: "AutomationAssumeRole",
# "AutomationAssumeRole (Optional):".
RUNBOOK_PARAMETER_RE = re.compile(r"(?P<parameter>[A-Za-z][A-Za-z0-9_]*)(?: ?\((?:Optional|Required)\))?:?"
                                  r"(?: ?\((?:Optional|Required)\))?")
# An SSM document's name, as the reference's runbooks are named.
RUNBOOK_NAME_RE = re.compile(r"[A-Za-z0-9_.\-]{3,128}")
# An Automation system variable, as the Automation variables page's table names one: "global:ACCOUNT_ID".
RUNBOOK_VARIABLE_RE = re.compile(r"global:[A-Z_]+")


def example_paths(page: str, member: str, value: str, document: str, key: str) -> set[str]:
    """The paths, in the member `document` of each structure of the page's request examples whose `member` holds
    `value`, to each key named as `key`'s last step is, a list's elements marked `[]`: the Catalog API's
    AddDeliveryOptions example holds AccessRoleArn at
    DeliveryOptions[].Details.AmiDeliveryOptionDetails.AmiSource.AccessRoleArn. An example's `//` comments are left out,
    as JSON has none, and an example that still does not parse gives nothing."""
    name = re.sub(r"\[[^\]]*\]|\{[^}]*\}", "", key.rsplit(".", 1)[-1])

    def structures(node):
        if isinstance(node, dict):
            yield node
            for child in node.values():
                yield from structures(child)
        elif isinstance(node, list):
            for child in node:
                yield from structures(child)

    def paths(node, prefix):
        if isinstance(node, dict):
            for child_name, child in node.items():
                path = f"{prefix}.{child_name}" if prefix else child_name
                if child_name == name:
                    yield path
                yield from paths(child, path)
        elif isinstance(node, list):
            for child in node:
                yield from paths(child, prefix + "[]")

    found: set[str] = set()
    for block in re.findall(r"<pre\b[^>]*>(.*?)</pre>", page, re.S):
        shown = html.unescape(re.sub(r"<[^>]+>", "", block))
        start = shown.find("{")
        if start < 0:
            continue
        try:
            example = json.loads(re.sub(r'("(?:\\.|[^"\\])*")|//[^\n]*', lambda m: m.group(1) or "", shown[start:]))
        except ValueError:
            continue
        for holder in structures(example):
            if holder.get(member) == value and isinstance(holder.get(document), (dict, list)):
                found.update(paths(holder[document], ""))
    return found


def read_runbook(declared: dict, fetch) -> dict:
    """What the members beside one naming a runbook give, each by its entry's sentence on the member's page: the
    runbook's version (`version`) and the parameters it runs with (`parameters`), and, where a parameter's value is a
    structure, the path in it to the values it gives (`values`), by that member's own entry; with the sentences of the
    guide naming the forms a runbook's assumeRole takes and saying starting an automation passes it (RUNBOOK)."""
    runbook = declared["runbook"]
    page = fetch(declared["page"])
    stem = declared["entry"].rsplit("-", 1)[0]
    found: dict = {}
    for key in ("version", "parameters"):
        member, says = runbook[key]
        entry = f"{stem}-{member}"
        found[key] = member
        found[key + "Sentence"] = sentence(says, description(page, declared["page"], entry),
                                           f"{declared['page']}'s entry {entry}").group(0)
    if "values" in runbook:
        values = runbook["values"]
        shown = description(fetch(values["page"]), values["page"], values["entry"])
        found.update({"values": values["path"], "valuesPage": values["page"],
                      "valuesSentence": sentence(values["says"], shown,
                                                 f"{values['page']}'s entry {values['entry']}").group(0)})
    shown = text(body(fetch(RUNBOOK["page"])))
    found.update({"page": RUNBOOK["page"],
                  "constantSentence": sentence(RUNBOOK["constant"], shown, RUNBOOK["page"]).group(0),
                  "parameterSentence": sentence(RUNBOOK["parameter"], shown, RUNBOOK["page"]).group(0)})
    check = RUNBOOK["check"]
    found.update({"checkPage": check["page"],
                  "checkSentence": sentence(check["says"], text(body(fetch(check["page"]))), check["page"]).group(0)})
    return found


def read_launch_template(declared: dict, fetch) -> dict:
    """The keys of the structure naming a launch template, each with the sentence of its entry."""
    page = fetch(declared["page"])
    found: dict = {"page": declared["page"]}
    for role, (member, says) in declared["keys"].items():
        shown = description(page, declared["page"], term=member)
        found[role] = member
        found[role + "Sentence"] = sentence(says, shown, f"{declared['page']}'s entry {member}").group(0)
    return found


def read_checks(declared: dict, fetch) -> dict:
    """The operations the guide's sentence names as checking iam:PassRole for what a kind of member names."""
    shown = text(body(fetch(declared["page"])))
    said = sentence(declared["says"], shown, declared["page"])
    return {"page": declared["page"], "sentence": said.group(0),
            "also": sentence(declared["also"], shown, declared["page"]).group(0),
            "operations": re.findall(r"[A-Z][A-Za-z]+", said.group("operations")), "reads": declared["reads"]}


class _Headed(HTMLParser):
    """A page's title and, as each closes, innermost first, each list item and each definition list entry as its heading
    (an item's first paragraph, an entry's term) and its own text."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.title: list[str] = []
        self.items: list[tuple[str, str]] = []
        self._open: list[dict] = []
        self._in_title = False
        self._term: list[str] | None = None
        self._last_term = ""
        self._definition: list[str] | None = None

    def handle_starttag(self, tag, attrs):
        if tag == "li":
            self._open.append({"text": [], "heading": None, "paragraph": None})
        elif tag == "p" and self._open and self._open[-1]["heading"] is None and self._open[-1]["paragraph"] is None:
            self._open[-1]["paragraph"] = []
        elif tag == "h1":
            self._in_title = True
        elif tag == "dt":
            self._term = []
        elif tag == "dd":
            self._definition = []

    def handle_endtag(self, tag):
        if tag == "li" and self._open:
            item = self._open.pop()
            self.items.append((_flat("".join(item["heading"] or ())), _flat("".join(item["text"]))))
        elif tag == "p" and self._open and self._open[-1]["paragraph"] is not None:
            self._open[-1]["heading"], self._open[-1]["paragraph"] = self._open[-1]["paragraph"], None
        elif tag == "h1":
            self._in_title = False
        elif tag == "dt" and self._term is not None:
            self._last_term, self._term = _flat("".join(self._term)), None
        elif tag == "dd" and self._definition is not None:
            self.items.append((self._last_term, _flat("".join(self._definition))))
            self._definition = None

    def handle_data(self, data):
        for item in self._open:
            item["text"].append(data)
        if self._open and self._open[-1]["paragraph"] is not None:
            self._open[-1]["paragraph"].append(data)
        for collected in (self.title if self._in_title else None, self._term, self._definition):
            if collected is not None:
                collected.append(data)


def _flat(shown: str) -> str:
    return re.sub(r"\s+", " ", shown).strip()


def _hrefs(contents) -> list[str]:
    """The pages a table of contents lists, in its order, each once."""
    found: list[str] = []
    if isinstance(contents, dict):
        if "href" in contents:
            found.append(contents["href"])
        for child in contents.values():
            found += _hrefs(child)
    elif isinstance(contents, list):
        for child in contents:
            found += _hrefs(child)
    return list(dict.fromkeys(found))


def read_owned_runbooks(declared: dict, fetch, vendored: list[dict] = ()) -> dict:
    """The Automation runbooks the reference describes as AWS's, each with the parameter its page describes as the role
    that allows Automation to perform the actions on your behalf, and that sentence; the example runbook joining such a
    parameter to the assumeRole naming it. A page describing no parameter so names its role in the sentence its required
    permissions open with, right after their heading (`permissionsSay`), the one parameter there that other pages
    describe as their role: AWSEC2-SQLServerDBRestore's "The AutomationAssumeRole parameter requires the following
    actions to successfully use the runbook." Another parameter there is the role of something the runbook makes, as
    AWSSupport-TroubleshootOpenSearchHighCPU's `LambdaExecutionRole` is its Lambda function's. A runbook naming no such
    parameter is left out, and one naming two fails the script, as a page whose wording changed does, a page listing a
    parameter other pages describe so in other words, a page whose required permissions name another of those parameters
    than the one it describes as its role, and a table of contents that does not parse or lists a page outside the
    reference. So does a runbook `vendored` already holds whose page the contents still list and which still names its
    role parameter, but no longer as its role; one whose page is gone, or no longer names that parameter, is left out,
    as AWS retired it or its role."""
    owned = sentence(declared["says"], text(body(fetch(declared["page"]))), declared["page"])
    example = None
    for block in re.findall(r"<pre\b[^>]*>(.*?)</pre>", body(fetch(declared["rolePage"])), re.S):
        shown = _flat(code(block))
        named = re.search(declared["roleNamed"], shown)
        said = named and re.search(rf"\b{re.escape(named.group('parameter'))}: (?:(?![A-Za-z0-9_]+: type:).)*?"
                                   rf"(?P<sentence>{declared['roleSays']})", shown)
        if said:
            example = (named.group(0), said.group("sentence"))
            break
    if example is None:
        raise ValueError(f"{declared['rolePage']} has no example runbook whose assumeRole names a parameter it "
                         f"describes as {declared['roleSays']!r}: its wording changed")
    try:
        contents = json.loads(fetch(declared["contents"]))
    except ValueError as e:
        raise ValueError(f"{declared['contents']} is no table of contents ({e}): its layout changed") from e
    urls = [urljoin(declared["contents"], href) for href in _hrefs(contents)]
    reference = urljoin(declared["contents"], ".")
    outside = [url for url in urls if not url.startswith(reference)]
    if outside:
        raise ValueError(f"{declared['contents']} lists {outside[0]}, which is no page of {reference}: its layout "
                         f"changed")
    # The reference has a page to each of several hundred runbooks.
    with ThreadPoolExecutor(max_workers=8) as pool:
        pages = list(pool.map(fetch, urls))
    runbooks: dict[str, dict] = {}
    listed: dict[str, list] = {}
    named: dict[str, tuple[str, str]] = {}
    for url, page in zip(urls, pages):
        headed = _Headed()
        headed.feed(body(page))
        listed[url] = headed.items
        named[url] = (_flat("".join(headed.title)), text(body(page)))
        found: dict[str, str] = {}
        for heading, shown in headed.items:
            parameter = RUNBOOK_PARAMETER_RE.fullmatch(heading)
            said = parameter and re.search(declared["parameterSays"], shown)
            if said:
                found.setdefault(parameter.group("parameter"), said.group(0))
        if not found:
            continue
        name = named[url][0]
        if not RUNBOOK_NAME_RE.fullmatch(name) or len(found) != 1:
            raise ValueError(f"{url} describes {sorted(found)} as the role of {name!r}, which is not one runbook's "
                             f"one parameter: its wording changed")
        ((parameter, said),) = found.items()
        if name in runbooks and runbooks[name]["parameter"] != parameter:
            raise ValueError(f"{runbooks[name]['page']} and {url} name different role parameters of {name}")
        runbooks.setdefault(name, {"runbook": name, "page": url, "parameter": parameter, "sentence": said})
    if not runbooks:
        raise ValueError(f"{declared['contents']} lists no runbook naming its role: its layout changed")
    roles = {runbook["parameter"] for runbook in runbooks.values()}
    for url, items in listed.items():
        for heading, shown in items:
            parameter = RUNBOOK_PARAMETER_RE.fullmatch(heading)
            if parameter and parameter.group("parameter") in roles and not re.search(declared["parameterSays"], shown):
                raise ValueError(f"{url} lists {parameter.group('parameter')}, which other pages describe as a "
                                 f"runbook's role, in other words: its wording changed")
    described = {runbook["page"]: runbook["parameter"] for runbook in runbooks.values()}
    for url, (name, said) in named.items():
        granted = {match.group("parameter"): match.group("sentence")
                   for match in re.finditer(declared["permissionsSay"], said) if match.group("parameter") in roles}
        if url in described:
            if set(granted) - {described[url]}:
                raise ValueError(f"{url} describes {described[url]} as the role of {name!r} but gives the actions to "
                                 f"{sorted(set(granted) - {described[url]})}: its wording changed")
            continue
        if not granted:
            continue
        if not RUNBOOK_NAME_RE.fullmatch(name) or len(granted) != 1:
            raise ValueError(f"{url} gives the actions of {name!r} to {sorted(granted)}, which is not one runbook's "
                             f"one parameter: its wording changed")
        ((parameter, sentence_said),) = granted.items()
        if name in runbooks and runbooks[name]["parameter"] != parameter:
            raise ValueError(f"{runbooks[name]['page']} and {url} name different role parameters of {name}")
        runbooks.setdefault(name, {"runbook": name, "page": url, "parameter": parameter, "sentence": sentence_said})
    pages_by_url = dict(zip(urls, pages))
    for before in vendored:
        if before["runbook"] in runbooks or before["page"] not in pages_by_url:
            continue
        if re.search(rf"\b{re.escape(before['parameter'])}\b", text(body(pages_by_url[before["page"]]))):
            raise ValueError(f"{before['page']} still names {before['parameter']}, the role of {before['runbook']}, "
                             f"but no longer as its role: its wording or layout changed")
    return {"page": declared["page"], "sentence": owned.group(0), "contents": declared["contents"],
            "rolePage": declared["rolePage"], "roleExample": example[0], "roleSentence": example[1],
            "runbooks": [runbooks[name] for name in sorted(runbooks)]}


def build(namespace: str, fetch) -> dict:
    members = [read_member(declared, fetch) for declared in DECLARATIONS[namespace]]
    previews = [read_preview(PREVIEWS[namespace], fetch)] if namespace in PREVIEWS else []
    template = read_launch_template(LAUNCH_TEMPLATES[namespace], fetch) if namespace in LAUNCH_TEMPLATES else None
    checks = [read_checks(CHECKS[namespace], fetch)] if namespace in CHECKS else []
    owned = (read_owned_runbooks(OWNED_RUNBOOKS[namespace], fetch,
                                 _vendored(namespace).get("ownedRunbooks", {}).get("runbooks", ()))
             if namespace in OWNED_RUNBOOKS else None)
    variables = read_runbook_variables(OWNED_RUNBOOKS[namespace], fetch) if namespace in OWNED_RUNBOOKS else None
    if owned is not None and not any(member.get("namesRunbook") for member in members):
        raise ValueError(f"{namespace} gives the runbooks AWS owns, but declares no member naming a runbook")
    for member in members:
        scope = "operation" if "operation" in member else "type"
        for other in member.get("unless", ()):
            if not any(entry.get(scope) == member[scope] and entry["member"] == other for entry in members):
                raise ValueError(f"{namespace}'s {member[scope]}.{member['member']} names nothing unless {other} is "
                                 f"absent, which is no member declared beside it")
    for check in checks:
        if not any(member.get(check["reads"]) for member in members):
            raise ValueError(f"{check['page']} names operations checking what {check['reads']} members name, but "
                             f"{namespace} declares none")
    if any(member.get("namesLaunchTemplate") for member in members) and template is None:
        raise ValueError(f"{namespace} declares members naming a launch template, but no structure naming one "
                         f"(LAUNCH_TEMPLATES)")
    pages = []
    for member in members:
        pages += [member["page"]] + [member[key] for key in ("keysPage", "guidePage", "rolePage", "whenPage",
                                                             "heldByPage", "unlessPage", "exceptPage",
                                                             "exceptGuidePage", "appliedToPage", "sameRolePage",
                                                             "policyPage", "absentPage", "documentPage")
                                     if key in member]
        pages += [member["runbook"][key] for key in ("valuesPage", "page", "checkPage")
                  if key in member.get("runbook", {})]
    pages += [preview["page"] for preview in previews]
    pages += [template["page"]] if template is not None else []
    pages += [check["page"] for check in checks]
    pages += [owned[key] for key in ("contents", "page", "rolePage")] if owned is not None else []
    built = {
        "_source": {
            "namespace": namespace,
            "pages": list(dict.fromkeys(pages)),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each member's description on its API reference page, copied as it stands, and the sentence of it "
                    "saying what the member names (sentence), with the sentence of another page or entry it joins "
                    "(guideSentence): a member naming no role the request passes (passesNone), one naming a role the "
                    "rule does not read (namesRole), or one whose role goes to the services the trust policies on its "
                    "role's page name (trustedBy), with that page's title and its sentence joining the description.",
        },
        "members": members,
    }
    if any(member.get("namesInstanceProfile") for member in members):
        built["_source"]["note"] += (" A member naming an instance profile the rule does not read, whose role is the one "
                                     "passed (namesInstanceProfile).")
    if any("document" in member for member in members):
        built["_source"]["note"] += (" A member holding a JSON document whose key, which its sentence names, names a "
                                     "role (document).")
    if any("documentPage" in member for member in members):
        built["_source"]["note"] += (" A key deep in the document is named by the last step of its path, in the "
                                     "sentence of a page describing the document (documentPage, documentSentence).")
    if any(member.get("namesRole") and "trustedBy" in member for member in members):
        built["_source"]["note"] += (" A member naming a role the rule does not read may give the services its role "
                                     "goes to the same way (namesRole, trustedBy).")
    if any("documentYamlWhen" in member for member in members):
        built["_source"]["note"] += (" A document the member's own sentence says may be YAML is read as YAML while "
                                     "another member of the request holds the value that member's entry lists for "
                                     "it, and as JSON otherwise, by that entry's sentence (documentYamlWhen, "
                                     "documentYamlWhenSentence).")
    if any("when" in member for member in members):
        built["_source"]["note"] += (" A member naming a role only when another member of the request, or of the "
                                     "structure holding it, holds the value its entry lists (when), or a guide's "
                                     "table gives in a row whose description says what the member names "
                                     "(whenSentence).")
    if any("whenExample" in member for member in members):
        built["_source"]["note"] += (" A value no entry lists is one a request example on its page (whenPage) gives the "
                                     "other member, in a structure whose member the example names (whenExample) holds "
                                     "the document's key at its path.")
    if any("heldBy" in member for member in members):
        built["_source"]["note"] += (" The other member being the one of the resource another member of the request "
                                     "names, by that member's sentence (heldBy).")
    if any(member.get("namesRunbook") for member in members):
        built["_source"]["note"] += (" A member naming an Automation runbook, whose assumeRole is the role starting "
                                     "it passes (checkSentence): a constant ARN, or the runbook parameter it names, as the request's parameters or "
                                     "else the runbook's default give it, by the members beside it giving the "
                                     "runbook's version and parameters and the path in a structured parameter value "
                                     "to its values (namesRunbook, runbook).")
    if any(member.get("namesTaskDefinition") for member in members):
        built["_source"]["note"] += (" A member naming a task definition, whose roles are the ones passed, to the services "
                                     "the trust policies on its roles' page name (namesTaskDefinition).")
    if any(member.get("namesLaunchTemplate") for member in members):
        built["_source"]["note"] += (" A member naming a launch template, whose instance profile's roles are the ones "
                                     "passed, to the service the iam:PassRole policy on the guide's page lets them go to "
                                     "(namesLaunchTemplate, passedToService), by the keys of the structure naming one "
                                     "(launchTemplate), what it leaves out taken from the resource another member names "
                                     "(appliedTo).")
    if any(member.get("namesInstance") for member in members):
        built["_source"]["note"] += (" A member naming an instance, whose instance profile's roles are the ones passed "
                                     "(namesInstance).")
    if any("unless" in member for member in members):
        built["_source"]["note"] += (" A member naming nothing while the request names another member a page says "
                                     "overrides what it takes (unless).")
    if any("exceptRoles" in member for member in members):
        built["_source"]["note"] += (" A role a member names that the request passes no permission for, the default an "
                                     "entry names (exceptRoles).")
    if any("absentRole" in member for member in members):
        built["_source"]["note"] += (" A role a guide says the request passes where the member names none "
                                     "(absentRole), but not while another member holds the value its entry says has "
                                     "the service make the roles itself (absentUnless), read on an update from the "
                                     "resource the request names (heldBy).")
    if any("sameRoleAs" in member for member in members):
        built["_source"]["note"] += (" A member naming the role another operation's member does, described in the same "
                                     "words (sameRoleAs).")
    if previews:
        built["_source"]["note"] += (" The endpoint a page says the namespace's preview environment is served at, "
                                     "with its service (previews).")
        built["previews"] = previews
    if template is not None:
        built["launchTemplate"] = template
    if checks:
        built["_source"]["note"] += (" The operations a guide's sentence names as checking iam:PassRole for what a kind "
                                     "of member names (checks).")
        built["checks"] = checks
    if owned is not None:
        built["_source"]["note"] += (" The Automation runbooks AWS owns, each by the page of the runbook reference "
                                     "describing it, with the parameter its page describes as its role, or names "
                                     "in the sentence its required permissions open with, and that sentence, as the "
                                     "example runbook on another page names such a parameter in its assumeRole "
                                     "(ownedRunbooks). The system variables the Automation variables "
                                     "page describes as the account and the partition a runbook runs in "
                                     "(runbookVariables).")
        built["ownedRunbooks"] = owned
        built["runbookVariables"] = variables
    return built


def read_runbook_variables(declared: dict, fetch) -> dict:
    """The Automation system variables the variables page's table describes as the account and the partition a
    runbook runs in, each with its sentence; a table describing either other than once fails the script, as a page
    whose wording changed does."""
    page = declared["rolePage"]
    rows = []
    for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", body(fetch(page)), re.S):
        cells = [_flat(text(cell)) for cell in re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)]
        if len(cells) == 2 and RUNBOOK_VARIABLE_RE.fullmatch(cells[0]):
            rows.append(cells)
    variables = []
    for value, says in sorted(declared["variables"].items()):
        found = [(variable, said.group(0)) for variable, details in rows if (said := re.match(says, details))]
        if len(found) != 1:
            raise ValueError(f"{page} describes {len(found)} system variables as {says!r}, not one: its wording "
                             f"changed")
        variables.append({"variable": found[0][0], "value": value, "sentence": found[0][1]})
    return {"page": page, "variables": variables}


def output(namespace: str) -> Path:
    return SOURCES / f"{namespace}-roles.json"


def _vendored(namespace: str) -> dict:
    """The namespace's vendored file as it stands, or nothing before its first fetch."""
    path = output(namespace)
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}


def _shown(path: Path) -> Path:
    try:
        return path.relative_to(REPO_ROOT)
    except ValueError:
        return path


def fetch_url(url: str, attempts: int = 3) -> str:
    """The page, asked for again after a failure, as the documentation site now and then fails one request of the
    several hundred the runbook reference takes."""
    return vendored_sources.fetch_bytes(url, attempts=attempts, retry=_any_failure, opener=_OPENER.open).decode("utf-8")


def _any_failure(error: OSError) -> bool:
    return True


class _SameSiteRedirects(urllib.request.HTTPRedirectHandler):
    """Follows a redirect only within the site asked, so no page the script reads leads it to another site."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        asked, led = urlsplit(req.full_url), urlsplit(newurl)
        if (led.scheme, led.netloc) != (asked.scheme, asked.netloc):
            raise urllib.error.HTTPError(newurl, code, f"{req.full_url} redirects off its site", headers, fp)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


_OPENER = urllib.request.build_opener(_SameSiteRedirects)


def fetch_all(fetch=fetch_url) -> tuple:
    """The pages of every namespace, each fetched once, as a reader of them."""
    cache: dict[str, str] = {}

    def cached(url: str) -> str:
        if url not in cache:
            cache[url] = fetch(url)
        return cache[url]

    for namespace in DECLARATIONS:
        build(namespace, cached)
    return (cache,)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file of the namespace it names, its date aside."""
    built = build(vendored["_source"]["namespace"], lambda url: pages[url])
    return any(vendored.get(key) != built.get(key)
               for key in ("members", "previews", "launchTemplate", "checks", "ownedRunbooks", "runbookVariables"))


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored files match the pages")
    args = parser.parse_args(argv)
    try:
        (pages,) = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the AWS documentation ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: the AWS documentation no longer reads as this script expects ({e})", file=sys.stderr)
        return 2
    if args.verify:
        changed = [namespace for namespace in DECLARATIONS
                   if stale(json.loads(output(namespace).read_text(encoding="utf-8")), pages)]
        for namespace in changed:
            print(f"error: {_shown(output(namespace))} no longer says what its pages do: run "
                  f"tools/aws/fetch_member_roles.py and then make iam-passed-roles-sync", file=sys.stderr)
        if changed:
            return 1
        print(f"the role sources of {', '.join(DECLARATIONS)} match their pages")
        return 0
    for namespace in DECLARATIONS:
        built = build(namespace, lambda url: pages[url])
        output(namespace).write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
        print(f"wrote {_shown(output(namespace))} ({len(built['members'])} members)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
