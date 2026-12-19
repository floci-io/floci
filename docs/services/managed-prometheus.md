# Amazon Managed Service for Prometheus (AMP)

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566`

Floci implements the AMP **workspace** and **rule groups namespace** lifecycles — the surface
Terraform's and Pulumi's `aws_prometheus_workspace` and `aws_prometheus_rule_group_namespace`
resources use — plus tagging through the shared `/tags/{resourceArn}` dispatcher. Alert manager
definitions, scrapers and logging configurations are not implemented.

A workspace's **Prometheus-compatible APIs** (remote write, queries, series, labels, metadata,
rules, alerts and the Alertmanager v2 API) are served by a real
[Cortex](https://cortexmetrics.io/) container, the open-source project AWS describes AMP as
powered by. See [Prometheus-compatible APIs](#prometheus-compatible-apis).

## Emulation notes

- A workspace is **ACTIVE from birth**. Real AMP answers the create `202` with status
  `CREATING`; Floci provisions nothing, so `DescribeWorkspace` reports `ACTIVE` immediately and
  the Terraform provider's create waiter (`CREATING` → `ACTIVE`) completes on its first poll.
- `DeleteWorkspace` removes the workspace immediately; a subsequent `DescribeWorkspace` returns
  `ResourceNotFoundException` (404), which the provider's delete waiter treats as gone.
- `prometheusEndpoint` names a host Floci serves, `http://aps-workspaces.<region>.localhost.floci.io:4566/workspaces/<id>/`
  by default, so a client that sends a SigV4 request signed for `aps` to it reaches the
  workspace's Prometheus-compatible APIs. `FLOCI_HOSTNAME` replaces `localhost.floci.io`, and the
  scheme and port follow `FLOCI_BASE_URL`. `FLOCI_SERVICES_APS_ENDPOINT_STRATEGY=aws` reports
  AWS's form (`https://aps-workspaces.<region>.<dns-suffix>/workspaces/<id>/`) instead. The value
  is fixed when the workspace is created.
- The `alias` parameter of `ListWorkspaces` is a **prefix** filter, matching the provider's
  `alias_prefix` data-source argument.
- `CreateWorkspace` deduplicates requests with the same case-sensitive `clientToken` in
  the calling account and region. Tokens accept 1–64 printable ASCII characters excluding
  spaces. A retry returns the original response; changing the alias, tags or KMS key with
  the same token returns `ConflictException` (409). Receipts use the configured storage
  mode and are committed atomically with the workspace in the same store. They remain
  until that state is cleared, including after workspace deletion; token
  expiry is not emulated. Requests without a token create independently.
- `kmsKeyArn` is stored and echoed back but no encryption is performed.
- A rule groups namespace is **ACTIVE from birth** for the same reason, so the provider's
  create (`CREATING` → `ACTIVE`) and update (`UPDATING` → `ACTIVE`) waiters complete on their
  first poll.
- The `data` blob is stored and returned byte for byte. Floci does not parse or validate the
  Prometheus rules it contains, so an invalid rule file is accepted.
- Rule groups namespaces live inside their workspace: `DeleteWorkspace` deletes the namespaces
  it holds, and every namespace operation on an unknown workspace returns
  `ResourceNotFoundException` (404).
- Creating a namespace whose name already exists in the workspace returns `ConflictException`
  (409). `PutRuleGroupsNamespace` requires an existing namespace and returns
  `ResourceNotFoundException` (404) otherwise.
- The `name` parameter of `ListRuleGroupsNamespaces` is a **prefix** filter, like `alias` on
  `ListWorkspaces`.
- Namespace names are validated against AMP's documented constraints (1 to 128 characters
  matching `.*[0-9A-Za-z][-.0-9A-Z_a-z]*.*`). Floci additionally rejects `/`, because the
  namespace is addressed as a single path segment.
- `clientToken` on `CreateRuleGroupsNamespace` is accepted and ignored: namespace creates
  are not deduplicated.
- The shared tags dispatcher rejects an ARN whose service, region or account does not match the
  request with `ValidationException` (400), rather than resolving it against the request's own
  region.

## Prometheus-compatible APIs

AWS documents these APIs in the AMP user guide rather than in the service's API model. Floci reads
the list from `src/main/resources/aws/aps-prometheus-apis.json`, which
`tools/aws/regen_aps_prometheus_apis.py` generates from the guide's
[Prometheus-compatible APIs](https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-APIReference-Prometheus-Compatible-Apis.html)
page and the page of each API it lists (`make aps-prometheus-apis-sync`).

| API | Method and path |
|---|---|
| `RemoteWrite` | `POST /workspaces/{workspaceId}/api/v1/remote_write` |
| `QueryMetrics` | `GET`, `POST /workspaces/{workspaceId}/api/v1/query` and `/api/v1/query_range` |
| `GetSeries` | `GET`, `POST /workspaces/{workspaceId}/api/v1/series` |
| `GetLabels` | `GET`, `POST /workspaces/{workspaceId}/api/v1/labels`; `GET /workspaces/{workspaceId}/api/v1/label/{label-name}/values` |
| `GetMetricMetadata` | `GET /workspaces/{workspaceId}/api/v1/metadata` |
| `ListRules` | `GET /workspaces/{workspaceId}/api/v1/rules` |
| `ListAlerts` | `GET /workspaces/{workspaceId}/api/v1/alerts` |
| `CreateAlertManagerAlerts` | `POST /workspaces/{workspaceId}/alertmanager/api/v2/alerts` |
| `ListAlertManagerAlerts` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/alerts` |
| `ListAlertManagerAlertGroups` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/alerts/groups` |
| `ListAlertManagerReceivers` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/receivers` |
| `GetAlertManagerStatus` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/status` |
| `ListAlertManagerSilences` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/silences` |
| `PutAlertManagerSilences` | `POST /workspaces/{workspaceId}/alertmanager/api/v2/silences` |
| `GetAlertManagerSilence` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/silence/{silenceID}` |
| `DeleteAlertManagerSilence` | `DELETE /workspaces/{workspaceId}/alertmanager/api/v2/silence/{silenceID}` |

- A request reaches these APIs when it is **signed for `aps`** (the SigV4 credential scope's
  service). Prometheus's `remote_write` with `sigv4`, Grafana's SigV4 data source, `awscurl
  --service aps` and the AWS SDKs' signers all do. A request that is not signed for `aps` is
  routed as before, to S3 for example.
- The workspace must exist in the caller's account and region; otherwise the answer is
  `ResourceNotFoundException` (404), as for the control plane. A method the API does not list for
  the path is answered with `405 Method Not Allowed` and an `Allow` header. Only the paths above
  reach Cortex.
- Each workspace is its own Cortex tenant, `<accountId>_<workspaceId>`, so workspaces never see
  each other's series. Floci sets the tenant on every request and drops any `X-Scope-OrgID` the
  client sent, along with its credentials.
- Cortex's answers, their status codes and bodies included, are passed through unchanged. If
  Cortex cannot be started or reached, the answer is `InternalServerException` (500).
- Rule groups namespaces and alert manager definitions do not reach Cortex yet, so `ListRules`
  and `ListAlerts` return empty lists, and the Alertmanager APIs answer as Cortex does for a tenant
  with no Alertmanager configuration: `404` with `the Alertmanager is not configured`.

### The Cortex container

The first request to a workspace's Prometheus-compatible APIs starts one shared
`quay.io/cortexproject/cortex` container in single-process mode, which every workspace uses.
Cortex trusts the tenant header it is sent, so its port is published on the host's loopback
interface only, and clients reach it through Floci. Containers on Floci's Docker network can still
reach it directly, as they can Floci's other backends. Floci running natively with its Docker
daemon reached over SSH cannot reach that remote loopback, so it starts no container there and
answers `InternalServerException`: set `FLOCI_SERVICES_APS_CORTEX_URL` to a Cortex it can reach.
The container keeps no volume, so
samples, like a managed Reposilite's packages for CodeArtifact, last until Floci stops or its
state is reset, whatever the storage mode. Workspaces themselves still follow the storage mode.
With TLS on, creating a workspace adds its Region's endpoint host to Floci's certificate, so a
client that verifies TLS accepts the `https` endpoint it was given.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APS_CORTEX_IMAGE` | `quay.io/cortexproject/cortex:v1.22.0` | Cortex image the managed container runs |
| `FLOCI_SERVICES_APS_CORTEX_URL` | _(none)_ | URL of a Cortex to use instead, run with `-auth.enabled=true`. Floci then manages no container |
| `FLOCI_SERVICES_APS_ENDPOINT_STRATEGY` | `floci` | Shape of `prometheusEndpoint`: `floci` or `aws` (see above) |

### IAM

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, the Prometheus-compatible APIs are **not
checked yet**: their IAM actions (`aps:RemoteWrite`, `aps:QueryMetrics` and the rest) are not in
the API model Floci generates its route table from, so a request to them is allowed whatever the
caller's policies say. The workspace check above still applies.

## Supported Operations

| Operation | Method and path | Description |
|---|---|---|
| `CreateWorkspace` | `POST /workspaces` | Creates a workspace (`202`); returns `workspaceId`, `arn`, `status`, `tags` |
| `DescribeWorkspace` | `GET /workspaces/{workspaceId}` | Returns the workspace description including `prometheusEndpoint` |
| `ListWorkspaces` | `GET /workspaces` | Lists workspaces; `alias` prefix filter, `maxResults`/`nextToken` pagination |
| `UpdateWorkspaceAlias` | `POST /workspaces/{workspaceId}/alias` | Updates the alias (`204`) |
| `DeleteWorkspace` | `DELETE /workspaces/{workspaceId}` | Deletes the workspace and its rule groups namespaces (`202`) |
| `CreateRuleGroupsNamespace` | `POST /workspaces/{workspaceId}/rulegroupsnamespaces` | Creates a namespace (`202`); returns `name`, `arn`, `status`, `tags` |
| `DescribeRuleGroupsNamespace` | `GET /workspaces/{workspaceId}/rulegroupsnamespaces/{name}` | Returns the namespace description including `data` |
| `ListRuleGroupsNamespaces` | `GET /workspaces/{workspaceId}/rulegroupsnamespaces` | Lists namespaces; `name` prefix filter, `maxResults`/`nextToken` pagination |
| `PutRuleGroupsNamespace` | `PUT /workspaces/{workspaceId}/rulegroupsnamespaces/{name}` | Replaces the namespace `data` (`202`) |
| `DeleteRuleGroupsNamespace` | `DELETE /workspaces/{workspaceId}/rulegroupsnamespaces/{name}` | Deletes the namespace (`202`) |
| `ListTagsForResource` | `GET /tags/{resourceArn}` | Lists workspace or namespace tags (shared tags dispatcher) |
| `TagResource` | `POST /tags/{resourceArn}` | Adds or overwrites workspace or namespace tags (`200`) |
| `UntagResource` | `DELETE /tags/{resourceArn}?tagKeys=...` | Removes workspace or namespace tags (`200`) |
