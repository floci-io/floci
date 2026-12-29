# MemoryDB

**Protocol:** JSON 1.1 (`X-Amz-Target: AmazonMemoryDB.*`) for management API + Redis RESP protocol for data plane
**Management Endpoint:** `POST http://localhost:4566/`
**Data Endpoint:** `localhost:<proxy-port>` (TCP)

Floci manages real Valkey/Redis Docker containers and proxies TCP connections to them, so any Redis client works — including IAM-style authentication. MemoryDB is Redis wire-compatible, so it reuses Floci's ElastiCache RESP proxy and SigV4 validator.

## Mock Mode

Set `FLOCI_SERVICES_MEMORYDB_MOCK=true` to manage clusters as control-plane-only resources — no Redis container is started. The management API (`CreateCluster`, `DescribeClusters`, tagging, etc.) behaves normally and returns a `ClusterEndpoint` of `<hostname>:6379` (defaults to `localhost:6379`, controlled by `FLOCI_HOSTNAME`), but there is no live data plane to connect to. This is intended for Infrastructure-as-Code tools like Terraform and OpenTofu running in environments without a Docker socket, where you only need the AWS resources to exist and return consistent attributes.

## User access strings

A cluster bound to an ACL of its own runs each connection under the `AccessString` of the user it
signs in as. The proxy installs that access string on a private backend ACL user, and the backend
answers a command, key or channel outside it with `NOPERM`, as on AWS. A connection that does not
authenticate runs as the ACL's `default` user, but signing in as `default` is refused: AWS lets the
built-in `default` user belong only to the `open-access` ACL. Once the first connection is set up, the backend's
own `default` account is disabled, so an `AUTH` sent after the proxy has bridged the connection
cannot reach unrestricted permissions.

The backend user is the same kind ElastiCache uses, so the same commands are denied to every
session, and an access string with an ACL selector is refused. See
[User access strings](elasticache.md#user-access-strings) on the ElastiCache page.
Clusters on the `open-access` ACL are relayed without a backend ACL user, as before.

A connection that sends `AUTH` or `HELLO` with `AUTH` again after it has signed in is checked by the
proxy as at sign-in, and switches to the new user's access string, as described in
[Signing in again](elasticache.md#signing-in-again). As on AWS, a connection signed in with an IAM
token is closed 12 hours after it signed in unless it sends a new token, and IAM authentication is
refused inside `MULTI`/`EXEC`, with the same reply as ElastiCache (see
[IAM connection lifetime and transactions](elasticache.md#iam-connection-lifetime-and-transactions)).

## Supported Management Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateCluster` | Start a new MemoryDB (Redis/Valkey) cluster |
| `DescribeClusters` | List clusters and their connection info |
| `UpdateCluster` | Update the description and parameter group of a cluster |
| `DeleteCluster` | Stop and remove a cluster |
| `CreateUser` | - |
| `DescribeUsers` | - |
| `DeleteUser` | - |
| `CreateACL` | - |
| `DescribeACLs` | - |
| `DeleteACL` | - |
| `CreateParameterGroup` | Create a parameter group with its family's default values |
| `DescribeParameterGroups` | List parameter groups, the default ones included |
| `UpdateParameterGroup` | Change up to 20 parameter values |
| `ResetParameterGroup` | Give the named parameters, or all, their default values again |
| `DeleteParameterGroup` | Delete a parameter group no cluster uses |
| `DescribeParameters` | List the parameters of a group with their values |
| `CreateSubnetGroup` | Create a subnet group from subnets of one VPC |
| `DescribeSubnetGroups` | List subnet groups |
| `UpdateSubnetGroup` | Replace the description or the subnets of a subnet group |
| `DeleteSubnetGroup` | Delete a subnet group no cluster uses |
| `ListTags` | List tags for a cluster, user, ACL, parameter group or subnet group |
| `TagResource` | Add tags to a cluster, user, ACL, parameter group or subnet group |
| `UntagResource` | Remove tags from a cluster, user, ACL, parameter group or subnet group |
<!-- floci:actions:end -->

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: a cluster by its `ClusterName`, an ACL by its
`ACLName` and a user by its `UserName`, as `arn:aws:memorydb:<region>:<account>:<type>/<name>`, the
ARN MemoryDB mints, and a tag call on its `ResourceArn`. The reference lists no `cluster` for
`CreateCluster`, but the multi-Region cluster it may join, which its `MultiRegionClusterName` names,
`arn:aws:memorydb::<account>:multiregioncluster/<name>`, beside its ACL, parameter group, subnet group
and snapshot. `DeleteCluster` is checked on the cluster its `ClusterName` names, and on its final
snapshot and multi-Region cluster when it names them. The reference lists no ACL or user type for `CreateACL` and
`CreateUser`, so a new ACL is checked on the users its `UserNames` lists, and a new user, or an ACL
listing none, on `*`.

`memorydb:TLSEnabled` holds a create's `TLSEnabled`, or `true` where it gives none, as the reference's
row says it "defaults to true value if parameter is not present", and is `true` on an action on a
multi-Region cluster, whose request has no such parameter. A cluster created giving no `TLSEnabled` has
in-transit encryption, which the developer guide says "is enabled by default", so a policy allowing only
TLS clusters allows no other. `memorydb:UserAuthenticationMode` holds the
`Type` of the `AuthenticationMode` a `CreateUser` or `UpdateUser` gives, "the
UserAuthenticationMode.Type parameter in the request", so the developer guide's policy allowing
`CreateUser` where the key is `iam` refuses a password user (see
[IAM](iam.md#condition-keys-floci-populates)).

A user whose authentication mode is IAM signs in only when the credential that signed its token may
connect, as the MemoryDB guide says: "The IAM identity needs an associated policy to grant the
`memorydb:Connect` action to the MemoryDB cluster and MemoryDB user". The proxy checks
`memorydb:Connect` on the cluster's ARN and on the user's, with each one's tags as
`aws:ResourceTag/<key>`, and the token's long-term key has to belong to the cluster's account. The
guide says only that "IAM authentication doesn't support all global condition context keys", naming
none, so Floci gives the check no `aws:SourceIp`.

## Request bodies

Every management request body of an operation Floci serves is checked against botocore's MemoryDB
request shapes, vendored by `tools/aws/regen_memorydb_shapes.py`, before it is read; an operation
Floci does not serve is answered with `UnknownOperationException` whatever its body holds. A boolean
member given anything but a JSON boolean or the text `true` or `false` in any case, such as
`"TLSEnabled": 1`, is refused with `SerializationException`, so it cannot create a cluster as `true`
while its condition key, `memorydb:TLSEnabled`, carries no value. A structure, list or map of the
wrong kind is refused the same way. MemoryDB's own wording for this error has not been measured;
Floci answers as KMS's JSON deserializer was measured to, `NUMBER_VALUE can not be converted to a
Boolean` for a number.

## Parameter groups and subnet groups

Every account has MemoryDB's default parameter groups, which cannot be changed, tagged or deleted. A group of your own
starts with its family's defaults (`memorydb_redis6`, `memorydb_redis7` or `memorydb_valkey7`), and
`UpdateParameterGroup` checks each value against the parameter's allowed ones. The parameters of the version 7 families
are the ones AWS recorded for `memorydb_valkey7`, and those of `memorydb_redis6` come from the developer guide. Both are
vendored by `tools/aws/fetch_memorydb_parameters.py`.

A cluster takes the parameter group its `ParameterGroupName` names, or the default one of its engine version, and
`UpdateCluster` can give it another of the same family. The group is recorded only: its values are not set on the
Valkey container. An engine version AWS does not offer gets no parameter group unless one is named.

A subnet group holds up to 20 subnets of one VPC, which have to exist in Floci's EC2. A cluster records the one its
`SubnetGroupName` names and reports none when it names none, where AWS makes a default one. A group a cluster uses
cannot be deleted. Removing a subnet from a group in use is allowed, as Floci places no nodes in subnets.

Not implemented: the `AWS::MemoryDB::*` CloudFormation types and the multi-Region parameter groups.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_MEMORYDB_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_MEMORYDB_MOCK` | `false` | Track clusters without starting a real Redis container. Useful for IaC tools (Terraform/OpenTofu) when no Docker socket is available |
| `FLOCI_SERVICES_MEMORYDB_PROXY_BASE_PORT` | `6400` | First host port in the MemoryDB proxy range |
| `FLOCI_SERVICES_MEMORYDB_PROXY_MAX_PORT` | `6419` | Last host port in the MemoryDB proxy range |
| `FLOCI_SERVICES_MEMORYDB_DEFAULT_IMAGE` | `valkey/valkey:8` | Docker image for Redis/Valkey containers |

### Persistence and restart

With `FLOCI_STORAGE_MODE=persistent`, `hybrid`, or `wal`, MemoryDB stores backend data
in a per-cluster volume or the configured host persistent path. Redis/Valkey uses
an append-only file with synchronous writes. Persist Floci's metadata directory
as well as backend storage to restore the cluster after restarting Floci.

Startup reserves each cluster's proxy port and restores its backend and authentication
under the stored account and region. A cluster is `creating` while its backend starts.
Restoration failures are logged and do not leave a reachable-Docker failure advertised
as `available`. As on creation, an unreachable Docker daemon permits metadata-only
operation; mock mode starts no backend.

Clusters in the configured default account and region keep the short Docker name
`floci-aws-memorydb-<name>` and engine log group
`/aws/memorydb/cluster/<name>/engine-log`. Internal runtime and proxy keys remain
account- and region-scoped. Other scopes use `<account>_<region>_<name>` in Docker
names to distinguish them from default-scope cluster names containing the old
hyphenated owner prefix. Docker resource namespaces still apply.

Named volumes follow `FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE`. Recreating a deleted
cluster uses fresh storage even when its previous volume was retained. Memory storage
mode remains ephemeral. Previously unpersisted data cannot be recovered from metadata.

Legacy metadata migrates using its stored account and ARN region. Existing scoped
records take precedence. Conflicting legacy records remain in the metadata snapshot
under the owning account's `legacy-clusters/` keys for manual recovery and are not
started. Contradictory ownership is reported without allocating a backend.
Users and ACLs that an older Floci stored under their name alone follow the same rule:
one is found only under the name, account and Region it was stored for.

### Docker Compose

MemoryDB requires the Docker socket and port range exposure. For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
      - "6400-6419:6400-6419"   # MemoryDB proxy ports
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_DOCKER_NETWORK: my-project_default
```

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a cluster (starts a Valkey container)
aws memorydb create-cluster \
  --cluster-name my-memdb \
  --node-type db.t4g.small \
  --acl-name open-access \
  --endpoint-url $AWS_ENDPOINT_URL

# Get the connection address and port
aws memorydb describe-clusters \
  --cluster-name my-memdb \
  --query 'Clusters[0].ClusterEndpoint' \
  --endpoint-url $AWS_ENDPOINT_URL

# Connect with redis-cli (use the Port from ClusterEndpoint)
redis-cli -h localhost -p 6400 ping

# Delete the cluster
aws memorydb delete-cluster \
  --cluster-name my-memdb \
  --endpoint-url $AWS_ENDPOINT_URL
```
