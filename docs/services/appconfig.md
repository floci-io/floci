# AppConfig

Floci supports AWS AppConfig and AppConfigData for local configuration management.

Resources, name lookups, pagination and configuration-session tokens are isolated by
the calling account and region. Persisted records from older versions that did not
record a region remain available only in `floci.default-region`. New writes store
their region explicitly in all storage modes.

## Management Plane (AppConfig)

The management plane allows you to create and manage applications, environments, configuration profiles, and hosted configuration versions.

Both `CreateHostedConfigurationVersion` and `GetHostedConfigurationVersion` return a `VersionNumber`.
Pass that number as the optional `LatestVersionNumber` on your next `CreateHostedConfigurationVersion`
call for the same profile. If another writer has since created a version, Floci rejects the write
with `ConflictException` (HTTP 409).

Hosted versions can carry an optional `VersionLabel`, unique within their configuration profile.
Create and get return the label alongside the content. `ListHostedConfigurationVersions` accepts
an exact label or a prefix ending in `*` and returns matching versions across pages.
`StartDeployment` accepts a hosted version number or an exact label. Deployment details and summaries
return the resolved version number and its optional label. When `GetLatestConfiguration` serves new
content, its `Version-Label` header carries the stored label if one exists. Legacy `GetConfiguration`
returns the deployed numeric selector in `Configuration-Version`, preserving leading zeroes.
New deployments resolve labels at admission. Previously stored numeric selectors keep their original
meaning if a matching label is added later. An older deployment that stored only a nonnumeric label
has to be redeployed to establish its version. Deleting a hosted version frees its label for reuse.
Existing deployments keep their original version number.

### Supported Operations

- `CreateApplication`
- `GetApplication`
- `ListApplications`
- `UpdateApplication`
- `DeleteApplication`
- `CreateEnvironment`
- `GetEnvironment`
- `ListEnvironments`
- `UpdateEnvironment`
- `DeleteEnvironment`
- `CreateConfigurationProfile`
- `GetConfigurationProfile`
- `ListConfigurationProfiles`
- `UpdateConfigurationProfile`
- `ValidateConfiguration`
- `DeleteConfigurationProfile`
- `CreateHostedConfigurationVersion`
- `GetHostedConfigurationVersion`
- `ListHostedConfigurationVersions`
- `DeleteHostedConfigurationVersion`
- `CreateDeploymentStrategy`
- `GetDeploymentStrategy`
- `ListDeploymentStrategies`
- `UpdateDeploymentStrategy`
- `DeleteDeploymentStrategy`
- `StartDeployment`
- `StopDeployment`
- `GetDeployment`
- `ListDeployments` (`GET /applications/{ApplicationId}/environments/{EnvironmentId}/deployments`)
- `GetAccountSettings`
- `UpdateAccountSettings`
- `GetConfiguration` (deprecated by AWS in favor of the [data plane](#data-plane))

`GetConfiguration` accepts application, environment and configuration profile names or IDs, and requires
`client_id`. It returns the deployed version's content with its `Content-Type` and `Configuration-Version`;
feature flags are resolved as on the [data plane](#data-plane), including Ion for a caller that accepts it.
An exact resource ID takes precedence over another resource's name. If multiple resources in the
selected scope share a name, name lookup returns `BadRequestException`; use the intended resource's ID.
This also applies to the management operations and `StartConfigurationSession` that use these lookups.
A `client_configuration_version` equal to the deployed version returns HTTP 204 with an empty body
and `Configuration-Version`, without `Content-Type` or `Content-Length`. An empty configuration
that the caller has not received still returns HTTP 200 and its stored content type.
A missing or undeployed environment returns `BadRequestException`; an unknown application or configuration profile
returns `ResourceNotFoundException`.
Only hosted configurations are served: a deployed version with no hosted configuration version behind it,
such as one from an S3 or SSM source, returns `ResourceNotFoundException`.

`CreateEnvironment` keeps up to five `Monitors`, each a CloudWatch `AlarmArn` with an optional IAM role
`AlarmRoleArn`, and environment reads return them; an environment created without monitors returns none.
Floci does not evaluate the alarms or trigger automatic rollback. More than five monitors, or an `AlarmRoleArn`
that is not an IAM role ARN, returns `BadRequestException`.

The update operations change only what the request holds. `UpdateEnvironment` requires an `AlarmRoleArn` for each
monitor, as AWS does. `UpdateConfigurationProfile` refuses a `Type`; an empty `Validators` list or an empty
`KmsKeyIdentifier` clears what the profile has. A profile's `KmsKeyArn` is built from the identifier: Floci neither
looks the key up nor encrypts the configuration with it. The predefined deployment strategies cannot be updated.

### Validators

A configuration profile keeps up to two `Validators`. `ValidateConfiguration` runs them over a hosted configuration
version, and `StartDeployment` runs them before it deploys one: a refused version returns `BadRequestException` and
starts no deployment. `StartDeployment` returns `ConflictException` when the version or the profile's validators change
while they run. `CreateHostedConfigurationVersion` runs none, as on AWS.

- `JSON_SCHEMA`: the content is checked against the schema as JSON Schema version 4, whichever version its `$schema`
  names. A schema that refers to another document is refused. Content that is not JSON is checked as a string.
- `LAMBDA`: the function is invoked with the event AWS documents (`applicationId`, `configurationProfileId`,
  `configurationVersion`, the base64 `content` and `uri`). A function that fails or cannot be invoked refuses the
  version. AWS's 15 second limit is not applied; the function's own timeout is. The function's resource policy is
  not checked for `appconfig.amazonaws.com`, which AWS requires it to allow.

Only hosted configurations are validated: for a profile with another location, `ValidateConfiguration` succeeds without
running a validator. Feature flags are not checked against AWS's own schema.

### Deletion protection

`UpdateAccountSettings` turns deletion protection on and sets its period (15 to 1440 minutes, 60 by default) for the
account in the Region. `DeleteEnvironment` and `DeleteConfigurationProfile` then refuse a resource that
`GetLatestConfiguration` or `GetConfiguration` read through within the period, unless it was created in the past hour.
`DeletionProtectionCheck` overrides the setting: `APPLY` always checks, including new resources, and `BYPASS` never
does. `VendedMetrics` is kept and returned; Floci publishes no AppConfig metrics.

`DeleteConfigurationProfile` refuses a profile that still has hosted configuration versions, whatever
`DeletionProtectionCheck` says. Delete the versions first.

Applications and environments keep their tags: the `Tags` given to `CreateApplication` or `CreateEnvironment`, and
those `TagResource` and `UntagResource` change, are returned by `ListTagsForResource` and read by IAM for
`aws:ResourceTag` conditions, not by the resource's own reads. `Tags` that are not a map of strings return
`BadRequestException`. `TagResource` on a configuration profile, deployment strategy, extension or extension
association ARN is accepted and not stored, and `ListTagsForResource` returns no tags for it.

With [IAM enforcement](iam.md#iam-enforcement-mode) on, `GetDeployment` and `StopDeployment` are checked on the
deployment's ARN, `application/<application id>/environment/<environment id>/deployment/<number>`, beside its
application and environment, as the Service Reference gives it; a number written with leading zeroes names the same
deployment. `GetHostedConfigurationVersion` and `DeleteHostedConfigurationVersion` are checked on the configuration
profile, `application/<application id>/configurationprofile/<profile id>`, which the Service Reference also gives as
the hosted version's ARN. The deprecated `GetConfiguration` is checked on the configuration profile it names, beside
the application and the environment, whether the request names each by its name or its id.

`StartDeployment` and `GetDeployment` return the deployed profile's name and location URI as
`ConfigurationName` and `ConfigurationLocationUri`. Deployments stored by earlier Floci versions did not
record them, so on those neither is set.
They also return the deployment strategy's `DeploymentDurationInMinutes`, `FinalBakeTimeInMinutes`,
`GrowthFactor` and `GrowthType` as the deployment started with them, and `ListDeployments` reports each
deployment with the profile name and strategy settings it recorded, also once its strategy is deleted.
A deployment stored by an earlier Floci version returns no strategy settings from `GetDeployment`, and
`ListDeployments` reports the strategy's current settings while the strategy exists.
A configuration profile created without `Type` reports no type, as AWS documents no default.

Configuration content becomes available immediately. A positive `FinalBakeTimeInMinutes`
keeps the deployment in `BAKING` at 100 percent until that time has elapsed; get and list
readback then report `COMPLETE`. Started and completed timestamps use the API's ISO 8601
format and survive restart. Gradual per-client rollout and alarm evaluation are not implemented.

`StopDeployment` with `AllowRevert=true` returns an in-progress deployment as `ROLLED_BACK`
or a completed deployment as `REVERTED`, restoring the previous available configuration
for that environment and profile. Reverting a completed deployment preserves its original
`CompletedAt` timestamp. Rolling back an in-progress deployment leaves `CompletedAt`
unset. Both behaviors are visible in the stop, get and list responses.
The operation rejects older deployments while a newer one is active, and rejects
completed deployments outside their 72-hour revert window.
If the previous hosted configuration version has been deleted, the stop is rejected
with `BadRequestException` before changing the active version or stopping the deployment.
Older persisted deployments without completion timestamps cannot be reverted because
that window cannot be verified.

## Data Plane (AppConfigData) {#data-plane}

The data plane is used by applications to retrieve the active configuration for an environment and profile.

### Supported Operations

- `StartConfigurationSession`
- `GetLatestConfiguration`

Basic `AWS.AppConfig.FeatureFlags` profiles are returned in AWS retrieval-time JSON format.

Feature flags with variants are returned, as AWS does, in Amazon Ion (`application/ion; type=AWS.AppConfig.FeatureFlags`)
to a caller whose `Accept` header asks for it, as the AWS AppConfig Agent's does: the caller evaluates the variants'
rules against its own context (`?flag=name&context=key=value`). The layout is the one AWS documents for the agent's
[local development mode](https://docs.aws.amazon.com/appconfig/latest/userguide/appconfig-agent-how-to-use-local-development-samples.html#appconfig-agent-how-to-use-local-development-samples-multi-variant):
each flag with variants is a list of its variants, and each basic flag in the same profile is its retrieval-time JSON
as a string. Rules of the form `(eq $attribute "value")` are
encoded; a profile with any other rule is returned unchanged, as JSON, and Floci logs a warning, as it does for a
caller that does not accept Ion.

## CloudFormation

Floci provisions these resource types:

- `AWS::AppConfig::Application`
- `AWS::AppConfig::Environment`
- `AWS::AppConfig::ConfigurationProfile`
- `AWS::AppConfig::DeploymentStrategy`

`Ref` returns the AppConfig ID of each, which `Fn::GetAtt` also returns as `ApplicationId`, `EnvironmentId`,
`ConfigurationProfileId` and `Id`. `Fn::GetAtt` also returns a configuration profile's `KmsKeyArn` when the profile
has a `KmsKeyIdentifier`.

An update that changes only mutable properties keeps the ID and changes the resource in place: the name and
description of an application, environment or configuration profile, an environment's `Monitors`, a configuration
profile's `KmsKeyIdentifier`, `RetrievalRoleArn` and `Validators`, an application's
`Tags`, and a deployment strategy's description, duration, final bake time, growth factor and growth type. A property
the template drops is cleared, or set back to its default (`FinalBakeTimeInMinutes` 0, `GrowthType` `LINEAR`). A
change to a createOnly property (`ApplicationId` on an environment or configuration profile, `LocationUri` on a
configuration profile, `Name` or `ReplicateTo` on a deployment strategy) replaces the resource: the new one is
created and the old one is deleted once the stack update completes. A failed stack update puts back what it changed in
place and deletes what it created.

A change to a configuration profile's `Type` is accepted on update and not applied: the profile keeps its ID and the
type it was created with, as `UpdateConfigurationProfile` has no `Type` member.

Deleting an environment deletes its deployments, and deleting a configuration profile deletes its hosted configuration
versions. CloudFormation applies `Tags` to applications only, so `Tags` on the other three types are accepted and
not stored; so is `DeletionProtectionCheck`: a stack's delete is not checked for deletion protection. `ReplicateTo: SSM_DOCUMENT` writes no SSM document.
`AWS::AppConfig::HostedConfigurationVersion`, `Deployment`, `Extension` and `ExtensionAssociation` are not provisioned.

A stack created before Floci provisioned these types holds stubs for them, and an update creates the real resource in
place of a stub only when it changes that resource. An update that changes an environment or configuration profile of
a stubbed application therefore fails with `ResourceNotFoundException` unless it changes the application too.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APPCONFIG_ENABLED` | `true` | Enable or disable the AppConfig management plane |
| `FLOCI_SERVICES_APPCONFIGDATA_ENABLED` | `true` | Enable or disable the AppConfigData retrieval plane |

## Example Usage

### 1. Create an Application and Environment

```bash
# Create application
aws appconfig create-application --name my-app --endpoint-url http://localhost:4566

# Create environment
aws appconfig create-environment --application-id <app-id> --name dev --endpoint-url http://localhost:4566
```

### 2. Create a Hosted Configuration

```bash
# Create configuration profile
aws appconfig create-configuration-profile \
  --application-id <app-id> \
  --name my-profile \
  --location-uri hosted \
  --type AWS.Freeform \
  --endpoint-url http://localhost:4566

# Create hosted configuration version
aws appconfig create-hosted-configuration-version \
  --application-id <app-id> \
  --configuration-profile-id <profile-id> \
  --content "{\"foo\": \"bar\"}" \
  --content-type application/json \
  --endpoint-url http://localhost:4566
```

### 3. Deploy the Configuration

```bash
# Create immediate deployment strategy
aws appconfig create-deployment-strategy \
  --name immediate \
  --deployment-duration-in-minutes 0 \
  --growth-factor 100 \
  --final-bake-time-in-minutes 0 \
  --endpoint-url http://localhost:4566

# Start deployment
aws appconfig start-deployment \
  --application-id <app-id> \
  --environment-id <env-id> \
  --configuration-profile-id <profile-id> \
  --configuration-version 1 \
  --deployment-strategy-id <strategy-id> \
  --endpoint-url http://localhost:4566
```

### 4. Retrieve Configuration via Data Plane

```bash
# Start configuration session
TOKEN=$(aws appconfigdata start-configuration-session \
  --application-identifier <app-id> \
  --environment-identifier <env-id> \
  --configuration-profile-identifier <profile-id> \
  --query "InitialConfigurationToken" --output text \
  --endpoint-url http://localhost:4566)

# Get latest configuration
aws appconfigdata get-latest-configuration \
  --configuration-token $TOKEN \
  --endpoint-url http://localhost:4566
```
