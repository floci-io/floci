# Amazon Cognito Identity

**Protocol:** JSON 1.1 (`X-Amz-Target: AWSCognitoIdentityService.<Action>`)
**Endpoint:** `http://localhost:4566/` (SigV4 service `cognito-identity`)

Cognito Identity is the federated identity pool API, distinct from the Cognito user pool
API (`cognito-idp`, documented in [Cognito](cognito.md)). Floci emulates the identity pool
management plane, its identities (`GetId`, `ListIdentities`) with the logins linked to them, their
OpenID tokens (`GetOpenIdToken`, `GetOpenIdTokenForDeveloperIdentity`) and their AWS credentials
(`GetCredentialsForIdentity`).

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
| `GetCredentialsForIdentity` | Exchange an identity, with its logins, for temporary credentials of the role its pool gives it |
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
all, the claims of either choose the role and the tags of the credentials it gets, and the `amr` of a token that `GetOpenIdToken` issues for either says `authenticated` all the same.

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` an identity's token opens a role, so `GetId`,
`GetOpenIdToken` and `UnlinkIdentity` hold a login to its provider and answer `NotAuthorizedException`:

- a login of an OpenID Connect provider needs the provider registered in IAM with the token's
  `azp`, or its `aud` where it sets no `azp`, among its client IDs (`Incorrect token audience`), and a signature of the keys the issuer publishes;
- a social login that is an OpenID Connect token, such as Google's, needs the issuer its provider name
  says, with or without `https://`, the app id the pool has for it as its `aud`, and a signature of the issuer's keys;
- any other login, such as a Facebook access token, still resolves to its identity in `GetId`, and gets
  no token or credentials, as Floci cannot confirm whose it is. On its own it never resolves to the identity of a
  verified login of the same provider, and with enforcement on it has another identity than with it off.
  Presented with a login of another provider, it is linked to the same identity, as any login is.

The logins an identity holds when enforcement is turned on stay linked: the checks are for the logins presented
from then on.

A login of a SAML provider is keyed by the provider's ARN and is the assertion, base64-encoded. It is always checked,
as `AssumeRoleWithSAML` checks it, against the certificate IAM has for the provider, and stands for the user its
`NameID` names. One that does not hold fails with `NotAuthorizedException`. AWS takes an assertion once per operation;
Floci takes it again until it expires.

A user pool's login may be keyed by the provider name AWS documents,
`cognito-idp.<region>.amazonaws.com/<user pool id>`, or by the `iss` of a Floci token without
its scheme; both name the same login, and logins of two users under the two names are refused
as two users of one provider. A login whose token carries no `sub`, such as a Facebook, Amazon
or Twitter access token, stands for its user by the token itself, as Floci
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

## Credentials for an identity

`GetCredentialsForIdentity` is the enhanced flow: it answers a one-hour session of a role of the pool, named
`CognitoIdentityCredentials`, with no AWS credentials and whatever `AllowClassicFlow` says. It takes and links logins as
`GetOpenIdToken` does. An identity can also present the token the pool issued to it, under the issuer's name
(`cognito-identity.amazonaws.com`), as the only login: this is how a developer's user, whose token comes from
`GetOpenIdTokenForDeveloperIdentity`, gets its credentials.

A guest gets the pool's `unauthenticated` role and a member the `authenticated` one, unless the login's provider has a
role mapping:

- `Token` gives the role in the token's `cognito:preferred_role`, or the `CustomRoleArn` of the request when
  `cognito:roles` lists it;
- `Rules` gives the role of the first rule that matches the token's claims, or the `CustomRoleArn` when a matching rule
  gives it;
- when neither gives one, `AmbiguousRoleResolution` picks the `authenticated` role or denies the request.
  `SetIdentityPoolRoles` refuses a mapping that leaves it out.

A SAML user whose provider has no mapping gets the one role its assertion's
`https://aws.amazon.com/SAML/Attributes/Role` attribute gives with that provider, or the `CustomRoleArn` when it is one
of several. An assertion that gives none, or several with no `CustomRoleArn`, gets the `authenticated` role: AWS does
not document the second case. Rules and attribute maps read the assertion's attributes by their names.

When several logins have a mapping, Floci uses the first in the order of their provider names: AWS does not document
which one it takes.

STS opens the session with the pool's token, so the role's trust policy has to admit the identity as in
[`AssumeRoleWithWebIdentity`](sts.md#web-identity-validation-irsa). It is Cognito's own call: a trust policy that reads
`aws:SourceIp` never admits it, and CloudTrail records it with `cognito-identity.amazonaws.com` as its source. A role
that is missing, in another account, or that does not trust the identity fails with
`InvalidIdentityPoolConfigurationException`, and Floci logs what STS said.

A guest's session is limited by the two session policies AWS applies to one, the inline policy of the Cognito guide and
the managed `AmazonCognitoUnAuthedIdentitiesSessionPolicy`, so with IAM enforcement on it cannot call a service outside
them whatever its role allows. `tools/aws/fetch_cognito_guide.py` vendors the guide, from which these policies, the
request Cognito assumes the role with and its session's name `CognitoIdentityCredentials` are generated.

`SetPrincipalTagAttributeMap` turns claims of a login's token into tags of the session, which the role's trust policy has
to allow with `sts:TagSession`. With `UseDefaults` the tags are `client` (`aud`) and `username` (`sub`), and any
`PrincipalTags` sent beside it are ignored. `GetPrincipalTagAttributeMap` for a provider with no map fails with
`ResourceNotFoundException`.

The credentials of an identity cannot call this service's signed operations, such as `ListIdentityPools`, even when the
role allows them: they fail with `AccessDeniedException`.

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
