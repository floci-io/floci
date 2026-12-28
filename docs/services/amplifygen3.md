# AWS Amplify Gen 3

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/`

Amplify Gen 3 hosts web apps by environment. An app starts with the environments `production` and `preview`.
[AWS Amplify](amplify.md) has apps of its own: Floci tells the two apart by the service a request is signed for.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateApp` | Creates an app with its production and preview environments. |
| `ListApps` | Lists the apps of the Region, in pages. |
| `GetApp` | Returns an app. |
| `UpdateApp` | Changes the repository, build settings or backend settings of an app. |
| `DeleteApp` | Deletes an app and its environments. |
| `CreateEnvironment` | Creates a custom environment. |
| `ListEnvironments` | Lists the environments of an app, in pages. |
| `GetEnvironment` | Returns an environment. |
| `UpdateEnvironment` | Changes the settings of an environment, and returns it. |
| `DeleteEnvironment` | Deletes a custom environment. |
| `PutEnvironmentVariables` | Sets environment variables. |
| `ListEnvironmentVariables` | Lists environment variables, in pages. |
| `DeleteEnvironmentVariables` | Deletes environment variables. |
| `ListPlanViolations` | Lists what of the account does not fit a plan. |
<!-- floci:actions:end -->

`TagResource`, `UntagResource` and `ListTagsForResource` work on apps and environments.

## Usage

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
ROLE=arn:aws:iam::000000000000:role/site

aws amplifygen3 create-app --app-name shop --default-environments-configuration \
  "EnvironmentType=PRODUCTION,EnvironmentPermissionsConfig={ExecutionRoleArn=$ROLE}" \
  "EnvironmentType=PREVIEW,EnvironmentPermissionsConfig={ExecutionRoleArn=$ROLE}"
aws amplifygen3 get-environment --app-name shop --environment-name production
```

## Behavior

- `production` and `preview` cannot be deleted. Every other environment is a custom one.
- With a repository, `production` tracks the production branch and `preview` every other one. The settings are stored;
  Floci does not deploy to an environment yet. Disconnecting the repository stops every environment from tracking
  branches.
- The name of an app or environment has only letters, digits, hyphens and underscores.
- `production` delivers 5 percent of its access logs to CloudWatch Logs, and other environments none until they are set
  to. The log group `/aws/amplifygen3/<app>/<environment>/access-logs` keeps them for 7 days, and stays when the app is
  deleted.
- An update changes only the settings it names.
- The value of a `SENSITIVE` variable is not returned. The variables of an environment can have 4 KB together.
- Backend settings are stored, with no backend behind them yet, so an app reports no backend `Status`.
- Floci has no plan to choose, so it refuses nothing for a plan's quota. `ListPlanViolations` compares the account with
  the plan it names.

## CloudFormation

`AWS::AmplifyGen3::App` holds the settings and variables of its production and preview environments, and
`AWS::AmplifyGen3::Environment` is a custom one. `Ref` returns the ARN of each.

- `Fn::GetAtt` returns the attributes of the two environments by path, such as
  `ProductionEnvironment.EnvironmentArn`. The log group of the access logs is there while they are delivered.
- A new `AppName` or `EnvironmentName` replaces the resource. A changed `ProductionBranch`, or an app's `SourceConfig`
  that is added or dropped, needs a new `AppName` in the same update: a stack cannot replace an app that keeps its name.
- An update that drops the `Backend` of an app, the `SourceConfig` of an `Environment` or the environment variables
  removes them. Another setting that is dropped keeps its value.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_AMPLIFYGEN3_ENABLED` | `true` | Enable the service |
