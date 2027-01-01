# Environment Variables Reference

Floci is configured exclusively through environment variables. Every option below maps directly to a `FLOCI_*` variable — no YAML file is needed when running the published Docker image.

---

## Global

See [Shared Core Settings](shared-core.md) for canonical keys, legacy aliases and duration units.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_JACKSON_MAX_STRING_LENGTH` | `100000000` | JSON string-length limit for core-configured request mappers; ordinary standalone mappers keep their own limits. Separate from HTTP request-body limits. See [Shared Core Settings](shared-core.md#jackson-string-length) |
| `FLOCI_BASE_URL` | `http://localhost:4566` | Base URL embedded in response fields (SQS `QueueUrl` unless `FLOCI_SERVICES_SQS_ENDPOINT_STRATEGY=aws`, pre-signed URLs, etc.) |
| `FLOCI_HOSTNAME` | _(none)_ | Overrides only the hostname part of `FLOCI_BASE_URL`. Set to the Compose service name (e.g. `floci`) so other containers can reach Floci by DNS |
| `FLOCI_DEFAULT_REGION` | `us-east-1` | AWS region used in ARNs and API responses when a request names none. Also selects the deployment's partition (`cn-north-1` means `aws-cn`), see [AWS Partitions](./partitions.md) |
| `FLOCI_PARTITIONS_ID` | _(derived)_ | Pins the partition (`aws`, `aws-cn`, `aws-us-gov`, `aws-iso`, `aws-iso-b`, `aws-iso-e`, `aws-iso-f`, `aws-eusc`). Startup refuses a value that contradicts `FLOCI_DEFAULT_REGION` |
| `FLOCI_PARTITIONS_STRICT` | `false` | Reject requests signed for a service AWS does not publish in the request's partition (CloudFront in `aws-us-gov`, Lightsail in `aws-cn`) with a 404 `UnknownOperationException`, mirroring the host that fails to resolve on AWS. See [AWS Partitions](./partitions.md#partition-absent-services) |
| `FLOCI_PARTITIONS_ALLOW_UNKNOWN_REGIONS` | `false` | Accept a request signed for a region no AWS partition publishes or admits by its region pattern (`polygondwanaland-west-1`), giving the label its own namespace. Off, such a request is refused with a 400, as moto and LocalStack refuse it. See [AWS Partitions](./partitions.md#which-partition-a-request-belongs-to) |
| `FLOCI_DEFAULT_ACCOUNT_ID` | `000000000000` | Fallback account ID used in ARNs when the request's access key is not exactly 12 digits. When the access key IS 12 digits, it is used directly as the account ID — see [Multi-Account Isolation](./multi-account.md) |
| `FLOCI_DEFAULT_AVAILABILITY_ZONE` | `us-east-1a` | Availability zone reported by RDS, Neptune, DocumentDB and the EC2 instance metadata for a resource in `FLOCI_DEFAULT_REGION` that has no zone of its own. EC2 launches, subnets and volumes created without a zone use the region's first zone. A resource in any other region falls back to that region's first zone (`eu-west-1a` in `eu-west-1`) |

---

## Authentication

| Variable | Default | Description |
|---|---|---|
| `FLOCI_AUTH_VALIDATE_SIGNATURES` | `false` | When `true`, verifies the SigV4 signature of every signed request without evaluating policies: every S3 placement (`Authorization` header, presigned URL and presigned POST), and header or presigned query signatures for every other service (see [Signature Validation](multi-account.md#signature-validation)) |
| `FLOCI_AUTH_PRESIGN_SECRET` | `local-emulator-secret` | Secret used to sign and verify pre-signed URLs |

## Network Exposure

| Variable | Default | Description |
|---|---|---|
| `QUARKUS_HTTP_HOST` | `127.0.0.1` | Address Floci listens on. With TLS enabled, the proxy serving HTTP and HTTPS on `FLOCI_PORT` listens here |
| `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE` | `false` | Allow listening outside loopback (`127.0.0.0/8`, `::1`, `localhost`). Without it, Floci refuses to start on any other address |

Anyone who can reach Floci's port can call its APIs. The Docker images listen on `0.0.0.0` inside the container and pass both settings in their default command, so who can reach Floci depends on how you publish the port. Publish it on loopback unless other machines need it:

```bash
docker run --rm -p 127.0.0.1:4566:4566 floci/floci:latest
```

Running Floci directly on a Linux host (not in a container) with services that start containers, such as Lambda functions or ECS tasks, needs a non-loopback address. Those containers reach Floci through `host.docker.internal`, which resolves to the Docker bridge gateway (`172.17.0.1` by default) rather than to the host's loopback. Set `QUARKUS_HTTP_HOST=0.0.0.0` and `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE=true`, and keep port 4566 closed to other networks with a firewall. See also [Lambda on native Linux Docker](../getting-started/quick-start.md#lambda-on-native-linux-docker-ufw).

## Browser CORS

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SECURITY_EXTRA_CORS_ALLOWED_ORIGINS` | _(none)_ | Comma-separated browser origins allowed to call Floci directly. Alias: `EXTRA_CORS_ALLOWED_ORIGINS` |
| `FLOCI_SECURITY_EXTRA_CORS_ALLOWED_HEADERS` | _(none)_ | Additional header names to include in `Access-Control-Allow-Headers`. Alias: `EXTRA_CORS_ALLOWED_HEADERS` |
| `FLOCI_SECURITY_EXTRA_CORS_EXPOSE_HEADERS` | _(none)_ | Additional header names to include in `Access-Control-Expose-Headers`. Alias: `EXTRA_CORS_EXPOSE_HEADERS` |
| `FLOCI_SECURITY_DISABLE_CORS_HEADERS` | `false` | Disable Floci's global CORS response headers. Alias: `DISABLE_CORS_HEADERS` |
| `FLOCI_SECURITY_CORS_ALLOW_PRIVATE_NETWORK` | `false` | Answer Private Network Access preflights with `Access-Control-Allow-Private-Network: true`, letting a page on a public/secure origin reach this loopback backend. Only applies after the origin passes the allow-list above. |

The [Cognito JSON API](../services/cognito.md) follows this same origin allow-list,
including its empty default, for both preflights and actual responses. For allowed
origins, Cognito's request ID and error headers are exposed alongside configured extra
exposed headers. The disable-CORS switch above also disables this behavior.

---

## TLS / HTTPS

| Variable | Default | Description |
|---|---|---|
| `FLOCI_TLS_ENABLED` | `false` | Enable TLS/HTTPS on all endpoints (HTTP remains available simultaneously) |
| `FLOCI_TLS_CERT_PATH` | _(none)_ | Path to a PEM certificate file. When set, disables auto-generation |
| `FLOCI_TLS_KEY_PATH` | _(none)_ | Path to a PEM private key file. Required when `FLOCI_TLS_CERT_PATH` is set |
| `FLOCI_TLS_EXTRA_CA_PATH` | _(none)_ | Path to a PEM file of extra CA certificates that Floci's own outbound HTTPS clients (EventBridge API destinations, SNS HTTPS subscriptions, API Gateway HTTP and HTTP_PROXY integrations, Step Functions HTTP Tasks, JWT issuer fetch) trust on top of the JVM's roots. Works with TLS on or off; containers Floci launches do not receive them |
| `FLOCI_TLS_SELF_SIGNED` | `true` | Auto-generate and persist a server certificate signed by Floci's local CA when no cert/key paths are provided |

See [TLS / HTTPS](./tls.md) for SDK configuration examples and WebSocket (`wss://`) support.

---

## Wire Protocols

| Variable | Default | Description |
|---|---|---|
| `FLOCI_PROTOCOLS_MAX_REQUEST_SIZE` | `2048` | Maximum HTTP request body size in megabytes (feeds `quarkus.http.limits.max-body-size`). Legacy name `FLOCI_MAX_REQUEST_SIZE` still works |
| `FLOCI_PROTOCOLS_STRICT_CLAIMING` | `false` | Reject RPC-signaled requests that no supported wire protocol claims, per the [Smithy wire-protocol-selection guide](https://smithy.io/2.0/guides/wire-protocol-selection.html) (e.g. an unknown `Smithy-Protocol` header value or an unimplemented `rpc-v2-json` request). When disabled such requests are logged and pass through, and are handled as the protocol of the route that serves them: one served by the JSON, CBOR or Query endpoint is an RPC call, and one served by a service's route is a REST request |
| `FLOCI_PROTOCOLS_REJECT_UNKNOWN_SERVICE_SCOPE` | `true` | Reject REST requests whose SigV4 credential scope names a service Floci does not implement, with `UnknownOperationException` instead of letting them fall through to S3's path-style routes and return a misleading `NoSuchBucket`. Set to `false` if Floci serves a route whose signing scope is not yet enumerated: the request then falls through as before instead of failing with a 404 |


---

## Request Log

| Variable | Default | Description |
|---|---|---|
| `FLOCI_REQUEST_LOG_ENABLED` | `false` | Write every request and its response to the request log, one JSON object per line |
| `FLOCI_REQUEST_LOG_FILE` | `./floci-requests.jsonl` | Where the request log is written |

Each line of the request log is one JSON object shaped like a HAR 1.2 `entry`: the request with its headers, query
string and body, the response with its status, headers and body, and the time taken. It also carries
`callerAccessKeyId`, the access key id the request was signed with, so each line can be tied to the caller that made
it, whether that is Terraform, CloudFormation or a direct SDK or CLI call. A request body is captured when its
declared length is 256 KiB or less; a larger one, and one sent without a declared length, is noted but not read. A
response body is cut at 256 KiB. A body that is not valid UTF-8 is stored base64 with `"encoding": "base64"`, and a
response streamed to the client is not read. Lines are written by a thread of their own, so a slow file never holds up
a response; when the writer falls 10,000 lines behind, new lines are dropped and Floci logs a warning.

!!! warning "The request log holds secrets"
    Request and response bodies are written as plain text, and they can carry secrets: a secret access key in a
    response, a password in a request, a secret value in a parameter. Floci redacts the `Authorization`,
    `X-Amz-Security-Token`, `X-Amz-Content-Sha256`, `Cookie` and `Set-Cookie` headers and the `X-Amz-Signature`,
    `X-Amz-Security-Token` and `X-Amz-Credential` query parameters, in the URL too, but a secret inside a body is
    written as is. On a file system with POSIX permissions, Floci creates the file readable and writable by its owner
    only; a file that already exists keeps its permissions. Floci writes only to a regular file, and refuses a symbolic
    link, a named pipe or a directory at the path. Keep the log off in shared environments, and do not commit or share
    the file.

---

## Storage

| Variable | Default | Description |
|---|---|---|
| `FLOCI_STORAGE_MODE` | `memory` | Global storage backend: `memory`, `persistent`, `hybrid`, or `wal` |
| `FLOCI_STORAGE_PERSISTENT_PATH` | `./data` | Container-side directory for persistent and hybrid storage |
| `FLOCI_STORAGE_REGION_MIGRATION_FILE` | _(none)_ | JSON ownership mappings for [versioned regional datasets](storage.md#versioned-regional-datasets) |
| `FLOCI_STORAGE_HOST_PERSISTENT_PATH` | `./data` | Host-side path for Docker volume bind-mounts (RDS, OpenSearch, MSK, ECR data). When unset, Floci uses named Docker volumes |
| `FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE` | `false` | Remove named Docker volumes immediately when the resource is deleted |
| `FLOCI_STORAGE_WAL_COMPACTION_INTERVAL_MS` | `30000` | How often (ms) the WAL compaction runs. Applies to `wal` mode and to the stores that are journaled under `persistent` mode (CloudWatch Logs events and metric datapoints, the S3 object index) |

### Per-service storage overrides

The services listed below can override the global storage mode and flush interval; the others follow the global mode. Replace `<SERVICE>` with the name in the list:

```
FLOCI_STORAGE_SERVICES_<SERVICE>_MODE=hybrid
FLOCI_STORAGE_SERVICES_<SERVICE>_FLUSH_INTERVAL_MS=5000
```

Available service names: `ACM`, `APPCONFIG`, `APPCONFIGDATA`, `APPSYNC`, `APS`, `BACKUP`, `BATCH`, `CLOUDFRONT`, `CLOUDTRAIL`, `CLOUDWATCHLOGS`, `CLOUDWATCHMETRICS`, `CODEBUILD`, `CODEDEPLOY`, `CODEPIPELINE`, `CONFIG`, `CONTROLTOWER`, `DYNAMODB`, `EC2`, `ECS`, `EFS`, `ELASTICACHE`, `ELASTICBEANSTALK`, `EMRCONTAINERS`, `EMRSERVERLESS`, `FIS`, `GUARDDUTY`, `LAKEFORMATION`, `LAMBDA`, `LIGHTSAIL`, `MEMORYDB`, `NEPTUNE`, `OPENSEARCH`, `PAYMENTCRYPTOGRAPHY`, `RDS`, `REDSHIFT`, `REKOGNITION`, `RESOURCE_GROUPS`, `RESOURCEEXPLORER2`, `RUM`, `S3`, `S3TABLES`, `S3VECTORS`, `SAGEMAKER`, `SECRETSMANAGER`, `SNS`, `SQS`, `SSM`, `TAGGING`, `TRANSCRIBE`.

`CLOUDFRONT`, `EC2`, `NEPTUNE`, `RDS`, `REDSHIFT`, `S3`, `SQS` take only the mode, not a flush interval.

See [Storage Modes](./storage.md) for a full explanation of each mode.

---

## Docker Daemon

This foundation release provides opt-in security-group filtering for EC2 Docker instances and ECS `awsvpc` tasks. A rootful Linux Docker daemon with nftables support is required. Before enabling it, terminate existing EC2 instances and ECS tasks, then launch replacements so their namespaces are prepared before application code starts. Restart Floci after changing this setting. Mock mode remains a control-plane simulation and does not filter packets.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED` | `false` | Opt in to filtering Docker-backed EC2 and ECS `awsvpc` traffic by attached security groups |
| `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_HELPER_IMAGE` | `floci/network-helper:local` | Linux helper image containing nftables; Floci builds the default image locally when missing |
| `FLOCI_DOCKER_DOCKER_HOST` | `unix:///var/run/docker.sock` | Docker daemon socket path or TCP address |
| `FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS` | _(none)_ | Host address container ports Floci publishes bind (OpenSearch, Amazon MQ, EKS, MSK, the web console, EC2 SSH, backends in a native run). Unset follows Floci's own listener: `127.0.0.1` when Floci is reachable on loopback only, every interface otherwise. An address other than loopback needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE`. See [Docker Configuration](docker.md#published-port-address) |
| `FLOCI_DOCKER_HOST_OVERRIDE` | _(none)_ | Explicit host/IP that containers Floci starts (Lambda's Runtime API callback included) use to reach Floci, bypassing auto-detection (e.g. rootless Podman). The self-signed TLS certificate does not name it. Replaces `FLOCI_SERVICES_LAMBDA_DOCKER_HOST_OVERRIDE` |
| `FLOCI_DOCKER_DOCKER_CONFIG_PATH` | _(none)_ | Path to a directory containing Docker's `config.json` for registry auth |
| `FLOCI_DOCKER_MAX_CONNECTIONS` | `1024` | Connection pool size for Floci's short Docker calls. See [Docker Configuration](docker.md#connection-pool) |
| `FLOCI_DOCKER_STREAMING_MAX_CONNECTIONS` | `3072` | Connection pool size for streams that last a container's lifetime or a long command's run, kept apart from the main pool so they never starve create, start, stop and remove. Each live Lambda container holds two (log stream and exit watcher) plus one per extension, and each CodeBuild phase, SSM command, ECS Exec session, EKS audit follower, user data script and EMR bootstrap action one. See [Docker Configuration](docker.md#connection-pool) |
| `FLOCI_DOCKER_CONNECT_TIMEOUT` | `30s` | How long opening a connection to the Docker daemon may take before the call fails, for every pool, as a duration (`30s`, `500ms`); at least `1ms`. See [Docker Configuration](docker.md#connection-pool) |
| `FLOCI_DOCKER_POOL_GAUGE_INTERVAL_SECONDS` | `60` | Seconds between the log lines that report each Docker pool's leased, available and pending connections and its open streams, written only while a pool is in use; `0` turns them off. See [Docker Configuration](docker.md#connection-pool) |
| `FLOCI_DOCKER_BREAKER_FAILURE_THRESHOLD` | `3` | Docker call attempts in a row (each retry counts) that fail before the daemon answers, after which a failed ping makes every Docker call fail at once until the daemon answers again; `0` turns this off. See [Docker Configuration](docker.md#unreachable-daemon) |
| `FLOCI_DOCKER_BREAKER_PROBE_INTERVAL_SECONDS` | `5` | Seconds between the pings that check whether an unreachable Docker daemon is back |
| `FLOCI_DOCKER_MAX_CONCURRENT_LAUNCHES` | `0` | Most container creates and starts sent to the Docker daemon at once; `0` means twice the CPUs Floci sees, at least 4. See [Docker Configuration](docker.md#concurrent-container-launches) |
| `FLOCI_DOCKER_LAUNCH_SLOT_TIMEOUT_SECONDS` | _(unset)_ | Seconds that one more create or start waits before it fails; unset means as long as `FLOCI_DOCKER_CONNECTION_REQUEST_TIMEOUT_SECONDS`. See [Docker Configuration](docker.md#concurrent-container-launches) |
| `FLOCI_DOCKER_EVENTS_EXIT_DETECTION` | `false` | Watch Lambda containers' exits through one Docker events subscription instead of a wait stream per container. See [Docker Configuration](docker.md#container-exits-through-docker-events) |
| `FLOCI_DOCKER_SERVICE_MAX_CONTAINERS_<SERVICE>` | _(none)_ | Most containers one service runs at once, named by its `io.floci.service` label in upper case (`FLOCI_DOCKER_SERVICE_MAX_CONTAINERS_LAMBDA=50`); a create past it fails with that service's own capacity error. A service not set is not limited. See [Docker Configuration](docker.md#per-service-container-budgets) |
| `FLOCI_DOCKER_SERVICE_MEMORY_MB_<SERVICE>` | _(none)_ | Memory limit of each container one service runs, in MiB, named by its `io.floci.service` label in upper case (`FLOCI_DOCKER_SERVICE_MEMORY_MB_RDS=1024`); a container whose request sets its own limit keeps it. A service not set is not limited. See [Docker Configuration](docker.md#per-service-container-memory) |
| `FLOCI_DOCKER_LOG_POLL_INTERVAL_MILLIS` | `1000` | Milliseconds between the reads of a long-lived service container's log, read on a timer instead of followed; at least 100. See [Docker Configuration](docker.md#container-log-settings) |
| `FLOCI_DOCKER_LOG_DRIVER_MODE` | `false` | Opt-in: long-lived service containers push their logs to Floci through Docker's `gelf` driver; needs a daemon that can reach Floci. See [Docker Configuration](docker.md#log-driver-mode-opt-in) |
| `FLOCI_DOCKER_LOG_DRIVER_HOST` | _(unset)_ | Host the daemon dials in the log-driver mode; `host.docker.internal` on Docker Desktop, `127.0.0.1` otherwise |
| `FLOCI_DOCKER_LOG_DRIVER_PORT` | `12201` | Fixed port of Floci's log listener in the log-driver mode; Docker dials it on every start of a container created in the mode |
| `FLOCI_DOCKER_IMAGE_REGISTRY_BASE` | _(none)_ | Optional registry/repository base for every Docker image Floci launches. When set, `postgres:16-alpine` resolves as `<base>/postgres:16-alpine` and `public.ecr.aws/docker/library/ubuntu:24.04` resolves as `<base>/public.ecr.aws/docker/library/ubuntu:24.04`. An image in a registry on `localhost` or a loopback address, Floci's own ECR among them, is launched as it is |
| `FLOCI_DOCKER_LOG_MAX_SIZE` | `10m` | Log rotation max size for spawned containers (e.g. `10m`, `1g`) |
| `FLOCI_DOCKER_LOG_MAX_FILE` | `3` | Number of rotated log files to keep for spawned containers |
| `FLOCI_DOCKER_RESOURCE_NAMESPACE` | _(none)_ | Optional namespace prefix for managed child Docker container and volume names |
| `FLOCI_DOCKER_EXTRA_LABELS_0__KEY` | _(none)_ | Label key for extra-label entry 0, applied to every Floci-created container and volume (increment the index for more) |
| `FLOCI_DOCKER_EXTRA_LABELS_0__VALUE` | _(none)_ | Label value for extra-label entry 0 |

### Registry credentials

Provide credentials for private registries (e.g. for Lambda base images). Use incrementing indexes (`0`, `1`, `2`, …) for multiple registries:

| Variable | Description |
|---|---|
| `FLOCI_DOCKER_REGISTRY_CREDENTIALS_0__SERVER` | Registry hostname (e.g. `ghcr.io`) |
| `FLOCI_DOCKER_REGISTRY_CREDENTIALS_0__USERNAME` | Registry username |
| `FLOCI_DOCKER_REGISTRY_CREDENTIALS_0__PASSWORD` | Registry password or token |

---

## DNS

Floci's embedded DNS server always resolves the following wildcard suffixes to Floci's container IP — no configuration required:

| Built-in suffix | Covers |
|---|---|
| `localhost.floci.io` | `localhost.floci.io` and `*.localhost.floci.io` (e.g. `my-bucket.s3.localhost.floci.io`) |
| `localhost.localstack.cloud` | `localhost.localstack.cloud` and `*.localhost.localstack.cloud` (e.g. `my-bucket.s3.localhost.localstack.cloud`) |

| Variable | Default | Description |
|---|---|---|
| `FLOCI_DNS_EXTRA_SUFFIXES` | _(none)_ | Comma-separated list of additional hostname suffixes to resolve to Floci's container IP. Use this for custom domains beyond the built-in ones above (e.g. a private internal suffix). |
| `FLOCI_DNS_SPOOF_AWS_ENDPOINTS` | `false` | Resolve every AWS partition's DNS and dual-stack suffix (`amazonaws.com`, `api.aws`, `amazonaws.eu`, and more) and every subdomain to Floci's container IP inside spawned containers (transparent endpoint injection). See below. |
| `FLOCI_DNS_HOST_PORT` | _(none)_ | When Floci runs natively, the UDP port of a resolver on `127.0.0.1` that answers the same names, for the host's own resolver. See [Floci running natively](#floci-running-natively). |
| `FLOCI_DNS_BRIDGE_LISTENER_ENABLED` | `true` | When Floci runs natively on a host with a `docker0` bridge, listen on that bridge's address, port 53, and give it to the containers Floci launches as their resolver. The EC2 metadata server (IMDS) listens on that address only while this is on, unless `QUARKUS_HTTP_HOST` is a wildcard or `FLOCI_SERVICES_EC2_IMDS_HOST` is set. See [Floci running natively](#floci-running-natively). |

### Transparent endpoints

Some tools construct SDK clients with explicit real-AWS endpoints (e.g. `https://sts.us-east-1.amazonaws.com`), which override `AWS_ENDPOINT_URL`, so those calls escape the emulator and fail against real AWS. With `FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true`, the embedded DNS server answers A queries for every AWS partition's DNS and dual-stack suffix and every subdomain at any depth (`sts.amazonaws.com`, `organizations.us-east-1.amazonaws.com`, virtual-hosted S3 like `my-bucket.s3.us-east-1.amazonaws.com`) with Floci's container IP, matching LocalStack's transparent endpoint injection. The intercepted suffixes are:

- `amazonaws.com` and `api.aws` (aws, aws-us-gov)
- `amazonaws.com.cn` and `api.amazonwebservices.com.cn` (aws-cn)
- `amazonaws.eu` and `api.amazonwebservices.eu` (aws-eusc)
- `c2s.ic.gov` and `api.aws.ic.gov` (aws-iso)
- `sc2s.sgov.gov` and `api.aws.scloud` (aws-iso-b)
- `cloud.adc-e.uk` and `api.cloud-aws.adc-e.uk` (aws-iso-e)
- `csp.hci.ic.gov` and `api.aws.hci.ic.gov` (aws-iso-f)

Some of these are live public names, not sandbox-only ones: with the flag on, `api.aws` and `amazonaws.eu` resolve to Floci too, so real endpoints under them are unreachable from spawned containers. All other queries keep the normal forward/fallback behavior.

Combine it with `FLOCI_TLS_ENABLED=true` so hardcoded `https://` endpoints work end to end:

- the TLS proxy already serves HTTPS on port 443, where those clients connect;
- the generated self-signed certificate additionally covers each of those suffixes and `*.<region>.<suffix>` for every published region, plus the multi-label and S3 endpoint forms and each region's EKS OIDC issuer host `oidc.eks.<region>.<suffix>` and the ECR API host `api.ecr.<region>.<suffix>` of `FLOCI_DEFAULT_REGION` (flipping the flag regenerates the certificate).

With TLS, set `FLOCI_DNS_SPOOF_AWS_ENDPOINTS` as an environment variable (or `-Dfloci.dns.spoof-aws-endpoints=true`), because the certificate generator does not read `application.yml`; Floci logs a warning at startup if the flag is only set there. The same holds for `FLOCI_DEFAULT_REGION`, which picks the ECR API host the certificate names.

### Floci running natively

The embedded DNS server answers the names above, Cloud Map `<service>.<namespace>` names, Route 53 private zone records, with `FLOCI_SERVICES_RDS_ENDPOINTS_IN_VPC=true` the endpoint names of RDS instances, clusters and DB proxies served in their VPC, and, with `FLOCI_SERVICES_ELBV2_ADDRESSES_IN_VPC=true`, the DNS names of load balancers served in their VPC. When Floci runs in Docker it listens on its own container address, and publishing the container's port 53/udp (for example `-p 127.0.0.1:53:53/udp`) lets the host reach it as well.

When Floci runs natively, it starts up to two listeners:

- **For the containers it launches**, on the address of the host's `docker0` bridge, port 53, the address Docker's `host-gateway` points at. Those containers get it as their resolver, as they do when Floci runs in Docker. Binding port 53 needs root or `CAP_NET_BIND_SERVICE` (or `net.ipv4.ip_unprivileged_port_start=53`); without either, Floci logs how to grant it and the containers resolve through Docker as before. There is no such bridge on Docker Desktop or with rootless Docker, so there the containers keep resolving through Docker. `FLOCI_DNS_BRIDGE_LISTENER_ENABLED=false` turns this listener off.
- **For the host**, on `127.0.0.1` at `FLOCI_DNS_HOST_PORT`, when it is set. Floci's own names resolve to `127.0.0.1` there. It answers only the names Floci holds and refuses every other one rather than forwarding it, so it cannot send a lookup back to the host's resolver.

Point the host's resolver at the host listener for the domains you use and nothing else. For a Cloud Map namespace `demo.local` on port 5354:

- macOS: a file `/etc/resolver/demo.local` with `nameserver 127.0.0.1` and `port 5354`.
- dnsmasq: `server=/demo.local/127.0.0.1#5354`.
- systemd-resolved: give the domain a link of its own that is not a default route, so no other name is sent there. A global `DNS=` in `resolved.conf` will not do: global servers also receive every name no routing domain matches, and Floci refuses those.

```bash
sudo ip link add floci-dns type dummy && sudo ip link set floci-dns up
sudo resolvectl dns floci-dns 127.0.0.1:5354
sudo resolvectl domain floci-dns '~demo.local'
sudo resolvectl default-route floci-dns false
```

The settings go away with the link, which `ip link add` does not keep across a restart. `dig @127.0.0.1 -p 5354 api.demo.local` checks the listener directly. An instance registered with a container's Docker network address is reachable from a Linux host, not from Docker Desktop's.

---

## Initialization Hooks

| Variable | Default | Description |
|---|---|---|
| `FLOCI_INIT_HOOKS_DIR` | `/etc/floci/init` | Root of the Floci hook directories (`boot.d`, `start.d`, `ready.d`, `stop.d`, `shutdown.d`) |
| `FLOCI_INIT_HOOKS_SHELL_EXECUTABLE` | `/bin/sh` | Shell used to execute hook scripts |
| `FLOCI_INIT_HOOKS_TIMEOUT_SECONDS` | `30` | Maximum time a single hook script may run |
| `FLOCI_INIT_HOOKS_SHUTDOWN_GRACE_PERIOD_SECONDS` | `2` | Time allowed for stop hooks to complete during shutdown |

See [Initialization Hooks](./initialization-hooks.md) for lifecycle phases and script conventions.

---

## Services — Shared

| Variable | Default | Description |
|---|---|---|
| `FLOCI_DOCKER_NETWORK` | _(none)_ | Docker network name used by all container-backed services (Lambda, RDS, ElastiCache, ECS, OpenSearch, EKS, MSK). Per-service overrides take precedence |

---

## Services — Core

### SSM (Parameter Store)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SSM_ENABLED` | `true` | Enable the SSM service |
| `FLOCI_SERVICES_SSM_MAX_PARAMETER_HISTORY` | `5` | Maximum number of historical versions kept per parameter |

### SQS

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SQS_ENABLED` | `true` | Enable the SQS service |
| `FLOCI_SERVICES_SQS_DEFAULT_VISIBILITY_TIMEOUT` | `30` | Default message visibility timeout in seconds |
| `FLOCI_SERVICES_SQS_MAX_MESSAGE_SIZE` | `1048576` | Maximum message body size in bytes (1 MiB) |
| `FLOCI_SERVICES_SQS_CLEAR_FIFO_DEDUPLICATION_CACHE_ON_PURGE` | `false` | Reset the deduplication cache when a FIFO queue is purged |
| `FLOCI_SERVICES_SQS_RECEIPT_HANDLE_SECRET` | `local-emulator-secret` | HMAC secret that signs receipt handles |
| `FLOCI_SERVICES_SQS_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish the `AWS/SQS` metrics of active queues to CloudWatch once a minute |
| `FLOCI_SERVICES_SQS_ENDPOINT_STRATEGY` | `floci` | Shape of the returned `QueueUrl`. `floci` gives `<FLOCI_BASE_URL>/<account>/<name>` and `aws` gives the AWS form `https://sqs.<region>.<dns-suffix>/<account>/<name>`. Both forms are accepted as input |

### SNS

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SNS_ENABLED` | `true` | Enable the SNS service |

### S3

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_S3_ENABLED` | `true` | Enable the S3 service |
| `FLOCI_SERVICES_S3_DEFAULT_PRESIGN_EXPIRY_SECONDS` | `3600` | Default pre-signed URL expiry when none is specified |
| `FLOCI_SERVICES_S3_GLOBAL_BUCKET_NAMESPACE` | `false` | When `true`, bucket/object resolution spans every account's partition so a bucket created in one account is visible cross-account (a single global namespace), matching real S3's global bucket names. Off by default keeps buckets isolated per account |
| `FLOCI_SERVICES_S3_REGION_REDIRECT` | `true` | Answer a SigV4 request signed for a region other than its bucket's with `301 PermanentRedirect` and the bucket's region in `x-amz-bucket-region`, as S3 does. `false` serves every bucket to every region |
| `FLOCI_SERVICES_S3_LIFECYCLE_SWEEP_ENABLED` | `true` | Apply bucket lifecycle expiration rules (`Expiration`, `NoncurrentVersionExpiration`, `AbortIncompleteMultipartUpload`) in the background |
| `FLOCI_SERVICES_S3_LIFECYCLE_SWEEP_INTERVAL_SECONDS` | `60` | How often the lifecycle sweep runs |
| `FLOCI_SERVICES_S3_SERVER_ACCESS_LOGS_ENABLED` | `true` | Deliver server access logs for the buckets whose `PutBucketLogging` configuration enables them |
| `FLOCI_SERVICES_S3_SERVER_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` | `60` | How often pending server access log records are delivered to their target buckets |

### S3 Vectors

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_S3VECTORS_SERVER_ACCESS_LOGS_ENABLED` | `true` | Deliver server access logs for the vector buckets whose `PutVectorBucketLogging` configuration enables them |
| `FLOCI_SERVICES_S3VECTORS_SERVER_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` | `60` | How often pending server access log records are delivered to their target buckets |

### DynamoDB

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_DYNAMODB_ENABLED` | `true` | Enable the DynamoDB service |
| `FLOCI_SERVICES_DYNAMODB_TRANSACTION_CONFLICTS_ENABLED` | `false` | Reject requests that reach the items of a `TransactWriteItems` in flight with `TransactionConflictException` or a `TransactionConflict` cancellation, as AWS does, instead of making them wait. Native backend only. See [DynamoDB](../services/dynamodb.md#transaction-conflicts) |
| `FLOCI_SERVICES_DYNAMODB_PARTITION_WRITE_UNITS_PER_SECOND` | `0` | Write units each partition key of a DynamoDB table or global secondary index can use per second before its writes are throttled. `0` turns the limit off. Native backend only. See [DynamoDB](../services/dynamodb.md#throttling-of-hot-partition-keys) |
| `FLOCI_SERVICES_DYNAMODB_PARTITION_READ_UNITS_PER_SECOND` | `0` | Read units each partition key of a DynamoDB table or global secondary index can use per second before its reads are throttled. `0` turns the limit off. Native backend only. See [DynamoDB](../services/dynamodb.md#throttling-of-hot-partition-keys) |
| `FLOCI_SERVICES_DYNAMODB_RANDOMIZE_ATTRIBUTE_ORDER` | `true` | Return attributes and map keys in a random order on the operations where AWS does. Native backend only. See [DynamoDB](../services/dynamodb.md#attribute-order) |
| `FLOCI_SERVICES_DYNAMODB_BACKEND` | `native` | Engine behind the DynamoDB API: `native` or `local` (DynamoDB Local), case-insensitive. Any other value fails startup. See [DynamoDB Local backend](../services/dynamodb.md#dynamodb-local-backend) |
| `FLOCI_SERVICES_DYNAMODB_NATIVE_ENGINE` | `v1` | How the native backend keeps items: `v1` or `v2` (experimental), case-insensitive. Any other value fails startup. See [DynamoDB](../services/dynamodb.md#engines-of-the-native-backend) |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_ENDPOINT` | _(none)_ | Base URL of DynamoDB Local, for example `http://dynamodb-local:8000`. Required when the backend is `local`. Must be `http` or `https` with a host. AWS endpoints (hosts under `amazonaws.com`, `amazonaws.com.cn` or `api.aws`) are rejected |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_CONNECT_TIMEOUT_SECONDS` | `2` | Seconds to wait for a connection to DynamoDB Local |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_REQUEST_TIMEOUT_SECONDS` | `10` | Seconds to wait for DynamoDB Local to answer a forwarded request |

### Lambda

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_LAMBDA_ENABLED` | `true` | Enable the Lambda service |
| `FLOCI_SERVICES_LAMBDA_EPHEMERAL` | `false` | Remove Lambda containers immediately after each invocation |
| `FLOCI_SERVICES_LAMBDA_ECR_BASE_URI` | `public.ecr.aws` | Registry (optionally with a path prefix) the Lambda runtime images are pulled from, e.g. `public.ecr.aws/lambda/python:3.12`. Legacy name `FLOCI_ECR_BASE_URI` still works |
| `FLOCI_SERVICES_LAMBDA_RUNTIME_IMAGES__PYTHON3_12__` | *(unset)* | Override the `python3.12` runtime image, for example with `registry.example/lambda-python:3.12`. The double underscores quote the runtime key; the unquoted form `FLOCI_SERVICES_LAMBDA_RUNTIME_IMAGES_PYTHON3_12` does not bind. Use the same form for other dotted runtime keys. |
| `FLOCI_SERVICES_LAMBDA_RUNTIME_IMAGES__JAVA17_LINUX_ARM64__` | *(unset)* | Override `java17` when the Docker launcher selects `linux/arm64`. Platform entries precede the runtime-wide fallback. Use `LINUX_AMD64` for `linux/amd64`; selection follows `honour-architectures` or an explicit Docker `--platform`. |
| `FLOCI_SERVICES_LAMBDA_DEFAULT_MEMORY_MB` | `128` | Default memory allocation for functions that don't specify one |
| `FLOCI_SERVICES_LAMBDA_DEFAULT_TIMEOUT_SECONDS` | `3` | Default invocation timeout in seconds |
| `FLOCI_SERVICES_LAMBDA_RUNTIME_API_BASE_PORT` | `12000` | First port in the Lambda Runtime API port range |
| `FLOCI_SERVICES_LAMBDA_RUNTIME_API_MAX_PORT` | `12499` | Last port in the Lambda Runtime API port range. One port is held per running Lambda container, so the range width is the concurrent-execution ceiling |
| `FLOCI_SERVICES_LAMBDA_CODE_PATH` | `./data/lambda-code` | Container path where Lambda deployment ZIPs are stored |
| `FLOCI_SERVICES_LAMBDA_POLL_INTERVAL_MS` | `1000` | How often (ms) the SQS and Kinesis event source pollers check for new messages |
| `FLOCI_SERVICES_LAMBDA_ASYNC_RETRY_DELAY_SECONDS` | `60` | Wait before the first retry of a failed asynchronous invocation (seconds); the second waits twice this, `0` retries back to back |
| `FLOCI_SERVICES_LAMBDA_CONTAINER_IDLE_TIMEOUT_SECONDS` | `300` | Seconds of inactivity before an idle Lambda container is removed |
| `FLOCI_SERVICES_LAMBDA_INIT_TIMEOUT_SECONDS` | `10` | Seconds a newly started runtime has, counted from its container's start, to finish its init and request its first invocation; warm containers are not affected; a function whose `Timeout` plus 2 seconds is longer waits that long instead. The function's `Timeout` starts at dispatch. See [Slow cold starts](../services/lambda.md#slow-cold-starts) |
| `FLOCI_SERVICES_LAMBDA_CONTAINER_DRAIN_TIMEOUT_SECONDS` | `15` | Shared shutdown drain budget for Lambda containers; 1 through 300 seconds, invalid values fail initialization |
| `FLOCI_SERVICES_LAMBDA_WARM_POOL_MAX_PER_FUNCTION` | `max(4, cpus)` | Maximum idle (warm) containers kept per function; a container released beyond this is stopped |
| `FLOCI_SERVICES_LAMBDA_WARM_POOL_MAX_TOTAL` | `128` | Maximum idle (warm) containers kept across all functions. Beyond it, the least-recently-used idle container of any function is stopped to make room for the one just released. `0` leaves the total unbounded; a negative value is ignored with a warning. See [Bounding warm containers](../services/lambda.md#bounding-warm-containers) |
| `FLOCI_SERVICES_LAMBDA_REGION_CONCURRENCY_LIMIT` | `1000` | Maximum concurrent Lambda invocations across all functions in a region |
| `FLOCI_SERVICES_LAMBDA_UNRESERVED_CONCURRENCY_MIN` | `100` | Minimum unreserved concurrency pool |
| `FLOCI_SERVICES_LAMBDA_CODE_VOLUME_POPULATE_CONCURRENCY` | `max(2, cpus/2)` | Maximum concurrent first-time code-volume populates (functions whose unpacked code is at least 32 MB). The default is derived from the CPU count the JVM sees, so a CPU-constrained Floci container collapses it to 2 and concurrent cold starts of distinct functions serialise into pairs; set this to decouple the cap from the CPU allocation |
| `FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ENABLED` | `false` | Enable bind-mount hot-reload via `S3Bucket=hot-reload`; needs `FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS`. See [Hot-Reload via Bind Mount](../services/lambda.md#hot-reload-via-bind-mount) |
| `FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS` | _(none)_ | Comma-separated host directories hot-reload functions may mount; required with hot-reload on, unset refuses every path |
| `FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ENABLED` | `true` | Re-deploy a function when the S3 object it was deployed from is overwritten. See [Reactive S3 Sync](../services/lambda.md#reactive-s3-sync-configuration) |
| `FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ASYNC` | `false` | Run that re-deploy in the background so the upload returns at once; the function reports `LastUpdateStatus` `InProgress` until it finishes |
| `FLOCI_SERVICES_LAMBDA_DOCKER_NETWORK` | _(none)_ | Docker network for Lambda containers (overrides `FLOCI_DOCKER_NETWORK`) |
| `FLOCI_SERVICES_LAMBDA_DOCKER_FLAGS` | _(none)_ | Additional Docker flags applied to Lambda containers, such as `--env`, `--volume`, `--tmpfs`, `--storage-opt`, `--publish`, `--add-host`, `--dns`, `--label`, `--network`, `--user`, `--privileged`, and `--platform`. See [Ephemeral storage](../services/lambda.md#ephemeral-storage-tmp) for size limits. Explicit `--dns` entries replace automatic embedded DNS and public fallback resolvers. Published ports support `host:container` and `127.0.0.1:host:container` forms |
| `FLOCI_SERVICES_LAMBDA_SCALE_CPU_WITH_MEMORY` | `false` | Set the Lambda Docker CPU quota at one vCPU per 1,769 MB of function memory, capped by the Docker host's CPU count. Floci skips the quota if the daemon info request fails or reports quotas are unsupported. Rootless Linux needs a delegated CPU controller |
| `FLOCI_SERVICES_LAMBDA_CONTAINER_NAME_PREFIX` | `floci` | Base name prefix for Lambda-spawned containers and code volumes (must match `[A-Za-z0-9][A-Za-z0-9_.-]*`) |
| `FLOCI_SERVICES_LAMBDA_DOCKER_HOST_OVERRIDE` | _(none)_ | Deprecated: use `FLOCI_DOCKER_HOST_OVERRIDE`, which wins when both are set. Still honoured when that one is unset, with a deprecation warning at startup |
| `FLOCI_SERVICES_LAMBDA_AWS_CONFIG_PATH` | _(none)_ | Host path bind-mounted read-only at `/opt/aws-config` inside Lambda containers for real credential discovery |
| `FLOCI_SERVICES_LAMBDA_EXECUTOR` | `docker` | Execution backend for Lambda environments: `docker` (containers), `kubernetes` (pods) or `process` (local processes for `provided.*` runtimes) |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_NAMESPACE` | `default` | Namespace Lambda pods are created in |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_LABELS` | _(none)_ | Extra pod labels as comma-separated `key=value` entries |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_NODE_SELECTOR` | _(none)_ | Pod node selector as comma-separated `key=value` entries; an invalid entry fails the cold start to avoid scheduling the pod on unsupported nodes |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_TOLERATIONS` | _(none)_ | Pod tolerations as comma-separated taints in `kubectl taint` syntax: `key=value:Effect` (operator `Equal`) or `key:Effect` (operator `Exists`); leave out `:Effect` to tolerate every effect |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_FLOCI_ADDRESS` | _(none)_ | Host/IP Lambda pods use to reach Floci; auto-detected when Floci runs in-cluster |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_INIT_IMAGE` | `busybox:1.36` | Init-container image that downloads function code into the pod (needs `sh`, `wget`, `unzip`) |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_UNSCHEDULABLE_GRACE_SECONDS` | `0` | Seconds a pod the scheduler reports Unschedulable may wait while a cluster autoscaler adds a node, measured from when Floci first observes the reason; `0` fails the cold start immediately |

### API Gateway

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APIGATEWAY_ENABLED` | `true` | Enable the API Gateway v1 (REST) service |
| `FLOCI_SERVICES_APIGATEWAYV2_ENABLED` | `true` | Enable the API Gateway v2 (HTTP + WebSocket) service |
| `FLOCI_SERVICES_APIGATEWAYV2_ENDPOINT_STRATEGY` | `floci` | Shape of the returned `ApiEndpoint`. `floci` gives `http://<apiId>.execute-api.<region>.<suffix>:<port>`, the suffix being `FLOCI_HOSTNAME` or else `localhost.floci.io` (as load balancer DNS names), scheme and port from `FLOCI_BASE_URL` (`ws://` for WebSocket APIs, `https`/`wss` with TLS), which reaches Floci; `aws` gives the AWS form `https://<apiId>.execute-api.<region>.<dns-suffix>`. Fixed when the API is created |

### IAM

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_IAM_ENABLED` | `true` | Enable the IAM and STS services |
| `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED` | `false` | When `true`, enforce IAM policies on API calls. Leave `false` for most local development scenarios |
| `FLOCI_SERVICES_IAM_SEED_DEPLOYER_PRINCIPAL` | `false` | Create a local `floci-deployer` IAM user with `AdministratorAccess` and static `floci`/`floci` credentials |
| `FLOCI_SERVICES_IAM_SEED_DEPLOYER_ACCESS_KEY_ID` | `floci` | Access key ID of the seeded deployer's key: `floci`, or 16 to 128 word characters (for example `AKIA` plus 16 uppercase letters and digits) to be able to deactivate or delete it. Floci refuses to start with any other value |

### KMS

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_KMS_ENABLED` | `true` | Enable the KMS service |

### Kinesis

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_KINESIS_ENABLED` | `true` | Enable the Kinesis Data Streams service |
| `FLOCI_SERVICES_KINESIS_CREATING_DELAY_MILLIS` | `0` | Optional `CREATING` status window after stream creation |
| `FLOCI_SERVICES_KINESIS_UPDATING_DELAY_MILLIS` | `0` | Optional `UPDATING` status window after a stream change |

### Firehose

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_FIREHOSE_ENABLED` | `true` | Enable the Kinesis Data Firehose service |
| `FLOCI_SERVICES_FIREHOSE_TICK_INTERVAL_SECONDS` | `1` | How often (seconds) the buffer flusher checks for streams whose `BufferingHints.IntervalInSeconds` has elapsed |
| `FLOCI_SERVICES_FIREHOSE_FLUSH_RECORD_COUNT` | `0` | Emulator-only: flush after this many buffered records (`0` = disabled, AWS-faithful; `1` = LocalStack-style record-at-a-time delivery) |
| `FLOCI_SERVICES_FIREHOSE_STAGING_BUCKET` | `floci-firehose-staging` | S3 bucket used to stage NDJSON batches before DuckDB writes the Parquet object for format-converting streams |
| `FLOCI_SERVICES_FIREHOSE_APPEND_RECORD_NEWLINE` | `true` | Emulator-only: append a newline to each delivered record that lacks one (`false` = concatenate records verbatim, as AWS does) |

### EventBridge

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EVENTBRIDGE_ENABLED` | `true` | Enable the EventBridge service |

### Scheduler

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SCHEDULER_ENABLED` | `true` | Enable the EventBridge Scheduler service |
| `FLOCI_SERVICES_SCHEDULER_INVOCATION_ENABLED` | `true` | When `false`, schedules are stored but never invoked |
| `FLOCI_SERVICES_SCHEDULER_TICK_INTERVAL_SECONDS` | `10` | How often (seconds) the scheduler checks for due schedules |

### CloudWatch Logs

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDWATCHLOGS_ENABLED` | `true` | Enable the CloudWatch Logs service |
| `FLOCI_SERVICES_CLOUDWATCHLOGS_MAX_EVENTS_PER_QUERY` | `10000` | Maximum log events returned by a single `FilterLogEvents` or `GetLogEvents` call, and the upper bound for a Logs Insights `limit` |
| `FLOCI_SERVICES_CLOUDWATCHLOGS_MAX_STORED_EVENTS` | `20000` | Maximum log events retained per account across all groups; oldest events are evicted first |
| `FLOCI_SERVICES_CLOUDWATCHLOGS_QUERY_COMPLETION_DELAY_MS` | `0` | Artificial Logs Insights query delay. With `0` a query completes immediately; a positive value emulates the asynchronous `Running` → `Complete` lifecycle |
| `FLOCI_SERVICES_CLOUDWATCHLOGS_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish `AWS/Logs` event counts to CloudWatch once a minute |

### CloudWatch Metrics

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDWATCHMETRICS_ENABLED` | `true` | Enable the CloudWatch Metrics service |
| `FLOCI_SERVICES_CLOUDWATCHMETRICS_MAX_STORED_DATAPOINTS` | `100000` | Maximum datapoints retained per account in each namespace Floci publishes itself (`AWS/SQS`, `AWS/Redshift`, `AWS/ElasticMapReduce`, `AmazonMWAA`, `AWS/MWAA`, `AWS/Prometheus` and `AWS/Logs`); oldest datapoints are dropped first, and `0` keeps them all. Datapoints in other namespaces are not affected |

### Secrets Manager

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SECRETSMANAGER_ENABLED` | `true` | Enable the Secrets Manager service |
| `FLOCI_SERVICES_SECRETSMANAGER_DEFAULT_RECOVERY_WINDOW_DAYS` | `30` | Default recovery window for deleted secrets |

### Cognito

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_COGNITO_ENABLED` | `true` | Enable the Cognito User Pools service |
| `FLOCI_SERVICES_COGNITO_ENFORCE_TOKEN_VALIDITY_LIMITS` | `true` | Reject app clients whose token validity is outside AWS's limits (access and ID tokens 5 minutes to 1 day, refresh tokens 60 minutes to 3,650 days). Set to `false` to allow shorter tokens, for example in expiry tests |

### Step Functions

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_STEPFUNCTIONS_ENABLED` | `true` | Enable the Step Functions service |
| `FLOCI_SERVICES_STEPFUNCTIONS_ALLOW_PLAINTEXT_HTTP` | `false` | Let HTTP Tasks call plain `http://` endpoints; AWS allows only HTTPS |

### CloudFormation

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDFORMATION_ENABLED` | `true` | Enable the CloudFormation service |
| `FLOCI_SERVICES_CLOUDFORMATION_ALLOW_STUB_LAMBDA_CODE` | `false` | Fall back to the built-in stub handler for an `AWS::Lambda::Function` whose S3 code cannot be read. Off matches real CloudFormation, which fails the resource and rolls the stack back |
| `FLOCI_SERVICES_CLOUDFORMATION_ALLOW_STUB_UNSUPPORTED_RESOURCE_TYPES` | `true` | Stub a resource whose type has no provisioner (synthetic physical ID, `arn:<partition>:stub:::` ARN attribute, `CREATE_COMPLETE`), logged at `WARN` with a resource status reason. Set `false` to fail the resource instead, which rolls the stack back |
| `FLOCI_SERVICES_CLOUDFORMATION_ALLOW_IGNORED_PROPERTIES` | `true` | Create a resource whose template sets a property Floci accepts and does not apply, logged at `WARN` with a resource status reason naming the properties. Set `false` to fail the resource instead, before anything is created, which rolls the stack back |

### Cloud Control

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDCONTROL_ENABLED` | `true` | Enable the Cloud Control API service |
| `FLOCI_SERVICES_CLOUDCONTROL_CREATE_WORKER_THREADS` | `4` | Threads that run `CreateResource` and `UpdateResource` provisioning |
| `FLOCI_SERVICES_CLOUDCONTROL_CREATE_QUEUE_CAPACITY` | `64` | Creates and updates that may wait for a free thread; past that a new one fails with `ThrottlingException` |

### ACM (Certificate Manager)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ACM_ENABLED` | `true` | Enable the ACM service |
| `FLOCI_SERVICES_ACM_VALIDATION_WAIT_SECONDS` | `0` | Simulated delay before a requested certificate transitions to `ISSUED` (0 = immediately, `-1` = stays `PENDING_VALIDATION` as on AWS) |

### SES (Simple Email Service)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SES_ENABLED` | `true` | Enable the SES service |
| `FLOCI_SERVICES_SES_SMTP_HOST` | _(none)_ | SMTP relay host for outbound email. When unset, emails are captured in memory only |
| `FLOCI_SERVICES_SES_SMTP_PORT` | `25` | SMTP relay port |
| `FLOCI_SERVICES_SES_SMTP_USER` | _(none)_ | SMTP username |
| `FLOCI_SERVICES_SES_SMTP_PASS` | _(none)_ | SMTP password |
| `FLOCI_SERVICES_SES_SMTP_STARTTLS` | `DISABLED` | STARTTLS mode: `DISABLED`, `OPTIONAL`, or `REQUIRED` |

### Pipes

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_PIPES_ENABLED` | `true` | Enable the EventBridge Pipes service |

### IoT Core

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_IOT_ENABLED` | `true` | Enable the IoT Core service |
| `FLOCI_SERVICES_IOT_ENDPOINT_ADDRESS` | _(none)_ | Value `DescribeEndpoint` returns for every endpoint type, and the domain name of the AWS-managed domain configurations. Set it to a bare hostname when the AWS IoT ports (8883, 443, 8443) reach Floci; the name is added to the server certificate. Defaults to the host and port of `FLOCI_BASE_URL`, with `FLOCI_HOSTNAME` applied |
| `FLOCI_SERVICES_IOT_RULE_SQL_STRICT` | `false` | Reject topic rules whose SQL falls outside the evaluated subset, as AWS does |
| `FLOCI_SERVICES_IOT_MQTT_ENABLED` | `true` | Run the embedded MQTT broker |
| `FLOCI_SERVICES_IOT_MQTT_AUTO_START` | `false` | Start the broker at boot instead of on the first IoT API call |
| `FLOCI_SERVICES_IOT_MQTT_HOST` | `0.0.0.0` | Address the broker listens on |
| `FLOCI_SERVICES_IOT_MQTT_PORT` | `1883` | Plaintext MQTT port |
| `FLOCI_SERVICES_IOT_MQTT_TLS_PORT` | `8883` | MQTT over TLS port, opened while `FLOCI_TLS_ENABLED` is `true`; `0` disables it |

---

## Services — Container-Backed

These services spawn Docker containers. They require access to the Docker socket (`/var/run/docker.sock`).

### ElastiCache

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ELASTICACHE_ENABLED` | `true` | Enable the ElastiCache service |
| `FLOCI_SERVICES_ELASTICACHE_PROXY_BASE_PORT` | `6379` | First port in the ElastiCache proxy range |
| `FLOCI_SERVICES_ELASTICACHE_PROXY_MAX_PORT` | `6399` | Last port in the ElastiCache proxy range |
| `FLOCI_SERVICES_ELASTICACHE_DEFAULT_IMAGE` | `valkey/valkey:8` | Default Docker image for cache clusters |
| `FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND` | `false` | Pass server flags as container arguments and take snapshots without a shell or CLI in the image (`SAVE` over RESP, the Docker archive API). Never inferred from the image; see [ElastiCache](../services/elasticache.md#images-with-no-shell-or-cli) |
| `FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND_DBFILENAME` | `dump.rdb` | Snapshot file name the server loads at startup; a restore places the snapshot under it, with or without `FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND` |
| `FLOCI_SERVICES_ELASTICACHE_OTEL_METRICS_ENABLED` | `false` | Emit node-based Valkey replication groups' OpenTelemetry metrics to CloudWatch, off by default since each node adds about 8 KB a minute to the OTLP store; see [ElastiCache](../services/elasticache.md#opentelemetry-metrics) |
| `FLOCI_SERVICES_ELASTICACHE_DOCKER_NETWORK` | _(none)_ | Docker network for ElastiCache containers (overrides `FLOCI_DOCKER_NETWORK`) |
| `FLOCI_SERVICES_ELASTICACHE_CLUSTER_ANNOUNCE_HOSTNAME` | _(none)_ | Hostname cluster-mode nodes announce in `MOVED`/`ASK` redirects and topology responses, and report as the `ConfigurationEndpoint`. Set to a name every client resolves (e.g. `localhost.floci.io`) when `FLOCI_HOSTNAME` only resolves inside Floci's Docker network. Defaults to `FLOCI_HOSTNAME` |

### RDS

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_RDS_ENABLED` | `true` | Enable the RDS service |
| `FLOCI_SERVICES_RDS_MOCK` | `false` | When `true`, DB clusters and instances are created instantly without a real container or auth proxy (API only) |
| `FLOCI_SERVICES_RDS_POSTGRES_TELEMETRY_INTERVAL_SECONDS` | `1` | Interval in seconds between load samples for PostgreSQL backends with Performance Insights enabled |
| `FLOCI_SERVICES_RDS_PROXY_BASE_PORT` | `7001` | First port in the RDS proxy range |
| `FLOCI_SERVICES_RDS_PROXY_MAX_PORT` | `7099` | Last port in the RDS proxy range |
| `FLOCI_SERVICES_RDS_ADVERTISE_REQUESTED_PORT` | `false` | Report the requested `Port` instead of the proxy port in `Describe*` |
| `FLOCI_SERVICES_RDS_ENDPOINTS_IN_VPC` | `false` | Serve a DB instance in a VPC at its own address, on its `Port`, under its RDS endpoint name, resolve a DB cluster's endpoint names to its instances, and serve a DB proxy's endpoints at their own addresses |
| `FLOCI_SERVICES_RDS_ENDPOINT_HOST` | _(auto-detected)_ | Hostname advertised in RDS endpoints; when set in Docker, Floci advertises each proxy's published host port |
| `FLOCI_SERVICES_RDS_IAM_TOKEN_ENDPOINT_BINDING` | `true` | Refuse a PostgreSQL IAM auth token generated for another hostname, port or region than the endpoint publishes, as RDS does; set `false` to accept such tokens. MySQL and MariaDB always refuse them |
| `FLOCI_SERVICES_RDS_DEFAULT_POSTGRES_IMAGE` | `postgres:16-alpine` | Default PostgreSQL Docker image |
| `FLOCI_SERVICES_RDS_EXPORT_STAGING_BUCKET` | `floci-rds-export-staging` | S3 bucket used to stage table rows and Parquet before a snapshot export writes the Parquet to its bucket |
| `FLOCI_SERVICES_RDS_DEFAULT_MYSQL_IMAGE` | `mysql:8.0` | Default MySQL Docker image |
| `FLOCI_SERVICES_RDS_DEFAULT_MARIADB_IMAGE` | `mariadb:11` | Default MariaDB Docker image |
| `FLOCI_SERVICES_RDS_DEFAULT_SQL_SERVER_IMAGE` | `mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04` | Default SQL Server Docker image |
| `FLOCI_SERVICES_RDS_DOCKER_NETWORK` | _(none)_ | Docker network for RDS containers (overrides `FLOCI_DOCKER_NETWORK`) |
| `FLOCI_SERVICES_RDS_DATA_ENABLED` | `true` | Enable the RDS Data API service. Requires `FLOCI_SERVICES_RDS_ENABLED=true` |
| `FLOCI_SERVICES_RDS_DATA_TRANSACTION_TTL_SECONDS` | `180` | Idle timeout, in seconds, before leaked RDS Data API transactions expire |
| `FLOCI_SERVICES_RDS_DATA_DATABASE_RESUMING_EXCEPTION_ENABLED` | `false` | Return HTTP 400 `DatabaseResumingException` while an auto-paused Aurora backend resumes, instead of waiting |

### OpenSearch

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_OPENSEARCH_ENABLED` | `true` | Enable the OpenSearch service |
| `FLOCI_SERVICES_OPENSEARCH_MOCK` | `false` | When `true`, domains are created instantly without a real container (API only) |
| `FLOCI_SERVICES_OPENSEARCH_DEFAULT_IMAGE` | *(unset)* | Optional fixed Docker image for every OpenSearch domain; when unset, images resolve per requested `EngineVersion` |
| `FLOCI_SERVICES_OPENSEARCH_DATA_VOLUME` | *(unset)* | Data volume for domain containers: an absolute path bind-mounts `<path>/<account-id>/<region>/<domain-name>`; any other value creates a named volume `<name>-<account-id>-<region>-<domain-name>`. With `FLOCI_DOCKER_RESOURCE_NAMESPACE`, the layouts are `<path>/<namespace>/<account-id>/<region>/<domain-name>` and `<name>-<namespace>-<account-id>-<region>-<domain-name>`. Linux daemon paths starting with `/` retain Linux syntax on Windows; native Windows absolute paths retain native handling. A temporary root container prepares bind-directory ownership and owner write access using the selected image, leaving existing files untouched; preparation failure aborts startup. Storage is never removed on domain delete. Named volumes are created without Floci labels when absent, so Floci-scoped prunes and label sweeps leave them alone. When unset, Floci manages each domain's storage |
| `FLOCI_SERVICES_OPENSEARCH_PROXY_BASE_PORT` | `9400` | First port in the OpenSearch proxy range |
| `FLOCI_SERVICES_OPENSEARCH_PROXY_MAX_PORT` | `9499` | Last port in the OpenSearch proxy range |
| `FLOCI_SERVICES_OPENSEARCH_KEEP_RUNNING_ON_SHUTDOWN` | `false` | Keep OpenSearch containers running when Floci stops |
| `FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_ENABLED` | `false` | Run the OpenSearch Security plugin in domains created with fine-grained access control, with an internal master user or an IAM master ARN |
| `FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_PROXY_BASE_PORT` | `9500` | First port of the range the SigV4 fronts of fine-grained OpenSearch domains listen on, in Floci |
| `FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_PROXY_MAX_PORT` | `9599` | Last port of the range the SigV4 fronts of fine-grained OpenSearch domains listen on |

### MSK (Managed Streaming for Kafka)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_MSK_ENABLED` | `true` | Enable the MSK service |
| `FLOCI_SERVICES_MSK_MOCK` | `false` | When `true`, clusters are created instantly without a real Redpanda container |
| `FLOCI_SERVICES_MSK_DEFAULT_IMAGE` | `redpandadata/redpanda:v26.3.1` | Docker image for Kafka/Redpanda brokers |
| `FLOCI_SERVICES_MSK_NODE_EXPORTER_IMAGE` | `prom/node-exporter:v1.13.1` | Docker image of the node exporter a cluster's brokers serve on port 11002 when its open monitoring enables it |

### Amazon MQ

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_AMAZONMQ_ENABLED` | `true` | Enable the Amazon MQ service |
| `FLOCI_SERVICES_AMAZONMQ_MOCK` | `false` | When `true`, brokers are created instantly without a real RabbitMQ container |
| `FLOCI_SERVICES_AMAZONMQ_DEFAULT_IMAGE` | `rabbitmq:3-management` | Docker image for RabbitMQ broker containers |
| `FLOCI_SERVICES_AMAZONMQ_AMQP_HOST_PORT_BASE` | `5672` | First host port in the range the AMQP listener is published on |
| `FLOCI_SERVICES_AMAZONMQ_AMQP_HOST_PORT_MAX` | `5699` | Last host port in the AMQP range |
| `FLOCI_SERVICES_AMAZONMQ_CONSOLE_HOST_PORT_BASE` | `15672` | First host port in the range the management console is published on |
| `FLOCI_SERVICES_AMAZONMQ_CONSOLE_HOST_PORT_MAX` | `15699` | Last host port in the console range |

### Managed Service for Apache Flink (Kinesis Analytics V2)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_KINESIS_ANALYTICS_ENABLED` | `true` | Enable the Managed Flink (Kinesis Analytics V2) service |
| `FLOCI_SERVICES_KINESIS_ANALYTICS_MOCK` | `false` | When `true`, applications start instantly without a real Flink container |
| `FLOCI_SERVICES_KINESIS_ANALYTICS_DEFAULT_IMAGE` | _(unset)_ | Optional image override; when unset, the image is chosen from the requested `RuntimeEnvironment` (e.g. `FLINK-1_19` → `apache/flink:1.19`) |

### ECR (Elastic Container Registry)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ECR_ENABLED` | `true` | Enable the ECR service |
| `FLOCI_SERVICES_ECR_REGISTRY_IMAGE` | `registry:2` | Docker image for the ECR registry sidecar |
| `FLOCI_SERVICES_ECR_REGISTRY_CONTAINER_NAME` | `floci-ecr-registry` | Name of the ECR registry sidecar container. The naming helper normalises it to `floci-aws-ecr-registry` |
| `FLOCI_SERVICES_ECR_REGISTRY_BASE_PORT` | `5100` | First private loopback port for the backing registry |
| `FLOCI_SERVICES_ECR_REGISTRY_MAX_PORT` | `5199` | Last private loopback port for the backing registry |
| `FLOCI_SERVICES_ECR_TLS_ENABLED` | `false` | Enable TLS for the ECR registry |
| `FLOCI_SERVICES_ECR_KEEP_RUNNING_ON_SHUTDOWN` | `true` | Keep the ECR registry container running when Floci stops |
| `FLOCI_SERVICES_ECR_URI_STYLE` | `hostname` | Repository URI style: `hostname` (`<account>.dkr.ecr.<region>.localhost`) or `path` |
| `FLOCI_SERVICES_ECR_PREFER_LOCAL_IMAGES` | `true` | Use an AWS-shaped ECR image URI as-is when the Docker daemon already has that image, instead of rewriting it to the loopback registry |
| `FLOCI_SERVICES_ECR_DOCKER_NETWORK` | _(none)_ | Docker network for the ECR registry container |
| `FLOCI_SERVICES_ECR_LIFECYCLE_SWEEP_ENABLED` | `true` | Apply repository lifecycle policies in the background, expiring the images their rules select |
| `FLOCI_SERVICES_ECR_LIFECYCLE_SWEEP_INTERVAL_SECONDS` | `60` | How often the lifecycle sweep runs |

### EKS (Elastic Kubernetes Service)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EKS_ENABLED` | `true` | Enable the EKS service |
| `FLOCI_SERVICES_EKS_MOCK` | `false` | When `true`, clusters are created instantly without a real container |
| `FLOCI_SERVICES_EKS_PROVIDER` | `k3s` | Kubernetes provider (`k3s`) |
| `FLOCI_SERVICES_EKS_DEFAULT_IMAGE` | `rancher/k3s:v1.36.0-k3s1` | Docker image for EKS clusters |
| `FLOCI_SERVICES_EKS_IMAGE_TEMPLATE` | _(none)_ | Format string for custom k3s images (e.g. `myrepo/k3s:v%s`), taking cluster version |
| `FLOCI_SERVICES_EKS_API_SERVER_BASE_PORT` | `6500` | First port in the Kubernetes API server range |
| `FLOCI_SERVICES_EKS_API_SERVER_MAX_PORT` | `6599` | Last port in the Kubernetes API server range |
| `FLOCI_SERVICES_EKS_KEEP_RUNNING_ON_SHUTDOWN` | `false` | Keep EKS containers running when Floci stops |
| `FLOCI_SERVICES_EKS_CONTROL_PLANE_RUNS_PODS_WITHOUT_NODES` | `true` | Run user pods on the k3s node of a cluster with no managed node group and no Auto Mode compute; `false` taints the node so they stay `Pending`, as on EKS |
| `FLOCI_SERVICES_EKS_DOCKER_NETWORK` | _(none)_ | Docker network for EKS containers |

### ECS (Elastic Container Service)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ECS_ENABLED` | `true` | Enable the ECS service |
| `FLOCI_SERVICES_ECS_MOCK` | `false` | When `true`, tasks are registered but not actually run |
| `FLOCI_SERVICES_ECS_PUBLISH_AWSVPC_PORTS_TO_HOST` | `false` | Publish `awsvpc` task ports on stable Docker host ports for host-side clients |
| `FLOCI_SERVICES_ECS_SHARED_TASK_NETWORK` | `false` | Put an `awsvpc` task's containers in one network namespace, held by a helper container, so they reach each other on `localhost` as on Fargate. Applies while security-group enforcement is off and needs no privileges, so it works on rootless Docker and Podman |
| `FLOCI_SERVICES_ECS_DEFAULT_MEMORY_MB` | `512` | Default task memory when not specified in the task definition |
| `FLOCI_SERVICES_ECS_DEFAULT_CPU_UNITS` | `256` | Default task CPU units when not specified in the task definition |
| `FLOCI_SERVICES_ECS_DOCKER_NETWORK` | _(none)_ | Docker network for ECS task containers |
| `FLOCI_SERVICES_ECS_HOST_VOLUME_ROOTS` | _(none)_ | Comma-separated allowlist of parent directories host volume `sourcePath`s and container device `hostPath`s must resolve under. By default (unset, and `ALLOW_UNSAFE_HOST_VOLUMES=false`) every host volume `sourcePath` and device `hostPath` is rejected |
| `FLOCI_SERVICES_ECS_ALLOW_PRIVILEGED_CONTAINERS` | `false` | Allow EC2 task containers requesting `privileged: true`, or adding a capability outside Docker's default set and `SYS_PTRACE`, to run on the host. See [ECS](../services/ecs.md) |
| `FLOCI_SERVICES_ECS_ALLOW_UNSAFE_HOST_VOLUMES` | `false` | Allow any host path, bypassing `HOST_VOLUME_ROOTS`; traversal, the bare root, and the Docker socket (or an ancestor directory of it, e.g. `/var/run`) are still always rejected |
| `FLOCI_SERVICES_ECS_RECONCILE_CONTAINERS_ON_STARTUP` | `true` | On startup, in Docker mode, remove the ECS containers a previous run of this Floci left on the daemon (matched by resource namespace and API port) before replacement tasks start |
| `FLOCI_SERVICES_ECS_IMAGE_PULL_BEHAVIOR` | `default` | How task images are pulled at launch, with the values and semantics of the ECS agent's `ECS_IMAGE_PULL_BEHAVIOR`: `default` pulls every launch and falls back to the cached image, `always` fails the task when the pull fails, `once` pulls once per Floci process, `prefer-cached` pulls only when nothing is cached |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_ENABLED` | `false` | Vend real task IAM role credentials to task containers over the AWS container-credentials contract. Requires `FLOCI_SERVICES_ECS_DOCKER_NETWORK` to name a user-defined Docker network: the default bridge will not work |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_TTL_SECONDS` | `21600` | Lifetime of the vended credentials. Matches the six hours AWS documents for task-role credentials |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_PORT` | `51679` | Port on the Floci host serving the credentials endpoint. Not the address task containers use, which is always `169.254.170.2:80` |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_HOST` | (unset) | The one address the credentials server listens on. Unset, it listens only where the per-network proxies forward: on every address when Floci runs in a container whose `QUARKUS_HTTP_HOST` is a wildcard, as the Docker image's is, since the port is published nowhere; otherwise on `127.0.0.1`, the `docker0` bridge address, Floci's own Docker network addresses in a container, opened as it joins those networks, and `FLOCI_DOCKER_HOST_OVERRIDE` when that is an address of this host. Never on every address natively. The server has no authentication of its own, so an address outside loopback needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE` |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_PROXY_IMAGE` | `floci/network-helper:local` | Image for the per-network proxy that holds `169.254.170.2` and forwards to the port above |

### EC2

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EC2_ENFORCE_VCPU_QUOTAS` | `false` | Opt in to EC2 Run/Start admission against current running Standard On-Demand vCPU usage |
| `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES` | `false` | Run instance containers privileged when security groups are not enforced, and launch images that boot systemd or register a kubelet. Privileged guest code controls the Docker host |
| `FLOCI_SERVICES_EC2_ENABLED` | `true` | Enable the EC2 service |
| `FLOCI_SERVICES_EC2_MOCK` | `false` | When `true`, instances are registered in state but no containers are spawned |
| `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES` | `none` | Automatic public IPv4 address of a mock instance: `none`, `documentation` (from `203.0.113.0/24`) or `fixed` (`FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS`) |
| `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS` | `127.0.0.1` | Address given to every mock instance due one when `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES` is `fixed`, and shown by an Elastic IP on its primary private address |
| `FLOCI_SERVICES_EC2_IMAGE_CATALOG_PATH` | (unset) | Path to a complete YAML image catalog replacing the bundled EC2 catalog; mount the file at this path when running in Docker |
| `FLOCI_SERVICES_EC2_IMAGE_CATALOG_OVERLAY_PATH` | (unset) | Path to a YAML image catalog merged over the catalog in effect: an entry whose `imageId` it shares replaces that entry whole, a new `imageId` is added, and `defaultDockerImage` overrides the default only when the overlay states one |
| `FLOCI_SERVICES_EC2_IMDS_PORT` | `9169` | Port for the EC2 Instance Metadata Service (IMDS) endpoint |
| `FLOCI_SERVICES_EC2_IMDS_HOST` | (unset) | The one address the IMDS server listens on. Unset, it follows `QUARKUS_HTTP_HOST`: every address when that is a wildcard, otherwise that host plus the `docker0` bridge address natively (unless `FLOCI_DNS_BRIDGE_LISTENER_ENABLED=false`) or Floci's address on each Docker network it is on in a container. An address outside loopback needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE` |
| `FLOCI_SERVICES_EC2_VPC_ROUTE_PROGRAMMING` | `true` | Program the routes of an instance's subnet route table that target an instance or a network interface into the instance's network namespace, and those of a load balancer node's or an RDS endpoint's subnet into its relay's |
| `FLOCI_SERVICES_EC2_SSH_PORT_RANGE_START` | `2200` | First port in the SSH port range for EC2 instances |
| `FLOCI_SERVICES_EC2_SSH_PORT_RANGE_END` | `2299` | Last port in the SSH port range |

### Athena

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ATHENA_ENABLED` | `true` | Enable the Athena service |
| `FLOCI_SERVICES_ATHENA_MOCK` | `false` | When `true`, queries are accepted but not executed |
| `FLOCI_SERVICES_DUCK_DEFAULT_IMAGE` | `floci/floci-duck:1.2.0` | Docker image for the DuckDB query engine, 1.2.0 or later |
| `FLOCI_SERVICES_DUCK_URL` | _(none)_ | URL of an existing floci-duck service, 1.2.0 or later. When set, Floci skips managing the container |
| `FLOCI_SERVICES_DUCK_TOKEN` | _(none)_ | Bearer token floci-duck requires on its SQL endpoints. The managed container is started with it; a service at `FLOCI_SERVICES_DUCK_URL` must be started with the same `FLOCI_DUCK_TOKEN`. Printable ASCII with no whitespace; a blank or other value stops floci-duck from being used. The token travels over plain HTTP, so a floci-duck at a remote URL should sit behind TLS or on a trusted network |

### Managed Service for Prometheus (AMP)

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APS_ENABLED` | `true` | Enable the AMP service |
| `FLOCI_SERVICES_APS_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish AMP's `AWS/Prometheus` metrics to CloudWatch once a minute: the anomaly detectors' and those Cortex counts for each workspace |
| `FLOCI_SERVICES_APS_CORTEX_IMAGE` | `quay.io/cortexproject/cortex:v1.22.0` | Docker image of the Cortex that serves the workspaces' Prometheus-compatible APIs |
| `FLOCI_SERVICES_APS_SCRAPER_IMAGE` | `prom/prometheus:v3.17.0` | Docker image of the Prometheus agent each scraper's collector runs |
| `FLOCI_SERVICES_APS_CLOUDWATCH_COLLECTOR_IMAGE` | `amazon/aws-otel-collector:v0.51.0` | Docker image of the OpenTelemetry collector (AWS's ADOT build) a scraper writing to a CloudWatch dataset runs |
| `FLOCI_SERVICES_APS_KAFKA_EXPORTER_IMAGE` | `danielqsj/kafka-exporter:v1.12.0` | Docker image of the kafka_exporter a scraper's managed Kafka exporter runs |
| `FLOCI_SERVICES_APS_OPENSEARCH_EXPORTER_IMAGE` | `prometheuscommunity/elasticsearch-exporter:v1.11.0` | Docker image of the elasticsearch_exporter a scraper's managed OpenSearch exporter runs |
| `FLOCI_SERVICES_APS_CORTEX_URL` | _(none)_ | URL of an existing Cortex, run with `-auth.enabled=true`. When set, Floci skips managing the container |
| `FLOCI_SERVICES_APS_RCF_IMAGE` | `floci/floci-sidecar-rcf:0.2.0` | Docker image of the Random Cut Forest sidecar that scores anomaly detectors |
| `FLOCI_SERVICES_APS_RCF_URL` | _(none)_ | URL of an existing Random Cut Forest sidecar. When set, Floci skips managing the container |
| `FLOCI_SERVICES_APS_ENDPOINT_STRATEGY` | `floci` | Shape of a workspace's `prometheusEndpoint`. `floci` gives `http://aps-workspaces.<region>.<suffix>:<port>/workspaces/<id>/`, the suffix being `FLOCI_HOSTNAME` or else `localhost.floci.io`, scheme and port from `FLOCI_BASE_URL`, which reaches Floci; `aws` gives the AWS form `https://aps-workspaces.<region>.<dns-suffix>/workspaces/<id>/`. Fixed when the workspace is created |

---

### Web Console (UI)

Floci starts the web console as a sidecar container the first time `/_floci/ui` is opened.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_UI_ENABLED` | `true` | Enable the web console sidecar |
| `FLOCI_SERVICES_UI_IMAGE` | `floci/floci-ui:0.12.0` | Console image to run |
| `FLOCI_SERVICES_UI_CONTAINER_NAME` | `floci-ui` | Name of the sidecar container |
| `FLOCI_SERVICES_UI_PORT` | `4500` | Host port the console is published on |
| `FLOCI_SERVICES_UI_BIND_ADDRESS` | _(none)_ | Host interface that port is published on. Unset follows `FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS`, which follows Floci's own listener |
| `FLOCI_SERVICES_UI_KEEP_RUNNING_ON_SHUTDOWN` | `false` | Leave the sidecar running when Floci stops |
| `FLOCI_SERVICES_UI_DOCKER_NETWORK` | _(none)_ | Docker network for the sidecar (overrides `FLOCI_DOCKER_NETWORK`) |
| `FLOCI_SERVICES_UI_ENDPOINT` | _(derived)_ | Floci endpoint handed to the console, instead of deriving it from the Docker host and TLS settings |
| `FLOCI_SERVICES_UI_EXTRA_ENV` | _(none)_ | Extra `KEY=VALUE` entries for the console, comma-separated (escape a literal comma as `\,`). Applied last, so an entry may override an injected default |
| `FLOCI_SERVICES_UI_INSECURE_SKIP_TLS_VERIFY` | `false` | Have the console skip TLS verification on its connection to Floci |
| `FLOCI_SERVICES_UI_INTERNAL_PORT` | _(discovered, else `4500`)_ | Port the console listens on inside its container |
| `FLOCI_SERVICES_UI_ENDPOINT_ENV` | _(none)_ | An extra variable to repeat the Floci endpoint in, for a console reading neither `AWS_ENDPOINT_URL` nor `FLOCI_ENDPOINT` |
| `FLOCI_SERVICES_UI_STATUS_PATH` | _(discovered, else `/api/health`)_ | Path the readiness probe requests on the console |
| `FLOCI_SERVICES_UI_STATUS_READY_FIELD` | _(discovered, else `status`)_ | JSON field in that response reporting readiness. Set to `none` to make any `200` count as ready |
| `FLOCI_SERVICES_UI_STATUS_READY_VALUE` | _(discovered, else `ok`)_ | Value of that field meaning the console reached Floci |
| `FLOCI_SERVICES_UI_STATUS_UNAVAILABLE_VALUE` | _(discovered, else `unavailable`)_ | Value meaning the console is up but cannot reach Floci |

The last six exist only for a console that neither follows the
[console contract](../ui/console-contract.md) nor describes itself in its image labels. Leave them
unset otherwise: setting one overrides both discovery paths.

See [Web Console](../ui/index.md) for running the console and swapping in a third-party one, and
[Console Contract v1](../ui/console-contract.md) for writing one.

## Services — Additional

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_GLUE_ENABLED` | `true` | Enable the Glue service |
| `FLOCI_SERVICES_APPSYNC_ENABLED` | `true` | Enable the AppSync service |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_ENABLED` | `true` | Enable the Bedrock Runtime service |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_CONTROL_ENABLED` | `true` | Enable the Bedrock AgentCore control plane (agent runtimes, gateways, memory, workload identity) |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_ENABLED` | `true` | Enable the Bedrock AgentCore data plane (`InvokeAgentRuntime` stub) |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_INVOKE_RESPONSE` | `{"output":"yes"}` | Canned body returned by `InvokeAgentRuntime` |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_VALIDATE_RUNTIME_EXISTS` | `false` | When `true`, `InvokeAgentRuntime` rejects unknown runtime ARNs |
| `FLOCI_SERVICES_TEXTRACT_ENABLED` | `true` | Enable the Textract service |
| `FLOCI_SERVICES_TRANSFER_ENABLED` | `true` | Enable the Transfer Family service |
| `FLOCI_SERVICES_ROUTE53_ENABLED` | `true` | Enable the Route 53 service |
| `FLOCI_SERVICES_ROUTE53_VPC_ASSOCIATION_CONTROL_PLANE_DELAY_MS` | `0` | Simulated processing window for Route 53 VPC association/auth mutations; positive values make documented overlap errors (`PriorRequestNotComplete` / `ConcurrentModification`) reproducible for retry tests |
| `FLOCI_SERVICES_ELBV2_ENABLED` | `true` | Enable the ELBv2 (ALB/NLB) service |
| `FLOCI_SERVICES_ELBV2_ALB_ZONE_RULE` | `aws` | ALB minimum-zone policy: `aws` requires two distinct ordinary Availability Zones in every region; `allow-single-zone` explicitly permits one. Per-region YAML overrides take precedence. |
| `FLOCI_SERVICES_ELBV2_MOCK` | `false` | When `true`, load balancers are registered but no containers are spawned |
| `FLOCI_SERVICES_ELBV2_MAX_HEALTH_CHECK_INTERVAL_MILLIS` | `0` | Optional local health probe interval ceiling in milliseconds. Zero preserves target group intervals; positive values accelerate probes without changing their timeouts or success thresholds. Negative values reject startup |
| `FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE` | `true` | Reuse backend HTTP/1.x connections for ordinary HTTP forwarding. Set to `false` for fresh connections per request; HTTP/2 connections to `HTTP2` and `GRPC` target groups, WebSocket and TCP transports are unaffected. See [backend connection reuse](../services/elb.md#backend-connection-reuse) |
| `FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE_TIMEOUT_SECONDS` | `60` | Default idle-pool timeout for backend HTTP connections, in non-negative seconds; `0` disables expiry. It covers HTTP/2 connections to `HTTP2` and `GRPC` target groups even when reuse is off. An HTTP/1.x target's advertised `Keep-Alive` timeout overrides it. Does not time out active responses or WebSockets |
| `FLOCI_SERVICES_ELBV2_ADDRESSES_IN_VPC` | `false` | Give each Application and Network Load Balancer an address in each of its subnets, serving every listener, and resolve its DNS name to them. See [addresses in a VPC](../services/elb.md#addresses-in-a-vpc) |
| `FLOCI_SERVICES_ELBV2_ACCESS_LOGS_ENABLED` | `true` | Deliver the access logs of Application Load Balancers whose `access_logs.s3.*` attributes enable them |
| `FLOCI_SERVICES_ELBV2_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` | `60` | How often waiting access log entries are delivered to their buckets |
| `FLOCI_SERVICES_AUTOSCALING_ENABLED` | `true` | Enable the Auto Scaling service |
| `FLOCI_SERVICES_AMPLIFY_ENABLED` | `true` | Enable the AWS Amplify service |
| `FLOCI_SERVICES_AMPLIFY_DEFAULT_BUILD_IMAGE` | `node:22` | Docker image the builds of AWS Amplify's `StartJob` run in |
| `FLOCI_SERVICES_AMPLIFYGEN3_AUTH_IMAGE` | `node:24-alpine` | Image that runs the sign-in of AWS Amplify Gen 3 backends; it needs Node.js and npm |
| `FLOCI_SERVICES_AMPLIFYGEN3_AUTH_URL` | _(none)_ | `http://` URL of a sign-in server of AWS Amplify Gen 3 backends that runs already. When set, Floci starts no container for it |
| `FLOCI_SERVICES_AMPLIFYGEN3_BUILD_IMAGE` | `node:24` | Docker image the builds and servers of AWS Amplify Gen 3 run in |
| `FLOCI_SERVICES_AMPLIFYGEN3_DATA_API_IMAGE` | `postgrest/postgrest:v14.18` | PostgREST image of the Data API of AWS Amplify Gen 3 backends |
| `FLOCI_SERVICES_AMPLIFYGEN3_DATABASE_IMAGE` | `postgres:17-alpine` | Docker image of the databases of AWS Amplify Gen 3 backends |
| `FLOCI_SERVICES_AMPLIFY_DOCKER_NETWORK` | _(none)_ | Docker network for the containers of AWS Amplify builds and servers |
| `FLOCI_SERVICES_AMPLIFYBACKEND_ENABLED` | `true` | Enable the AWS Amplify Backend service |
| `FLOCI_SERVICES_AMPLIFYGEN3_ENABLED` | `true` | Enable the AWS Amplify Gen 3 service |
| `FLOCI_SERVICES_AMPLIFYUIBUILDER_ENABLED` | `true` | Enable the AWS Amplify UI Builder service |
| `FLOCI_SERVICES_AMPLIFYUIBUILDER_CODEGEN_IMAGE` | `node:22-alpine` | Docker image the code generation jobs of AWS Amplify UI Builder run in |
| `FLOCI_SERVICES_AMPLIFYUIBUILDER_DOCKER_NETWORK` | _(none)_ | Docker network for the containers of AWS Amplify UI Builder's code generation jobs |
| `FLOCI_SERVICES_CODEBUILD_ENABLED` | `true` | Enable the CodeBuild service |
| `FLOCI_SERVICES_CODEBUILD_DOCKER_NETWORK` | _(none)_ | Docker network for CodeBuild build containers |
| `FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS` | `false` | Allow builds with `privilegedMode` to run their container with Docker privilege on the host. See [privileged builds](../services/codebuild.md) |
| `FLOCI_SERVICES_CODEDEPLOY_ENABLED` | `true` | Enable the CodeDeploy service |
| `FLOCI_SERVICES_CODEPIPELINE_SOURCE_POLL_INTERVAL_MS` | `500` | How often (ms) the CodePipeline S3 source poller checks a configured `S3Bucket`/`S3ObjectKey` for a new object revision |
| `FLOCI_SERVICES_NETWORKFIREWALL_ENABLED` | `true` | Enable the AWS Network Firewall service |
| `FLOCI_SERVICES_SERVICEQUOTAS_ENABLED` | `true` | Enable the Service Quotas service |
| `FLOCI_SERVICES_SERVICEQUOTAS_STANDARD_ON_DEMAND_VCPUS` | `5` | Non-negative applied Standard On-Demand vCPU quota reported per account and region; EC2 checks current running usage against it only when `FLOCI_SERVICES_EC2_ENFORCE_VCPU_QUOTAS` is `true` |
| `FLOCI_SERVICES_RAM_ENABLED` | `true` | Enable the AWS RAM service |
| `FLOCI_SERVICES_BACKUP_ENABLED` | `true` | Enable the AWS Backup service |
| `FLOCI_SERVICES_BACKUP_JOB_COMPLETION_DELAY_SECONDS` | `3` | Simulated delay before backup jobs transition to `COMPLETED` |
| `FLOCI_SERVICES_FIS_ENABLED` | `true` | Enable the AWS Fault Injection Service management API |
| `FLOCI_SERVICES_FIS_INJECT_API_ANY_SERVICE` | `false` | Let the FIS `aws:fis:inject-api-*` actions target any service namespace, not only `ec2` and `kinesis` |
| `FLOCI_SERVICES_RESOURCEEXPLORER2_ENABLED` | `true` | Enable the Resource Explorer 2 service |
| `FLOCI_SERVICES_APPCONFIG_ENABLED` | `true` | Enable the AppConfig service |
| `FLOCI_SERVICES_APPCONFIGDATA_ENABLED` | `true` | Enable the AppConfig Data service |
| `FLOCI_SERVICES_APPLICATIONAUTOSCALING_ENABLED` | `true` | Enable the Application Auto Scaling service |
| `FLOCI_SERVICES_CLOUDHSMV2_ENABLED` | `true` | Enable the AWS CloudHSM v2 service |
| `FLOCI_SERVICES_DETECTIVE_ENABLED` | `true` | Enable the Amazon Detective service |
| `FLOCI_SERVICES_EC2INSTANCECONNECT_ENABLED` | `true` | Enable the EC2 Instance Connect service |
| `FLOCI_SERVICES_EFS_ENABLED` | `true` | Enable the Amazon EFS service |
| `FLOCI_SERVICES_EMRSERVERLESS_ENABLED` | `true` | Enable the EMR Serverless service |
| `FLOCI_SERVICES_IOTDATA_ENABLED` | `true` | Enable the IoT Data service |
| `FLOCI_SERVICES_KINESISVIDEO_ENABLED` | `true` | Enable the Kinesis Video Streams service |
| `FLOCI_SERVICES_LIGHTSAIL_ENABLED` | `true` | Enable the Amazon Lightsail service |
| `FLOCI_SERVICES_MACIE2_ENABLED` | `true` | Enable the Amazon Macie service |
| `FLOCI_SERVICES_OBSERVABILITYADMIN_ENABLED` | `true` | Enable the CloudWatch Observability Admin service |
| `FLOCI_SERVICES_ROLESANYWHERE_ENABLED` | `true` | Enable the IAM Roles Anywhere service |
| `FLOCI_SERVICES_ROUTE53RESOLVER_ENABLED` | `true` | Enable the Route 53 Resolver service |
| `FLOCI_SERVICES_S3VECTORS_ENABLED` | `true` | Enable the S3 Vectors service |
| `FLOCI_SERVICES_SAGEMAKER_ENABLED` | `true` | Enable the Amazon SageMaker service |
| `FLOCI_SERVICES_WAFV2_ENABLED` | `true` | Enable the AWS WAF v2 service |
| `FLOCI_SERVICES_XRAY_ENABLED` | `true` | Enable the AWS X-Ray service |
| `FLOCI_SERVICES_SAGEMAKER_DOCKER_NETWORK` | _(none)_ | Docker network for SageMaker containers |
| `FLOCI_SERVICES_SAGEMAKER_GPU_ENABLED` | `false` | Attach local GPUs to training and processing containers. See [GPU-backed training](../services/sagemaker.md#gpu-backed-training) |
| `FLOCI_SERVICES_SAGEMAKER_GPU_MODE` | `cdi` | How the GPU request reaches the daemon: `cdi`, `device-ids` or `count` |
| `FLOCI_SERVICES_SAGEMAKER_GPU_DEVICES` | _(none)_ | Comma-separated devices Floci may hand out in `cdi` and `device-ids` modes; unset allows none |

The shared Docker network uses `FLOCI_DOCKER_NETWORK`. The former `FLOCI_SERVICES_DOCKER_NETWORK` remains a deprecated alias; the canonical key wins when both are explicitly set at the same configuration priority.
