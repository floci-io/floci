# AWS IoT Core

Floci's IoT service emulates the AWS IoT Core control plane, IoT Data shadow APIs, and MQTT data-plane behavior used by local device and SDK tests.

## MVP 1 Coverage

Status: complete for the local emulator slice.

Supported MVP 1 behavior:

- Thing CRUD with idempotent identical `CreateThing`, duplicate-conflict semantics, `UpdateThing.expectedVersion`, and list pagination. `UpdateThing` honours `attributePayload.merge` (an empty value removes an attribute), `thingTypeName` and `removeThingType`, and `DeleteThing` honours `expectedVersion`.
- Certificate basics: `CreateKeysAndCertificate`, `CreateCertificateFromCsr`, `DescribeCertificate`, `ListCertificates`, `UpdateCertificate`, and `DeleteCertificate` with active/attached delete constraints. `CreateKeysAndCertificate` returns a real X.509 client certificate issued by Floci's local CA (`GET /_floci/ca.pem`) with a fresh RSA 2048 key pair, valid until 2049-12-31T23:59:59Z as on AWS, and `certificateId` is the SHA-256 of the certificate's DER encoding as on AWS. `DescribeCertificate` reports `validity` and `certificateMode`. `CreateCertificateFromCsr` signs the request's public key (RSA of at least 2048 bits, or EC on P-256, P-384 or P-521) with the same CA and, as on AWS, returns no private key. `RegisterCertificateWithoutCA` registers a certificate from any issuer, as on AWS: no CA is checked, the status defaults to `INACTIVE`, `DescribeCertificate` reports `certificateMode` `SNI_ONLY`, a certificate already registered is `ResourceAlreadyExistsException`, and a PEM that does not parse is `CertificateValidationException`.
- Policy basics: `CreatePolicy`, `GetPolicy`, `ListPolicies`, `DeletePolicy`, policy version lifecycle, `AttachPolicy`, `DetachPolicy`, `ListAttachedPolicies`, and `ListTargetsForPolicy`.
- Thing principal basics: `AttachThingPrincipal`, `DetachThingPrincipal`, `ListThingPrincipals`, `ListPrincipalThings`, and the paginated `ListThingPrincipalsV2` and `ListPrincipalThingsV2`. Exclusive attachment is not modelled, so the V2 lists report every attachment as `NON_EXCLUSIVE_THING`, and a `thingPrincipalType` filter of `EXCLUSIVE_THING` returns none.
- Tags for things, certificates, policies, and topic rules.
- IoT Data retained messages: retained `Publish`, `GetRetainedMessage`, and paginated `ListRetainedMessages`. Both read actions report `lastModifiedTime` as integer epoch milliseconds, as required by the IoT Data API.
- Shadow null-delete and version-conflict behavior for HTTP and shared service paths.
- Topic rule duplicate/delete/replace semantics, plus `republish`, `sqs`, `sns`, `s3`, `dynamoDBv2`, `kinesis`, `lambda`, `firehose`, and `cloudwatchLogs` action dispatch.

Current MVP 1 limitations:

- The plaintext MQTT listener on 1883 stays permissive. The TLS listener on 8883 admits a device only when its certificate is registered and `ACTIVE` and an attached policy allows `iot:Connect` for the client id, see [Device verification on 8883](#device-verification-on-8883). A session admitted by its certificate or by a custom authorizer publishes, subscribes and receives only where its policies allow, see [Topic authorization](#topic-authorization); a plaintext session that names no authorizer, or a WebSocket session signed with SigV4, is not restricted.
- Rules evaluate the SQL subset described under [Rule SQL](#rule-sql); substitution templates remain follow-up scope.

## MVP 2 Coverage

Status: implemented for the current SDK compatibility slice.

Supported MVP 2 behavior:

- Thing types: `CreateThingType`, `DescribeThingType`, `ListThingTypes`, `UpdateThingType`, `DeprecateThingType`, and `DeleteThingType` with typed `CreateThing` association and in-use delete protection.
- Static thing groups: `CreateThingGroup`, `DescribeThingGroup`, `ListThingGroups`, `UpdateThingGroup`, `DeleteThingGroup`, `AddThingToThingGroup`, `RemoveThingFromThingGroup`, `ListThingsInThingGroup`, and `ListThingGroupsForThing`.
- Jobs control plane: `CreateJob`, `DescribeJob`, and `ListJobs`, including thing ARN targets and static thing group targets.
- Jobs data plane: pending-job listing, `StartNextPendingJobExecution`, `DescribeJobExecution`, and `UpdateJobExecution` with version conflicts and terminal-state checks.
- Endpoint discovery accepts `iot:Jobs` and `iot:CredentialProvider` in addition to IoT Data endpoint types.
- MQTT clients can use QoS 1 subscribe/publish paths with broker PUBACK and delivery behavior.
- MQTT persistent sessions: a connection with MQTT 3.1.1 `cleanSession=0`, or MQTT 5 with a Session Expiry Interval above 0, keeps its subscriptions when it disconnects, and each QoS 1 message matching one of its QoS 1 subscriptions is stored for it and expires after the Message Expiry Interval on the MQTT 5 `PUBLISH`, if set. As on AWS, 0 counts as 1 second. A reconnect with `cleanSession=0` (MQTT 5 `Clean Start=0`) gets `sessionPresent=1` and the stored messages after the `CONNACK`, without subscribing again; a clean connect discards the session. An MQTT 3.1.1 session expires after AWS's default persistent session expiry period of one hour, an MQTT 5 session after its Session Expiry Interval, at most that hour; a longer interval is lowered to it and the `CONNACK` reports the lowered value. An MQTT 5 `DISCONNECT` with a Session Expiry Interval replaces the one from `CONNECT`, and 0 ends the session, but cannot make a session that connected with 0 persistent. As on AWS, a session is resumed only from the account and Region that created it and over the MQTT version that created it, and QoS 0 messages are not stored.
- IoT Data connection APIs for live MQTT sessions: `GetConnection`, `DeleteConnection`, `ListSubscriptions`, and `SendDirectMessage`. `ListSubscriptions` also answers for a disconnected persistent session in the caller's account and Region.
- `DeleteConnection` closes active MQTT client sessions through the embedded broker. A persistent session is kept for its reconnect unless `cleanSession=true`, which discards it.
- The broker publishes a client's Last Will once when the connection ends, unless the client sent an MQTT 3.1.1 `DISCONNECT`, an MQTT 5 `DISCONNECT` with reason code `0x00`, or `DeleteConnection` set `preventWillMessage=true`. As on AWS, an MQTT 5 `DISCONNECT` with any other reason code publishes the will and the broker ignores the Will Delay Interval. If the will has a Message Expiry Interval, a QoS 1 copy stored for a disconnected persistent session expires after that interval, counted from the end of the connection. The broker honors Will Retain. As on AWS, a will on a Device Shadow topic reaches subscribers and topic rules but does not change the shadow.
- The broker refuses a `CONNECT` with Will QoS above 1, a `+` or `#` in the will topic or Will Retain set on a topic starting with `$` before checking the client's permissions. Without Will Retain, a will topic starting with `$` must be under `$aws/things/` or `$aws/rules/`. If policies apply, they must allow `iot:Publish` on the will topic. On MQTT 5 the broker answers `CONNACK` with reason code `0x9B` for unsupported QoS 2, `0x81` for malformed QoS 3, `0x80` (unspecified error) for Will Retain on a reserved topic, `0x90` (topic name invalid) for any other disallowed `$` topic or `0x87` (not authorized) for a wildcard or a will topic the policies do not allow. Each answer carries the reason string AWS sends. On MQTT 3.1.1 the broker closes the connection without a `CONNACK` in all these cases.
- IoT rules can dispatch matching payloads to SQS, SNS, S3, DynamoDB v2, Kinesis, Lambda, Kinesis Data Firehose, CloudWatch Logs, and MQTT republish targets.

Current MVP 2 limitations:

- Of a Last Will's MQTT 5 properties only the user properties are forwarded. Like all retained messages in Floci, a retained will does not expire. A broker shutdown publishes no will. A WebSocket Close frame without an MQTT `DISCONNECT` counts as a lost connection and publishes the will. AWS treats the Close frame as a client disconnect.
- HTTP IoT Data `Publish` reaches MQTT subscribers as an MQTT publish does, whatever account and region they connected in: the broker has neither, where AWS runs one per account and region. It refuses a `qos` other than 0 or 1 with AWS's `InvalidRequestException`. Its MQTT 5 metadata (`contentType`, `correlationData`, `messageExpiry`, `payloadFormatIndicator`, `responseTopic`, `userProperties`) is accepted but not forwarded. `messageExpiry` does not expire stored messages.
- A retained message is also sent on a subscription to a wildcard filter that matches its topic. AWS sends it only to a subscription naming its exact topic.
- A QoS 1 copy sent to a subscriber is never retried, and no limit applies to how many stay unacknowledged. AWS holds further copies once a client has 100 unacknowledged and retries them for up to an hour (16 minutes for MQTT 5).
- `SendDirectMessage` publishes to the requested MQTT topic through the embedded broker. Unlike AWS IoT Core, it does not yet bypass subscription matching to deliver to a client that is not subscribed to that topic.
- `GetConnection` reports live sessions only. `ListSubscriptions` also reports the subscriptions of a disconnected persistent session.
- A persistent session does not store the QoS 1 copies that were sent but not acknowledged when its connection dropped. Stored messages are sent all at once on reconnect, not at AWS's 10 per second, and are not limited by AWS's queued messages per second quota. Sessions are in memory only: a broker restart or an emulator reset discards them.
- Jobs reserved MQTT topics remain follow-up scope; Jobs Data HTTP APIs are implemented first.
- Job rollouts, cancellations, documents from S3, and advanced job scheduling are not yet modeled. Fleet indexing has its configuration and a bounded `SearchIndex` subset, see [Fleet Indexing](#fleet-indexing).

## Domain Configurations

Status: control plane only.

`CreateDomainConfiguration`, `DescribeDomainConfiguration`, `UpdateDomainConfiguration`, `DeleteDomainConfiguration` and `ListDomainConfigurations` are served on the REST-JSON paths the AWS SDKs use, with the AWS shapes and error codes:

- A new configuration is `ENABLED` and `CUSTOMER_MANAGED`, its server certificate is reported `VALID`, and its ARN carries the short id AWS appends (`domainconfiguration/<name>/<id>`). A configuration created without a domain name has the `ENDPOINT` domain type.
- `UpdateDomainConfiguration` changes the status, the authorizer (or removes it with `removeAuthorizerConfig`), the TLS, server certificate and client certificate settings, the authentication type and the application protocol.
- `DeleteDomainConfiguration` refuses an `ENABLED` configuration with `InvalidRequestException`; disable it first, as on AWS.
- `ListDomainConfigurations` filters by `serviceType` and pages with `marker` and `pageSize`.
- Tags work through `TagResource`, `UntagResource` and `ListTagsForResource` on the configuration ARN.
- CloudFormation provisions `AWS::IoT::DomainConfiguration` through the same operations; see the CloudFormation service page for the attribute list.
- With TLS enabled, a customer-managed configuration (`domainName` set) adds its domain to Floci's server certificate as soon as it is created, so `https://<domain>` verifies without a restart; see [TLS](../configuration/tls.md) for the accepted suffixes. A configuration without a domain name registers nothing.
- The four AWS-managed configurations every account has (`iot:Data-ATS`, `iot:Data`, `iot:CredentialProvider`, `iot:Jobs`) exist in every region without being created: `AWS_MANAGED`, `ENABLED`, no server certificate, and the address `DescribeEndpoint` returns as their domain name. They can be updated and tagged but not deleted, as on AWS.

Current limitations:

- A custom domain does not change where the broker listens or what `DescribeEndpoint` returns (see [Endpoint address](#endpoint-address)), and pointing DNS at the emulator is outside its scope.
- Server certificate ARNs are stored as given and reported `VALID`; they are not checked against ACM.

## Authorizers

Status: control plane, `TestInvokeAuthorizer` and MQTT `CONNECT` enforcement.

`CreateAuthorizer`, `DescribeAuthorizer`, `UpdateAuthorizer`, `DeleteAuthorizer`, `ListAuthorizers`, `SetDefaultAuthorizer`, `DescribeDefaultAuthorizer`, `ClearDefaultAuthorizer` and `TestInvokeAuthorizer` are served on the REST-JSON paths the AWS SDKs use, with the shapes, error codes and messages measured against AWS:

- A new authorizer is `INACTIVE` with HTTP caching off unless the request says otherwise. Unless `signingDisabled` is `true`, it needs a `tokenKeyName` and one or two RSA-2048 public keys in PEM form; a signing-disabled authorizer takes no keys. The function ARN is checked for ARN syntax only; the function is resolved when it is invoked.
- `DescribeAuthorizer` returns every member; an unset token key name or key map is JSON `null`, and tags are not shown.
- `UpdateAuthorizer` changes only the members sent and merges signing keys by key name, refusing a third key. Any member sent moves `lastModifiedDate`; an empty body does not.
- `DeleteAuthorizer` refuses an `ACTIVE` authorizer (`InvalidRequestException`) and the default authorizer (`DeleteConflictException`).
- `ListAuthorizers` returns the newest authorizer first (`isAscendingOrder=true` reverses it), filters by `status` and pages with `marker` and `pageSize` (1 to 250).
- Setting the authorizer that already is the default fails with `ResourceAlreadyExistsException`; setting another one replaces it.
- Tags work through `TagResource`, `UntagResource` and `ListTagsForResource` on the authorizer ARN.
- CloudFormation provisions `AWS::IoT::Authorizer`: `Ref` is the name and `Fn::GetAtt Arn` the ARN.

The function is invoked synchronously with the event AWS IoT sends (`protocolData`, `protocols`, `token` for a signed authorizer, `signatureVerified`, `connectionMetadata`), and its answer is checked as AWS checks it: `isAuthenticated`, a `principalId` of 1 to 128 letters and digits, at most 10 `policyDocuments` of at most 2048 characters each that parse as JSON objects, and TTLs from 300 to 86400 seconds. Omitted TTLs become 300 (`refreshAfterInSeconds`) and 86400 (`disconnectAfterInSeconds`), and a policy returned as a JSON object becomes one compact string. A signed authorizer verifies the token's SHA256withRSA signature against each of its keys before the function is invoked.

- `TestInvokeAuthorizer` works on `ACTIVE` and `INACTIVE` authorizers. It returns the request errors (`InvalidRequestException`) and answer errors (`InvalidResponseException`) with AWS's messages, and passes the contexts on as given: header case is kept and `queryString` keeps its leading `?`.
- An MQTT `CONNECT` on the plaintext listener or on [MQTT over WebSocket](#mqtt-over-websocket) that names an authorizer, in the username (`<clientId>?x-amz-customauthorizer-name=<name>`), the WebSocket URL query or the `x-amz-customauthorizer-name` upgrade header, is admitted only when the authorizer exists and is `ACTIVE`, the signature verifies for a signed authorizer, the answer is valid, `isAuthenticated` is `true`, and the returned policies allow `iot:Connect` on `arn:aws:iot:<region>:<account>:client/<clientId>`. Before invoking the authorizer the broker refuses a will with QoS above 1 (MQTT 5 reason code `0x9B` or `0x81`), a wildcard in its topic or a disallowed `$` topic; afterwards the returned policies must allow `iot:Publish` on the will topic. The event carries the username with its query, the password in base64, and for WebSocket the lower-cased upgrade headers, the query string without `?` and, over TLS, the server name.
- A client the authorizer or its policies refuse is disconnected without a `CONNACK` on MQTT 3.1.1; an MQTT 5 client gets `CONNACK` reason code `0x87` with the reason string AWS sends, then the connection closes.
- A `CONNECT` over MQTT over WebSocket that names no authorizer and whose upgrade URL carries no SigV4 signature (`X-Amz-Signature` in the query) goes through the account's default authorizer (`SetDefaultAuthorizer`), as on AWS. Without a default authorizer it is refused the same way. On the plaintext listener a `CONNECT` that names no authorizer is admitted.
- The returned policies also decide the session's `iot:Publish`, `iot:Subscribe` and `iot:Receive`, see [Topic authorization](#topic-authorization).

Current limitations:

- HTTPS publish does not invoke authorizers, and `enableCachingForHttp` has no effect.
- `refreshAfterInSeconds` and `disconnectAfterInSeconds` are returned but do not schedule a re-invocation or a disconnect.
- The function's resource policy is not checked, so `AddPermission` for `iot.amazonaws.com` is not required.
- A WebSocket upgrade without the `mqtt` subprotocol is not answered with AWS's 426.
- A refused WebSocket client sees a close frame with status `1000`. AWS sends an empty close frame to an MQTT 3.1.1 client and closes the connection without a close frame after the MQTT 5 `CONNACK`.
- An accepting MQTT 5 `CONNACK` carries no properties.
- The MQTT over TLS listener (8883) authenticates by device certificate only.
- On a connection, the authorizer is looked up in Floci's default account and region.
- The MQTT password reaches the function as the broker decodes it, as UTF-8 text, so password bytes that are not valid UTF-8 arrive altered. The broker library, Vert.x MQTT, exposes the password only as a string.

## Fleet Indexing

Status: configuration and a bounded SearchIndex subset.

`UpdateIndexingConfiguration` and `GetIndexingConfiguration` (`/indexing/config`) and `DescribeIndex` (`/indices/{indexName}`) are served on the REST-JSON paths the AWS SDKs use, with the AWS shapes, error codes and validation messages:

- There is one configuration per account and region. Before the first update both indexes are `OFF`.
- An update may carry the thing configuration, the thing group configuration, or both; the one it leaves out keeps its value. Turning `thingIndexingMode` to `OFF` clears the whole thing configuration, as on AWS.
- `managedFields` in `GetIndexingConfiguration` are derived from the modes, as AWS derives them. Managed fields sent in an update are only checked: every entry must be a field AWS manages, with its type, or the update fails with `InvalidRequestException`. A custom shadow path such as `shadow.name.<shadow>.reported.<field>` is rejected this way on AWS too. The thing group's managed fields are checked the same way, also while `thingGroupIndexingMode` is `OFF`.
- The thing configuration's `customFields` and `filter` (named shadow names, geolocations, socket information) are stored and returned as sent, except that a geolocation without an `order` gets `LatLon`. A thing custom field without a name or a type, or named after a managed field, fails with `InvalidRequestException`.
- A member of the wrong JSON type, or content after the JSON body, fails with `SerializationException`.
- `DescribeIndex` reports `AWS_Things` and `AWS_ThingGroups` with the schema the modes select. The index is `ACTIVE` as soon as it is enabled: Floci has no `BUILDING` or `REBUILDING` window. A disabled index is `ResourceNotFoundException`, any other index name `InvalidRequestException`.

### GetThingConnectivityData

With connectivity indexing set to `STATUS`, `POST /things/{thingName}/connectivity-data` reads the registered thing's MQTT session in the caller's account and region. A thing that has never connected returns its name and `connected: false`. After a connection, the response includes the latest event timestamp in epoch seconds, the client ID, keep-alive duration, clean-session flag and disconnect reason. Requests with `includeSocketInformation: true` return the same connectivity data. Floci omits socket fields it does not track.

### SearchIndex

`SearchIndex` (`POST /indices/search`) searches the things of the caller's account and region in the `AWS_Things` index, the default index name, or their thing groups in `AWS_ThingGroups`. Floci evaluates this part of the query language:

- `field:value`. Values match case-insensitively, field names exactly: `attributes.Site:north` matches nothing when the attribute is named `site`.
- `*` (any run of characters) and `?` (one character) inside a value, and `\` to escape one character. A quoted value such as `thingName:"x"` matches literally.
- `field:*` matches the documents that have the field. A bare `*` matches every document of the searched index.
- `AND`, `OR` and `NOT` in upper case, their forms `&&`, `||` and `!`, a leading `-` for negation, and parentheses.
- Precedence as measured on AWS: `NOT` binds tightest, then `AND`, then `OR`. Whitespace is an `AND` that binds looser than `OR`, so `a OR b c` means `(a OR b) AND c`.

The fields of `AWS_Things` are `thingName`, `thingId`, `thingTypeName`, `thingGroupNames` (direct memberships), `attributes.<name>`, `connectivity.connected`, `connectivity.clientId` and `connectivity.disconnectReason`. The fields of `AWS_ThingGroups` are the members of a thing group document: `thingGroupName`, `thingGroupId`, `thingGroupDescription`, `parentGroupNames` and `attributes.<name>`. A field that belongs to the other index is the invalid field name AWS reports.

Errors follow AWS, with AWS's messages. The body and member types are checked first, then the member constraints, then the index, then the query, then `nextToken`:

- `InvalidRequestException` for a missing or empty `queryString`, a `queryString` longer than 1000 characters, a `maxResults` below 1 (AWS truncates it toward zero and caps it at the 32-bit integer range), an empty `indexName`, a `queryVersion` other than `2017-09-30`, an unknown index name, a `nextToken` that is empty, was not issued by `SearchIndex`, or was edited or truncated (`Invalid nextToken`), and a `nextToken` issued for a different `queryString`, `indexName` or `queryVersion` (`nextToken was from a request with different parameters`).
- `ResourceNotFoundException` for an index that is not enabled.
- `InvalidQueryException` for invalid syntax, an invalid field name (including a `shadow.name.<shadow>.<field>` whose shadow is not in the named shadow filter), more than 12 terms, more than two `*` wildcards in a value, a value starting with `?`, the `+` operator, and fuzzy, regular expression and boost queries.
- `InvalidRequestException` for a `connectivity.*`, `shadow.*` or `deviceDefender.*` field while that indexing is off. A classic `shadow.*` field needs `REGISTRY_AND_SHADOW`; a `shadow.name.*` field is also served by named shadow indexing.
- `SerializationException` for a body that is not a JSON object, malformed JSON or content after it, a `queryString`, `indexName`, `queryVersion` or `nextToken` that is not a string, and a `maxResults` that is not a number.

Within the query, invalid syntax is reported before more than 12 terms, and more than 12 terms before any other query error, including a `connectivity.*`, `shadow.*` or `deviceDefender.*` field while that indexing is off and the constructs Floci refuses below. Each value of a field group counts as a term, the field before it does not. The field of a group is checked like any other field, before the group is refused. A range is one term: two bounds, separated by spaces and optionally by `TO`, in `[` or `{` and `]` or `}`. An unclosed or otherwise malformed range, and an unescaped `[`, `]`, `{` or `}` outside a range, is invalid syntax, as on AWS.

Syntax AWS accepts but Floci does not evaluate is refused with `InvalidQueryException` and the message `Floci does not support <construct> in fleet index queries, query string: <query>`. It never answers with an empty result. This covers:

- range queries (`field:[a TO b]`, `field:{a TO b}`)
- comparisons (`>`, `<`, `>=`, `<=`)
- free text terms without a field, including lower case `and`, `or` and `not`
- field grouping (`field:(a OR b)`)
- every `shadow.*` and `deviceDefender.*` field, and the `connectivity.*` fields Floci does not index (`timestamp`, `keepAliveDuration`, `cleanSession`, `sessionExpiry`, `version`), once its indexing is on. While that indexing is off the answer is AWS's `InvalidRequestException` above.

A search of `AWS_ThingGroups` reports the caller's thing groups in the `thingGroups` member AWS names for that index, and never fills `things`; a search of `AWS_Things` is the other way round. `shadow.*`, `deviceDefender.*` and `connectivity.*` are not fields of a group document, so there they are the invalid field name rather than the errors above. While the index is disabled the answer is AWS's `ResourceNotFoundException`.

Results:

- A thing has `thingName` and `thingId`, and `thingTypeName`, `thingGroupNames` and `attributes` only when it has them. `shadow` and `deviceDefender` are never returned: Floci keeps no indexed shadow document.
- A thing group has `thingGroupName` and `thingGroupId`, and `thingGroupDescription` and `attributes`, both read from its `thingGroupProperties`, only when it has them. `parentGroupNames` is never returned: Floci models no group hierarchy, so no group has a parent. Dynamic thing groups are listed in this index too.
- Things and thing groups come in their own name order. AWS does not specify an order.
- `maxResults` and `nextToken` page the results. Without `maxResults` every match comes in one page. The token marks the last document returned, so the next page continues after it even when documents before it were deleted, as on AWS. A token continues only the request that issued it: the same `queryString`, and `indexName` and `queryVersion` sent the same way, since an omitted member differs from its explicit default. `maxResults` may change between pages.
- An index answers at once: a thing or a thing group is searchable as soon as it is created, where AWS takes a few seconds.

`connectivity` is returned while `thingConnectivityIndexingMode` is `STATUS`. It reports the embedded MQTT broker session whose client id is the thing name:

- Connected: `connected` `true`, `timestamp` (the connect time in epoch milliseconds), `keepAliveDuration`, `cleanSession` and `clientId`.
- After the session ended: `connected` `false`, `timestamp` (the disconnect time), `disconnectReason`, `keepAliveDuration`, `cleanSession` and `clientId`. The reason is the one the session's [disconnected lifecycle event](#lifecycle-events) carries.
- Never connected: `{"clientId": "<thingName>", "connected": false, "timestamp": 0}`.
- A plaintext session, including MQTT over WebSocket, counts in the default account and region, as the broker's shadow topics do. A session on the TLS listener counts in the account and region of its device certificate.
- A client id names one broker session across accounts and regions: a connection with the client id of a live session in another account or region displaces it, and the displaced one then reports `DUPLICATE_CLIENTID`.
- The state is in memory only. A restart loses it, and a state reset forgets how sessions ended; a live session stays connected.

Current limitations:

- `ListIndices` and the statistics and aggregation APIs (`GetStatistics`, `GetCardinality`, `GetPercentiles`, `GetBucketsAggregation`) are not modeled yet.
- `customFields` types are not applied to search: attribute values are matched as strings.
- `connectivity.sessionExpiry` and the socket information of `filter.connectivity.includeSocketInformation` are not reported.
- `managedFields` and `customFields` sent in the thing group configuration are checked (the custom fields for their types only) but not stored: `GetIndexingConfiguration` reports the managed fields the mode selects and no custom fields.

## Software Package Catalog

Status: control plane only.

`CreatePackage`, `GetPackage`, `ListPackages`, `UpdatePackage`, `DeletePackage`, `CreatePackageVersion`, `GetPackageVersion`, `ListPackageVersions`, `UpdatePackageVersion`, `DeletePackageVersion`, `GetPackageConfiguration` and `UpdatePackageConfiguration` are served on the REST-JSON paths the AWS SDKs use. Packages, versions and the configuration are stored per account and Region.

- A new version is `DRAFT`. `UpdatePackageVersion` with `PUBLISH` publishes a draft or deprecated version, and `DEPRECATE` deprecates a published one. `attributes`, `artifact` and `recipe` change only while the version is a draft.
- Only a published or deprecated version can be a package's default version. The default version cannot be deleted, and a package cannot be deleted while it has versions.
- `ListPackageVersions` lists the newest version first. `DeletePackageVersion` on a package that does not exist is refused with `ValidationException`; a missing version of an existing package, and `DeletePackage` on a missing package, succeed.
- Packages and package versions take tags.
- Requests must be signed for `iot`: an unsigned request, or one signed for another service, on `/packages` or `/package-configuration` is left to S3, so buckets of those names keep working.

Limitations: artifacts are not read from S3, `clientToken` is not used for idempotency, the SBOM operations are not served, and `versionUpdateByJobsConfig` is stored but jobs do not update the `$package` shadow.

## Dynamic Thing Groups

`CreateDynamicThingGroup`, `UpdateDynamicThingGroup` and `DeleteDynamicThingGroup` manage groups whose members are the things a [fleet indexing](#fleet-indexing) query matches. Thing indexing must be on, and cannot be turned off while a dynamic group exists. The query is the `SearchIndex` subset Floci evaluates over `AWS_Things`.

- Membership is evaluated when it is read: `ListThingsInThingGroup`, `ListThingGroupsForThing` and `CreateJob` targeting the group see the things that match at that moment. A `SNAPSHOT` or `CONTINUOUS` job gets executions only for the members it had when it was created.
- `DescribeThingGroup` reports `queryString`, `indexName`, `queryVersion` and `status` `ACTIVE`.
- `AddThingToThingGroup`, `RemoveThingFromThingGroup`, `UpdateThingGroup` and `DeleteThingGroup` are refused on a dynamic group.
- A `thingGroupNames` term, in `SearchIndex` or in a dynamic group query, matches static groups only. Tags on dynamic groups are not stored.

## Job Templates

`CreateJobTemplate`, `DescribeJobTemplate`, `ListJobTemplates` and `DeleteJobTemplate` are served. A template takes its document from `document`, `documentSource` or the job named by `jobArn`. `CreateJob` with `jobTemplateArn` takes the template's document unless the request has its own, and the template's description unless the request has one. Rollout, abort, timeout, retry, maintenance window, presigned URL and destination package version settings are stored and returned by `DescribeJobTemplate` but not applied to jobs. Template tags and AWS managed templates are not supported.

Requests to `/dynamic-thing-groups` and `/job-templates` must be signed for `iot`: other requests on those paths are left to S3.

## Commands

`CreateCommand`, `GetCommand`, `ListCommands`, `UpdateCommand`, `DeleteCommand`, `GetCommandExecution`, `ListCommandExecutions` and `DeleteCommandExecution` are served, and `StartCommandExecution` for requests signed as `iot-jobs-data`, as the IoT Jobs Data Plane signs it. Commands and executions are stored per account and Region.

- In the `AWS-IoT` namespace a command needs a `payload` or a `payloadTemplate`.
- `StartCommandExecution` targets a thing ARN, registered or not, or an MQTT client ARN. Every declared mandatory parameter needs a value in the request or a default. A command with a static `payload` takes no `parameters`, and a deprecated command cannot be started.
- **Executions are not delivered to devices**: nothing is published to the command MQTT topics and device responses are not read. An execution is `CREATED` until its `executionTimeoutSeconds` (default 10) have passed, then `TIMED_OUT` with the reason code `$NO_RESPONSE_FROM_DEVICE`. As only a device report completes an execution, `completedAt` is never set. As AWS deletes only an execution its device ended, `DeleteCommandExecution` refuses every stored one.
- `DeleteCommand` removes a command deprecated for 12 hours or more at once (204). Any other is deprecated and `pendingDeletion` (202), is no longer listed, and disappears once that time has passed.
- `ListCommandExecutions` needs `startedTimeFilter`, read against the creation time, or `completedTimeFilter`, which matches nothing here.
- Value conditions are not evaluated, `payloadTemplate` is not substituted, and command tags are not stored.

Requests on `/commands` and `/command-executions` must be signed for IoT: other requests on those paths are left to S3.

## Logging Options

Status: control plane only.

`SetV2LoggingOptions` and `GetV2LoggingOptions` (`/v2LoggingOptions`) are served on the REST-JSON path the AWS SDKs use:

- There is one configuration per account and region. `GetV2LoggingOptions` before the first `SetV2LoggingOptions` fails with `NotConfiguredException` (404).
- The first `SetV2LoggingOptions` must carry `roleArn` and `defaultLogLevel`, or it fails with `InvalidRequestException`; `disableAllLogs` defaults to `false`.
- A later `SetV2LoggingOptions` changes only the options it carries and keeps the others.
- A `defaultLogLevel` other than `DEBUG`, `INFO`, `ERROR`, `WARN` or `DISABLED` fails with `InvalidRequestException`, and a member of the wrong JSON type with `SerializationException`; neither changes the stored options.
- `eventConfigurations` (the per-event-type `eventType`, `logLevel` and `logDestination` overrides) is not modeled: `SetV2LoggingOptions` accepts and drops it, and `GetV2LoggingOptions` reports none.
- The `verbose` query parameter of `GetV2LoggingOptions` is accepted and ignored: Floci has no catalog of event types to list.
- The options are stored only: Floci writes no IoT logs to CloudWatch Logs.

## IoT Data API {#iot-data}

The IoT Data plane answers on the same endpoint as the control plane. The notes under
MVP 1 and MVP 2 above describe how each call behaves.

| Action | Description |
|---|---|
| `GetThingShadow` | Read a thing's classic shadow, or a named one with `name` |
| `UpdateThingShadow` | Update a thing's classic or named shadow |
| `DeleteThingShadow` | Delete a thing's classic or named shadow |
| `ListNamedShadowsForThing` | List a thing's named shadows |
| `Publish` | Publish a message to an MQTT topic, retained with `retain=true` |
| `GetRetainedMessage` | Read the retained message of a topic |
| `ListRetainedMessages` | List retained messages, paginated |
| `GetConnection` | Read a live MQTT client session |
| `DeleteConnection` | Close a live MQTT client session |
| `ListSubscriptions` | List the topic subscriptions of a live MQTT client session |
| `SendDirectMessage` | Send a message to a connected client's topic, delivered to that topic's subscribers |

## MQTT Broker

Status: complete.

Floci uses Vert.x MQTT as the embedded MQTT protocol server. `IotMqttBrokerService` owns the broker lifecycle, live session registry, subscription registry, MQTT fan-out, and the bridge into IoT service behavior.

Broker scope:

- Target real AWS IoT/device SDK style MQTT clients, not only handcrafted packet tests.
- Support MQTT v3 and MQTT 5 CONNECT handling used by local compatibility tests.
- Support QoS 0 and QoS 1 publish/subscribe behavior for the local AWS IoT slice. A publish, over MQTT or through IoT Data `Publish`, reaches each matching subscriber at the lower of its own and the subscription's QoS, with RETAIN 0, as on AWS. A retained message sent on subscribe carries RETAIN 1 at the lower of its stored and the subscription's QoS.
- Accept PUBLISH payloads up to 128 KB on 1883, 8883 and `/mqtt`, the AWS IoT Core quota (packets up to 146 KB including the variable header). A larger publish disconnects the client without acknowledgement, delivery or rule evaluation, as on AWS.
- Forward an MQTT 5 publish's user properties to each MQTT 5 subscriber unchanged and in the order sent, a repeated name included, as AWS does. An MQTT 3.1.1 subscriber gets the message without them. The publish's other MQTT 5 properties, and those of a retained message, are not forwarded.
- Serve MQTT over TLS on 8883 next to plaintext 1883 when TLS is enabled, and verify the device certificate and its `iot:Connect` permission there.
- Keep the plaintext listener permissive except for a `CONNECT` that names a [custom authorizer](#authorizers), and authorize the topics of every session a certificate or a custom authorizer admitted, see [Topic authorization](#topic-authorization).
- Keep MQTT broker logging minimal.
- Validate the relevant IoT compatibility tests against the native binary before considering the phase complete.

### MQTT over TLS

With `FLOCI_TLS_ENABLED=true` the broker also listens on `FLOCI_SERVICES_IOT_MQTT_TLS_PORT` (default `8883`, the port AWS IoT uses for X.509 device connections; `0` disables it). It presents the same certificate as the HTTPS endpoint, issued by the Floci CA, over TLS 1.2 or 1.3. A device connects with `ssl://localhost:8883` trusting `GET /_floci/ca.pem`, as it would trust Amazon Root CA 1 against AWS IoT. A custom domain added to the server certificate at runtime (see [TLS](../configuration/tls.md#custom-domains-learned-at-runtime)) is served on 8883 from the next connection on, without a restart.

The listener asks for a client certificate and decides the connection when the `CONNECT` arrives, see [Device verification on 8883](#device-verification-on-8883). Sessions, subscriptions and reserved topics are shared with the plaintext listener, so a client id connecting on one port replaces its session on the other, as on AWS. Both listeners start together: with the first IoT API call, or at boot with `FLOCI_SERVICES_IOT_MQTT_AUTO_START=true`.

```bash
docker run -e FLOCI_TLS_ENABLED=true -e FLOCI_SERVICES_IOT_MQTT_AUTO_START=true -p 4566:4566 -p 8883:8883 floci/floci:latest
curl http://localhost:4566/_floci/ca.pem -o ca.pem
aws --endpoint-url http://localhost:4566 iot create-keys-and-certificate --set-as-active \
  --certificate-pem-outfile device.crt --private-key-outfile device.key --query certificateArn --output text
aws --endpoint-url http://localhost:4566 iot create-policy --policy-name connect \
  --policy-document '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["iot:Connect","iot:Subscribe","iot:Receive"],"Resource":"*"}]}'
aws --endpoint-url http://localhost:4566 iot attach-policy --policy-name connect --target <certificateArn>
mosquitto_sub -h localhost -p 8883 --cafile ca.pem --cert device.crt --key device.key -t 'devices/#'
```

#### Device verification on 8883

The broker refuses a will with QoS above 1, a wildcard in its topic or a disallowed `$` topic before checking the certificate.

The connection is admitted when all of these hold, otherwise the broker answers `CONNACK` not authorized (return code `5`, reason code `0x87` on MQTT 5) and closes the connection:

1. A certificate was presented and the SHA-256 of its DER encoding is a registered `certificateId` (`CreateKeysAndCertificate`, `CreateCertificateFromCsr` or `RegisterCertificateWithoutCA`), in any account and region. Who signed it does not matter, registration does, as on AWS. AWS selects the account from the server name, which Floci does not yet do, so a certificate registered in more than one account is refused. Within one account, the registration in the alphabetically first region is used.
2. The certificate is `ACTIVE` and inside its validity dates.
3. The default versions of the policies attached to the certificate (`AttachPolicy` with the certificate ARN as target, in the certificate's own account and region) allow `iot:Connect` on `arn:aws:iot:<region>:<account>:client/<clientId>`. No attached policy means deny, and an explicit `Deny` wins.

A connection that passes these checks and carries a will must also be allowed `iot:Publish` on the will topic by the certificate's policies. A will refused for its QoS, its topic or the policies closes an MQTT 3.1.1 connection without a `CONNACK`; an MQTT 5 client gets the `CONNACK` reason code and reason string AWS sends.

The connection carries these condition keys: `iot:ClientId`, `aws:SourceIp`, `iot:DomainName` (the server name the client sent in the TLS handshake, absent when it dialled an IP address), `iot:Connection.Thing.IsAttached` and, only when the client id names a thing attached to the certificate with `AttachThingPrincipal`, `iot:Connection.Thing.ThingName`, `iot:Connection.Thing.ThingTypeName` and `iot:Connection.Thing.Attributes[name]`. Floci reads the list and where each value comes from out of the IoT developer guide's policy variable pages, in a table generated from them and botocore's IoT model (`src/main/resources/aws/iot-policy-variables.json`): the client id and server name are the connection's fields as a custom authorizer's event gives them, the thing values are `DescribeThing`'s, and `IsAttached` is whether `AttachThingPrincipal` attached the thing to the certificate. They are also what the policy's own `${...}` resolves against, in the `Resource` and `Condition` elements and nowhere else, read by the same resolver as an IAM policy's variables: key names are case-insensitive, `${*}`, `${?}` and `${$}` stand for those three characters, and a variable with no value, the certificate variables `iot:Certificate.*` among them, leaves a `Resource` pattern matching no resource and a `Condition` value null. A document that does not declare `"Version": "2012-10-17"` has no variables at all, `${iot:ClientId}` there being the literal text it looks like.

Differences from AWS: AWS rejects an unregistered, inactive or expired certificate during the TLS handshake and closes an MQTT 3.1.1 connection it does not authorize without a `CONNACK`; Floci completes the handshake and answers certificate and `iot:Connect` failures with the return code, so the reason is visible to the client. Deactivating the certificate takes effect on the next connect, and so does a policy change for the `iot:Connect` decision; established sessions are not dropped for either. Attaching, detaching or changing a policy does apply to an established session's next publish, subscribe and delivery, see [Topic authorization](#topic-authorization). Policies attached to thing groups are not consulted, and exclusive thing attachment (`thingPrincipalType`) is not modelled: the thing is always the one named by the client id.

#### Topic authorization

A session admitted on 8883 by its certificate, or on 1883 or `/mqtt` by a custom authorizer (the
default authorizer for unsigned MQTT over WebSocket), is authorized per packet against the policies attached to its certificate at that moment, or against
the policies the authorizer returned at connect. The resources are
`arn:aws:iot:<region>:<account>:topicfilter/<filter>` for `iot:Subscribe` and
`arn:aws:iot:<region>:<account>:topic/<topic>` for `iot:Publish` and `iot:Receive`, reserved
`$aws/` topics included, and the condition keys and policy variables are those of the connect, so
`${iot:Connection.Thing.ThingName}` and `${iot:ClientId}` scope a device to its own topics.

| Denied | MQTT 3.1.1 | MQTT 5 |
|---|---|---|
| `SUBSCRIBE` | Connection closed, no `SUBACK` | `SUBACK` reason code `0x87` for that filter, session kept |
| `PUBLISH` QoS 1 | Connection closed, no `PUBACK` | `PUBACK` reason code `0x87`, session kept |
| `PUBLISH` QoS 0 | Connection closed | `DISCONNECT` reason code `0x87` |
| `Receive` | The message, retained ones and those stored for a resumed persistent session included, is not delivered to that subscriber | Same |

A denied publish is neither recorded, nor evaluated by topic rules, nor delivered. A connection the
broker closes for a denial ends with the lifecycle `disconnectReason` `AUTH_ERROR`. A plaintext session
that names no authorizer, or a WebSocket session signed with SigV4, is not restricted.

A message published with the RETAIN flag, and a retained will, need `iot:RetainPublish` on the topic beside
`iot:Publish`. So does an HTTP `Publish` with `retain=true` when IAM enforcement is on.

### Endpoint address

`DescribeEndpoint` returns `host:4566` by default, the host and port of Floci's base URL, because that is where the HTTP data plane lives and IoT Data clients build `https://<endpointAddress>` from it. The four AWS-managed domain configurations report the same value as their `domainName`.

AWS returns a bare hostname and lets each client add its own port: 8883 for MQTT with a client certificate, 443 for HTTPS and MQTT over WebSocket, 8443 for HTTPS with a client certificate. With TLS enabled, Floci serves MQTT on 8883 and HTTPS on 443 next to 4566. When those ports reach Floci, set `FLOCI_SERVICES_IOT_ENDPOINT_ADDRESS` and `DescribeEndpoint` answers like AWS:

```yaml
services:
  floci:
    image: floci/floci:latest
    environment:
      FLOCI_TLS_ENABLED: "true"
      FLOCI_SERVICES_IOT_ENDPOINT_ADDRESS: iot.example.localhost.floci.io
    ports:
      - "4566:4566"
      - "8883:8883"   # MQTT over TLS
      - "443:443"     # HTTPS data plane, https://<endpointAddress>/topics/<topic>
      - "8443:443"    # optional: the HTTPS port AWS uses with client certificates
```

The value is a hostname or `host:port`, never a URL, and is returned as is for every endpoint type: AWS hands out one hostname per type (`iot:Data-ATS`, `iot:Data`, `iot:Jobs`, `iot:CredentialProvider`), Floci answers all four with this one. The name is added to the generated server certificate, like `FLOCI_HOSTNAME`, so devices verify it on 8883 and 443; a name under `localhost.floci.io` resolves to `127.0.0.1` on its own, any other needs a DNS or `/etc/hosts` entry. Floci does not detect published ports itself: unset, or set to an empty value, `DescribeEndpoint` keeps returning `host:4566`, so the plain `-p 4566:4566` setup keeps working for IoT Data clients.

### MQTT over WebSocket

The broker is also reachable as MQTT over WebSocket at `/mqtt` on Floci's HTTP and HTTPS ports
(`ws://<host>:4566/mqtt`, `wss://<host>:4566/mqtt`), the path AWS IoT serves on 443 for browser
clients, the AWS IoT Device SDK's WebSocket transport and secure tunnelling. With the `443:443`
mapping above (or `443:4566`) the AWS URL `wss://<endpoint>:443/mqtt` works unchanged. The handshake echoes
the `mqtt` subprotocol and uses the same certificate as HTTPS, so hostnames learned at runtime
apply to it too. Frames are piped to the plaintext MQTT listener, so every broker feature behaves
the same on both transports. There is no separate port or setting for it; disabling the broker
(`FLOCI_SERVICES_IOT_MQTT_ENABLED=false`) makes `/mqtt` answer 503 to an upgrade, and a plain
request to `/mqtt` gets the usual 404.

No client certificate is requested on this path. On AWS it authenticates by SigV4 (signed query
string on the upgrade URL) or by a custom authorizer (`<clientId>?x-amz-customauthorizer-name=<name>`
as the MQTT username with a token as the password). Floci enforces a custom authorizer named in the
username, the URL query or the `x-amz-customauthorizer-name` upgrade header, see
[Authorizers](#authorizers). A CONNECT that names no authorizer is admitted when the upgrade URL
carries a SigV4 query string, which Floci does not verify; otherwise it goes through the default
authorizer and is refused when none is set.

### Lifecycle events

The broker publishes AWS IoT's lifecycle events for every MQTT session, on 1883, 8883 and `/mqtt`:
`$aws/events/presence/connected/<clientId>` once the client is accepted, and
`$aws/events/presence/disconnected/<clientId>` once its session ends. The payloads carry AWS's fields
in AWS's order:

```json
{"clientId":"sensor-1","timestamp":1791399692873,"eventType":"connected","sessionIdentifier":"64b3ed16-3f27-4a75-8dfc-388884c2c216","principalIdentifier":"<certificateId>","versionNumber":0,"ipAddress":"203.0.113.7"}
{"clientId":"sensor-1","timestamp":1791399695210,"eventType":"disconnected","sessionIdentifier":"64b3ed16-3f27-4a75-8dfc-388884c2c216","principalIdentifier":"<certificateId>","versionNumber":0,"clientInitiatedDisconnect":true,"disconnectReason":"CLIENT_INITIATED_DISCONNECT"}
```

- `timestamp` is epoch milliseconds.
- `sessionIdentifier` is a random UUID, the same on the connected and the disconnected event of one session.
- `principalIdentifier` is the device certificate ID on 8883. It is omitted on 1883, on `/mqtt` (Floci does not verify SigV4) and for a connection admitted by a custom authorizer.
- `ipAddress`, on the connected event only, is the client's address. A WebSocket client reports its own address, not the bridge's loopback socket; `GetConnection` returns the same address, with the WebSocket client's own port as `sourcePort`, and a custom authorizer's policy sees it as `aws:SourceIp`. With [TLS](../configuration/tls.md) on, a WebSocket client's address and port are those of the client Floci's TLS proxy accepted, not the proxy's own loopback connection, and a client's own `X-Forwarded-For` doesn't change them.
- `versionNumber` counts per client id: `0` for a new client id, `+2` when the client id reconnects after its session ended (`0`, `2`, `4`), and `+1` for a session that takes over the client id from a connected one. AWS starts again from `0` after about an hour without a connection; Floci keeps counting, across state resets, until the process restarts.

`clientInitiatedDisconnect` is `true` only for `CLIENT_INITIATED_DISCONNECT`:

| Cause | `disconnectReason` |
|---|---|
| The client sent `DISCONNECT` (MQTT 3.1.1 or 5) | `CLIENT_INITIATED_DISCONNECT` |
| The connection closed without `DISCONNECT` | `CONNECTION_LOST` |
| No packet from the client for 1.5 times its keep-alive | `MQTT_KEEP_ALIVE_TIMEOUT` |
| A new connection took over the client id; published for the old session, before the new session's connected event | `DUPLICATE_CLIENTID` |
| IoT Data `DeleteConnection` | `API_INITIATED_DISCONNECT` |
| A PUBLISH above 128 KB, or a QoS 2 PUBLISH | `CLIENT_ERROR` |

An event goes the way a client publish goes: it is evaluated by the topic rules of every region,
where `clientid()` returns the client id the event is about and `topic(3)` is `presence`, and
delivered to matching MQTT subscribers. As on AWS, a topic filter whose first level is `#` or `+`
does not match the lifecycle topics, both for subscriptions and for a rule's `FROM`: `#` and
`+/events/presence/+/+` receive no lifecycle events, `$aws/events/presence/connected/+` does.

As on AWS, events can arrive out of order across connections; `versionNumber` orders them.

Differences from AWS and limits:

- A client id containing `#` or `+` gets no lifecycle events, as on AWS.
- A broker shutdown publishes no disconnected events.
- `connect_failed`, `subscribed` and `unsubscribed` events are not emitted.

### Shared subscriptions

A subscription to `$share/<share name>/<topic filter>`, over MQTT 3.1.1 or MQTT 5, joins the group
that every subscription with the same share name and topic filter belongs to. As on AWS:

- Each message whose topic the filter matches goes to one connected member of each group, chosen at
  random, at the lower of the publish's and that member's subscription QoS.
- The share name is required, holds no `/`, `+` or `#`, and is at most 128 characters. The topic
  filter follows the ordinary filter rules and is at most 256 characters. Any other `$share/` filter
  is refused in the `SUBACK`.
- A shared subscription gets no retained message on subscribe.

A client unsubscribes with the same `$share/...` filter, and `ListSubscriptions` reports it in that
form. The AWS documentation describes neither.

Differences from AWS and limits:

- A group with no connected member gets nothing. AWS queues a QoS 1 message for the group when one of
  its members has a persistent session.
- AWS does not document the resource it checks `iot:Subscribe` against for a shared subscription.
  Floci requires both `topicfilter/$share/<share name>/<topic filter>` and `topicfilter/<topic filter>`
  to be allowed, so a deny on either refuses it, and a policy that allows only one is refused too.
- The shared subscription quotas (subscribers per group, queued messages per group) are not enforced.

## Reserved Topics

AWS IoT reserved topics such as `$aws/things/{thingName}/shadow/update` are service control topics, not ordinary application topics. Floci should handle these publishes by invoking IoT shadow behavior and then publishing the AWS-compatible response topics through the broker.

Required phase 7 reserved-topic behavior:

- Classic unnamed shadows: `$aws/things/{thingName}/shadow/update`, `get`, and `delete`.
- Named shadows: `$aws/things/{thingName}/shadow/name/{shadowName}/update`, `get`, and `delete`.
- Shadow response topics: `accepted`, `rejected`, `documents`, and `delta` where applicable.
- Basic Ingest and Jobs topic families are desired follow-up scope, but should not block restoring the broker unless explicitly pulled into the implementation phase.

Reserved request topics are handled by Floci before normal MQTT fan-out. The original `$aws/...` request publish is not routed as an application message; generated accepted, rejected, documents, and delta responses are published back through `IotMqttBrokerService.publish(...)` so matching MQTT subscribers receive broker-native messages.

### Shadow Events

A successful classic or named shadow change reaches MQTT subscribers and the topic rules on the AWS response topics, whether it came from an MQTT request or from the REST `UpdateThingShadow` and `DeleteThingShadow` APIs. A rule such as `SELECT * FROM '$aws/things/+/shadow/name/building/update/accepted'` therefore fires for both. As on AWS, a rule whose filter starts with a wildcard, such as `'#'` or `'+/things/+/shadow/#'`, receives them too. The events are published in the order accepted, documents, delta, and carry one timestamp (epoch seconds) per operation:

- `update/accepted`, which is also the `UpdateThingShadow` response: `state` exactly as sent, null leaves kept, `metadata` mirroring it with `{"timestamp": ...}` per leaf (an array gets one entry per element), the new `version`, `timestamp`, and `clientToken` when the request had one.
- `update/documents`: `previous` (JSON `null` on the first update) and `current`, each `{state, metadata, version}` as stored, plus `timestamp` and `clientToken`.
- `update/delta`, only when desired differs from reported: `version`, `timestamp`, `state` with the desired values whose reported value is missing or different, compared key by key through nested objects and whole for arrays, the stored desired `metadata` of exactly those values, and `clientToken`.
- `get/accepted`, for an MQTT get only (`GetThingShadow` publishes nothing): `state` with `desired`, `reported` and, when non-empty, `delta`, the stored `metadata`, `version`, the current `timestamp`, and `clientToken`.
- `delete/accepted`: the deleted `version`, `timestamp`, and `clientToken`. `DeleteThingShadow` returns `version` and `timestamp`.
- `rejected`, for an MQTT request only: `code` (the HTTP status as a number), `message`, and `clientToken` once the request parsed. A version conflict is `409` with `Version conflict`, a payload that is not JSON is `400` with `Invalid JSON`.

An update merges into the stored shadow as on AWS. A nested object merges key by key at any depth: every leaf the update does not name keeps its value and its metadata timestamp, and `{}` sent onto a stored object or section changes nothing. A `null` deletes the key and its metadata. A nested object emptied that way stays as `{}`, but a `desired` or `reported` section that ends up empty is not kept. An object sent for a missing key adds its non-null values: `{}` adds `{}`, and an object holding only nulls adds nothing. An array or a scalar replaces the stored value whole, and so does an object sent onto a scalar or an array, which AWS stores as sent, null leaves included.

An empty `name` is the classic shadow. A name that is not 1 to 64 of `$`, `a-z`, `A-Z`, `0-9`, `:`, `_` and `-` fails with `InvalidRequestException` (`Bad Request`), and an MQTT request on such a named topic, empty name included, is ignored as on AWS, with no `rejected`. A name containing `$` other than the reserved `$package` fails with `InvalidRequestException` (`Invalid shadow name : <name>`), which an MQTT request receives as a `400` `rejected`. `$package` is served as an ordinary named shadow: AWS's reserved document schema, and its omission of `metadata`, are not emulated.

Shadow events are evaluated only against the rules of the shadow's region. A REST change belongs to the region of its SigV4 credential, and MQTT shadows live in the default region (`FLOCI_DEFAULT_REGION`). `clientid()` is `N/A` for every shadow event, as on AWS. The MQTT broker itself has no region or account, so its subscribers receive the shadow events of every region and account, as they receive a republish.

Shadow responses are produced only by the shadow service in reaction to a request, and each one is fanned out once, recorded once and rule-evaluated once. Response topics are never parsed as requests. A `republish` action stays record plus fan-out, with no rule re-evaluation and no shadow processing, even when it targets a shadow request topic. Broker publish and fan-out are not recursive.

Implementation notes:

- Vert.x MQTT handles the wire protocol and connection lifecycle.
- Floci-owned session, subscription, and retained-message state drives local AWS IoT compatibility behavior.
- Normal client publishes call `IotService.publish(...)` so retained-message storage, event recording, and rule evaluation remain service-owned.
- An MQTT publish stores the retained message and records the publish on the event loop, then hands topic rule evaluation to a single-thread worker the broker owns, which runs the rules of MQTT publishes one at a time in the order they arrived. A slow rule action therefore delays the rules of later publishes from every connection, but not their PUBACK or fan-out, and not other services' work.
- A state reset or a broker shutdown skips the rules of MQTT publishes still waiting, and an MQTT publish received during the reset or while the broker is stopped never runs its rules. An evaluation already running finishes.
- Shadow responses the broker publishes internally fan out only to MQTT subscribers and do not recursively evaluate IoT topic rules. [Lifecycle events](#lifecycle-events) do evaluate topic rules.

Current accepted limitation:

- Certificate checks are enforced on 8883 only; custom authorizers, the default one included, decide `iot:Connect` on 1883 and `/mqtt`. Topic-level authorization applies to sessions a certificate or an authorizer admitted, see [Topic authorization](#topic-authorization).
- QoS 2 and advanced MQTT 5 property semantics remain follow-up scope.
- At most 1,000 MQTT publishes are pending rule evaluation, running or waiting. While that many are pending, further publishes are still delivered to subscribers but their topic rules are skipped, with one warning logged until the backlog drains.
- REST shadow errors are not published to `rejected`.
- An MQTT `PUBLISH` on a shadow request topic is handled as a shadow request and is not itself delivered to rules or subscribers.
- An IoT Data `Publish` to a shadow request topic does not update the shadow, and a `republish` that targets a shadow request topic is not processed as a shadow request.

## IAM

With IAM enforcement on (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED`), each control plane request is checked as the action
AWS checks for its operation, on the resources it names, from the generated tables: a thing, a policy, a certificate, a
topic rule, a job, a thing group, a thing type, an authorizer or a package by the name or id its path gives, and a
domain configuration named by its name alone on the ARN Floci minted for it. A request naming a role passes it to IoT
and needs `iam:PassRole` on it (a topic rule action's `roleArn`, a role alias, a job's presigned URL configuration, the
logging options), a create carrying tags needs `iot:TagResource`, and an `aws:ResourceTag` condition reads the tags
Floci holds on a policy, a topic rule, an authorizer, a domain configuration, a package or a package version. A topic
rule's payload sent wrapped under `topicRulePayload`, which Floci also takes, is checked as the body AWS's wire form
sends.

The IoT Data plane signs as `iotdata` and the Jobs Data plane as `iot-jobs-data`, neither an IAM namespace, so each is
checked under the namespace the Service Authorization Reference lists its actions in: the IoT Data plane's requests as
`iot:` actions (`Publish` on its topic, a shadow on its thing), and the Jobs Data plane's as `iotjobsdata:` actions on
the thing they name, with `DescribeJobExecution` and `UpdateJobExecution` checked with their path's `jobId` as
`iot:JobId`. The Jobs Data plane's `StartCommandExecution` is checked as `iot:StartCommandExecution`, as AWS lists it,
on the command and the thing its request names; signed for the control plane, the same `POST /command-executions` is
`ListCommandExecutions`. The two planes also share `GET /things/{thingName}/jobs` and
`GET /things/{thingName}/jobs/{jobId}`, and each answers only its own members: the Jobs Data plane's
`GetPendingJobExecutions` lists every queued and in-progress execution and no finished one, and the control plane's
`DescribeJobExecution` leaves out the job document the Jobs Data plane's carries. `StartNextPendingJobExecution` is
checked whether its `$next` is sent as itself or as `%24next`.

Not checked yet: `iot:StartCommandExecution`'s `iot:CommandExecutionParameterBoolean`, `...Number` and `...String`
keys, whose parameter values AWS does not say which member of a request's `parameters` each reads.

Floci also serves three routes under a method AWS IoT does not give them: `PUT /rules/{ruleName}`,
`GET /attached-policies/{target}` and `GET /policy-targets/{policyName}`. No IAM action covers one, so with
[enforcement](iam.md#iam-enforcement-mode) on they are refused with `MethodNotAllowedException` (405), except to
the `test` access key, which enforcement does not check. Send AWS's own method, `POST`, which is checked as
`iot:CreateTopicRule`, `iot:ListAttachedPolicies` and `iot:ListTargetsForPolicy`.

## Implementation Shape

The MQTT integration should keep service behavior separated from broker mechanics:

- `IotMqttBrokerService` owns Vert.x MQTT lifecycle and broker-native publish helpers.
- The broker publish handler detects AWS IoT reserved topics.
- IoT reserved-topic handling lives in IoT service code or a focused reserved-topic handler, not in packet parsing code.
- AWS-generated shadow responses are published back through `IotMqttBrokerService.publish(...)` so regular MQTT subscribers receive broker-native messages.
- MQTT and REST shadow changes share one `IotService` path that fans each response out once, records it once and hands its rule evaluation to the caller's rule runner: the JAX-RS request thread for REST, so the rules run before the response returns, and the broker's rule worker for MQTT.

## Phase 7 Completion Criteria

Phase 7 completion criteria:

- Vert.x MQTT is the active MQTT broker implementation.
- Reserved shadow topics are handled from the broker publish handler.
- AWS-generated shadow responses are published through the broker service, not by manually writing MQTT packets.
- MQTT 5 CONNECT and publish/subscribe behavior are covered by automated tests.
- Classic unnamed shadow MQTT topics are covered by automated tests.
- Named shadow MQTT topics are covered by automated tests.
- Relevant IoT compatibility tests pass against the native binary.

## Rules Engine

Status: complete for the MVP 2 action slice.

Phase 8 adds stored IoT topic rules and dispatches matching IoT publishes to rule actions.

Supported rule behavior:

- `CreateTopicRule`, `GetTopicRule`, `ListTopicRules`, `EnableTopicRule`, `DisableTopicRule`, and `DeleteTopicRule` through AWS SDK-compatible IoT control-plane paths.
- `CreateTopicRule` applies the tags its request sends in the `x-amz-tagging` header (`key1=value1&key2=value2`), so
  `ListTagsForResource` on the rule's ARN returns them, and refuses more than the 50 tags IoT keeps on a resource as
  `InvalidRequestException`; `ReplaceTopicRule` keeps the rule's tags.
- Rule SQL parsing and evaluation for the subset described under [Rule SQL](#rule-sql): the `SELECT` projection,
  the `FROM` topic filter, and the `WHERE` predicate.
- MQTT-style topic filter matching for exact topics, `+`, and terminal `#`.
- IoT Data `Publish` and MQTT publishes use the same rule dispatch path. An IoT Data `Publish` evaluates its rules before it returns. An MQTT publish evaluates them on the broker's rule worker, so neither its PUBACK nor its fan-out waits for rule actions, and a republished message can reach subscribers before or after the source message's other deliveries; AWS gives no ordering guarantee there either.
- Rule matching is region-scoped: an IoT Data `Publish` evaluates the rules of the region named by its SigV4 credential, and a rule's actions target the rule's own region.
- Publishes that carry no region (MQTT, or an IoT Data `Publish` whose `Authorization` header is absent or not SigV4) are evaluated against every region's rules.
- Device shadow events on the `$aws/things/...` response topics reach rules as well, evaluated only against the rules of the shadow's region; see [Shadow Events](#shadow-events).
- Actions receive the projected document, which is the payload itself for a statement that selects only `*`.
- `republish` action republishes to another MQTT topic through `IotMqttBrokerService`.
- `sqs` action sends to an SQS queue through Floci's SQS service boundary.
- `sns` action publishes to an SNS topic through Floci's SNS service boundary.
- `s3` action writes to the configured bucket/key through Floci's S3 service boundary.
- `dynamoDBv2` action writes JSON object fields as DynamoDB attribute values through Floci's DynamoDB service boundary, as the account that owns the rule.
- `kinesis` action puts the document into a Kinesis stream through Floci's Kinesis service boundary.
- `lambda` action invokes the configured function ARN through Floci's Lambda service boundary.
- `firehose` action puts the document into a Kinesis Data Firehose delivery stream through Floci's Firehose service boundary, with `separator` appended to each record; the separator must be `\n`, `\t`, `\r\n` or `,`, as the API model requires, or the rule is rejected with `InvalidRequestException`. With `batchMode`, a JSON array document becomes one record per element.
- `cloudwatchLogs` action writes the document as a log event through Floci's CloudWatch Logs service boundary, into a log stream named after the rule that is created in `logGroupName` on first use. The log group must exist. With `batchMode`, a JSON array document becomes one event per element, and each element supplies its own `timestamp` (epoch milliseconds) and `message`, as the AWS message format for batched device logs requires; an element without them is logged as its JSON text at publish time.
- One failing action never fails the publish or the other actions of the rule. The failure is logged, and once every action ran the rule's `errorAction` receives the AWS failure document: `ruleName`, `topic`, `base64OriginalPayload` and `failures` with `failedAction`, `failedResource` and `errorMessage` per failed action.
- `GetTopicRule` returns `awsIotSqlVersion` and `errorAction` as they were given to `CreateTopicRule` or `ReplaceTopicRule`.

### Rule SQL

A rule's statement is parsed once when it is created or replaced, and once on the first publish
for rules restored from storage. The grammar Floci understands is:

```
statement  := SELECT item (',' item)* FROM '<topic filter>' [WHERE expr]
item       := '*' [AS identifier] | operand [AS identifier]
expr       := term (OR term)*
term       := factor (AND factor)*
factor     := NOT factor | '(' expr ')' | operand [comparison operand | IN operand]
comparison := '=' | '<>' | '!=' | '<' | '<=' | '>' | '>='
operand    := path | literal | array | call
array      := '[' [operand (',' operand)*] ']'
call       := topic() | topic(<segment>) | startswith(operand, operand) | endswith(operand, operand)
            | clientid() | timestamp() | accountid() | newuuid() | isNull(operand) | isUndefined(operand)
            | parse_time(operand, operand [, operand])
path       := identifier ('.' identifier)*
literal    := 'string' | "string" | number | TRUE | FALSE | NULL
```

Semantics:

- Keywords and function names are case insensitive, field names are case sensitive.
- `topic()` is the full MQTT topic, `topic(n)` is its nth segment counting from 1.
- `clientid()` is the MQTT client that published the message, or `N/A` for an IoT Data `Publish`
  over HTTP and for a device shadow event, as on AWS. `accountid()` is the account that owns the rule. `timestamp()` is the
  current time in milliseconds since the epoch. `newuuid()` is a fresh random UUID.
- `parse_time(pattern, t[, zone])` prints the millisecond timestamp `t` with a Joda-Time pattern and
  English names, in UTC unless `zone` names another time zone. `t` is a number or a numeric string, and
  its fraction is dropped. Any other `t`, an invalid pattern or an unknown zone makes the result undefined.
- `isNull(x)` is true only for a JSON `null`, `isUndefined(x)` only for a missing field or an
  undefined expression. Neither is ever undefined itself.
- `x IN y` is true when the array `y` holds a value equal to `x` under the equality rules below,
  false otherwise. It is undefined when `x` is undefined or `y` is not an array. `y` may be a
  payload field or an array literal such as `[1, 'a']`.
- An array literal is undefined as a whole when any of its elements is, so a position is never
  silently dropped.
- A select item without `AS` is written under the last segment of its path, or under the function
  name, so `topic()` becomes `topic`.
- With a bare `*`, every payload field is copied first and the other select items are written
  over it. `SELECT *, topic() as topic` on a payload that already has a `topic` field therefore
  yields the MQTT topic, which is what AWS does.
- `* AS x` writes the whole payload document under `x`, beside the other select items, so
  `SELECT * AS payload, topic(2) AS device_id` nests the message instead of copying its fields. A
  JSON array is nested the same way.
- A select item whose value is undefined is left out of the document.
- A missing field, an out of range topic segment, and a function argument that cannot be converted
  are `Undefined`, as in AWS. It spreads: a comparison, `AND`, `OR` or `NOT` with an undefined
  operand is undefined, and a rule fires only when its `WHERE` is true. `endswith(clientToken, 'x')`
  therefore does not fire when the payload has no `clientToken`, and neither does
  `clientToken <> 'x'`.
- JSON `null` is a value, not `Undefined`: it equals only `NULL`, so `clientToken <> 'x'` is true
  when the field is null and undefined when it is missing.
- `=` and `<>` compare two numbers by value, arrays element by element in order, objects by key in
  any order, and anything else by type and value, so operands of different types are simply not
  equal: `level = '3'` is false and `level <> '3'` is true when `level` is the number 3. These
  follow the operator tables in the AWS IoT SQL reference.
- `<`, `<=`, `>` and `>=` convert both operands to a number. A string converts when it looks like
  one (`'10' > 9` is true); any other operand makes the comparison undefined.
- Payload numbers are read exactly, never through a double, so `9007199254740993.0`, `1e-400` and
  `0.30000000000000004` compare as written, at any size or precision, as AWS's Decimal does.
- Number literals may carry an exponent (`1e5`, `1E-3`, `-2.411E247`), and an integer beyond 64
  bits (`99999999999999999999`) is kept exact as a decimal.
- `AND`, `OR` and `NOT` take booleans or the strings `'true'` and `'false'` in any case. Any other
  operand makes the result undefined.
- `startswith` and `endswith` convert numbers, booleans, arrays and objects to their string form
  first. A `null` or undefined argument makes the result undefined.
- String literals use single or double quotes, doubled to escape the quote itself.
- A statement that selects only `*` forwards the published bytes. A statement that reads nothing from
  the payload, such as `SELECT topic(2) AS device_id`, accepts any payload. One that reads it, through
  a field, `* AS x` or `*` beside other items, needs a JSON object, an array or an empty payload. Any
  other payload is logged at DEBUG and the rule does not fire. In an array every field is undefined,
  and `*` beside other items writes the array under `$unknown`. An empty payload is undefined.

Statements outside this grammar are not rejected. They are stored as sent and keep the behavior they
had before Floci evaluated rule SQL: the topic filter is read out of the statement and the rule fires
on every matching topic with the whole payload. Floci logs one WARN naming the rule and the token it
could not parse. Setting `floci.services.iot.rule-sql-strict` to `true`
(`FLOCI_SERVICES_IOT_RULE_SQL_STRICT`) makes `CreateTopicRule` and `ReplaceTopicRule` reject such a
statement with `SqlParseException` instead, the way AWS does. It is `false` by default.

Current limitations:

- Not evaluated: `principal()`, which needs the certificate a device authenticated with and the
  broker does not verify one yet; `traceid()`; `encode()`, `get()`, `get_thing_shadow()` and the
  rest of the AWS function list; arithmetic; array indexing; `CASE`; `SELECT VALUE`; object
  literals; the `SET` clause; `EXISTS` subqueries; and `${}` substitution templates in action
  fields. A rule using any of them takes the unparsed path described above.
- `awsIotSqlVersion` is stored and echoed back but not acted on. The versions differ in how
  `SELECT *` treats arrays, which Floci does not model.
- Less common AWS IoT rule action types are follow-up scope.

Open follow-up scope for phase 7 unless explicitly deferred:

- Basic Ingest topics under `$aws/rules/...`.
- AWS IoT Jobs reserved topics and required job lifecycle behavior.
