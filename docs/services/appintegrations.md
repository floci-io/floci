# Amazon AppIntegrations

**Protocol:** REST-JSON
**Endpoint:** `http://localhost:4566/eventIntegrations`, `/dataIntegrations`, `/applications`
(SigV4 service `app-integrations`)

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateEventIntegration` | Create an event integration; returns its ARN |
| `GetEventIntegration` | Get an event integration by name, including tags |
| `UpdateEventIntegration` | Change an event integration's description |
| `DeleteEventIntegration` | Delete an event integration |
| `ListEventIntegrations` | List event integrations |
| `ListEventIntegrationAssociations` | List an event integration's client associations |
| `CreateDataIntegration` | Create a data integration; returns the full resource |
| `GetDataIntegration` | Get a data integration by id or ARN |
| `UpdateDataIntegration` | Change a data integration's name or description |
| `DeleteDataIntegration` | Delete a data integration |
| `ListDataIntegrations` | List data integration summaries |
| `CreateDataIntegrationAssociation` | Associate a client with a data integration |
| `ListDataIntegrationAssociations` | List a data integration's associations |
| `UpdateDataIntegrationAssociation` | Change an association's execution configuration |
| `CreateApplication` | Create an application; returns its ARN and id |
| `ListApplications` | List applications, optionally of one type |
| `GetApplication` | Get an application by id or ARN, including tags |
| `UpdateApplication` | Change the members of an application present in the request |
| `DeleteApplication` | Delete an application |
| `ListApplicationAssociations` | List an application's associations |
| `ListTagsForResource` | List tags on an integration or application (`GET /tags/{resourceArn}`) |
| `TagResource` | Tag an integration or application (`POST /tags/{resourceArn}`) |
| `UntagResource` | Remove tags (`DELETE /tags/{resourceArn}?tagKeys=`) |
<!-- floci:actions:end -->

Event integrations are addressed by name and get the ARN
`arn:aws:app-integrations:<region>:<account>:event-integration/<name>`. Data
integrations get a generated id and the ARN
`arn:aws:app-integrations:<region>:<account>:data-integration/<id>`. `GetDataIntegration`,
`UpdateDataIntegration` and `DeleteDataIntegration` accept either the id or that ARN.

`EventBridgeBus`, `EventFilter.Source`, `Description` and `Tags` round-trip through
`GetEventIntegration`, which is what `aws_appintegrations_event_integration` reads.
Note that `CreateDataIntegration` takes the schedule under `ScheduleConfig` and reads
it back as `ScheduleConfiguration`, matching the AWS model.

`UpdateEventIntegration` and `UpdateDataIntegration` change only the members present in
the request body. An omitted `Description` or `Name` keeps its stored value.

`ListEventIntegrationAssociations` returns an empty list for an existing integration
and `ResourceNotFoundException` for a missing one. Associations are created by the
consuming service (Amazon Connect and friends) when it binds a client to the
integration. Floci has no path that creates one, so an empty list is the true state
rather than a placeholder.

## Applications

Applications get a generated id and the ARN
`arn:aws:app-integrations:<region>:<account>:application/<id>`, and are addressed by either.
AppConfig serves `/applications` too, so Floci tells the two apart by the service the request is
signed for (`app-integrations`).

- `ApplicationType` defaults to `STANDARD`, or to `SERVICE` when the deprecated `IsService` is `true`.
- `UpdateApplication` changes only the members in the request. The access URL of an `MCP_SERVER`
  application is fixed at creation, and changing it returns `UnsupportedOperationException`.
- `AuthConfig` follows the rules of its `AuthType`. Floci stores it and calls no external application.
- Repeating a `CreateApplication` with the same `ClientToken` returns the first application. The same token
  with other parameters fails with `InvalidRequestException`.
- `ListApplicationAssociations` is always empty. Amazon Connect creates those with
  `CreateIntegrationAssociation`, which Floci does not serve.

## Data integration associations

A data integration takes one association. A second one, or deleting a data integration that has one,
fails with `InvalidRequestException`. AWS has no operation that deletes an association, so an
associated data integration stays. Floci stores the execution configuration but moves no data, so
`ListDataIntegrationAssociations` returns no `LastExecutionStatus`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APPINTEGRATIONS_ENABLED` | `true` | Enable or disable the service |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

aws appintegrations create-event-integration \
  --name my-integration \
  --event-bridge-bus my-bus \
  --event-filter Source=aws.partner/example.com/1234

aws appintegrations get-event-integration --name my-integration

aws appintegrations create-data-integration \
  --name my-data-integration \
  --kms-key arn:aws:kms:us-east-1:000000000000:key/abc \
  --source-uri "Salesforce://AppFlow/test"

aws appintegrations list-data-integrations

aws appintegrations delete-event-integration --name my-integration
```
