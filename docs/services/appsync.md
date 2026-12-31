# AppSync

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/v1/apis/...`

Floci implements the AWS AppSync Management API, providing local emulation of GraphQL API configuration, schema management, data source binding, resolver mapping, API key provisioning, custom domains, and channel namespaces.

## Regions

GraphQL APIs and custom domain names are Regional, as on AWS: each is listed and reached only in the Region it was
created in, and so are an API's data sources, resolvers, functions, types, API keys, channel namespaces and merged-API
associations. Another Region's is answered for as one that doesn't exist. `ListDataSources`, `ListResolvers`,
`ListResolversByFunction`, `ListFunctions`, `ListTypes`, `ListApiKeys` and `ListChannelNamespaces` refuse an `apiId`
that names no API in the request's Region with `NotFoundException` (404), as the API reference declares, rather than
answering an empty list. A domain name stays unique across the account's Regions:
creating one that another Region holds is refused. An API's endpoint, `/v1/apis/{apiId}/graphql`, names no
Region, so a query reaches the API whatever Region it is signed for, or none with an API key, and runs in the API's.

## OIDC issuer network policy

AppSync OIDC authentication uses the shared JWT issuer policy. By default, issuer discovery and
JWKS requests require HTTPS and reject local, private, link-local, and other non-public addresses.
For an isolated development environment, set `FLOCI_SECURITY_ALLOW_PRIVATE_JWT_TARGETS=true`.
This also applies to API Gateway HTTP API JWT authorizers. The option permits private HTTPS
targets and HTTP URLs that use a literal private or loopback address.

## Supported Operations

### GraphQL API

| Operation | Description |
|---|---|
| `CreateGraphqlApi` | Create a GraphQL API |
| `GetGraphqlApi` | Get a GraphQL API by ID |
| `UpdateGraphqlApi` | Update a GraphQL API |
| `DeleteGraphqlApi` | Delete a GraphQL API and all child resources |
| `ListGraphqlApis` | List all GraphQL APIs |

### Schema

| Operation | Description |
|---|---|
| `StartSchemaCreation` | Submit SDL for asynchronous validation by the GraphQL sidecar |
| `GetSchemaCreationStatus` | Get schema creation status |
| `GetIntrospectionSchema` | Get the schema; `format=SDL` returns the SDL as the raw response body (the `JSON` format is not emulated) |

### Data Sources

| Operation | Description |
|---|---|
| `CreateDataSource` | Create a data source |
| `GetDataSource` | Get a data source by name |
| `UpdateDataSource` | Update a data source |
| `DeleteDataSource` | Delete a data source |
| `ListDataSources` | List all data sources for an API |

### Resolvers

| Operation | Description |
|---|---|
| `CreateResolver` | Create a resolver |
| `GetResolver` | Get a resolver by type and field |
| `UpdateResolver` | Update a resolver |
| `DeleteResolver` | Delete a resolver |
| `ListResolvers` | List the resolvers of a type |
| `ListResolversByFunction` | List resolvers attached to a specific function |

### Functions

| Operation | Description |
|---|---|
| `CreateFunction` | Create a function configuration |
| `GetFunction` | Get a function by ID |
| `UpdateFunction` | Update a function |
| `DeleteFunction` | Delete a function |
| `ListFunctions` | List all functions for an API |

### Types

| Operation | Description |
|---|---|
| `CreateType` | Create a type |
| `GetType` | Get a type by name |
| `UpdateType` | Update a type |
| `DeleteType` | Delete a type |
| `ListTypes` | List all types for an API |

### API Keys

| Operation | Description |
|---|---|
| `CreateApiKey` | Create an API key |
| `UpdateApiKey` | Update an API key |
| `DeleteApiKey` | Delete an API key |
| `ListApiKeys` | List all API keys for an API |

As on AWS, `ApiKey.id` is the key value itself (`da2-` followed by 26 lowercase alphanumerics) and is what clients send in the `x-api-key` header. There is no separate secret field.

### Tags

| Operation | Description |
|---|---|
| `TagResource` | Add tags to a resource |
| `UntagResource` | Remove tags from a resource |
| `ListTagsForResource` | List tags on a resource |

### Environment Variables

| Operation | Description |
|---|---|
| `GetGraphqlApiEnvironmentVariables` | Get environment variables for an API |
| `PutGraphqlApiEnvironmentVariables` | Set environment variables for an API |

### Domain Names

| Operation | Description |
|---|---|
| `CreateDomainName` | Register a custom domain name |
| `GetDomainName` | Get domain name configuration |
| `UpdateDomainName` | Update domain name description |
| `ListDomainNames` | List all domain names |
| `DeleteDomainName` | Delete a custom domain name |
| `AssociateApi` | Associate a domain name with a GraphQL API |
| `GetApiAssociation` | Get the API associated with a domain name |
| `DisassociateApi` | Disassociate a domain name from a GraphQL API |

### Channel Namespaces

| Operation | Description |
|---|---|
| `CreateChannelNamespace` | Create a channel namespace |
| `GetChannelNamespace` | Get a channel namespace by name |
| `UpdateChannelNamespace` | Update a channel namespace description |
| `ListChannelNamespaces` | List all channel namespaces for an API |
| `DeleteChannelNamespace` | Delete a channel namespace |

### Merged API Associations

| Operation | Description |
|---|---|
| `AssociateSourceGraphqlApi` | Associate a source API with a merged API, from the merged API's side |
| `AssociateMergedGraphqlApi` | Associate a source API with a merged API, from the source API's side |
| `GetSourceApiAssociation` | Get a source API association |
| `UpdateSourceApiAssociation` | Update a source API association's description or merge type |
| `ListSourceApiAssociations` | List the source API associations of an API |
| `DisassociateSourceGraphqlApi` | Remove a source API association, from the merged API's side |
| `DisassociateMergedGraphqlApi` | Remove a source API association, from the source API's side |

An API's `enhancedMetricsConfig` is kept with it by `CreateGraphqlApi` and `UpdateGraphqlApi`.

## Schema Registry

Schema parsing and query execution run in the **GraphQL sidecar** (issue #2917), not in Floci's
own process: [graphql-java](https://github.com/graphql-java/graphql-java) is a ~3.8MB dependency
used only by AppSync, so keeping it out of Floci's JVM/native image altogether, mirroring the
Cedar sidecar pattern already used for Verified Permissions, avoids paying that cost in every
build regardless of whether AppSync is ever used. The sidecar is `floci/floci-sidecar-graphql`,
published from [floci-io/floci-sidecars](https://github.com/floci-io/floci-sidecars) and pinned to
an exact version (a cached `latest` is never re-pulled): pull it ahead of time on an air-gapped
host with `docker pull floci/floci-sidecar-graphql:0.2.1`. `GraphqlSidecarManager` lazily starts
the sidecar container on first use and checks the contract version it reports on `/health`; a
sidecar speaking another contract major is refused immediately with an `InternalServerException`
naming the image and the variable to change. `floci.services.appsync.graphql-url` points at an
already-running instance instead (Docker Compose setups) and is checked the same way.

The sidecar itself carries no AppSync-specific knowledge: no `@aws_auth`, no IAM, no directive
semantics, and no AWS scalar vocabulary either. `StartSchemaCreation` sends the SDL (with
AppSync's directive declarations and the 17 custom scalar types injected, customers never declare
those themselves) plus a `scalars` mapping (each AppSync scalar name onto one of the sidecar's
generic coercion kinds, e.g. `AWSDateTime` onto `date-time`) to the sidecar's
`/v1/schema/validate`, which parses and compiles it generically. Invalid schemas are rejected
asynchronously (status `FAILED` with details after `PROCESSING`), using the sidecar's structured,
per-problem errors to build the same `codeErrors` shape this API always returned. Valid schemas
are registered in Floci's own `SchemaRegistry` (now just a raw-SDL cache; nothing is compiled
in-process) and persisted to the schema store.

After `StartSchemaCreation` reaches `SUCCESS`, `GetType` and `ListTypes` return types from that schema.
Floci prints descriptions above their types, fields and enum values in SDL. For `format=JSON`, Floci returns a compact
type definition with directive names and nested type references. It omits null members and reports a
named type reference by name alone. Directive arguments are not included.
An unknown format such as `YAML` returns HTTP 200 with the requested format and an SDL definition.
Floci also accepts an omitted format and defaults to SDL. A missing type returns HTTP 404 with
`NotFoundException` and the message `Type not found.`
A failed update keeps the previous schema. A successful update replaces its types.

Before the first successful upload, you can create individual types with `CreateType`. A successful upload
replaces these definitions. After that, `CreateType`, `UpdateType` and `DeleteType` change the active SDL
schema. A duplicate name returns HTTP 400 with `BadRequestException`. Floci validates the full schema
before saving it for introspection and query execution. For example, deleting a type still referenced
by a field fails and leaves the schema unchanged.

At execution time, Floci calls the sidecar's `/v1/plan` to learn which `(type, field)` coordinates
a query will visit and what directives are on each, computes `@aws_auth`/IAM/Cognito/Lambda
authorization decisions itself (this AWS-specific logic never runs in the sidecar), and passes any
denied coordinates to `/v1/execute` as an opaque list; the sidecar nulls those fields out with the
given error, without ever knowing why.

On emulator startup, after storage load and orphan recovery, Floci **rehydrates** SUCCESS SDLs
from the schema store into `SchemaRegistry` so `POST /v1/apis/{apiId}/graphql` works across
restarts (memory/persistent/hybrid/wal), without re-validating against the sidecar, since a
persisted SDL already passed validation once and restarts shouldn't eagerly start a container that
might otherwise never be needed.

The following **AWS scalar types** are pre-registered and available in any schema without requiring explicit `scalar` declarations:

| Scalar | Java Type | Validation |
|--------|-----------|------------|
| `AWSJSON` | String | Valid JSON syntax |
| `AWSDateTime` | String | ISO 8601 datetime |
| `AWSDate` | String | ISO 8601 date (yyyy-MM-dd) |
| `AWSTime` | String | ISO 8601 time |
| `AWSTimestamp` | Long | Unix epoch seconds (0 to 32503680000) |
| `AWSEmail` | String | RFC 5322 email format |
| `AWSURL` | String | Valid URL |
| `AWSPhone` | String | E.164 format (+1234567890) |
| `AWSIPAddress` | String | IPv4 or IPv6 |
| `AWSBoolean` | Boolean | Boolean value |
| `AWSLong` | Long | 64-bit signed integer |
| `AWSInteger` | Integer | 32-bit signed integer |
| `AWSShort` | Integer | 16-bit signed integer (-32768 to 32767) |
| `AWSFloat` | Double | IEEE 754 double-precision |
| `AWSBigDecimal` | String | Arbitrary-precision decimal |
| `AWSBigInt` | String | Arbitrary-precision integer |
| `AWSByte` | String | Base64-encoded byte array |

The following **AppSync directives** are pre-defined and recognized in schemas:

| Directive | Locations | Purpose |
|-----------|-----------|---------|
| `@aws_api_key` | OBJECT, FIELD_DEFINITION | Require API key auth |
| `@aws_iam` | OBJECT, FIELD_DEFINITION | Require IAM auth |
| `@aws_cognito_user_pools(cognito_groups: [String!])` | OBJECT, FIELD_DEFINITION, INPUT_OBJECT | Require Cognito user pool auth on objects and fields. Input objects accept the directive without additional authorization checks. |
| `@aws_oidc` | OBJECT, FIELD_DEFINITION | Require OIDC auth |
| `@aws_lambda` | OBJECT, FIELD_DEFINITION | Require Lambda auth |
| `@aws_subscribe(mutations: [String!]!)` | FIELD_DEFINITION | Link subscription to mutation |
| `@aws_auth(cognito_groups: [String!]!)` | OBJECT, FIELD_DEFINITION | Require Cognito groups (ignored when additional auth modes exist) |
| `@aws_delta_sync` | OBJECT | Delta sync configuration |

Unknown directives are rejected during schema registration.

Schema extensions (`extend type Query { ... }`) are supported natively through graphql-java, running in the sidecar.

## GraphQL execute (data-plane)

| Surface | Path | Content-Types |
|---|---|---|
| HTTP GraphQL | `POST /v1/apis/{apiId}/graphql` | `application/json`, `application/graphql` (+ charset) |

Execute is a **separate** data-plane endpoint from the management API. Request body is GraphQL-over-HTTP JSON: `{ "query", "variables?", "operationName?" }`.

Responses are `application/json` with AWS AppSync wire shapes (`data` / `errors[]` with top-level `errorType` / `errorInfo`). Most GraphQL syntax and validation errors return **HTTP 200** with `errors[]`.

| Case | HTTP | Notes |
|---|---|---|
| Query / introspection / validation / syntax (incl. blank `query`) | 200 | Fields with an `APPSYNC_JS` or VTL resolver are resolved (see [Resolver execution](#resolver-execution)). A field with no resolver is `null` |
| HTTP subscription operation | 200 | `OperationNotSupported` (realtime WebSocket is a later phase) |
| Empty body / `{}` / `[]` / unparseable JSON / bad Content-Type | 400 | `MalformedHttpRequestException` |
| Missing `operationName` with multiple operations | 400 | `BadRequestException` — `Missing operation name.` |
| Unknown `apiId` | 404 | `NotFoundException` |
| API exists but no executable schema (incl. PROCESSING) | **502** | `GraphQLSchemaException` — `No schema definition exists.` + `x-amzn-errortype` |
| Unexpected failure | 500 | `InternalFailure` |
| Missing/invalid/expired credentials, unconfigured mode, Lambda deny | **401** | `UnauthorizedException` — GraphQL does not run; `x-amzn-errortype` is set. Missing headers use message `Missing authorization header`. An `AWS_IAM` caller whose policies allow `appsync:GraphQL` on none of the root fields it asks for gets `Permission denied`. |
| `AWS_IAM` with a `SigV4` header that misses a part or a date, a date not in the ISO-8601 basic format, a credential without 5 parts, or a signed header the request lacks | **403** | `IncompleteSignatureException` with AWS's message. A missing part names a Base64 SHA-256 hash of the `Authorization` header. |
| `AWS_IAM` signed outside 5 minutes, without `host` in `SignedHeaders`, scoped to another service, terminator or date, or with a signature that does not match | **400** | `BadRequestException` with AWS's message. A mismatch names the canonical request and the string to sign that Floci computed. |
| `AWS_IAM` with an unknown access key, or a session token that does not fit the key | **403** | `UnrecognizedClientException`: `The security token included in the request is invalid`, ending with a period only when no token or an empty one came |
| Field directive mismatch, Cognito group miss, Lambda `deniedFields`, a root field the `AWS_IAM` caller's policies do not allow | **200** | Field is `null` and `errors[]` contains `Unauthorized` — `Not Authorized to access {field} on type {type}` (no `x-amzn-errortype`) |

**Evidence for data-plane statuses** (empty/`[]`/`{}` → 400; missing schema → 502): AppSync team sample in [graphql/graphql-over-http#81](https://github.com/graphql/graphql-over-http/issues/81) (@robzhu). The management API Reference lists `GraphQLSchemaException` as HTTP 400 for “schema not valid” on management operations — a different surface than the GraphQL execute data plane.

### Execute authentication

Request auth runs after Content-Type and body parse and after API lookup (unknown `apiId` is still 404). It runs before schema lookup, so a missing schema with no credentials is 401, not 502.

Headers are classified by **shape** (not primary-then-fallback). If both `x-api-key` and SigV4 `Authorization` are present, **SigV4 wins**. AppSync does not fall back to the API key when IAM validation fails.

Missing required auth headers return HTTP **401** `UnauthorizedException` with message `Missing authorization header`. Invalid or expired credentials that are present still return 401 with `You are not authorized to make this call.`, except the `AWS_IAM` cases in the table above.

| Header shape | Mode |
|---|---|
| `Authorization` starts with `AWS4-HMAC-SHA256` | `AWS_IAM` (wins over `x-api-key` if both are present) |
| `x-api-key` present | `API_KEY` |
| `Authorization: Bearer <jwt>` | Cognito and/or OIDC (matched by `iss` / `aud` or `azp`) |
| Other `Authorization` | `AWS_LAMBDA`, except that a bare JWT (three dot-separated segments, no `Bearer ` prefix) is handled like `Bearer <jwt>` when Cognito or OIDC is configured: a token they reject returns 401 and is not sent to `AWS_LAMBDA` |

Configured modes are the API default `authenticationType` plus `additionalAuthenticationProviders`. A classified mode that is not configured returns 401.

| Mode | Emulator notes |
|---|---|
| API_KEY | Lookup by `ApiKey.id`, which is the key value (`da2-…`). Identity is absent (not `{}`). Default key expiry is 7 days when `expires` is omitted; stored `expires` is rounded down to the nearest hour. Create/UpdateApiKey require `expires` between 1 and 365 days from now (`ApiKeyValidityOutOfBoundsException`, 400). `deletes` is `expires` plus 60 days. |
| AWS_IAM | Verifies a real header-signed SigV4 request (`appsync` service, fixed `/v1/apis/{apiId}/graphql` canonical path, 5-minute clock skew): the `Credential=` access key must resolve to a secret via `IamService`, and the signature must match. The legacy `test`/`test` pair is still emulator ALLOW, but it must be signed with secret `test` like any other key, and it is not a bypass. A temporary (`ASIA...`) credential must also present the `X-Amz-Security-Token` header issued with it, and a long-term key must present none, as on AWS. The `test` key takes any token. An unknown key is 403 and an unsigned one 401, and neither becomes the account-root identity. The checks run in AppSync's order. The scope's region is not checked: the query runs in its API's Region, whatever Region it is signed for. Known keys additionally evaluate `appsync:GraphQL` on each root field of the query, as `apis/{apiId}/types/Query/fields/{field}`, so a policy may name only certain fields. Its conditions are read with the caller's keys and those of the connection, such as `aws:SourceIp`. As in the [developer guide](https://docs.aws.amazon.com/appsync/latest/devguide/security-authz.html#aws-iam-authorization), a policy on a root field covers what the field returns. The root types are those the schema names. The action is read from the guide's policies by `tools/aws/fetch_appsync_graphql_permissions.py`. |
| Cognito / OIDC | JWT signature is verified, not just decoded. Cognito checks the token against the issuing user pool's own RS256 signing key (`alg`, `kid`, issuer, audience/`clientId`, expiry); OIDC checks it against the configured issuer's published JWKS (via OIDC discovery), the same way the HTTP API JWT authorizer does. Both fail closed: an unreachable issuer, unsupported algorithm (including `none`), missing or unmatched `kid`, or bad signature is 401, and a JWKS key declared for another purpose is never used (see [JWT signing keys](api-gateway.md#jwt-signing-keys)). OIDC as the sole mode still skips the token's own `iss` claim check, but the signature is always verified against the configured issuer's keys. OIDC identity is `{sub, issuer, claims}` (no `sourceIp`). |
| Lambda | AppSync `isAuthorized` contract via `LambdaService.invoke` (not an API Gateway policy document). |

SDL field auth: unmarked fields require the API **default** mode. Additional modes unlock fields tagged `@aws_api_key` / `@aws_iam` / `@aws_oidc` / `@aws_cognito_user_pools` / `@aws_lambda`. Multiple directives on a field are OR. Field-level directives override type-level. `@aws_auth` is allowed on `OBJECT \| FIELD_DEFINITION` and is ignored when additional modes exist.

Duplicate `API_KEY` / `AWS_IAM` / `AWS_LAMBDA` (and the same Cognito pool or OIDC issuer) between default and additional providers is rejected on create/update with management 400 `BadRequestException`: `Authentication type {TYPE} for additional authentication provider {N} already specified on the API. It can only be specified once.` (`N` is 1-based in `additionalAuthenticationProviders`).

#### Trust an external Cognito pool

By default, AppSync accepts Cognito tokens only from local pools. To share a sign-in environment,
set `FLOCI_SERVICES_APPSYNC_TRUSTED_COGNITO_POOLS_FILE` (`floci.services.appsync.trusted-cognito-pools-file`)
to a JSON file readable by Floci. For Docker, mount the file read-only and use its container path.

For each external pool, copy the exact issuer and the public signing keys from its trusted
`/.well-known/jwks.json` document. Replace the example modulus with the actual value.

```json
[
  {
    "awsRegion": "us-east-1",
    "userPoolId": "us-east-1_example",
    "issuer": "http://localhost:4567/us-east-1_example",
    "keys": [
      {"kid": "example", "kty": "RSA", "use": "sig", "alg": "RS256", "n": "<modulus>", "e": "AQAB"}
    ]
  }
]
```

Configure the API's `AMAZON_COGNITO_USER_POOLS` provider with the same `awsRegion` and
`userPoolId`. A local pool with that ID takes precedence. Otherwise the token must match the
pinned issuer and a listed signing key, and pass the usual subject, expiry and client checks.
AppSync never fetches keys from the token's issuer. Update the file and restart Floci when
keys rotate. An unreadable file, a duplicate pool or key ID within a pool, or an invalid
signing key prevents startup.

## Resolver execution

A field with an `APPSYNC_JS` resolver is executed, not stubbed: the resolver's own code runs, its
data source is called, and the field gets the value the code returned. Floci also executes
[VTL request and response templates](#vtl-resolvers) for UNIT and PIPELINE resolvers.

### How a resolver gets called

For a `NONE` data source, no IAM service role is needed. When
`floci.services.iam.enforcement-enabled` is off (the default), existing DynamoDB, Lambda,
and RDS resolvers are not blocked by local IAM role checks. When it is on, Floci checks the
configured `serviceRoleArn` before invoking a backing resource. A valid same-account role ARN
not present in Floci's IAM store remains permissive, as with STS AssumeRole. A known role must
belong to the data source's account and partition, trust
the AppSync service principal (`appsync.amazonaws.com`, the same in every partition), and have identity-policy permission for the requested operation and
resource. A DynamoDB data source's role is decided on each DynamoDB request the resolver's operation sends, as the
same request made directly is decided: the action, the table, and for a Query or Scan of an index the index as well,
with the condition keys the request gives. A table under a customer managed key also needs the role to be allowed
`kms:Decrypt` on that key, which DynamoDB uses as the caller. RDS execution checks both
`rds-data:ExecuteStatement` on the cluster and `secretsmanager:GetSecretValue` on the secret.
Missing roles, missing trust, and insufficient permissions fail the field instead of calling
the underlying service. IAM condition support here is limited to what Floci's trust and policy
evaluators implement. `aws:SourceArn` and `aws:SourceAccount` trust conditions are checked for
the calling API; identity-policy checks include `aws:RequestedRegion` for the resolver invocation.
Unsupported trust conditions fail closed, and a DynamoDB operation the data source does not implement fails the
field before any request is sent. This is not a complete
emulation of AWS STS AssumeRole credentials.

The GraphQL engine runs in the `floci-sidecar-graphql` container, so the sidecar walks the query and
Floci owns the resolvers. `POST /v1/execute` carries a `resolve` block naming every coordinate the
query touches that has a resolver, plus a callback URL and a token minted for that one operation.
The sidecar then batches each execution level into a single `POST /_floci/appsync/resolve`, Floci runs each
field's resolver and answers with a value or an error, and a value becomes the `source` of that
field's own children. The contract is [`graphql/API.md`](https://github.com/floci-io/floci-sidecars/blob/main/graphql/API.md)
in floci-io/floci-sidecars.

Field authorization is applied before any of this: a denied coordinate is never listed in `resolve`,
so it cannot reach a resolver. The token stops working the moment the operation returns.

One AppSync behaviour does not fit the callback response, which carries a value or an error per
field and never both: `util.appendError` means "report this **and** keep the data". Those errors
come back to Floci on the operation's session instead and are merged into the response envelope, so
a resolver that appends errors still returns its data alongside them.

### How the code runs

Resolver JavaScript runs in a **Node sidecar container**, started lazily on the first JS resolver
and reused for every evaluation after it. Floci's published image is a Mandrel native executable,
which carries no Truffle languages, so there is no in-process JavaScript to embed; running real Node
also means a bundle executes as written, ES modules and all.

Node is the engine, but **the APPSYNC_JS subset is enforced before evaluation**. AWS runs resolvers
on a restricted runtime, not Node, so code using Node-only capabilities would run locally and be
rejected on deploy. Accepting it here would mean local runs green-light resolvers that cannot ship,
which is the one failure an emulator must not have.

`@aws-appsync/utils` and `@aws-appsync/utils/rds` resolve to a shim the sidecar writes at boot, not
the published package, so a resolver call never depends on npm being reachable. Covered:
`util.error` / `appendError` / `unauthorized`, `util.autoId`, `util.time.*`, `util.dynamodb.*`,
`util.parseJson` / `toJson` and the type predicates, `runtime.earlyReturn`, `extensions.*` (accepted,
no-ops), and from `/rds`: `toJsonObject`, `sql`, `select`, `insert`, `update`, `remove`,
`createPgStatement` and `typeHint`. Anything outside that set throws by name rather than answering
`undefined`, so a gap is visible instead of silent. `@aws-appsync/utils/dynamodb` covers `get`,
`put` and `remove`; `update`, `scan`, `query`, `sync` and `operations` compile a condition or update
expression and are not implemented, so they throw by name.

### What is rejected

| Construct | Why |
|---|---|
| `async` functions, `await`, promises | AWS's runtime has no async support at all |
| `import` of anything but `@aws-appsync/utils[/rds\|/dynamodb]` | resolvers have no filesystem or network access |
| `class`, `while`, `do...while`, generators, `yield` | not available in APPSYNC_JS |
| `try` / `catch` / `finally`, `throw` | not available; use `util.error` |
| `this`, `with`, `eval`, `debugger`, `require` | not available |

An `async` handler is caught before it runs, a handler returning a promise is caught after, and
imports are blocked by a module resolve hook, so a dynamic `import()` cannot slip past the source
scan. The scan blanks comments, strings and template text first, so the same keywords inside them
are not flagged. Recursion is also unavailable on AWS and is not detected, since that cannot be
determined lexically.

A rejected resolver fails its field with `errorType: UnsupportedFeature` and the line number, rather
than running.

### VTL resolvers

A VTL UNIT request template must render a JSON object with a `version` field. The
[template version](https://docs.aws.amazon.com/appsync/latest/devguide/resolver-mapping-template-changelog.html)
determines when the response template runs and how AppSync reports data source errors:

- `2017-02-28` supports `NONE`, DynamoDB, and Lambda. If a successful call returns `null`
  (for example, DynamoDB `GetItem` finds no item), the field is `null` and the response template
  does not run. On a data source error the template runs with `ctx.error` set. The field is `null`
  and the original error carries the template's output in `errors[].data`.
- `2018-05-29` also supports HTTP and RDS. The response template runs even for a `null` result.
  It receives data source failures in `ctx.error` and can raise the error, append it beside response
  data, or suppress it by returning a value.

Both versions pass a successful non-null result to the response template as `ctx.result`.
For UNIT resolvers, a missing or unsupported version, or a request that fails to render a JSON
object, fails the field with `errorType: MappingTemplate`.

A VTL PIPELINE resolver evaluates its request mapping template as the before step, then runs each
configured function's request template, data source, and response template before evaluating the
resolver response template as the after step. The previous stage's value is available as
`ctx.prev.result`, and one shared `ctx.stash` survives across every stage. VTL and APPSYNC_JS stages
can be mixed in the same pipeline.

VTL functions use their configured `functionVersion`, currently `2018-05-29`. You can omit
`version` from a function's request template. If you include it, `functionVersion` takes precedence.

Supported request documents are:

- `NONE`: an optional `payload`, which is unwrapped into `ctx.result`.
- DynamoDB: `GetItem`, `PutItem`, `UpdateItem`, `DeleteItem`, `Query`, and `Scan` requests.
- Lambda: `Invoke` with synchronous `RequestResponse` invocation. The function receives
  only the resolved `payload`; `version` and `operation` stay in the AppSync request document.
  When `payload` is omitted, Floci invokes the function with an empty object.
  VTL `BatchInvoke` requires batching field requests and is not implemented by the per-field
  resolver callback.
- HTTP: `method`, `resourcePath`, and optional `params`. See [HTTP requests](#http-requests).
- RDS: one or two `statements`, with optional `variableMap` and `variableTypeHintMap`.
  Statements run sequentially without a transaction. If the second fails, the first
  statement's effects remain committed.

Valid AppSync operations that the invoker does not implement fail with `errorType: UnsupportedOperation`.

The VTL context includes `ctx.arguments` / `ctx.args`, `ctx.source`, `ctx.stash`, `ctx.result`,
`ctx.error`, `ctx.identity`, `ctx.request`, `ctx.info`, and `ctx.prev`. Stash mutations survive from
the request template to the response template. `#return` in a resolver template returns its value
from the resolver and skips the remaining pipeline. In a function template it returns from that
function, skips any remaining work in the function, and continues with the next function or the
after template. `$util.error` fails the field with its selected type and details, and
`$util.appendError` reports an error beside the returned data.

The existing VTL loop, output-size, timeout, and reflection-sandbox limits apply. VTL-backed
EventBridge, OpenSearch, and Bedrock data sources are not implemented.

| Setting | Env | Default |
|---|---|---|
| `floci.services.appsync.js-runtime.enabled` | `FLOCI_SERVICES_APPSYNC_JS_RUNTIME_ENABLED` | `true` |
| `floci.services.appsync.js-runtime.enforce-appsync-subset` | … `_ENFORCE_APPSYNC_SUBSET` | `true` |
| `floci.services.appsync.js-runtime.url` | `FLOCI_SERVICES_APPSYNC_JS_RUNTIME_URL` | unset |
| `floci.services.appsync.js-runtime.image` | `FLOCI_SERVICES_APPSYNC_JS_RUNTIME_IMAGE` | `node:22-alpine` |
| `floci.services.appsync.js-runtime.container-name` | `FLOCI_SERVICES_APPSYNC_JS_RUNTIME_CONTAINER_NAME` | `appsync-js-runtime` |
| `floci.services.appsync.js-runtime.port` | `FLOCI_SERVICES_APPSYNC_JS_RUNTIME_PORT` | `0` (Docker picks) |
| `floci.services.appsync.js-runtime.start-timeout-seconds` | … `_START_TIMEOUT_SECONDS` | `60` |
| `floci.services.appsync.js-runtime.evaluation-timeout-seconds` | … `_EVALUATION_TIMEOUT_SECONDS` | `30` |
| `floci.services.appsync.js-runtime.keep-running-on-shutdown` | … `_KEEP_RUNNING_ON_SHUTDOWN` | `false` |

Set `url` to point at a Node server someone is already running, in which case Floci skips container
management entirely and never starts, adopts or stops anything. That is the same contract as
`floci.services.duck.url`, and it is the way to work on the sidecar itself or to run somewhere with
no Docker socket to reach.

Otherwise resolver execution needs Docker. Without it, a JS resolver fails its field with a message
naming the sidecar; the management API is unaffected. The container is stopped through
`ContainerTeardown` along with the other process-bound containers.

### Pipelines

A UNIT resolver is `request()` → data source → `response()`. A PIPELINE resolver runs its own
`request()` as the before step, then each function in `pipelineConfig.functions` in order as its own
request / data source / response, then its `response()` as the after step.

- `ctx.stash` is threaded through every stage, so the before step can hand work to the functions.
- Each stage sees the previous one's return value as `ctx.prev.result`.
- A function that exports no `response()` passes its data source result straight through.
- `runtime.earlyReturn(value)` makes `value` the field's result immediately, skipping every
  remaining stage including the after step.
- `util.error(...)` fails the field, carrying the resolver's own `errorType`, `errorInfo` and `data`
  onto the GraphQL error.
- `util.appendError(...)` stops nothing: the errors are returned **beside** the data.
- A **data source failure** does not fail the field by itself. The stage's `response()` handler is
  called with `ctx.error` set to `{message, type}` and no `ctx.result`, and it decides: re-raise
  with `util.error` / collect with `util.appendError`, or return a value and **suppress** the error.
  Suppression is AWS behaviour, and it is why resolvers carry an explicit `if (ctx.error)` branch:
  without one a failed query silently returns whatever the handler returned. A stage that exports
  no `response()` has nothing to make that decision, so there the error fails the field.

`ctx` carries `arguments` / `args`, `source`, `stash`, `prev`, `identity`, `request.authType`,
`info` (`fieldName`, `parentTypeName`, `variables`, `selectionSetList`) and `env` (the API's
environment variables).

`ctx.request.headers` exposes the current GraphQL request's headers to resolvers and pipeline
functions, including VTL templates. Names are lowercase: `X-Demo: marker-42` gives
`ctx.request.headers['x-demo']` the string `marker-42`. Repeated headers form an array in arrival
order. A comma within a single value stays part of that value. Floci omits `cookie`. Internal
service mutations without an HTTP request see an empty header map.

### Data sources

| Type | Behaviour |
|---|---|
| `NONE` | The request is the result; a `payload` member is unwrapped, as on AWS. Supports APPSYNC_JS plus both VTL versions on UNIT resolvers and `2018-05-29` on pipeline functions. |
| `AWS_LAMBDA` | `Invoke` and `BatchInvoke` for APPSYNC_JS, and `Invoke` for both VTL versions on UNIT resolvers and `2018-05-29` on pipeline functions. Both runtimes send only the resolved `payload` to the function; `BatchInvoke` sends the payload list. On a function error, `ctx.error.type` is `Lambda:` followed by the invoke's `FunctionError` (`Lambda:Unhandled` for a thrown error), and `ctx.error.message` is the function's `errorMessage`, or the raw error payload when it has none. |
| `RELATIONAL_DATABASE` | Statements run over the RDS Data API against `rdsHttpEndpointConfig`. Accepts `{statements, variableMap}`, the `{statement, parameters}` the `/rds` helpers build, a list of either, or a bare SQL string. `variableTypeHintMap` is honoured, without it a bound date binds as text and PostgreSQL refuses the comparison (`operator does not exist: timestamp with time zone >= character varying`), so a resolver's date filters need it. The result is wrapped as `{sqlStatementResults: […]}`, which is what `toJsonObject()` reads. Supports APPSYNC_JS plus `2018-05-29` VTL UNIT resolvers and pipeline functions. |
| `AMAZON_DYNAMODB` | `GetItem`, `PutItem`, `UpdateItem`, `DeleteItem`, `Query`, `Scan`, through the native DynamoDB path so expressions, conditions and indexes all apply. Items come back as **plain JSON**, not attribute values, as AppSync returns them. `nextToken` is an opaque encoding of `LastEvaluatedKey`. `BatchGetItem`, `TransactWriteItems` and `Sync` are not implemented and say so. Supports APPSYNC_JS plus both VTL versions on UNIT resolvers and `2018-05-29` on pipeline functions. |
| `HTTP` | HTTP requests from APPSYNC_JS and `2018-05-29` VTL UNIT resolvers and pipeline functions. Returns `{statusCode, headers, body}`, including non-success responses. See [HTTP requests](#http-requests) for endpoint and signing limits. |
| `AMAZON_EVENTBRIDGE`, `AMAZON_OPENSEARCH_SERVICE`, `AMAZON_BEDROCK_RUNTIME` | Not implemented; a resolver using one fails its field naming the type. |

A field with no resolver falls back to reading its value off the parent object, which is how the
fields of an object a resolver returned are populated.

### HTTP requests

An HTTP data source uses `httpConfig.endpoint`. Its resolver returns `method`, `resourcePath`,
and optional `params.headers`, `params.query`, and `params.body`. Methods are `GET`, `POST`,
`PUT`, `PATCH`, and `DELETE`. Header and query values must be strings; query values are URL-encoded.
A string body is sent as text and an object body is JSON-encoded. The resource path is appended
to the configured endpoint's base path and cannot select another host.

For example, a VTL request template can return:

```json
{"version":"2018-05-29","method":"GET","resourcePath":"/items","params":{"query":{"limit":"10"}}}
```

The response handler receives `ctx.result.statusCode`, `ctx.result.headers`, and the text
`ctx.result.body`. A 4xx or 5xx response is still a result for the handler to inspect. Transport
failures use `HttpException`; invalid request mappings use `MappingTemplate`. Requests and responses
are limited to 5 MiB, and transport work has a 30-second deadline. Redirects and automatic retries
are disabled. Supported response charsets are respected; a missing, blank, or unrecognized charset
falls back to UTF-8. HTTPS keeps certificate and hostname verification enabled.
HTTP resolver callbacks use separate batches so independent query fields can run concurrently;
root mutation fields retain their selection order.

VTL response templates render JSON. If the upstream body is a JSON object and the GraphQL
field returns an object, a template can emit the body directly with `$ctx.result.body`.
Bare non-JSON text causes a mapping error, a blank body yields `null`, and a JSON array is
suited to a matching GraphQL list field.
For a GraphQL `String` field that should contain the original HTTP response text, encode the
body as a JSON string:

```vtl
$util.toJson($ctx.result.body)
```

To extract a value from a JSON response body, parse the body inside the template and encode
the value the field should return:

```vtl
#set($body = $util.parseJson($ctx.result.body))
$util.toJson($body.status)
```

Use the extraction example with a JSON object that contains `status`. Floci's
`$util.parseJson` returns an empty map for malformed JSON or an empty string, so there is
no `status` to extract in those cases. Choose a GraphQL field type compatible with the
value the template emits, or convert the value explicitly before calling `$util.toJson`.

Unsigned requests support public HTTP(S) endpoints and local development services on localhost
or private container networks. Floci rejects IPv4 and IPv6 link-local addresses
(`169.254.0.0/16` and `fe80::/10`) and the AWS IPv6 metadata address (`fd00:ec2::254`),
including IPv4-mapped equivalents and hostnames with any such DNS answer. It connects using
the validated DNS snapshot. This shared policy does not block Alibaba metadata at
`100.100.100.200`; that address remains reachable if the host can route to it.
Unsigned HTTP data sources do not require a service role. Transport capacity is bounded to
four active requests and sixteen queued requests. The caller deadline also covers DNS lookup,
but system DNS can ignore cancellation: a stuck lookup retains its worker until it returns.
If all four workers are stuck in DNS, other endpoints also lose transport capacity; excess
requests fail with `HttpException`.

For the following local AWS operations, set `httpConfig.authorizationConfig.authorizationType`
to `AWS_IAM` and supply `awsIamConfig.signingRegion`, `awsIamConfig.signingServiceName`, and the
data source's `serviceRoleArn`:

| Signing service | Supported requests |
|---|---|
| `scheduler` | `POST`, `GET`, and `DELETE` on `/schedules/<name>` for CreateSchedule, GetSchedule, and DeleteSchedule. Query parameters are limited to `groupName` and `clientToken`. |
| `states` | `POST /` with `X-Amz-Target: AWSStepFunctions.SendTaskSuccess` or `AWSStepFunctions.SendTaskFailure`, using `application/json` or `application/x-amz-json-1.0`. |

The endpoint must be the service's standard regional HTTPS hostname, for example
`https://scheduler.us-west-2.amazonaws.com`. The signing region must be a canonical published region
in the API's partition. The target region may differ from the API's region. The role ARN must belong
to the API's account and partition, and the target service must be enabled. Requests go to Floci's
own listener with temporary role credentials that are removed on completion or failure. With
`floci.services.iam.enforcement-enabled=true`, the role must exist and trust `appsync.amazonaws.com`,
including any source conditions, and the native service applies its IAM policies. With enforcement
off (the default), role existence, trust and permission checks are permissive, as for other local
data sources. Removing temporary credentials does not make permissive IAM mode enforce revocation
against a delayed or replayed request. Enable IAM enforcement when that check is required.
The native service's response is preserved in either mode. Step Functions tokens remain bound to
their owning account and region. Other signing services, operations, endpoint forms, and authorization
types are unsupported and fail before credentials or a request are sent.

## Pagination

All `List` operations support cursor-based pagination via query parameters:

| Parameter | Description |
|---|---|
| `maxResults` | Maximum number of items to return |
| `nextToken` | Opaque token for the next page |

The `nextToken` is a Base64 URL-encoded integer offset. A missing token starts from offset 0. An invalid token returns `InvalidNextTokenException` (400).

```bash
# First page
aws appsync list-graphql-apis \
  --max-results 10 \
  --endpoint-url $AWS_ENDPOINT_URL

# Next page (use the nextToken from previous response)
aws appsync list-graphql-apis \
  --max-results 10 \
  --next-token "eyJvZmZzZXQiOjEwfQ==" \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Cascade Delete

Deleting a GraphQL API (`DeleteGraphqlApi`) automatically deletes all child resources:

- Schema and schema creation status
- All data sources
- All resolvers
- All functions
- All types
- All API keys
- All channel namespaces
- All domain name associations

This matches AWS behavior where deleting an API removes its entire configuration.

## CloudFormation

Floci provisions these AppSync resource types:

| Type | `Ref` returns | `Fn::GetAtt` attributes Floci serves |
|---|---|---|
| `AWS::AppSync::GraphQLApi` | the API id (AWS: the API ARN) | `ApiId`, `Arn`, `GraphQLEndpointArn`, `GraphQLUrl`, `GraphQLDns`, `RealtimeUrl`, `RealtimeDns` |
| `AWS::AppSync::GraphQLSchema` | `<ApiId>GraphQLSchema` | `Id` (AWS rejects it, see below) |
| `AWS::AppSync::DataSource` | the data source ARN | `DataSourceArn`, `Name` |
| `AWS::AppSync::FunctionConfiguration` | the function ARN | `FunctionArn`, `FunctionId`, `Name`, `DataSourceName` |
| `AWS::AppSync::Resolver` | the resolver ARN | `ResolverArn`, `TypeName`, `FieldName` |
| `AWS::AppSync::ApiKey` | the key id, `da2-...` (AWS: the key ARN) | `ApiKey`, `ApiKeyId`, `Arn` |

`GraphQLEndpointArn` returns
`arn:<partition>:appsync:<region>:<account>:endpoints/graphql-api/<apiId>`. Use it to
configure an [EventBridge AppSync target](eventbridge.md#appsync-targets); the API's `Arn`
continues to identify `apis/<apiId>` for IAM permissions.

`Ref` on a `GraphQLApi` or an `ApiKey` returns its ARN, as on AWS: `apis/<apiId>` or
`apis/<apiId>/apikeys/<keyId>`. The child resources take the bare id from `Fn::GetAtt ApiId`, and
`Fn::GetAtt ApiKey` is the `da2-` value a client sends. Stacks created before Floci returned the ARN
move to it on their next update.

One template with all six types (an API with `API_KEY` plus `AWS_IAM` auth, `LogConfig`,
`XrayEnabled`, an inline schema, an `AWS_LAMBDA` data source, a direct Lambda resolver, an
`APPSYNC_JS` resolver, a function and an API key) was deployed to AWS and to Floci, and so was a
`GraphQLApi` with `AMAZON_COGNITO_USER_POOLS` default auth and a `UserPoolConfig`. Every resource
reached `CREATE_COMPLETE` on both, and the auth, `LogConfig` and `XrayEnabled` settings
`GetGraphqlApi` returns afterwards are the same. `Ref` and `Fn::GetAtt` agree except for these
differences:

- `GraphQLUrl` and `RealtimeUrl` point at Floci: `<base-url>/v1/apis/<apiId>/graphql` and the
  matching WebSocket URL ending in `/graphql/realtime`. `GraphQLDns` and `RealtimeDns` are the
  host of `base-url`. AWS returns `https://<id>.appsync-api.<region>.amazonaws.com/graphql` and
  `wss://<id>.appsync-realtime-api.<region>.amazonaws.com/graphql`, where `<id>` is not the API id.
  Floci does not serve the realtime endpoint.
- `Fn::GetAtt` on a `GraphQLSchema`'s `Id` resolves to the same value as `Ref`. AWS refuses the
  template with `Resource type AWS::AppSync::GraphQLSchema does not support attribute {Id}`.
- Generated ids differ in format: a function id is 7 characters on Floci and 26 on AWS.

An `UpdateStack` that changes the API `Name` and one resolver's `Code` updates both in place on
AWS and on Floci: every id and ARN stays the same and no other resource is touched. Deleting the
stack removes every resource.

A `GraphQLSchema` with `DefinitionS3Location` and no inline `Definition`, and `CodeS3Location` on
a `Resolver` or `FunctionConfiguration`, fail the resource with `ValidationError`. Give the schema
inline in `Definition` and the code inline in `Code`.

`AWS::AppSync::Api`, `ApiCache`, `ChannelNamespace`, `DomainName`, `DomainNameApiAssociation`,
`SourceApiAssociation` and `Type` are not provisioned. By default such a resource is stubbed: it
reaches `CREATE_COMPLETE` and nothing is created for it. Set
`allow-stub-unsupported-resource-types` to `false` to fail it instead, see
[CloudFormation](cloudformation.md#supported-resource-types).

## Not Implemented

These AWS AppSync capabilities are not yet implemented:

- **Data source adapters**: EventBridge, OpenSearch, and Bedrock connectors
- **Guardrails**: query depth / complexity limits and related errors
- **Realtime subscriptions**: WebSocket real-time subscriptions
- **Caching**: API-level and per-resolver caching
- **Merging source APIs**: `StartSchemaMerge` and `ListTypesByAssociation` (the [associations](#merged-api-associations) themselves are served)
- **Data source introspection**: `StartDataSourceIntrospection`, `GetDataSourceIntrospection`

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APPSYNC_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_APPSYNC_TRUSTED_COGNITO_POOLS_FILE` | unset | [External Cognito issuers and public keys](#trust-an-external-cognito-pool) |
| `FLOCI_SERVICES_APPSYNC_GRAPHQL_IMAGE` | `floci/floci-sidecar-graphql:0.2.1` | Image of the GraphQL sidecar |
| `FLOCI_SERVICES_APPSYNC_GRAPHQL_URL` | unset | URL of a GraphQL sidecar that already runs; when set, Floci starts no container for it |
| `FLOCI_SERVICES_APPSYNC_SCHEMA_WORKER_THREADS` | `4` | Worker threads for asynchronous schema creation |
| `FLOCI_SERVICES_APPSYNC_SCHEMA_WORKER_SHUTDOWN_TIMEOUT_SECONDS` | `30` | Seconds to wait for schema creations in flight on shutdown |
| `FLOCI_SERVICES_APPSYNC_VTL_MAX_LOOPS` | `10000` | Maximum `#foreach` iterations a VTL resolver template may execute |
| `FLOCI_SERVICES_APPSYNC_VTL_MAX_OUTPUT_CHARS` | `1048576` | Maximum characters a VTL resolver template may render |
| `FLOCI_SERVICES_APPSYNC_VTL_TIMEOUT_MILLIS` | `5000` | Maximum wall-clock time a VTL resolver template may spend evaluating |

Request/response mapping templates render inside the same VTL reflection sandbox described for
API Gateway in [api-gateway.md](api-gateway.md#configuration) (`SecureUberspector`, with `Class`,
`ClassLoader`, `Runtime`, `ProcessBuilder`, `System`, `Thread`, `java.io.File` and related
classes/packages blocked), and are subject to the same three limits above. The loop cap truncates
a `#foreach` at the configured iteration count and lets the template finish rendering with
whatever output it produced up to that point; it does not fail the resolver. Exceeding the
output-size or execution-time limit does fail the resolver, the same way any other VTL evaluation
error does.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a GraphQL API
aws appsync create-graphql-api \
  --name my-api \
  --authentication-type API_KEY \
  --endpoint-url $AWS_ENDPOINT_URL

# Start schema creation
aws appsync start-schema-creation \
  --api-id API_ID \
  --definition 'type Query { hello: String }' \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a data source (NONE type for local resolvers)
aws appsync create-data-source \
  --api-id API_ID \
  --name my-datasource \
  --type NONE \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a resolver
aws appsync create-resolver \
  --api-id API_ID \
  --type-name Query \
  --field-name hello \
  --data-source-name my-datasource \
  --endpoint-url $AWS_ENDPOINT_URL

# Create an API key
aws appsync create-api-key \
  --api-id API_ID \
  --description "Test key" \
  --endpoint-url $AWS_ENDPOINT_URL

# List all APIs
aws appsync list-graphql-apis \
  --endpoint-url $AWS_ENDPOINT_URL

# Register a custom domain
aws appsync create-domain-name \
  --domain-name api.example.com \
  --certificate-arn arn:aws:acm:us-east-1:000000000000:certificate/123 \
  --endpoint-url $AWS_ENDPOINT_URL

# Associate domain with API
aws appsync associate-api \
  --domain-name api.example.com \
  --api-id API_ID \
  --endpoint-url $AWS_ENDPOINT_URL

# Execute a GraphQL query (data-plane; send credentials for the API auth mode)
curl -s -X POST "$AWS_ENDPOINT_URL/v1/apis/API_ID/graphql" \
  -H "Content-Type: application/json" \
  -H "x-api-key: da2-YOUR_API_KEY" \
  -d '{"query":"{ hello }"}'

# Create a channel namespace
aws appsync create-channel-namespace \
  --api-id API_ID \
  --name my-channels \
  --endpoint-url $AWS_ENDPOINT_URL
```
