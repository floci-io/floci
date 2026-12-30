# AWS Cloud Map

**Protocol:** JSON 1.1
**Header:** `X-Amz-Target: Route53AutoNaming_v20170314.<Action>`
**Endpoint prefix:** `servicediscovery`

Floci emulates the AWS Cloud Map (service discovery) control plane in-process:
namespaces, services, and registered instances are stored as account-aware
domain objects, and discovery queries resolve against that in-memory state.

Asynchronous operations (`CreateHttpNamespace`, `CreatePublicDnsNamespace`,
`CreatePrivateDnsNamespace`, `UpdateHttpNamespace`, `UpdatePublicDnsNamespace`,
`UpdatePrivateDnsNamespace`, `DeleteNamespace`, `UpdateService`, `RegisterInstance`,
`DeregisterInstance`) apply their effect synchronously and return an operation
id. The operation reaches `SUCCESS` immediately by default, so a follow-up
`GetOperation` call returns a completed operation without polling.

Public and private DNS namespaces create a real Route 53 hosted zone named after
the namespace (private zones are associated with the namespace's VPC and region)
and report its id as `HostedZoneId`, so `route53 get-hosted-zone` and
`aws_route53_record` against it work. `DeleteNamespace` deletes the zone with the
namespace; if you added records of your own to the zone, the delete fails with
`HostedZoneNotEmpty` and the namespace is kept. HTTP namespaces have no zone.

A namespace or a service can be named by its id or its ARN wherever a request takes one,
except in the `NAMESPACE_ID` and `SERVICE_ID` filters, which compare ids.

Namespaces, services and operations are kept per account and region, as AWS
keeps them. An operation that names one by id or ARN (`GetNamespace`,
`GetService`, `GetOperation`, `DeleteService`, `RegisterInstance`, the tag
operations and the rest) answers it only in the region it was created in, and
returns `NamespaceNotFound`, `ServiceNotFound`, `OperationNotFound` or
`ResourceNotFoundException` for one created in another region. A record stored
before Floci recorded its region is answered in every region.

CloudFormation uses the stack Region for namespace and service updates, tags,
rollback and deletion. ECS instance cleanup and Service Connect target refresh
use the owning resource's Region. HTTP API private integrations discover only
services in the API's Region; a service ARN from another Region cannot supply
a backend. DNS queries carry no Region and retain the behavior described below.

`ListNamespaces`, `ListServices`, `ListOperations`, and `ListInstances` accept
`MaxResults` from 1 to 100 (default 100) and an opaque `NextToken`. Final and empty collections
omit the token. Tokens are scoped to the action, account, region, and effective
filters; changing the page size while continuing is supported. Invalid or
oversized tokens (over 4096 characters) return `InvalidInput`.

As in AWS, filters apply after selecting each page, so a filtered page can be
empty and still include `NextToken`. Continue until the token is absent.
Namespace filters remain unsupported. Service filtering uses the first
`NAMESPACE_ID` value. Operation filters match values for `STATUS`, `TYPE`,
`NAMESPACE_ID`, and `SERVICE_ID`; filter conditions and unknown names are
ignored. These existing filter limitations are unchanged.

### Updates

`UpdateService` replaces the settings of a service in a DNS namespace. A description, a DNS record
or a health check the request leaves out is deleted, as the API reference describes. Of a DNS record
only the TTL can change, and the type of a health check can't. Any other change, and any update of a
service in an HTTP namespace, fails with `InvalidInput`.

`UpdatePublicDnsNamespace` and `UpdatePrivateDnsNamespace` change the description and the TTL of the
SOA record, in the namespace and in its hosted zone. A member the request leaves out keeps its value.
Each of the three namespace updates takes only a namespace of its own type.

Service attributes are kept with the service and are not returned by `DiscoverInstances`.
`UpdateServiceAttributes` adds to the ones already there, up to 30 per service.

### Custom health

`UpdateInstanceCustomHealthStatus` sets the status of an instance whose service has a
`HealthCheckCustomConfig`, and fails with `CustomHealthNotFound` for any other. AWS waits about 30
seconds before it changes the status. Floci changes it at once. `AWS_INIT_HEALTH_STATUS` on
`RegisterInstance` sets the first status, `HEALTHY` when absent. Registering an instance again starts
from that status, as AWS replaces its health check.

### DNS resolution

For a querying workload with a known VPC, private namespace answers require an
association with the namespace's backing Route 53 zone. Additional associations
and their removal take effect on subsequent queries. An unrelated known VPC cannot
read private registrations. Callers without a known VPC retain unscoped private
answers for compatibility. Conflicting runtime identities return DNS REFUSED
before any record lookup or forwarding. The most specific visible private zone wins, and its
negative answers do not fall back to a public namespace.

A DNS namespace is answerable, not just storable. Floci's embedded DNS server
resolves `<service>.<namespace>` to the `AWS_INSTANCE_IPV4` of the instances
registered under that service, one A record each, so a container that uses Floci
as its resolver reaches its peers by name. Instances registered directly through
`RegisterInstance` and instances an ECS service registers through its
`serviceRegistries` resolve the same way.

Which instances answer follows Route 53: the healthy ones while any instance is
healthy, and all of them when none is, so a service whose instances have all gone
unhealthy still resolves rather than disappearing from DNS. `MULTIVALUE` returns up to
eight instances; `WEIGHTED` returns one randomly selected instance, with equal weights.
Names inside a DNS namespace stay local when no instance has a usable address:
the resolver answers negatively instead of forwarding them to upstream DNS.
An absent service name receives NXDOMAIN; a service with registered instances
and only other record types receives NOERROR with no A answers. DNS service
names are unique without regard to case, as in AWS Cloud Map.

A and AAAA records use `AWS_INSTANCE_IPV4` and `AWS_INSTANCE_IPV6`, respectively,
and carry the TTL of the corresponding `DnsConfig.DnsRecords` entry. CNAME services
answer with `AWS_INSTANCE_CNAME`, including when queried for A or AAAA. SRV queries
return priority 1, weight 1, `AWS_INSTANCE_PORT`, and
`<InstanceId>.<service>.<namespace>`. The SRV target also answers A and/or AAAA
queries when those address attributes are registered, using the SRV TTL. The SRV
service name itself has no address answer. Floci uses a 60-second fallback for older stored services without a
usable A record TTL.
New `CreateService` requests reject TTL values outside AWS's 0 to 2147483647
range. Names owned by Floci's embedded DNS server also use 60 seconds.

SRV registrations must produce an encodable DNS target: ASCII labels of at most
63 bytes and a full name of at most 253 characters. Floci returns `InvalidInput`
before storing an unencodable target, rather than accepting a registration that
cannot resolve. The API's general 64-character instance identifier limit is not
a guarantee that an identifier can be used as a single DNS label; non-SRV
registrations are unaffected. This early validation is an emulator behavior,
not a verified claim about AWS's error timing. Older mixed A/CNAME configurations
still resolve their explicitly configured A records.

UDP replies respect the legacy 512-byte limit or the client's EDNS payload size,
capped at 4096 bytes. Oversized answers are truncated at whole-record boundaries
and carry the DNS truncation flag. The embedded server remains UDP-only; TCP
retry is not implemented.

`HTTP` namespaces do not resolve, matching AWS, where they are reachable only
through `DiscoverInstances`.

When Floci itself runs in Docker, the containers it launches resolve these names
through it, and publishing the Floci container's port 53/udp lets the host's
resolver use it too. When Floci runs natively, the containers it launches resolve
them through a listener on the Docker bridge, which needs a Linux host and
permission to bind port 53, and the host's own resolver can be pointed at a
listener on `127.0.0.1` set with `FLOCI_DNS_HOST_PORT`. See
[DNS](../configuration/environment-variables.md#dns) for both.

## Supported Operations

| Operation | Notes |
|-----------|-------|
| `CreateHttpNamespace` | Creates an `HTTP` namespace; returns an operation id |
| `CreatePublicDnsNamespace` | Creates a `DNS_PUBLIC` namespace and a public Route 53 hosted zone, reported as `HostedZoneId` |
| `CreatePrivateDnsNamespace` | Creates a `DNS_PRIVATE` namespace and a private Route 53 hosted zone associated with `Vpc` (required), reported as `HostedZoneId` |
| `GetNamespace` | Returns a namespace by `Id` |
| `ListNamespaces` | Lists namespaces in the current region |
| `UpdateHttpNamespace` | Changes the description of an `HTTP` namespace |
| `UpdatePublicDnsNamespace` | Changes the description and the SOA TTL of a `DNS_PUBLIC` namespace |
| `UpdatePrivateDnsNamespace` | Changes the description and the SOA TTL of a `DNS_PRIVATE` namespace |
| `DeleteNamespace` | Deletes an empty namespace and its hosted zone; fails with `ResourceInUse` if it still has services, `HostedZoneNotEmpty` if the zone holds records you added |
| `CreateService` | Creates a service (optionally under a namespace), tracks revision and instance count |
| `GetService` | Returns a service by `Id` |
| `ListServices` | Lists services, optionally filtered by `NamespaceId` |
| `UpdateService` | Replaces the description, DNS record TTLs and health check of a service in a DNS namespace |
| `GetServiceAttributes` | Returns the attributes of a service |
| `UpdateServiceAttributes` | Adds or replaces attributes of a service |
| `DeleteServiceAttributes` | Removes attributes of a service by key |
| `DeleteService` | Deletes a service with no instances; fails with `ResourceInUse` otherwise |
| `RegisterInstance` | Registers an instance under a service; requires `InstanceId` and `Attributes`, bumps service revision |
| `DeregisterInstance` | Removes a registered instance and bumps service revision |
| `GetInstance` | Returns a registered instance by `ServiceId` and `InstanceId` |
| `ListInstances` | Lists instances registered under a service |
| `GetInstancesHealthStatus` | Returns health status keyed by instance id, with optional `Instances` filter |
| `UpdateInstanceCustomHealthStatus` | Sets an instance `HEALTHY` or `UNHEALTHY` when its service has a custom health check |
| `DiscoverInstances` | Resolves instances by `NamespaceName` + `ServiceName`, with `HealthStatus` and `QueryParameters` filtering |
| `DiscoverInstancesRevision` | Returns the current revision for a discovered service |
| `GetOperation` | Returns an operation by `Id` |
| `ListOperations` | Lists operations with optional `STATUS`, `TYPE`, `NAMESPACE_ID`, and `SERVICE_ID` filters |
| `TagResource` | Adds tags to a namespace or service ARN |
| `UntagResource` | Removes tag keys from a namespace or service ARN |
| `ListTagsForResource` | Lists tags for a namespace or service ARN |

`DiscoverInstances` supports the `HEALTHY`, `UNHEALTHY`, `HEALTHY_OR_ELSE_ALL`,
and `ALL` health filters, and matches instances whose attributes contain every
key/value pair supplied in `QueryParameters`. If any of those also match every pair in
`OptionalParameters`, only they are returned; otherwise `OptionalParameters` is ignored.

## CloudFormation

Floci provisions these resource types:

- `AWS::ServiceDiscovery::HttpNamespace`
- `AWS::ServiceDiscovery::PrivateDnsNamespace`
- `AWS::ServiceDiscovery::PublicDnsNamespace`
- `AWS::ServiceDiscovery::Service`

`Ref` returns the namespace or service id. `Fn::GetAtt` exposes `Id` and `Arn` on all of them,
`HostedZoneId` on a DNS namespace, and `Name` on a service.

`Description`, `DnsConfig`, `HealthCheckConfig`, and `Tags` update in place and keep the id. Only
the TTLs in `DnsConfig` can change, as on AWS: an update that changes anything else in it, such as
the record types or `RoutingPolicy`, fails with `InvalidInput`. A change to a createOnly property
(`Name`, and `Vpc` on a private DNS namespace; `Name`, `NamespaceId`, `Type`, or
`HealthCheckCustomConfig` on a service) replaces the resource: the new one is created and the old
one is deleted once the stack update completes. As on AWS, a replacement that keeps the same name
fails, since the name is still taken.

`ServiceAttributes` and `Properties.DnsProperties.SOA` are accepted but ignored.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDMAP_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CLOUDMAP_OPERATION_COMPLETION_DELAY_SECONDS` | `0` | Delay before an async operation transitions from `PENDING` to `SUCCESS`; `0` completes immediately |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

aws servicediscovery create-http-namespace --name floci-demo

aws servicediscovery list-namespaces

aws servicediscovery create-service \
  --name backend \
  --namespace-id ns-xxxxxxxxxxxxxxxxxxxx

aws servicediscovery register-instance \
  --service-id srv-xxxxxxxxxxxxxxxxxxxx \
  --instance-id i-0123456789 \
  --attributes AWS_INSTANCE_IPV4=10.0.0.10

aws servicediscovery discover-instances \
  --namespace-name floci-demo \
  --service-name backend
```

```python
import boto3

client = boto3.client(
    "servicediscovery",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)

ns = client.create_http_namespace(Name="floci-demo")
client.get_operation(OperationId=ns["OperationId"])  # Status == "SUCCESS"

namespace_id = client.list_namespaces()["Namespaces"][0]["Id"]
service = client.create_service(Name="backend", NamespaceId=namespace_id)

client.register_instance(
    ServiceId=service["Service"]["Id"],
    InstanceId="i-0123456789",
    Attributes={"AWS_INSTANCE_IPV4": "10.0.0.10"},
)

found = client.discover_instances(NamespaceName="floci-demo", ServiceName="backend")
print(found["Instances"])
```

## Related Docs

- [Services overview](index.md)
- [Route53](route53.md)
- [AWS CLI & SDK setup](../getting-started/aws-setup.md)
- [Environment variables](../configuration/environment-variables.md)

## Out of Scope

- Route 53 record sets managed by Cloud Map. A namespace's hosted zone exists, but instances are answered from Cloud Map state rather than written into it as records.
- Route 53 health checks backing `HealthCheckConfig` (custom health status is stored, not actively probed).
- `AWS_EC2_INSTANCE_ID` on `RegisterInstance`. It is stored as given and does not fill in `AWS_INSTANCE_IPV4`.
- `Properties.DnsProperties.SOA` on the create operations. A new namespace reports an SOA TTL of 15 until an update sets one.
- Cross-region namespace and service discovery. A DNS query carries no region, so a name resolves through whichever namespace copy holds instances.
