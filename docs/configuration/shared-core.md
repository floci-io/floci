# Shared Core Settings

This emulator uses floci-core 0.7.0. Shared settings live under `floci.*` and use the same environment-variable prefix as the emulator's other settings.

## Canonical settings

Use these names for new configuration. Defaults below include bundled `application.yml` values, which can override the core mapping defaults. Container images and launch configuration can override them again.

| Property | Environment variable | Default | Purpose |
|---|---|---|---|
| `floci.storage.mode` | `FLOCI_STORAGE_MODE` | `memory` | Storage backend: memory, persistent, hybrid or wal. |
| `floci.storage.persistent-path` | `FLOCI_STORAGE_PERSISTENT_PATH` | `./data` | Directory for persisted state. |
| `floci.storage.memory.load-on-start` | `FLOCI_STORAGE_MEMORY_LOAD_ON_START` | `false` | Load existing JSON seed files when memory stores open; memory writes remain in memory. |
| `floci.storage.prune-volumes-on-delete` | `FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE` | `false` | Remove Floci-managed named Docker volumes on resource deletion in persistent modes. Memory mode removes managed volumes regardless of this flag. In both cases the ECR registry's volume stays [when another Floci can have images in it](storage.md#volume-lifecycle). Operator-owned OpenSearch storage created with `FLOCI_SERVICES_OPENSEARCH_DATA_VOLUME` is always retained. |
| `floci.storage.wal.compaction-interval-ms` | `FLOCI_STORAGE_WAL_COMPACTION_INTERVAL_MS` | `30000` | WAL compaction interval in milliseconds. |
| `floci.storage.hybrid.flush-interval` | `FLOCI_STORAGE_HYBRID_FLUSH_INTERVAL` | `PT5S` | Core fallback interval. AWS stores use per-service intervals instead; see below. |
| `floci.docker.host-override` | `FLOCI_DOCKER_HOST_OVERRIDE` | `(unset)` | Address sidecar containers use to reach the emulator. |
| `floci.docker.network` | `FLOCI_DOCKER_NETWORK` | `(unset)` | Docker network used by sidecar containers. |
| `floci.docker.api-timeout` | `FLOCI_DOCKER_API_TIMEOUT` | `300s` | Docker API timeout, as a duration. |
| `floci.tls.enabled` | `FLOCI_TLS_ENABLED` | `false` | Enable TLS. |
| `floci.tls.https-port` | `FLOCI_TLS_HTTPS_PORT` | `443` | Additional HTTPS port; 0 disables it. |
| `floci.jackson.max-string-length` | `FLOCI_JACKSON_MAX_STRING_LENGTH` | `100000000` | JSON string-length limit for core-configured request mappers; see scope below. |

## Memory seed files

With `storage.mode=memory`, enable `storage.memory.load-on-start` to read an existing `<name>.json` file once when a store opens. Missing files start empty; unreadable or invalid seeds fail store initialization. Memory changes are not written back, and reset preserves the seed for a fresh process or factory to load again. WAL snapshots and journals are not seed inputs.

Partitioned store directories are not memory seed inputs. Rekognition's indexed faces (`rekognition-faces/`), Security Hub findings (`securityhub-findings/`) and DynamoDB items with `item-layout=per-table` (`dynamodb-items/`) start empty when only those directories exist, even if their collections, tables or other metadata load from separate JSON seeds. In memory mode, these stores use the single-file backend and look for `rekognition-faces.json`, `securityhub-findings.json` or `dynamodb-items.json` instead.

## WAL recovery archives

Core 0.4.0 can retain `<name>.wal.recovery-<id>` diagnostic archives while recovering pending removals after a failed WAL append. These files can contain old or deleted data and are not replay inputs. See [WAL recovery archives](storage.md#wal-recovery-archives) for retention and cleanup guidance.

## Jackson string length

Set `FLOCI_JACKSON_MAX_STRING_LENGTH` before startup to change the JSON string-length limit for the Quarkus-managed request mapper. Its effective default is `100000000`. The shared core default is `100000000`; Azure's bundled configuration retains `536870912`.

For example, to allow longer JSON strings in requests:

```sh
export FLOCI_JACKSON_MAX_STRING_LENGTH=600000000
```

The equivalent application configuration is:

```yaml
floci:
  jackson:
    max-string-length: 600000000
```

AWS's ordinary `JacksonConfig.jsonMapper()` and related regular mapper builders keep the fixed `20000000` string limit. The large-payload builder, whose mappers read a request before its operation does, has none: the HTTP request-body limit bounds it. Ordinary standalone mapper builders retain their own defaults, so it is not an emulator-wide override for every JSON reader. HTTP request-body size limits are configured separately. Increasing it can increase memory use; choose a limit appropriate for the payloads and memory available. Restart the emulator after changing it because request mappers capture constraints when they are constructed.

## Storage flush intervals

`floci.storage.hybrid.flush-interval` is the shared core fallback. AWS resolves a per-service interval for every store through its service catalog, with a `5000` millisecond fallback, so changing the global value does not change AWS store flush timing. Use the per-service `floci.storage.services.<service>.flush-interval-ms` settings where exposed, for example `floci.storage.services.rekognition.flush-interval-ms` (`FLOCI_STORAGE_SERVICES_REKOGNITION_FLUSH_INTERVAL_MS`). These AWS settings remain numeric milliseconds.

## Legacy aliases

Existing names below remain accepted. Prefer the canonical names for new deployments. At equal configuration-source priority, the canonical value wins. A higher-priority legacy value, such as an environment variable, can override a lower-priority bundled canonical default. Expressions are expanded before numeric conversion.

| Legacy property | Legacy environment variable | Canonical property | Canonical environment variable | Conversion |
|---|---|---|---|---|
| `floci.docker.api-timeout-seconds` | `FLOCI_DOCKER_API_TIMEOUT_SECONDS` | `floci.docker.api-timeout` | `FLOCI_DOCKER_API_TIMEOUT` | Numeric seconds to duration |
| `floci.ecr-base-uri` | `FLOCI_ECR_BASE_URI` | `floci.services.lambda.ecr-base-uri` | `FLOCI_SERVICES_LAMBDA_ECR_BASE_URI` | Value unchanged |
| `floci.max-request-size` | `FLOCI_MAX_REQUEST_SIZE` | `floci.protocols.max-request-size` | `FLOCI_PROTOCOLS_MAX_REQUEST_SIZE` | Value unchanged |
| `floci.services.docker-network` | `FLOCI_SERVICES_DOCKER_NETWORK` | `floci.docker.network` | `FLOCI_DOCKER_NETWORK` | Value unchanged |
| `floci.services.lambda.docker-host-override` | `FLOCI_SERVICES_LAMBDA_DOCKER_HOST_OVERRIDE` | `floci.docker.host-override` | `FLOCI_DOCKER_HOST_OVERRIDE` | Value unchanged |
| `floci.tls.aws-https-port` | `FLOCI_TLS_AWS_HTTPS_PORT` | `floci.tls.https-port` | `FLOCI_TLS_HTTPS_PORT` | Value unchanged |

Canonical durations accept values such as `5s` or `PT5S`; legacy numeric millisecond/second aliases retain their original units.

The shared settings include storage, Docker, TLS, Jackson and lifecycle groups. Emulator-specific settings remain in this emulator's configuration reference. For every mapped key, declared and bundled defaults, and source locations, see the [shared configuration inventory](https://github.com/floci-io/floci-core/blob/main/contract/config-keys/config-keys.md) and [accepted alias inventory](https://github.com/floci-io/floci-core/blob/main/contract/config-keys/legacy-keys.md).
