# AWS IAM Identity Center OIDC

**Protocol:** REST JSON

**Endpoint:** `http://localhost:4566`

Floci emulates the IAM Identity Center OIDC registration and token endpoints used by public OAuth 2.0 clients.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `RegisterClient` | Registers a public OIDC client, persists its generated client credentials, and returns local authorization and token endpoints. |
| `StartDeviceAuthorization` | Validates a registered public client and creates a persisted short-lived device authorization challenge. |
| `CreateToken` | Exchanges device, PKCE authorization-code, or refresh-token grants for persisted bearer and refresh tokens. |
| `CreateTokenWithIAM` | Uses SigV4 and an application's IAM ActorPolicy to issue downscoped tokens for authorization-code, refresh-token, JWT-bearer, and token-exchange grants. |
<!-- floci:actions:end -->

`RegisterClient` supports the authorization-code, device-code, and refresh-token grant identifiers documented by AWS. Client registrations are persisted so later device authorization and token operations can authenticate the generated client ID and secret.

`StartDeviceAuthorization` validates the client credentials and stores the generated device and user codes for later token polling. Floci uses a 10-minute device-code lifetime and a 5-second polling interval as local emulator defaults.

`CreateToken` supports all three AWS-documented public-client grants. Device authorization can be completed locally by visiting the returned `/device?user_code=...` URL. Authorization Code uses the local `/authorize` endpoint with PKCE S256 and registered redirect URIs. Portal-capable local authorization never trusts a caller-selected identity: configure `FLOCI_SERVICES_SSOOIDC_LOCAL_PRINCIPAL_ID` to bind these local authorization helpers to one Identity Store principal. A mismatched `principal_id` is rejected, and when no local principal is configured the resulting public OIDC session is not associated with a Portal identity. Floci issues one-hour access tokens and 30-day refresh tokens as emulator defaults; the public API documentation does not define fixed lifetimes for these values. The `scope` request is intentionally ignored because AWS states that this operation always grants the scopes configured during client registration.

`CreateTokenWithIAM` requires SigV4 and reads the application's IAM authentication method, OAuth grants, and access scopes from the SSO Admin service. The application's ActorPolicy is evaluated as any resource-based policy is, for the IAM role session, user or account root that signed the request, whether or not IAM enforcement is on: a policy naming a role lets that role's sessions create tokens, an explicit deny wins, and conditions on the caller are read. An application with no ActorPolicy, or one whose `Version` is not `2012-10-17`, refuses every caller. Token Exchange requires a token issued to a different IAM application and an authorized target on one of the subject token's scopes.

JWT Bearer takes an assertion as the IAM Identity Center User Guide requires of a [trusted token issuer](https://docs.aws.amazon.com/singlesignon/latest/userguide/using-apps-with-trusted-token-issuer.html)'s tokens: a JWT signed with RS256 that carries `iss`, `sub`, `aud` and `exp`. Its `iss` must be the `IssuerUrl` of a trusted token issuer the grant lists, its `aud` one of the audiences the grant gives that issuer, and its signature must verify with the keys the issuer publishes, which Floci finds through OIDC discovery at `IssuerUrl`. The guide names no `kid` rule, so an assertion with no `kid` is verified with the issuer's key when its key set holds exactly one key (see [JWT signing keys](api-gateway.md#jwt-signing-keys)). An expired assertion is refused with `ExpiredTokenException`, and any other that fails with `InvalidGrantException`. The issuer is fetched under the [JWT issuer network policy](api-gateway.md#jwt-issuer-network-policy), so one on a local or private address needs `FLOCI_SECURITY_ALLOW_PRIVATE_JWT_TARGETS=true`. Identity Center also refuses an assertion whose `jti` it has already exchanged; Floci does not yet.

OIDC failures use the AWS response shape with `error` and `error_description`. The local emulator assigns a 90-day client-secret lifetime; AWS documents the expiration timestamp but does not publish a fixed lifetime for this operation.

See the [IAM Identity Center OIDC API Reference](https://docs.aws.amazon.com/singlesignon/latest/OIDCAPIReference/Welcome.html).

## IAM

With IAM enforcement on (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED`), a signed request is checked as the action AWS
checks for its operation, from the generated tables: `CreateTokenWithIAM`, and a `CreateToken` a caller signs, as
`sso-oauth:CreateTokenWithIAM`, refused with `AccessDeniedException` and status 400 as the API reference models it.
`RegisterClient`, `StartDeviceAuthorization` and `CreateToken` are operations AWS serves without credentials, so the
`aws sso login` flow stays unsigned and unchecked.

`CreateTokenWithIAM` is checked on the application its `clientId` names, which botocore documents as "This value is
an application ARN that has OAuth grants configured", the Service Reference's `Application` type of the `sso`
service (`arn:${Partition}:sso::${AccountId}:application/${InstanceId}/${ApplicationId}`): a grant or a Deny on one
application holds for that application alone. The IAM Identity Center User Guide says the application's own policy
"defines which IAM principals are authorized to call IAM authentication method API actions such as
CreateTokenWithIAM", its `Resource` "*" meaning "this application"; Floci reads that policy as well.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SSOOIDC_ENABLED` | `true` | Enable or disable IAM Identity Center OIDC |
