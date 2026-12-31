# STS

**Protocol:** Query (XML), `POST http://localhost:4566/` with `Action=` parameter

## Supported Actions

| Action | Description |
|---|---|
| `GetCallerIdentity` | Returns the account ID, user ID, and ARN |
| `AssumeRole` | Assume an IAM role, returns temporary credentials |
| `AssumeRoleWithWebIdentity` | Assume a role using a web identity token (OIDC) |
| `AssumeRoleWithSAML` | Assume a role using a SAML assertion |
| `GetSessionToken` | Get temporary credentials for an IAM user |
| `GetFederationToken` | Get temporary credentials for a federated user |
| `DecodeAuthorizationMessage` | Decode an encoded authorization failure message |
| `GetDelegatedAccessToken` | Exchange a delegation request's trade-in token for temporary credentials |
| `GetAccessKeyInfo` | Returns the account an access key ID belongs to |
| `AssumeRoot` | Opens a privileged session on a member account of the organization |
| `GetWebIdentityToken` | Returns a signed JWT representing the calling identity |

## Account-root token lifetime

`GetSessionToken` and `GetFederationToken` sessions issued to Floci's account-root
credential default to one hour and are capped at one hour, including larger valid
`DurationSeconds` requests. IAM users retain the requested duration and the
12-hour default. Existing input validation and temporary-caller rejection run
before credentials are registered.

## Request Constraints

Every operation that models a constraint is held to the one its model declares rather than to a
check written by hand, which is all ten that carry a member: `tools/aws/regen_sts_shapes.py`
vendors them and the walk is the one IAM reads its own file with. `GetCallerIdentity` models no
member at all, so there is nothing to read for it. One word of the
message differs between the two: STS quotes the offending value, `Value 'x' at 'serialNumber'`,
where IAM names the member and leaves it out, which is what each service's own captures carry (see
the [IAM service doc](iam.md)). Every violation
a request carries is reported in one `ValidationError`, in the order the model lists the members,
and a member that breaks two constraints is reported for both. A member sent empty is a member the
request carries, so it breaks its own length rather than reading as absent, and only a member the
request names nowhere is answered as null. A list arrives numbered under its own name,
`Audience.member.1` or the bare `Audience.1`. A list of strings is answered as a whole, the list
written where the value goes and its members' constraints nested, `Value '[...]' at 'audience'
failed to satisfy constraint: Member must satisfy constraint: [Member must have length less than or
equal to 1000, Member must have length greater than or equal to 1]`, as AWS's evaluation suite
records STS answering it (vendored in `src/main/resources/aws/iam-validation-answers.json`, which
the generator reads with IAM's). A member of a list of structures carries its fields under that
prefix as `Tags.member.1.Key` does, and is named `tags.1.member.key`, under the index the request
spelled.

What that adds is on `GetSessionToken`, whose `SerialNumber`, `TokenCode` and
`MinimumSessionTokenSize` were accepted and ignored: each is now held to its shape, so a serial
number under 9 characters, a token code that is not six digits or a token size past 4096 answers
400 where it used to answer credentials. The size asked for is the size issued, on every operation
that models the member rather than on `AssumeRoot` alone: each mints its token through one writer,
which holds it to the 200 characters this emulator mints when a request asks for less, since that
is what a minimum asks for.
`GetAccessKeyInfo` and `GetWebIdentityToken` answer the messages they already answered, from the
same bounds and the same patterns, and what moves there is that an access key ID breaking both its
length and its pattern is answered for both where the check it replaces stopped at the first.

A pattern is compiled as the model writes it, which is how STS reads it. `arnType`'s pattern ends
in the U+10000 to U+10FFFF range written as escapes of five and six hex digits, which are read as
four digits and the rest as literals, so the class runs from `0` to U+10FF: it takes in DEL and the
C1 controls, and holds no character above U+FFFF. AWS's evaluation suite records STS reading it so:
an entry of `PolicyArns` ending in U+0084 passes the character check and is refused as naming no
policy, a `TaskPolicyArn` holding DEL passes the pattern, and a `PrincipalArn` ending in DEL is
refused as an invalid principal rather than for the pattern. That holds on every member the shape
resolves to: `RoleArn` on the three assume-role operations, `PrincipalArn` on the SAML one, each
entry of `PolicyArns` on those three and on `GetFederationToken`, `TaskPolicyArn` on `AssumeRoot`
and the provided-context ARN on `AssumeRole`. `arnType` is the only shape in any vendored file that
carries such an escape.

The model says nothing about what counts as a number, so a `DurationSeconds` or a
`MinimumSessionTokenSize` that is no number at all stays `InvalidParameterValue`, answered before
the constraints, while a digit string is held to the range whatever width it overflows: a duration
of `99999999999` breaks the maximum rather than being called no integer. The whitespace around a
number is not part of it, both where the range is read and where the duration is then used, so a
`DurationSeconds` of ` 3600 ` is an hour rather than the default a raw parse would have fallen back
to, which is how IAM reads its own `maxItems`.

The seven operations read last answered an absent member from a check of their own, which named the
parameter as the request writes it, `RoleArn` rather than `roleArn`, and read a blank value as an
absent one. Both of those move onto the form above, so an `AssumeRole` missing `RoleSessionName` is
answered `Value null at 'roleSessionName' failed to satisfy constraint: Member must not be null`,
and one sending it empty breaks its minimum length instead, which is the reading the model gives
and the one the rest of this package already answers. What those seven gain is every bound the
model declares beside the required members: `RoleArn` at 20 to 2048 characters,
`RoleSessionName` at 2 to 64 of `[\w+=,.@-]`, `ExternalId`, `SourceIdentity`, `Policy`,
`PolicyArns`, `Tags`, `TransitiveTagKeys` and `ProvidedContexts` on `AssumeRole`, `SAMLAssertion`
at 4 to 100000 on `AssumeRoleWithSAML`, `WebIdentityToken` at 4 to 20000 and `ProviderId` at 4 to
2048 on `AssumeRoleWithWebIdentity`, `Name` at 2 to 32 on `GetFederationToken`, `EncodedMessage` at
1 to 10240 on `DecodeAuthorizationMessage`, and `TargetPrincipal` at 12 to 2048 on `AssumeRoot`,
whose own length check said the same thing by hand. Each operation keeps the refusals it answers
ahead of the constraints: `GetFederationToken` and `GetSessionToken` still turn away session
credentials first, and `AssumeRoot` still refuses the global endpoint first.

One reading is Floci's own. `TradeInToken` on `GetDelegatedAccessToken` is required and carries no
length at all, so a request sending it empty is a request that carries it: it reaches the lookup
and is answered `ExpiredTradeInTokenException`, the refusal any token that cannot be redeemed gets,
where the check it replaces called it absent. Nothing published says what AWS answers an empty
trade-in token, and the model is what is in hand, so the blank is read as the value it is.

`AssumeRoleWithSAML` is refused with `AccessDenied` on a role IAM Identity Center manages, one whose name starts
with `AWSReservedSSO_`, whatever its trust policy says.

SAML role sessions reject `DurationSeconds` above the target role maximum. Accepted requests retain the shorter assertion expiration.

A SAML role session is named after the assertion's `https://aws.amazon.com/SAML/Attributes/RoleSessionName`
attribute, which is also the `sts:RoleSessionName` the role's trust policy reads. A value outside
`[a-zA-Z_0-9+=,.@-]{2,64}` is refused with `InvalidIdentityToken` and the message
`RoleSessionName in AuthnResponse must match [a-zA-Z_0-9+=,.@-]{2,64}`. AWS refuses an assertion
without the attribute; Floci accepts it, names the session after the assertion's subject, and leaves
`sts:RoleSessionName` out of the request context, so a trust policy that requires a session name
refuses it.

## Privileged Root Sessions

`AssumeRoot` returns "short term credentials you can use to perform privileged tasks on a member
account in your organization". The session acts as that member account's root user, which no
identity policy grants or denies, scoped by the `TaskPolicyArn` the request names: the five AWS
managed policies the model names for it, under `arn:aws:iam::aws:policy/root-task/`, each deny
everything they do not name, so the policy is the whole of the session's bound. Whose policy it is
counts as much as where it sits: a customer-managed policy can carry the same path, and installing
one would bound the session by whatever that document allows, so only AWS's own are accepted and
anything else is refused.

The caller has to be able to manage root access: the management account or a delegated
administrator for IAM, in an organization with All features and trusted access for IAM enabled, and
with `RootSessions` on. The target has to be a member account other than the management account,
privileged tasks being what the management account performs on members. `DurationSeconds` is 0 to
900 and defaults to 900, "the maximum session duration of 900 seconds (15 minutes)".

Three things are deviations rather than readings, since the operation models only
`RegionDisabledException` and `ExpiredTokenException`:

- Every caller, target and feature refusal is `AccessDenied` 403, and a task policy outside the
  root-task path is a `ValidationError`, which is the shape every other member violation answers.
- "You cannot use root user credentials to call sts:AssumeRoot" is the guide's rule; what is
  decided here is which credential that means. Both the one resolving to a root ARN, a privileged
  session opening another among them, and the bare 12-digit account-id key are refused, the latter
  because the enforcement filter already reads it as "floci's account-root principal, never an IAM
  user's key". A privileged session is therefore opened by an IAM user or role of the management
  account, as on AWS, rather than by the account itself.
- "The global endpoint is not supported for AssumeRoot" is refused when the request arrives on the
  partition's global STS host. A request to a local host carries no such name, and the signing
  region cannot tell the two apart, so there is nothing to refuse there.

`MinimumSessionTokenSize` pads the token to at least the size asked for, held to the 0 to 4096 the
model declares, "The value must not exceed 4,096 bytes", since the size asked for is the size
materialized. Out of that range is a `ValidationError` and a value that is no integer an
`InvalidParameterValue`, the pair `DurationSeconds` already answers. This was the first operation to
materialize the member and is no longer the only one, the five others that model it reading it
through the same writer.

What the session cost is published as the two members this response declares, `SessionTokenSize`
carrying the token's size in bytes and `SessionTokenUtilization` that size as the percentage of the
4,096-byte limit it consumes, which is what the reference defines each as. The
[IAM service doc](iam.md#what-a-sessions-token-costs-and-when-it-is-refused) carries the measure
behind both, this operation carrying no state into its token, and the deprecated member the pair
replaces is not declared here at all.

The audit reads the `IAMAuditRootUserCredentials` task policy allows name the member account's root
user when they are called with no `UserName`, which is what that policy's own `arn:aws:iam::*:root`
asks for. Floci keeps no user record for a root user, so those reads answer `NoSuchEntity` rather
than the credentials report AWS returns.

## Access Key Info

`GetAccessKeyInfo` answers the account an access key ID belongs to, and nothing about the key
itself: AWS states that the operation "does not indicate the state of the access key. The key might
be active, inactive, or deleted", so an inactive key answers its account the same as an active one.
A long-term `AKIA` key resolves through the account that holds it and a temporary `ASIA` key through
the session that minted it. The ID is read against its own shape first, the 16 to 128 characters of
`[\w]` the model declares, which answers `ValidationError` before any lookup.

An ID the account never issued answers `ValidationError` with status 400 and "Access key ID is not
valid.", a sentence carrying neither the ID nor a validation-error count. The operation models no
errors at all and the reference says only that "providing a deleted access key might return an
error that the key doesn't exist", so this answer comes from a capture from a real account on
2026-10-31, which answered an `AKIA` and an `ASIA` ID alike that way. It settles a question this
emulator had left open: AWS refuses an ID it never issued rather than reading the account out of
it, so minting IDs that carry their account would buy nothing here.

## Delegated Access Token

`GetDelegatedAccessToken` takes the exchange token an IAM delegation request released and answers
credentials in the customer's account, acting as the identity that approved the request, which is
the `AssumedPrincipal` it returns. Accepting a request records the identity that called it, and
that is the identity mapped to the delegated credential, so a request its owner forwarded to an
administrator for approval hands over the administrator's access rather than the owner's. The
credentials expire at the moment the customer released the token plus the request's
`SessionDuration`, not at the exchange, so the same token can be exchanged repeatedly and every
session it mints ends at the same time.

The credentials carry the permissions of that identity. AWS bounds them by the permission policy it
renders from the partner's registered policy template, which no API registers, so Floci bounds them
by the approving identity's own permissions: a user's policies and boundary, the account's access
where the account root approved the request, and nothing at all where that identity no longer
exists.

Only the account that filed the delegation request may exchange its token; any other account gets
`AccessDenied`. A token past its window, and a token nothing matches, both answer
`ExpiredTradeInTokenException`. `PackedPolicySize` is not returned, the model deprecating it and
stating it is not populated for this operation. See the delegation request section of the
[IAM service doc](iam.md) for the lifecycle that issues the token.

## Web Identity Tokens

`GetWebIdentityToken` answers "a signed JSON Web Token (JWT) that represents the calling AWS
identity", for authenticating to an external service that supports OIDC discovery. The issuer is
IAM's: outbound web identity federation mints one issuer URL per account, and the token names it as
`iss`, so the operation reads the switch behind that URL and answers
`OutboundWebIdentityFederationDisabledException` while the feature is off rather than IAM's own
`FeatureDisabled`. The declared constraints are read ahead of the switch, as everywhere else in
this package: `Audience` is required and holds 1 to 10 audiences of 1 to 1000 characters,
`SigningAlgorithm` is required at a fixed length of 5, `DurationSeconds` is 60 to 3600 and defaults
to 300, and `Tags` is at most 50 tags whose keys and values carry their own lengths and pattern. An
audience sent empty is an audience that is present, so it breaks the minimum length rather than
reading as absent, and an audience numbered but never sent is how an absent list arrives, so a
request naming none of them is the required member reading as null.

A session cannot outlive itself. `SessionDurationEscalationException` is what a caller holding
temporary credentials gets when the requested duration would run past the moment its own session
ends, which is the sentence the reference gives that error: "You cannot use this operation to
extend the lifetime of a session beyond what was granted when the session was originally created."
A long-term key names no session and is bounded only by the 3600-second maximum.

A temporary credential with no live session behind it is refused with `ExpiredTokenException`, the
wording the enforcement filter answers for an expired session, rather than read as a caller Floci
cannot identify. An unresolvable caller is the account root stand-in elsewhere in this package,
which is what `GetCallerIdentity` answers for an unknown key, and a token is not a request: its
subject is signed and outlives the call, so a session that has already gone does not get one
naming the account root. An unknown long-term key keeps the stand-in.

The claim layout is the one the IAM User Guide publishes. The standard OIDC claims sit at the top
level, `iss`, `aud`, `sub`, `iat`, `exp` and `jti`, with the caller's ARN as the subject (for a role
session, the role's ARN, path included, rather than the assumed-role session ARN), and the
custom claims are nested under the `https://sts.amazonaws.com/` namespace: `aws_account` for the
account the token was asked for, `source_region` for the region it was asked from, and the
request's tags under `request_tags`. The guide notes that "all these claims may not be present in
a token at the same time", so the organization, principal tag and session context claims it also
lists are left out rather than invented, and `request_tags` is absent from a token whose request
named no tags. The nesting is what keeps a tag off a claim STS sets, a tag named `exp` being a key
under `request_tags` rather than the claim that chooses the token's lifetime.

Two answers here are Floci's readings. `jwtAlgorithmType` publishes a fixed length of 5 and no enum, so a
five-character value that is neither `RS256` nor `ES384` is answered with the enum violation this
package renders for a value outside a documented set, the two values coming from the reference
rather than from the model. It is reported where the model lists that member, ahead of anything the
tags break, and a value the declared length already refuses is not read against the set as well.
The global endpoint is refused because the reference says "The
GetWebIdentityToken API is not available on the STS Global endpoint" without giving the refusal, so
it borrows the wording AWS publishes for `AssumeRoot`; a request to a local host names no such
endpoint and is not refused. `JWTPayloadSizeExceededException` is modelled and nothing published
says what the maximum payload is, so no size is invented here to refuse a request with.

The signing key is the account's, minted on first use per algorithm and stored, so a restart does
not invalidate a token already handed out. `RS256` signs with a 2048-bit RSA key and `ES384` with
P-384, whose signature is the raw `R || S` pair JWS defines rather than the DER sequence a default
ECDSA signer returns.

### Verifying a token

AWS publishes the verification keys at the issuer itself, under
`/.well-known/openid-configuration` and `/.well-known/jwks.json`. The issuer's host
(`https://<uuid>.tokens.sts.global.api.aws`) does not reach Floci, so the two documents are served
under a Floci route keyed by the issuer's UUID, its first host label:

| Route | Serves |
|---|---|
| `GET /_floci/sts/web-identity/<uuid>/.well-known/openid-configuration` | The OIDC discovery document |
| `GET /_floci/sts/web-identity/<uuid>/.well-known/jwks.json` | The account's verification keys |

A relying party fetches them without AWS credentials, as it would from AWS, and the UUID tells Floci
which account's keys to answer with. The token's `iss` keeps AWS's form, and the discovery document
names it as `issuer`, which is what a verifier compares, while `jwks_uri` points at the key route
above. A stack that would rather write both URLs once, in its compose file, than read the issuer at
startup can fix the default account's UUID with
`FLOCI_SERVICES_IAM_OUTBOUND_FEDERATION_ISSUER_ID` (see
[IAM, Account Properties and Outbound Federation](iam.md#account-properties-and-outbound-federation)).
Point the relying party's JWKS URL (or its discovery URL) at Floci:

```bash
ISSUER=$(aws iam get-outbound-web-identity-federation-info --endpoint-url $AWS_ENDPOINT_URL \
  --query IssuerIdentifier --output text)
ID=$(echo "$ISSUER" | sed -E 's#https://([^.]+)\..*#\1#')
curl -s "$AWS_ENDPOINT_URL/_floci/sts/web-identity/$ID/.well-known/jwks.json"
```

The key set holds one key per algorithm, in the shape of the sample the IAM User Guide gives: the
`ES384` key with `kty` `EC`, `alg` and `crv` `P-384`, and the `RS256` key with `kty` `RSA`, its
modulus and exponent. Both are minted on the first read if no token has used them yet, so a key set
cached before the first token already holds that token's key. AWS does not publish its discovery
document, so Floci's carries the members OpenID Connect Discovery requires and no more: `issuer`,
`jwks_uri`, `response_types_supported`, `subject_types_supported` and
`id_token_signing_alg_values_supported` (`RS256` and `ES384`).

The documents stay served while the feature is disabled. The issuer outlives a disable, and so do
the tokens already minted under it, which a relying party still has to verify until they expire.
AWS does not document this either way, so it is Floci's reading. An issuer no account was given
answers 404.

## CloudTrail

STS calls reach a logging trail as management events, with the read-only flag and response elements AWS records for
each call and without secrets. See [CloudTrail STS coverage](cloudtrail.md#sts-coverage).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_IAM_ENABLED` | `true` | Enable or disable IAM and STS together; STS has no switch of its own |

## Session Token and Federation Token Permissions

`GetSessionToken` and `GetFederationToken` reject temporary callers with `AccessDenied` before issuing credentials,
including when IAM policy enforcement is disabled. Use a long-term IAM user or account key.
For an authenticated temporary caller, `GetFederationToken` returns
`Cannot call GetFederationToken with session credentials` with either enforcement setting.

When `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, credentials from `GetSessionToken` and `GetFederationToken`
are evaluated as the identity whose long-term key signed the call, as on AWS:

- `GetSessionToken` credentials have the permissions of that IAM user, or of the account root when its key minted them,
  still bounded by the account's service control policies. Whatever those allow, they reach no IAM operation unless an
  MFA device minted the session, and no STS operation but `AssumeRole`, `GetCallerIdentity`, `GetScopedCredentials`,
  `GetWebIdentityToken` and `GetDelegatedAccessToken`; see [MFA](#mfa).
- `GetFederationToken` credentials have no permissions without a session policy (`Policy` or `PolicyArns`). With one,
  they have the intersection of that policy and the permissions of the IAM user that minted them, never those of a role
  that shares the federated user's name. A resource policy naming the federated user's ARN can grant access on its own,
  but not past an explicit `Deny` in the user's policies or permissions boundary. Whatever their policies allow, they
  cannot call any IAM operation, nor any STS operation except `GetCallerIdentity`, `GetScopedCredentials` and
  `GetDelegatedAccessToken`. These limit API operations alone, the ones botocore's IAM and STS models define, so an
  action that is no operation, as `iam:PassRole` or the `sts:GetServiceBearerToken` a CodeArtifact token needs, is
  decided by the session's policies.

Both lists of STS operations come from the API reference pages of `GetSessionToken` and `GetFederationToken`, through
`tools/aws/fetch_sts_session_limits.py` and `tools/aws/regen_sts_shapes.py` into `sts-request-shapes.json`.

The managed policies that `AssumeRole`, `AssumeRoleWithSAML`, `AssumeRoleWithWebIdentity` and `GetFederationToken` name
in `PolicyArns` restrict the session together with its inline `Policy`: "The resulting session's permissions are the
intersection of the role's identity-based policy and the session policies"
([AssumeRole](https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRole.html)). One of the session policies
has to allow a request, and a `Deny` in any of them refuses it. Each is a policy managed by AWS or one of the account
of the role or user: "The policies must exist in the same account as the role."

What STS answers a request naming them wrongly is what AWS's evaluation suite records it answering, vendored by
`tools/aws/fetch_sts_policy_arn_answers.py` into `sts-policy-arn-answers.json`, each refusal a `ValidationError` 400:

- more ARNs than the ten botocore documents for the member, on `AssumeRole` and `AssumeRoleWithWebIdentity`: "The limit
  of ARNs for the PolicyArns parameter was exceeded. 10 ARNs can be requested at most in an API request."
- an ARN that the Service Reference's format for a managed policy does not describe, on `AssumeRole` and
  `AssumeRoleWithSAML`: "At least one ARN in the request is not an IAM Managed Policy ARN."
- a policy ARN whose path or name is longer than `CreatePolicy` lets a policy's be, 512 and 128 characters, so that no
  policy could have it: "PolicyDescriptorType(arn=<arn>) is not a valid ARN" on `AssumeRole`, and "The specified ARN
  in the PolicyArns parameter is not valid: <arn>." on `AssumeRoleWithSAML`.
- an ARN of no policy, on `AssumeRole`: "At least one Policy ARN in the PolicyArns parameter does not match an existing
  IAM Managed Policy ARN."

`AssumeRoleWithSAML` answers these before it looks for its SAML provider, as the suite records it doing. Nothing else is
recorded, in the suite's STS checks and recordings and its IAM recordings, the API reference and user guides, AWS's
emulator's code, tests and issues, or a code search for each message, and the two operations recorded word the same
refusal differently. So `AssumeRoleWithSAML` takes an ARN of no policy and more than ten ARNs,
`AssumeRoleWithWebIdentity` takes any ARN within the count, and `GetFederationToken` takes all of them: each such ARN
allows the session nothing, also once a policy is created under it. Where one request breaks several of these, which is
answered first is not recorded either. The count is answered first, then the form of every ARN, the form of an ARN
coming before a lookup as it does on `AssumeRoleWithSAML`. Whether a policy exists is answered last, once the role's
trust policy allows the caller the session, so a caller the role does not trust is refused alike whatever policies its
account holds; the suite records it of a role that trusts the caller, so this order is not recorded either.

A policy is read at its default version when a request is made, so a change to it holds for a session made before, and
one deleted since allows nothing, also once another policy is created under its ARN. That is Floci's own reading: AWS's
documentation does not say what a session does when one of its policies changes or is deleted.

A session minted with another session's temporary credentials, which AWS does not accept here, with an inactive access
key or one that belongs to another account, or by an IAM user since deleted and recreated under the same name, is not
a valid credential: it is refused like an unknown access key. A session of an IAM user renamed since goes on acting as
that user under its new name, as the user's access keys do: IAM finds the user by the unique ID a rename keeps, even
once another user takes the old name. A key IAM does not know anywhere mints sessions that act as the account root, as
the key itself does.

## MFA

`GetSessionToken` and `AssumeRole` read `SerialNumber` and `TokenCode`. AWS describes the pair on
both: `SerialNumber` is "the identification number of the MFA device that is associated with the IAM
user who is making the GetSessionToken call", and `TokenCode` is "the value provided by the MFA
device", six digits. Floci holds the code to the seed of the virtual MFA device that serial names,
with the one step of drift `EnableMFADevice` allows, and the device has to be enabled for the
identity that signed the call: a serial naming a device enabled for somebody else authenticates
nobody. The window is the wall clock's, as it is on the IAM actions that take codes, since the code
comes from a device keeping time of its own rather than from the emulator's clock.

A call that names neither parameter claims nothing and keeps whatever its own credentials carry, so
a session minted behind a device assumes a role as an MFA-authenticated caller without naming the
device again: "because temporary credentials returned by `GetSessionToken` include MFA information,
you can check for MFA in individual API operations made by the credentials". A call that names
either one is a claim of MFA and has to make it good, a code naming no device and a device with no
code both proving nothing, and the code is spent once it authenticates: RFC 6238 has a verifier
"MUST NOT accept the second attempt of the OTP generated for the same time step", so one code mints
one session rather than every session its window allows. A key IAM holds nowhere is the one caller
whose claim is taken as made, there being no identity behind it whose devices could be checked,
which is the reading Floci already takes of such a key everywhere else. A claim that fails is
refused with `AccessDenied` (403),
which is the outcome AWS documents ("an incorrect MFA code causes the API to return an access denied
error", and for `AssumeRole` "if the role being assumed requires MFA and if the TokenCode value is
missing or expired, the AssumeRole call returns an access denied error"). The sentence Floci writes
with it is its own, the one the IAM actions already write for a code that does not match, since AWS
publishes no message for this refusal.

What the authentication then buys differs by operation, and AWS draws the line itself. A
`GetSessionToken` session carries it onward: a request signed with it has
`aws:MultiFactorAuthPresent` as `true` and `aws:MultiFactorAuthAge` as the seconds since the device
was used, which [IAM](iam.md#condition-keys-floci-populates) populates, "because temporary
credentials returned by `GetSessionToken` include MFA information, you can check for MFA in
individual API operations made by the credentials". An `AssumeRole` session does not: "the temporary
credentials returned by `AssumeRole` do not include MFA information in the context, so you cannot
check individual API operations for MFA", and "once the user has assumed the role, no further MFA
checks are made". So a role session publishes the key as `false` whatever device got it issued, and
Floci records none on it.

The device a call presents is part of that request's own context, which is how a long-term key
reaches an MFA-protected role at all. A trust policy may require it, AWS's own example being
`"Condition": {"Bool": {"aws:MultiFactorAuthPresent": true}}`, and then "if the caller does not
include valid MFA information, the request to assume the role is denied". The caller's own
permission to make the call is read against that same context, since AWS denies such a request when
"users have not been MFA authenticated, or if they provide an invalid MFA device identifier or
invalid TOTP", so an identity policy conditioned on MFA for `sts:AssumeRole` is satisfied by the
device the call carries.

What a session token then reaches is narrower than its policies, and under
[enforcement](iam.md#iam-enforcement-mode) Floci holds it to that. The reference limits these
credentials twice over (`GetSessionToken`, "Permissions"): "You cannot call any IAM API operations
unless MFA authentication information is included in the request", and "You cannot call any AWS STS
API except AssumeRole, GetCallerIdentity, GetScopedCredentials, GetWebIdentityToken, or
GetDelegatedAccessToken." So a session minted behind a device calls IAM as its own user may, one
minted without a device is refused every IAM operation whatever its policies allow, and neither
reaches an STS operation other than those five. The
refusal is `AccessDenied` with `Cannot call <Operation> with session credentials`, the sentence
`GetSessionToken` and `GetFederationToken` already answer a session caller with, and the IAM half
adds `that include no MFA information` to name what the credentials do not carry. AWS publishes no
sentence for either refusal, so both are Floci's own wording for the case.

Two readings of the rule differ, and Floci follows the API reference. The IAM User Guide's
"Choosing between GetSessionToken and AssumeRole" compresses the pair into one sentence, that such
credentials "can access IAM and AWS STS API operations *only* if you include MFA information in the
request for credentials", which reads as though a device opened the rest of STS as well. The
reference publishes the two bullets apart and conditions only the IAM one on MFA, so here a device
buys IAM and no more of STS. The two readings agree on a session that carries no device.

These limits are read where every other authorization decision is, so they apply under
`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` and nowhere else, while the two operations that take
long-term credentials only refuse a session caller with either setting, as above. An assumed-role
session carries none of them: AWS keeps `GetFederationToken` and `GetSessionToken` from it and
nothing further, and those two operations turn it away themselves.

## Trust Policy Enforcement

`AssumeRole` and `AssumeRoleWithWebIdentity` require the target role to exist in IAM, returning `AccessDenied` (403)
if it does not.

`AssumeRole` rejects a `DurationSeconds` above the role's `MaxSessionDuration` with
`ValidationError` (400), after trust validation and before registering credentials. The exact
role limit is accepted; an omitted duration defaults to 3600 seconds. This role setting is
checked even when IAM policy enforcement is disabled.

When `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, `AssumeRole` also evaluates the target role's trust policy
(`AssumeRolePolicyDocument`) against the caller and returns `AccessDenied` if it is not permitted. AWS principal
forms are matched: `"*"`, an account id, an account-root ARN (`arn:aws:iam::<acct>:root`), and exact principal ARNs;
and an explicit `Deny` always wins. Both `Action` and `NotAction` elements are honored when matching `sts:AssumeRole`.
Unless the trust policy grants the call on its own within the role's account (below), the caller's own identity
policy must allow `sts:AssumeRole` too, evaluated against the role's ARN, so a policy can
allow assuming one role and not another. Other STS actions are evaluated against `*`, whatever `RoleArn` they carry.
That evaluation sees the request's `sts:RoleSessionName`, `sts:ExternalId` when the caller passes `ExternalId`, and
`sts:TransitiveTagKeys` when it names transitive tag keys, each of `TransitiveTagKeys`' members, as the trust policy
does: the [Service Authorization Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_awssecuritytokenservice.html)
lists them among the condition keys of `AssumeRole`, so an identity policy can require a session name, such as
`"sts:RoleSessionName": "${aws:username}"`, or an external ID, and a `Deny` conditioned on any of them applies only
when it matches.

The trust policy reads the [global condition keys](iam.md#condition-keys-floci-populates) of the request as
well, `aws:SourceIp`, `aws:SecureTransport`, `aws:RequestedRegion` and `aws:CurrentTime` among them. The trust
policy of `AssumeRoleWithSAML` and `AssumeRoleWithWebIdentity` reads them too, with enforcement off as with it
on. No AWS credentials sign these two, so they carry no key of a signer, such as `aws:PrincipalIsAWSService`.

The trust policy is the role's resource-based policy, and IAM enforcement evaluates it as it does a bucket or a
queue policy, with the role as its resource, since a trust policy names no `Resource`. Within the role's account, an
`Allow` that names the caller grants the call without an identity policy of the caller's: the
[AssumeRole API reference](https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRole.html) lets a user
assume a role in the same account either through "a policy to the user that allows the user to call `AssumeRole`
(as long as the role's trust policy trusts the account)" or by adding "the user as a principal directly in the
role's trust policy", because "the role's trust policy acts as an IAM resource-based policy. When a resource-based
policy grants access to a principal in the same account, no additional identity-based policy is required". The same
holds for a role session whose role, or session, the trust policy names, and for `"*"`. A grant to an IAM user's
exact ARN is not limited by the user's permissions boundary either
([policy evaluation logic](https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_evaluation-logic_policy-eval-denyallow.html):
"not limited by an implicit deny in an identity-based policy or permissions boundary"), while a grant to a role's
ARN is ("limited by an implicit deny in a permissions boundary or session policy"). A trust policy that names the
account (its id or its root ARN) still needs the caller's identity policy. For a role in another account, both the
caller's identity policy and the trust policy have to allow the call
([cross-account policy evaluation](https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_evaluation-logic-cross-account.html):
"The request is allowed only if both evaluations return a decision of `Allow`"), so IAM enforcement refuses an IAM
user or a role session the trust policy does not allow before STS does. An explicit `Deny` in the trust policy, in
any of the caller's policies or in the account's SCPs refuses the call.

The caller is the account that owns the request's credentials, whether they sign the
`Authorization` header or a presigned query string: an IAM user's or a role session's access key
belongs to its own account, not to the default one. A role session matches a `Principal` that
names its session ARN or its role's ARN, path included.

`Condition` blocks are evaluated with the same operators as identity and resource policies. The
request context holds `sts:RoleSessionName`, `sts:ExternalId` when the caller passes `ExternalId`,
`sts:TransitiveTagKeys` when it names transitive tag keys (none for a request naming none, which a `Null` condition
tells apart), `aws:PrincipalArn` (for a caller using assumed-role credentials, the role's ARN with its path, as on AWS),
`aws:PrincipalAccount`, `aws:ResourceAccount`, `aws:RequestedRegion`,
`aws:PrincipalIsAWSService` and the request's other global keys, `aws:SourceIp`, `aws:SecureTransport`,
`aws:UserAgent` and `aws:CurrentTime` among them. A trust policy that requires `sts:ExternalId`, the confused-deputy
guard, refuses a call that omits it or passes another value, and a conditional `Deny` applies only
when its condition matches.

`aws:PrincipalTag/<key>` contains the stored tags of the calling IAM user or assumed role, with
the session tags its credentials were minted with over them, as [Session Tags](#session-tags)
below describes. The target role's tags do not supply the caller's principal tags. A chained
request reads the current caller role's tags and its own session tags; tags on the user that
originally assumed it are not inherited, and neither are the transitive session tags AWS carries
into a chained session.

A trust policy with a statement whose `Effect` is not exactly `Allow` or `Deny`, or whose
`Condition` is not an object of non-empty operator objects, lets no one assume the role, the same
on `AssumeRole`, `AssumeRoleWithWebIdentity` and `AssumeRoleWithSAML`. IAM refuses such a document
when it is written; Floci stores it as given, so the whole document is refused when it is read.

### Session Tags

A session carries tags of its own, and its requests publish them as `aws:PrincipalTag/<key>`:
"when you request a session, you can specify principal tags as the session tags. The tags apply to
requests that you make using the session's credentials." Each operation takes them where AWS
publishes them for it, which the model says the same way, three of the six declaring no `Tags`
member at all:

| Operation | Where a session tag comes from |
|-----------|-------------------------------|
| `AssumeRole` | the request's `Tags` member |
| `AssumeRoleWithSAML` | the assertion's `https://aws.amazon.com/SAML/Attributes/PrincipalTag:<key>` attributes |
| `AssumeRoleWithWebIdentity` | the token's `https://aws.amazon.com/tags` claims, in either published format |
| `GetFederationToken` | the request's `Tags` member |
| `GetSessionToken`, `AssumeRoot` | nothing: neither declares a way to pass one |

A role's trust policy has to permit the tagging as well as the assume: "when using session tags,
trust policies for all roles connected to the identity provider passing tags must have the
sts:TagSession permission. For roles without this permission in the trust policy, the AssumeRole
operation fails." All three assume operations read their trust policy for `sts:TagSession` when the
request, the assertion or the token carries a tag, with the same principals and conditions as the
assume itself, and answer `AccessDenied` naming that action when it is not allowed. An untagged
request is not held to it. The action is generated data: `AssumeRole`'s is the tagging action the
generated `iam-tag-on-create.json` gives it, and the federated operations', which the Service
Authorization Reference lists no authorized actions for, is the companion the generated
`iam-authorized-actions.json` gives each from the session tags page, vendored into
`tools/aws/sources/sts-session-tags.json` by `tools/aws/fetch_sts_session_tags.py`. The same
companions name where the tags arrive, the assertion's
`https://aws.amazon.com/SAML/Attributes/PrincipalTag:{TagKey}` attributes and the token's
`https://aws.amazon.com/tags` claim, which is what the assertion and the token are read under.
`AssumeRole` reads its trust policy under the enforcement this section describes, so the permission
is read there too; the assertion and the token are read against their trust policy on every call, as
they always have been.

The tags an assertion or a token passes are request tags of its trust policy as well, as
`aws:RequestTag/<key>` and `aws:TagKeys`, the keys the Service Authorization Reference gives both
actions, written as an `AssumeRole`'s are. The IAM user guide's SAML ABAC tutorial has a trust
policy reading them on the assume and the tagging alike, "aws:RequestTag/access-team" required to be
`eng` or `qas`, so a statement requiring a tag allows an assertion passing one of its values and not
one passing another or none.

A federated trust policy's `Condition` is read by the condition engine every other policy is, as an
`AssumeRole`'s is, so it takes every operator AWS gives, the set operators (`ForAllValues`,
`ForAnyValue`), `...IfExists` and `Null` among them, with their usual reading of a key the request
does not carry. Its context holds the assertion's claims under the Service Authorization Reference's
`saml:` keys (`saml:aud`, `saml:sub`, `saml:iss`, `saml:namequalifier`), or the token's under its
issuer's prefix, each read under that prefix alone, `sts:RoleSessionName`, the role's tags, the
request tags, the source identity, and the request's global keys, those of its connection among them
(`aws:SourceIp`, `aws:SecureTransport`, `aws:UserAgent`, `aws:referer`) and those of a signer left out.
The token's keys are those the IAM User Guide's Default mapping gives, which it says to "use ... if
your IdP is not listed in the tab options": `<issuer>:sub`,
`<issuer>:aud`, `<issuer>:oaud`, `<issuer>:amr` and `<issuer>:email`, each read from the claim the
guide names, and absent where the token sets none. `<issuer>:aud` is the one audience the token was
accepted for, the one the response returns as `Audience`: its `azp` where it sets one, as "AWS STS
will use the value in the azp claim as the aud claim", or else its `aud`, which lists a single
audience where the token sets no `azp`, as the Service Authorization Reference types the key
`String`, a single value. `<issuer>:oaud` is the token's `aud`, each audience its list names, whether
or not the token sets `azp`, and `<issuer>:amr` each value of its `amr`. `webIdentityClaims` in the
generated `iam-authorized-actions.json` gives the mapping, from the guide's pages vendored by
`tools/aws/fetch_sts_oidc_claim_keys.py`. A key that is multivalued, as `aws:TagKeys` is, takes a set operator, as AWS says
"multivalued context keys require a condition set operator", and a negated operator over an empty
list of values holds, the NOR of no values.

The caller's own policy is read for it as well, and that half was already here: the generated
tagging table has `sts:AssumeRole` and `sts:GetFederationToken` requiring `sts:TagSession` of a
request that carries `Tags`, which [enforcement](iam.md#iam-enforcement-mode) reads before the
operation runs, answering `User: <caller> is not authorized to perform: sts:TagSession on resource:
<resource>` with the policy type that refused it. So a tagged
`AssumeRole` is held to both permissions, the caller's and the role's, and a tagged
`GetFederationToken` to the caller's alone, having no trust policy to read. The two operations that
take their tags from an assertion or a token carry no `Tags` member, so nothing asks their caller's
policy for the action and the trust policy is the whole of it.

The tags an `AssumeRole` passes are in the trust policy's context too, as `aws:RequestTag/<key>` and
`aws:TagKeys`, read from its `Tags` through the generated `iam-tag-on-create.json` as the caller's own
policies read them, beside the session name and external ID that `request-condition-keys.json` gives
the action. The list is read as STS reads it, `Tags.member.N` or the bare `Tags.N` at every number
sent, so a tag the session takes is a tag the trust policy sees. The session tags page has a trust
policy reading both: with `aws:RequestTag` "you can allow the principal to pass the specified session
tags, but only with the specified values", and with `aws:TagKeys` "pass only session tags with the
specified tag keys". The assume and the `sts:TagSession`
permission are each read once for every set of tags a reading of the list gives, past a gap in its
numbering, as the caller's policies are, so a `Deny` on a tag holds however the list is numbered. A request passing no tags carries neither key, so a trust statement
that requires one does not allow it.

The session's tags sit over the tags of the identity it acts as. For a role session that is the
role's own tags, for a federated user the tags of the user whose key minted it, "the session
principal tags include the user tags and the passed session tags", and a session tag "overrides the
role" tag of the same key. The key is matched without case, as IAM matches a tag key on a user or a
role, so a session passing `Department` replaces a `department` the role carries and the session's
own spelling is the one published. An `AssumeRole` naming a key twice, in either case, is refused as
AWS refuses it, with `InvalidParameterValue` and
`Duplicate tag keys found. Please note that Tag keys are case insensitive.`, which AWS's own
evaluation suite records. Two tags of an assertion, a token or a `GetFederationToken` whose keys
differ only in case are one tag, the later winning, for the same reason: "you cannot have separate
Department and department tag keys", and a second such tag "replaces the first tag".

A tag carries exactly one value, since "you must pass a single value for each session tag" and AWS
STS "does not support multi-valued session tags". The token's nested format writes that value as an
array holding one string and its flattened format as a plain claim, and both are read. Anything
else is refused rather than read as the first value or dropped: a `PrincipalTag:` attribute with
several `AttributeValue` elements or none answers `InvalidIdentityToken` with
`Session tag <key> must carry exactly one AttributeValue: a session tag takes a single value.`, one
whose name ends at the colon answers
`A PrincipalTag attribute must name the tag key after the colon.`, and a token whose tag claim is
neither a string nor a one-element array is refused the same way. Those three sentences are Floci's
own: nothing published says what AWS answers a malformed session tag, and a tag a policy would have
been evaluated with cannot go missing quietly. An assertion's value is stored as it was signed,
spaces included, tag values being allowed them.

Session tags are state the token carries, so they count against the
[4,096-byte limit](iam.md#what-a-sessions-token-costs-and-when-it-is-refused) and are reported in
`SessionTokenSize` and `SessionTokenUtilization`. For the two operations that take them from a
message rather than from a request member, that is measured once the assertion or the token has
been verified, which is the first point the tags exist, rather than before the operation runs where
the declared members are read.

One published piece of this is not here yet: the plaintext limits a session tag is held to, 50 tags
with keys of 128 characters and values of 256, are read where the model declares the members that
carry them, which leaves the number and the length of the tags inside an assertion or a token
unchecked, nothing published saying what AWS answers when those break; what does hold them is the
token size above.

#### Transitive tags

A session tag is the current session's alone unless its key is named transitive, and then "the
corresponding key and value passes to subsequent sessions in a role chain". Nothing passes by
default: "if you choose not to specify a transitive tag key, then no tags are passed from this
session to any subsequent sessions." Each operation that can carry them names them the way AWS
publishes for it, and the one that cannot says why:

| Operation | Where a transitive key comes from |
|-----------|-----------------------------------|
| `AssumeRole` | the request's `TransitiveTagKeys` member |
| `AssumeRoleWithSAML` | the assertion's `https://aws.amazon.com/SAML/Attributes/TransitiveTagKeys` attribute, which is multivalued |
| `AssumeRoleWithWebIdentity` | the token's `transitive_tag_keys`, nested in the tag namespace or as the flattened claim of that name |
| `GetFederationToken` | nowhere: it declares no such member, because "you can't use the temporary credentials" it returns to assume a role |

A key naming no tag of that session selects nothing, there being no tag of that key to carry, and
nothing published says AWS refuses it. The keys are matched against the tags without regard to case,
as a tag key is compared anywhere else, and the spellings kept are the ones the request, the
assertion or the token sent. A token's claim is read as the array both published examples write, a
lone string being read as the one key it names, and a claim of any other shape is refused with
`The web identity token's transitive tag keys do not read as an array of strings`, which is Floci's
own sentence for the same reason the malformed-tag refusals above are.

When a session with transitive tags assumes a role, those tags become the new session's own, under
the tags that request passes: "the new session inherits any transitive session tags from the calling
session". They stay transitive there, so the link after it inherits them too, which is what the
guide's own chain shows, its second session's inherited tags continuing "to be transitive" without
the second request naming them again. A role's own tags never pass down, however they are tagged:
"you cannot set role tags as transitive."

The role being assumed has to permit the tagging for an inherited tag as much as for a passed one,
and answers `AccessDenied` naming `sts:TagSession` when it does not. Inherited tags are session tags
of the session being minted, the guide listing "incoming transitive session tags" among the tags a
principal carries, and where a base role's own tags are passed on by STS "the trust policy must also
allow sts:TagSession", with the refusal reading "not authorized to perform: sts:TagSession". The
caller's own policy is read for a request that carries `Tags`, which the generated tagging table
keys on, so a chain carrying only inherited tags is held to the role's permission and not to the
calling session's, where AWS reads both.

An inherited tag cannot be overridden: "if you pass a session tag with the same key as an inherited
tag, the operation fails." Here that is `ValidationError` 400 with
`Session tag <key> cannot be passed because the calling session carries it as a transitive tag.`,
the key as the request spelled it. That it fails is published and what AWS answers is not, so the
sentence is Floci's own and the code is the one this operation already gives the other rule that
turns on the caller being a session, the one-hour cap on a chained assume. The refusal is read after
the trust policy has allowed the assume and beside that cap, which is an order nothing published
settles either.

The inherited tags are state the new session carries, so they count against the
[4,096-byte limit](iam.md#what-a-sessions-token-costs-and-when-it-is-refused) exactly as tags passed
by the request do. The keys themselves cost nothing: "the transitive status of a session tag does not
impact its packed binary size."

`sts:TransitiveTagKeys` is in the request context the role's trust policy is read with, carrying the
keys the request names rather than the ones it inherits, since the key "compares the transitive
session tag keys in the request with those specified in the policy". A request naming none leaves it
absent, which is what the guide's own example policy tests with a `Null` condition on it. It is not
in the context of the caller's own identity-based policies, which is read from the generated
`request-condition-keys.json`, and that file does not list the key for `sts:AssumeRole`.

The role's own tags are its `aws:ResourceTag/<key>` and `iam:ResourceTag/<key>` in both evaluations
of an `AssumeRole`: the caller's identity-based policies, checked on the role's ARN, and the role's
trust policy, which the session tags page has reading them ("you can allow the principal to pass
session tags only if the role they assume includes the specified tags"). The keys are the ones the
generated `resourceTagKeys` table gives the `role` type, and the tags are read from the role the ARN
names, in the account it names. A trust policy read for `AssumeRoleWithWebIdentity` or
`AssumeRoleWithSAML` sees them too, under the same keys, beside the token's or the assertion's own:
the role is the resource each of those actions acts on, which the Service Authorization Reference gives
those keys, and `aws:ResourceTag` is in the request context "when the requested resource already has
attached tags". So does the trust policy read when a service assumes the role on a caller's behalf (a
Step Functions execution role, the role an EventBridge target or an AppSync data source runs as, a Lambda
web adapter's execution role), beside the service's own principal and source keys.

Transitive tags "replace matching ResourceTag values after the evaluation of the role trust policy",
which the guide's chain spells out: "the inherited Star = 1 session tag overrides the role Star = 3
tag". The role's trust policy is read with the role's own tag, `aws:ResourceTag/Star` of `3`, and the
session it mints carries the inherited `1` as `aws:PrincipalTag/Star`, a session tag of a key
shadowing the role's tag of that key as any session tag does. The guide's example also says a
session tag naming the role tag of an earlier link fails ("if you try to pass the Sun = 2 session
tag, the operation fails"), which does not follow from the published rule, that tag being nothing
the earlier session passed down, so it is not refused here.

#### Source identity

An `AssumeRole` may name the session's source identity, which botocore holds to 2 to 256 of
`[\w+=,.@-]`, so a value beginning with `aws:`, a prefix "reserved for Amazon Web Services internal
use", is refused with the rest, for its colon:
`1 validation error detected: Value '<value>' at 'sourceIdentity' failed to satisfy constraint: Member must satisfy regular expression pattern: [\w+=,.@-]*`,
as AWS answers it. The response returns the value in `SourceIdentity`.

Setting one needs `sts:SetSourceIdentity`: "to specify a source identity, principals (IAM users and
roles) must have permissions to sts:SetSourceIdentity", configured "in the role trust policy and in
the principal's permissions policy". The Service Authorization Reference lists the action among the
ones `AssumeRole` is authorized by, and the IAM user guide's page on source identity, vendored into
`tools/aws/sources/sts-source-identity.json` by `tools/aws/fetch_sts_source_identity.py`, says when
it is needed, which the generated `iam-authorized-actions.json` carries as `AssumeRole`'s companion
action. [Enforcement](iam.md#iam-enforcement-mode) checks the caller's own policies for it on the
role's ARN, and STS checks the role's trust policy for it before the assume itself, AWS naming
`sts:SetSourceIdentity` where a trust statement allowing both actions is conditioned on another
`sts:SourceIdentity`. Each refusal names the action, the trust policy's as
`User: <caller> is not authorized to perform: sts:SetSourceIdentity on resource: <role>`.

The request carries the value as `sts:SourceIdentity`, read from its `SourceIdentity` through the
generated `request-condition-keys.json`, which the same vendored page fills: "when an identity sets a
source identity, the sts:SourceIdentity key is present in the request". The caller's policies and the
trust policy both read it. The session's later requests, to any service, carry it as
`aws:SourceIdentity`: "for subsequent actions taken during the role session, the aws:SourceIdentity
key is present in the request".

The value "persists when a role is used to assume another role through the AWS CLI or AWS API, known
as role chaining", and "cannot be changed during the role session". A session assumed from one
carrying a source identity carries it too, without its request naming it, and that assume is read
with both keys, "both the aws:SourceIdentity and sts:SourceIdentity keys are present in the request
context". The permission is "required in both the permissions policy of the principal who is assuming
the role and in the role trust policy of the target role", so the chained assume needs
`sts:SetSourceIdentity` of both: a chained caller's own permissions must allow it even where the
target's trust policy names the caller's role, which in the same account would otherwise stand in for
them. The generated table carries that as the companion's `callerPolicyWhenChained`, from the page's
sentence on role chaining. A chained request naming the value its session carries is allowed,
and one naming another is refused, before the trust policy is read, with `ValidationError` and
`The source identity is already set for this assume role session`, as AWS answers it.

A federated assume sets the session's source identity from what its identity provider asserts, as
the same vendored page gives it: "to set a SAML attribute for source identity, include the Attribute
element with the Name attribute set to https://aws.amazon.com/SAML/Attributes/SourceIdentity", and
"include source identity in the https://aws.amazon.com/source_identity namespace in the token when
you submit the AssumeRoleWithWebIdentity request". The generated `iam-authorized-actions.json` gives
each operation the attribute or the claim, the Service Authorization Reference giving both actions
`sts:SourceIdentity`. The value is one of botocore's `sourceIdentityType`, the shape botocore gives
the response's `SourceIdentity`, and the response returns it. The trust policy reads it as
`sts:SourceIdentity` and has to allow setting it, "trust policies for all roles connected to an
identity provider (IdP) must have the sts:SetSourceIdentity permission", read before the assume, as
for `AssumeRole`, a refusal reading
`Not authorized to perform sts:SetSourceIdentity on resource: <role>`. The session's requests carry
it as `aws:SourceIdentity`, and a session assumed from it carries it on. A calling session's own
source identity reaches neither operation, neither being a chained assume: "calling
AssumeRoleWithSAML does not require the use of AWS security credentials", and so too for
`AssumeRoleWithWebIdentity`.

### Known limitations

- **The transitive tag key is read for the trust policy alone.** `sts:TransitiveTagKeys` is
  populated for the trust policy and not for the caller's own identity-based policies, as
  [Transitive tags](#transitive-tags) says.
- **A chained assume into a trust policy that grants the assume alone names
  `sts:SetSourceIdentity`.** Floci reads the trust policy's `sts:SetSourceIdentity` before its
  `sts:AssumeRole` and names whichever refuses. AWS's evaluation suite records that order where a
  statement granting both is conditioned on another `sts:SourceIdentity`, and records
  `sts:AssumeRole` where the chained session's target grants the assume alone.
- **A federated assume's malformed source identity is refused in Floci's words.** An assertion's
  `SourceIdentity` attribute carrying several values or one outside botocore's type, and a token's
  `source_identity` claim that is not one such string, answer `InvalidIdentityToken` with a sentence
  of Floci's own: nothing published says what AWS answers.
- **A token's claims are read by the Default mapping alone.** The
  IAM User Guide gives some identity providers a mapping of their own, GitHub's
  `token.actions.githubusercontent.com:repository` among them, which Floci does not read yet. Amazon
  Cognito's gives an identity pool's token the same keys. Those the guide marks available in session,
  `amr`, `aud` and `sub`, are in the context of the session's requests too, so a policy can name
  `${cognito-identity.amazonaws.com:sub}`. A session assumed from that one does not have them.

## Web Identity Validation (IRSA)

`AssumeRoleWithWebIdentity` validates tokens minted by an OIDC issuer Floci hosts: an EKS cluster's IRSA
provider, or a Cognito identity pool.

When the token's `iss` names a known Floci issuer, all of the following are enforced:

- the RSA signature (RS256, RS384 or RS512), against the issuer's public key
- `iss` matches that issuer exactly
- `aud` contains `sts.amazonaws.com`, or `azp` is `sts.amazonaws.com` where the token sets one
- a token whose `aud` lists more than one audience and that sets no `azp` is refused before its audiences are compared, with `InvalidIdentityToken` (400) and "Token audience contains more than one audience while authorized party is not present", as "AWS doesn't support JWT tokens with multiple audiences" ([AWS Knowledge Center](https://repost.aws/knowledge-center/iam-oidc-idp-federation)); an `aud` array holding one audience is read as that audience
- `exp` / `nbf`, with 60s of clock-skew tolerance
- the role's trust policy: `Principal.Federated` plus the `Condition` block, comparing the token's claims under the keys described above (`<oidcProvider>:sub`, `<oidcProvider>:aud` and the rest of the IAM User Guide's Default mapping) and `sts:RoleSessionName` (the session's name, as described below) with exact, **case-sensitive** equality (`StringEquals`, `StringNotEquals`, `StringLike`, and `StringNotLike` are supported)

An identity pool's token (`GetOpenIdToken`, `GetOpenIdTokenForDeveloperIdentity`) differs in three ways, with IAM
enforcement on or off:

- its `aud` is the pool's id, and the trust policy decides which pools it admits
- `Principal.Federated` and the condition keys take the issuer's name, `cognito-identity.amazonaws.com`, or
  `cognito-identity.<region>.amazonaws.com` in a Region with an issuer of its own; there is no OIDC provider to create
- a role in another account than the pool's needs a condition on the token's `aud` in the statement that admits it, as
  the Cognito guide says: "The assume-role call fails if no such condition is present in the role trust policy". The key
  comes from the IAM User Guide's table of shared OIDC providers, vendored by
  `tools/aws/fetch_iam_shared_oidc_providers.py` (`sharedOidcProviders` in `iam-authorized-actions.json`)

The pool is found by the token's `aud`, so a token that claims a pool Floci has always needs that pool's signature.

The token of a deleted pool is still taken until it expires, as on AWS.

Cognito Identity's [`GetCredentialsForIdentity`](cognitoidentity.md#credentials-for-an-identity) opens its sessions
through this operation, so the same rules decide them.

The response carries the token's real claims in `SubjectFromWebIdentityToken`, `Provider`, and `Audience`. A bad token returns `InvalidIdentityToken` (400), an expired one returns `ExpiredTokenException` (400), and a role that does not exist or a trust policy that does not permit the subject returns `AccessDenied` (403).

By default, tokens from an issuer Floci does not host, or tokens that are not parseable JWTs, are treated as opaque and accepted for compatibility with existing workflows, provided the target role exists in IAM. See [EKS](eks.md) for the full IRSA walkthrough and the token-minting endpoint.

### Session name, duration and role claims

The AWS STS API reference lets the identity provider name, limit and authorize the session through
three claims of the token. `https://aws.amazon.com/role_session_name` names it: "When the token carries that
claim, its value names the session; otherwise the RoleSessionName parameter names it. You must
supply one or the other, and if you supply both they must match exactly, including letter case."
So `RoleSessionName` is optional on this operation, as the model now has it, and a request that
gives neither, or gives both differing in any character, is answered `ValidationError` (400). The
claim is held to the parameter's own constraints, 2 to 64 of `[\w+=,.@-]`, and a claim outside
them, or one that is no string, `null` included, is answered `InvalidIdentityToken` (400). The name the claim gives
is the one the session's ARN, its `AssumedRoleId` and the trust policy's `sts:RoleSessionName` carry.

`https://aws.amazon.com/session_duration` limits it: "AWS STS uses the lower of the claim and the
duration the request asks for, so the session_duration claim can shorten a session but never
lengthen one." A request without `DurationSeconds` asks for the hour the operation defaults to, so a
claim above 3600 leaves it at an hour. The claim is a whole number of seconds from 900 to 43200,
"supplied either as a JSON number or as a numeric string", and anything else, `null` included, is
answered `InvalidIdentityToken` (400). Floci reads the token's numbers exactly, so a fraction too
close to a whole number for a double to tell apart, such as `899.99999999999999`, is still refused.
The role's `MaxSessionDuration` is still checked against the requested `DurationSeconds`, as before.

`https://aws.amazon.com/roles` lists the roles the token may assume: "When the token carries that
claim, the claim's list of role ARNs must include the value of this parameter. Otherwise, AWS STS
returns InvalidIdentityToken." The IAM User Guide gives the claim as a JSON array of ARNs or a
semicolon-delimited string of them, and a claim in neither format lists no role. The claim sets
`sts:RoleAuthorizedByIdp`, which the role's trust policy reads with the `Bool` operator: `true`
when the claim lists the role, and `false` when the token carries no such claim, so the key is
always present, as the guide says. AWS reads the key in resource control policies and VPC endpoint
policies too; Floci evaluates neither, so the trust policy is where it applies here.

The three claims are read from every token the operation accepts, the opaque ones included, since
they name, limit and authorize the session whatever verified the token. The claim URLs, the codes,
the duration range, the key with its two values and the roles claim's delimiter are the
`webIdentitySession` section of the generated `iam-authorized-actions.json`, from the API
reference's and the guide's sentences vendored by
`tools/aws/fetch_sts_web_identity_session_claims.py`.

### Issuers registered in IAM

When `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, a token from an issuer Floci does not host is verified when the role's account registered that issuer with `CreateOpenIDConnectProvider`, as IAM verifies it (a self-hosted provider, a SPIFFE/SPIRE OIDC discovery provider, a CI system):

- Floci reads `<issuer>/.well-known/openid-configuration`, fetches the key set at its `jwks_uri`, and verifies the signature with the key named by the token's `kid`. The key set is cached for 10 minutes and fetched again when a token names a key it does not hold.
- `azp`, or `aud` where the token sets no `azp`, must hold one of the provider's client IDs, as "AWS STS will use the value in the azp claim as the aud claim", and `Audience` in the response is that client ID. The other checks are the ones listed above.
- When the key set cannot be fetched, or it holds no key with the token's `kid`, the call returns `InvalidIdentityToken` (400) with "Couldn't retrieve verification key from your identity provider, please reference AssumeRoleWithWebIdentity documentation for requirements". The guide names no `kid` rule, so a token with no `kid` is verified with the issuer's key when the key set holds exactly one key, as OpenID Connect Core 1.0 asks for a `kid` only where it holds several, and returns that error when the set holds several or the token's `kid` is no key id. A key declared for another purpose (`use`, `key_ops` or `alg`) is never used; see [JWT signing keys](api-gateway.md#jwt-signing-keys).
- Only an `https://` issuer matches a provider, as IAM accepts only `https://` provider URLs.
- The issuer is fetched as API Gateway fetches a JWT authorizer's issuer: over HTTPS, trusting the JVM's roots and the CAs Floci trusts for its own outbound HTTPS, and refusing a private or local address unless `FLOCI_SECURITY_ALLOW_PRIVATE_JWT_TARGETS=true`. The provider's thumbprints are not compared.

A token from an issuer that is neither hosted by Floci nor registered in the role's account returns `InvalidIdentityToken`. With enforcement off, Floci fetches nothing and accepts such tokens as described above.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Get caller identity (always works, useful for smoke testing)
aws sts get-caller-identity --endpoint-url $AWS_ENDPOINT_URL

# Assume a role
aws sts assume-role \
  --role-arn arn:aws:iam::000000000000:role/my-role \
  --role-session-name dev-session \
  --endpoint-url $AWS_ENDPOINT_URL

# Get a session token
aws sts get-session-token --endpoint-url $AWS_ENDPOINT_URL
```

`GetCallerIdentity` is commonly used in CI pipelines and integration tests as a quick connectivity check before running more complex tests.
For temporary credentials returned by an assumed-role action, its `Arn` and `UserId` match
the `AssumedRoleUser.Arn` and `AssumedRoleUser.AssumedRoleId` returned when the session was created.
For `GetSessionToken` credentials they are those of the IAM user that minted them, and for `GetFederationToken`
credentials the `FederatedUser.Arn` and `FederatedUser.FederatedUserId` (`<account>:<name>`).
The response resolves both header and query-string credentials, including the query session token,
so a presigned request reports the same caller identity. A nonblank Authorization header retains
precedence over query credentials.

When `FLOCI_SERVICES_IAM_SEED_DEPLOYER_PRINCIPAL=true`, requests signed with the seeded access key (`floci` unless `FLOCI_SERVICES_IAM_SEED_DEPLOYER_ACCESS_KEY_ID` sets another) return `arn:aws:iam::000000000000:user/floci-deployer`. Other unknown local credentials continue to return the account root ARN for backward compatibility.

When `FLOCI_AUTH_VALIDATE_SIGNATURES=true`, the shared signature verifier checks presigned query
credentials for STS operations, including `GetCallerIdentity`, `GetSessionToken`, `GetFederationToken`
and `AssumeRole`. It checks the request signature, credential scope, expiry and session token before
execution. Nonblank Authorization headers retain priority. See [signature checks](../configuration/multi-account.md#signature-validation).

AssumeRoleWithWebIdentity rejects a requested duration above the target role's
`MaxSessionDuration` before issuing credentials. The default remains 3,600 seconds;
existing token and trust-policy errors take precedence over this role-specific check.

Role chaining limits `AssumeRole` to one hour, including when the target role permits a longer
session. A live role credential must carry its matching session token. `GetSessionToken` user
credentials are not role chaining. The cap is checked after trust and role-maximum validation,
before registering the new session.
