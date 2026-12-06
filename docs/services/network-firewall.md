# AWS Network Firewall

**Protocol:** AWS JSON 1.0  
**Signing name:** `network-firewall`

Floci persists Network Firewall rule groups, firewall policies, firewalls, and
logging configurations. Firewall status is immediately `READY`; endpoint IDs are
stable control-plane identifiers derived from the firewall ARN and its configured
subnets. Floci does not run a packet-inspection data plane.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateRuleGroup` | Creates a stateful or stateless rule group. |
| `DescribeRuleGroup` | Returns a rule group's definition and metadata. |
| `UpdateRuleGroup` | Updates a rule group's rules and settings. |
| `DeleteRuleGroup` | Deletes the specified rule group. |
| `ListRuleGroups` | Lists the rule groups in the account. |
| `CreateFirewallPolicy` | Creates a firewall policy referencing rule groups. |
| `DescribeFirewallPolicy` | Returns a firewall policy's definition and metadata. |
| `UpdateFirewallPolicy` | Updates a firewall policy's definition. |
| `DeleteFirewallPolicy` | Deletes the specified firewall policy. |
| `ListFirewallPolicies` | Lists the firewall policies in the account. |
| `CreateFirewall` | Creates a firewall; status is immediately READY with stable endpoint IDs. |
| `DescribeFirewall` | Returns the firewall's configuration and sync state. |
| `DeleteFirewall` | Deletes the specified firewall. |
| `ListFirewalls` | Lists the firewalls in the account. |
| `UpdateFirewallDeleteProtection` | Sets the firewall's delete-protection flag. |
| `UpdateFirewallPolicyChangeProtection` | Sets the firewall's policy-change-protection flag. |
| `UpdateSubnetChangeProtection` | Sets the firewall's subnet-change-protection flag. |
| `UpdateAvailabilityZoneChangeProtection` | Sets the firewall's Availability-Zone-change-protection flag. |
| `UpdateFirewallDescription` | Updates the firewall's description. |
| `UpdateFirewallAnalysisSettings` | Updates the firewall's traffic-analysis settings. |
| `AssociateSubnets` | Attaches subnets to the firewall, creating endpoint attachments. |
| `DisassociateSubnets` | Detaches subnets from the firewall. |
| `AssociateAvailabilityZones` | Attaches Availability Zones to the firewall. |
| `DisassociateAvailabilityZones` | Detaches Availability Zones from the firewall. |
| `UpdateLoggingConfiguration` | Creates or updates the firewall's logging configuration. |
| `DescribeLoggingConfiguration` | Returns the firewall's logging configuration. |
| `AssociateFirewallPolicy` | Sets Firewall.FirewallPolicyArn on the stored firewall. |
| `TagResource` | Adds or replaces tags on a rule group, firewall policy or firewall. |
| `UntagResource` | Removes tags by key from a rule group, firewall policy or firewall. |
| `ListTagsForResource` | Lists one page of a resource's tags: MaxResults sizes the page, NextToken resumes where the last page stopped. |
<!-- floci:actions:end -->

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: a firewall by its `FirewallArn` or its `FirewallName`
and a firewall policy by its `FirewallPolicyArn` or its `FirewallPolicyName`, as
`arn:aws:network-firewall:<region>:<account>:firewall/<name>` and `firewall-policy/<name>`, the ARNs
Network Firewall mints, a rule group by its `RuleGroupArn`, and a tag call on its `ResourceArn`.
`CreateFirewall` and `CreateFirewallPolicy` are checked on the ARN they make, `CreateFirewall` also on
the policy its `FirewallPolicyArn` names. A rule group named by its `RuleGroupName` and `Type` alone is
checked on `*`, and `CreateRuleGroup` on the rule group its `SourceMetadata.SourceArn` names or else on
`*`, as the generated table reads them. An `aws:ResourceTag` condition reads the tags Floci keeps on the
firewall, firewall policy or rule group.

## Limitations

- **`AssociateFirewallPolicy` does not validate `FirewallPolicyChangeProtection`.**
  AWS rejects the call when the firewall has policy-change protection enabled; Floci
  applies the new `FirewallPolicyArn` unconditionally.
