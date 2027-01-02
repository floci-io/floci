# API Gateway

Floci supports both API Gateway v1 (REST APIs) and API Gateway v2 (HTTP APIs).

HTTP integrations preserve path encoding through custom domains and `execute-api` hosts as well
as path-based endpoints. For example, `/files/a%25b` reaches an HTTP backend with `%25` intact.

## JWT issuer network policy

HTTP API JWT authorizers fetch the configured issuer's OIDC discovery document and JWKS. Floci
rejects HTTP issuers and destinations that resolve to local, link-local, private, or other
non-public addresses by default. This prevents an authorizer configuration from turning JWT
verification into an SSRF path.

For an isolated development environment with a local fixture issuer, set
`FLOCI_SECURITY_ALLOW_PRIVATE_JWT_TARGETS=true`. This shared JWT policy also applies to AppSync
OIDC providers, the OIDC providers `AssumeRoleWithWebIdentity` takes a token of, and the trusted token
issuers of IAM Identity Center's JWT Bearer grant. The option permits private HTTPS targets and HTTP
URLs that use a literal private or loopback address. It does not permit public HTTP targets, nor a
link-local or cloud instance-metadata address (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`). Keep it
disabled when Floci can receive untrusted API configuration.

With TLS enabled, an issuer Floci serves itself, such as a Floci Cognito user pool, presents a
certificate of Floci's local CA. The discovery document and JWKS are fetched trusting the same CA
bundle Floci gives the containers it launches (see [TLS](../configuration/tls.md)), so a JWT
authorizer on a Floci user pool verifies its tokens, as one on a Cognito user pool does on AWS. Its
address is still a private one, so it also needs `FLOCI_SECURITY_ALLOW_PRIVATE_JWT_TARGETS=true`.

## JWT signing keys

The consumers the network policy covers choose the key a token is verified with from the issuer's
JWKS the same way. A key the set declares for another purpose verifies nothing: one whose `use` is
not `sig`, whose `key_ops` lists no `verify`, or whose `alg` is not `RS256` (RFC 7517, sections 4.2
to 4.4). A key that declares none of these may verify a token. Where several keys share a `kid`,
the last that may verify a token is the one it names.

An HTTP API JWT authorizer takes only a token whose `kid` names a key, as the HTTP API guide requires:
"The token must have a header claim that matches the key in the jwks_uri that signed the token." An
AppSync OIDC provider does the same, its guide requiring the JWKS "to contain JSON fields of kty and
kid". The guides for `AssumeRoleWithWebIdentity` and for the JWT Bearer grant's trusted token issuers
name no `kid` rule. For those two, Floci reads a token without a `kid` (or with a null one) as
OpenID Connect Core 1.0 allows one: it is verified with the issuer's key when the key set holds
exactly one key, and refused when it holds several of any kind, since the specification requires a
`kid` "If there are multiple keys in the referenced JWK Set document". A `kid` that is no key id,
such as an object or an empty string, names no key the issuer publishes, so its token is refused.

The key set is cached for 10 minutes and fetched again when a token names a `kid` the cached set
does not publish, the sign of a rotated key that OpenID Connect Core 1.0 (section 10.1.1) gives: "The
verifier knows to go back to the jwks_uri location to re-retrieve the keys when it sees an unfamiliar
kid value." A token naming no key, or naming a key the set publishes for another purpose, gives no
such sign, so it is checked against the cached set.

Floci does not compare the discovery document's `issuer` with the configured issuer URL. Every
consumer except AppSync's OIDC-only mode already requires the token's `iss` to equal that URL. A Floci
Cognito user pool's discovery document names the issuer from Floci's base URL, so the comparison
would refuse that pool's tokens wherever it is reached under another host name.

## Integration target addresses

REST API `HTTP` and `HTTP_PROXY` integrations, HTTP API `HTTP_PROXY` integrations and WebSocket API
HTTP integrations send the request from Floci itself, so Floci screens where it may go. When an
integration is invoked, Floci resolves the integration URI's host and refuses link-local and cloud
instance-metadata addresses (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`).

How a refusal reaches the caller depends on the integration:

- `HTTP_PROXY`, on a REST or an HTTP API, answers `502`.
- A REST `HTTP` integration treats the refusal like a backend `502` and runs it through the
  integration responses, so with only a default `200` response the client gets `200`. A
  `5\d{2}` selection pattern surfaces it.
- A WebSocket integration fails with `500`: `$connect` rejects the upgrade, and a message route
  sends no reply.

For an `http://` URI, Floci connects to the address it checked, so a name that resolves differently
on a second lookup cannot reach a refused address. For an `https://` URI, it checks the address and
then hands the URL to the JDK HTTP client, which resolves the name again when it connects, so a name
that changes between the two lookups is not screened. Treat the check as the boundary for `http://`
targets only.

Loopback and private addresses stay reachable, since an integration in front of a service on the
same host or in a neighbouring container is the normal case in local development. Unlike the JWT
policy above, no setting refuses them, so keep Floci off networks where untrusted callers can
create integrations.

## Custom API IDs

API IDs are generated randomly, which means endpoint URLs change every time you recreate an API. To pin
one, pass the reserved `floci:override-id` tag on creation and Floci uses its value as the API ID. This
works for both v1 (`CreateRestApi`) and v2 (`CreateApi`), and matches the tag other services such as KMS
and Cognito already use.

```bash
aws apigateway create-rest-api \
  --name my-api \
  --tags '{"floci:override-id":"my-fixed-id","env":"test"}' \
  --endpoint-url http://localhost:4566
# the API is now reachable at the stable id "my-fixed-id"
```

The override key is consumed rather than stored, so it never appears in the tags the API returns. Any
other tags in the same request are kept. Because an ID cannot change after creation, an override that
differs from the API's ID is rejected with `BadRequestException`. Resending the current ID is accepted,
so CloudFormation and Terraform updates keep working.

Values must be non-blank and must not contain whitespace, control characters, or `/`, `?`, `#`, since
those would break the endpoint URL. An invalid value is rejected with `BadRequestException`.

Creating a second API with an override ID that already exists in the region is rejected with
`ConflictException` instead of overwriting the existing API, matching how KMS and Cognito treat
duplicate override IDs.

> [!NOTE]
> API Gateway previously used a `_custom_id_` tag for this. It still works so existing setups keep
> running, and it is now stripped from the returned tags the same way, but it is deprecated: prefer
> `floci:override-id`. If both are present, `floci:override-id` wins, which lets you set both during a
> migration. The `_custom_id_` key is API Gateway specific and is not reserved for any other service.

## API Gateway v1 (REST APIs) {#v1}

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/restapis/...`

`ImportRestApi` and `PutRestApi` return parser warnings in the REST API's `warnings` array.
Set the lowercase query parameter `failonwarnings=true` (SDK: `failOnWarnings`) to reject
a warning-bearing definition with `BadRequestException` before creating or changing
the API. The default is `false`. A successful import with no warnings clears any prior
warnings; malformed definitions and fatal import errors remain errors in either mode.

`PutRestApi` defaults to `mode=merge`. Merge keeps paths, methods, models, authorizers,
request validators, and gateway responses omitted from the incoming definition. An incoming
method replaces the complete existing method at the same path and HTTP verb, including its
integration and responses. Use `mode=overwrite` to clear those API definitions before import.
During merge, a method can reference a retained Lambda or Cognito authorizer even when the
incoming security schemes omit it. A same-name Lambda authorizer keeps its existing URI when
the incoming definition provides no new URI. If a same-name authorizer changes between Lambda
and Cognito, retained methods that reference it use the new authorization type. An explicit
operation-level `security: []` leaves that method without authorization.
For a same-name Cognito authorizer, merge also keeps its existing pool ARNs when the incoming
definition provides no new `providerARNs`; an explicit list replaces them, including `[]`.

REST OpenAPI imports resolve `${AWS::Region}`, `${AWS::AccountId}`, and `${AWS::Partition}`
throughout the definition before parsing it. Values come from the request region and
account, so the same definition can be imported across regions and partitions. This
includes mapping templates and applies to both `ImportRestApi` and `PutRestApi`.

OpenAPI integration types `aws`, `aws_proxy`, `http`, `http_proxy`, and `mock`, including
uppercase and mixed-case spellings, are
stored as the public Integration values `AWS`, `AWS_PROXY`, `HTTP`, `HTTP_PROXY`,
and `MOCK`. Both `GetIntegration` and `GetMethod.methodIntegration` return these
canonical values after import, merge, or overwrite.
The accepted type list is generated from Botocore's public API Gateway service model
and checked by `make aws-data-check`; importing an API requires no AWS SDK or network lookup.
Unknown integration type strings produce warnings and leave the method without an
integration. With `failOnWarnings=true`, the import or update is rejected before
changing the API. Leading/trailing whitespace and non-ASCII lookalikes are not accepted.

### Model templates

`GetModelTemplate` returns the same sample VTL format for REST and WebSocket API models.
Object properties use two-space indentation and sample values, including `"foo"` for
strings and `3.1415` for numbers. Arrays contain a `##TODO:` comment and a
`#foreach($elem in $inputRoot.TODO)` placeholder to customize for the source payload.
This is a starting point for a mapping template, not a projection of the input JSON.
Top-level array directives are unindented, with one space surrounding each sample element.

Nested objects, typed arrays and finite local JSON Pointer references
(`#/definitions/...`) are supported. Updating a model changes its next template;
no generated-template cache or additional persistent state is used. The existing
`AmazonApiGatewayV2` JSON compatibility target also accepts `GetModelTemplate`, with
`ApiId` and `ModelId` inputs and a `Value` response.

Template generation supports a bounded JSON-schema subset for `application/json` models.
Composition (`allOf`, `anyOf`, `oneOf`, `not`), enums, const values, union types,
tuple/untyped arrays, external or cyclic references, and property names containing
VTL delimiters (`'`, `"`, `\`, `$`, `#`) or control characters return
`UnsupportedOperation` (HTTP 501). Constraints such as ranges and formats do not
choose the sample values. A schema must state a supported type or provide
`properties`/`items` from which a type can be inferred.

Malformed JSON, including extra tokens after the schema, returns
`BadRequestException` (HTTP 400). Top-level scalar models also return HTTP 400,
with `Unsupported data type for mapping template: <type>`. Schema admission at
model creation and update is unchanged; valid schemas outside the generator's
subset remain storable. HTTP APIs reject model creation because models are only
supported for WebSocket APIs in API Gateway v2.
Template reads for a missing WebSocket model return `NotFoundException` (HTTP 404)
with `Invalid model identifier specified: <id>`.

Local generation limits are 1,048,576 schema characters, 4,096 visited schema nodes,
32 levels of nesting and 262,144 output characters. These are Floci limits, not
AWS service quotas.

### Supported Operations

| Category | Operations |
|---|---|
| **APIs** | CreateRestApi, ImportRestApi, PutRestApi, GetRestApi, GetRestApis, UpdateRestApi, DeleteRestApi |
| **Resources** | CreateResource, GetResource, GetResources, UpdateResource, DeleteResource |
| **Methods** | PutMethod, GetMethod, UpdateMethod, DeleteMethod |
| **Method Responses** | PutMethodResponse, GetMethodResponse, DeleteMethodResponse |
| **Integrations** | PutIntegration, GetIntegration, UpdateIntegration, DeleteIntegration |
| **Integration Responses** | PutIntegrationResponse, GetIntegrationResponse, UpdateIntegrationResponse, DeleteIntegrationResponse |
| **Deployments** | CreateDeployment, GetDeployment, GetDeployments, UpdateDeployment, DeleteDeployment |
| **Stages** | CreateStage, GetStage, GetStages, UpdateStage, DeleteStage, FlushStageCache, FlushStageAuthorizersCache, GetExport |
| **Authorizers** | CreateAuthorizer, GetAuthorizer, GetAuthorizers, UpdateAuthorizer, DeleteAuthorizer |
| **API Keys** | CreateApiKey, ImportApiKeys, GetApiKey, GetApiKeys, UpdateApiKey, DeleteApiKey |
| **Usage Plans** | CreateUsagePlan, GetUsagePlan, GetUsagePlans, UpdateUsagePlan, DeleteUsagePlan, GetUsage |
| **Usage Plan Keys** | CreateUsagePlanKey, GetUsagePlanKey, GetUsagePlanKeys, DeleteUsagePlanKey |
| **Request Validators** | CreateRequestValidator, GetRequestValidator, GetRequestValidators, UpdateRequestValidator, DeleteRequestValidator |
| **Gateway Responses** | PutGatewayResponse, GetGatewayResponse, GetGatewayResponses, UpdateGatewayResponse, DeleteGatewayResponse |
| **Models** | CreateModel, GetModel, GetModels, GetModelTemplate, UpdateModel, DeleteModel |
| **Documentation Parts** | CreateDocumentationPart, GetDocumentationPart, GetDocumentationParts, UpdateDocumentationPart, DeleteDocumentationPart |
| **Documentation Versions** | CreateDocumentationVersion, GetDocumentationVersion, GetDocumentationVersions, UpdateDocumentationVersion, DeleteDocumentationVersion |
| **Client Certificates** | GenerateClientCertificate, GetClientCertificate, GetClientCertificates, UpdateClientCertificate, DeleteClientCertificate |
| **Domain Names** | CreateDomainName, GetDomainName, GetDomainNames, UpdateDomainName, DeleteDomainName |
| **Base Path Mappings** | CreateBasePathMapping, GetBasePathMapping, GetBasePathMappings, UpdateBasePathMapping, DeleteBasePathMapping |
| **Account** | GetAccount, UpdateAccount |
| **Tags** | TagResource, UntagResource, GetTags (ListTagsForResource) |

`UpdateMethod` refuses an unknown or immutable patch path (`httpMethod`, `methodResponses`, `methodIntegration`) with `Invalid patch path <path>`, and an operation that cannot apply to a known path (such as `remove` on `/authorizationType` or `move` anywhere) with `Invalid patch operation specified. Must be 'add'|'remove'|'replace'`; either way nothing is applied. On the scalar members `add` acts as `replace`, but an `add` or `replace` with no value on `/authorizationType`, `/apiKeyRequired` or `/requestModels/<type>` is refused with `a <op> of <path> requires a value`, and an empty `/authorizationType` with `/authorizationType must not be empty`; and `remove` clears `authorizerId`, `operationName` and `requestValidatorId`. `CUSTOM` or `COGNITO_USER_POOLS` needs an `authorizerId` on the method or in the same patch, and removing the `authorizerId` of such a method is refused. `add` or `remove` on `/authorizationScopes/<scope>` (or on `/authorizationScopes` with the scope in `value`) changes one scope; `replace` on one scope is refused.

`UpdateStage` applies a patch whole or not at all, as AWS does: an operation it refuses leaves the stage as it was, the operations before it included. A method setting's throttling limit that is not a number is refused with `Invalid throttling setting`, and a cache TTL that is not an integer, or is above 3600, with `Invalid time-to-live setting, must be an integer no greater than 3600`. An unknown method setting path in a replacement patch is refused with `BadRequestException` and the AWS `Invalid method setting path` message.

Documentation part listing covers created parts. The `UNDOCUMENTED` location status does not
discover API locations without documentation content yet.

`TagResource`, `UntagResource` and `GetTags` also accept API key and usage plan ARNs,
`arn:aws:apigateway:<region>::/apikeys/<id>` and `arn:aws:apigateway:<region>::/usageplans/<id>`.
An ARN nested under `/restapis/<id>/` other than a stage, such as a deployment or resource, is rejected with `BadRequestException`.
An ARN with an account segment is rejected with `BadRequestException` and an ARN from another region with `NotFoundException`, as on AWS.
Tagged REST APIs, stages, API keys, usage plans and custom domain names are discoverable through the
[Resource Groups Tagging API](resource-groups-tagging.md), whose `TagResources` and `UntagResources`
write REST API, stage, API key, usage plan and custom domain name tags through to API Gateway.

### REST API Pagination

`GetRestApis` accepts `limit` and `position`, returns 25 APIs by default and caps pages at 500.
A nonterminal page includes `position`; the final page omits it. An unknown or blank `position`
is a `BadRequestException`.

### API Key Pagination

`GetApiKeys` accepts `limit` and `position`, returns 25 keys by default and caps pages at 500.
A nonterminal page includes `position`; the final page omits it. An unknown or blank `position`
is a `BadRequestException`. `includeValues` applies to every page. `name` keeps the keys whose
name starts with it and `customerId` the keys of that customer; both apply before paging.

### Domain Name Pagination

`GetDomainNames` accepts `limit` and `position`, returns 25 domain names by default and caps pages
at 500. A nonterminal page includes `position`; the final page omits it. An unknown or blank
`position` is a `BadRequestException`.

### Base Path Mapping Pagination

`GetBasePathMappings` accepts `limit` and `position`, returns 25 mappings by default,
and caps pages at 500. A nonterminal page includes an opaque `position`; the final
page omits it. Positions belong to the caller's account, Region and domain. Paging
uses each record's stored base path, so legacy root records that report the same
`basePath` remain distinct. Looking up a missing domain still returns `NotFoundException`.


### Deployment Pagination

`GetDeployments` accepts `limit` and `position`, returns 25 deployments by default,
and caps pages at 500. Use the returned `position` to continue a partial collection;
the final page omits it. Positions belong to the caller's account, Region and REST
API. A missing parent API returns `NotFoundException`.


### API Key Behaviour Notes

#### `CreateApiKey` and `ImportApiKeys` share one route

Both operations are `POST /apikeys`, and AWS tells them apart by the query string, not by
`Content-Type`: `ImportApiKeys` carries `?mode=import&format=csv` and a CSV body, `CreateApiKey`
carries no query parameters and a JSON body. The SDKs send `ImportApiKeys` with no `Content-Type`
header at all, so Floci accepts any media type on this route and dispatches on `mode`.

The CSV header row is addressed by name, not position. AWS's own column set is
`Name,Key,Description,Enabled,UsagePlanIds`; a `Key` column is required, and a missing `Enabled`
column defaults to `true`. Duplicate key values are reported in the `warnings` array, and
`failonwarnings=true` turns those warnings into a `BadRequestException`.

#### `enabled` defaults to `false`

`CreateApiKey` creates the key disabled when the request body has no `enabled` field, matching
AWS. AWS SDKs that model `enabled` as a plain boolean, such as the AWS SDK for Go v2, leave the field
out of the request when it is `false`, so a client that wants a usable key must send
`enabled: true`. An `AWS::ApiGateway::ApiKey` CloudFormation resource that omits `Enabled` is
likewise created, or updated, as disabled.

#### `generateDistinctId`

REST OpenAPI imports recognize a required `apiKey` security scheme in the `x-api-key` header
as `apiKeyRequired`. The imported method uses the same enabled-key and usage-plan stage checks
as an explicitly created method. An `awsSigv4` Authorization scheme remains a separate
`AWS_IAM` requirement and is not treated as an API key. An operation's explicit `security: []`
removes inherited requirements on overwrite.

API key identifiers are generated independently from their secret values when `generateDistinctId`
is absent, matching current AWS behavior, or explicitly set to `true`. The deprecated explicit
`generateDistinctId=false` behavior is retained for compatibility and uses the key value as its
identifier. A caller-supplied `value` remains available only from create responses and reads that
explicitly request values.

#### Revocation

`DeleteApiKey` detaches the key from every usage plan before removing it, matching AWS. A usage plan key
stores its own copy of the key value, so without that sweep a deleted key would stay listed by
`GetUsagePlanKeys` and keep being recognised on the data plane. `DeleteUsagePlan` drops the plan's keys
the same way, so a plan recreated with the same pinned id starts with none.

`GetUsagePlanKeys` accepts `limit` and `position`, returns 25 keys by default and caps pages at 500.
A nonterminal page includes `position`; the final page omits it, and an unknown `position` is a
`BadRequestException`.

`requestContext.identity.apiKey` is only populated when the `x-api-key` header matches a key that still
exists and has `enabled` set to `true`, so disabling a key through `UpdateApiKey` takes effect
immediately.

A method with `apiKeyRequired` rejects a request whose `x-api-key` is missing, unknown, disabled,
deleted, or not bound to the stage by a usage plan, with `403` `{"message":"Forbidden"}` and
`x-amzn-ErrorType: ForbiddenException`, as AWS does. The header stays when the API customises its
`INVALID_API_KEY` gateway response.

A request whose key is attached to the stage's usage plan is metered on every method of that stage,
including methods without `apiKeyRequired`, and before request validation, as measured against AWS.
An unknown key, or one outside the stage's plans, is not metered on a method that does not require a
key. See [Usage plan enforcement](#usage-plan-enforcement).

#### API key source

A REST API's `apiKeySource` is set with `CreateRestApi`, a `replace /apiKeySource` patch on
`UpdateRestApi`, or an imported `x-amazon-apigateway-api-key-source`, and defaults to `HEADER`. Any
other value is refused with `BadRequestException`. A stage export leaves the extension out, as AWS's
does.

With `AUTHORIZER`, the `x-api-key` header is not read. The key is the `usageIdentifierKey` the
method's Lambda authorizer returns, checked against usage plans as above, and reported as
`requestContext.identity.apiKey` and `apiKeyId` to a Lambda proxy integration. The authorizer's own
event carries no key, since none is known before it runs. A method that requires a key and is not
behind a Lambda authorizer then always answers `403`.

### REST Lambda Authorizers

TOKEN and REQUEST authorizers must return a nonempty `principalId` and an IAM policy. Floci
checks all statements against `execute-api:Invoke` and the current method ARN, including
wildcards, conditions and explicit deny precedence. A policy that does not grant the method
returns `403`. Invalid policies or non-scalar context values return `500`. Scalar context keys,
including keys such as `tenant-id`, are retained in Lambda proxy events.
The alphanumeric and underscore restriction in the mapping reference applies to properties
referenced through `$context.authorizer.property`, not to the returned context map.

A missing TOKEN identity header returns `401` without invoking Lambda. For a REQUEST
authorizer with caching enabled, every configured identity source must be present and nonempty.
Creating or updating a cached REQUEST authorizer without an identity source returns `400`.
The default TTL is 300 seconds, so omitting the TTL still requires an identity source.
With caching disabled, REQUEST authorizers receive the request even when identity sources
are missing. A Lambda `Unauthorized` error returns `401`; other function errors return `500`.

`authorizerResultTtlInSeconds` caches the validated policy, principal and context together.
A zero TTL disables caching. Cache entries are scoped to the account, region, API, stage,
deployment, authorizer configuration and ordered identity values. Each cache hit evaluates
the policy for the current method again. `FlushStageAuthorizersCache` clears a stage's entries
through `DELETE /restapis/{apiId}/stages/{stageName}/cache/authorizers` and returns `202`.
A flush also invalidates pending invocations, so a result started before the flush cannot
repopulate that stage's cache afterward.

See the AWS [Lambda authorizer workflow](https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-use-lambda-authorizer.html)
and [response contract](https://docs.aws.amazon.com/apigateway/latest/developerguide/api-gateway-lambda-authorizer-output.html).

### Custom Domain Names

`GetDomainNames` accepts the `resourceOwner` values `SELF` and `OTHER_ACCOUNTS`.
Other supplied values, including an empty value, return `ValidationException`.

A domain created with `CreateDomainName` is `AVAILABLE` at once. A request whose `Host` header is
the domain itself or `<domain>.regional.local` is routed through the domain's base path mappings
to the mapped REST API stage. A `REGIONAL` domain reports that name as its `regionalDomainName`,
with a `regionalHostedZoneId` and its regional certificate. An `EDGE` domain reports only its
distribution, as on AWS: a `distributionDomainName` under `cloudfront.net` and the fixed
CloudFront hosted zone `Z2FDTNDATAQYW2`, and no regional field even when it was given a regional
certificate. A `REGIONAL` domain reports no distribution. The
`regionalHostedZoneId` is the zone the [General Reference](https://docs.aws.amazon.com/general/latest/gr/apigateway.html)
publishes for the domain's region, or the placeholder `Z2FDTNDATAQYL2`, which is no AWS zone, in a
region the table does not list. The id is set at creation, so a stored domain keeps the one it
was created with. Moving a
domain between the two types with `UpdateDomainName` creates or drops the distribution. A
domain created with no endpoint type is `EDGE`, as on AWS; it is `REGIONAL` when the request
carries a regional certificate (`regionalCertificateArn` or `regionalCertificateName`) or the
partition has no edge-optimized endpoints.
`GetDomainName` returns the `domainNameArn`, the `endpointConfiguration`, its `certificateArn`, the
`regionalCertificateArn` of a `REGIONAL` domain, and the `tags`. Tags are managed through `TagResource`, `UntagResource` and `GetTags` on
`arn:aws:apigateway:<region>::/domainnames/<domain>`. A second mapping on a base path that
already has one is a `ConflictException`. While a base path mapping, or an API mapping made through the v2
API, names a REST API's stage, `DeleteStage` refuses that stage and `DeleteRestApi` refuses the API with a
`BadRequestException` naming one such domain, the first by name, as AWS does. Mutual TLS, ownership
verification certificates and endpoint access modes are accepted and ignored.

#### Private domains and routing rules

Create a private domain with the REST API's `CreateDomainName`, endpoint type `PRIVATE`, an ACM
`certificateArn` and `TLS_1_2`. The response includes a `domainNameId` and an account-qualified
`domainNameArn` ending in `/domainnames/<name>+<id>`. Pass that ARN to
`CreateDomainNameAccessAssociation` with source type `VPCE` and a VPC endpoint ID. Floci serves
the exact host while an association exists. It does not model VPC network isolation or verify which
endpoint a local HTTP request traversed. Floci stores and returns the private domain's `policy`
but does not evaluate it on invocation. The target REST API's policy still applies.
List associations with `GetDomainNameAccessAssociations`
and remove them with `DeleteDomainNameAccessAssociation` or `RejectDomainNameAccessAssociation`.

Use the v2 routing rule operations with the domain name and, for private domains, its ID.
`ROUTING_RULE_ONLY` returns 403 if no rule matches. `ROUTING_RULE_THEN_BASE_PATH_MAPPING`
(`ROUTING_RULE_THEN_API_MAPPING` in v2) tries the existing mappings after the rules. The default
uses mappings alone. Rules run in ascending priority order. Each rule invokes one REST API
stage, with the same public or private endpoint scope as the domain. An empty condition list
matches every request. Otherwise the base path and all header conditions must match.
`stripBasePath` removes the matching prefix before the stage handles the request.

Setting `disableExecuteApiEndpoint` on a REST API disables direct execution and leaves custom
domain invocations available. CloudFormation and Cloud Control can manage
`AWS::ApiGatewayV2::RoutingRule` using the domain ARN.

An ACM certificate a domain names in `certificateArn` or `regionalCertificateArn` is in use while
the domain exists: ACM lists the domain under `InUseBy` and `DeleteCertificate` returns
`ResourceInUseException` until the domain is deleted or switched to another certificate. See
[ACM](acm.md).

With TLS enabled, `CreateDomainName` also adds the domain to Floci's server certificate, so
`https://<domain>` verifies against the ACM chain without a restart. The name must sit under a
local suffix such as `localhost.floci.io`; see [TLS](../configuration/tls.md).

Templates can create domains and mappings with `AWS::ApiGateway::DomainName` and
`AWS::ApiGateway::BasePathMapping`; see [CloudFormation](cloudformation.md).

Custom-domain invocation resolves the domain's owner independently of the caller, then
uses only that owner's mappings in the domain's region. If the same hostname is stored
under multiple accounts or regions, invocation returns `409 ConflictException` instead
of choosing one. Domain and mapping management remain scoped to the requesting account.
Once a mapping resolves, invocation keeps its API type, account and region even if an
API with the same ID exists elsewhere. Without a mapping, a signed request can select the
caller's own API in its signing region; requests without a matching scope reject ambiguous IDs.
This routing lookup does not add IAM identity or resource-policy evaluation.

### IAM Authorization (`AWS_IAM`) {#iam-authorization}

A method (v1) or route (v2) whose `authorizationType` is `AWS_IAM` requires a SigV4-signed caller.
A WebSocket API's `$connect` route under `AWS_IAM` requires its client to sign the request that
upgrades the connection, see [WebSocket APIs under IAM authorization](#websocket-apis-under-iam-authorization).

REST invocation URLs identify the API owner independently of the caller's account.
An unsigned request can therefore reach a public method, or receive the method's
authentication error, when the API belongs to a nondefault account. Signed callers
from another account use the same resource lookup and still undergo signature
verification. Management requests remain scoped to the requesting account.
When an API ID is ambiguous, signed callers retain access to their own account's API in
the signing region; requests without a matching caller scope are rejected.
This lookup does not add IAM identity or resource-policy evaluation.
Before the integration runs, the signature is verified against the request as it arrived (method,
path, query string, the headers named in `SignedHeaders`, and the SHA-256 of the body). A request
that reaches the API through a [custom domain](#custom-domain-names) or an `execute-api` virtual
host is verified against the path the caller signed, not the `/execute-api/...` form Floci
rewrites it to internally. Both
placements AWS accepts are honoured: an `Authorization` header and a presigned query string
(`X-Amz-Algorithm=AWS4-HMAC-SHA256`). The credential must be scoped to the `execute-api` service.

Temporary credentials must also present the session token they were issued with, as
`X-Amz-Security-Token` (a header, or a query parameter on a presigned request). As on AWS, the
token is read only from where the signature is, and an empty one counts as sent. The token is
compared against the value recorded when STS minted the credential, so a missing or fabricated one
is rejected: the secret alone is not the whole credential. A long-term key must come with no
token, as on AWS. Whether the token is covered by `SignedHeaders` is not required either way, since
SigV4 leaves that service-specific.

Rejections are `403`, and never reach the integration:

| Condition | REST (v1) `message` / `x-amzn-ErrorType` | HTTP API (v2) |
|---|---|---|
| No SigV4 credentials at all | `Missing Authentication Token` / `MissingAuthenticationTokenException` | `Forbidden` |
| Credentials present but incomplete, or scoped to another service | `Incomplete Signature` / `IncompleteSignatureException` | `Forbidden` |
| Access key the emulator never issued | `The security token included in the request is invalid.` / `UnrecognizedClientException` | `Forbidden` |
| Temporary credential presenting no `X-Amz-Security-Token`, or an empty one with any key | `The security token included in the request is invalid.` / `UnrecognizedClientException` | `Forbidden` |
| `X-Amz-Security-Token` that is not the token the key was issued with, or any token with a long-term key | `The security token included in the request is invalid` / `UnrecognizedClientException` | `Forbidden` |
| `X-Amz-Date` outside the 5-minute window, or a presigned URL past `X-Amz-Expires` | `Signature expired` / `InvalidSignatureException` | `Forbidden` |
| Signature mismatch | `The request signature we calculated does not match…` / `InvalidSignatureException` | `Forbidden` |

A verified caller reaches the integration as `requestContext.identity.{accessKey, accountId, caller,
user, userArn}` on a REST proxy or HTTP API 1.0 event, and as `requestContext.authorizer.iam` on an
HTTP API 2.0 event.

As on AWS, a REST (v1) `AWS_PROXY` or `HTTP_PROXY` integration never receives the caller's
`Authorization` header when the method is `AWS_IAM`, and on any method the header is dropped if it
carries a SigV4 signature. `X-Amz-Date`, `X-Amz-Security-Token` and every other header still pass
through, and a `Bearer` token on a method without `AWS_IAM` reaches the integration unchanged.
HTTP API (v2) integrations receive `Authorization` as the caller sent it.

Sign with any access key the emulator has issued (`CreateAccessKey`, or the temporary credentials
from `AssumeRole`), or with the well-known local-dev `test`/`test` pair that Floci accepts across
S3, RDS, and ElastiCache. No other unregistered key is accepted: an unknown key cannot sign for
itself. Any AWS SDK sends the session token automatically, so temporary credentials need no special
handling; a hand-rolled signer must include it.

> [!NOTE]
> A session minted before Floci recorded session tokens (one restored from a persisted store
> written by an earlier version) has no issued token to compare against. Such a credential must
> still present a token, but its value cannot be checked. Re-minting it with `AssumeRole` restores
> the full check.

> [!NOTE]
> By default Floci authenticates the caller but does not authorize the call: it does not evaluate
> `execute-api:Invoke` against the caller's IAM policies or a resource policy, so any validly
> signed, known caller is let through. With IAM enforcement on, the call is authorized as well:
> by the caller's own policies and a REST API's resource policy, see
> [Resource policies](#resource-policies), and on an HTTP API route or a WebSocket API's `$connect`
> route by the caller's own policies, see [HTTP APIs under IAM enforcement](#http-apis-under-iam-enforcement)
> and [WebSocket APIs under IAM authorization](#websocket-apis-under-iam-authorization).
> `principalOrgId` and `cognitoIdentity` are always null -
> Organizations membership and identity-pool federation are not modelled.

### Resource Policies {#resource-policies}

A REST API's `policy` is stored as it was sent and returned by `GetRestApi`. With
[IAM enforcement](iam.md#iam-enforcement-mode) on it is also evaluated on the execute path, as
`execute-api:Invoke` on the ARN of the method being called:
`arn:aws:execute-api:<region>:<account>:<api-id>/<stage>/<VERB>/<path>`. `<VERB>` is the verb of
the request, also on an `ANY` method, and `<path>` is the concrete request path. A `Resource` or
`NotResource` in the short form `execute-api:/<stage>/<VERB>/<path>` stands for that ARN under the
API that holds the policy; the stored policy is not rewritten.

Who the caller is depends on the method's `authorizationType`:

| Method | Caller | What has to allow the call |
|---|---|---|
| `AWS_IAM` | The signing IAM user, role session or account root, checked once the signature has been verified | The caller's own policies or the API's policy within the API's account, both across accounts. An explicit `Deny` in either refuses. An API without a policy leaves a caller of its account to its own policies and refuses a caller of another account |
| `NONE` | Anonymous, even when the request is signed | The API's policy alone, through a statement whose `Principal` is `"*"` |
| `CUSTOM`, `COGNITO_USER_POOLS` | Not checked against the policy | The authorizer decides |

The request carries the keys its connection gives every IAM check: the caller's address as
`aws:SourceIp`, whether it was sent over TLS as `aws:SecureTransport`, and `aws:UserAgent` and
`aws:referer` from the headers that carry them. It also carries a signed caller's principal keys
such as `aws:PrincipalArn`, which is the role's ARN for a role session. With
[TLS](../configuration/tls.md) on, the address is that of the client Floci's TLS proxy accepted,
not the proxy's own loopback connection; a request whose connection names no address carries no
`aws:SourceIp`. `aws:SourceVpc` and `aws:SourceVpce` are not set, so a statement conditioned on
one of them sees a request without that key.

A `PRIVATE` REST API's policy is evaluated like any other API's: the check depends on the method's
`authorizationType`, on the API having a policy and on IAM enforcement, not on the endpoint type.
What is missing for a private API is its networking. Calls do not arrive through a VPC endpoint,
so the private-network keys `aws:SourceVpc` and `aws:SourceVpce` are never set: an `Allow` that
requires one of them with `StringEquals` matches no call, and a `Deny` under `StringNotEquals` on
one of them matches every call. The statements that do not test those two keys decide as they do
on AWS.

A refused call is answered with `403`, `x-amzn-ErrorType: AccessDeniedException` and the message
under `Message`, with the account of the method's ARN masked to its last four digits, as measured
on AWS (eu-west-1, 2026-10-02):

```json
{"Message":"User: arn:aws:sts::111122223333:assumed-role/reader/session is not authorized to perform: execute-api:Invoke on resource: arn:aws:execute-api:eu-west-1:********3333:abc123/v1/GET/x with an explicit deny in a resource-based policy"}
```

An anonymous caller is named `User: anonymous`. A call that no statement allows ends with
`because no resource-based policy allows the execute-api:Invoke action` for an anonymous caller,
and with the policy type IAM enforcement names for a signed one; those two endings were not
measured on AWS. An `ACCESS_DENIED` (or `DEFAULT_4XX`) [gateway response](#gateway-responses)
shapes the answer, with the message as `$context.error.messageString`. A request that fails
authentication on an `AWS_IAM` method is answered as before, ahead of the policy.

An API without a policy is one whose policy neither allows nor denies, as the
[policy evaluation outcome tables](https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-authorization-flow.html)
give it: a signing caller of the API's account needs its own policies to allow the call, and one of
another account is refused. The action checked is the one the API Gateway developer guide says a
caller's policies need to invoke a method, `execute-api:Invoke`, which Floci reads from its
generated IAM tables.

Not evaluated: every call while IAM enforcement is off. Not emulated for a private API, whose policy
is otherwise evaluated: private endpoint networking and the `aws:SourceVpc` and `aws:SourceVpce` condition keys that come with it.
The local-dev `test` access key is not checked, as elsewhere under enforcement.

### HTTP APIs under IAM enforcement {#http-apis-under-iam-enforcement}

An HTTP API takes no resource policy ("Resource policies aren't currently supported for HTTP
APIs"), and "API Gateway invokes your API route only if the client has `execute-api` permission
for the route" ([IAM authorization for HTTP APIs](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-access-control-iam.html)).
With IAM enforcement on, the signing caller of an `AWS_IAM` route is checked once its signature has
been verified: its own policies must allow `execute-api:Invoke` on the route's ARN,
`arn:aws:execute-api:<region>:<account>:<api-id>/<stage>/<VERB>/<path>`, with the keys the
request's connection gives every IAM check, as above. A caller of another account than the API's
is refused, since no resource policy can allow it. A REST API given the same id through the
`floci:override-id` tag lends the route none of its policy. A refused call is answered as every
other IAM failure on an HTTP API, `403` with `{"message":"Forbidden"}`, and the integration does
not run.

### WebSocket APIs under IAM authorization {#websocket-apis-under-iam-authorization}

A WebSocket API's authorization is set on its `$connect` route, which "protects the other routes".
With `authorizationType` `AWS_IAM` there, "you must sign requests with Signature Version 4 (SigV4)"
([IAM authorization for WebSocket APIs](https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-websocket-control-access-iam.html)):
the client signs the request that upgrades its connection, with an `Authorization` header or a
presigned query string, and the signature is verified as on a REST or HTTP API, against the path
and host the client connected to (`/ws/<api-id>/<stage>` in Floci's path form). On the path form, the
API is looked up in the Region the credential names, whether in the `Authorization` header or in a
presigned query's `X-Amz-Credential`. This holds with IAM enforcement off too, where the local-dev
`test` key is accepted as elsewhere.

With IAM enforcement on, the signing caller's own policies must then allow `execute-api:Invoke` on
the route's ARN in the format the guide gives a WebSocket route,
`arn:aws:execute-api:<region>:<account>:<api-id>/<stage>/<route-key>` (`.../dev/$connect`), with
the keys the upgrade's connection gives every IAM check. A WebSocket API takes no resource policy,
so a caller of another account than the API's is refused, and a REST API given the same id through
the `floci:override-id` tag lends the route none of its policy. The action and the ARN format are
read from the guide into Floci's generated IAM tables. A client refused either way is answered
`403`, the `$connect` integration does not run, and "the connection will not be established".

With IAM enforcement on, a call to the `@connections` API must be signed too: "These requests use
IAM authorization, so you must sign them with Signature Version 4 (SigV4)"
([Use @connections commands](https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-how-to-call-websocket-api-connections.html)).
The signing caller's own policies must then allow `execute-api:ManageConnections` ("ManageConnections
controls access to the @connections API") on the call's ARN, which uses "the same ARN format as REST
APIs": `arn:aws:execute-api:<region>:<account>:<api-id>/<stage>/<verb>/@connections/<connection-id>`.
The action is read from the guide, and the format from the Service Reference's format of REST APIs,
into Floci's generated IAM tables. A refused call is answered `403` `ForbiddenException`.

Not evaluated: every call while IAM enforcement is off. Not done: the `$connect` event does not
carry the verified caller as `requestContext.identity`.

### Request Model Validation

Imported OpenAPI and Swagger request models can reference sibling models, including recursive
references. Body validation resolves these schemas within the same API while preserving inline
definitions. API Gateway model URLs (`https://apigateway.amazonaws.com/restapis/{api}/models/{name}`)
also resolve from that deployment's snapshot in every partition, including China.
Other schema URLs are not fetched.

Rejected bodies return `Invalid request body` by default. Custom gateway responses can access
the schema validation detail through `$context.error.validationErrorString`.

Each deployment snapshots its model schemas. Updating or deleting a model does not change
validation for an existing deployment; deploy again to apply those changes. Deployments saved
before model snapshots were introduced retain their previous behavior until redeployed.

### Gateway Responses

A REST API's gateway responses customise what the gateway itself answers when it, rather than
the integration, produces the response. All 21 AWS response types are accepted, keyed by
`responseType`; `GetGatewayResponses` lists every type, reporting the ones never customised with
`defaultResponse: true`, their AWS default `statusCode`, and the default
`{"message":$context.error.messageString}` template. `PutGatewayResponse` is an upsert,
`UpdateGatewayResponse` accepts `add`/`replace`/`remove` on `/statusCode`,
`/responseParameters/<name>` and `/responseTemplates/<content-type>` (JSON-pointer escaped, e.g.
`application~1json`), and `DeleteGatewayResponse` restores the default. The
`x-amazon-apigateway-gateway-responses` OpenAPI extension is imported by `ImportRestApi` and
`PutRestApi`, and `AWS::ApiGateway::GatewayResponse` is provisioned by CloudFormation.

On the execute plane every gateway-generated answer resolves the customisation for its type,
then for `DEFAULT_4XX` / `DEFAULT_5XX`, and applies the configured `statusCode`, the
`gatewayresponse.header.*` parameters (`'static'`, `method.request.header.*`,
`method.request.querystring.*`, `method.request.path.*`, `context.*`, `stageVariables.*`) and the
`responseTemplates` (selected by the request's `Accept` header, falling back to
`application/json`), with `$context.error.message`, `$context.error.messageString`,
`$context.error.responseType` and `$context.error.validationErrorString` available to the template.
This is what lets a browser read a `401`/`403`/`400` as such instead of as a CORS failure once
`DEFAULT_4XX` maps `Access-Control-Allow-Origin`, exactly as the console's "Enable CORS" does.

| Gateway-generated answer | `responseType` | `x-amzn-ErrorType` |
|---|---|---|
| No resource matches the path, or none declares the method (`403 Missing Authentication Token`) | `MISSING_AUTHENTICATION_TOKEN` | `MissingAuthenticationTokenException` |
| `AWS_IAM` method without a signature | `MISSING_AUTHENTICATION_TOKEN` | `MissingAuthenticationTokenException` |
| `AWS_IAM` signature malformed or mismatching | `INVALID_SIGNATURE` | `IncompleteSignatureException` / `InvalidSignatureException` |
| `AWS_IAM` signature outside the 5-minute window, or a presigned URL past its expiry | `EXPIRED_TOKEN` | `InvalidSignatureException` |
| `AWS_IAM` access key the emulator never issued | `ACCESS_DENIED` | `UnrecognizedClientException` |
| Lambda authorizer returns `Deny` | `ACCESS_DENIED` | `AccessDeniedException` |
| Lambda authorizer fails or throws | `AUTHORIZER_FAILURE` | `AuthorizerConfigurationException` |
| Cognito authorizer gets no token, an invalid one, one from another pool, or one claiming none of the method's authorization scopes (`401 Unauthorized`) | `UNAUTHORIZED` | `UnauthorizedException` |
| Method with `apiKeyRequired` and no usable `x-api-key` (`403 Forbidden`) | `INVALID_API_KEY` | `ForbiddenException` |
| Usage plan throttle refuses the key (`429 Too Many Requests`) | `THROTTLED` | `TooManyRequestsException` |
| Usage plan quota for the period is used up (`429 Limit Exceeded`) | `QUOTA_EXCEEDED` | `LimitExceededException` |
| Request validator rejects a parameter (`400 Missing required request parameters: [...]`) / the body | `BAD_REQUEST_PARAMETERS` / `BAD_REQUEST_BODY` | `BadRequestException` |
| `passthroughBehavior` rejects the request `Content-Type` (`415`) | `UNSUPPORTED_MEDIA_TYPE` | `BadRequestException` |
| Missing or unresolvable integration or URI, MOCK template that does not render | `API_CONFIGURATION_ERROR` | `InternalServerErrorException` |
| Lambda proxy function error, malformed proxy payload, or missing function | `INTEGRATION_FAILURE` | `InternalServerErrorException` |

A request validator's parameter check names every required parameter the request lacks in one message, in the
order the method lists them, as AWS does (AWS's own order can differ). A query parameter that is absent or empty
(`?q` or `?q=`), a header that is absent, empty or only whitespace, and a path variable the request leaves empty
or the resource does not have all count as missing; a query value of a single space does not.

A customised `statusCode` overrides the status Floci would otherwise send; the `x-amzn-ErrorType` stays, as on AWS.
A gateway response that maps its own `gatewayresponse.header.x-amzn-ErrorType` (that exact key) replaces it for
`BAD_REQUEST_PARAMETERS`, `BAD_REQUEST_BODY`, `UNSUPPORTED_MEDIA_TYPE`, `API_CONFIGURATION_ERROR` and
`INTEGRATION_FAILURE`, and is sent ahead of it for the other types, as AWS does. Request size and WAF
answers are not produced on the execute plane, so `REQUEST_TOO_LARGE` and `WAF_FILTERED` can be
configured but never fire, and an `HTTP`/`HTTP_PROXY` backend's own status is relayed rather than
treated as a gateway response.

### Not Implemented

These management-plane operations have no handler in v1. Calls will return `404` or an error:

- Authorizer testing: `TestInvokeAuthorizer`
- `ImportDocumentationParts`

The execute plane (actual proxied HTTP traffic via `/restapis/{id}/{stage}/_user_request_/…`)
is implemented separately and is not counted as management-plane operations. A deployed REST
API is also available at `http://{apiId}.execute-api.localhost.floci.io:4566/{stage}/{path}`
(or with the region label, `{apiId}.execute-api.{region}.localhost.floci.io`)
and `/execute-api/{apiId}/{stage}/{path}`. All three forms use the same method authorization
and mappings, and each dispatches the verb the caller used: a `HEAD` matches the resource's `HEAD`
method, or its `ANY` one where `HEAD` is not declared, is signed and authorized as `HEAD`, and is
what a proxy integration is called with. The answer carries the integration's status without a body,
as a `HEAD` response does. It supports these integration types; others return an error:

| Type | Support |
| --- | --- |
| `AWS_PROXY` (Lambda proxy) | ✅ |
| `AWS` (Lambda / AWS service with VTL request/response templates) | ✅ |
| `HTTP_PROXY` (passthrough to an arbitrary HTTP backend) | ✅ |
| `HTTP` (non-proxy, with VTL request/response templates) | ✅ |
| `MOCK` | ✅ |

A `MOCK` integration renders its request template and uses the `statusCode` it produces to pick the integration response, exactly as AWS does: the first response whose `selectionPattern` matches wins, otherwise the response without a pattern (the default) answers. This is what makes CORS preflights declared with a `204` response (CDK's `addCorsPreflight`) carry their `Access-Control-*` headers.

`HTTP_PROXY` forwards the request to the integration's `uri` — with `{param}` placeholders resolved from the matched resource's path parameters — and relays the backend's status, headers and body unchanged. Per AWS, no request templates and no integration-response selection apply to `HTTP_PROXY`, so a backend `4xx`/`5xx` reaches the caller verbatim rather than being remapped. `integration.request.{header,querystring,path}.*` → `method.request.*` mappings are applied. Hop-by-hop headers (including `Host`) are stripped. An unreachable or failing backend yields `502`, and so does an integration URI that cannot be parsed. A path parameter copied from the request path keeps the caller's percent-encoding, so `/index/NIFTY%2050` and `/files/a%2Fb` reach the backend as sent, and a path value mapped from anywhere else, such as a header, is percent-encoded. HTTP API `HTTP_PROXY` integrations treat path parameters the same way.

A greedy resource captures only the path segments after its parent. For example,
`/api/v1/auth/signup/{proxy+}` captures `checkpoint/status` from
`/api/v1/auth/signup/checkpoint/status`, so an integration URI ending in
`/api/v1/auth/signup/{proxy}` forwards the prefix once. It needs at least one, so a root
`/{proxy+}` does not serve `/`: only a method on the root resource does, and without one `/` is
answered as a path no resource serves, `403 Missing Authentication Token` unless a
[gateway response](#gateway-responses) overrides it, as on AWS. Greedy parameter names other
than `proxy` are supported, including in `integration.request.path.*` mappings.

A greedy resource may sit below ordinary path parameters: `/catalog/{kind}/{name+}` serves
`/catalog/scopes/a/b` with `kind` set to `scopes` and `name` to `a/b`. When several resources
match a request, they are ranked as on AWS: more literal segments first, then more segments
before the greedy parameter, then the resource whose literal comes first at the first position
where they differ. A resource that does not declare the request's method yields to the next one.

An `AWS_PROXY` integration receives the request path as the caller encoded it, as on AWS: nothing
in `path`, `requestContext.path` or `pathParameters` is decoded. `/files/a%2Fb/c` on
`/files/{proxy+}` gives `proxy` the value `a%2Fb/c`, and `/items/caf%C3%A9` on `/items/{id}`
gives `id` the value `caf%C3%A9`. A resource is still matched on the decoded path. When the path
as received matches that resource too, the parameters keep the caller's encoding: `/files/a%2Fb/c` on
`/files/{kind}/{rest+}` gives `kind` = `a%2Fb` and `rest` = `c`. When it does not, they keep the values
the decoded path was matched with: `/files%2Fa/b/c`, which AWS refuses, gives `kind` = `a` and `rest` = `b/c`.

REST `HTTP_PROXY` and `HTTP` integrations also accept `context.*` sources in header, query
and path parameter mappings. Supported request fields are `accountId`, `apiId`, `deploymentId`,
`httpMethod`, `path` (including the stage), `protocol`, `requestId`, `resourceId`, `resourcePath`,
`stage`, `domainName`, `domainPrefix`, `extendedRequestId`, `requestTime` and `requestTimeEpoch`.
Identity fields include the immediate TCP peer's `sourceIp`, `userAgent`, a resolved API key's
`apiKey` and `apiKeyId`, and the verified IAM caller's `accessKey`, `accountId`, `caller`, `user`
and `userArn`. `context.requestId` uses the same ID as the authorizer and integration templates.
A valid UUID in `x-amzn-RequestId` overrides that ID; `extendedRequestId` is generated independently. `context.authorizer.principalId` and
`context.authorizer.<property>` come from the successful authorizer result; authenticated Cognito
claims are available as `context.authorizer.claims.<property>`. String, number and boolean values
are forwarded as strings. Missing values and objects are not mapped. An explicit header mapping
replaces all inbound values of that header, regardless of casing.

For a header mapped from `context.*`, inbound values are also removed when the context value is
missing or is not a scalar. The backend therefore cannot receive a client-supplied value in place
of an absent authorizer claim. An unresolved `method.request.*` mapping retains the existing
HTTP proxy passthrough behavior.

`method.request.*` sources always read the original inbound headers, query parameters and path
parameters. Mapped destinations do not change another mapping's source, regardless of mapping order.
Scalar `method.request.header.*` and `method.request.querystring.*` sources select the first
inbound value.
`method.request.multivalueheader.*` and `method.request.multivaluequerystring.*` preserve repeated
values in either HTTP integration type. `stageVariables.*`, the raw `method.request.body` and
`method.request.body.<JSONPath>` are supported too.

Use alphanumeric or underscore authorizer context keys, as required by the
[AWS mapping contract](https://docs.aws.amazon.com/apigateway/latest/developerguide/api-gateway-mapping-template-reference.html).
For example, return `userClaims` in the authorizer context and map
`integration.request.header.X-User-Claims` from `context.authorizer.userClaims`. The HTTP header
name can contain hyphens. REST Lambda authorizer policy evaluation, response validation and
result caching are handled separately from these integration mappings.

A backend response body larger than the 10 MB API Gateway payload quota yields `413` with `{"message":"Request Entity Too Large"}`. The same limit applies to HTTP API `HTTP_PROXY` integrations.

Passthrough keeps repeated values repeated, in both directions: `?tag=a&tag=b` reaches the backend as two `tag` parameters rather than one `tag=a,b`, a header sent twice arrives twice (a request is refused with `400` when it sends two different `Authorization` values, or repeats `Content-Type`, `Host`, `Smithy-Protocol` or an `x-amz-`, `x-amzn-` or `x-ses-` header AWS's APIs take one value in), and a backend that returns two `Set-Cookie` headers relays two to the caller. Comma-joining them would not be reversible, since a cookie's `Expires` attribute contains a comma of its own. An explicit `integration.request.header.X` or `integration.request.querystring.X` mapping overwrites, so it replaces any repeated inbound values with the single mapped one.

`HTTP` (non-proxy) transforms in both directions instead:

- **Request** — the body is the rendered `requestTemplates` entry selected by the incoming `Content-Type` (falling back to the type without its charset), subject to `passthroughBehavior` (`NEVER` and `WHEN_NO_TEMPLATES` return `415`). Only headers and query parameters named by `integration.request.*` mappings are forwarded; unmapped inbound headers are **not** passed through — that passthrough is `HTTP_PROXY`'s job.
- **Response** — the backend's reply runs through the method's integration responses. As in AWS, `selectionPattern` is matched against the backend's **HTTP status code** (for `AWS`/Lambda integrations it is matched against the error message instead), so `"5\\d{2}"` on a `502` integration response remaps any backend `5xx` to `502`. The matched response's `responseTemplates` render the body, `responseParameters` map `integration.response.header.*` (case-insensitively) or `integration.response.body.<jsonpath>` onto `method.response.header.*`, and `$context.responseOverride` assignments take precedence. With no integration responses configured, the backend's status and body are relayed as-is.

A response header whose value would hold CR, LF, NUL or any other control character besides tab is left out of the response, as is one whose name is not a valid header name. That covers values from integration and MOCK `responseParameters`, `$context.responseOverride.header` assignments, a Lambda proxy result's `headers`, `multiValueHeaders` and `cookies`, and gateway response `gatewayresponse.header.*` mappings, which can copy the caller's query string or body. The rest of the response is sent as usual, and Floci logs a warning naming the header but not its value. A `Content-Type` chosen this way, or taken from a gateway response template's media type, falls back to the one Floci would otherwise send, and to `application/json` when that one cannot be sent either.

### Resource Method Introspection

`GetResources` and `GetResource` return the configured HTTP method names in `resourceMethods`,
with empty objects by default. Request `embed=methods` to include the supported method fields:
authorization settings, request parameters and models, method responses, and integration
configuration. Resources without methods omit `resourceMethods`.

For example, `aws apigateway get-resources --rest-api-id <id> --embed methods` lists method
metadata without a separate `get-method` call for each operation.

### Client certificates

`GenerateClientCertificate` makes a self-signed RSA 2048 certificate, valid for 365 days, whose private key API Gateway
keeps. A stage given one with `UpdateStage` (`/clientCertificateId`) presents it to the HTTPS backends of its `HTTP` and
`HTTP_PROXY` integrations that ask for a client certificate. The path also takes the ARN of an ACM certificate that is
issued, imported or from a private CA, and made for client authentication; ACM then refuses to delete it. A certificate
a stage uses cannot be deleted.

### Stage OpenAPI Export

`GetExport` returns a deployed REST API as OpenAPI 3.0 (`oas30`) or Swagger 2.0 (`swagger`).
Set `Accept: application/json` (the default) or `application/yaml`. The response contains the
specification body with `Content-Type` and `Content-Disposition` headers.

```bash
aws apigateway get-export --rest-api-id <id> --stage-name dev --export-type oas30 \
  --parameters extensions=apigateway --accepts application/json api.json
```

By default, integration and authorizer definitions are omitted, while the authorization-type marker
remains in each security scheme. A protected API exported without authorizer definitions cannot be
safely re-imported: Floci returns `BadRequestException` before changing resources. For an importable
protected definition, include `extensions=authorizers` or `extensions=apigateway`.
Only schemes referenced by an operation's effective security requirements need a definition;
unused schemes do not prevent re-import. Explicit operation security overrides API-level security,
including an empty security list that makes the operation public.

Request `extensions=integrations` or `extensions=authorizers` for the respective definitions;
`extensions=apigateway` includes both, request validators, customized gateway responses, API policy
and binary media types. Exports include stored methods (including ANY),
request parameters and JSON models, response headers, security requirements, and supported integration
settings. Exported integration types and passthrough settings use OpenAPI's lowercase spelling;
import normalizes them to management API enum values.

New deployments retain an export snapshot. Undeployed edits do not change it, and exporting another
stage uses that stage's deployment. Deployment description updates preserve the snapshot. Older
persisted deployments without a snapshot must be redeployed before export; Floci returns an explicit
`BadRequestException` rather than exporting the live definition.

This exports Floci's stored configuration, not the original uploaded document. Unsupported metadata and
Postman extensions are outside this operation's scope. A stage with a documentation version exports its parts under
`x-amazon-apigateway-documentation`, unless `extensions` names others only; they are not merged into the entities
they describe. Non-JSON models are rejected. Swagger supports only one body schema per
operation, so methods using different request models per content type cannot be exported as Swagger;
use `oas30` instead. Swagger response headers do not retain the method-response required flag.
Integration responses must have distinct selection patterns to fit OpenAPI's response map. Duplicate
patterns (including multiple default responses) and the literal regex `default`, which is reserved
in that map, return `BadRequestException` rather than silently discarding or changing a response.

### Integration Settings

`PutIntegration` persists and `GetIntegration` returns the full configuration, including the mapping templates and integration responses that IaC tools diff against:

| Field | Behaviour |
| --- | --- |
| `requestParameters` / `requestTemplates` | Applied at invoke time and returned on read-back |
| `passthroughBehavior` | `NEVER` and `WHEN_NO_TEMPLATES` reject an unmatched Content-Type with `415` |
| `timeoutInMillis` | Honoured; defaults to AWS's 29,000 ms. Values below 50 are rejected. The 29s ceiling is an edge-optimized limit, so Regional APIs may exceed it |
| `responseTransferMode` | Defaults to `BUFFERED`. `STREAM` is accepted only for `HTTP_PROXY` and `AWS_PROXY` integrations and is stored and returned by the management API, but execution responses are still buffered; response streaming is not yet implemented |
| `tlsConfig.insecureSkipVerification` | Honoured, with AWS's semantics: it stops requiring the backend certificate to be issued by a trusted CA, so a private-CA or self-signed backend is reachable, but expiration, hostname and the presence of a root certificate authority are still checked |
| `contentHandling` | `CONVERT_TO_TEXT` base64-encodes a binary request for mapping templates; `CONVERT_TO_BINARY` base64-decodes a text request before sending it |
| `connectionType` / `connectionId` | `VPC_LINK` requires `connectionId` to name an existing, available VPC link; an unknown link yields `502` |
| `cacheNamespace` / `cacheKeyParameters` | Form the response cache key (see below) |
| `credentials` | Persisted and returned. With IAM enforcement on, an `AWS` or `AWS_PROXY` integration calls as this role: it must exist in the API's account and trust `apigateway.amazonaws.com`, or the call answers `500`. A Lambda integration's role must also be allowed `lambda:InvokeFunction`, by its own policies together with the function policy, or the call answers `500`; a call to another service is checked as described below. `arn:aws:iam::*:user/*` names the caller rather than a role, and a request carries a caller only once one was authenticated: on an `AWS_IAM` method whose signature was verified the call is checked as that caller, so a Lambda integration's caller must be allowed `lambda:InvokeFunction` by its own policies together with the function policy, or the call answers `500`, and on any other method nothing stands behind the value, so the target's resource policy decides as it does for an integration with no `credentials` |

Integration responses additionally accept `contentHandling`, applied as an output conversion after response templates.

An `AWS` integration with another service calls it as a `path/` URI's query-protocol form (SQS and SNS) or an
`action/` URI's JSON request. Under IAM enforcement the call is checked as the same request made directly, as a
WebSocket route's service call is: its action, in the service's IAM namespace (`cloudwatch` for `monitoring`), on
what the request names, `iam:PassRole` on a role it passes, the tagging action on tags it creates (either of the
two a `CreateLogGroup` may take), and an action AWS needs beside the operation's own for what the request sets, such
as `secretsmanager:ReplicateSecretToRegions` for a `CreateSecret` naming `AddReplicaRegions`, each with the condition
keys a direct request gives it, such as `sns:Protocol` or `dynamodb:LeadingKeys`, a table being found in the API's
account. A `PutEvents` is checked once for each entry, with that entry's `events:source` and `events:detail-type`. A
query-protocol form is read as a direct one is, so a `CreateTopic`'s numbered `Tags.member.N` need `sns:TagResource`
and a role an `Attributes.entry.N` names needs `iam:PassRole`. An operation AWS checks by its parts, such as a
DynamoDB transaction, is checked as each part's action, and a call that has DynamoDB create a service-linked role the
account has none of yet needs `iam:CreateServiceLinkedRole` on it. A call on a DynamoDB table under a customer managed
key also needs `kms:Decrypt` on the key, which DynamoDB uses as whoever made the call: the role with `credentials`,
the caller with the caller-passthrough value, and API Gateway, by the key's policy, without them. A key KMS no longer
acts on (disabled, or pending deletion) refuses the call whatever the policies say. With
`credentials` the role's policies decide together with the target's resource policy, and so do the caller's with the
caller-passthrough value on a method whose signature was verified. The caller is asked for API Gateway's own call,
so none of the client's connection keys (its source IP, an endpoint it came through) apply and `aws:ViaAWSService` is
true, and a request naming another account's topic needs the caller's policies to allow the topic as named and the
topic of that name in the API's account, in which the integration's call runs. Without them, or with that value on a
method nobody signed, the target's resource policy decides alone, for the request's
execute-api ARN (`arn:aws:execute-api:<region>:<account>:<api-id>/<stage>/<METHOD>/<path>`, in the API's Region). A
role API Gateway cannot assume answers `500` "Internal server error", as for Lambda. A call the role or the resource
policy does not allow is answered by the service as it answers a request it does not authorize, such as SQS's
`AccessDenied` or SNS's `AuthorizationError` for a query request and `AccessDeniedException` for a JSON one, and
that answer goes through the integration responses by its status, as AWS's [SQS integration
troubleshooting](https://repost.aws/knowledge-center/api-gateway-rest-api-sqs-errors) describes the `AccessDenied`
an execution role without `sqs:SendMessage` gets. An operation the IAM tables do not read is refused the same way,
since nothing says what it acts on. Data Step Functions encrypts with a customer managed key also needs the caller's
permission on the key ([Customer managed keys under IAM
enforcement](step-functions.md#customer-managed-keys-under-iam-enforcement)), and so does a Parameter Store read
decrypting a SecureString value, which also needs the caller's `secretsmanager:GetSecretValue` on the secret a
Secrets Manager reference names ([Parameter Store](ssm.md#parameter-types)).

With IAM enforcement on, an `AWS_PROXY` or `AWS` Lambda integration with no `credentials` invokes the function only when its function policy allows `apigateway.amazonaws.com` to, for the request's execute-api ARN when the statement names a `SourceArn` (`arn:aws:execute-api:<region>:<account>:<api-id>/<stage>/<METHOD>/<path>`). `<path>` is the concrete request path such as `items/42`, not the resource path template `items/{id}`, so a grant for `.../GET/items/42` covers that call, and a greedy `{proxy+}` resource is checked against the full path it matched. `<region>` is the function's Region, taken from the function ARN in the integration URI, and the API's Region when that ARN names none; it differs from the API's for a cross-Region integration, as [Lambda's guide for API Gateway](https://docs.aws.amazon.com/lambda/latest/dg/services-apigateway.html) specifies. The Lambda authorizer `methodArn` keeps the API's Region. For an `ANY` method, `<METHOD>` is the request's verb, as in a Lambda authorizer's `methodArn`; this was not measured on AWS. A refused call is answered with `500` and `{"message": "Internal server error"}`, shaped by an `API_CONFIGURATION_ERROR` or `DEFAULT_5XX` gateway response when one is set, and the function is not invoked. A call to a function that does not exist is refused the same way; with enforcement off it is still answered with `404`. See [Function policies under IAM enforcement](lambda.md#function-policies-under-iam-enforcement). An integration with `credentials` invokes as that role instead, as the `credentials` row above describes; `${stageVariables.<name>}` in the role ARN is resolved from the stage. The role's policies, and those of a caller passed through, see the function's Region as `aws:RequestedRegion` and its tags as `aws:ResourceTag/<key>`. REST Lambda authorizers and HTTP API integrations are not checked yet; WebSocket Lambda authorizers and WebSocket Lambda and SQS integrations are, as described under [WebSocket Data-Plane](#websocket-data-plane).

### Binary Payloads

Set `binaryMediaTypes` on the RestApi to mark content types as binary, or change them with an `UpdateRestApi` `add`, `remove` or `replace` of `/binaryMediaTypes/<type>`, where the type's `/` is written `~1`. Entries are matched exactly, ignoring any charset parameter; `*/*` is the one wildcard entry, and it covers every content type. A subtype wildcard such as `image/*` is not expanded, matching AWS, which documents only `*/*` and otherwise names one exact media type at a time. A binary request body reaches an `AWS_PROXY` (Lambda) integration base64-encoded with `isBase64Encoded: true`; previously it was read as a UTF-8 string, which corrupted it. For non-proxy integrations, pair `binaryMediaTypes` with `contentHandling` as above.

### Caching

Response caching needs both switches AWS requires: `cacheClusterEnabled` on the stage and `caching/enabled` on the method (or the `*/*` wildcard) via `UpdateStage` patch operations. Each stage has its own entries, as each AWS stage has its own cache cluster. Within a stage, entries are keyed by the integration's `cacheNamespace` and the values of its `cacheKeyParameters`, and by nothing else: AWS lets separate resources share a `cacheNamespace` precisely so they can return the same cached data, so the method and request path are deliberately not part of the key. The namespace defaults to the resource id, which keeps resources that did not opt into sharing separate. Entries expire after `caching/ttlInSeconds` (default 300s), and only successful (`< 400`) responses are stored. A TTL of 0 turns that method's caching off, as on AWS. A stage saved by an older Floci with caching enabled and no TTL stored a TTL of 0, which Floci used to serve as 300: such a method stops caching until its TTL is set again with `UpdateStage` (`/<resource>/<method>/caching/ttlInSeconds`, or `/*/*/caching/ttlInSeconds`). Turning the cluster off, resizing it, or deleting the stage or its API empties the stage's entries: AWS resizes a cluster by replacing it, and "All existing cached data is deleted." `FlushStageCache` (`DELETE /restapis/{apiId}/stages/{stageName}/cache/data`) empties them too and returns `202`, whether the stage's cache cluster is on or not, as AWS does. There is no real cache cluster otherwise: `cacheClusterSize` has no effect on capacity.

### VPC Links

The five REST VPC Link operations (`CreateVpcLink`, `GetVpcLink`, `GetVpcLinks`, `UpdateVpcLink`, `DeleteVpcLink`) are emulated at `/vpclinks`. `CreateVpcLink` requires a name and at least one target ARN, answers `202`, and provisions the link as `AVAILABLE` immediately rather than transitioning through `PENDING`. Since Floci has no real VPC, a valid link routes straight to the integration URI; what is enforced is that the link exists and is available. `UpdateVpcLink` follows AWS's patch-operation table: only `replace` on `/name` and `/description` is accepted, and any other operation or path returns `BadRequestException` rather than being applied or silently ignored.


REST API VPC links also support `GetTags`, `TagResource` and `UntagResource` with the ARN
`arn:{partition}:apigateway:{region}::/vpclinks/{vpcLinkId}`. Creation tags and later updates
are shared with `GetVpcLink`; tagging does not replace the link. These are REST API (v1)
links, separate from HTTP API (v2) VPC links.

### Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a REST API
API_ID=$(aws apigateway create-rest-api \
  --name "My API" \
  --query id --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Get the root resource
ROOT_ID=$(aws apigateway get-resources \
  --rest-api-id $API_ID \
  --query 'items[?path==`/`].id' --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Create a resource
RESOURCE_ID=$(aws apigateway create-resource \
  --rest-api-id $API_ID \
  --parent-id $ROOT_ID \
  --path-part users \
  --query id --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Add a GET method
aws apigateway put-method \
  --rest-api-id $API_ID \
  --resource-id $RESOURCE_ID \
  --http-method GET \
  --authorization-type NONE \
  --endpoint-url $AWS_ENDPOINT_URL

# Add a Lambda integration
aws apigateway put-integration \
  --rest-api-id $API_ID \
  --resource-id $RESOURCE_ID \
  --http-method GET \
  --type AWS_PROXY \
  --integration-http-method POST \
  --uri "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/arn:aws:lambda:us-east-1:000000000000:function:my-function/invocations" \
  --endpoint-url $AWS_ENDPOINT_URL

# Deploy to a stage
aws apigateway create-deployment \
  --rest-api-id $API_ID \
  --stage-name dev \
  --endpoint-url $AWS_ENDPOINT_URL

# Call the deployed API
curl http://localhost:4566/restapis/$API_ID/dev/_user_request_/users
```

### Usage plan stages, throttle and quota

`CreateUsagePlan`, `GetUsagePlan`, `GetUsagePlans` and `UpdateUsagePlan` return a plan's `apiStages`,
as `[]` for a plan with none, with each stage's per-method `throttle`, and the plan's `throttle` and
`quota`. `UpdateUsagePlan` supports every patch path AWS documents for them except `/productCode`:
`/apiStages` add and remove, `/apiStages/<apiId>:<stage>/throttle` and its
`/<resourcePath>/<httpMethod>[/burstLimit|/rateLimit]` paths, `/throttle/burstLimit`,
`/throttle/rateLimit`, `/throttle`, `/quota/limit`, `/quota/offset`, `/quota/period` and `/quota`.
A whole `/apiStages/<apiId>:<stage>/throttle` value is a JSON map of method key to `burstLimit` and
`rateLimit`, read as API Gateway reads it: a fractional burst limit is truncated, numeric text is
taken, and a burst limit outside the int range, non-numeric text, another JSON type or an unknown
member is `Invalid API Stage throttle specified for usageplan`.
Usage plan product codes are not supported, so an `add`, `replace` or `remove` of `/productCode` is a
`BadRequestException`.
Values are validated with API Gateway's messages: a quota needs a `DAY`, `WEEK` or `MONTH` period and
an offset inside it, a per-method throttle needs a plan throttle, and adding a stage the plan already
lists is a `ConflictException`. `AWS::ApiGateway::UsagePlan` maps its `ApiStages`, with each stage's
`Throttle`, and its `Throttle` and `Quota` the same way, and an update replaces them.

`GetUsagePlans` with a `keyId` returns only the plans that key is added to, and an empty list for a key
in no plan or an unknown key. A blank `keyId` lists every plan, as on AWS. Every matching plan comes
back in one page.

Floci does not check that a stage's API, stage or method exists. The plan's throttle and quota are
enforced on the execute plane, see [Usage plan enforcement](#usage-plan-enforcement).

A `CreateUsagePlan` body member of the wrong JSON type is a `SerializationException` with API
Gateway's deserializer message, before anything else is validated. The message names the Java class
API Gateway read, such as `class java.lang.String can not be converted to an Integer` for
`"limit": "100"` or `class java.lang.String is not an expected Json type` for a text `rateLimit`. When
several members are wrong, the one reported is the first in member-name order, and a map's entries
are read in key order, at every level, whatever order the body has. An integer member (`limit`,
`offset`, `burstLimit`) reads any JSON number, truncated from its decimal digits and clamped to the int
range, so `1.5` and `1.99999999999999999` are stored as `1` and `3000000000` as `2147483647`. A
negative fraction such as `-0.9` is refused as negative rather than truncated to `0`, and a numeric
string such as `"100"` is refused.

A zero-byte body is a `ValidationException` (`Value null at 'createUsagePlanInput'`). A whitespace-only
body, malformed JSON, trailing content after the object, and a body that is a string, a number or
`null` are a `SerializationException` without a message, and a top-level array is `Start of list found
where not expected`. A missing or `null` `name` is a `ValidationException`, listed after an invalid quota
period in the same message (`2 validation errors detected: ...; ...`), and an empty `name` is a
`BadRequestException` `Usage Plan name must be specified`, checked before the throttle and quota.

The body shapes are vendored in `src/main/resources/aws/apigateway-request-shapes.json`, generated by
`tools/aws/regen_apigateway_shapes.py` from the botocore release pinned in `tools/aws/requirements.txt`.

### Usage reporting

`GetUsage` returns the real response envelope: a `values` map of API key id to one `[used, remaining]`
pair per day of the inclusive range, alongside `usagePlanId`, `startDate` and `endDate`. The second
element of each pair is the quota limit minus cumulative use on real API Gateway, not the quota
itself.

The operation pages over the API key entries with `limit` and `position`, defaulting to 25 keys a
page and emitting `position` only when another page exists.

Request acceptance and response page size are separate things here. Probed against real API
Gateway, every `limit` from 500 up to `Integer.MAX_VALUE` is accepted without error, so none is
rejected. That does not show the service ever returning more than 500 entries in one page, and the
documented contract caps a page at 500, so a larger `limit` is honoured as a request while the page
returned stays capped at 500.

The lower bound is a deliberate divergence: real API Gateway answers `limit=0` and `limit=-1` with
an `InternalFailure`, which is a fault rather than a contract, so a page size below one is rejected
as a `BadRequestException` instead of reproducing a 500.

`used` is the number of calls the key made through the plan's stages on that UTC day, and `remaining`
is the quota limit minus the key's use from the start of the quota period through that day. A plan
without a quota reports `[0, 0]` for every day, as AWS does. Floci lists every key attached to the
plan, while AWS lists only the keys with usage in the range.

### Usage plan enforcement

A call with a key attached to the stage's usage plan is counted against that key, per plan and UTC
day, across all stages of the plan. Counts are kept in the `apigateway-usage.json` store, so they
follow the configured storage mode. Deleting the plan or the key drops its counts, so a plan or key
recreated with the same id starts unused.

- **Quota.** Once the key's use in the current period reaches `quota.limit`, the call is refused with
  `429` `{"message":"Limit Exceeded"}` and `x-amzn-ErrorType: LimitExceededException`. A `DAY` period
  starts at UTC midnight, a `WEEK` period on Sunday and a `MONTH` period on the 1st, each shifted by
  `quota.offset` days. AWS bounds the offset to the period's length but does not document the anchor,
  so the anchor is inferred.
- **Throttle.** The plan's `throttle` is a token bucket per key that starts full at `burstLimit` and
  refills at `rateLimit` requests per second. Buckets are held in memory, so a restart or an emulator
  reset refills them. An empty bucket refuses the call with `429`
  `{"message":"Too Many Requests"}` and `x-amzn-ErrorType: TooManyRequestsException`. AWS throttles on
  a best-effort basis, so the exact moment a burst is cut off can differ. Per-method stage throttles
  and stage or account level throttles are stored but not enforced.

A refused call is not counted, and a call without a key, or with a key outside the stage's plans, is
not metered.

### Usage Plan Tags and Custom IDs

Usage plans accept arbitrary tags, and the same reserved `floci:override-id` tag used for
[custom API IDs](#custom-api-ids) pins the plan's `id`:

```bash
# Create a usage plan with a custom ID and additional tags
aws apigateway create-usage-plan \
  --name "my-plan" \
  --tags '{"floci:override-id":"my-plan-id","env":"staging"}' \
  --endpoint-url $AWS_ENDPOINT_URL

# The plan is now accessible at its custom ID
aws apigateway get-usage-plans --endpoint-url $AWS_ENDPOINT_URL
```

The override key is validated and consumed exactly as it is for `CreateRestApi`, so it never appears in
the tags a usage plan returns. The deprecated `_custom_id_` key is still honored on create for existing
setups, and `floci:override-id` wins when both are present. Every other tag is persisted and returned in
`CreateUsagePlan` and `GetUsagePlans` responses.

---

## IAM enforcement of management calls

With IAM enforcement on, a v1 or v2 management call is authorized as AWS authorizes it, read from
the generated tables like other services' requests. A route AWS authorizes by its HTTP method is
checked as `apigateway:GET`, `POST`, `PUT`, `DELETE` or `PATCH` on the resource its own path names,
`arn:aws:apigateway:<region>::<path>`, without the `/v2` of an HTTP or WebSocket API path:
`GET /restapis/abc123/stages` acts on `arn:aws:apigateway:<region>::/restapis/abc123/stages`. The
[ARN reference](https://docs.aws.amazon.com/apigateway/latest/developerguide/arn-format-reference.html)
of the developer guide gives the ARN of each such path; where it gives one with an account
(`/domainnameaccessassociations`), the account is the caller's. A path it gives no ARN for
(`/sdktypes`, `/usageplans/<id>/usage`) acts on the guide's ARN format with that path as its
resource path. A tagging route acts on `/tags/<arn>` with the ARN it tags URL-encoded, however the
request sends it. A label's own `/` stays escaped in its segment, and
`DeleteDomainNameAccessAssociation` acts on the association ARN its path carries. A route AWS
authorizes as an action of its own, a portal's, a routing rule's or
`RejectDomainNameAccessAssociation`'s, is checked as that action on the resources the Service
Reference gives it.

API Gateway's own keys on what a call carries, `apigateway:Request/<Name>`, are read from the
member the call's request names as the key, in the operations the
[Service Authorization Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_apigateway.html)
says each key is available during (v2's [page](https://docs.aws.amazon.com/service-authorization/latest/reference/list_apigatewayv2.html)
for v2's operations), where the Service Reference lists the key on the action or a resource type it
acts on:

| Key | Read from |
|-----|-----------|
| `apigateway:Request/DisableExecuteApiEndpoint` | `CreateRestApi`, and v2's `CreateApi` and `UpdateApi`: `disableExecuteApiEndpoint` |
| `apigateway:Request/ApiKeyRequired` | `PutMethod`, and v2's `CreateRoute` and `UpdateRoute`: `apiKeyRequired` |
| `apigateway:Request/StageName` | `CreateDeployment`, v1 or v2: `stageName` |
| `apigateway:Request/AuthorizerType` | v2's `CreateAuthorizer` and `UpdateAuthorizer`: `authorizerType` |
| `apigateway:Request/AuthorizerUri` | v2's `CreateAuthorizer` and `UpdateAuthorizer`: `authorizerUri` |
| `apigateway:Request/EndpointType` | v2's `CreateDomainName` and `UpdateDomainName`: each `domainNameConfigurations` entry's `endpointType` |

On an operation both APIs have, a key only one API's page names, or only one API's request
carries a member of, is read in a call of that API alone, as the call's route tells it: a v1
`CreateAuthorizer` gives `AuthorizerType` no value, even with an `authorizerType` member added to
its body.

The tables also give `DomainNameArn` and `AccessAssociationSource` on
`CreateDomainNameAccessAssociation` and `Priority` on `CreateRoutingRule`.

Not evaluated:

- A key no member of an operation's request is named as: `ApiName` (`name`),
  `AuthorizerType` in v1 (`type`), `EndpointType` in v1 (`endpointConfiguration.types`),
  `RouteAuthorizationType` (`authorizationType`), `AccessLoggingDestination` and
  `AccessLoggingFormat` (`accessLogSettings`), `MtlsTrustStoreUri` and `MtlsTrustStoreVersion`
  (`mutualTlsAuthentication`), `ConditionBasePaths`, and the portal keys. A v1 update, which
  sends its changes as patch operations, and an import or reimport, which sends them in its
  OpenAPI definition, give none of them.
- A key the Service Reference lists on no type the operation's action acts on: `RoutingMode`
  on `CreateDomainName`.
- A v2 call sent as JSON 1.1 (`X-Amz-Target: AmazonApiGatewayV2.<Operation>`), whose members
  are spelled as botocore's names (`ApiKeyRequired`), not as the REST call sends them, and
  whose API no route tells.
- `apigateway:Resource/<Name>`, which holds what the resource is before the call.

## Partitions

Edge-optimized APIs and custom domains (`EDGE`) exist only in the commercial partition: China
has CloudFront but no edge-optimized API Gateway, and GovCloud, EUSC and the ISO partitions have
no CloudFront. Floci enforces this for REST APIs and custom domains: creating either with `EDGE`,
or switching one to it with `UpdateRestApi` or `UpdateDomainName`, outside the commercial partition
is a `BadRequestException`. `REGIONAL` APIs and domains work in every partition. Invoke URLs use the partition's DNS suffix
(`<api-id>.execute-api.cn-north-1.amazonaws.com.cn`). See [AWS Partitions](../configuration/partitions.md).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APIGATEWAY_ENABLED` | `true` | Enable or disable API Gateway v1 (REST APIs) |
| `FLOCI_SERVICES_APIGATEWAYV2_ENABLED` | `true` | Enable or disable API Gateway v2 (HTTP and WebSocket APIs) |
| `FLOCI_SERVICES_APIGATEWAYV2_ENDPOINT_STRATEGY` | `floci` | Shape of the returned `ApiEndpoint`. `floci` gives `http://<apiId>.execute-api.<region>.<suffix>:<port>`, the suffix being `FLOCI_HOSTNAME` or else `localhost.floci.io` (as load balancer DNS names), scheme and port from `FLOCI_BASE_URL` (`ws://` for WebSocket APIs, `https`/`wss` with TLS), which reaches Floci; `aws` gives the AWS form `https://<apiId>.execute-api.<region>.<dns-suffix>`. Fixed when the API is created |
| `FLOCI_SERVICES_APIGATEWAY_VTL_MAX_LOOPS` | `10000` | Maximum `#foreach` iterations a VTL mapping template may execute |
| `FLOCI_SERVICES_APIGATEWAY_VTL_MAX_OUTPUT_CHARS` | `1048576` | Maximum characters a VTL mapping template may render |
| `FLOCI_SERVICES_APIGATEWAY_VTL_TIMEOUT_MILLIS` | `5000` | Maximum wall-clock time a VTL mapping template may spend evaluating |

VTL (Velocity Template Language) mapping templates render inside a reflection-restricted sandbox
(`SecureUberspector`, with `Class`, `ClassLoader`, `Runtime`, `ProcessBuilder`, `System`, `Thread`,
`java.io.File` and related classes/packages blocked) and are subject to the three limits above.
The loop cap truncates a `#foreach` at the configured iteration count and lets the template finish
rendering with whatever output it produced up to that point; it does not fail the template.
Exceeding the output-size or execution-time limit does fail the template, the same way any other
Velocity evaluation error does; neither introduces a new error shape. This applies to both API
Gateway v1 (`AWS`/Lambda mapping templates) and the AppSync resolver templates described in
[appsync.md](appsync.md).

## API Gateway v2 (HTTP and WebSocket APIs) {#v2}

### Integration descriptions

`CreateIntegration` and `UpdateIntegration` retain the optional `description`, which
is returned by create, update, get, and list operations. Omitting it or supplying null on update
preserves the stored value; setting it to an empty string clears the description.
The JSON 1.1 compatibility endpoint exposes the same field as `Description`.
Non-null descriptions must be strings. Other JSON types return `400 BadRequestException`
before the integration is created or changed.
Integrations default `ConnectionType` to `INTERNET`, and return `PassthroughBehavior` and
`ContentHandlingStrategy` on WebSocket APIs only; on HTTP APIs both are left unset.

### Stage names

`CreateStage` with a name the API already has, the `$default` stage quick create made included, returns
`409 ConflictException` with `Stage already exists` and leaves that stage as it was. Use `UpdateStage` to
change it.

### HTTP and WebSocket integration credentials

V2 management APIs retain `credentialsArn` for integrations and
`authorizerCredentialsArn` for REQUEST authorizers through create, update, get and
list. Omitting either member on update preserves its stored value. HTTP API quick
create retains integration credentials for Lambda ARN targets and ignores them for
HTTP targets. OpenAPI import and CloudFormation API `Body` map the integration
`credentials` and authorizer `authorizerCredentials` extensions to these fields.
Integration copies and authorizer restore paths retain them too.

CloudFormation accepts `CredentialsArn` on integrations and `AuthorizerCredentialsArn` on
request authorizers. Updating a credential role preserves the resource ID. Removing the
property clears the role if the stack previously set it. If a stack update fails, rollback
restores the previous integration and authorizer roles, including an absent role.

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/v2/apis/...`

Both HTTP and WebSocket protocol types are fully supported, including the WebSocket data-plane (real connection handling, message routing, and the `@connections` management API).

### HTTP API data-plane

API Gateway v2 advertises HTTP APIs through Floci's local execute-api domain:

```bash
curl http://{apiId}.execute-api.localhost.floci.io:4566/{stageName}/{path}
```

`CreateApi`, `GetApi`, `GetApis` and the CloudFormation `ApiEndpoint` attribute report an
execute-api host Floci routes, named like load balancer DNS names:
`http://{apiId}.execute-api.{region}.localhost.floci.io:4566` by default (`ws://` for WebSocket
APIs), so a client that calls the `ApiEndpoint` it was given reaches Floci. `localhost.floci.io`
resolves to the loopback address in public DNS; set `FLOCI_HOSTNAME` to a name your clients resolve
to Floci (another container's, for example) to use it as the suffix instead. Scheme and port follow
`FLOCI_BASE_URL` (`https`/`wss` with TLS). Floci's generated TLS certificate does not name the
execute-api hosts. To call the `https`/`wss` form with hostname verification, give Floci a
certificate (`FLOCI_TLS_CERT_PATH` and `FLOCI_TLS_KEY_PATH`) that covers
`*.execute-api.{region}.{suffix}`, the suffix being `FLOCI_HOSTNAME` or `localhost.floci.io`. Set
`FLOCI_SERVICES_APIGATEWAYV2_ENDPOINT_STRATEGY=aws` to report AWS's
`https://{apiId}.execute-api.{region}.amazonaws.com` instead. The endpoint is fixed when the API
is created, so an API created before this setting changed keeps the form it was created with.

When an API has a `$default` stage, callers may omit the stage segment:

```bash
curl http://{apiId}.execute-api.localhost.floci.io:4566/{path}
```

The region-bearing form a client derives from a stage's invoke URL is accepted on the
same domain, as it is on `localhost` and the configured `FLOCI_HOSTNAME`:

```bash
curl http://{apiId}.execute-api.{region}.localhost.floci.io:4566/{stageName}/{path}
```

APIs created or updated with `disableExecuteApiEndpoint` reject requests to
this default hostname with `404 Not Found`, matching AWS HTTP API behavior.

HTTP API route selection prefers an exact method-and-path key. Otherwise, a
matching non-greedy path outranks a greedy `{proxy+}` path; among comparable
templates, literal segments outrank `{parameter}` segments at the first
position where they differ. For `/pets/dog`, `GET /pets/dog` wins over
`GET /pets/{pet}`, which wins over `GET /pets/{proxy+}`. Among greedy routes,
a longer literal prefix such as `GET /pets/dogs/{proxy+}` wins over
`GET /pets/{proxy+}`. For equally specific paths, a method-specific route
wins over `ANY`; `$default` handles requests no other route matches. Route
selection determines which route's authorizer and integration handle the request.
A `HEAD` is one of the verbs a route key may name and is matched as itself, so
`HEAD /pets/dog` answers it where that route exists and `GET /pets/dog` does not;
a `HEAD` an `ANY` or `$default` route handles is forwarded as `HEAD` too.

HTTP API Lambda REQUEST authorizers resolve header, query string, context, and
stage variable sources once, in configured order. Format `2.0` carries the values
in an `identitySource` array; format `1.0` carries them as comma-separated
`identitySource` and `authorizationToken` strings. Headers are case-insensitive;
query names are case-sensitive. No configured sources produces an empty array
or string. A missing or empty configured value returns `401` without invoking
Lambda in either format. Repeated request values use each event's delivered
representation: last value in format `1.0`, comma-joined values in format `2.0`.

With `authorizerResultTtlInSeconds` above 0 and at least one identity source, what the authorizer
returned is kept for that long per stage and identity source values, a denial included, and Lambda is
not invoked for them. An IAM policy is evaluated again for each request, and a simple response holds
for every route that uses the authorizer. Add `$context.routeKey` to the identity sources to keep one
result per route. A function that fails is asked again. `ResetAuthorizersCache` drops a stage's
results, and changing the authorizer's function, sources or format leaves the old ones unused.

The authorizer event's source IP (`requestContext.http.sourceIp` in format `2.0`,
`requestContext.identity.sourceIp` in format `1.0`) and the Lambda proxy event's
`requestContext.http.sourceIp` are the address of the TCP connection to Floci, as in
`$context.identity.sourceIp`; a client's `X-Forwarded-For` header does not change them.

HTTP API `HTTP_PROXY` integrations can map values from a successful Lambda
authorizer's context into request headers, query strings, and paths. For a returned
`context` containing `tenantId`, use `$context.authorizer.tenantId` in
`requestParameters`. String, numeric, and boolean context values are rendered as
text. This works with format `1.0` policy responses and format `2.0` simple responses.

HTTP API `HTTP_PROXY` header, query string and path mappings also read `$request.body`,
`$request.body.<JSONPath>`, `$stageVariables.<name>` and the `$context` variables `accountId`,
`apiId`, `domainName`, `domainPrefix`, `extendedRequestId`, `httpMethod`, `path`, `protocol`,
`requestTime`, `requestTimeEpoch`, `routeKey` and `stage`, alongside `requestId`,
`identity.sourceIp` and the authorizer values above. A JSONPath that selects a scalar maps its text,
and one that selects an object or array maps its JSON. A missing field, an empty body or a body
that is not JSON resolves to nothing, so that header or query mapping is skipped, and the same
expression embedded in an `overwrite:path` value such as `/orders/$request.body.order.id` becomes
an empty string. Floci evaluates the whole body, where AWS reads only its first 100 KB.
An expression embedded in a path is read whole before it is resolved: a body JSONPath takes dotted
names, `[n]` indexes and `['key']` selectors, so `/orders/$request.body.items[0].id` selects the
first item's `id`, a stage variable name ends at the first character that is not a letter, digit or
underscore, and a `$request.path`, `$request.header` or `$request.querystring` name ends at the next
`.`, so `/files/$request.path.name.json` keeps its `.json` suffix. A header value mapped from any
source, including the whole `$request.body`, is rejected when it contains CR, LF, NUL or any other
control character besides tab, as is a mapped `Host`: the request never reaches the backend and the
caller receives `502` with
`{"message":"Bad Gateway: invalid request header value for <name>"}`.

HTTP API integrations store and return `responseParameters`, and an `HTTP_PROXY` integration
applies the mappings keyed by the backend's status code to its response. `overwrite:statuscode`
replaces the status, and `append:header.<name>`, `overwrite:header.<name>` and
`remove:header.<name>` edit the response headers, matching the name case-insensitively. A value is a
static string, `$response.header.<name>` (repeated values joined with commas), `$response.body`,
`$response.body.<JSONPath>`, `$stageVariables.<name>` or one of the `$context` variables above, and
every value reads the backend response as it arrived. A value that resolves to nothing skips its
mapping. So does an `overwrite:statuscode` source that resolves to anything but a status from 100 to
599, and a header value holding CR, LF, NUL or any other control character besides tab, such as a
pretty-printed `$response.body`, while the other mappings still apply. Floci
evaluates the whole body, where AWS reads only its first 100 KB, and does not resolve the braced
`${response.header.<name>}` form. The `502` Floci answers for an unreachable backend goes through
the same mappings as a backend's own `502`. Lambda (`AWS_PROXY`) integrations store
`responseParameters` without applying them.

Create, update and OpenAPI import reject `responseParameters` that is not an object, a status code
key outside 200 to 599, a mapping key other than `overwrite:statuscode` or an `append`, `overwrite`
or `remove` of `header.<name>`, a header name that is not an HTTP token, and a static
`overwrite:statuscode` value that is not a status from 100 to 599, with `400 BadRequestException`.
The headers AWS reserves from mapping, such as `Content-Length`, are not checked. `UpdateIntegration` merges by status code: a status code with mappings replaces that status
code's mappings, an empty map such as `{"500": {}}` removes it, and a status code the update leaves
out is kept. CloudFormation carries `ResponseParameters` from an `AWS::ApiGatewayV2::Integration`,
each status code's `Destination` and `Source` pairs becoming its mappings, and from the
`x-amazon-apigateway-integration` extension of an `AWS::ApiGatewayV2::Api` `Body`.

HTTP API `AWS_PROXY` integrations accept every `integrationSubtype` AWS defines:
`EventBridge-PutEvents`, `SQS-SendMessage`, `SQS-ReceiveMessage`, `SQS-DeleteMessage`,
`SQS-PurgeQueue`, `AppConfig-GetConfiguration`, `Kinesis-PutRecord`,
`StepFunctions-StartExecution`, `StepFunctions-StartSyncExecution` and
`StepFunctions-StopExecution`. `requestParameters` name the action's inputs, and create, update
and OpenAPI import and reimport check them against that subtype's required and optional
parameters from the AWS reference. They reject a required parameter that is missing, null or
empty, any other parameter name, a JSON parameter such as `MessageAttributes` that is neither a
JSON object nor a whole expression, a name that is not a subtype, a subtype on a non-`AWS_PROXY`
integration or a WebSocket API, and a `payloadFormatVersion` other than `1.0`. `1.0` is the default
when a subtype is set, including on an update that adds a subtype to an integration that had none.
A number or boolean parameter value is stored as its text, and an object or array value is
rejected. `UpdateIntegration` merges `requestParameters` into the stored ones for every HTTP API
integration, as AWS does: a key it names is added or replaced, a key whose value is an empty string
is removed, and a key it leaves out is kept. The subtype check runs on the merged parameters, so an
update that sets only `DelaySeconds` keeps `QueueUrl` and `MessageBody`, and one that sets `QueueUrl`
to an empty string is rejected. Import and reimport check every integration in the document before changing anything,
so a rejected reimport leaves the API as it was. CloudFormation carries `IntegrationSubtype` and
`RequestParameters` from an `AWS::ApiGatewayV2::Integration` and from the
`x-amazon-apigateway-integration` extension of an `AWS::ApiGatewayV2::Api` `Body`. OpenAPI import
and a CloudFormation `Body` read a `requestParameters` value the same way: a number or boolean as
its text, and an object or array as its JSON text, so an object `MessageAttributes` is accepted and
an array one is rejected as not a JSON object. A CloudFormation
update that drops `IntegrationSubtype` removes it from the integration, and a failed update that
added one rolls back to an integration without it.

Only `SQS-SendMessage` is invoked: each request is sent to an SQS queue instead of a Lambda
function. A request that reaches any other subtype answers `500` with
`{"message":"Internal Server Error"}`. For `SQS-SendMessage`, `QueueUrl` and `MessageBody` are
required, and `DelaySeconds`, `MessageAttributes`, `MessageDeduplicationId`, `MessageGroupId`,
`MessageSystemAttributes` and `Region` are optional. A value is a static string, a whole
expression, or text with expressions embedded as `${request.header.Authorization}`. The
expressions are `$request.body`, `$request.body.<JSONPath>`, `$request.header.<name>`,
`$request.querystring.<name>`, `$request.path.<name>`, `$stageVariables.<name>`, and these
`$context` variables: `accountId`, `apiId`, `domainName`, `domainPrefix`, `extendedRequestId`,
`httpMethod`, `path`, `protocol`, `requestTime`, `requestTimeEpoch`, `routeKey`, `stage`,
`requestId`, `identity.sourceIp`, `authorizer.<key>` and `authorizer.claims.<claim>`. `requestId`
and `domainName` are the values the rest of the gateway reports for the request,
`extendedRequestId` is the same value as `requestId`, as AWS documents for HTTP APIs and as
`HTTP_PROXY` mappings also resolve it (an `HTTP_PROXY` response returns that id as `x-amzn-RequestId`,
in place of any the backend sent, and a valid UUID sent in `x-amzn-RequestId` replaces it), and `path` starts with the stage name, as in `/test/send`, except on the `$default` stage. An expression
with any other source is rejected with `400 BadRequestException` on create, update and import,
including one embedded as `${...}` or inside a JSON parameter's string values. A `$` inside static
text without braces, as in `price $5`, stays literal. A `$context` variable outside the list
resolves to nothing, or to an empty string where it is embedded. `MessageAttributes`
and `MessageSystemAttributes` are JSON object templates: expressions are resolved only inside
their string values, so a header holding quotes or braces stays one string value and cannot add
attributes. This differs from AWS, which substitutes the raw text into the template before
parsing it: a value that is meant to add JSON structure becomes one string here. A JSON parameter
that is a whole expression and resolves to anything but a JSON object answers `400` with
`InvalidParameterValue`. `Region` selects the queue's region; when it is absent or resolves to an
empty string, the API's region is used. `QueueUrl` is sent as resolved, so a mapped value can
name any queue in the emulator. A sent message answers `200` with
`{"SendMessageResponse":{"ResponseMetadata":{"RequestId":...},"SendMessageResult":{...}}}`; a
required parameter that resolves to nothing, such as an empty body for `$request.body`, answers
`400` with `{"Error":{"Code":"MissingParameter",...}}` (a value of only whitespace is sent as it is,
since SQS accepts it), and an SQS error is relayed in the same
shape with its status. `credentialsArn` is stored but not enforced, as for every other HTTP API integration.

A Lambda proxy integration's response is read as AWS reads it (measured): a function that raises, a
format 1.0 result that is not an object with a `statusCode`, and a `statusCode` that is not a whole
number from 100 to 599 (text that spells one, such as `"201"`, is taken) are answered `500` with
`{"message":"Internal Server Error"}`, and so are a `body` that is an object or a list, an
`isBase64Encoded` that Go's `strconv.ParseBool` would not read (`"True"`, `"t"` and `1` are true,
`"yes"` and `2` are not read), and a `body` said to be base64 that does not decode. A number or a
boolean `body` is its text. Format 2.0 takes a result without a `statusCode` as a `200` whose body
is the result itself.

A result that carries a `statusCode` and a `body` and no `Content-Type` header of its own is
answered `text/plain; charset=utf-8`, in both payload formats (measured). A REST (v1) API keeps
answering `application/json`.

An API with a `corsConfiguration` applies it as AWS does (measured). It ignores the CORS headers an
integration returns, and sets its own on whatever answers a route: the integration, or API Gateway
itself refusing the request (a JWT or Lambda authorizer's `401` or `403`, an unsigned call to an
`AWS_IAM` route's `403`) or failing it (a function that is gone, or that API Gateway may not invoke,
answers `500` `Internal Server Error`; one Lambda throttles, `503` `Service Unavailable`). An
`OPTIONS` request no route matches is answered `204`, preflight or not. A request whose `Origin` is
allowed gets `Access-Control-Allow-Origin`, and `Access-Control-Allow-Credentials` and
`Access-Control-Expose-Headers` when configured, whatever its method. A preflight (an `OPTIONS`
request with `Origin` and `Access-Control-Request-Method`) gets the origin, credentials,
`Access-Control-Allow-Methods`, `Access-Control-Allow-Headers` and `Access-Control-Max-Age` instead,
and only when the method and every header it asks for are allowed; otherwise no CORS header at all.
A preflight a route matches (an `OPTIONS` or `ANY` route, or `$default`) goes through that route, so
its authorizer and its integration answer it; one no route matches is answered `204` by API Gateway.
A preflight that gets them always carries `Access-Control-Allow-Headers`, empty when none are
configured, and `Vary: origin` unless `allowOrigins` is a single exact origin or `*`; no other
response gets a `Vary`. Lists are joined with a bare comma. A path no route matches, or a route
without a target, answers `404` with none of them. An API without a configuration leaves CORS to its
integrations.

Routes carrying `authorizationType: AWS_IAM`: including those an OpenAPI import resolves from an
`awsSigv4` security scheme: require a signed caller; see
[IAM Authorization](#iam-authorization).

Lambda authorizer policies are evaluated the same way for REST APIs, HTTP APIs (payload
formats 1.0 and 2.0) and WebSocket `$connect` routes, against the request's execute-api ARN.
An invocation requires a matching `execute-api:Invoke` Allow; a matching Deny takes
precedence regardless of statement order. The action is the one the developer guide's
authorizer output pages check a policy for (its statement's verb, `invoke`, in the guide's
action format), which Floci reads from its generated IAM tables. Statements may be an object or an array,
and actions and resources may be strings or arrays with wildcards. No matching Allow
returns 403; a malformed policy returns 500. HTTP API simple responses continue to
use `isAuthorized` instead of an IAM policy.

Conditions can test the keys the request's connection gives every IAM check, `aws:SourceIp`
(IPv4 and IPv6 CIDR ranges), `aws:SecureTransport`, and `aws:UserAgent` and `aws:referer` from
the headers that carry them, as well as `aws:CurrentTime` and `aws:EpochTime`. The source IP is
the connection's transport address, so a caller-supplied `X-Forwarded-For` header does not
override it. An empty `Condition`
object places no condition on its statement, as in IAM.

### HTTP API private integrations

An `HTTP_PROXY` integration with `connectionType: VPC_LINK` reaches a private backend through a v2
VPC link. Floci has no real VPC, so the link only has to exist and be `AVAILABLE`. An unknown link
answers `502` with `Invalid VPC link identifier specified: <id>`, a link that is not `AVAILABLE`
answers `502`, and a missing `connectionId` answers `500`, the same as a REST (v1) VPC link
integration.

API Gateway includes the stage in the path it sends to the backend, so a request to the `prod`
stage arrives as `/prod/<route-path>`. The `$default` stage has no stage segment, so its requests
arrive as `/<route-path>`.

The `integrationUri` names the backend:

- An ALB or NLB listener ARN forwards through that listener.
- An AWS Cloud Map service ARN (`arn:aws:servicediscovery:<region>:<account>:service/srv-...`)
  forwards to one registered instance of the service. The instance must have the
  `AWS_INSTANCE_IPV4` and `AWS_INSTANCE_PORT` attributes, which ECS service discovery sets for each
  task. Floci picks one at random for each request, because `DiscoverInstances` returns a randomized
  list and API Gateway distributes requests across it. A service with a health check (`HealthCheckConfig`
  or `HealthCheckCustomConfig`) offers only `HEALTHY` instances. A service without one offers all
  instances. A query string on the ARN, such as `?stage=prod`, keeps only the instances that have
  those attribute values. A service with no usable instance answers `503` with
  `{"message":"Service Unavailable"}`, and a Cloud Map service that does not exist answers `502`.

The request path is forwarded as received. The stage name is not added to it, and `tlsConfig` is not
applied: the call to a Cloud Map instance uses plain HTTP.

`$context.identity.sourceIp` is the address of the TCP connection to Floci, whatever `X-Forwarded-For`
the client sent. An HTTP API `HTTP_PROXY` backend receives a `Forwarded` header holding the client's
`X-Forwarded-For` entries and the client address, for example
`Forwarded: for=198.51.100.7,for=192.0.2.43;by=10.0.0.1;host=api.example.test;proto=https`, and an
`X-Forwarded-For` naming only the address Floci accepted the request on. A client's own `Forwarded`
header is replaced. `$request.header.X-Forwarded-For` mappings still see the client's value. The
[API Gateway important notes](https://docs.aws.amazon.com/apigateway/latest/developerguide/api-gateway-known-issues.html)
say HTTP APIs translate `X-Forwarded-*` into `Forwarded` and append the egress IP, Host and protocol.
They do not give the syntax or the `X-Forwarded-For` value, which follow third-party descriptions of
observed behavior. Floci translates only `X-Forwarded-For`: `X-Forwarded-Host`, `X-Forwarded-Proto` and
`X-Forwarded-Port` reach the backend as the client sent them.
An ALB HTTP or HTTPS listener integration goes through the listener, which adds its own hop. An NLB TCP
listener relays the request unchanged and does not add a hop.

### Supported Operations

| Category | Operations |
|---|---|
| **APIs** | CreateApi, GetApi, GetApis, UpdateApi, DeleteApi, DeleteCorsConfiguration, ImportApi, ReimportApi |
| **Routes** | CreateRoute, GetRoute, GetRoutes, UpdateRoute, DeleteRoute, DeleteRouteRequestParameter |
| **Route Responses** | CreateRouteResponse, GetRouteResponse, GetRouteResponses, UpdateRouteResponse, DeleteRouteResponse |
| **Integrations** | CreateIntegration, GetIntegration, GetIntegrations, UpdateIntegration, DeleteIntegration |
| **Integration Responses** | CreateIntegrationResponse, GetIntegrationResponse, GetIntegrationResponses, UpdateIntegrationResponse, DeleteIntegrationResponse |
| **Authorizers** | CreateAuthorizer, GetAuthorizer, GetAuthorizers, UpdateAuthorizer, DeleteAuthorizer |
| **Stages** | CreateStage, GetStage, GetStages, UpdateStage, DeleteStage, DeleteAccessLogSettings, DeleteRouteSettings, ResetAuthorizersCache |
| **Deployments** | CreateDeployment, GetDeployment, GetDeployments, UpdateDeployment, DeleteDeployment |
| **Models** | CreateModel, GetModel, GetModels, GetModelTemplate, UpdateModel, DeleteModel |
| **Domain Names** | CreateDomainName, GetDomainName, GetDomainNames, UpdateDomainName, DeleteDomainName |
| **API Mappings** | CreateApiMapping, GetApiMapping, GetApiMappings, UpdateApiMapping, DeleteApiMapping |
| **VPC Links** | CreateVpcLink, GetVpcLink, GetVpcLinks, UpdateVpcLink, DeleteVpcLink |
| **Tags** | TagResource, UntagResource, GetTags |

`TagResource`, `UntagResource` and `GetTags` accept API, stage and VPC link ARNs
(`arn:<partition>:apigateway:<region>::/vpclinks/<vpcLinkId>`). `UpdateVpcLink` changes only the
name, as in the API model.

A route keeps the `requestParameters` it declares, and `UpdateRoute` adds to them or changes them;
`DeleteRouteRequestParameter` removes one. Floci does not refuse a request that lacks a required one.
A stage without access log settings answers `DeleteAccessLogSettings` with `204`, as on AWS.

`GetApis` pages with `MaxResults` and `NextToken`: a page holds at most `MaxResults` APIs and
carries a `NextToken` unless it is the last. Without `MaxResults` every API comes back on one page.
A `MaxResults` below 1 or an unreadable `NextToken` is refused with `BadRequestException`.

### Custom Domain Names and API Mappings

A custom domain created through either API is one record, routed by its `Host` header as
described under [Custom Domain Names](#custom-domain-names); an API mapping sends the request to
the mapped stage of an HTTP, WebSocket or REST API. A REST API can be mapped under a key with
several levels, such as `orders/v1`, which only the v2 API creates.

`CreateDomainName` takes one domain name configuration. `UpdateDomainName` can replace it or
change just the routing mode. Both refuse mutual TLS, ownership verification certificates and
an IP address type other than `ipv4`. As on AWS, a v2
domain is regional: the `EDGE` endpoint type is refused, and any other one, `PRIVATE` included,
gives a `REGIONAL` domain, whose certificate the v1 API reports as
`regionalCertificateArn`. The v2 API does not manage an edge-optimized domain, an HTTP API or a key
with several levels needs a domain on the `TLS_1_2` security policy (so such a domain cannot leave
it), and a WebSocket API cannot share a domain with an HTTP or REST API.

A mapping key holds letters, digits and `$-_.+!*'(),`, with `/` between its levels, at most 300
characters; it does not start or end with `/` or hold `//`. No key, an empty one, or on a create one
of whitespace only, is the root mapping. `UpdateApiMapping` changes only what it names, and a
mapping keeps its `apiMappingId` when its key changes. The keys and their messages were measured
against API Gateway.

Templates can create domains and mappings with `AWS::ApiGatewayV2::DomainName` and
`AWS::ApiGatewayV2::ApiMapping`; see [CloudFormation](cloudformation.md).

### WebSocket Data-Plane {#websocket-data-plane}

Floci supports real WebSocket connections for API Gateway v2 WebSocket APIs. Clients connect via:

```
ws://localhost:4566/ws/{apiId}/{stageName}
```

#### Supported Features

| Feature | Status |
|---------|--------|
| `$connect` route with Lambda integration | ✅ |
| `$disconnect` route with Lambda integration | ✅ |
| `$default` route (fallback) | ✅ |
| Custom routes via `routeSelectionExpression` | ✅ |
| Route response selection expression | ✅ |
| Lambda REQUEST authorizer on `$connect` | ✅ |
| IAM authorization (`AWS_IAM`) on `$connect` | ✅ |
| Identity source validation (header/querystring) | ✅ |
| `@connections` POST (send message to client) | ✅ |
| `@connections` GET (get connection info) | ✅ |
| `@connections` DELETE (disconnect client) | ✅ |
| IAM authorization (`execute-api:ManageConnections`) on `@connections` | ✅ |
| Stage variable substitution in integration URIs | ✅ |
| AWS_PROXY integration (Lambda) | ✅ |
| AWS integration (Lambda with VTL templates) | ✅ |
| AWS integration (AWS service, such as `sns:action/Publish` or `sqs:path`, with VTL templates) | ✅ |
| Integration `requestParameters` (headers and query string, on AWS service, `HTTP` and `HTTP_PROXY` integrations) | ✅ |
| HTTP_PROXY integration | ✅ |
| HTTP integration (with VTL templates) | ✅ |
| MOCK integration | ✅ |
| GoneException (410) for disconnected connections | ✅ |
| Binary frame support (`isBase64Encoded: true`) | ✅ |
| `$connect` response headers propagation | ✅ |
| 128 KB payload size limit enforcement | ✅ |
| 10-minute idle timeout | ✅ |
| 2-hour max connection duration | ✅ |

#### @connections Management API

The `@connections` API allows server-side code (e.g., Lambda functions) to send messages to connected clients, retrieve connection metadata, or disconnect clients:

```
POST   /execute-api/{apiId}/{stageName}/@connections/{connectionId}  — Send message
GET    /execute-api/{apiId}/{stageName}/@connections/{connectionId}  — Get connection info
DELETE /execute-api/{apiId}/{stageName}/@connections/{connectionId}  — Disconnect client
```

A connection is managed through the API and stage it connected to: a connection of another API or
stage is answered `410` `GoneException`, as an unknown one is. With IAM enforcement on, a call is
checked for `execute-api:ManageConnections`; see
[WebSocket APIs under IAM authorization](#websocket-apis-under-iam-authorization).

#### Behavior Notes

- **Connection URL**: Floci accepts the AWS-style execute-api host as well as the path form. All of these reach the same WebSocket API:
  - `ws://{apiId}.execute-api.{region}.localhost:4566/{stage}` — region-bearing, mirroring AWS's `wss://{api-id}.execute-api.{region}.amazonaws.com/{stage}`
  - `ws://{apiId}.execute-api.localhost.floci.io:4566/{stage}` — Floci's built-in execute-api domain (regionless; the region is resolved by an apiId lookup)
  - `ws://localhost:4566/ws/{apiId}/{stage}` — the explicit path form
  - `ws://{domain}:4566/{apiMappingKey}`: an API Gateway custom domain (`create-domain-name`) whose API mapping
    (`create-api-mapping`) names the WebSocket API's stage, by the domain's name or its regional hostname
    (`{domain}.regional.local`), as AWS serves `wss://{domain}/{apiMappingKey}`. Events of a connection made this
    way give the domain's name as `requestContext.domainName`, as AWS gives it. An upgrade to a path no mapping of a WebSocket
    domain covers is refused with `403 {"message":"Forbidden"}`, as AWS refuses it. The mapping is found in the domain owner's
    account, but a WebSocket API is served from the default account however it is reached, so an upgrade through a
    domain another account owns is refused with `403` unless the default account has that API.

  The `@connections` management API is likewise reachable on the execute-api host (`http://{apiId}.execute-api.{region}.localhost:4566/{stage}/@connections/{connectionId}`).
- **Mapping templates**: in a request template of an `AWS` or `HTTP` integration, `$input` is the message as the client sent it (base64 for a binary frame, empty on `$connect` and `$disconnect`). In a response template it is the integration's reply. In both, `$context` holds the route's request context: `connectionId`, `routeKey`, `eventType`, `apiId`, `stage`, `requestId` and `extendedRequestId` (one id, as AWS gives both), `messageId` (a new one for each message, on a message route only), `connectedAt`, `requestTime`, `requestTimeEpoch`, `domainName`, `identity.sourceIp` and `identity.userAgent`. `$context.authorizer` holds what the `$connect` authorizer returned, on every route of the connection.
- **Source address**: `$context.identity.sourceIp`, an event's `requestContext.identity.sourceIp`, the `identity.sourceIp` that `GetConnection` (`GET @connections/{connectionId}`) returns and the `aws:SourceIp` a Lambda authorizer's policy is evaluated with are the address of the connection the upgrade arrived on. With [TLS](../configuration/tls.md) on, it is the client Floci's TLS proxy accepted, not the proxy's own loopback connection. The handler reads no forwarding header itself, so a client's `X-Forwarded-For` doesn't change it; only behind a proxy that Quarkus's own proxy settings trust (Floci configures none) does Quarkus give the connection the address that proxy forwards, and the client Floci's TLS proxy accepted still comes first.
- **Lambda authorizers**: a `$connect` route with `authorizationType` `CUSTOM` and an `authorizerId` naming a `REQUEST` authorizer invokes that authorizer's Lambda function, and the connection proceeds only when the policy it returns allows. What it returns, its `principalId` and its `context` with each value as a string (`5` reads `"5"`), is kept for the connection, as AWS keeps it: every event of the connection gives it as `requestContext.authorizer`, and the `$connect` event adds `integrationLatency`, the function's time in milliseconds. With IAM enforcement on, that invoke is checked as an integration is, as the `credentials` row above describes: without `authorizerCredentialsArn` the function policy alone decides, so it has to allow `apigateway.amazonaws.com` to call `lambda:InvokeFunction`; with one the call is made as that role, which has to exist in the API's account, trust `apigateway.amazonaws.com` and be allowed the invocation, whatever the function policy grants. `arn:aws:iam::*:user/*`, the caller's identity, names no role an authorizer can call as, since the caller of `$connect` has none yet, so an authorizer with it is decided by the function policy alone. Either way a statement naming an `aws:SourceArn` is matched against the authorizer's own ARN (`arn:aws:execute-api:<region>:<account>:<api-id>/authorizers/<authorizer-id>`), which is the ARN the guide has callers grant a Lambda authorizer, and not the `$connect` ARN the event reports as its `methodArn`; the policy the authorizer returns is still evaluated against that `$connect` ARN. `<region>` is the function's Region when the authorizer URI names one, and the API's otherwise. A refused invoke fails the authorizer, which answers `500` and refuses the upgrade, and the function is not invoked. See [Function policies under IAM enforcement](lambda.md#function-policies-under-iam-enforcement).
- **Lambda integrations**: an `AWS_PROXY` or `AWS` route whose URI names a Lambda function invokes it, with `${stageVariables.<name>}` resolved in the URI. With IAM enforcement on, an integration without `credentialsArn` needs the function policy to allow `apigateway.amazonaws.com` to call `lambda:InvokeFunction`, with the route's execute-api ARN (`arn:aws:execute-api:<region>:<account>:<api-id>/<stage>/<route-key>`, where `<route-key>` is `$connect`, `$disconnect` or the matched route key) as `aws:SourceArn` when the statement names one. `<region>` is the function's Region when the URI's function ARN names one, and the API's otherwise. One with `credentialsArn` invokes as that role, which must exist in the API's account, trust `apigateway.amazonaws.com` and be allowed `lambda:InvokeFunction` by its own policies together with the function policy; `${stageVariables.<name>}` in the role ARN is resolved from the stage, and the role's policies see that Region as `aws:RequestedRegion` and the function's tags as `aws:ResourceTag/<key>`. `arn:aws:iam::*:user/*`, the caller's identity, names no role an integration can call as, since no AWS principal signs a WebSocket frame, so an integration with it is decided by the function policy alone. A refused call fails the route, which answers `Internal server error`, and a refusal on `$connect` refuses the upgrade; either way the function is not invoked. See [Function policies under IAM enforcement](lambda.md#function-policies-under-iam-enforcement).
- **AWS service integrations**: an `AWS` integration whose URI names another service calls it with its rendered request template, as a REST API's AWS integration does, in the URI's Region.
  - A `path/` URI carries no action, so the template renders a form-encoded query request, such as `Action=SendMessage&MessageBody=$util.urlEncode($input.body)`. It is supported for SQS and SNS. For SQS, `arn:aws:apigateway:<region>:sqs:path/<account>/<queue>` selects the queue by the URI's Region and account, unless the template sets `QueueUrl`.
  - An `action/` URI, such as `arn:aws:apigateway:<region>:sns:action/Publish`, names the action. SNS and SQS get a query request when the mapped `Content-Type` is `application/x-www-form-urlencoded` or `integration.request.querystring.*` mappings name the request's parameters, as `integration.request.querystring.TopicArn` and `integration.request.querystring.Message` do for `Publish`; a parameter the form body sets wins over the query string's, except `Action`: the URI's action is the one called. Otherwise, and for every other service a REST API's AWS integration reaches (DynamoDB, Step Functions, EventBridge, Kinesis and the rest), the template renders the action's JSON request.
  - With no request template, the client's message is the request body, as AWS passes a body through: the action's JSON request, or a form for a query request.
  - The response template's `$input` is the service's reply: XML for a query request, JSON otherwise.
  - A call that fails, such as one IAM refuses, fails the route: a message route answers `Internal server error` and `$connect` refuses the upgrade. The failure is logged once, with the route and the connection.
  - A service's answer of `400` or more is logged and goes through the response template its status selects, as an `HTTP` integration's does, so a two-way route can shape the error; on `$connect` it refuses the upgrade.
  - With IAM enforcement on, an integration without `credentialsArn` needs the target's resource policy, such as a queue or topic policy, to allow `apigateway.amazonaws.com`, with the route's execute-api ARN as `aws:SourceArn`. One with `credentialsArn` calls as that role, which must exist in the API's account, trust `apigateway.amazonaws.com` and be allowed the action by its own policies together with the resource policy, and which a DynamoDB import, export or bulk put items operation it starts has as its caller for what it reads and writes in Amazon S3; `${stageVariables.<name>}` in the role ARN is resolved from the stage, and the role's policies see the service's Region as `aws:RequestedRegion`. Either way, the checks are the ones the same request made directly needs, in the service's IAM namespace (`cloudwatch` for the `monitoring` endpoint): the action on the resources it acts on, such as the topic `TopicArn` names for `Publish` or the queue `QueueName` names for `GetQueueUrl`, `iam:PassRole` on a role it passes, such as a `PutTargets` target's `RoleArn`, the tagging action for tags a create carries, such as `sns:TagResource` for `CreateTopic` (either `logs:TagResource` or `logs:TagLogGroup` will do for a `CreateLogGroup`), and each action AWS needs beside the operation's own for what the request sets, such as `secretsmanager:ReplicateSecretToRegions` for a `CreateSecret` naming `AddReplicaRegions`. Each is evaluated with the condition keys the request and its resource give a direct request, such as a subscription's `sns:Protocol`, an item's `dynamodb:LeadingKeys` and the topic's tags as `aws:ResourceTag/<key>`, and a `PutEvents` is checked once for each entry, with that entry's `events:source`. An operation AWS checks by its parts is checked as each part's action, as a direct request is: each item of a DynamoDB `TransactWriteItems` or `TransactGetItems` as the action of its kind on its own table, with that item's keys such as `dynamodb:LeadingKeys`, each PartiQL statement as the action of its verb, and a KMS `ReEncrypt` as `kms:ReEncryptFrom` on its source key and `kms:ReEncryptTo` on its destination key. One the IAM tables do not read is refused. A refused call fails the route with `Internal server error`. A query request is read from its form as a direct one is, its numbered list members (`Tags.member.N.Key`) and map entries (`Attributes.entry.N.key`) among them. `arn:aws:iam::*:user/*`, the caller's identity, names no role an integration can call as, since no AWS principal signs a WebSocket frame, so an integration with it is decided by the resource policy alone.
- **Request parameters**: AWS service, `HTTP` and `HTTP_PROXY` integrations apply their `requestParameters` the REST API way, as AWS does. `integration.request.header.<name>` sets a request header and `integration.request.querystring.<name>` a query string parameter, from a static `'value'`, `context.<name>` (the route's request context, as `$context` reads it, on `$connect` and `$disconnect` too), `stageVariables.<name>`, `route.request.header.<name>` (matched regardless of case) or `route.request.querystring.<name>` (the handshake's, so on `$connect` only), or `route.request.body.<JSONPath>` (the message). Any other source, and one that resolves to nothing, leaves the parameter unset (and on `HTTP_PROXY`, a `context.*` header mapping that resolves to nothing strips any client-supplied header of the same name). An `HTTP_PROXY` integration sends an empty body on `$connect` and `$disconnect`, the raw WebSocket message payload on message routes, forwards upgrade query parameters and non-hop-by-hop headers on `$connect`, and propagates backend `4xx`/`5xx` rejection status codes and `2xx` upgrade response headers. An `HTTP` integration sends its request template's output as the body, and forwards nothing from the handshake. A Lambda `AWS` or `AWS_PROXY` integration stores `requestParameters` without applying them.
- **Route responses**: a message route sends its integration's reply back to the client when it has a route response, such as the `$default` one Terraform's `aws_apigatewayv2_route_response` adds, with or without a `routeResponseSelectionExpression`, as AWS does. A route with neither is one-way. A route with only the expression is answered too, where AWS sends nothing until the route has a route response.
- **Idle timeout**: 10 minutes (matching AWS default). Not configurable per-API.
- **Max connection duration**: 2 hours (matching AWS). Connections are closed automatically.
- **Payload size limit**: 128 KB per frame (matching AWS). Oversized messages receive an error frame.

### Not Implemented

- `ExportApi`

### Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create an HTTP API
API_ID=$(aws apigatewayv2 create-api \
  --name "My HTTP API" \
  --protocol-type HTTP \
  --query ApiId --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Create a Lambda integration
INTEGRATION_ID=$(aws apigatewayv2 create-integration \
  --api-id $API_ID \
  --integration-type AWS_PROXY \
  --integration-uri "arn:aws:lambda:us-east-1:000000000000:function:my-function" \
  --payload-format-version 2.0 \
  --query IntegrationId --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Create a route
aws apigatewayv2 create-route \
  --api-id $API_ID \
  --route-key "GET /users" \
  --target "integrations/$INTEGRATION_ID" \
  --endpoint-url $AWS_ENDPOINT_URL

# Deploy
aws apigatewayv2 create-stage \
  --api-id $API_ID \
  --stage-name dev \
  --auto-deploy \
  --endpoint-url $AWS_ENDPOINT_URL
```

#### WebSocket API

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a WebSocket API
WS_API_ID=$(aws apigatewayv2 create-api \
  --name "My WebSocket API" \
  --protocol-type WEBSOCKET \
  --route-selection-expression '$request.body.action' \
  --query ApiId --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Create a Lambda integration
WS_INTEGRATION_ID=$(aws apigatewayv2 create-integration \
  --api-id $WS_API_ID \
  --integration-type AWS_PROXY \
  --integration-uri "arn:aws:lambda:us-east-1:000000000000:function:my-ws-handler" \
  --query IntegrationId --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Create $connect, $disconnect, and $default routes
aws apigatewayv2 create-route \
  --api-id $WS_API_ID \
  --route-key '$connect' \
  --target "integrations/$WS_INTEGRATION_ID" \
  --endpoint-url $AWS_ENDPOINT_URL

aws apigatewayv2 create-route \
  --api-id $WS_API_ID \
  --route-key '$disconnect' \
  --target "integrations/$WS_INTEGRATION_ID" \
  --endpoint-url $AWS_ENDPOINT_URL

aws apigatewayv2 create-route \
  --api-id $WS_API_ID \
  --route-key '$default' \
  --route-response-selection-expression '$default' \
  --target "integrations/$WS_INTEGRATION_ID" \
  --endpoint-url $AWS_ENDPOINT_URL

# Deploy
aws apigatewayv2 create-stage \
  --api-id $WS_API_ID \
  --stage-name prod \
  --endpoint-url $AWS_ENDPOINT_URL

# Connect via WebSocket (using wscat or any WebSocket client)
# wscat -c ws://localhost:4566/ws/$WS_API_ID/prod

# Send a message to a connected client via @connections API
# curl -X POST http://localhost:4566/execute-api/$WS_API_ID/prod/@connections/$CONNECTION_ID \
#   -d "Hello from server"

# Get connection info
# curl http://localhost:4566/execute-api/$WS_API_ID/prod/@connections/$CONNECTION_ID

# Disconnect a client
# curl -X DELETE http://localhost:4566/execute-api/$WS_API_ID/prod/@connections/$CONNECTION_ID
```
