# WAF v2

**Protocol:** JSON 1.1
**Endpoint:** `http://localhost:4566/`
**Target prefix:** `X-Amz-Target: AWSWAF_20190729.*`

Floci emulates the AWS WAF v2 management API. Web ACLs, IP sets, regex pattern sets, rule groups, logging configurations, permission policies, tags, and resource associations are persisted in Floci's storage backend. Floci does not inspect or filter live traffic — this surface lets you create, read, update, and delete WAF resources and validate IaC (CloudFormation/CDK/Terraform) locally.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateWebACL` | Creates a web ACL |
| `GetWebACL` | Returns a web ACL by ARN or by name, scope and ID. ARN takes precedence. |
| `UpdateWebACL` | Updates a web ACL (requires the current `LockToken`) |
| `DeleteWebACL` | Deletes a web ACL |
| `ListWebACLs` | Lists web ACLs for a scope |
| `CreateIPSet` | Creates an IP set |
| `GetIPSet` | Returns an IP set |
| `UpdateIPSet` | Updates an IP set |
| `DeleteIPSet` | Deletes an IP set |
| `ListIPSets` | Lists IP sets for a scope |
| `CreateRegexPatternSet` | Creates a regex pattern set |
| `GetRegexPatternSet` | Returns a regex pattern set |
| `UpdateRegexPatternSet` | Updates a regex pattern set |
| `DeleteRegexPatternSet` | Deletes a regex pattern set |
| `ListRegexPatternSets` | Lists regex pattern sets for a scope |
| `CreateRuleGroup` | Creates a rule group |
| `GetRuleGroup` | Returns a rule group by ARN or by name, scope and ID |
| `UpdateRuleGroup` | Updates a rule group |
| `DeleteRuleGroup` | Deletes a rule group |
| `ListRuleGroups` | Lists rule groups for a scope |
| `CheckCapacity` | Returns the WCU capacity required for a set of rules |
| `AssociateWebACL` | Associates a web ACL with a resource |
| `DisassociateWebACL` | Removes a web ACL association from a resource |
| `GetWebACLForResource` | Returns the web ACL associated with a resource |
| `ListResourcesForWebACL` | Lists resources associated with a web ACL |
| `PutLoggingConfiguration` | Sets the logging configuration for a web ACL |
| `GetLoggingConfiguration` | Returns the logging configuration for a web ACL |
| `DeleteLoggingConfiguration` | Removes a logging configuration |
| `ListLoggingConfigurations` | Lists logging configurations for a scope |
| `PutPermissionPolicy` | Attaches an IAM-style policy to a rule group |
| `GetPermissionPolicy` | Returns the policy attached to a rule group |
| `DeletePermissionPolicy` | Removes the policy from a rule group |
| `CreateAPIKey` | Creates an API key for the CAPTCHA JavaScript API, or returns the one its token domains already have |
| `GetDecryptedAPIKey` | Returns the token domains of an API key |
| `DeleteAPIKey` | Deletes an API key |
| `ListAPIKeys` | Lists the API keys for a scope |
| `TagResource` | Adds tags to a WAF resource |
| `UntagResource` | Removes tags from a WAF resource |
| `ListTagsForResource` | Lists tags for a WAF resource |
<!-- floci:actions:end -->

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: a web ACL, IP set, regex pattern set or rule group by
the ARN member a request gives (`ARN`, `ResourceARN`, `ResourceArn`, `WebACLArn`), as
`arn:aws:wafv2:<region>:<account>:regional/webacl/<name>/<id>` or `global/...`, the ARNs WAF v2
mints. `UpdateWebACL` and `UpdateRuleGroup` are checked on the resource whose current `LockToken`
they give, of either scope the request's Region reaches. A request naming a resource by its `Name`,
`Scope` and `Id` alone, and `CreateIPSet` and `CreateRegexPatternSet`, are checked on
`<Scope>/<type>/*/*`, the scope as the request spells it (`REGIONAL` or `CLOUDFRONT`), and
`CreateWebACL` and `CreateRuleGroup` on `*`, as the generated table reads them. An
`aws:ResourceTag` condition reads the tags Floci keeps on the web ACL, IP set, regex pattern set or
rule group.

`AssociateWebACL`, `DisassociateWebACL`, `GetWebACLForResource` and `ListResourcesForWebACL` also need the
action of the resource's own service that the AWS WAF Developer Guide lists for them, such as
`cognito-idp:AssociateWebACL` on the user pool. Where the guide has an old and a new permission setting,
either will do: `elasticloadbalancing:SetWebACL` or `elasticloadbalancing:CreateWebACLAssociation`. A web
ACL for an [Amplify app](amplify.md) needs `wafv2:PutPermissionPolicy` and `wafv2:GetPermissionPolicy` on
the web ACL too. Not checked, as the request does not name the resource: `wafv2:GetWebACL` for
`GetWebACLForResource`, and what `ListResourcesForWebACL` needs on user pools, App Runner services and
Verified Access instances.

## Scope

WAF v2 resources are partitioned by `Scope`: `REGIONAL` (ALB, API Gateway, AppSync) or `CLOUDFRONT`. For `aws wafv2 get-web-acl` and `aws wafv2 get-rule-group`, use either `--arn` alone or `--name`, `--scope` and `--id` together. Commands such as `aws wafv2 get-permission-policy` take `--resource-arn` and do not accept `--scope`.

`CLOUDFRONT`-scoped requests target the partition's CloudFront region (`us-east-1`, or `cn-northwest-1` in China) as on real AWS. The `CLOUDFRONT` scope exists only where CloudFront does, the commercial and China partitions; elsewhere it is a `WAFInvalidParameterException`. See [AWS Partitions](../configuration/partitions.md).

An [Amplify app](amplify.md) takes only a `CLOUDFRONT` web ACL, whichever Region the app is in: `AssociateWebACL` refuses a `REGIONAL` one with `WAFInvalidParameterException`.

## IP set addresses

`CreateIPSet` and `UpdateIPSet` require every entry in `Addresses` to be in CIDR notation matching the set's `IPAddressVersion`: an IPv4 address with a `/1`-`/32` prefix, or an IPv6 address with a `/1`-`/128` prefix (a `/0` prefix is rejected, matching AWS). A bare address with no prefix, a prefix outside that range, or an address that does not match the declared `IPAddressVersion` is rejected with `WAFInvalidParameterException`.

## Deleting a referenced resource

`DeleteIPSet`, `DeleteRegexPatternSet` and `DeleteRuleGroup` answer `WAFAssociatedItemException` while a rule of a web ACL or rule group in the account references the resource. Remove the rule, or delete the web ACL or rule group that holds it, and delete again.

## Resource names

When you specify a `Name` for a web ACL, IP set, regex pattern set or rule group, use 1-128 letters, digits, underscores or hyphens. Any other name is rejected with `WAFInvalidParameterException`, its `Field` naming the resource type (`WEB_ACL`, `IP_SET`, `REGEX_PATTERN_SET` or `RULE_GROUP`). The constraint is read from the AWS model, vendored by `tools/aws/regen_wafv2_shapes.py`.

## Tags

Every WAF v2 resource accepts at most 50 tags. `TagResource`, `CreateWebACL`, `CreateIPSet`, `CreateRegexPatternSet` and `CreateRuleGroup` reject a request that would leave the resource with more than 50 tags with `WAFLimitsExceededException`; overwriting an existing key does not count toward the limit. Tag keys must be 1-128 characters and values 0-256 characters, both limited to letters, numbers, spaces and `_ . : / = + - @`. An invalid key or value is rejected with `WAFInvalidParameterException` (`Field: TAGS`, or `TAG_KEYS` for `UntagResource`).

[CAPTCHA API keys](https://docs.aws.amazon.com/waf/latest/developerguide/waf-js-captcha-api-key.html) are kept per Region and scope. As on AWS, a set of token domains has one key, so `CreateAPIKey` with the same domains in any order returns it again, a key holds up to 5 domains and returns them sorted, and a string that was never a key is `WAFInvalidParameterException` while a deleted key is `WAFNonexistentItemException`. AWS also limits the size of the encrypted key and refuses a single domain of 253 characters; Floci refuses domains that add up to 253 characters or more, since AWS does not document the exact size. A public suffix such as `co.uk`, which AWS refuses, is accepted. `ListAPIKeys` lists the oldest key first. Its `ApplicationIntegrationURL` has the form AWS gives it, but Floci serves no CAPTCHA script, so nothing checks a key against a page's domain.

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create an IP set
aws wafv2 create-ip-set \
  --name blocklist --scope REGIONAL \
  --ip-address-version IPV4 \
  --addresses 192.0.2.0/24

# Create a web ACL that allows by default
aws wafv2 create-web-acl \
  --name demo-acl --scope REGIONAL \
  --default-action Allow={} \
  --visibility-config SampledRequestsEnabled=true,CloudWatchMetricsEnabled=true,MetricName=demo

aws wafv2 list-web-acls --scope REGIONAL
```
