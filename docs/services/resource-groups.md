# AWS Resource Groups

**Protocol:** REST JSON, signed with `resource-groups`

**Endpoint:** `http://localhost:4566`

Floci supports tag-query groups and service-configured EC2 capacity reservation pools. This is a separate service from the Resource Groups Tagging API.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateGroup` | Create a tag-query group or a capacity reservation pool, with stored tags |
| `ListGroups` | List the groups of the account and Region, with filters and pagination |
| `GetGroupQuery` | Read the resource query of a tag-query group |
| `GetGroup` | Read a group by name or ARN |
| `DeleteGroup` | Delete the group and membership, preserving its reservations |
| `GroupResources` | Add verified active reservations to a capacity pool |
| `ListGroupResources` | Read a pool's stored membership or the resources a tag query matches, with scoped pagination |
| `UpdateGroup` | Replace the group's description |
| `UpdateGroupQuery` | Replace the resource query of a tag-query group |
| `GetGroupConfiguration` | Read a capacity pool's service configuration |
| `PutGroupConfiguration` | Attach the capacity-pool configuration to a pool |
| `UngroupResources` | Remove members from a capacity pool |
| `SearchResources` | List the resources a tag query matches, with pagination |
| `GetTags` | Read the group's tags |
| `Tag` | Add tags to the group |
| `Untag` | Remove tags from the group by key |
| `GetAccountSettings` | Report group lifecycle events as off |
| `UpdateAccountSettings` | Keep group lifecycle events off; turning them on is refused |
<!-- floci:actions:end -->

The standard REST routes are `POST /groups`, `/groups-list`, `/get-group`, `/get-group-query`, `/delete-group`, `/group-resources`, `/list-group-resources`, `/update-group`, `/update-group-query`, `/get-group-configuration`, `/put-group-configuration`, `/ungroup-resources`, `/resources/search`, `/get-account-settings` and `/update-account-settings`. Group tags are read, added and removed with `GET`, `PUT` and `PATCH` on `/resources/{Arn}/tags`. Get, get-query, update, update-query, delete and list-resources also accept the deprecated `GroupName` selector. Supplying both `Group` and `GroupName` is rejected.

With IAM enforcement enabled, signed management operations are checked against their `resource-groups:` actions and the selected group ARN. Signed S3 requests to buckets with the same names retain S3 routing.

## Tag-query groups

Create a group with a `ResourceQuery` of type `TAG_FILTERS_1_0`:

```bash
aws resource-groups create-group --name dev --endpoint-url http://localhost:4566 \
  --resource-query '{"Type":"TAG_FILTERS_1_0","Query":"{\"ResourceTypeFilters\":[\"AWS::AllSupported\"],\"TagFilters\":[{\"Key\":\"env\",\"Values\":[\"dev\"]}]}"}'
```

The query is stored as sent and returned by `CreateGroup` and `GetGroupQuery`. A group has either a `ResourceQuery` or a `Configuration`; a request carrying both is rejected.

`ListGroupResources` answers the query when it is called: it returns the resources of the caller's account and Region that the Resource Groups Tagging API reports with matching tags. Every tag filter must match; a filter without `Values` matches any value of its key. Membership is never stored, so tagging or untagging a resource changes the next listing.

`ListGroups` returns the groups of the caller's account and Region in name order, as both `GroupIdentifiers` and the deprecated `Groups`. `maxResults` (one to fifty) and `nextToken` travel in the query string, as in the AWS model. A token is bound to the filters it was issued for; using it with other filters returns `BadRequestException`. The `resource-type` filter matches tag-query groups whose `ResourceTypeFilters` include a value, and `configuration-type` matches groups carrying that configuration type. The `owner`, `display-name` and `criticality` filters are accepted and match nothing, because no stored group carries those properties.

`UpdateGroupQuery` replaces the query, so the next listing answers the new one. `SearchResources` answers a query without a group, with the same rules and limits; `QueryErrors` is always empty, because AWS defines its codes for CloudFormation stack queries.

Limits of the tag-query support:

- `ResourceTypeFilters` must be `["AWS::AllSupported"]`, or absent, which means the same. A query naming specific resource types is rejected with `BadRequestException`.
- `CLOUDFORMATION_STACK_1_0` queries are rejected with `BadRequestException`.
- Members are returned with `ResourceArn` only. `ResourceType` is omitted, and the `resource-type` filter of `ListGroupResources` is rejected for a tag-query group.
- `GroupResources`, `UngroupResources`, `GetGroupConfiguration` and `PutGroupConfiguration` on a tag-query group, and `GetGroupQuery` and `UpdateGroupQuery` on a capacity pool, answer `BadRequestException`.

## Capacity pools

Create a group with this public AWS service configuration:

```json
[
  {"Type": "AWS::EC2::CapacityReservationPool"},
  {
    "Type": "AWS::ResourceGroups::Generic",
    "Parameters": [
      {"Name": "allowed-resource-types", "Values": ["AWS::EC2::CapacityReservation"]}
    ]
  }
]
```

Groups use the caller's account and region. Their ARNs use the region's AWS partition. Names, descriptions, configuration, creation tags and membership are stored through the normal Floci storage backend.

`GroupResources` accepts one to ten resource ARNs. Each successful member must be an actual active EC2 capacity reservation in the same account, region and partition. RAM-shared reservations are not accepted; reservations must be owned by the group account. Missing, foreign and inactive reservations appear in `Failed`; they are never inserted. Repeated adds preserve one membership. Unexpected EC2 lookup errors remain errors and do not partially change membership.

`ListGroupResources` returns both `Resources.Identifier` and the deprecated `ResourceIdentifiers` representation. It supports the capacity-reservation `resource-type` filter and pages of one to fifty entries. Tokens bind the group generation and filter to an ordered membership snapshot, so later additions do not change an existing traversal. Tokens expire after fifteen minutes without a successful scoped read; the instance retains at most 256 tokens and evicts the least recently used token at capacity. Tokens remain retryable until expiry, eviction, group deletion or emulator restart/reset. Invalid tokens return `BadRequestException`.

`UngroupResources` removes members at once. A resource that is not a member appears in `Failed`; AWS does not document what it returns for one.

`PutGroupConfiguration` accepts the capacity-pool configuration above and keeps the group's members. `GetGroupConfiguration` reports it with the status `UPDATE_COMPLETE`, because the change is immediate.

Deleting a group removes its membership and tokens. It does not cancel or delete the EC2 reservations.

## Descriptions, tags and account settings

`UpdateGroup` replaces a group's description; a request without one changes nothing. `Tag` adds tags to a group, replacing the value of a key it already has, and `Untag` removes them by key. A group holds at most fifty tags.

Group lifecycle events are off. `GetAccountSettings` reports `INACTIVE`, and `UpdateAccountSettings` refuses `ACTIVE` with `BadRequestException`: AWS closed the feature to accounts that had not used it. AWS does not document the error it returns.

## Scope

Tag-sync tasks and `ListGroupingStatuses` are not implemented: they work on application groups, which Floci does not have. CloudFormation stack queries and other service configurations are not supported. Unsupported queries and configurations are rejected. Membership does not allocate physical capacity. EC2 launches that target the group consume matching available member reservations; the launch preference controls On-Demand fallback. No asynchronous membership transition is simulated: accepted additions complete synchronously and `Pending` is empty.

Group state follows the configured Floci storage mode. Pagination tokens are in memory and are intentionally invalidated by restart/reset.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_RESOURCE_GROUPS_ENABLED` | `true` | Enable the Resource Groups service |
| `FLOCI_STORAGE_SERVICES_RESOURCE_GROUPS_MODE` | global storage mode | Storage mode for groups and membership |
| `FLOCI_STORAGE_SERVICES_RESOURCE_GROUPS_FLUSH_INTERVAL_MS` | `5000` | Storage flush interval |

The public wire contracts and capacity-pool example are documented in the AWS references for
[CreateGroup](https://docs.aws.amazon.com/ARG/latest/APIReference/API_CreateGroup.html),
[ListGroups](https://docs.aws.amazon.com/ARG/latest/APIReference/API_ListGroups.html),
[ResourceQuery](https://docs.aws.amazon.com/ARG/latest/APIReference/API_ResourceQuery.html),
[GroupResources](https://docs.aws.amazon.com/ARG/latest/APIReference/API_GroupResources.html), and
[ListGroupResources](https://docs.aws.amazon.com/ARG/latest/APIReference/API_ListGroupResources.html).

Requests use botocore's modeled field, tag-pattern and size constraints; unknown fields are ignored. In the service-configured capacity-pool mode, valid `Criticality`, `Owner` and `DisplayName` values are rejected as unsupported parameters, matching live AWS. Floci also rejects them for tag-query groups, because it does not store these properties; whether live AWS accepts them there is not verified.
