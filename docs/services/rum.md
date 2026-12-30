# CloudWatch RUM

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566`

Floci implements the CloudWatch RUM app-monitor management lifecycle, the events the monitors collect, the extended and custom metrics derived from them, resource policies and tags. App monitors are isolated by account and region and use the configured Floci storage mode.

## Supported Operations

| Operation | Method and path | Description |
|---|---|---|
| `CreateAppMonitor` | `POST /appmonitor` | Create an app monitor |
| `GetAppMonitor` | `GET /appmonitor/{name}` | Return an app monitor and its configuration |
| `UpdateAppMonitor` | `PATCH /appmonitor/{name}` | Update the supplied configuration fields |
| `DeleteAppMonitor` | `DELETE /appmonitor/{name}` | Delete an app monitor |
| `ListAppMonitors` | `POST /appmonitors` | List app-monitor summaries with pagination |
| `PutRumEvents` | `POST /appmonitors/{id}/` | Store a batch of events from one user session |
| `GetAppMonitorData` | `POST /appmonitor/{name}/data` | Return the events of a time range, with filters and pagination |
| `PutResourcePolicy` | `PUT /appmonitor/{name}/policy` | Attach or replace a monitor's resource policy |
| `GetResourcePolicy` | `GET /appmonitor/{name}/policy` | Return a monitor's resource policy |
| `DeleteResourcePolicy` | `DELETE /appmonitor/{name}/policy` | Remove a monitor's resource policy |
| `PutRumMetricsDestination` | `POST /rummetrics/{name}/metricsdestination` | Create or update a destination for a monitor's metrics |
| `ListRumMetricsDestinations` | `GET /rummetrics/{name}/metricsdestination` | List a monitor's metrics destinations with pagination |
| `DeleteRumMetricsDestination` | `DELETE /rummetrics/{name}/metricsdestination` | Delete a destination and its metric definitions |
| `BatchCreateRumMetricDefinitions` | `POST /rummetrics/{name}/metrics` | Define up to 200 metrics to send to a destination |
| `BatchGetRumMetricDefinitions` | `GET /rummetrics/{name}/metrics` | List a destination's metric definitions with pagination |
| `UpdateRumMetricDefinition` | `PATCH /rummetrics/{name}/metrics` | Replace one metric definition |
| `BatchDeleteRumMetricDefinitions` | `DELETE /rummetrics/{name}/metrics` | Delete up to 200 metric definitions |
| `TagResource` | `POST /tags/{resourceArn}` | Tag an app monitor |
| `UntagResource` | `DELETE /tags/{resourceArn}` | Remove tags from an app monitor |
| `ListTagsForResource` | `GET /tags/{resourceArn}` | List an app monitor's tags |

`ListAppMonitors` returns monitors in name order. Its default page size is 50 and its maximum page size is 100.

## Events

`PutRumEvents` names the monitor by its id. `SessionMetadata` is merged into each event's `metadata`, where the event's own value wins. `GetAppMonitorData` returns each event as a JSON string with the fields `event_timestamp`, `event_type`, `event_id`, `batch_id`, `application_id`, `application_name`, `application_version`, `metadata`, `user_details` and `event_details`, oldest first.

- `TimeRange` is in milliseconds since the epoch, like `event_timestamp`. AWS's reference does not name the unit.
- Events are kept for 30 days, as in AWS, and are deleted with their monitor. An event already older than that is not stored.
- An event is returned when one of the filters matches it. `Invert` leaves out the events with one of its values in any filterable field.
- `SessionSampleRate` is not applied: the web client samples, not the service.

AWS SDKs and the AWS CLI put `dataplane.` in front of the endpoint's host for `PutRumEvents`, so they send it to `dataplane.localhost`. Where that name does not resolve, turn the prefix off with `AWS_DISABLE_HOST_PREFIX_INJECTION=true` or the SDK's own setting. The web client sends to the `endpoint` in its configuration.

## Extended and custom metrics

Each event `PutRumEvents` stores is checked against the metric definitions of the monitor's `CloudWatch` destination. A definition whose `EventPattern` matches the event adds a value to its CloudWatch metric, at the event's time.

- A definition without a `Namespace`, or with `AWS/RUM`, is an extended metric. It goes to `AWS/RUM`, and its name, `ValueKey`, `EventPattern` and dimensions have to be one of the combinations AWS lists.
- A definition with another `Namespace` is a custom metric and goes to `RUM/CustomMetrics/<Namespace>`.
- `ValueKey` is the path of a number in the event, and an event without one adds nothing. Without a `ValueKey`, each event counts as 1.
- An extended metric has the `application_name` dimension of the default metrics besides those of its definition.
- A definition that is not valid is returned in `Errors`, and the others in the request are created.
- For `NavigationSatisfiedTransaction`, AWS's rule requires a duration `> 2000`, and its example pattern has `< 2000`. Floci accepts both.
- An `Evidently` destination is stored with its definitions, and nothing is sent to it.

```bash
aws rum put-rum-metrics-destination --app-monitor-name local-app --destination CloudWatch

aws rum batch-create-rum-metric-definitions \
  --app-monitor-name local-app \
  --destination CloudWatch \
  --metric-definitions '[{"Name":"JsErrorCount","EventPattern":"{\"event_type\":[\"com.amazon.rum.js_error_event\"]}"}]'
```

## Resource policies

Once a request assigns a `PolicyRevisionId`, changing or deleting the policy needs that id. Floci stores the policy but does not evaluate it, so it neither allows nor refuses `PutRumEvents`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_RUM_ENABLED` | `true` | Enable or disable CloudWatch RUM |
| `FLOCI_STORAGE_SERVICES_RUM_MODE` | *(inherits global)* | Optional RUM storage-mode override |
| `FLOCI_STORAGE_SERVICES_RUM_FLUSH_INTERVAL_MS` | `5000` | Hybrid storage flush interval in milliseconds |

Unless the RUM-specific override is set, app-monitor state follows the global `FLOCI_STORAGE_MODE` setting. Persistent, hybrid, and write-ahead-log modes restore monitors after restart.

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

aws rum create-app-monitor \
  --name local-app \
  --domain example.com \
  --tags env1=test

aws rum get-app-monitor --name local-app
aws rum list-app-monitors

aws rum update-app-monitor \
  --name local-app \
  --domain-list updated.example.com localhost \
  --cw-log-enabled

aws rum delete-app-monitor --name local-app
```

## Current Scope

- App-monitor configuration, domains, platforms, tags, events, extended and custom metrics, resource policies, state, timestamps, and pagination are modeled.
- `CwLogEnabled` is retained as control-plane configuration; Floci does not create a CloudWatch Logs group or copy RUM telemetry.
- The default metrics RUM sends to `AWS/RUM` without a definition are not published.
