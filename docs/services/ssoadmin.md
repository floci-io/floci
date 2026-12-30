# IAM Identity Center (SSO Admin)

**Protocol:** JSON 1.1 (`X-Amz-Target: SWBExternalService.*`)
**Signing name:** `sso`

Floci supports the SSO Admin operations used to manage IAM Identity Center permission sets and account assignments locally.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `ListInstances` | Lists the local IAM Identity Center instance. |
| `CreateInstance` | Creates a standalone account instance with AWS-compatible singleton, idempotency, tags, and instance metadata. |
| `UpdateInstance` | Updates instance name, encryption configuration, or permission-set availability with current AWS validation while preserving CreateInstance idempotency state. |
| `DescribeInstance` | Returns IAM Identity Center instance metadata, status, identity store ID, owner account, creation date, and permission-set availability. |
| `DeleteInstance` | Deletes an owned IAM Identity Center instance with AWS-compatible empty response semantics and local dependent-resource cleanup. |
| `CreateInstanceAccessControlAttributeConfiguration` | Enables ABAC and stores up to 50 IAM Identity Center access control attributes. |
| `DescribeInstanceAccessControlAttributeConfiguration` | Returns the IAM Identity Center ABAC attribute configuration and its creation status for an instance. |
| `UpdateInstanceAccessControlAttributeConfiguration` | Replaces the ABAC access-control attribute mappings for an enabled IAM Identity Center configuration, including an empty 0-attribute mapping set. |
| `DeleteInstanceAccessControlAttributeConfiguration` | Disables ABAC for an IAM Identity Center instance and removes its access control attribute configuration. |
| `CreateTrustedTokenIssuer` | Creates an OIDC JWT trusted token issuer with idempotency, tags, and AWS-compatible validation. |
| `UpdateTrustedTokenIssuer` | Updates the trusted token issuer name and mutable OIDC JWT attribute-mapping settings while preserving the issuer URL and Create idempotency state. |
| `DescribeTrustedTokenIssuer` | Returns the trusted token issuer name, ARN, OIDC JWT configuration, and issuer type. |
| `ListTrustedTokenIssuers` | Lists trusted token issuer metadata for an IAM Identity Center instance with AWS-compatible pagination. |
| `DeleteTrustedTokenIssuer` | Deletes a trusted token issuer, validates its AWS ARN, and clears local idempotency mappings. |
| `AddRegion` | Adds a Region to the local IAM Identity Center instance and reports the initial `ADDING` status. |
| `RemoveRegion` | Removes an additional IAM Identity Center Region from the primary Region, reports `REMOVING`, and completes the local asynchronous workflow immediately. |
| `DescribeRegion` | Returns the enabled Region name, status, added date, and primary-Region flag for an IAM Identity Center instance. |
| `ListRegions` | Lists all enabled IAM Identity Center Regions, including primary and in-progress lifecycle states, with AWS-compatible pagination. |
| `ListTagsForResource` | Lists tags for IAM Identity Center instances, permission sets, applications, and trusted token issuers with AWS-compatible resource validation. |
| `TagResource` | Adds or overwrites tags on IAM Identity Center resources while preserving creation-time idempotency state and enforcing the current 75-tag API quota. |
| `UntagResource` | Removes one or more tag keys from IAM Identity Center resources with AWS-compatible validation and idempotent removal semantics. |
| `CreateApplication` | Creates a customer managed OAuth 2.0 application with AWS-compatible idempotency, portal options, status, and tags. |
| `UpdateApplication` | Updates the mutable name, description, status, and sign-in options of an IAM Identity Center application while preserving creation-time idempotency state. |
| `DescribeApplication` | Returns the full persisted IAM Identity Center application metadata, including portal options, status, creation Region, and identity store ARN. |
| `ListApplications` | Lists applications for an IAM Identity Center instance with AWS-compatible account/provider filters, member-account access rules, pagination, and full application metadata. |
| `CreateApplicationAssignment` | Grants direct application access to a user or group. |
| `DescribeApplicationAssignment` | Retrieves a direct user or group assignment to an IAM Identity Center application with AWS-compatible validation. |
| `DescribeApplicationProvider` | Returns the supported custom OAuth application provider metadata with AWS-compatible ARN validation and not-found behavior. |
| `ListApplicationProviders` | Lists supported IAM Identity Center application providers with AWS-compatible pagination and provider metadata. |
| `ListApplicationAssignments` | Lists direct user and group assignments for an IAM Identity Center application with AWS-compatible pagination. |
| `ListApplicationAssignmentsForPrincipal` | Lists effective application access for a user or group, including group-derived user access, with instance-aware filtering and pagination. |
| `DeleteApplication` | Deletes the IAM Identity Center application association and its local assignment state. |
| `GetApplicationAssignmentConfiguration` | Returns whether explicit assignments are required for an IAM Identity Center application, defaulting to the AWS value of true. |
| `PutApplicationAssignmentConfiguration` | Configures whether explicit assignments are required for an IAM Identity Center application. |
| `PutApplicationAccessScope` | Creates or updates an application access scope and its authorized IAM Identity Center targets with AWS-compatible validation. |
| `GetApplicationAccessScope` | Returns an application access scope and its authorized IAM Identity Center targets with AWS-compatible validation. |
| `ListApplicationAccessScopes` | Lists an application's access scopes and authorized IAM Identity Center targets with AWS-compatible pagination. |
| `DeleteApplicationAccessScope` | Deletes an application access scope after validating its AWS scope name and application ARN. |
| `DeleteApplicationAssignment` | Revokes a direct user or group assignment from an IAM Identity Center application. |
| `GetApplicationAuthenticationMethod` | Returns the configured IAM authentication method and actor policy for an IAM Identity Center application. |
| `ListApplicationAuthenticationMethods` | Lists configured IAM authentication methods and actor policies for an IAM Identity Center application. |
| `PutApplicationAuthenticationMethod` | Creates or updates the IAM authentication method and actor policy for an IAM Identity Center application. |
| `DeleteApplicationAuthenticationMethod` | Deletes the IAM authentication method configured for an IAM Identity Center application. |
| `GetApplicationGrant` | Returns the configured OAuth 2.0 grant union for an IAM Identity Center application. |
| `ListApplicationGrants` | Lists configured OAuth 2.0 grants and their union configuration for an IAM Identity Center application. |
| `GetApplicationSessionConfiguration` | Returns whether user background sessions are enabled for an IAM Identity Center application. |
| `PutApplicationSessionConfiguration` | Enables or disables user background sessions for an IAM Identity Center application. |
| `PutApplicationGrant` | Creates or updates a supported OAuth 2.0 grant configuration for an IAM Identity Center application. |
| `DeleteApplicationGrant` | Deletes a supported OAuth 2.0 grant configuration from an IAM Identity Center application. |
| `ListPermissionSets` | Lists permission sets with AWS-compatible pagination. |
| `CreatePermissionSet` | Creates a permission set. |
| `DeletePermissionSet` | Deletes a permission set and removes its local account-assignment and provisioning state. |
| `DescribePermissionSet` | Describes a permission set. |
| `UpdatePermissionSet` | Updates mutable permission-set settings. |
| `ListManagedPoliciesInPermissionSet` | Lists attached AWS managed policies with AWS-compatible pagination. |
| `AttachManagedPolicyToPermissionSet` | Attaches an AWS managed policy. |
| `AttachCustomerManagedPolicyReferenceToPermissionSet` | Attaches a customer managed IAM policy reference by name and path. |
| `DetachCustomerManagedPolicyReferenceFromPermissionSet` | Detaches a customer managed IAM policy reference from a permission set by name and path. |
| `ListCustomerManagedPolicyReferencesInPermissionSet` | Lists customer managed IAM policy references attached to a permission set with AWS-compatible pagination. |
| `DetachManagedPolicyFromPermissionSet` | Detaches an AWS managed policy. |
| `DeleteInlinePolicyFromPermissionSet` | Deletes the inline policy. |
| `DeletePermissionsBoundaryFromPermissionSet` | Removes the permissions boundary from a permission set and marks provisioned copies stale. |
| `GetInlinePolicyForPermissionSet` | Returns the inline IAM policy attached to a permission set, or an empty string when none is attached. |
| `GetPermissionsBoundaryForPermissionSet` | Returns the AWS managed or customer managed IAM policy configured as a permission-set permissions boundary. |
| `PutInlinePolicyToPermissionSet` | Creates or replaces the inline policy. |
| `PutPermissionsBoundaryToPermissionSet` | Attaches an AWS managed or customer managed IAM policy as the permissions boundary for a permission set. |
| `ListAccountAssignments` | Lists account assignments with AWS-compatible pagination. |
| `ListAccountAssignmentsForPrincipal` | Lists the AWS account and permission set assignments for a user or group, with AccountId filtering and AWS-compatible pagination. |
| `ProvisionPermissionSet` | Provisions a permission set to one AWS account or refreshes all previously provisioned accounts, returning an AWS-compatible provisioning status. |
| `DescribePermissionSetProvisioningStatus` | Describes a persisted permission-set provisioning request by its AWS-compatible UUID request identifier. |
| `ListPermissionSetProvisioningStatus` | Lists permission-set provisioning request metadata with optional operation-status filtering and AWS-compatible pagination. |
| `ListPermissionSetsProvisionedToAccount` | Lists permission sets provisioned to an AWS account, including current/stale provisioning status filters and AWS-compatible pagination. |
| `ListAccountsForProvisionedPermissionSet` | Lists AWS accounts where a permission set is provisioned, including current/stale provisioning status filters and AWS-compatible pagination. |
| `CreateAccountAssignment` | Creates an account assignment and operation record. |
| `DeleteAccountAssignment` | Deletes an account assignment and returns a persisted deletion operation status. |
| `DescribeAccountAssignmentCreationStatus` | Describes account-assignment creation status. |
| `ListAccountAssignmentCreationStatus` | Lists account-assignment creation request metadata with optional operation-status filtering and AWS-compatible pagination. |
| `DescribeAccountAssignmentDeletionStatus` | Describes a persisted account-assignment deletion request by its AWS-compatible UUID request identifier. |
| `ListAccountAssignmentDeletionStatus` | Lists account-assignment deletion request metadata with optional operation-status filtering and AWS-compatible pagination. |
<!-- floci:actions:end -->

State is isolated by caller account through Floci storage.

## Provisioned IAM roles

`ProvisionPermissionSet` and `CreateAccountAssignment` create a real IAM role in the target
account, named `AWSReservedSSO_<permission-set-name>_<unique-suffix>`. Its path is
`/aws-reserved/sso.amazonaws.com/<instance-region>/`, with the region omitted for `us-east-1`.
The role carries the permission set's AWS managed policies, customer managed policies,
inline policy, permissions boundary and session duration. Customer managed policies and
customer managed boundaries must already exist in the target account with the referenced
path and name; policy names are matched without regard to case. They are never copied
from the administering account.

Editing a permission set marks its provisioned copies stale. Explicit reprovisioning updates
the role without changing its ARN or role ID, removes policies no longer configured, and
preserves the previous role configuration if that account's desired policies cannot be
validated. A missing policy or invalid inline document reports a `FAILED` provisioning or
assignment operation with a failure reason. What makes an inline document invalid is the reading IAM
gives it, the role being where it lands: `PutInlinePolicyToPermissionSet` holds the document to its
size and its non-whitespace quota, as AWS documents a syntax error there, and the policy language's
own values are read when the document is applied, so one naming an action that no vendor prefaces, a
resource that is neither an ARN nor `*`, an effect the language does not define or a version it does
not publish is attached and then reported in that failure reason. See
[IAM](iam.md#inline-policies) for the sentences each clause is refused with. A permission set keeps
whatever document it was attached, so one stored before a clause was read reports that failure
reason on its next provisioning, refresh or assignment rather than when it was attached, and
provisions again once the document is replaced. Failed assignment creation leaves no assignment.
`ALL_PROVISIONED_ACCOUNTS` refreshes the permission set's currently provisioned accounts;
an operation can fail after an earlier account was refreshed.

Removing the final assignment for a permission set in an account deletes its generated role.
Deleting a permission set or its Identity Center instance also removes its tracked roles.
A later assignment creates a role with a new suffix. A role is tracked by the name its ARN
gives: IAM refuses the account any change to a role Identity Center made, as the
[IAM](iam.md#iam-identity-center-roles) page sets out, so the role of that name is the one
Identity Center made, and reprovisioning, the portal and cleanup all act on it. A role stored
before IAM marked the roles Identity Center makes is marked at startup when a provisioning stored
then names its ARN, and its role ID while the record still holds one, so assignments made before
then keep issuing portal credentials.

The local access portal issues credentials for this role after checking the user's assignments.
The role trusts Identity Center's SAML provider, `AWSSSO_<instance-id>_DO_NOT_DELETE`, for
`sts:AssumeRoleWithSAML`, as AWS's do. The provider itself is not created in the account, and
signing in through it is not implemented. Changing these roles in IAM is refused, as on AWS:
"These roles can only be modified from the IAM Identity Center Administrator console".
State saved before role provisioning was supported must be explicitly reprovisioned before
the portal can issue credentials for it.

See [AWS permission-set role names and lifecycle](https://docs.aws.amazon.com/singlesignon/latest/userguide/referencingpermissionsets.html)
and [AWS customer managed policy requirements](https://docs.aws.amazon.com/singlesignon/latest/userguide/howtocmp.html).

## CloudFormation

`AWS::SSO::Instance` creates an account instance through `CreateInstance` in the stack's account and Region. `Ref` and `Fn::GetAtt InstanceArn` return the instance ARN; `IdentityStoreId`, `OwnerAccountId` and `Status` are also available. An update renames the instance through `UpdateInstance` and brings its tags to the template's set; a template that drops `Name` keeps the current name. A failed update puts the previous `Name` and `Tags` back. Deleting the stack deletes the instance.

## AWS-compatible failures and state

Permission-set names, ARNs, session durations, managed-policy ARNs, inline-policy sizes, account IDs, principal types, pagination, and duplicate assignments are validated before state is changed. Missing resources return `ResourceNotFoundException`; duplicate or incompatible state returns `ConflictException`; invalid input returns `ValidationException`; enforced local limits return `ServiceQuotaExceededException`.

Account-assignment creation returns an operation record that can be read with `DescribeAccountAssignmentCreationStatus`. Provider-side `InternalServerException` and `ThrottlingException` are part of the AWS model but are not injected artificially by Floci.

See the [AWS SSO Admin API Reference](https://docs.aws.amazon.com/singlesignon/latest/APIReference/welcome.html).
