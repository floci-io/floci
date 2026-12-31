# AWS Security Hub

**Protocol:** REST JSON

**Endpoint:** `http://localhost:4566`

Floci implements the AWS Security Hub CSPM organization and central-configuration surfaces used by local security-governance workflows.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `ListOrganizationAdminAccounts` | - |
| `EnableOrganizationAdminAccount` | - |
| `DisableOrganizationAdminAccount` | Removes the delegated administrator; only the management account may call it. The former administrator keeps Security Hub, and its organization members become `Removed` |
| `GetMembers` | Returns the named members whatever their status; an account that is not a member is listed in `UnprocessedAccounts` |
| `DisassociateMembers` | Sets the named members to `Removed`; an account that is not a member is `ResourceNotFoundException`, and then none of the batch changes |
| `DeleteMembers` | Deletes invited members; an organization account or a non member is listed in `UnprocessedAccounts`, since AWS allows only disassociating organization accounts |
| `DescribeHub` | - |
| `EnableSecurityHub` | - |
| `UpdateSecurityHubConfiguration` | - |
| `DescribeStandards` | Lists the standards Security Hub offers: CIS 1.2.0, 1.4.0, 3.0.0 and 5.0.0, AFSBP, NIST 800-53 Rev5, PCI DSS 3.2.1 and 4.0.1, and the resource tagging standard |
| `BatchEnableStandards` | Subscribes standards (`READY` at once); an unknown standards ARN is `InvalidInputException`, a disabled hub `InvalidAccessException`. `EnableSecurityHub` subscribes AFSBP and CIS 1.2.0 unless `EnableDefaultStandards` is false |
| `BatchDisableStandards` | Removes subscriptions, answered as `DELETING`; an unknown one is `ResourceNotFoundException`, and then none of the batch is removed |
| `GetEnabledStandards` | Lists subscriptions, all or the named ones. Controls and findings are not evaluated |
| `BatchImportFindings` | Imports up to 100 ASFF findings for the caller's default product, with per-finding failures |
| `GetFindings` | Reads imported findings with up to 10 filters and cursor pagination |
| `CreateInsight` | Creates a custom insight, up to 100 in a Region |
| `GetInsights` | Lists the custom insights, all or the named ones; an unknown one is `ResourceNotFoundException`. There are no managed insights |
| `GetInsightResults` | Counts the matching findings by the insight's attribute, the 100 most frequent values first |
| `UpdateInsight` | Changes the name, the filters or the attribute, and keeps what is not given |
| `DeleteInsight` | - |
| `CreateActionTarget` | Creates a custom action, up to 50 in a Region |
| `DescribeActionTargets` | Lists the custom actions, all or the named ones; an unknown one is left out |
| `UpdateActionTarget` | - |
| `DeleteActionTarget` | - |
| `CreateAutomationRule` | Creates a rule for findings imported from then on, up to 100 in a Region |
| `ListAutomationRules` | Lists the rules in the order they apply, without their criteria and actions |
| `BatchGetAutomationRules` | Returns the named rules; an unknown one is listed in `UnprocessedAutomationRules` |
| `BatchUpdateAutomationRules` | Changes the named rules; when an item is invalid, none changes |
| `BatchDeleteAutomationRules` | Deletes the named rules; an unknown one is listed in `UnprocessedAutomationRules` |
| `ListFindingAggregators` | - |
| `CreateFindingAggregator` | - |
| `GetFindingAggregator` | - |
| `UpdateFindingAggregator` | - |
| `DescribeOrganizationConfiguration` | - |
| `UpdateOrganizationConfiguration` | - |
| `ListConfigurationPolicies` | - |
| `CreateConfigurationPolicy` | - |
| `GetConfigurationPolicy` | - |
| `UpdateConfigurationPolicy` | - |
| `GetConfigurationPolicyAssociation` | - |
| `StartConfigurationPolicyAssociation` | - |
| `StartConfigurationPolicyDisassociation` | - |
| `ListConfigurationPolicyAssociations` | - |
| `CreateMembers` | Adds up to 50 accounts. The delegated administrator's organization accounts become `Enabled` at once, with Security Hub and its default standards enabled for them; other accounts are `Created` |
| `ListMembers` | Lists `Enabled` members, or every member with `OnlyAssociated=false`, in account order with up to 50 per page |
| `ListTagsForResource` | - |
| `TagResource` | - |
| `UntagResource` | - |
<!-- floci:actions:end -->

## Supported behavior

The supported surface includes Security Hub CSPM enablement and configuration, delegated administrator management, finding aggregators, organization configuration, configuration policies, policy associations, resource tags, findings, custom insights, custom actions, and automation rules.

`EnableOrganizationAdminAccount` supports the AWS `SecurityHub` and `SecurityHubV2` feature values. Legacy `SecurityHub` delegation enables Security Hub CSPM for the delegated administrator in the current Region, matching AWS organization behavior.

Member accounts follow the AWS organization model. `CreateMembers` from the delegated `SecurityHub` administrator adds an account of the same organization as an `Enabled` member, without an invitation, and enables Security Hub CSPM with its default standards in that account unless it is already enabled. The organization management account is the exception: it must enable Security Hub CSPM itself, and until it does it is reported in `UnprocessedAccounts`. Any other account is added as `Created`; `InviteMembers` and the member side of invitations are not implemented. `CreateMembers` on a `Removed` member adds it again.

`POST /members` and `GET /members` are shared with Macie, which serves `CreateMember` and `ListMembers` at the same paths. Floci routes each request by the service in its SigV4 credential scope; an unsigned request reaches Macie, as before.

Finding aggregators support `ALL_REGIONS`, `ALL_REGIONS_EXCEPT_SPECIFIED`, `SPECIFIED_REGIONS`, and `NO_REGIONS`. `GetFindingAggregator` accepts the complete finding-aggregator ARN carried in the greedy AWS REST path.

`BatchImportFindings` stores findings in the requested Region and reports invalid items individually. `GetFindings` reads findings from that Region. `SortCriteria`, cross-Region aggregation of findings, an administrator's view of its members' findings, and `BatchUpdateFindings` are not implemented.

`GetFindings`, insights, and automation rules accept every filter attribute of the AWS model except `Keyword`: string, map, number, date, IP, and Boolean filters. A string filter compares with `EQUALS`, `NOT_EQUALS`, `PREFIX`, and `PREFIX_NOT_EQUALS`, and a map filter with `EQUALS` and `NOT_EQUALS`; automation rules also accept `CONTAINS` and `NOT_CONTAINS` in both. `CONTAINS_WORD` is refused. A filter reads what the imported finding holds: Floci does not fill in `AwsAccountName` or a resource's tags from other services.

Automation rules apply when a finding is imported, in `RuleOrder` and then by `UpdatedAt`. Each rule looks at the finding its provider sent, so a rule does not see the changes of the rules before it; a later rule wins where two change the same field, and a terminal rule is the last one applied. Only an account that is not a member of another administrator can manage rules and their tags, and an administrator's rules also apply to the findings its enabled members import. Rules can be tagged.

Custom actions are only stored. Sending findings to one is a console action, so no EventBridge event is sent.

Central organization configuration models asynchronous convergence. Changing to `CENTRAL` first reports organization status `PENDING`; a subsequent poll converges to `ENABLED`. Central configuration forces `AutoEnable` to `false` and `AutoEnableStandards` to `NONE`, as AWS does in the home and linked Regions. Configuration-policy association behaves similarly with `PENDING` followed by `SUCCESS`. Disassociation is represented as a pending transition before the association disappears.

Automation-rule, configuration-policy, and hub tags are persisted and returned through the shared Security Hub tagging routes. Tag keys and values use the AWS Security Hub constraints, including the reserved `aws:` prefix restriction.

## AWS-compatible failures

Floci validates administrator account IDs and features, finding-aggregator modes and Region lists, central-configuration input, policy names and documents, target identifiers, tags, and association state. Deterministic failures use AWS-modeled errors, including `InvalidInputException`, `InvalidAccessException`, `ResourceNotFoundException`, `ResourceConflictException`, and `LimitExceededException`.

AWS also defines provider-side `InternalException` and rate-limit failures. Floci does not inject those failures without a request or local state condition that causes them.

See the [AWS Security Hub API Reference](https://docs.aws.amazon.com/securityhub/1.0/APIReference/Welcome.html).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SECURITYHUB_ENABLED` | `true` | Enable or disable AWS Security Hub CSPM |
