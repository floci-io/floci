# Cognito

**Protocol:** JSON 1.1 (`X-Amz-Target: AWSCognitoIdentityProviderService.*`)
**Endpoint:** `POST http://localhost:4566/`

Browser clients can call the Cognito JSON API after their origin is admitted by
`EXTRA_CORS_ALLOWED_ORIGINS` or `FLOCI_SECURITY_EXTRA_CORS_ALLOWED_ORIGINS`.
For example, set `EXTRA_CORS_ALLOWED_ORIGINS=http://localhost:3000` for a local frontend.
The default allow-list is empty. Unlisted origins receive no CORS headers, including on
preflights and on successful or failed Cognito responses.

The global CORS filter answers allowed preflights with 204 and supplies the allowed
origin and request headers, including `content-type`, `x-amz-target`, and `x-amz-user-agent`.
For allowed origins, Cognito responses also expose the AWS request ID and error headers.
Those names are merged with configured extra exposed headers and any existing exposed
headers, without duplicates that differ only in case. The global filter also controls
Private Network Access and explicit wildcard-origin configuration.
`FLOCI_SECURITY_DISABLE_CORS_HEADERS=true` disables CORS headers. Disabling the Cognito
service disables its extra exposed headers. S3 and API Gateway retain their existing CORS policies.

Floci serves pool-specific discovery and JWKS endpoints, plus a relaxed OAuth token endpoint, so local clients can mint and validate Cognito-like access tokens against RS256 signing keys.

When configured, `PreAuthentication`, `PostAuthentication` and `PreTokenGeneration` Lambda triggers
must succeed before authentication or token issuance completes. Function errors and malformed
responses return Cognito Lambda errors instead of issuing tokens without the trigger's claims. A
`PreSignUp` or `PreAuthentication` function that raises refuses the request with
`UserLambdaValidationException` and the message `<Trigger> failed with error <errorMessage>.`,
where `errorMessage` is taken verbatim from the function's error payload, as on AWS.

Sign-in by a disabled user fails with `NotAuthorizedException` (`User is disabled.`), as on AWS.

`AdminCreateUser`, `SignUp`, `AdminUpdateUserAttributes` and `UpdateUserAttributes` reject
`custom:` attributes that the user pool's schema does not declare with `InvalidParameterException`
and `Attribute does not exist in the schema.`. Declare custom attributes with `CreateUserPool`
or `AddCustomAttributes` before writing them. Validation runs before creating a user or changing
any attributes, so a rejected request does not save partial changes.

`NEW_PASSWORD_REQUIRED` responses, including custom SRP flows and administrative responses, also
validate custom attributes before changing the password or consuming the challenge session. An
undeclared attribute leaves both unchanged, so the client can correct the attributes and retry.

`sub` and `identities` cannot be written or deleted: `UpdateUserAttributes`, `DeleteUserAttributes`,
`AdminUpdateUserAttributes`, `AdminDeleteUserAttributes` and `SignUp` refuse them with `InvalidParameterException`
and `Cannot modify the non-mutable attribute sub` (or `identities`). A `NEW_PASSWORD_REQUIRED` response that names
one of them is refused the same way, before the password is changed or the challenge session is consumed. AWS
records that answer for `DeleteUserAttributes` and `sub`; Floci gives the same answer to the other operations and
for `identities`, which AWS documents as not directly changeable without naming an error. `AdminLinkProviderForUser`
and a federated sign-in add to `identities`. `AdminCreateUser` and a migration trigger may give a new user a `sub`
that no user of the pool has, but not one that a user of the pool already has. The same holds for each identity,
a provider and a user ID, in `identities`.

`CreateUserPool` supports overriding several values using user-pool tags **only** at creation time:
* `floci:override-id`, to pin the resulting `UserPool.Id`. Because a pinned id is caller-chosen it can be reused, which AWS never does. `DeleteUserPool` therefore deletes everything the pool owns (users, groups, app clients, resource servers, revoked token records and outstanding verification codes) so a pool recreated on the same id starts empty rather than inheriting the deleted pool's password hashes and client secrets.
* `floci:override-cognito-client-id`
  * set to `use-name` to use the client name as client ID.
  * set to `append-to-name:-somestring` to append a string to the client name to be used as client ID.
  * set to `prepend-to-name:somestring-` to prepend a string to the client name to be used as client ID.
* `floci:override-cognito-client-secret`, to set the secret for all clients created in this userpool.  

Floci strips reserved `floci:*` tags from stored and returned `UserPoolTags` on both create and update paths, so the tag namespace acts as an input-only control channel and is never persisted as user-visible metadata.

Standalone `TagResource` rejects reserved `floci:*` keys. `ListTagsForResource` and `UntagResource` operate on the persisted user-pool tag map.

An action given a user pool ID that does not resolve returns `ResourceNotFoundException` with the live service's wording, `User pool <poolId> does not exist.`, so tooling that matches Cognito error text behaves the same way locally.

`CreateUserPoolClient` and `UpdateUserPoolClient` store `AuthSessionValidity` in minutes,
and `DescribeUserPoolClient` returns it. Values must be integers from 3 through 15.
New clients default to 3 minutes, and an update that omits the field resets it to 3.
An explicit JSON `null` behaves as an omitted field. Wrong JSON types or numbers
outside the 32-bit integer range return `SerializationException`. Integer durations
outside 3 through 15 return `InvalidParameterException` with Cognito's constraint-error
format. Validation runs before pool or client lookup.

## Supported Actions

### User Pools

| Action | Description |
|--------|-------------|
| CreateUserPool | Creates a local user pool, applying supported `floci:*` creation-time overrides from tags. |
| DescribeUserPool | Returns the stored user pool configuration. |
| ListUserPools | Lists local user pools visible in the request region, ordered by pool id. Returns up to `MaxResults` pools (1 to 60, required) and a `NextToken` while more remain. |
| UpdateUserPool | Updates mutable user pool settings and persisted user-pool tags. |
| DeleteUserPool | Deletes a local user pool and everything it owns: users, groups, app clients, resource servers, identity providers, revoked tokens and verification codes. Refused with `InvalidParameterException` while `DeletionProtection` is `ACTIVE` (switch it to `INACTIVE` with `UpdateUserPool` first, as on AWS) or while a domain is still configured. |
| GetUserPoolMfaConfig | Returns the pool's MFA mode and, once configured, its software-token, SMS and email MFA, and passkey (`WebAuthnConfiguration`) settings. |
| AddCustomAttributes | Adds 1 to 25 attributes to a user pool's schema, prefixing each name with `custom:`, or `dev:` for a `DeveloperOnlyAttribute`, and rejecting a name the schema already has. |
| SetUserPoolMfaConfig | Sets `MfaConfiguration` (`OFF`/`ON`/`OPTIONAL`) and `SoftwareTokenMfaConfiguration`. An absent `MfaConfiguration` means `OFF`, and turning MFA off drops the factor configuration with it. Validation follows the live service: `OFF` alongside a software-token, email or SMS factor is rejected, and `ON`/`OPTIONAL` with none of those three is rejected, in both cases on the member being present, not on its `Enabled` value. `WebAuthnConfiguration` sits outside both rules, as it does in AWS, and is stored: see [Passkeys](#passkeys). A request without it keeps the stored one. `SmsMfaConfiguration` and `EmailMfaConfiguration` are stored and offer SMS and email MFA (see [SMS and email MFA](#sms-and-email-mfa)); `SmsMfaConfiguration` also sets the pool's `SmsAuthenticationMessage` and `SmsConfiguration`. |

Email that Cognito sends to users, such as verification codes, goes through Floci's SES (readable
at `/_aws/ses`) from the sender the pool's `EmailConfiguration` names:

- With `EmailSendingAccount` `DEVELOPER`, `From` when it is set, as an address or a sender name
  with an address, otherwise the address of the `SourceArn` identity.
- With `COGNITO_DEFAULT`, the address of the `SourceArn` identity. AWS offers a sender name in
  `From` only with `DEVELOPER`.
- When the `SourceArn` identity is a domain, `From` gives the address.
- Otherwise `no-reply@verificationemail.com`.

A configured sender is used only when SES has verified it for the pool. The `SourceArn` must name
an identity in the user pool's partition and account that SES has verified in the `SourceArn`
Region (the pool's Region when the ARN has `*` there), and a `From` that gives the sender must be a
single mailbox at that email address (matched case-sensitively, as SES matches email address
identities) or in that domain or one of its subdomains. Otherwise the email goes from
`no-reply@verificationemail.com` and Floci logs a warning. Verify the identity first with
`VerifyEmailIdentity` or `CreateEmailIdentity`, or as a domain whose DKIM records are in Route 53.
When `From` has a sender name, the captured message keeps it in `Source`, and its `ReturnPath`,
which the SMTP relay uses as the envelope sender, is the bare address.

A pool created or updated with `COGNITO_DEFAULT`, or with no `EmailSendingAccount` (its default),
and a `SourceArn` must name an identity in one of the SES Regions the Amazon Cognito developer
guide's Regions table gives the pool's Region.
Where the table marks a second alternate Region, the guide's
`arn:${Partition}:ses:*:${Account}:identity/${IdentityName}` form stands for the identity in each
of them. Otherwise the request fails with `InvalidParameterException`, naming those Regions. With
IAM enforcement on, the sending authorization policy of each identity must also allow the
service principal the guide gives the pool's Region `ses:SendEmail` and `ses:SendRawEmail` for
the pool (`aws:SourceArn`) and its account (`aws:SourceAccount`). That principal is
`email.cognito-idp.amazonaws.com`, or `cognito-idp.<region>.amazonaws.com` in an alternate
Region. Otherwise the request fails with `InvalidEmailRoleAccessPolicyException` and the pool is
left as it was.

Differences from AWS: Floci accepts an unverified `SourceArn` when a pool is created or updated,
where AWS fails with `InvalidParameterException`. It does not check the policy that an identity
needs with `DEVELOPER` in an alternate Region. A policy that names any Region's
`cognito-idp.<region>.amazonaws.com`, or `cognito-idp.amazonaws.com`, counts as naming the
pool's alternate Region principal. Floci sends in the user pool's Region rather than the
`SourceArn` Region, and does not apply `ReplyToEmailAddress` or `ConfigurationSet`.

### User Pool Tags

| Action | Description |
|--------|-------------|
| TagResource | Adds user-visible tags to a user pool and rejects reserved `floci:*` tag keys. |
| UntagResource | Removes tags from a user pool's persisted tag map. |
| ListTagsForResource | Returns the persisted user-pool tags. |

### User Pool Clients

| Action | Description |
|--------|-------------|
| CreateUserPoolClient | Creates an app client for a user pool, including optional generated secret handling. Register custom OAuth scopes on a resource server in the pool before assigning them to a client. Create and update requests that specify an undefined scope return `ScopeDoesNotExistException`, including when an update resubmits a previously assigned scope. |
| DescribeUserPoolClient | Returns the stored app client configuration. |
| ListUserPoolClients | Lists app clients for a user pool, ordered by client id. Returns up to `MaxResults` clients (1 to 60; 60 when omitted) and a `NextToken` while more remain. |
| UpdateUserPoolClient | Updates an app client's settings. As on AWS, a setting the request omits is reset to its default, the one a new client gets. An omitted `ClientName` keeps the client's name, since the API documents no default for it. |
| DeleteUserPoolClient | Deletes an app client from a user pool. |
| AddUserPoolClientSecret | Adds a client secret to an app client, up to 2. A supplied `ClientSecret` must be 24 to 64 word characters; without one Floci generates the secret and returns its value. While a client has two, each request that has to prove the client's secret can use either, as on AWS. A client created without a secret has one from then on, and its requests need it; AWS takes the call only for a client created with a secret. |
| ListUserPoolClientSecrets | Lists an app client's client secrets, without their values. |
| DeleteUserPoolClientSecret | Deletes one of an app client's client secrets. The client's only secret cannot be deleted. Requests that have to prove the client's secret then need the one that stays, also after the secret that the client was created with is deleted. |

### Resource Servers

| Action | Description |
|--------|-------------|
| CreateResourceServer | Registers a resource server and scopes for a user pool. |
| DescribeResourceServer | Returns a registered resource server. |
| ListResourceServers | Lists resource servers for a user pool, ordered by identifier. Returns up to `MaxResults` servers (1 to 50; 50 when omitted) and a `NextToken` while more remain. |
| UpdateResourceServer | Updates a resource server's name and scopes. |
| DeleteResourceServer | Deletes a resource server from a user pool. |

### Identity Providers

| Action | Description |
|--------|-------------|
| CreateIdentityProvider | Registers a federated identity provider on a user pool. |
| DescribeIdentityProvider | Returns a registered identity provider. |
| ListIdentityProviders | Lists a user pool's providers as name/type/date summaries, ordered by provider name. Returns up to `MaxResults` providers (0 to 60; 60 when omitted or 0) and a `NextToken` while more remain. |
| UpdateIdentityProvider | Updates a provider's details, attribute mapping or identifiers. |
| DeleteIdentityProvider | Deletes an identity provider from a user pool. |

Providers can be used for generic OIDC and Google authorization-code sign-in. Floci routes the
AWS-shaped `/oauth2/authorize` and `/oauth2/idpresponse` endpoints to the configured local
OIDC provider, exchanges the returned code, provisions or reconciles the federated user,
and issues a Cognito authorization code for the registered callback.

A user's first sign-in through a provider runs the pool's pre sign-up trigger with triggerSource
`PreSignUp_ExternalProvider` before the user is created, with the attributes mapped from the provider as
`userAttributes` and the app client as `callerContext.clientId`. `autoVerifyEmail` and `autoVerifyPhone`
mark the new user's email and phone number verified, and the user is `EXTERNAL_PROVIDER` whatever
`autoConfirmUser` says. When the pool uses that email or phone number as an alias and another user holds it
verified, the alias moves to the new user and the other user's attribute is marked unverified, as on AWS. The function can link the identity to an existing user with
`AdminLinkProviderForUser`, and the sign-in then lands on that user without creating one. A function error
refuses the sign-in and creates no user: the browser goes back to the callback URL with `error_description`
`PreSignUp failed with error <errorMessage>.` and `error` `invalid_request`. Later sign-ins don't run the
trigger, and a sign-in that overlaps the identity's first one waits for it and then signs in to the user it
created or linked.

This flow supports `ProviderType=OIDC`, `ProviderType=Google` and `ProviderType=SAML` (see
[SAML sign-in](#saml-sign-in)). Facebook, Login with Amazon and SignInWithApple are not
implemented. The pool's own users sign in through managed login instead (see
[Managed login](#managed-login)).

#### Identity provider endpoint addresses

During OIDC and Google sign-in, Floci itself requests the provider's token endpoint
(`token_url`), its userinfo endpoint (`attributes_url`) and, with a Google issuer override, its
discovery document. On AWS those requests come from Cognito's own network, so Floci keeps them
from reaching addresses that only make sense on the machine Floci runs on:

- An endpoint whose host is, or resolves to, a link-local or instance-metadata address
  (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`, and their IPv4-mapped forms) is refused with
  `InvalidParameterException`, which `/oauth2/idpresponse` answers as `invalid_request`.
- Loopback and private addresses stay reachable, so a local identity provider (Keycloak, dex,
  a mock OIDC server, a neighbouring container) keeps working. No setting refuses them.
- A redirect from any of these endpoints is not followed: configure the endpoint's final URL.
- Floci connects to the address it checked, over HTTP and HTTPS alike, so a name that answers
  differently on a second lookup cannot lead the request elsewhere.
- An endpoint URL with user info (`https://user:password@host/...`) is refused.
- Each request has 15 seconds to complete, and an answer whose body is larger than 1 MiB fails
  sign-in rather than being cut short.

#### SAML sign-in

Register a SAML 2.0 provider with its metadata document in `ProviderDetails.MetadataFile`,
enable it in the app client's `SupportedIdentityProviders`, and pass
`identity_provider=<ProviderName>` with `response_type=code` to `/oauth2/authorize`. Floci sends
the browser to the provider's `SingleSignOnService` with the HTTP-Redirect binding, carrying an
unsigned `AuthnRequest` and a `RelayState`. The request's issuer is the pool's service provider
entity ID, `urn:amazon:cognito:sp:<userPoolId>`.

The provider posts its response (HTTP-POST binding) to the pool's assertion consumer service:
`<base-url>/cognito-idp/saml2/idpresponse`, or `https://<domain>/saml2/idpresponse` on a custom
user pool domain. Floci accepts the response when:

- the `Response` or its `Assertion` carries an enveloped signature that verifies with one of the
  signing certificates in the metadata, each tried in turn, and the status is `Success`. As on
  AWS, a signature carrying a `ds:Object` is refused,
- the `Response` answers the `AuthnRequest` Floci sent (`InResponseTo`),
- the assertion's `Issuer` is the metadata's `entityID`, one of its `Audience` values is the pool's
  entity ID, and it is within its `Conditions` window (`NotBefore` / `NotOnOrAfter`) give or take
  five minutes,
- a bearer `SubjectConfirmation` names the assertion consumer service as its `Recipient` and
  answers the `AuthnRequest` (`InResponseTo`), so an assertion signed on its own stays tied to the
  request it answers.

Every element these checks and the user's attributes come from is read from its parent's own
children, never from deeper, so nothing placed inside a signature, which the digest leaves out,
is read. As on AWS, the response's `Destination` and the confirmation's `NotOnOrAfter` are not
checked.
A response that fails redirects to the client's callback with `error=server_error`, an
`error_description` worded as AWS words it (for example `Invalid SAML response received: SAML
Response signature is invalid. `), and the request's `state`.

It then reconciles the user its `NameID` identifies, named `<ProviderName>_<NameID>` (the whole
name in lower case in a case-insensitive pool), maps attributes by their SAML `Name` through
`AttributeMapping`, and redirects to the client's callback with a Cognito authorization code. An
attribute with several values is mapped as AWS maps it: in square brackets, separated by `, `,
each value percent-encoded except for letters, digits, spaces and `. - * _`, as in
`[admins, read only]`. The `identities` attribute records `providerType` `SAML` and the
provider's entity ID as `issuer`. An identity added by `AdminLinkProviderForUser` keeps a null
`issuer` after a sign-in, as on AWS.

An unknown or already used `RelayState` is answered with a 400 JSON error, where AWS redirects to
its own error or sign-in page.

Not implemented: IdP-initiated sign-in (`IDPInit`), signed requests (`RequestSigningAlgorithm`),
encrypted assertions (`EncryptedResponses`), SAML sign-out (`IDPSignout`, `/saml2/logout`),
`MetadataURL`, and `idp_identifier`.

#### Google sign-in

Register a Google provider with `client_id`, `client_secret`, and `authorize_scopes` in
`ProviderDetails`, for example `openid email profile`. Enable `Google` in the app client's
`SupportedIdentityProviders`, then pass `identity_provider=Google` to `/oauth2/authorize`.
Floci uses Google's authorization endpoint at `https://accounts.google.com/o/oauth2/v2/auth`,
token endpoint at `https://oauth2.googleapis.com/token`, and OIDC userinfo endpoint at
`https://openidconnect.googleapis.com/v1/userinfo`.

The redirect URI to register with Google is `<base-url>/cognito-idp/oauth2/idpresponse`
(or `https://<domain>/oauth2/idpresponse` on a custom user pool domain). Google accepts
plain HTTP redirect URIs only for `localhost`.

Google users receive usernames of the form `Google_<sub>`. Repeated sign-ins reconcile the same
user. `AttributeMapping` maps userinfo claims such as `email`, `email_verified`, `name`,
`given_name`, `family_name`, `picture`, and `sub` to user pool attributes. The `identities`
attribute records `providerName` and `providerType` as `Google`.

For an offline test provider, set `floci.services.cognito.google-issuer` or
`FLOCI_SERVICES_COGNITO_GOOGLE_ISSUER` to its issuer URL. The default is
`https://accounts.google.com`. When overridden, Floci resolves the authorization, token, and
userinfo endpoints from `<issuer>/.well-known/openid-configuration` during sign-in. The discovery
document must return the configured `issuer` and all three endpoints, and is fetched without
following redirects. Local test issuers may
use HTTP. Google endpoint overrides in `ProviderDetails` are not used: endpoint selection is
controlled by the server configuration.

Two deliberate divergences from AWS in identity provider registration:

- **No create-time validation of `ProviderDetails`.** AWS resolves an OIDC provider's
  `oidc_issuer` discovery document while handling `CreateIdentityProvider`, and rejects
  the call when it is unreachable. Floci stores `ProviderDetails` opaquely and makes no
  outbound request, so it also does not enforce the per-provider-type required keys.
- **No injected provider defaults.** AWS adds keys such as
  `attributes_url_add_attributes` to an OIDC provider's stored details; Floci returns
  only what was supplied, including for Google. Effective Google endpoints are resolved
  during sign-in and are not added to the stored `ProviderDetails`.

`AttributeMapping` and `IdpIdentifiers` follow AWS's update semantics: a member the
request omits is left unchanged, and an explicitly empty map or list is what clears it.
`IdpIdentifiers` is echoed by `CreateIdentityProvider` and `UpdateIdentityProvider` only
when the request supplied it, whatever the stored value, while `DescribeIdentityProvider`
always returns it.

### User Pool Domains

| Action | Description |
|--------|-------------|
| CreateUserPoolDomain | Creates a Cognito prefix domain, or a custom domain when `CustomDomainConfig.CertificateArn` is given. As on AWS, the certificate must exist in ACM in us-east-1 with status `ISSUED`; the domain is listed under the certificate's `InUseBy` until it is deleted. |
| DescribeUserPoolDomain | Returns a domain's description, including `CloudFrontDistribution` for custom domains. |
| UpdateUserPoolDomain | Replaces a custom domain's certificate or changes the managed login version in place. The domain keeps its `CloudFrontDistribution`, and its `InUseBy` entry moves to the new certificate. |
| DeleteUserPoolDomain | Deletes a domain from its user pool. |

#### Custom domains

A domain created with `CustomDomainConfig` answers the OAuth endpoints on that host, as on AWS:

```
GET  https://auth.example.localhost.floci.io/oauth2/authorize
GET  https://auth.example.localhost.floci.io/oauth2/idpresponse
POST https://auth.example.localhost.floci.io/saml2/idpresponse
POST https://auth.example.localhost.floci.io/oauth2/token
POST https://auth.example.localhost.floci.io/oauth2/revoke
GET  https://auth.example.localhost.floci.io/oauth2/userInfo
POST https://auth.example.localhost.floci.io/oauth2/userInfo
GET  https://auth.example.localhost.floci.io/login
POST https://auth.example.localhost.floci.io/login
GET  https://auth.example.localhost.floci.io/logout
GET  https://auth.example.localhost.floci.io/confirmUser
```

Requests are matched on the `Host` header, so the name must resolve to Floci (any
`*.localhost.floci.io` does) and, for `https`, TLS must be enabled. The domain pins its user pool and
the account that created it, since these requests carry no AWS credential: a `client_id` from
another pool is refused with `invalid_client`, and an access token issued by another pool with
`invalid_token`. Domain names are unique across all accounts, as on AWS. The pool's `openid-configuration` advertises the custom-domain
URLs when one exists. Prefix domains (`<prefix>.auth.<region>.amazoncognito.com`) are stored but not
routed, since that hostname never reaches Floci. The paths `/login`, `/signup`, `/confirm`,
`/forgotPassword`, `/confirmforgotPassword`, `/logout` and `/confirmUser` are served at the root
only on a custom-domain host. On Floci’s own host, prefix these paths with `/cognito-idp`.
On a custom-domain host, any other path under `/oauth2/` is answered with AWS's JSON 404, and a
served path called with a method it does not serve with an empty 405 whose `Allow` header lists
the methods it does serve. HEAD is answered as GET, as on AWS, except on `/logout`, which AWS
refuses rather than sign the browser out. AWS answers `GET /oauth2/token` with its managed login
error page instead; Floci answers 405.

With TLS enabled, a custom domain (`CustomDomainConfig` set) is added to Floci's server
certificate as soon as it is created, so `https://<domain>` verifies without a restart; see
[TLS](../configuration/tls.md) for the accepted suffixes. A prefix domain is served under
`amazoncognito.com` on AWS, not by Floci, and is left alone.

Custom domains are not available in AWS GovCloud (US)
([GovCloud guide](https://docs.aws.amazon.com/govcloud-us/latest/UserGuide/govcloud-cog.html)), in
the AWS European Sovereign Cloud
([EUSC guide](https://docs.aws.eu/esc/latest/userguide/cognito.html)) or in the China Regions, where
user pools are not available
([China Cognito guide](https://docs.amazonaws.cn/en_us/aws/latest/userguide/cognito.html)) and
CloudFront does not take ACM certificates
([China CloudFront guide](https://docs.amazonaws.cn/en_us/aws/latest/userguide/cloudfront.html)). So
`CreateUserPoolDomain` and `UpdateUserPoolDomain` refuse a `CustomDomainConfig` in a GovCloud, EUSC
or China region with `InvalidParameterException`. Prefix domains work there. See
[AWS Partitions](../configuration/partitions.md).

### Log Delivery

| Action | Description |
|--------|-------------|
| SetLogDeliveryConfiguration | Replaces a user pool's log delivery configuration. |
| GetLogDeliveryConfiguration | Returns a user pool's log delivery configuration. |

`LogLevel` accepts `ERROR` or `INFO`, and `EventSource` accepts `userNotification` or
`userAuthEvents`. `LogConfigurations` holds at most 2 entries, and an event source may
appear only once across them. Each entry must name a destination:
`CloudWatchLogsConfiguration`, `FirehoseConfiguration` or `S3Configuration`, and a request
that omits one is rejected the way AWS rejects it. `Set` replaces the whole list rather
than merging, so an empty `LogConfigurations` is what clears it, and `Get` always returns
the member, as `[]` when nothing is configured.

The length and enum checks run before the pool is looked up, so an oversized or malformed
request naming a pool that does not exist reports the request problem rather than
`ResourceNotFoundException`, and every violation of them is reported in one message.

Floci stores the configuration and never delivers anything to the destination: the log
group, delivery stream or bucket is not written to, and is not required to exist. Two
further divergences, both deliberate:

- **No pricing-tier gate.** AWS refuses `userAuthEvents` on a pool in the `ESSENTIALS`
  tier with `FeatureUnavailableInTierException`; Floci accepts either event source
  whatever `UserPoolTier` says.
- **No destination validation.** AWS checks the ARN it is handed; Floci stores it as
  given.

### Admin User Management

| Action | Description |
|--------|-------------|
| AdminCreateUser | Creates a user and sends the invitation, or with `MessageAction` `RESEND` gives an existing `FORCE_CHANGE_PASSWORD` user a new temporary password and sends the invitation again. See [AdminCreateUser invitations](#admincreateuser-invitations). Creating a user invokes the pre sign-up trigger with triggerSource `PreSignUp_AdminCreateUser`, the request's `ValidationData` and `ClientMetadata`, and `callerContext.clientId` `CLIENT_ID_NOT_APPLICABLE`. A trigger error refuses the user with `UserLambdaValidationException`, and its `autoConfirmUser`, `autoVerifyEmail` and `autoVerifyPhone` are ignored, as on AWS. |
| AdminGetUser | Returns a user's stored attributes and status, and the MFA settings (`UserMFASettingList`, `PreferredMfaSetting`) once any is turned on. |
| AdminListUserAuthEvents | Lists a user's recorded sign-in events, newest first, `MaxResults` 0 to 60 (0 or absent means 60) with an opaque `NextToken`. Requires threat protection as AWS does: a pool with `UserPoolTier` `PLUS` and `UserPoolAddOns.AdvancedSecurityMode` `AUDIT` or `ENFORCED`, otherwise `UserPoolAddOnNotEnabledException`. Floci stores `AdvancedSecurityMode` on any pool, and does not reject it on a non-`PLUS` pool at `CreateUserPool` or `UpdateUserPool`; such a pool just has no events. Only sign-ins made while the pool qualifies are recorded, for a user that exists, through `InitiateAuth` or `AdminInitiateAuth` with `USER_PASSWORD_AUTH`, `ADMIN_USER_PASSWORD_AUTH`, `ADMIN_NO_SRP_AUTH` or `USER_SRP_AUTH`. `CUSTOM_AUTH`, `USER_AUTH`, refresh, managed login, federated sign-in and passwordless sign-in record nothing, except when their address is [blocked](#threat-protection-settings). Every event has `EventType` `SignIn`. A wrong password (or SRP proof) is `Fail` with `Password` `Failure`. A right password that gets tokens at once is `Pass` with `Password` `Success`. A right password followed by a challenge (`NEW_PASSWORD_REQUIRED`, `SMS_MFA`, `EMAIL_OTP`, `SOFTWARE_TOKEN_MFA`, `SELECT_MFA_TYPE`, `MFA_SETUP`) is `InProgress`, and becomes `Pass` when the challenges end in tokens, with `Mfa` `Success` added when an MFA code was verified. A wrong MFA code leaves the event `InProgress`, as does an abandoned challenge. Floci does no risk evaluation and captures no device or location data, so `EventRisk` (`RiskDecision` `Block`) and `EventContextData` (`IpAddress`) are returned only for a sign-in from a blocked address, which is `Fail` without a challenge. `EventFeedback` (`FeedbackValue`, `Provider`, `FeedbackDate`) appears once `AdminUpdateAuthEventFeedback` has rated the event. `SignUp`, `ForgotPassword`, `PasswordChange` and `ResendCode` events are not recorded. Events are removed with the user (`AdminDeleteUser`, `DeleteUser`) or the pool. |
| AdminUpdateAuthEventFeedback | Records `FeedbackValue` (`Valid` or `Invalid`) on one of the user's sign-in events, which `AdminListUserAuthEvents` then returns as the event's `EventFeedback` with `Provider` `Admin`. Rating the event again replaces the value. Needs threat protection, as `AdminListUserAuthEvents` does. A username the pool does not have fails with `NotAuthorizedException` (`Incorrect username or password.`), so the answer does not say whether the user exists, and an `EventId` that is not one of the user's events with `InvalidParameterException` (`EventId is invalid`). `EventId` (1 to 50 characters of `[\w+-]+`) and `FeedbackValue` are validated first. |
| AdminDeleteUser | Deletes a user from a user pool. An API Gateway Cognito authorizer rejects the user's existing tokens afterwards. |
| AdminSetUserPassword | Sets a user's password and permanent-password status. |
| AdminUpdateUserAttributes | Updates attributes for a user in a user pool. |
| AdminDeleteUserAttributes | Deletes the named attributes from a user, along with any pending verification of them. |
| AdminConfirmSignUp | Confirms a user's sign-up without a confirmation code. |
| AdminDisableUser | Disables a user, whose sign-in then fails with `NotAuthorizedException` (`User is disabled.`). Tokens already issued keep working, where AWS revokes the user's access tokens. |
| AdminEnableUser | Re-enables a disabled user. |
| AdminResetUserPassword | Clears a user's password and sets the status to `RESET_REQUIRED`, so sign-in fails with `PasswordResetRequiredException`. Sends a reset code to the verified email or phone number, as `ForgotPassword` does, through the CustomMessage trigger (`CustomMessage_ForgotPassword`, with the request's `ClientMetadata`) or the Custom Email Sender; the user finishes with `ConfirmForgotPassword`, or an administrator with `AdminSetUserPassword`. Refused when the pool's account recovery is `admin_only`, for a user still in `FORCE_CHANGE_PASSWORD` (`NotAuthorizedException`), and for a user with no verified email or phone number to send the code to (`InvalidParameterException`, as `ForgotPassword`). |
| AdminSetUserMFAPreference | Sets a user's SMS, email and software-token MFA preferences from `SMSMfaSettings`, `EmailMfaSettings` and `SoftwareTokenMfaSettings`, and passkey MFA from `WebAuthnMfaSettings` (see [Passkeys](#passkeys)). See [MFA preferences](#mfa-preferences). |
| AdminDeleteSoftwareToken | Removes the user's verified TOTP authenticator and turns software-token MFA off for them, so a pool that requires it asks for a new authenticator (`MFA_SETUP`) at the next sign-in. A user with no verified authenticator, including one whose association still waits for its first code, fails with `ResourceNotFoundException` (`Software token MFA has not been configured for this user.`). |
| AdminListDevices | Lists the user's remembered devices. Floci does not track devices: sign-in returns no `NewDeviceMetadata` and `ConfirmDevice` is not served, so `Devices` is always empty. A pool without `DeviceConfiguration` fails with `InvalidUserPoolConfigurationException` (`Device tracking not currently enabled for this pool.`). `Limit` is 0 to 60 and `PaginationToken` must be non-empty with no whitespace, as on AWS. No page carries a `PaginationToken`, so a token sent back fails as one AWS cannot decode. |
| AdminUserGlobalSignOut | Revokes the access, ID and refresh tokens issued to a user. |
| AdminLinkProviderForUser | Links an external IdP identity to an existing user's `identities` attribute. |

#### AdminCreateUser invitations

- **Temporary password:** without `TemporaryPassword`, Floci generates one that meets the pool's
  password policy, and the user starts in `FORCE_CHANGE_PASSWORD`, as on AWS. In a pool whose
  `SignInPolicy.AllowedFirstAuthFactors` offers `EMAIL_OTP` or `SMS_OTP` (above the Lite tier), no
  password is generated: the user is created `CONFIRMED` without one, and must have an `email` for
  `EMAIL_OTP` or a `phone_number` for `SMS_OTP`, and a value for every attribute the pool's schema
  marks as required, or the request fails with `InvalidParameterException`. A user with a password
  may leave required attributes out, as on AWS. A passkey does not make a pool passwordless here,
  as on AWS.
- **Invitation:** without `MessageAction`, the invitation goes to each of `DesiredDeliveryMediums`
  (`SMS`, the default, or `EMAIL`; any other value is refused) that the user has an `email` or
  `phone_number` for. Email goes through Floci's SES (readable at `/_aws/ses`) from the pool's
  `EmailConfiguration` sender, like the other Cognito messages, and SMS through its SNS.
- **Text:** the `CustomMessage` trigger's response, when one is configured and answers. It is
  invoked with triggerSource `CustomMessage_AdminCreateUser`, `usernameParameter` `{username}`,
  `codeParameter` `{####}` and the request's `ClientMetadata`. Otherwise the pool's
  `AdminCreateUserConfig.InviteMessageTemplate` (`EmailSubject`, `EmailMessage`, `SMSMessage`), or
  AWS's default, `Your username is {username} and temporary password is {####}.` under the subject
  `Your temporary password`. `{username}` and `{####}` (the temporary password) are filled in. A
  user without a password gets `Your username is {username}.` by default. As on AWS, a message
  without `{####}` is not delivered to a user with a password.
- **`SUPPRESS`** sends nothing. **`RESEND`** sets the request's `TemporaryPassword`, or a
  generated one, and sends the invitation again.
- **Delivery failure** returns `CodeDeliveryFailureException`, as `SignUp` does. The invitation is
  sent before anything is stored, so a failed one creates no user and leaves a resent user's
  previous temporary password working. When one medium fails and another delivers, the request
  succeeds.
- **CloudFormation:** `AWS::Cognito::UserPoolUser` has no `TemporaryPassword`, so its user gets a
  generated one, and the template's `DesiredDeliveryMediums`, `ValidationData` and `ClientMetadata`
  are passed on.

Where AWS documents no outcome, Floci picks one: a requested medium the user has no attribute for is
skipped, since AWS requires the attribute but documents no error for its absence; a template's
`{####}` is left empty for a user without a password; and `RESEND` without `TemporaryPassword` in a
passwordless pool generates a password. `TemporaryPasswordValidityDays` is not enforced.

### User Operations

| Action | Description |
|--------|-------------|
| SignUp | Creates a self-service user for an app client. With `VerificationMessageTemplate.DefaultEmailOption` of `CONFIRM_WITH_LINK`, the confirmation email carries a link instead of a code. |
| ConfirmSignUp | Confirms a pending self-service signup and returns a first sign-in session for eligible OTP users. |
| ResendConfirmationCode | Issues a new sign-up confirmation to an unconfirmed user, replacing the previous one, and returns where it was sent. A `CONFIRM_WITH_LINK` pool sends another confirmation link. |
| GetUser | Returns attributes for the authenticated access-token user, and the MFA settings (`UserMFASettingList`, `PreferredMfaSetting`) once any is turned on. |
| GetUserAuthFactors | Returns the authenticated access-token user's sign-in factors: `PASSWORD` when the user has a password, `EMAIL_OTP` and `SMS_OTP` when the email or phone number is verified, whatever the pool's `AllowedFirstAuthFactors` allows, as on AWS, `WEB_AUTHN` once the user has registered a passkey, and `SOFTWARE_TOKEN` once `VerifySoftwareToken` has confirmed an authenticator. The access token must carry the `aws.cognito.signin.user.admin` scope. `UserMFASettingList` and `PreferredMfaSetting` report the SMS, email and software-token MFA preferences set with `SetUserMFAPreference`. |
| GetUserAttributeVerificationCode | Issues a verification code for the authenticated user's email or phone_number attribute. The CustomMessage trigger shapes its message, with triggerSource `CustomMessage_VerifyUserAttribute` and the request's `ClientMetadata`. |
| VerifyUserAttribute | Verifies an email or phone_number attribute with its issued verification code. |
| UpdateUserAttributes | Updates attributes for the authenticated access-token user. A changed email or phone_number gets a verification code once the update is stored. The CustomMessage trigger shapes its message, with triggerSource `CustomMessage_UpdateUserAttribute`, the request's `ClientMetadata` and the user as stored. A message that cannot be sent fails the request with `CodeDeliveryFailureException` and leaves the update in place, as on AWS. |
| DeleteUserAttributes | Deletes the named attributes from the authenticated access-token user. |
| DeleteUser | Deletes the authenticated access-token user and removes them from their groups. An API Gateway Cognito authorizer rejects the user's existing tokens afterwards. |
| ChangePassword | Changes the authenticated user's password. |
| SetUserMFAPreference | Sets the authenticated access-token user's SMS, email and software-token MFA preferences from `SMSMfaSettings`, `EmailMfaSettings` and `SoftwareTokenMfaSettings`, and passkey MFA from `WebAuthnMfaSettings` (see [Passkeys](#passkeys)). See [MFA preferences](#mfa-preferences). |
| UpdateAuthEventFeedback | The user's own feedback on a sign-in event, authorized by the `FeedbackToken` that AWS puts in the links of a threat-protection notification email. Floci evaluates no risk and sends no such email, so it has issued no feedback token: after validating the request, checking the pool exists and that it has threat protection (`UserPoolAddOnNotEnabledException` otherwise), every token is refused with `NotAuthorizedException` (`Invalid session provided`), before the user is looked up, as AWS refuses a token it did not issue. Use `AdminUpdateAuthEventFeedback` to record feedback. Needs no AWS credentials, as on AWS. |
| GlobalSignOut | Revokes the access, ID and refresh tokens issued to the authenticated access-token user. |
| StartWebAuthnRegistration | Returns the `CredentialCreationOptions` to register a passkey for the authenticated access-token user. See [Passkeys](#passkeys). |
| CompleteWebAuthnRegistration | Verifies the `RegistrationResponseJSON` in `Credential` and registers the passkey. |
| ListWebAuthnCredentials | Lists the authenticated access-token user's passkeys, oldest first, up to 20 per page. `NextToken` is a cursor on the last passkey listed, so deleting a passkey between two pages skips none. |
| DeleteWebAuthnCredential | Deletes one of the authenticated access-token user's passkeys. |
| ForgotPassword | Starts the local forgot-password flow for a user. The message stays a code even when the pool's verification type is `CONFIRM_WITH_LINK`. |
| ConfirmForgotPassword | Completes the forgot-password flow by setting a replacement password. |

For an app client with a secret, `SignUp`, `ConfirmSignUp`, `ResendConfirmationCode`,
`ForgotPassword` and `ConfirmForgotPassword` need `SecretHash`:
`Base64(HMAC-SHA256(Username + ClientId, client secret))`, over the `Username` of the request
([Computing secret hash values](https://docs.aws.amazon.com/cognito/latest/developerguide/signing-up-users-in-your-app.html#cognito-user-pools-computing-secret-hash)).
Without it, or with one that no secret of the client makes, they fail with `NotAuthorizedException`
before the user or a code is looked at. For a client without a secret, a request with a
`SecretHash` fails with `InvalidParameterException`, and so does a malformed `SecretHash` for any
client. The managed login pages need none.

When `VerificationMessageTemplate.DefaultEmailOption` is `CONFIRM_WITH_LINK`, `SignUp` and
`ResendConfirmationCode` email `EmailSubjectByLink` and `EmailMessageByLink` (or Cognito's default
link message when those are unset). The `{##link text##}` placeholder becomes a link to
`/cognito-idp/confirmUser?client_id&user_name&confirmation_code`, or to `/confirmUser` on a custom
domain. Opening it confirms the user. A shared-host link carries no AWS credential, so the client
id is resolved across accounts and the user is confirmed in the account that owns the client. A
custom domain still confirms in the account that owns the domain. A prefix domain is not used in
the link, because Floci does not serve that hostname. `CONFIRM_WITH_CODE`, and a pool with no verification type, keep the
`{####}` code template. Password reset, attribute verification and sign-in codes stay on that code
template either way. SMS stays a code.

As on AWS, every operation authorized by the user's access token (`GetUser`,
`GetUserAuthFactors`, `UpdateUserAttributes`, `DeleteUserAttributes`, `DeleteUser`,
`ChangePassword`, `GetUserAttributeVerificationCode`, `VerifyUserAttribute`,
`SetUserMFAPreference`, `GlobalSignOut`, the four passkey actions, and `AssociateSoftwareToken` and
`VerifySoftwareToken` with an `AccessToken`)
requires the token's `scope` to include `aws.cognito.signin.user.admin`. Tokens from
`InitiateAuth` and the other API sign-in flows always carry it; a token from the OAuth token
endpoint carries it only when the authorization request asked for it, or asked for no scope and
the client allows it. Without it the call fails with `NotAuthorizedException:
Access Token does not have required scopes`, as it does for a token with no `scope` claim at all,
which a pre token generation trigger leaves when it suppresses every scope.

### Authentication

| Action | Description |
|--------|-------------|
| InitiateAuth | Authenticates app-client users through supported user-password and SRP-style flows. |
| AdminInitiateAuth | Starts an admin authentication flow for a user pool user. |
| RespondToAuthChallenge | Responds to supported Cognito auth challenges, including TOTP setup and software-token MFA. |
| AdminRespondToAuthChallenge | Responds to a challenge from `AdminInitiateAuth`, with the same challenges `RespondToAuthChallenge` supports. |
| GetTokensFromRefreshToken | Issues new access and ID tokens from a refresh token. A client's `RefreshTokenRotation` setting is stored but not applied, so no new refresh token is issued. |
| RevokeToken | Revokes a refresh token. The client must have token revocation enabled and, when it has a secret, present it. Only refresh tokens can be revoked. |
| AssociateSoftwareToken | Creates a TOTP secret for a user identified by an MFA setup session or access token. |
| VerifySoftwareToken | Verifies the TOTP code and registers the user's authenticator. |

With `MfaConfiguration=ON` and software-token MFA enabled, a successful password or SRP
first factor returns `MFA_SETUP` instead of tokens for a user without a verified token.
Call `AssociateSoftwareToken` with that session, then `VerifySoftwareToken` with the
returned session and a six-digit TOTP code. Finish with `RespondToAuthChallenge`
(`MFA_SETUP`) to receive tokens. Later sign-ins return `SOFTWARE_TOKEN_MFA`, which
requires a fresh code in `SOFTWARE_TOKEN_MFA_CODE`. Its `ChallengeParameters` carry
`USER_ID_FOR_SRP`, the user's actual username rather than an alias (the `sub` in a pool
with `UsernameAttributes`), to send back as `USERNAME` and to compute `SECRET_HASH` from,
plus `FRIENDLY_DEVICE_NAME` when `VerifySoftwareToken` was given a `FriendlyDeviceName`.
As on AWS, a code is accepted for one `SOFTWARE_TOKEN_MFA` challenge only: answering
another with a code from the same 30-second step, or an earlier one, fails with
`ExpiredCodeException` (`Your software token has already been used once.`) until the
authenticator shows its next code. The code given to `VerifySoftwareToken` is not counted.
Both token-management actions also accept an access token for an already authenticated
user. Sessions expire with the app client's `AuthSessionValidity` and cannot be replayed
after completion.

Completing `MFA_SETUP` turns software-token MFA on for the user and, when no other factor is
preferred, makes it the preferred one, so `GetUser` and `AdminGetUser` report it.

#### MFA preferences

With `MfaConfiguration=OPTIONAL`, a verified authenticator alone does not change sign-in: as on
AWS, the user is asked for a code only once software-token MFA is turned on with
`SetUserMFAPreference` or `AdminSetUserMFAPreference` (`SoftwareTokenMfaSettings.Enabled`). From
then on a successful password or SRP first factor, through `USER_PASSWORD_AUTH`,
`ADMIN_USER_PASSWORD_AUTH`, `USER_SRP_AUTH` or the `PASSWORD` and `PASSWORD_SRP` challenges of
`USER_AUTH`, returns `SOFTWARE_TOKEN_MFA`, answered with `RespondToAuthChallenge` or
`AdminRespondToAuthChallenge`. Turning it off again signs the user in without a challenge. The
challenge follows the user's registered authenticator even when the pool later stops offering
software-token MFA, which is what AWS documents.

- Turning a factor on for a user it cannot reach fails with `InvalidParameterException`
  (`User does not have delivery config set to turn on <factor>`): SMS MFA without a
  `phone_number`, email MFA without an `email`, software-token MFA without a verified
  authenticator. Turning a factor off is always accepted and drops its preference.
- Only one factor is preferred: preferring one clears the preference of the others, and preferring
  two in one request, or preferring a factor that is off, fails with `InvalidParameterException`.
- `UserMFASettingList` lists the factors turned on (`SMS_MFA`, `EMAIL_OTP`, `SOFTWARE_TOKEN_MFA`), and
  `PreferredMfaSetting` the preferred one. Both are omitted when empty. In a pool that requires
  software-token MFA, a registered authenticator is listed whether or not it was turned on, since
  every sign-in asks for it.
- In `USER_AUTH`, a user with an MFA factor the pool can ask for, turned on in an optional-MFA pool,
  is offered only `PASSWORD` and `PASSWORD_SRP`, as AWS documents for users with MFA, so the second
  factor still follows. A user who also turned passkey MFA on keeps `WEB_AUTHN` (see [Passkeys](#passkeys)).

#### SMS and email MFA

A pool offers SMS MFA once `SetUserPoolMfaConfig` has set `SmsMfaConfiguration`, or once it has an
`SmsConfiguration` from `CreateUserPool` or `UpdateUserPool`, since AWS makes SMS an MFA factor for any
pool with an SMS configuration and `CreateUserPool` sets up MFA only that way. It offers email MFA once
`SetUserPoolMfaConfig` has set `EmailMfaConfiguration`. After a successful password or SRP first
factor:

- With `MfaConfiguration=OPTIONAL`, the factors that count are the ones the user turned on. With
  `ON`, every factor the pool offers and the user can receive counts (a phone number for SMS, an
  email address for email, a registered authenticator for software tokens), since AWS lets users
  of such a pool choose only the preferred one. A user with no such factor gets `MFA_SETUP` when
  the pool offers software-token MFA.
- The preferred factor's challenge follows; with one factor, that one's; with several and no
  preference, `SELECT_MFA_TYPE`, whose `MFAS_CAN_CHOOSE` lists them (for example
  `["SMS_MFA","SOFTWARE_TOKEN_MFA","EMAIL_OTP"]`). Answer it with `ANSWER` set to one of them.
- `SMS_MFA` sends a code through SNS (inspect it at `/_aws/sns`) with the pool's
  `SmsAuthenticationMessage`, and is answered with `SMS_MFA_CODE`. Email MFA is the `EMAIL_OTP`
  challenge: a code through SES (`/_aws/ses`) with `EmailMfaConfiguration`'s `Subject` and
  `Message`, answered with `EMAIL_OTP_CODE`. Both carry `CODE_DELIVERY_DELIVERY_MEDIUM` and the
  masked `CODE_DELIVERY_DESTINATION`, and fire the CustomMessage trigger with
  `CustomMessage_Authentication`. Once set, `EmailMfaConfiguration`'s `Subject` and `Message` also
  carry the `USER_AUTH` `EMAIL_OTP` sign-in code, as `SmsAuthenticationMessage` does for `SMS_OTP`.
  That email sign-in code has eight digits, as on AWS; MFA, sign-up, forgotten-password and
  attribute verification codes have six.
- A wrong code fails with `CodeMismatchException` and leaves the session for another try. After a
  right one, the phone number or email address the code went to is marked verified, as on AWS.
- Signing in again while the last code is still unused and under 30 seconds old answers the new
  challenge with that code instead of sending another.

Not emulated: the rule that an attribute used for account recovery cannot also receive MFA codes,
`MFA_SETUP` for SMS or email in a pool that requires MFA without offering software tokens (the
API user signs in without a challenge there). Managed login refuses that sign-in.

### Passkeys

Passkey (WebAuthn) registration and sign-in follow the
[Cognito passkey flow](https://docs.aws.amazon.com/cognito/latest/developerguide/amazon-cognito-user-pools-authentication-flow-methods.html#amazon-cognito-user-pools-authentication-flow-methods-passkey).
Passkeys are on for a pool whose `Policies.SignInPolicy.AllowedFirstAuthFactors` includes
`WEB_AUTHN`, on any tier but Lite; otherwise the passkey actions fail with
`WebAuthnNotEnabledException`. `SetUserPoolMfaConfig` sets `WebAuthnConfiguration`:

- `RelyingPartyId`: the relying party ID passkeys are registered for. Without one, Floci uses the
  pool's custom domain, then its prefix domain (`<prefix>.auth.<region>.amazoncognito.com` in the
  commercial partition), as AWS does, and fails with `WebAuthnConfigurationMissingException` when the pool has neither. For a
  local page, set it to `localhost`.
- `UserVerification`: `preferred` (the default) or `required`.
- `FactorConfiguration`: `MULTI_FACTOR_WITH_USER_VERIFICATION` makes passkey MFA possible, and each
  user turns it on with `WebAuthnMfaSettings` in `SetUserMFAPreference` or
  `AdminSetUserMFAPreference`. For a user who did, a passkey sign-in asks for user verification and,
  verified, satisfies MFA. Turning it on in a pool with `SINGLE_FACTOR` or none, or in a Lite pool,
  fails with `InvalidParameterException`. A pool that requires MFA offers `WEB_AUTHN` only to users
  with passkey MFA on, and an optional-MFA pool keeps offering it to a user with software-token MFA
  only when passkey MFA is on too, as the AWS MFA table describes; elsewhere, a passkey sign-in by a
  user without it goes through the pool's MFA rules, as after a password.

Registration: `StartWebAuthnRegistration` returns `CredentialCreationOptions` (ES256 and RS256
keys, a discoverable credential, the user's `sub` as the user handle, the user's existing passkeys
excluded), and `CompleteWebAuthnRegistration` verifies the browser's `RegistrationResponseJSON`:
the challenge, the origin, the relying party ID, user presence, user verification when required,
and an ES256 or RS256 public key. As in Cognito, attestation is not enforced, so the attestation
statement is not verified, whatever its format. The origin must be the relying party ID or one of
its subdomains, over HTTPS, or over HTTP for `localhost`, the one insecure origin browsers allow.
Errors follow the API reference:
`WebAuthnChallengeNotFoundException` (no pending registration, or one older than five minutes),
`WebAuthnClientMismatchException` (an access token from another app client),
`WebAuthnOriginNotAllowedException`, `WebAuthnRelyingPartyMismatchException`, and
`WebAuthnCredentialNotSupportedException` (another algorithm, or no user verification when it is
required). A user can register 20 passkeys. `FriendlyCredentialName` is `Roaming passkey` for a
cross-platform authenticator and `Passkey` otherwise: Floci has no catalog of authenticator models
to name a passkey after.

Sign-in: `USER_AUTH` offers `WEB_AUTHN` to a user with a registered passkey. The `WEB_AUTHN`
challenge carries `CREDENTIAL_REQUEST_OPTIONS`, the `PublicKeyCredentialRequestOptionsJSON` for
`navigator.credentials.get()`, and is answered with `RespondToAuthChallenge` (`CREDENTIAL`: the
`AuthenticationResponseJSON`). Floci checks the signature, the challenge, the origin, the relying
party ID, user presence, user verification when required, and the signature counter. A failed
check is `NotAuthorizedException`.

### User Listing

| Action | Description |
|--------|-------------|
| ListUsers | Lists users stored in a user pool, ordered by username. Returns up to `Limit` users (0 to 60; 60 when omitted or 0) and a `PaginationToken` while more remain. `Filter` matches one attribute with `=` or `^=`: `status` is the user's enabled flag (`Enabled` or `Disabled`, case-sensitive), and `cognito:user_status` matches its value case-insensitively. `AttributesToGet` limits each user's `Attributes` to the names it lists (`sub` included only when listed); omitted or empty, every attribute is returned. |

## Supported AuthFlow Values

`InitiateAuth` accepts `USER_PASSWORD_AUTH`, `USER_SRP_AUTH`, `CUSTOM_AUTH`, `USER_AUTH`,
`REFRESH_TOKEN_AUTH` and `REFRESH_TOKEN`. `AdminInitiateAuth` accepts `ADMIN_USER_PASSWORD_AUTH`,
`ADMIN_NO_SRP_AUTH`, `USER_SRP_AUTH`, `USER_PASSWORD_AUTH`, `CUSTOM_AUTH`, `USER_AUTH`,
`REFRESH_TOKEN_AUTH` and `REFRESH_TOKEN`.

For an app client with a secret, `AuthParameters` and `ChallengeResponses` need a `SECRET_HASH` over
the `USERNAME` they name. A challenge answer refused for its hash leaves the session for another
answer. A token refresh names no user, so its hash is over the username in the user's tokens. In a
pool whose users sign in with an email address or phone number instead of a username, it is over the
user's `sub`, also for a user of an identity provider, whose username differs from it, as
[AWS documents](https://docs.aws.amazon.com/cognito/latest/developerguide/signing-up-users-in-your-app.html#cognito-user-pools-computing-secret-hash).
For a client without a secret, a sign-in, a token refresh or a challenge answer with a `SECRET_HASH`
fails with `InvalidParameterException`.

`USER_AUTH` is the choice-based flow: with no `PREFERRED_CHALLENGE` it returns
`ChallengeName=SELECT_CHALLENGE` and an `AvailableChallenges` list drawn from what the user has
configured (`PASSWORD`, `PASSWORD_SRP`, `EMAIL_OTP`, `SMS_OTP`, `WEB_AUTHN`); with one, it goes straight to that
challenge. The list keeps only the first factors the pool's
`Policies.SignInPolicy.AllowedFirstAuthFactors` allows: its `PASSWORD` covers both `PASSWORD` and
`PASSWORD_SRP`, so a pool that allows only `EMAIL_OTP` offers `["EMAIL_OTP"]`. `EMAIL_OTP` and
`SMS_OTP` need an `email` or a `phone_number`, verified or not, and a correct code marks that
attribute as verified, unless the attribute changed after the code was sent or another user signs in with that value. A correct code
also confirms an `UNCONFIRMED` user, who is refused every other first factor. A user with no
password is never offered a password challenge. A pool created without a `SignInPolicy` gets
`{"AllowedFirstAuthFactors": ["PASSWORD"]}`, on any tier, as `DescribeUserPool` reports on AWS, so it
offers password challenges alone. `UpdateUserPool` keeps the policy when the request omits `Policies`,
and puts the default back when its `Policies` has no `SignInPolicy`. A `PREFERRED_CHALLENGE` outside
the list, because the policy leaves it out or the user has not set it up, gets `SELECT_CHALLENGE` and
the list, as on AWS; one that names no challenge Cognito supports fails with
`InvalidParameterException`. A `SELECT_CHALLENGE` answer outside the list fails with
`InvalidParameterException`. It requires the user pool's tier to be Essentials or higher.

After a successful email or SMS code confirmation, `ConfirmSignUp` returns a `Session` when the
client allows `USER_AUTH` and the user can sign in with that OTP factor. Pass it as the top-level
`Session` in `InitiateAuth` or `AdminInitiateAuth` with `AuthFlow=USER_AUTH`. The session identifies
the user and factor and expires according to the client's `AuthSessionValidity`. It can be used
once, with the original pool and client. Floci checks the user, verified contact and current
sign-in policy again before authentication. A valid session supplies proof of authentication.
As described in the [Cognito sign-in guide](https://docs.aws.amazon.com/cognito/latest/developerguide/amazon-cognito-user-pools-authentication-flow-methods.html),
Floci ignores `AuthParameters` in this case, including `USERNAME` and `SECRET_HASH`, even for clients
with a secret.

Any other `AuthFlow` value is rejected with `InvalidParameterException` and no tokens are issued.

`CUSTOM_AUTH` can start with `CHALLENGE_NAME=SRP_A` and `SRP_A`. Floci seeds the
DefineAuthChallenge history with `SRP_A=true`, issues a real `PASSWORD_VERIFIER` challenge,
and verifies the SRP proof before returning to the trigger's custom challenges. Temporary-password
users complete `NEW_PASSWORD_REQUIRED` within the same custom sequence. Each response must match
the issued session's client, user and challenge; sessions are consumed once. Plain custom
challenges remain supported. A challenge name DefineAuthChallenge returns outside the
`ChallengeNameType` values, such as `MY_CHALLENGE`, is answered with `CUSTOM_CHALLENGE`, as on AWS;
the challenge responses and the trigger's session history keep the trigger's name. `RESET_REQUIRED` still requires password recovery first because
Floci clears the SRP verifier when an administrator resets the password.
See [AWS's custom SRP sequence](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-challenge.html#user-pool-lambda-challenge-srp-authentication).

The challenge `Session` of a `USER_SRP_AUTH`, `CUSTOM_AUTH` or `USER_AUTH` sign-in is valid for 3 minutes
from when it was issued, the AWS default for the client's `AuthSessionValidity`. Answering the challenge with
an older session fails with `NotAuthorizedException` (`Invalid session for the user, session is expired.`)
and the sign-in has to start again. A per-client `AuthSessionValidity` is not supported yet, and the
`NEW_PASSWORD_REQUIRED` challenge does not check its session.

An app client only accepts the flows in its `ExplicitAuthFlows`: `ALLOW_USER_PASSWORD_AUTH`,
`ALLOW_USER_SRP_AUTH`, `ALLOW_CUSTOM_AUTH`, `ALLOW_USER_AUTH`, `ALLOW_ADMIN_USER_PASSWORD_AUTH` and
`ALLOW_REFRESH_TOKEN_AUTH`, or the legacy `USER_PASSWORD_AUTH`, `ADMIN_NO_SRP_AUTH` and
`CUSTOM_AUTH_FLOW_ONLY`. Any other flow fails with `InvalidParameterException`.

A client created without `ExplicitAuthFlows`, or with it cleared to an empty list, stores and describes an
empty list, matching AWS. It is enforced as if it had `ALLOW_REFRESH_TOKEN_AUTH`, `ALLOW_USER_SRP_AUTH` and
`ALLOW_CUSTOM_AUTH`, the default AWS documents for such a client: only the enforcement uses that default, not
the stored or returned value. A client that signs in with `USER_PASSWORD_AUTH`, `ADMIN_USER_PASSWORD_AUTH` or
`USER_AUTH` must list the matching `ALLOW_` value.

With the app client's `PreventUserExistenceErrors` set to `ENABLED`, password authentication
(`USER_PASSWORD_AUTH`, `ADMIN_USER_PASSWORD_AUTH` and the legacy `ADMIN_NO_SRP_AUTH`) returns
`NotAuthorizedException` with `Incorrect username or password.` for both an unknown username and
an incorrect password. `USER_SRP_AUTH`, through `InitiateAuth` or `AdminInitiateAuth`, answers an
unknown username with a simulated `PASSWORD_VERIFIER` challenge whose `SALT` is the same on every
call for that username until Floci restarts, and the password proof then fails with the same
`NotAuthorizedException`.
`ForgotPassword` answers an unknown username with simulated `CodeDeliveryDetails` and sends no code:
an email address or a `+`-prefixed phone number picks its own medium, and any other username the
pool's first recovery mechanism, or email when the pool sets none. `ConfirmForgotPassword` answers an
unknown username with `CodeMismatchException`, as a wrong code. With `LEGACY`, or when the setting is
omitted, an unknown username returns
`UserNotFoundException`. See [AWS's user-existence error behavior](https://docs.aws.amazon.com/cognito/latest/developerguide/cognito-user-pool-managing-errors.html).

## Custom Message Trigger

`CustomMessage` requests include the `{####}` code placeholder, the `{##Click Here##}`
link placeholder, and the user's current `cognito:user_status` in `userAttributes`.
`usernameParameter` is `null` except for an AdminCreateUser invitation, where it is
`{username}`. The initial `response` contains `emailMessage`, `emailSubject`, and
`smsMessage`, each set to `null` for the function to customize.

`CustomMessage` events omit `request.clientMetadata` when metadata is absent or empty,
including `CustomMessage_Authentication`, which does not forward `InitiateAuth`
metadata. Custom Email Sender events retain the key with `null` when
there is no metadata; their event shape is distinct.

## Custom Email Sender Trigger

A pool whose `LambdaConfig` names a `CustomEmailSender` function (`{"LambdaArn": ..., "LambdaVersion": "V1_0"}`)
and a `KMSKeyID` hands its email codes to that function instead of sending them through SES, as AWS
does. Floci invokes the function asynchronously (`InvocationType=Event`), as Cognito invokes custom
sender triggers, with the documented event: the common trigger parameters and a `request` with
`type` `customEmailSenderRequestV1`, `code`, `clientMetadata` and `userAttributes`. The CustomMessage
trigger does not fire for these messages, since Cognito sends no message for it to shape.

`code` is encrypted the way Cognito encrypts it: a base64 AWS Encryption SDK message (algorithm suite
`0x0378`, signed with ECDSA P-384) whose data key comes from Floci KMS `GenerateDataKey` under the
pool's `KMSKeyID`, with the encryption context `userpool-id` set to the pool ID. A function decrypts
it with the AWS Encryption SDK and a KMS keyring pointed at Floci (`AWS_ENDPOINT_URL` reaches it from a
Floci Lambda container), with a commitment policy that allows decrypting it, `REQUIRE_ENCRYPT_ALLOW_DECRYPT`,
as in the [AWS example](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-custom-email-sender.html#custom-email-sender-code-examples).

| Trigger source | Sent by |
|---|---|
| `CustomEmailSender_SignUp` | `SignUp` |
| `CustomEmailSender_ResendCode` | `ResendConfirmationCode` |
| `CustomEmailSender_ForgotPassword` | `ForgotPassword`, `AdminResetUserPassword` |
| `CustomEmailSender_UpdateUserAttribute` | `UpdateUserAttributes` changing `email` |
| `CustomEmailSender_VerifyUserAttribute` | `GetUserAttributeVerificationCode` for `email` |
| `CustomEmailSender_Authentication` | the `EMAIL_OTP` sign-in code of `USER_AUTH` and managed login |

`userAttributes` includes `cognito:user_status`, and `clientMetadata` is the request's
`ClientMetadata`, or `null` when it carries none. A sign-in code's event carries none even when the
`InitiateAuth` does, as in the events Cognito sends.
`CreateUserPool` and `UpdateUserPool` refuse a custom sender trigger without a `KMSKeyID`, and
`CreateUserPool` a key that does not exist. A key that cannot encrypt fails the request, a sign-in
included, with `CodeDeliveryFailureException` ("Caller needs to enable the configured KMS Key" for a
disabled key, "Unable to encrypt CustomEmailSender/CustomSMSSender code using the configured KMS
Key" otherwise) and keeps a sign-up's user; a function that cannot be invoked fails it with
`UnexpectedLambdaException`. What the function does once invoked does not reach the caller.
`CustomEmailSender_AdminCreateUser` and `CustomEmailSender_AccountTakeOverNotification` are not
emulated, since Floci sends no invitations and no threat protection notifications, and neither is
the `CustomSMSSender` trigger: SMS codes still go through SNS.

## User Attribute Update Verification

`UpdateUserAttributes` and `AdminUpdateUserAttributes` delete attributes submitted with a blank value, including whitespace-only values. Deleting an email or phone number also removes its verified flag and pending value. Admin updates invalidate the matching pending verification code.

`CreateUserPool`, `UpdateUserPool`, and `DescribeUserPool` support
`UserAttributeUpdateSettings.AttributesRequireVerificationBeforeUpdate` for
`email` and `phone_number`.

For attributes listed in this setting, `UpdateUserAttributes` keeps the existing
verified value and sign-in alias active while the new value is pending. It sends
a verification code to the pending destination and returns the corresponding
entry in `CodeDeliveryDetailsList`. A successful `VerifyUserAttribute` promotes
the pending value, switches the alias, and sets the matching `*_verified`
attribute to `true`.

Without the setting, `UpdateUserAttributes` replaces the value immediately and
sets the matching `*_verified` attribute to `false` until verification succeeds.
A failed hand-over of its code to `CustomEmailSender` still keeps the complete
attribute update, including other attributes in the same request. The request
returns the delivery error, and the undelivered code is withdrawn so another
verification code can be requested after the sender is working again.
Codes issued for earlier destinations of changed contacts are also withdrawn,
including when the replacement is pending. Codes for unchanged contacts that
the failed delivery did not reach remain usable.
`AdminUpdateUserAttributes` uses the same contact update and failed-sender handling.
It skips verification delivery when the request sets the matching `*_verified`
attribute to `true`. Otherwise, retrying an identical admin update sends a new
code if the previous delivery failed and left no usable code.
A verification code is still sent to the replacement value, but Cognito no
longer retains or exposes the old value. For alias attributes, the old alias is
removed immediately and the replacement becomes usable for sign-in only after
successful verification. Incorrect or expired codes don't promote a pending
value or change its verified state.

### Groups

| Action | Description |
|--------|-------------|
| CreateGroup | Creates a group in a user pool. |
| GetGroup | Returns a user-pool group. |
| UpdateGroup | Updates a user-pool group's stored settings. |
| ListGroups | Lists groups in a user pool, ordered by group name. Returns up to `Limit` groups (0 to 60; 60 when omitted or 0) and a `NextToken` while more remain. |
| ListUsersInGroup | Lists users assigned to a group, ordered by username. Returns up to `Limit` users (0 to 60; 60 when omitted or 0) and a `NextToken` while more remain. |
| DeleteGroup | Deletes a group from a user pool. |
| AdminAddUserToGroup | Adds a user to a group. |
| AdminRemoveUserFromGroup | Removes a user from a group. |
| AdminListGroupsForUser | Lists the groups assigned to a user. |

### Terms Documents

| Action | Description |
|--------|-------------|
| CreateTerms | Adds the links to an app client's `terms-of-use` or `privacy-policy` document, one of each per client. |
| DescribeTerms | Returns a terms document by its id. |
| DescribeTermsByClient | Returns an app client's terms document of the given name. |
| UpdateTerms | Replaces a document's source, enforcement and links, and its name when given one. As on AWS, `TermsSource`, `Enforcement` and `Links` are needed on every call. |
| DeleteTerms | Deletes a terms document. |
| ListTerms | Lists the terms documents of a user pool's clients, 1 to 60 per page. |

`Links` maps a language, such as `cognito:french`, to a URL and always needs `cognito:default`.
Once a client has both documents, the managed login sign-up page says "By signing up, you agree to
our Terms of use and Privacy policy." with a link to each, in the language its `lang` parameter
names or else at the default link. The classic hosted UI does not show them, as on AWS. A link that
is not an `http` or `https` URL is shown as text. The documents go when their client is deleted.

### Classic Hosted UI Branding

| Action | Description |
|--------|-------------|
| SetUICustomization | Replaces the CSS and logo of an app client, or of every client without its own (`ClientId` `ALL`, the default). |
| GetUICustomization | Returns the branding in effect for an app client, its own or the user pool's, or an empty object when there is none. |

As on AWS, the user pool needs a domain, each call replaces both the CSS and the logo, and a logo
is at most 100 KB. `ImageUrl` serves the logo from Floci until the next `SetUICustomization`.

The sign-in and sign-up pages of a domain with branding version 1 (`ManagedLoginVersion` 1, the
default) carry the CSS and logo. Pages on Floci's own host follow the pool's prefix domain. The CSS
can select these classes:
`background-customizable`, `banner-customizable`, `logo-customizable`,
`textDescription-customizable`, `errorMessage-customizable`, `idpButton-customizable`,
`label-customizable`, `inputField-customizable` and `submitButton-customizable`. Floci does not
limit the CSS to the classes and properties AWS accepts.

### Threat Protection Settings

| Action | Description |
|--------|-------------|
| SetRiskConfiguration | Replaces the threat protection settings of a user pool, or of one app client. A call that gives no settings removes them. |
| DescribeRiskConfiguration | Returns the settings of the user pool or app client itself. A client that uses the pool's has none of its own, so the answer leaves out `RiskConfiguration`. |

An address in `BlockedIPRangeList` cannot sign in or sign up while the pool has `UserPoolTier`
`PLUS` and `AdvancedSecurityMode` `ENFORCED`. The settings of the app client apply when it has any,
and otherwise the pool's. `InitiateAuth`, `AdminInitiateAuth`, `RespondToAuthChallenge`,
`AdminRespondToAuthChallenge`, `SignUp` and the managed login pages then fail with
`NotAuthorizedException` (`Request not allowed due to security reasons.`), before the password is
checked. Token refresh and federated sign-in are not affected. A refused sign-in is listed by
`AdminListUserAuthEvents`.

The address is the one the request came from. For the administrative operations it is
`ContextData.IpAddress`, and without one nothing is blocked. An app can give
`UserContextData.IpAddress` only through a client with
`EnablePropagateAdditionalUserContextData`, and otherwise gets `InvalidParameterException`. Only a
client with a secret can turn that setting on.

`NotifyConfiguration.SourceArn` must name an SES identity of the pool's account that SES has
verified. Floci does not check the identity's sending authorization policy here, where AWS fails
with `InvalidEmailRoleAccessPolicyException`.

Floci computes no risk score, so `CompromisedCredentialsRiskConfiguration`,
`AccountTakeoverRiskConfiguration` and `SkippedIPRangeList` are stored and returned, and no
notification email is sent.

### Managed Login Branding

| Action | Description |
|--------|-------------|
| CreateManagedLoginBranding | Creates the branding for an app client. |
| DescribeManagedLoginBranding | Returns a branding by its id. |
| DescribeManagedLoginBrandingByClient | Returns the branding attached to an app client. |
| UpdateManagedLoginBranding | Updates a branding's settings, assets or provided-values flag. |
| DeleteManagedLoginBranding | Deletes a branding from its app client. |

`CreateManagedLoginBranding` must name either `UseCognitoProvidedValues` or `Settings`; a
request with neither is rejected. One branding per app client: a second
`CreateManagedLoginBranding` for the same client is rejected with
`ManagedLoginBrandingExistsException`. `ManagedLoginBrandingId` must be a
version 4 UUID, and a malformed one is rejected before the lookup, as AWS does.
`Assets` holds at most 40 entries on create and on update.
`Settings` is omitted from the response when the caller supplied none, while `Assets` is
always returned. Members an update omits are left unchanged.

The asset-count and branding-id checks run before the pool, client or branding is looked
up, so an oversized request naming something that does not exist reports the request
problem rather than `ResourceNotFoundException`, and an update violating both reports them
in one message with the asset list first.

Branding is presentation for the managed login pages. Floci's managed login page is
deliberately plain, so this branding is stored and returned rather than rendered. Two divergences follow from that:

- **`Settings` is stored opaquely.** AWS validates it against a deep schema, rejecting
  unknown properties with `Invalid settings provided. Validation errors: [{property:
  $.components...., errorType: UnknownProperty}]`. That schema is not published, so Floci
  accepts any object.
- **A wrongly typed `Settings` returns a client error.** AWS answers that particular input
  with `InternalErrorException` and a 500; Floci returns
  `SerializationException: Unexpected field type`, which is what AWS returns for a wrongly
  typed `Assets`. Reproducing someone else's 500 seemed worse than being consistent.
- **`ReturnMergedResources` is not honoured.** Against AWS it merges Cognito's own default
  settings and assets into the response: on a pool with 8 configured assets it returns 38.
  Reproducing that needs Cognito's default corpus, so Floci returns the stored branding
  either way.

## Well-Known And OAuth Endpoints

| Endpoint                                             | Description                                                      |
|------------------------------------------------------|------------------------------------------------------------------|
| `GET /{userPoolId}/.well-known/openid-configuration` | OpenID discovery document                                        |
| `GET /{userPoolId}/.well-known/jwks.json`            | JSON Web Key Set for JWT validation                              |
| `GET /cognito-idp/oauth2/authorize`                  | Authorization-code start endpoint, for managed login and OIDC    |
| `GET /cognito-idp/oauth2/idpresponse`                | OIDC provider callback endpoint                                  |
| `GET`, `POST /cognito-idp/login`                     | Managed login sign-in form                                       |
| `GET`, `POST /cognito-idp/signup`                    | Register with email and password                                 |
| `GET`, `POST /cognito-idp/confirm`                   | Confirm registration or resend the email code                    |
| `GET`, `POST /cognito-idp/forgotPassword`            | Request a password reset code                                    |
| `GET`, `POST /cognito-idp/confirmforgotPassword`     | Set a new password or request another code                       |
| `GET /cognito-idp/logout`                            | Managed login sign-out                                           |
| `GET /cognito-idp/confirmUser`                       | Confirms a sign-up from a `CONFIRM_WITH_LINK` email              |
| `POST /cognito-idp/oauth2/token`                     | OAuth code, refresh-token and client-credentials token endpoint  |
| `POST /cognito-idp/oauth2/revoke`                    | OAuth refresh token revocation endpoint                          |
| `GET`, `POST /cognito-idp/oauth2/userInfo`           | OIDC userInfo endpoint, for a user's access token                |

`token`, `revoke` and `userInfo` answer CORS as AWS does, so a browser app can call them with
`fetch` from any origin, on Floci's host and on a custom domain alike: a response to a request
with an `Origin` echoes it in `Access-Control-Allow-Origin`, with
`Access-Control-Allow-Credentials: true`, on success and on error. A preflight is answered with
200, the requested method and headers, and `Access-Control-Max-Age: 1800`. As on AWS,
`authorize` and `logout`, which the browser navigates to, carry no CORS headers.

The OAuth endpoints support browser-style authorization-code sign-in, for the pool's own
users and through a federated OIDC provider, as well as the emulator-friendly
client-credentials flow:

- `GET /cognito-idp/oauth2/authorize` validates the app client and callback. With no
  `identity_provider`, or `identity_provider=COGNITO`, it starts managed login (below);
  with any other provider name it redirects to that OIDC provider with an opaque state and nonce.
- `GET /cognito-idp/oauth2/idpresponse` consumes the provider state, exchanges the provider
  code and redirects to the registered callback with a one-time Cognito authorization code.
- `POST /cognito-idp/oauth2/token` redeems that authorization code once, checking its PKCE
  `code_verifier` when the authorization request sent a `code_challenge`, or issues a machine
  token for `grant_type=client_credentials`.
- `POST /cognito-idp/oauth2/token` with `grant_type=refresh_token` and a `refresh_token` renews a
  session as `GetTokensFromRefreshToken` does, firing the pre token generation trigger with
  `TokenGeneration_RefreshTokens`. It accepts a refresh token from managed login or from a
  sign-in through the API, and, as on AWS, it requires neither `ALLOW_REFRESH_TOKEN_AUTH`, which
  `InitiateAuth` `REFRESH_TOKEN_AUTH` requires, nor any OAuth setting on the client. A public
  client sends `client_id`, and a `client_secret` it sends
  in the body is ignored. A client with a secret sends `client_secret` in the body or Basic
  credentials; a Basic header names the client whatever the body's `client_id` says. The access
  token keeps the original grant's `scope` (for a sign-in through the API,
  `aws.cognito.signin.user.admin`), its `origin_jti` and its `auth_time`, with a new `jti` and
  `iat`, as it does from `InitiateAuth` `REFRESH_TOKEN_AUTH` and `GetTokensFromRefreshToken`. A
  `scope` parameter is ignored. The answer has `access_token`,
  `expires_in`, `token_type`, and an `id_token` exactly when the original sign-in issued one. It
  has no `refresh_token`: refresh token rotation is not implemented, whatever the client's
  `RefreshTokenRotation` says. Errors are 400 without a `WWW-Authenticate` header, as on AWS:
  - `{"error":"invalid_request"}` for a request without `grant_type`, as for every grant.
  - `{"error":"invalid_client"}` for a missing or unknown client, a malformed Basic header, Basic
    credentials of a public client with an empty secret, or, on a custom domain, a client of
    another pool. The client is checked before the refresh token.
  - `{"error":"invalid_client","error_description":"invalid_client_secret"}` for a client with a
    secret that sends none, or a wrong one, and for Basic credentials of a public client with a
    secret.
  - `{"error":"invalid_request","error_description":"invalid_refresh_token"}` for an empty or
    absent `refresh_token`.
  - `{"error":"invalid_grant"}` for a refresh token that is not valid, expired, revoked, or issued
    to another client or pool, and for a grant holding a scope the client no longer allows: AWS
    refuses the refresh rather than narrowing the grant.

  `GetTokensFromRefreshToken` and `InitiateAuth` `REFRESH_TOKEN_AUTH` refuse another client's
  refresh token with `NotAuthorizedException` `Refresh Token has different Client`, and a grant
  holding a scope the client no longer allows with `NotAuthorizedException`
  `Client is not allowed to request these scopes`.
- `POST /cognito-idp/oauth2/revoke` revokes a refresh token (`token`), and with it every access
  and ID token minted from it, as `RevokeToken` does. A public client sends `client_id`; a client
  with a secret sends it in a Basic `Authorization` header. Unlike the token endpoint, it ignores a
  `client_secret` in the form body, as AWS does. Success, and a token that is not valid or already
  revoked, are 200 with an empty body. A missing token, or a client with
  `EnableTokenRevocation=false`, is 400 `invalid_request`; a JWT, such as an access or ID token, is
  400 `unsupported_token_type`, judged as AWS does by its shape without checking the signature;
  missing or bad client credentials, a client of another pool on a
  custom domain, and a token issued to another client are 401 `invalid_client` with
  `WWW-Authenticate: Basic`.

### Managed login

Managed login offers the client's identity providers with authorization code and, optionally, PKCE.
Native sign-in needs `COGNITO` in `SupportedIdentityProviders`; a federated-only client gets provider
links without a native sign-in form. The client needs `AllowedOAuthFlows=["code"]` and
the callback in `CallbackURLs`. No domain is needed; on a custom domain the same flow runs at
`/oauth2/authorize`, `/login` and `/logout`.

1. `GET /cognito-idp/oauth2/authorize` redirects to `/cognito-idp/login` with the request's
   parameters, `login_hint` included. If the browser already has a managed login session in the
   pool and the client allows `COGNITO`, it skips the form and redirects straight to the callback with a code; the
   code's tokens carry the `auth_time` of the session's sign-in, not of this request. A
   `scope` the client's `AllowedOAuthScopes` does not include is refused first, as on AWS, with a
   redirect to the callback carrying `error=invalid_request`, `error_description=invalid_scope`
   and the `state`.
2. `GET /cognito-idp/login` renders a plain username and password form, with the username filled
   in from `login_hint` when the request has one. The form carries the request in hidden fields and
   a CSRF token that must match the `XSRF-TOKEN` cookie set with it. With choice-based sign-in
   (below), it asks for the username alone. Links for the client's external providers retain the
   authorization request, including state, nonce and PKCE. A client without `COGNITO` gets only
   these links; native credential submission and explicit `identity_provider=COGNITO` are refused.
3. `POST /cognito-idp/login` checks the password as `USER_PASSWORD_AUTH` does, including
   sign-in aliases and the pre and post authentication and user migration triggers, but
   without the client's `ExplicitAuthFlows`. On success it sets a `cognito` session cookie
   (one hour) and redirects to the callback with `code` and `state`. A wrong password shows
   the form again with `Incorrect username or password.`; an unknown user reads the same.
4. `POST /cognito-idp/oauth2/token` redeems the code. It invokes the pre token generation
   trigger with triggerSource `TokenGeneration_HostedAuth`, as AWS does for a hosted-UI
   sign-in, so a pool that customises its claims gets the same tokens here as from
   `InitiateAuth`. The access token's `scope` is the scopes the request asked for, or every
   scope in the client's `AllowedOAuthScopes` when it asked for none, as on AWS, and the
   trigger is told the same scopes. The code keeps the scopes granted when it was issued: a
   scope the client is allowed only afterwards is not added, and one it no longer allows is
   dropped. A V2 trigger's `scopesToAdd` and `scopesToSuppress` apply on top of them. The ID token is issued only when the scopes include `openid`, and it carries
   the request's `nonce`, which the trigger cannot override.
5. `GET /cognito-idp/logout?client_id=...&logout_uri=...` ends the session and redirects to
   `logout_uri`, which must be one of the client's `LogoutURLs`. With `redirect_uri` and
   `response_type=code` instead of `logout_uri`, it ends the session and redirects to the
   sign-in form for that request.

Choice-based sign-in applies when the pool's `SignInPolicy.AllowedFirstAuthFactors` includes
`EMAIL_OTP` and the client's `ExplicitAuthFlows` includes `ALLOW_USER_AUTH` (on a pool above the
Lite tier). The page then takes one step per `POST /cognito-idp/login`. Up to the password or the
code, every username gets the same pages, so they do not tell who has an account, which factors
they have, or whether they can sign in:

1. The username.
2. The factor, as buttons that post `challenge=PASSWORD` or `challenge=EMAIL_OTP`, when the policy
   allows both. When it allows only `EMAIL_OTP`, every username goes straight to the code.
3. For `PASSWORD`, the username and password form, where a user without a password fails as a
   wrong password does. For `EMAIL_OTP`, the page sends a code through the `USER_AUTH` `EMAIL_OTP`
   challenge, so it arrives in Floci's SES (readable at `/_aws/ses`), and shows a code field. The
   username and the challenge's `Session` travel in hidden fields. A correct code signs the user
   in as the password does: the session cookie, and a redirect to the callback with `code` and
   `state`. A wrong code shows the code field again with
   `Invalid verification code provided, please try again.` and the same session, so the user can
   try again until the session (the client's `AuthSessionValidity`) or the code runs out.

Only a user who can sign in and has an email address is sent a code, and a correct code marks the
address as verified and confirms an unconfirmed user. Anyone else, an unknown user
included, gets the same code field, but no message is sent and every code is wrong. Asking again
within 30 seconds, before Floci sends another code, shows the code field for the code already
sent. Why a user cannot sign in (disabled, a password reset or a new password
required) shows only after a correct code. A correct code uses up the session, so when the user
cannot sign in or the post authentication trigger fails, the page goes back to the username with
the reason. A code signs in once: of several requests that answer with it at once, from one session
or several, one signs in and the others are told the code is wrong, or go back to the username if
their session is already spent. A password posted to a pool whose policy leaves out `PASSWORD` is
refused. Without choice-based sign-in, the page is the username and password form above, whatever
the policy says.

For self-service pools with email as the sole username attribute and automatic email
verification by code, both sign-in forms link to `/signup`. It accepts the same authorization
parameters as `/oauth2/authorize`. The form collects email, password and name, requiring
name when the pool does. Pools requiring other fields or confirmation by link are excluded.
The `/confirm` page accepts the email code and offers resend. Both pages link back to
sign-in with the original OAuth request. When email OTP is an eligible first factor, managed
login uses the confirmation code for the first sign-in and returns the authorization code
without sending a second email. Otherwise confirmation returns to the sign-in form.

When password sign-in and self-service recovery are available, **Forgot password?** links
to `/forgotPassword`. It calls `ForgotPassword` and redirects to `/confirmforgotPassword`
for the code and new password. Unknown users and requests during the resend cooldown
see the same page. A successful `ConfirmForgotPassword` redirects to `/login` with the
original authorization parameters. The user must still sign in and complete any required MFA.

Password sign-in uses the pool's MFA policy, including optional enrolled
factors, SMS, email, authenticator setup by manual key and factor selection.
A failed challenge returns to sign-in. No browser session is opened before
verification and token issuance remains at the code exchange.

PKCE follows AWS: `code_challenge_method` must be `S256`, and discovery advertises
`code_challenge_methods_supported: ["S256"]`. A code issued with a `code_challenge` is
redeemed only with the matching `code_verifier`, so a public client (no secret) can use it
alone. A code issued without one is refused if a `code_verifier` is sent, as RFC 9700
recommends. A failed PKCE check spends the code; a request naming the wrong client or
`redirect_uri` does not. PKCE applies to federated OIDC sign-in too.

Differences from AWS:

- **Limited challenge pages.** A user who must change or reset their password, or who is not
  confirmed, sees an error on the form instead. Passkey pages are not served,
  choice-based sign-in offers no `SMS_OTP` or `WEB_AUTHN` factor, and
  `prompt` and `idp_identifier` are ignored. `lang` picks the terms links and does not translate the pages.
- **Errors are JSON.** An authorization request error returns `400` with an OAuth error body,
  even after `redirect_uri` is validated, where AWS redirects the error to the callback. The
  exception is an unallowed `scope`, which is redirected as on AWS.
- **Relative redirect.** The redirect from `/oauth2/authorize` to the sign-in form has a
  relative `Location`, where AWS's is absolute.
- **One session cookie per host.** Floci's own host serves every pool, so signing in to a
  second pool there replaces the first pool's session. Custom domains keep separate sessions,
  as on AWS. Sessions are held in memory and are lost on restart.

```bash
EP=http://localhost:4566
POOL_ID=$(aws --endpoint-url $EP cognito-idp create-user-pool --pool-name web \
  --query UserPool.Id --output text)
CLIENT_ID=$(aws --endpoint-url $EP cognito-idp create-user-pool-client --user-pool-id $POOL_ID \
  --client-name spa --supported-identity-providers COGNITO \
  --allowed-o-auth-flows-user-pool-client --allowed-o-auth-flows code \
  --allowed-o-auth-scopes openid email --callback-urls https://app.example.com/cb \
  --logout-urls https://app.example.com/ --query UserPoolClient.ClientId --output text)
aws --endpoint-url $EP cognito-idp admin-create-user --user-pool-id $POOL_ID --username alice
aws --endpoint-url $EP cognito-idp admin-set-user-password --user-pool-id $POOL_ID \
  --username alice --password 'Perm1234!' --permanent

# PKCE pair: verifier, and its unpadded base64url SHA-256 challenge
VERIFIER=$(openssl rand -base64 48 | tr '+/' '-_' | tr -d '=\n')
CHALLENGE=$(printf %s "$VERIFIER" | openssl dgst -sha256 -binary | base64 | tr '+/' '-_' | tr -d '=')

# Open the sign-in form, then post the credentials with its CSRF token
Q="response_type=code&client_id=$CLIENT_ID&redirect_uri=https%3A%2F%2Fapp.example.com%2Fcb&scope=openid&state=s1&code_challenge=$CHALLENGE&code_challenge_method=S256"
CSRF=$(curl -s -c jar "$EP/cognito-idp/login?$Q" | sed -n 's/.*name="_csrf" value="\([^"]*\)".*/\1/p')
CODE=$(curl -s -b jar -c jar -o /dev/null -w '%{redirect_url}' "$EP/cognito-idp/login?$Q" \
  --data-urlencode "_csrf=$CSRF" --data-urlencode username=alice --data-urlencode 'password=Perm1234!' \
  | sed -n 's/.*[?&]code=\([^&]*\).*/\1/p')

# Redeem the code with the verifier
curl -s -X POST "$EP/cognito-idp/oauth2/token" \
  --data-urlencode grant_type=authorization_code --data-urlencode client_id=$CLIENT_ID \
  --data-urlencode code=$CODE --data-urlencode redirect_uri=https://app.example.com/cb \
  --data-urlencode code_verifier=$VERIFIER

# Sign out
curl -s -b jar -o /dev/null -w '%{http_code} %{redirect_url}\n' \
  "$EP/cognito-idp/logout?client_id=$CLIENT_ID&logout_uri=https%3A%2F%2Fapp.example.com%2F"
```

`POST /cognito-idp/oauth2/token` is intentionally emulator-friendly rather than full Cognito parity:

- It requires an existing `client_id`.
- It accepts `client_id` and `client_secret` from the form body or Basic auth.
- Client-credentials requires a confidential app client created with `GenerateSecret=true`.
- Authorization-code redemption validates the client, callback URI and one-time code binding.
- It requires `AllowedOAuthFlowsUserPoolClient=true` and `AllowedOAuthFlows=["client_credentials"]`.
- It doesn't require a Cognito domain.
- Client-credentials invokes the pre token generation trigger with triggerSource
  `TokenGeneration_ClientCredentials` when, as on AWS, the pool's
  `PreTokenGenerationConfig.LambdaVersion` is `V3_0`; a `V1_0` or `V2_0` trigger is not invoked.
  The event carries `version` `3`, `userName` `ClientCredentials`, the granted `scopes`, empty `userAttributes`, a
  null `groupConfiguration`, the request's `aws_client_metadata` (a URL-encoded JSON object of
  strings) as `clientMetadata`, and `response.claimsAndScopeOverrideDetails` set to null, so a
  function must build the response object rather than write into it. Metadata that is not a JSON
  object, or a value that is not a JSON string (a number, boolean, null, object or array), refuses
  the request with `invalid_request`.
  Only `accessTokenGeneration` applies: its claims and scope changes reach the access token, while
  `idTokenGeneration` and `groupOverrideDetails` are ignored. The trigger cannot add, change or
  suppress `sub`, `client_id`, `token_use`, `version`, `username`, `iss`, `exp`, `iat`, `jti` or any
  `cognito:` claim, and an `aud` it adds must equal the client ID. It changes `scope` only through
  `scopesToAdd` and `scopesToSuppress`.
- Client-credentials returns only `access_token`, `token_type`, and `expires_in`; authorization-code
  redemption returns the Cognito access and refresh tokens, and an ID token when the granted scopes
  include `openid`; a refresh returns the same tokens without a refresh token.
- It validates requested OAuth scopes against the app client's `AllowedOAuthScopes` and the pool's registered resource-server scopes.
- It advertises the prefixed token endpoint in `/{userPoolId}/.well-known/openid-configuration`, or
  `https://<domain>/oauth2/token` when the pool has a custom domain (see Custom domains above).

## Sign-in Identifiers (`UsernameAttributes`)

Floci follows real Cognito semantics for pools created with `UsernameAttributes` (e.g.
`--username-attributes email`):

- `AdminCreateUser`/`SignUp` accept the email (or phone number) as the sign-in value, but the
  **canonical `Username` is an auto-generated, immutable UUID equal to `sub`**. The supplied email is
  stored as a mutable alias attribute.
- `ListUsers`, `AdminGetUser` and Lambda trigger `event.userName` all report the **UUID**, never the
  email; the email lives in the `email` attribute and in `event.request.userAttributes.email`.
- Sign-in resolves by the **current** email alias **or** the UUID. `SECRET_HASH` is validated against
  the exact `USERNAME` value sent: `Base64(HMAC-SHA256(USERNAME + clientId, clientSecret))`.
- In `CUSTOM_AUTH` / SRP flows, `ChallengeParameters.USERNAME` echoes the **UUID** (as real AWS does);
  the `RespondToAuthChallenge` `SECRET_HASH` is validated against the `USERNAME` sent that round. That
  `USERNAME` must still resolve to the session's user — the UUID or any of its current aliases — and a
  value naming a different user is rejected with `NotAuthorizedException`.
- The same holds for the `USERNAME` of the other challenge responses (`NEW_PASSWORD_REQUIRED`,
  `MFA_SETUP`, `SOFTWARE_TOKEN_MFA`, and the SMS and email MFA codes): the session keeps the UUID, and the
  email or phone number the user signed in with names the same user. The AWS Developer Guide says that with
  username attributes "you can use an email address or phone number in place of the username in all APIs
  except the ListUsers operation" (Working with user attributes). The one exception is the SRP password
  verifier, which has to use the `USER_ID_FOR_SRP` of the challenge, as AWS documents.
- `AdminUpdateUserAttributes` can change the email; afterwards sign-in works with the new email and
  fails with the old one, while `Username`/`sub` stay fixed.
- Duplicate email/phone on `AdminCreateUser`: `UsernameExistsException` ("User account already
  exists"), as on AWS, whether or not either address is verified. `ForceAliasCreation=true` does not
  move the address off the previous owner, because it is that user's username. On
  `AdminUpdateUserAttributes`, changing to an in-use alias throws `AliasExistsException`.

Pools **without** `UsernameAttributes` (classic pools, and pools using `AliasAttributes`) keep the
literal `Username` you supply, unchanged.

With `UsernameConfiguration.CaseSensitive=false`, username, email and `preferred_username`
lookups and duplicate checks ignore case. An omitted setting or `CaseSensitive=true` keeps
exact matching. Email sign-in still resolves to the same canonical UUID, and `SECRET_HASH`
uses the exact `USERNAME` sent in each request. Challenge responses follow the pool's case-sensitivity
setting too. Floci preserves stored casing in returned usernames, email addresses and
`preferred_username` values. AWS lowercases these values in case-insensitive pools.

### Token claims

Floci mirrors AWS's access-token / ID-token split:

- **Access token:** `sub`, `username` (the UUID), `scope` (`aws.cognito.signin.user.admin` for API
  sign-in, the granted OAuth scopes for an authorization code), `client_id`, `cognito:groups`,
  `jti`/`origin_jti`. It does **not** carry `cognito:username` or user attributes like `email`.
- **ID token:** `sub`, `cognito:username`, `aud`, and readable user attributes (`email`,
  `email_verified`, `phone_number`, `custom:*`, ...), with the claims of the user's groups. Attribute
  claims are filtered by the app client's `ReadAttributes` (an unset/empty list means all attributes
  are readable). `identities` is an array of objects in the token, where the user attribute holds the
  same array as JSON text.
- **Both tokens:** `auth_time` is when the user signed in, as on AWS. Tokens from an authorization
  code carry the time the user signed in at the login page or the identity provider, also when a
  managed login session skipped the form, and tokens from `REFRESH_TOKEN_AUTH`,
  `GetTokensFromRefreshToken` or the token endpoint's `refresh_token` grant keep the `auth_time` of
  the sign-in that issued the refresh token. A
  refresh token issued by an older Floci does not carry its sign-in time, so its tokens get the time
  it was issued.

As on AWS, a pre token generation trigger cannot suppress or override `sub`, `auth_time`, the access
token's `username` or the ID token's `cognito:username`; Floci ignores those entries in its response.

Not-found errors (`ResourceNotFoundException`, `UserNotFoundException`) return HTTP `400`, matching the
Cognito JSON protocol.

## Configuration

| Variable                                               | Default | Description                   |
|--------------------------------------------------------|---------|-------------------------------|
| `FLOCI_SERVICES_COGNITO_ENABLED`                       | `true`  | Enable or disable the service |
| `FLOCI_SERVICES_COGNITO_ENFORCE_TOKEN_VALIDITY_LIMITS` | `true`  | Reject app clients whose token validity is outside AWS's limits |

`CreateUserPoolClient` and `UpdateUserPoolClient` enforce AWS's token validity limits: access and
ID tokens between 5 minutes and 1 day, refresh tokens between 60 minutes and 3,650 days, each in
its `TokenValidityUnits` unit (hours for access and ID tokens, days for refresh tokens, by default).
A client outside them fails with `InvalidParameterException` (`Invalid range for token validity.`),
as on AWS. A `RefreshTokenValidity` of `0` is accepted and becomes AWS's 30-day default, stored in
the client's refresh token unit (`43200` for `minutes`). An update is checked as it is sent, since a
token validity or unit the request omits is reset to its default rather than kept. To keep tokens
shorter than AWS allows, for example a one-minute access token to test what happens
when it expires, set `FLOCI_SERVICES_COGNITO_ENFORCE_TOKEN_VALIDITY_LIMITS=false`
(`floci.services.cognito.enforce-token-validity-limits`).

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a user pool
POOL_ID=$(aws cognito-idp create-user-pool \
  --pool-name MyApp \
  --query UserPool.Id --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Register a resource server and scopes
aws cognito-idp create-resource-server \
  --user-pool-id $POOL_ID \
  --identifier notes \
  --name "Notes API" \
  --scopes ScopeName=read,ScopeDescription="Read notes" ScopeName=write,ScopeDescription="Write notes" \
  --endpoint-url $AWS_ENDPOINT_URL

# Create an app client
CLIENT_ID=$(aws cognito-idp create-user-pool-client \
  --user-pool-id $POOL_ID \
  --client-name my-client \
  --generate-secret \
  --allowed-o-auth-flows-user-pool-client \
  --allowed-o-auth-flows client_credentials \
  --allowed-o-auth-scopes notes/read notes/write \
  --query UserPoolClient.ClientId --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Retrieve the generated client secret
CLIENT_SECRET=$(aws cognito-idp describe-user-pool-client \
  --user-pool-id $POOL_ID \
  --client-id $CLIENT_ID \
  --query UserPoolClient.ClientSecret --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Create an app client without a secret for users who sign in with a password
USER_CLIENT_ID=$(aws cognito-idp create-user-pool-client \
  --user-pool-id $POOL_ID \
  --client-name my-user-client \
  --explicit-auth-flows ALLOW_USER_PASSWORD_AUTH ALLOW_REFRESH_TOKEN_AUTH \
  --query UserPoolClient.ClientId --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Create a user
aws cognito-idp admin-create-user \
  --user-pool-id $POOL_ID \
  --username alice@example.com \
  --temporary-password Temp1234! \
  --endpoint-url $AWS_ENDPOINT_URL

# Set a permanent password
aws cognito-idp admin-set-user-password \
  --user-pool-id $POOL_ID \
  --username alice@example.com \
  --password Perm1234! \
  --permanent \
  --endpoint-url $AWS_ENDPOINT_URL

# Authenticate
aws cognito-idp initiate-auth \
  --auth-flow USER_PASSWORD_AUTH \
  --client-id $USER_CLIENT_ID \
  --auth-parameters USERNAME=alice@example.com,PASSWORD=Perm1234! \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a group
aws cognito-idp create-group \
  --user-pool-id $POOL_ID \
  --group-name admin \
  --description "Admin group" \
  --endpoint-url $AWS_ENDPOINT_URL

# Add user to group
aws cognito-idp admin-add-user-to-group \
  --user-pool-id $POOL_ID \
  --group-name admin \
  --username alice@example.com \
  --endpoint-url $AWS_ENDPOINT_URL

# List groups for user
aws cognito-idp admin-list-groups-for-user \
  --user-pool-id $POOL_ID \
  --username alice@example.com \
  --endpoint-url $AWS_ENDPOINT_URL

# Fetch the pool discovery document
curl -s "$AWS_ENDPOINT_URL/$POOL_ID/.well-known/openid-configuration"

# Get a machine access token from the OAuth endpoint
curl -s \
  -X POST "$AWS_ENDPOINT_URL/cognito-idp/oauth2/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -u "$CLIENT_ID:$CLIENT_SECRET" \
  --data-urlencode "grant_type=client_credentials" \
  --data-urlencode "scope=notes/read notes/write"
```

## JWT Validation

Tokens issued by Floci can be validated using the discovery and JWKS endpoints:

```
http://localhost:4566/$POOL_ID/.well-known/openid-configuration
```

```
http://localhost:4566/$POOL_ID/.well-known/jwks.json
```

Tokens include the `cognito:groups` claim as a JSON array when the authenticated user belongs to one or more groups.
The ID token also carries the IAM roles of those groups in `cognito:roles`, and in `cognito:preferred_role` the role of
the group with the lowest `Precedence`, which is left out when groups tied at that precedence have different roles. A
pre token generation trigger that answers `groupOverrideDetails` replaces all three claims: what it leaves out is in no
token, and an empty object removes them. Suppressing `cognito:groups` removes the role claims with it, and a claim the
trigger both suppresses and replaces is suppressed.

Tokens issued by Cognito auth flows and the OAuth token endpoint use the emulator base URL plus the pool id:

```
http://localhost:4566/$POOL_ID
```

This keeps the issuer, discovery document, JWKS URL, and token endpoint internally consistent for local JWT validation while supporting LocalStack-style confidential clients and resource-server-backed scopes.
