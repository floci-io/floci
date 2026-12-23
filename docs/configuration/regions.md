# Regions and isolation

One Floci instance can serve requests for different AWS Regions. Set the Region on each
SDK or CLI client, even when every client uses the same Floci endpoint. Accepting a Region
and isolating a service's state are separate capabilities; service-specific boundaries and
known limitations are described below.

## Selecting a Region

For signed management requests, Floci reads the Region from the request's credential scope.
An endpoint override such as `http://localhost:4566` changes where the request goes, while the
client's Region selects the Region the request addresses.

`FLOCI_DEFAULT_REGION` supplies the fallback for requests that carry no Region and for work
outside a request context. Its default is `us-east-1`. Selected data-plane routes resolve the
Region from the resource or a supported regional hostname; consult the service's guide for
those routes. Setting a regional-looking hostname does not select a Region for every API.

For example, these clients address different SSM parameter namespaces through one listener:

```bash
aws --endpoint-url http://localhost:4566 --region us-east-1 \
  ssm put-parameter --name /example/region --type String --value east
aws --endpoint-url http://localhost:4566 --region eu-west-1 \
  ssm put-parameter --name /example/region --type String --value europe
aws --endpoint-url http://localhost:4566 --region us-east-1 \
  ssm get-parameter --name /example/region --query Parameter.Value
# "east"
aws --endpoint-url http://localhost:4566 --region eu-west-1 \
  ssm get-parameter --name /example/region --query Parameter.Value
# "europe"
```

The example uses the same credentials for both clients. Account selection is independent of
Region selection; see [Multi-Account Isolation](./multi-account.md). Delete the example
parameter in each Region when finished.

## Regions, partitions and resource locations

A Region also determines the request's AWS partition, so a client configured for `cn-north-1`
uses the China partition even when Floci's default Region is commercial. Published Regions,
partition patterns, global pseudo-regions, strict service availability and custom Region
labels are documented in [AWS Partitions](./partitions.md).

The boundary depends on the resource:

| Resource behavior | What to expect |
| --- | --- |
| Regional resources | A resource is addressed in its Region. For example, the same SSM parameter name can hold different values in two Regions. |
| Global resources | Changing the client Region does not necessarily select a different resource. IAM identities and CloudWatch dashboards have global semantics; use their service-specific account scope. |
| Resource-homed endpoints | A resource can determine the Region used to serve a request. S3 buckets have a home Region and [Region redirects](../services/s3.md#region-redirects). |
| Cross-Region operations | A copy, replication or delivery operation needs its own implementation and validation. Regional storage alone does not imply that every cross-Region feature is supported. |

A regionless ARN does not by itself establish a storage boundary. Check the relevant
[service guide](../services/index.md) for supported operations and intentional global behavior.

## Background work and integrations

Background workers and cross-service integrations need the account and Region of the resource
they act on. Setting `FLOCI_DEFAULT_REGION` does not move existing resources or make an
integration's target belong to that Region. In particular, validate both resource creation
and the integration that later reads, updates or delivers to it.

## Persistent state

Keep the account, Region and storage configuration with your persisted data. Services using
Floci's shared regional storage view read older, unprefixed records in the configured default
Region. Other migrated services can recover a record's Region from its stored ARN. Changing
the default Region is not a general data-migration mechanism.

See [Storage Modes](./storage.md) for persistence and restart behavior.

## Known limitations

- **SSO OIDC:** registered clients, device authorizations, authorization codes and token sessions
  are not Region-scoped. Unsigned calls and the browser flow do not currently preserve a
  per-flow Region selector. Changing the SDK Region does not create an independent OIDC store.
- **Cloud Map integrations:** some CloudFormation, ECS service-discovery cleanup and HTTP API
  integration paths still use lookups without a Region. Regional Cloud Map API behavior does
  not establish isolation for all of those callers.
- **Custom Region labels:** with `FLOCI_PARTITIONS_ALLOW_UNKNOWN_REGIONS=true`, services using
  the shared regional storage view can interpret an unrecognized Region prefix as an older
  unprefixed key. Default-Region listings and all-Region worker attribution can then include
  custom-Region state. Published Regions and labels admitted by a published Region pattern
  do not have this particular ambiguity.
- **SQS targets in EventBridge and Pipes:** those delivery paths still pass the caller's Region
  to SQS. Cross-Region target routing is not complete.

These are named limitations, not an exhaustive audit of every service and sub-resource.
The [Service Matrix](../services/index.md) and each service guide describe the implemented
surface; they do not provide an all-service isolation percentage.
