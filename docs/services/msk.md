# MSK (Managed Streaming for Kafka)

**Protocol:** REST-JSON
**Endpoint:** `http://localhost:4566/`

Floci emulates Amazon MSK by orchestrating **Redpanda** containers. This provides high compatibility with the Kafka API while maintaining a low footprint.

## Supported Actions

| Action | Description |
|---|---|
| `CreateCluster` | Spawns a new Redpanda container for the cluster |
| `CreateClusterV2` | Create a provisioned or serverless cluster |
| `ListClusters` | List all emulated clusters |
| `ListClustersV2` | List all emulated clusters using V2 API |
| `DescribeCluster` | Get cluster metadata and state |
| `DescribeClusterV2` | Get cluster metadata and state using V2 API |
| `DeleteCluster` | Stops and removes the Redpanda container |
| `GetBootstrapBrokers` | Get the connection strings for the cluster |
| `ListNodes` | List the cluster's brokers, each with its client subnet and DNS name |
| `BatchAssociateScramSecret` | Associate secret SCRAM credential with cluster |
| `ListScramSecrets` | List the secret ARNs associated with a cluster |
| `BatchDisassociateScramSecret` | Remove secret SCRAM credential associated with cluster |
| `PutClusterPolicy` | Attach or replace the cluster's resource policy |
| `GetClusterPolicy` | Get the cluster's policy and its version |
| `DeleteClusterPolicy` | Remove the cluster's policy |
| `CreateConfiguration` | Create a broker configuration (`server.properties`) |
| `ListConfigurations` | List all configurations |
| `DescribeConfiguration` | Get configuration metadata and latest revision |
| `DeleteConfiguration` | Delete a configuration |
| `UpdateConfiguration` | Create a new revision of a configuration |
| `ListConfigurationRevisions` | List all revisions of a configuration |
| `DescribeConfigurationRevision` | Get a specific revision, including its `server.properties` |
| `ListTagsForResource` | List the tags on a cluster |
| `TagResource` | Add tags to a cluster |
| `UntagResource` | Remove tags from a cluster |

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_MSK_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_MSK_MOCK` | `false` | `true` = metadata-only CRUD, no Docker containers |
| `FLOCI_SERVICES_MSK_DEFAULT_IMAGE` | `redpandadata/redpanda:v26.3.1` | Docker image for Redpanda (Kafka) containers |
| `FLOCI_SERVICES_MSK_NODE_EXPORTER_IMAGE` | `prom/node-exporter:v1.13.1` | Docker image of the node exporter served on port 11002 when a cluster's open monitoring enables it; see [Open monitoring](#open-monitoring) |
| `FLOCI_SERVICES_MSK_KAFKA_HOST_PORT_BASE` | `9300` | First host port a broker's Kafka listener can be published on |
| `FLOCI_SERVICES_MSK_KAFKA_HOST_PORT_MAX` | `9399` | Last host port a broker's Kafka listener can be published on |
| `FLOCI_SERVICES_MSK_SCRAM_RECONCILIATION_INTERVAL_MS` | `5000` | SCRAM secret reconciliation interval (ms) |
| `FLOCI_SERVICES_MSK_CONFIGURATION_TAGS` | `false` | AWS tags no configuration and refuses its ARN on the tag operations (`BadRequestException`, "Invalid input resource arn"), as Floci does by default; `true` keeps Floci's earlier tagging of configurations |
| `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` | _(unset)_ | Floci in a container only: hostname the host listener advertises, and when set, `GetBootstrapBrokers` returns `<container-name>:9092,<hostname>:<host port>` instead of `<container-name>:9092` alone |

## How it works

When `mock` is set to `false` (default), Floci uses the Docker API to start a Redpanda container for each created cluster. For Docker socket setup, private registry authentication, and other Docker settings see [Docker Configuration](../configuration/docker.md).

- **Networking**: Kafka clients connect to whatever address the broker advertises, so the advertised address has to be reachable from the client.
    - Floci on the host: the broker has the same two listeners. `host` (9093) is published on a host port from the `kafka-host-port` range and advertised as `localhost:<port>` (or the address Docker publishes ports on, when that is one specific address), which `GetBootstrapBrokers` returns. `internal` (9092) advertises `<container-name>:9092` for sibling containers, such as an Amazon Managed Service for Prometheus scraper's managed Kafka exporter. Docker's default bridge resolves no container names, so a container there reaches it through a hosts entry, and the broker resolves its own name, so `rpk` in its container works.
    - Floci in a container: the broker has two listeners. `internal` (9092) advertises `<container-name>:9092` for containers on the same Docker network. `host` (9093) is published on a host port from the `kafka-host-port` range and advertised as `<bootstrap-hostname or localhost>:<port>` for clients on the Docker host. `GetBootstrapBrokers` returns `<container-name>:9092`, the address the internal listener advertises, so a client gets a hostname as it does from AWS rather than a container IP. When `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` is set, it returns both listeners, `<container-name>:9092,<hostname>:<port>`: a client connects through whichever entry it can reach, and the broker then advertises that listener's address. The two entries are two listeners on the same broker, not two brokers.
- **Persistence**: Each cluster gets a named Docker volume (`floci-aws-msk-{volumeId}`). In memory mode the volume is removed on cluster delete; in persistent modes it is retained unless `FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE=true`.
- **First create**: when the broker image, or the node exporter image of a cluster with open monitoring, is not on the Docker host yet, `CreateCluster` answers at once and Floci downloads it in the background. The cluster is `CREATING` meanwhile, and `FAILED` if the broker image cannot be downloaded. Until a broker address is available, `GetBootstrapBrokers` returns HTTP 400 (`BadRequestException`) with the cluster state. Once the address is available, the call succeeds even if the cluster is still `CREATING`.
- **Restarts**: with persistent storage, each cluster's broker comes back when Floci starts again, on the volume it kept, so its topics and records are still there. The cluster reports `REBOOTING_BROKER` until the broker answers, then `ACTIVE`. The broker may get another host port, so read the address from `GetBootstrapBrokers` again. If the broker does not start, the cluster enters `FAILED`. In this state, `GetBootstrapBrokers` returns HTTP 400 (`BadRequestException`) even if the cluster still has its previous address. Floci tries to start the broker again at the next start.
- **Readiness**: The cluster state transitions to `ACTIVE` once the Redpanda `/ready` endpoint is reachable.

## Cluster metadata

`CreateCluster` and `CreateClusterV2` persist the metadata you pass — broker node group
(instance type, subnets, security groups, storage, connectivity), number of broker nodes,
encryption, client authentication, enhanced monitoring, open monitoring, logging,
configuration, storage mode, rebalancing and tags —
and echo it back from `DescribeCluster`/`DescribeClusterV2` and the matching `List` calls.

The two API versions return different shapes, matching AWS:

- **v1** (`DescribeCluster`) returns a flat `ClusterInfo`: `brokerNodeGroupInfo`,
  `encryptionInfo`, `clientAuthentication`, `enhancedMonitoring`, `loggingInfo`,
  `openMonitoring`, `storageMode`, `rebalancing`, `numberOfBrokerNodes` and
  `zookeeperConnectString` all sit directly on the cluster.
- **v2** (`DescribeClusterV2`) nests all of those under `ClusterInfo.Provisioned`, alongside a
  top-level `ClusterType` of `PROVISIONED`. `ClusterArn`, `ClusterName`, `State`,
  `CreationTime`, `CurrentVersion` and `Tags` stay top-level.

Two details worth knowing:

- `configurationInfo` is a *request-only* member. The configuration a cluster was created
  with is reported back on `currentBrokerSoftwareInfo` as `configurationArn` and
  `configurationRevision`, which is where the Terraform AWS provider reads it from.
- Members AWS defaults server-side are defaulted here too, so a `terraform plan` converges:
  `enhancedMonitoring` becomes `DEFAULT`, and `encryptionInfo.encryptionInTransit` becomes
  `clientBroker: TLS` / `inCluster: true` when the request omits them.

### Serverless clusters

`CreateClusterV2` accepts a `serverless` member as well as `provisioned` — exactly one of the
two, as on AWS. A serverless cluster stores its `vpcConfigs` and `clientAuthentication`, reports
`clusterType: SERVERLESS`, and comes back from `DescribeClusterV2` under a `serverless` envelope
rather than a `provisioned` one. It is backed by the same emulated Kafka endpoint, so
`GetBootstrapBrokers` works normally.

The v1 API predates serverless and its `ClusterInfo` cannot represent one, so — as on AWS —
`DescribeCluster` on a serverless cluster returns `BadRequestException` pointing you at
`DescribeClusterV2`, and `ListClusters` omits serverless clusters entirely.

### Validation

`CreateCluster`/`CreateClusterV2` reject the values AWS rejects: a missing or over-64-character
`clusterName`, a `numberOfBrokerNodes` below 1, an EBS `volumeSize` outside 1–16384, a
`configurationInfo.revision` below 1, and any unrecognised `enhancedMonitoring`, `storageMode`,
`rebalancing.status` or `encryptionInTransit.clientBroker` value. Each 400 names the offending
member in `invalidParameter`, as MSK's `Error` schema does.

There is deliberately **no** upper bound on `numberOfBrokerNodes`. The SDK model caps it at 15,
but the REST API reference documents no maximum for it — on a page that gives ranges for its
neighbours — and the quota page allows 30 brokers per ZooKeeper cluster and 60 per KRaft
cluster, both adjustable. A 30-broker cluster is an ordinary thing to have.

Unlike AWS, the *presence* of `kafkaVersion`, `numberOfBrokerNodes` and `brokerNodeGroupInfo` is
not required — the emulator defaults them so that a minimal create request still works.

### Tags

Cluster and configuration tags are managed through `/v1/tags/{resourceArn}`
(`ListTagsForResource`, `TagResource`, `UntagResource`). Cluster tags also round-trip through
`DescribeCluster`/`DescribeClusterV2`, so a tag change is visible to a refresh either way.
Configuration tags are reachable only through the tag endpoints, because AWS's
`DescribeConfiguration` response has no tags member.

### SCRAM Secrets Association

Manages credentials only: the broker does not enable SASL authentication or
validate these users when clients connect. Clients can still connect without
credentials. Authenticated SASL_SSL listeners is not implemented.

`BatchAssociateScramSecret` accepts up to 10 Secrets Manager ARNs and creates kafka
`SCRAM-SHA-512` users.
Secrets must belong to the cluster's account, region and partition, use the `AmazonMSK_`
name prefix and a customer-managed symmetric KMS key ID, not an `alias/...` reference.
The secrets must contain JSON such as `{"username":"alice","password":"pw"}`.

`ListScramSecrets` supports pagination. `BatchDisassociateScramSecret` removes up to
10 associations. Item failures appear in
`unprocessedScramSecrets`; reassociation and removal of an unassociated ARN return
`InvalidSecretArn`.

Floci schedules SCRAM reconciliation jobs every five seconds by default, measured as
a delay after each scheduling sweep. Sweeps do not wait for broker operations to finish,
and clusters with queued or running jobs are skipped. Set
`FLOCI_SERVICES_MSK_SCRAM_RECONCILIATION_INTERVAL_MS` to change this delay in milliseconds.
This is Floci's timing, not an AWS synchronization guarantee.

When an associated secret is scheduled for deletion or permanently deleted, reconciliation
revokes its broker user but retains the association in `ListScramSecrets`. Restoring a secret
whose deletion was scheduled causes reconciliation to recreate its broker user using the
current credentials, without requiring reassociation. Permanently deleted secrets cannot
be restored; creating a secret with the same name produces a different ARN and requires
a new association.

### Cluster policy

`PutClusterPolicy` keeps the cluster's resource policy and answers a new `currentVersion`. Replacing a policy takes the
`currentVersion` it replaces: a put without one, or with one that is no longer current, is refused with a 400 naming
`currentVersion`, as is an empty one, which the API reference's minimum length of 1 rules out, and one given when the
cluster has no policy, so a put naming a policy deleted since it was read does not bring it back. `GetClusterPolicy` and
`DeleteClusterPolicy` answer `NotFoundException` when the cluster has no policy, and deleting a cluster deletes its
policy.

A policy over 20 KB, one that is not a JSON policy document, and one naming a role ARN with a wildcard as a principal
are refused with a 400 naming `policy`. A document is a policy when each of its statements is an object with an
`Effect` of `Allow` or `Deny`, an `Action` or `NotAction`, and a `Principal` or `NotPrincipal`, as the IAM User Guide's
policy elements require of a resource-based policy. A role ARN with a wildcard answers AWS's `The cluster policy is
not valid`, and so does a document that is not a policy; the other refusals' text is Floci's, as no AWS source gives
it.

With IAM enforcement on, the policy takes part in deciding a request on the cluster, read in the cluster's account,
as other services' resource-based policies do (see [IAM](iam.md#resource-based-policies)): its explicit `Deny` refuses
a caller of the cluster's own account. MSK's operations still find a cluster only in the caller's account, so a call
of another account that the policy allows, such as the multi-VPC connectivity calls the MSK Developer Guide grants
that way, answers `NotFoundException`. A topic or consumer group of the cluster,
`topic/<cluster name>/<cluster uuid>/<topic>` or `group/<cluster name>/<cluster uuid>/<group>`, is decided by the
cluster's policy too, where the Amazon Managed Service for Prometheus user guide has it grant a scraper's role
`kafka-cluster` actions on them; a transactional ID gets nothing from it.

Floci does not decide Kafka connections with the policy: the brokers take plaintext clients without IAM
authentication. What an AMP scraper's managed Kafka exporter reads is decided with it, by Floci, as the
[Amazon Managed Service for Prometheus](managed-prometheus.md#vpc-source-and-the-managed-kafka-exporter) page
describes.

A serverless cluster refuses a policy with `kafka-cluster` actions, as that guide says: "Serverless clusters do not
accept cluster policies with kafka-cluster actions". A statement whose `Action` names or matches one, `*` included and
whatever the case of its letters, or whose `NotAction` leaves one out, is refused with a 400 naming `policy`, whose
text is Floci's.

## Open monitoring

A cluster created with `openMonitoring.prometheus.nodeExporter.enabledInBroker` set to `true` runs
the Prometheus node exporter (`FLOCI_SERVICES_MSK_NODE_EXPORTER_IMAGE`) beside its broker, in the
broker's network namespace, on port 11002, where "Amazon MSK uses ... port 11002 for the Node
Exporter". It reports the CPU, memory and disks of the Docker host as its container sees them.

- **Brokers in their VPC.** With Docker-backed VPC networks (`FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED`,
  on by default), each broker of such a cluster gets an address in a client subnet, the subnets
  taken in turn, as MSK "distributes the broker nodes evenly over the subnets that you specify". A
  relay container on EC2's socat image holds that address and forwards port 11002 to the node
  exporter. Floci runs one Redpanda broker per cluster, so every broker address reaches the same
  node exporter.
- **Names.** `ListNodes` reports each broker with its client subnet, the address it is served at
  (`clientVpcIpAddress`) and its DNS name, `b-<n>.<clusterName>.<id>.c1.kafka.<region>.amazonaws.com`,
  the shape of the names in the MSK developer guide. The id is six letters and digits that follow
  from the cluster's ARN; no source says what the `c` label stands for, and Floci uses `c1`. A
  cluster name of 64 characters, one more than a DNS label holds, is cut to its first 63. Floci's
  DNS server answers a served broker's name with its address, and the cluster's own name, the
  broker's without `b-<n>.`, with the address of every broker, so an Amazon Managed Service for
  Prometheus scraper in the VPC finds them through `dns_sd_configs` as the AMP user guide describes.
  MSK documents no time to live for these names, so the answers live 60 seconds, Floci's default.
- **Lifecycle.** While a broker's relay holds its address, `DeleteSubnet` and `DeleteVpc` refuse to
  remove its subnet and VPC. Deleting the cluster removes its relays, then its node exporter, then
  its broker. A node exporter that cannot start is logged, and the cluster serves Kafka without it.
- **Not yet.** The JMX exporter on port 11001: Redpanda has no JVM, so a cluster that enables only
  it runs nothing. Kafka is not served at the brokers' VPC addresses, and `GetBootstrapBrokers` is
  unchanged. `UpdateMonitoring` is not implemented, so open monitoring is set when the cluster is
  created. `ListNodes` reports no `nodeARN`, whose format AWS does not publish, and no
  `attachedENIId`, as the relays have no EC2 network interface. The brokers' security groups do not
  filter traffic to these addresses, as with RDS and ELBv2 addresses in a VPC.
- **Restarts.** With persistent storage, a cluster's node exporter and relays come back with its
  broker when Floci starts again.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a cluster
aws kafka create-cluster \
  --cluster-name my-cluster \
  --kafka-version "3.6.1" \
  --number-of-broker-nodes 1 \
  --broker-node-group-info '{"InstanceType":"kafka.m5.large","ClientSubnets":["subnet-1"]}' \
  --endpoint-url $AWS_ENDPOINT_URL

# List clusters
aws kafka list-clusters --endpoint-url $AWS_ENDPOINT_URL

# Get bootstrap brokers
CLUSTER_ARN=$(aws kafka list-clusters --query 'ClusterInfoList[0].ClusterArn' --output text --endpoint-url $AWS_ENDPOINT_URL)
aws kafka get-bootstrap-brokers --cluster-arn $CLUSTER_ARN --endpoint-url $AWS_ENDPOINT_URL

# List the cluster's brokers and their DNS names
aws kafka list-nodes --cluster-arn $CLUSTER_ARN --endpoint-url $AWS_ENDPOINT_URL

# Associate an existing secret
aws kafka batch-associate-scram-secret \
  --cluster-arn "$CLUSTER_ARN" \
  --secret-arn-list "arn:aws:secretsmanager:us-east-1:000000000000:secret:AmazonMSK_my-user" \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a cluster
aws kafka delete-cluster --cluster-arn $CLUSTER_ARN --endpoint-url $AWS_ENDPOINT_URL
```
