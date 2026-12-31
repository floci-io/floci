# Amazon Cognito Identity

**Protocol:** JSON 1.1 (`X-Amz-Target: AWSCognitoIdentityService.<Action>`)
**Endpoint:** `http://localhost:4566/` (SigV4 service `cognito-identity`)

Cognito Identity is the federated identity pool API, distinct from the Cognito user pool
API (`cognito-idp`, documented in [Cognito](cognito.md)). Floci emulates the identity pool
management plane, its identities (`GetId`, `ListIdentities`) with the logins linked to them, and their
OpenID tokens (`GetOpenIdToken`, `GetOpenIdTokenForDeveloperIdentity`).

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateIdentityPool` | Create a pool; returns the whole pool including tags |
| `DescribeIdentityPool` | Read a pool by id |
| `UpdateIdentityPool` | Replace a pool's configuration wholesale |
| `DeleteIdentityPool` | Delete a pool |
| `ListIdentityPools` | Page through pools, ordered by pool id |
| `SetIdentityPoolRoles` | Set the authenticated/unauthenticated roles and role mappings |
| `GetIdentityPoolRoles` | Read the roles and role mappings |
| `TagResource` | Add tags to a pool by ARN |
| `UntagResource` | Remove tags from a pool by ARN |
| `ListTagsForResource` | List a pool's tags |
| `SetPrincipalTagAttributeMap` | Map principal tags to user attributes for one provider |
| `GetPrincipalTagAttributeMap` | Read a provider's principal tag attribute map |
| `GetId` | Resolve or mint the identity id for a set of logins, or a new unauthenticated identity, linking the logins presented together |
| `DescribeIdentity` | Read an identity: its dates and the providers it has a login of |
| `ListIdentities` | Page through the identities of a pool, newest first |
| `DeleteIdentities` | Delete up to 60 identities and their logins |
| `LookupDeveloperIdentity` | Page through the developer users of an identity, or find the identity of one |
| `MergeDeveloperIdentities` | Move the logins of one developer user's identity to another's and disable it |
| `UnlinkDeveloperIdentity` | Unlink a developer user from its identity |
| `UnlinkIdentity` | Unlink the logins of public providers from an identity |
| `GetOpenIdToken` | Issue a 10-minute OpenID token to a guest, or to a member that presents one of its logins |
| `GetOpenIdTokenForDeveloperIdentity` | Mint or reuse an identity id and return an RS512-signed OIDC JWT for a developer identity |
<!-- floci:actions:end -->

Pool ids use the AWS `<region>:<uuid>` format (`us-east-1:0f4a...`), and pool ARNs the
documented `arn:aws:cognito-identity:<region>:<account>:identitypool/<poolId>` form, so
callers that parse either get the same structure they would from AWS.

`UpdateIdentityPool` takes the full `IdentityPool` shape and replaces the stored pool with
it: a member the caller omits is reset to its default rather than carried over, matching
the AWS behaviour ("if you don't provide a value for a parameter, Amazon Cognito sets it to
its default value"). Roles, role mappings and principal tag attribute maps are set by their
own operations, are not part of the `IdentityPool` shape, and survive the replace.

`TagResource` writes into the same store as `IdentityPoolTags`, so a tag added by ARN is
visible on the next `DescribeIdentityPool` and vice versa.

`GetIdentityPoolRoles` returns `Roles` and `RoleMappings` as empty maps before
`SetIdentityPoolRoles` has run, never as null, so a provider read that dereferences them
does not crash.

`GetOpenIdTokenForDeveloperIdentity` looks up or mints a `{region}:{uuid}` identity id for
the `(DeveloperProviderName, developerUserIdentifier)` pair (or reuses an explicit
`IdentityId`) and returns an RS512-signed OIDC JWT with `iss`, `aud`, `sub`, `amr`, `iat`,
`exp`, and (when `PrincipalTags` are supplied) `https://aws.amazon.com/tags` claims. Relying
parties can fetch the AWS-shaped OIDC discovery document and public signing keys from
`/.well-known/openid-configuration` and `/.well-known/jwks_uri`.

`GetOpenIdToken` is the basic (classic) flow. It returns a 10-minute token of the same kind, `amr` saying whether
the caller signed in and with which providers, and needs no AWS credentials. A guest gets one by its id alone, and a
member has to present one of its logins, with the same token checks as `GetId`. A login no identity holds is linked to
the identity. A guest presented with another identity's login is taken over by that identity, whose id is returned,
and a member takes over the identities that hold the other logins presented with its own. As on AWS, the call is
refused with `InvalidParameterException` in a pool with `AllowClassicFlow` set to false or with role mappings; a pool
that leaves `AllowClassicFlow` out allows it. A pool created before this was served has it stored as false and needs
an `UpdateIdentityPool`. `AssumeRoleWithWebIdentity` verifies these tokens and checks them
against the role's trust policy.

`GetId` returns the identity the logins resolve to, linking any login presented with it
that no identity holds yet, or mints a `{region}:{uuid}` identity holding them all. With no
login it mints a new unauthenticated identity on every call, and only in a pool with
`AllowUnauthenticatedIdentities`. It refuses, with AWS's codes and messages, and before linking anything:

- an empty or oversized provider name or login token (`ValidationException`);
- a login of the pool's developer provider (`InvalidParameterException`): its users sign in
  through `GetOpenIdTokenForDeveloperIdentity`, which takes the developer's credentials;
- a login of a user pool, or of one of the pool's OpenID Connect providers, that is not a
  signed OpenID Connect identity token, whose `iss` names another provider, or that has
  expired (`NotAuthorizedException`);
- a user pool login that the user pool did not sign, or with no `aud`, as an access token has
  none (`NotAuthorizedException`);
- a login of a provider the pool is not configured with, or a user pool login issued to an app
  client the pool's provider entries do not name (`NotAuthorizedException`);
- logins that resolve to two identities, or a second user of a provider the identity already
  holds (`ResourceConflictException`).

AWS makes those token checks whatever `ServerSideTokenCheck` says. A user pool provider entry
with it set also asks the user pool about the token on every call, and a token whose user has
been signed out globally since it was issued, or disabled, or deleted, is refused with
`NotAuthorizedException` (`Token is inactive`). The keys of an OpenID Connect provider are on
that provider's servers, which Floci asks only when IAM enforcement is on. Otherwise its tokens'
signatures go unchecked, a login of a social provider in `SupportedLoginProviders` is not checked at
all, and the `amr` of a token that `GetOpenIdToken` issues for either says `authenticated` all the same.

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` an identity's token opens a role, so `GetId`,
`GetOpenIdToken` and `UnlinkIdentity` hold a login to its provider and answer `NotAuthorizedException`:

- a login of an OpenID Connect provider needs the provider registered in IAM with the token's
  `azp`, or its `aud` where it sets no `azp`, among its client IDs (`Incorrect token audience`), and a signature of the keys the issuer publishes;
- a social login that is an OpenID Connect token, such as Google's, needs the issuer its provider name
  says, with or without `https://`, the app id the pool has for it as its `aud`, and a signature of the issuer's keys;
- any other login, such as a Facebook access token or a SAML assertion, still resolves to its identity
  in `GetId`, and `GetOpenIdToken` issues no token for it, as Floci cannot confirm whose it is.

A user pool's login may be keyed by the provider name AWS documents,
`cognito-idp.<region>.amazonaws.com/<user pool id>`, or by the `iss` of a Floci token without
its scheme; both name the same login, and logins of two users under the two names are refused
as two users of one provider. A login whose token carries no `sub`, such as a Facebook, Amazon
or Twitter access token or a SAML assertion, stands for its user by the token itself, as Floci
does not ask the provider whom it belongs to: the same token resolves to the same identity, and
a new token to a new one.

`ListIdentities` returns the pool's identities, guests included, newest first. `Logins` names
the providers an identity has a login of and is left out for a guest. Reading an identity
changes nothing, and linking a login to it or unlinking one moves `LastModifiedDate`. An
identity that has lost its last login is disabled: it is still described, with `DISABLED` in
its `Logins`, and `HideDisabled` leaves it out. An identity an earlier Floci linked to a login
is listed with its pool's creation date, because its own was not kept.

`DeleteIdentities` also forgets the identities' logins, so the next `GetId` with one of them
mints a new identity. Ids no identity has are passed over and `UnprocessedIdentityIds` is
empty, as on AWS. An id given twice fails with `InvalidParameterException`.

`LookupDeveloperIdentity` returns the developer users of an identity, or the identity of a
developer user. As on AWS, a call without `MaxResults` fails with `ValidationException`, and an
identity with no developer user, or a user no identity has, with `NotAuthorizedException`.

`MergeDeveloperIdentities` moves the logins of the destination user's identity to the source
user's, which is the one AWS keeps, and disables the other. It refuses two identities with users
of one public provider (`ResourceConflictException`) and more than 20 logins together
(`InvalidParameterException`).

`UnlinkDeveloperIdentity` unlinks one developer user, and `UnlinkIdentity` the logins of the
providers in `LoginsToRemove`, for a caller who presents a login of the identity, with the same
token checks as `GetId`. That login must be one of a public provider, and a developer provider in
`LoginsToRemove` is passed over: only `UnlinkDeveloperIdentity`, which takes AWS credentials,
unlinks a developer user. The next sign-in with an unlinked login makes a new identity. A user or
a provider that is not linked is passed over. `GetOpenIdTokenForDeveloperIdentity` with the
`IdentityId` of a disabled identity answers for the identity its user has now, or fails with
`NotAuthorizedException` when it has none.

## Not implemented

`GetCredentialsForIdentity`, the enhanced flow, is absent and returns `UnknownOperationException`. In the basic
(classic) flow an identity gets AWS credentials by passing the token of `GetOpenIdToken` to STS
[`AssumeRoleWithWebIdentity`](sts.md#web-identity-validation-irsa).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_COGNITOIDENTITY_ENABLED` | `true` | Enable or disable the service |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

aws cognito-identity create-identity-pool \
  --identity-pool-name my-pool \
  --allow-unauthenticated-identities

aws cognito-identity set-identity-pool-roles \
  --identity-pool-id us-east-1:... \
  --roles authenticated=arn:aws:iam::000000000000:role/authenticated

aws cognito-identity describe-identity-pool --identity-pool-id us-east-1:...

aws cognito-identity delete-identity-pool --identity-pool-id us-east-1:...
```
