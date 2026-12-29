# Route53

Route53 emulation supporting hosted zones, reusable delegation sets, resource record sets, health checks, change tracking, and tagging. Private hosted zones provide embedded DNS resolution for cluster containers such as EKS and workloads wired to Floci's embedded DNS server.

## Supported Operations

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateReusableDelegationSet` | `POST /2013-04-01/delegationset`. Optionally promotes an existing public zone with `HostedZoneId`. |
| `GetReusableDelegationSet` | `GET /2013-04-01/delegationset/{Id}` |
| `DeleteReusableDelegationSet` | `DELETE /2013-04-01/delegationset/{Id}`. Refuses to delete a set in use by a zone. |
| `ListReusableDelegationSets` | `GET /2013-04-01/delegationset`. Paginates with `marker` / `maxitems`. |
| `CreateHostedZone` | `POST /2013-04-01/hostedzone`. A `<VPC>` element in the request creates a private zone and records the first VPC association. |
| `GetHostedZone` | `GET /2013-04-01/hostedzone/{Id}`. Private zones include their `<VPCs>` list. |
| `UpdateHostedZoneComment` | `POST /2013-04-01/hostedzone/{Id}` |
| `DeleteHostedZone` | `DELETE /2013-04-01/hostedzone/{Id}` |
| `ListHostedZones` | `GET /2013-04-01/hostedzone` |
| `ListHostedZonesByName` | `GET /2013-04-01/hostedzonesbyname` |
| `AssociateVPCWithHostedZone` | `POST /2013-04-01/hostedzone/{Id}/associatevpc`. Private zones only; cross-account associations require prior authorization. |
| `DisassociateVPCFromHostedZone` | `POST /2013-04-01/hostedzone/{Id}/disassociatevpc`. Refuses to remove the last association (`LastVPCAssociation`). |
| `CreateVPCAssociationAuthorization` | `POST /2013-04-01/hostedzone/{Id}/authorizevpcassociation`. Must be called by the hosted-zone owner. |
| `DeleteVPCAssociationAuthorization` | `POST /2013-04-01/hostedzone/{Id}/deauthorizevpcassociation`. Must be called by the hosted-zone owner; success has an empty response body. |
| `ListVPCAssociationAuthorizations` | `GET /2013-04-01/hostedzone/{Id}/authorizevpcassociation`. Paginates with `maxresults` / `nexttoken`. |
| `ListHostedZonesByVPC` | `GET /2013-04-01/hostedzonesbyvpc?vpcid=…&vpcregion=…`. Paginates with `maxitems` / `nexttoken`. |
| `GetHostedZoneCount` | `GET /2013-04-01/hostedzonecount` |
| `ChangeResourceRecordSets` | `POST /2013-04-01/hostedzone/{Id}/rrset` |
| `ListResourceRecordSets` | `GET /2013-04-01/hostedzone/{Id}/rrset`. Paginates with `maxitems` and resumes with `name` / `type` / `identifier`; a page cut inside one name and type answers with `NextRecordIdentifier`. A `type` given without a `name`, or a `maxitems` below 1, is refused with `InvalidInput`. |
| `GetChange` | `GET /2013-04-01/change/{Id}` |
| `CreateHealthCheck` | `POST /2013-04-01/healthcheck` |
| `GetHealthCheck` | `GET /2013-04-01/healthcheck/{HealthCheckId}` |
| `DeleteHealthCheck` | `DELETE /2013-04-01/healthcheck/{HealthCheckId}` |
| `ListHealthChecks` | `GET /2013-04-01/healthcheck` |
| `UpdateHealthCheck` | `POST /2013-04-01/healthcheck/{HealthCheckId}` |
| `GetHealthCheckCount` | `GET /2013-04-01/healthcheckcount` |
| `CreateCidrCollection` | `POST /2013-04-01/cidrcollection`. A repeated name and `CallerReference` answers with the existing collection. |
| `ChangeCidrCollection` | `POST /2013-04-01/cidrcollection/{CidrCollectionId}`. Makes up to 100 changes or none, against `CollectionVersion` when given. |
| `DeleteCidrCollection` | `DELETE /2013-04-01/cidrcollection/{CidrCollectionId}`. Refuses a collection that holds a location or that a record set names. |
| `ListCidrCollections` | `GET /2013-04-01/cidrcollection`. Paginates with `maxresults` / `nexttoken`. |
| `ListCidrLocations` | `GET /2013-04-01/cidrcollection/{CidrCollectionId}`. Paginates with `maxresults` / `nexttoken`. |
| `ListCidrBlocks` | `GET /2013-04-01/cidrcollection/{CidrCollectionId}/cidrblocks`. Filters by `location`; paginates with `maxresults` / `nexttoken`. |
| `ListTagsForResource` | `GET /2013-04-01/tags/{ResourceType}/{ResourceId}` |
| `ListTagsForResources` | `POST /2013-04-01/tags/{ResourceType}` |
| `ChangeTagsForResource` | `POST /2013-04-01/tags/{ResourceType}/{ResourceId}` |
| `GetAccountLimit` | `GET /2013-04-01/accountlimit/{Type}` |
| `GetHealthCheckStatus` | `GET /2013-04-01/healthcheck/{HealthCheckId}/status` |
| `GetDNSSEC` | `GET /2013-04-01/hostedzone/{Id}/dnssec`. Always reports signing as `NOT_SIGNING`. |
| `GetHostedZoneLimit` | `GET /2013-04-01/hostedzonelimit/{HostedZoneId}/{Type}` |
<!-- floci:actions:end -->

## Behavior

- All changes return status `INSYNC` immediately (no async propagation simulation).
- Every new hosted zone automatically gets SOA and NS records at the zone apex. These records cannot be deleted.
- `DeleteHostedZone` fails with `HostedZoneNotEmpty` if the zone contains records other than the apex SOA and NS.
- `ChangeResourceRecordSets` validates all changes atomically before applying any.
- Supported change actions: `CREATE`, `UPSERT`, `DELETE`.
- Alias deletion treats target DNS names without regard to ASCII letter case and accepts an optional trailing dot. The target hosted-zone ID, health-evaluation setting, and other record values must still match; a rejected change batch does not apply its other changes.
- Hosted zone IDs are returned with the `/hostedzone/` prefix in XML responses (e.g. `/hostedzone/Z1PA6795UKMFR9`). The AWS SDK strips this prefix client-side.
- Health check IDs are plain UUIDs without a prefix.
- `CreateHealthCheck` with a `CallerReference` already in use returns that health check when the settings match, so an SDK retry succeeds, and fails with `HealthCheckAlreadyExists` when they differ. A deleted health check's reference can be reused at once; AWS keeps refusing it for some days.
- A CIDR collection takes IPv4 blocks from /1 to /24 and IPv6 blocks from /1 to /48 without host bits. A block belongs to one location, and a location exists while it holds a block. AWS's default quotas of 5 collections per account and 1000 blocks per collection are not enforced.
- A record set with a `CidrRoutingConfig` must name a `SetIdentifier`, an existing collection and one of its locations, or `*` for the default location. Record sets of the same name and type are either all routed by CIDR, through the same collection, or none is, and a private hosted zone takes none. Floci stores and lists these record sets, but its DNS server does not choose an answer by the client's address: it refuses such a query, as it does for every other routing policy.
- Tags are supported for both `hostedzone` and `healthcheck` resource types.
- A hosted zone is private when `CreateHostedZone` carries a `<VPC>` element; `HostedZoneConfig.PrivateZone` is response-only.
- `AssociateVPCWithHostedZone` rejects public zones with `PublicZoneVPCAssociation`, and `DisassociateVPCFromHostedZone` rejects removing the last VPC with `LastVPCAssociation`.
- Associating a VPC that is already attached to another zone with the same name fails with `ConflictingDomainExists`.
- Cross-account association follows the Route 53 authorization lifecycle: the hosted-zone owner authorizes the VPC, the VPC account associates it, and the hosted-zone owner can then delete the authorization without removing the association.
- A cross-account association without a matching authorization fails with `NotAuthorizedException`.
- Private hosted zones support up to 300 VPC associations and up to 1000 outstanding cross-account VPC association authorizations, matching the documented Route 53 default quotas.
- Set `FLOCI_SERVICES_ROUTE53_VPC_ASSOCIATION_CONTROL_PLANE_DELAY_MS` above `0` to emulate a short in-flight control-plane window for retry testing. During that window, a subsequent `AssociateVPCWithHostedZone` for the same hosted zone returns `PriorRequestNotComplete`; overlapping create/delete authorization requests return `ConcurrentModification`. These are the retryable overlap errors documented by Route 53 for those operations.

## Private Hosted Zone DNS Resolution

Floci resolves private hosted zone DNS records directly through its embedded DNS server on port 53. Cluster containers (such as EKS k3s containers) and workloads wired to embedded DNS automatically query Floci as their primary resolver.

- **Workload Origins**: EC2 uses its runtime metadata address registrations, including address reconciliation and removal. ECS `awsvpc` tasks register their actual container or shared-namespace addresses and revoke them on failed launch, stop, and cleanup. Bridge and host tasks use the VPC of their registered, running EC2 container instance when that instance resolves in the task account and region. DNS lookup does not inspect Docker. A workload without a known VPC does not borrow a default VPC. Conflicting runtime origins return DNS REFUSED before record lookup or forwarding, rather than using the unknown-caller fallback.
- **Record Types**: Resolves IPv4 `A` records (including `CNAME` and `ALIAS` target chasing across private zones, EC2 internal names, and external hostnames). A target that is one of Floci's own names, under `localhost.floci.io`, `localhost.localstack.cloud`, `FLOCI_HOSTNAME` or a `FLOCI_DNS_EXTRA_SUFFIXES` suffix, resolves to Floci's container IP, the address the embedded DNS server answers that name with. When a private CNAME targets a public hostname, Floci resolves the target addresses off the event loop so container stub resolvers succeed. Multiple values are returned as separate answers. Simple private `SRV` record sets also resolve, preserving each value's priority, weight (including zero), port, target, and the record set TTL. The target `.` encodes an unavailable service. Malformed SRV values and SRV sets requiring routing policies or health evaluation return REFUSED; SRV CNAME chasing is not implemented.
- **TTL and Negative Answers**: Answers carry the record set's `TTL`. A chased `CNAME` chain is flattened to `A` records, so it answers with the shortest TTL in the chain; an alias answers with its target's TTL, and an alias or `CNAME` to a name outside the private zones answers with at most 60 seconds, since Floci cannot see that target's TTL. A name absent from the zone receives NXDOMAIN; a name that exists without the requested record type (only `TXT`, for example, or only records beneath it) receives NOERROR with no answers. A private `CNAME` chain preserves that distinction from its target, including after the target is created or deleted. A wildcard record such as `*.example.internal` answers only when neither the name nor an ancestor closer than the wildcard exists, so a record at `api.team.example.internal` keeps the wildcard from answering for `team.example.internal` or anything beneath it.
- **Zone Visibility and Fallthrough**: The querying managed workload identifies the caller account, region and VPC. Private answers, including aliases and CNAMEs, use only zones associated with that VPC. Association filtering happens before choosing the most specific zone. An identified but unassociated caller uses public DNS. Callers without a known VPC retain unscoped private-zone and Cloud Map answers for compatibility, without borrowing a default VPC; an associated private zone with no matching record answers negatively without falling back to public records. Association and disassociation changes apply to subsequent queries. Cloud Map uses the same backing-zone visibility rules.
- **Resolver Rule Precedence**: A Route 53 Resolver rule associated with the querying container's VPC takes precedence over a private hosted zone that matches the same name, as it does in AWS: the query is forwarded to the rule's targets instead of answered from the zone. See [Route 53 Resolver](route53resolver.md#resolver-rules-and-dns-resolution).
- **Zero-Restart Propagation**: Record changes via `ChangeResourceRecordSets` take effect immediately without restarts.
- **Kubernetes and external-dns Compatibility**: In-cluster controllers like `external-dns` provisioning Route 53 private records for Services or Ingresses are immediately resolvable.

## Public Authoritative DNS

The same embedded UDP server serves stored public `A`, `AAAA`, `TXT`, `NS`, and `SOA` records with authoritative answers and their configured TTLs. Address records preserve every value in the selected simple record set. DNS clients must be able to reach Floci on UDP port 53. The HTTP endpoint published by Testcontainers wrappers does not publish this UDP listener. Host clients need an explicit UDP port mapping; containers on the same network can query Floci's container address directly.

For a Docker host client, publish UDP separately from HTTP on loopback, for example `-p 127.0.0.1:5353:53/udp`, then query `dig @127.0.0.1 -p 5353 example.com TXT`. Configure the equivalent loopback UDP binding explicitly when using a Testcontainers wrapper; its standard HTTP port mapping is insufficient.

The longest matching public zone answers. Missing names return NXDOMAIN; existing names without the requested supported type return NOERROR with no answers. Both include the zone SOA with the smaller of its TTL and minimum field for negative caching. Address queries under an emulator suffix are an exception, described below. Changes and deletes affect DNS through the same stored record sets as the Route 53 API.

Simple public `A` aliases to stored Application Load Balancers resolve to the receiving DNS listener's IPv4 address with a 60-second TTL, including the loopback address when only the native host listener is enabled. The target DNS name and canonical hosted-zone ID must match exactly one stored load balancer, including when the zone and balancer have different owners. Names are case-insensitive and accept the load balancer's `dualstack.` prefix. An `AAAA` alias to a valid target returns NOERROR without addresses because this listener has no IPv6 address. Deleted, ambiguous, unsupported, and mismatched targets return REFUSED without recursive DNS, except under an emulator suffix as described below.

Simple public `A` aliases to a regional API Gateway custom domain resolve the same way: the target DNS name must be one stored domain's `regionalDomainName` (`<domain>.regional.local`) and the hosted-zone ID its `regionalHostedZoneId`. API Gateway then routes a request by its `Host` header, the custom domain name.

A single simple ALB alias resolves with either `EvaluateTargetHealth` setting. Route 53 still answers when all records are unhealthy, so the setting does not change the answer when there is only one record.

This provides DNS answers; routing an alias hostname through an ALB's HTTP or TLS listener is a separate data-plane capability. Other public alias target types, CNAME chasing, health-based or weighted record selection, and delegation referrals are not implemented. Queries for supported types that require these features, ambiguous duplicate public zones, or malformed stored records return REFUSED without claiming authority. UDP responses honor legacy/EDNS size limits and set truncation when necessary; TCP fallback is not implemented.

An `A` or `AAAA` query for a name under an emulator suffix (`localhost.floci.io`, `localhost.localstack.cloud`, `FLOCI_HOSTNAME`, a `FLOCI_DNS_EXTRA_SUFFIXES` suffix, or, with `FLOCI_DNS_SPOOF_AWS_ENDPOINTS`, every AWS partition's suffix such as `amazonaws.com`) gets the emulator-name answer whatever a public zone answers there: Floci's address for `A`, and NOERROR without addresses for `AAAA`. This holds for a zone named like the suffix, below it or above it, and for every answer the zone has for the name: its address records and aliases, NOERROR without data at its apex, at an empty non-terminal or at a name holding only other types, NXDOMAIN, and REFUSED. AWS does the same: a public zone named like an endpoint domain, such as `s3.eu-west-1.amazonaws.com`, changes no address answer under it. A name there that one of Floci's own services answers, such as an RDS endpoint served in its VPC, keeps that service's answer. An alias there gets Floci's answer too, whatever its target, a load balancer with [addresses in a VPC](elb.md#addresses-in-a-vpc) included: that load balancer's nodes are reached through its own DNS name, which Elastic Load Balancing answers before any public zone. A zone named `localhost.floci.io` therefore leaves Floci's own names resolvable, its own hostname included, and a Cognito custom domain aliased to its CloudFront distribution in such a zone resolves to Floci. On AWS, a client asking the zone's own name servers still gets the zone's records; Floci is both the resolver and those name servers, so a client asking Floci directly, such as `dig @127.0.0.1 -p 5353`, gets Floci's answer too. `TXT`, `NS`, and `SOA` queries keep the zone's answers, and a query with more than one question, a class other than IN, or a non-standard opcode or flag stays REFUSED. Other query types retain the existing emulator-name and upstream resolution paths. Private-zone and VPC forwarding-rule precedence remains unchanged.

## Default Nameservers

For a public hosted zone, CloudFormation's `Fn::GetAtt` returns `NameServers` as a list of DNS names. A custom resource can use that list directly as a property. [CloudFormation hosted zone attributes](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-route53-hostedzone.html#aws-resource-route53-hostedzone-return-values)

By default, new public zones without a reusable delegation set and new standalone reusable sets receive four nameservers shaped like `ns-2048.awsdns-64.com`. Floci derives their numbers from each resource ID and uses the `org`, `net`, `com`, and `co.uk` TLDs. An occasional server name can overlap between resources, as with Route 53. With no explicit nameserver overrides, private zones keep these names:

```
ns-1.awsdns-01.org
ns-2.awsdns-02.net
ns-3.awsdns-03.com
ns-4.awsdns-04.co.uk
```

Set any `floci.services.route53.default-nameserver*` value to use that exact name for its slot in new zones without a reusable set and in new standalone sets, including when the configured value equals the former default shown above. Zones using a reusable set keep that set's names. A configured name can have or omit its final dot. The delegation set lists names without the final dot, as Route 53 does. A new zone's apex NS records, and the primary server named in its SOA record (the first nameserver), use the fully qualified form with the dot.

For zones without a reusable delegation set, both the assigned servers returned by `CreateHostedZone` and `GetHostedZone` and the apex NS and SOA records remain stable after the configuration changes. Update the records with an `UPSERT` change if needed.

## Reusable Delegation Sets

`CreateReusableDelegationSet`, `GetReusableDelegationSet`, `ListReusableDelegationSets`, and `DeleteReusableDelegationSet` implement the APIs used by the `aws_route53_delegation_set` Terraform resource. Sets are owned by the calling account and shared across regions. A duplicate live `CallerReference` returns `DelegationSetAlreadyCreated`. Listing uses `marker` / `maxitems`, returns at most 100 sets, and identifies the first set of the next page with `NextMarker`.

The four delegation-set operations honor IAM policies when enforcement is enabled. Get and delete authorize the selected set's global ARN; create and list require wildcard resources.

Pass `delegationsetid` to `ListHostedZones` to filter by a reusable set before pagination. An unknown set, including one owned by another account, returns `NoSuchDelegationSet`.

Pass `DelegationSetId` to `CreateHostedZone` to reuse a set. The create/get responses include its ID, caller reference, and name servers; the new zone's apex NS records and SOA primary server use those same servers. Passing `HostedZoneId` to `CreateReusableDelegationSet` marks an existing public zone's delegation set as reusable. Private zones cannot use reusable sets. Deleting a set associated with any hosted zone returns `DelegationSetInUse`; delete its zones first. The default quotas are 100 sets per account and 100 hosted zones per set.

A new standalone set keeps its assigned four nameservers. Promotion reuses the zone's original assignment, even after configuration or apex NS changes. Older stored zones without a separate assignment recover it from their four apex NS entries, falling back to current settings when those entries are unavailable. Its servers and zone associations persist through the configured Route53 storage backend and remain stable after configuration changes. Requests selecting a reusable set reject equal, parent, or child public-zone names only when they share a nameserver with an existing public zone (`ConflictingDomainExists`). Sibling domains can share a set. This feature manages delegation metadata and apex records; public DNS delegation referrals remain unsupported.

```bash
set_id=$(aws route53 create-reusable-delegation-set \
  --caller-reference local-delegation --query DelegationSet.Id --output text)
aws route53 create-hosted-zone \
  --name first.example.com --caller-reference first-zone \
  --delegation-set-id "$set_id"
aws route53 create-hosted-zone \
  --name second.example.com --caller-reference second-zone \
  --delegation-set-id "$set_id"
```

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ROUTE53_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_ROUTE53_DEFAULT_NAMESERVER1` | unset | Exact override for the first assigned nameserver |
| `FLOCI_SERVICES_ROUTE53_DEFAULT_NAMESERVER2` | unset | Exact override for the second assigned nameserver |
| `FLOCI_SERVICES_ROUTE53_DEFAULT_NAMESERVER3` | unset | Exact override for the third assigned nameserver |
| `FLOCI_SERVICES_ROUTE53_DEFAULT_NAMESERVER4` | unset | Exact override for the fourth assigned nameserver |
| `FLOCI_SERVICES_ROUTE53_VPC_ASSOCIATION_CONTROL_PLANE_DELAY_MS` | `0` | Optional VPC association/auth processing window used to reproduce documented retryable overlap errors |

## CLI Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a hosted zone
aws route53 create-hosted-zone \
  --name example.com \
  --caller-reference "$(date +%s)"

# List hosted zones
aws route53 list-hosted-zones

# Add an A record
aws route53 change-resource-record-sets \
  --hosted-zone-id Z1PA6795UKMFR9 \
  --change-batch '{
    "Changes": [{
      "Action": "CREATE",
      "ResourceRecordSet": {
        "Name": "www.example.com.",
        "Type": "A",
        "TTL": 300,
        "ResourceRecords": [{"Value": "1.2.3.4"}]
      }
    }]
  }'

# List records
aws route53 list-resource-record-sets --hosted-zone-id Z1PA6795UKMFR9

# Create a health check
aws route53 create-health-check \
  --caller-reference "hc-$(date +%s)" \
  --health-check-config '{
    "Type": "HTTPS",
    "FullyQualifiedDomainName": "example.com",
    "Port": 443,
    "ResourcePath": "/health"
  }'

# Create a private hosted zone attached to a VPC
aws route53 create-hosted-zone \
  --name internal.example.com \
  --caller-reference "$(date +%s)" \
  --vpc VPCRegion=us-east-1,VPCId=vpc-0123456789abcdef0

# Attach a second VPC to the private zone
aws route53 associate-vpc-with-hosted-zone \
  --hosted-zone-id Z1PA6795UKMFR9 \
  --vpc VPCRegion=us-east-1,VPCId=vpc-0fedcba9876543210

# List the private zones attached to a VPC
aws route53 list-hosted-zones-by-vpc \
  --vpc-id vpc-0fedcba9876543210 --vpc-region us-east-1

# Detach a VPC (the last association cannot be removed)
aws route53 disassociate-vpc-from-hosted-zone \
  --hosted-zone-id Z1PA6795UKMFR9 \
  --vpc VPCRegion=us-east-1,VPCId=vpc-0fedcba9876543210

# Delete a hosted zone
aws route53 delete-hosted-zone --id Z1PA6795UKMFR9
```

Record names in change batches are stored with lowercase ASCII letters and a trailing dot.
As the [DNS domain name format](https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/DomainNameFormat.html)
describes, a letter given as an octal escape code (`\101`) is stored as that lowercase letter, and every
character other than a to z, 0 to 9, hyphen, underscore, `*` and the dots between labels as its escape code, so
`\101.example.com` and `a.example.com` name one record. Only the `Name`, `Type` and `Action` a record set or
change holds directly are read, and a second copy of any element a change or record set holds once is refused
with `InvalidInput`.
CREATE, UPSERT, and DELETE use that name identity while keeping the record type and
routing set identifier distinct. A case-only CloudFormation record-name update retains
the record. DELETE still requires matching record values and routing properties.

## Not Supported (Phase 2)

- Traffic policies and traffic policy instances
- Query logging configs
- DNSSEC (key signing keys, enabling/disabling)
- `TestDNSAnswer`
- Public authoritative record types other than simple A, AAAA, TXT, NS, and SOA; alias targets other than Application Load Balancers and regional API Gateway custom domains, alias data-plane routing, routing policies, delegation referrals, and DNS-over-TCP
