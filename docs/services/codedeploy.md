# CodeDeploy

Floci implements the CodeDeploy API — stored-state management for applications, deployment groups, and configs, plus real Lambda and ECS deployment execution with traffic shifting and lifecycle hooks.

**Protocol:** JSON 1.1 — `POST /` with `X-Amz-Target: CodeDeploy_20141006.<Action>`

**ARN formats:**

- `arn:aws:codedeploy:<region>:<account>:application:<name>`
- `arn:aws:codedeploy:<region>:<account>:deploymentgroup:<app>/<group>`
- `arn:aws:codedeploy:<region>:<account>:deploymentconfig:<name>`
- `arn:aws:codedeploy:<region>:<account>:deployment:<id>`

## Supported Operations (43 total)

### Applications

| Operation | Notes |
|---|---|
| `CreateApplication` | Supports `computePlatform`: `Server`, `Lambda`, `ECS` |
| `GetApplication` | Returns application metadata |
| `UpdateApplication` | Renames an application, which keeps its deployment groups, revisions and tags |
| `DeleteApplication` | Removes application and all its deployment groups and revisions; succeeds when the application does not exist |
| `ListApplications` | Lists application names with `nextToken` continuation |
| `BatchGetApplications` | Returns info for multiple applications |

`ListApplications`, `ListDeploymentGroups`, `ListDeploymentConfigs`,
`ListDeployments`, `ListDeploymentTargets` and `ListOnPremisesInstances` return results in stable order with opaque `nextToken`
continuation. Floci uses 100 names per page as an emulator choice; the AWS API
does not expose a page-size input or document a fixed page size. Continue with
the returned token until it is absent. Empty and final pages omit `nextToken`.
Tokens are bound to the action, the caller account, the request region, and
the request filters;
malformed tokens return `InvalidNextTokenException` (HTTP 400). Omitted, null,
and empty tokens start at the first page. This change preserves the service's
existing application storage and region visibility.

### Application Revisions

| Operation | Notes |
|---|---|
| `RegisterApplicationRevision` | Registers an S3, GitHub, `String` or `AppSpecContent` revision; registering it again replaces its description |
| `GetApplicationRevision` | Returns the revision at a location, with the deployment groups it is the target revision of |
| `BatchGetApplicationRevisions` | Up to 25 revisions; one that is not registered is left out |
| `ListApplicationRevisions` | Filters by S3 bucket, key prefix and `deployed`, sorts by any of the three times, 100 per page |

A deployment registers its revision when the application does not have it yet, records when it was
used, and makes it the `targetRevision` of its deployment group. An S3 revision registered with a
`version` or an `eTag` is found only when the request gives them too. Floci does not check that the
S3 object or the GitHub commit exists.

### Deployment Groups

| Operation | Notes |
|---|---|
| `CreateDeploymentGroup` | Stores group config; supports `ecsServices` and `loadBalancerInfo` for ECS blue/green; deployment config defaults to `CodeDeployDefault.OneAtATime` |
| `GetDeploymentGroup` | Returns group metadata |
| `UpdateDeploymentGroup` | Partial update; supports rename via `newDeploymentGroupName` |
| `DeleteDeploymentGroup` | Returns `hooksNotCleanedUp: []`; succeeds when the group or its application does not exist |
| `ListDeploymentGroups` | Returns the group names of an application with `nextToken` continuation |
| `BatchGetDeploymentGroups` | Returns info for multiple groups |

`GetDeploymentGroup` and `BatchGetDeploymentGroups` include the application’s compute platform in each group’s `computePlatform` field.

CloudFormation provisions `AWS::CodeDeploy::DeploymentGroup` through
`CreateDeploymentGroup`. `Ref` returns the group name. A change to
`ApplicationName` or `DeploymentGroupName` replaces the group: an unnamed group
gets a new generated name, while a group with an explicit `DeploymentGroupName`
needs a new name for the update to succeed, as on AWS. Any other change
rewrites the group's configuration in place, and a property the template drops
is cleared. Tags added outside the stack are kept. A failed stack update
restores the previous configuration and tags. `Deployment` and `Ec2DeploymentOptions` are accepted
and ignored: the stack does not run a first deployment.

### Deployment Configs

| Operation | Notes |
|---|---|
| `CreateDeploymentConfig` | Creates a custom config; names starting with `CodeDeployDefault.` are rejected |
| `GetDeploymentConfig` | Returns config including built-ins |
| `DeleteDeploymentConfig` | Custom configs only; built-ins cannot be deleted; succeeds when the config does not exist |
| `ListDeploymentConfigs` | Returns configs including all 17 pre-seeded built-ins, with `nextToken` continuation |

CloudFormation provisions `AWS::CodeDeploy::DeploymentConfig` through these
APIs. `Ref` returns the configuration name. The resource supports
`ComputePlatform`, `MinimumHealthyHosts`, `TrafficRoutingConfig`, and
`ZonalConfig`, including per-zone host counts and monitoring durations.

CodeDeploy accepts canary and linear steps from 1 through 99 percent.
CloudFormation uses the same replacement decision in the change set and the
stack update. An unchanged resource keeps its name and identity. A change
to a create-only property replaces an unnamed configuration, while a configuration
with an explicit `DeploymentConfigName` requires a new name. Stack rollback
restores the previous configuration and removes the attempted replacement.
Stack deletion removes the owned configuration.

### Deployment Execution

| Operation | Notes |
|---|---|
| `CreateDeployment` | Starts a real Lambda or ECS blue/green deployment; shifts traffic via alias weights (Lambda) or ELB listener rules (ECS); invokes lifecycle hooks |
| `GetDeployment` | Returns current deployment state; poll `status` until `Succeeded`, `Failed`, or `Stopped` |
| `StopDeployment` | Signals an in-progress deployment to stop; transitions to `Stopped` |
| `ContinueDeployment` | Accepted (no-op for fully automated deployments) |
| `ListDeployments` | Returns deployment IDs filtered by application, group, status, or creation time range, with `nextToken` continuation |
| `BatchGetDeployments` | Returns info for multiple deployments |
| `ListDeploymentTargets` | Filters target IDs by `TargetStatus` before pagination. `ServerInstanceLabel` requires labeled blue/green instances. Floci runs Server deployments in place. |
| `BatchGetDeploymentTargets` | Returns target details including lifecycle event status |
| `GetDeploymentTarget` | Returns one target of a deployment |
| `PutLifecycleEventHookExecutionStatus` | Called by lifecycle hook Lambda to report `Succeeded` or `Failed`; failure triggers auto-rollback |

### Tagging

| Operation | Notes |
|---|---|
| `TagResource` | Tags any resource by ARN |
| `UntagResource` | Removes specific tag keys |
| `ListTagsForResource` | Returns tags for a resource ARN |

### GitHub Connections and External IDs

| Operation | Notes |
|---|---|
| `ListGitHubAccountTokenNames` | Always empty: a connection is made only in the CodeDeploy console |
| `DeleteGitHubAccountToken` | Answers `GitHubAccountTokenDoesNotExistException` for any name |
| `DeleteResourcesByExternalId` | Succeeds and deletes nothing: Floci runs no CloudFormation blue/green deployment, the only source of an external ID |

### On-Premises Instances

| Operation | Notes |
|---|---|
| `RegisterOnPremisesInstance` | Registers an instance name with an IAM session or user ARN; a blank name raises `InstanceNameRequiredException`, a name with invalid characters or starting with `i-` raises `InvalidInstanceNameException`, and a name that is already registered raises `InstanceNameAlreadyRegisteredException` |
| `DeregisterOnPremisesInstance` | Purges the instance record: Get then raises `InstanceNotRegisteredException`, neither status filter lists it, and re-registering mints a new `instanceArn` with no tags; repeating the call on a gone instance succeeds |
| `GetOnPremisesInstance` | Returns registration information for one instance; names are validated as in `RegisterOnPremisesInstance` |
| `BatchGetOnPremisesInstances` | Returns registration information for named instances; unknown names are omitted, an empty name list raises `InstanceNameRequiredException`, more than 100 names raise `BatchLimitExceededException`, and names are validated as in `RegisterOnPremisesInstance` |
| `ListOnPremisesInstances` | Lists registered names, optionally filtered by status or tags, with `nextToken` continuation |
| `AddTagsToOnPremisesInstances` | Adds or replaces tags by key on named instances; an empty name list raises `InstanceNameRequiredException`, an invalid name raises `InvalidInstanceNameException`, and an unregistered name raises `InstanceNotRegisteredException` |
| `RemoveTagsFromOnPremisesInstances` | Removes matching tag keys from named instances; an empty name list raises `InstanceNameRequiredException`, an invalid name raises `InvalidInstanceNameException`, and an unregistered name raises `InstanceNotRegisteredException` |

## Pre-seeded Built-in Deployment Configs

The following 17 configurations are always available (matching real AWS):

**Server:**
- `CodeDeployDefault.OneAtATime`
- `CodeDeployDefault.HalfAtATime`
- `CodeDeployDefault.AllAtOnce`

**Lambda:**
- `CodeDeployDefault.LambdaAllAtOnce`
- `CodeDeployDefault.LambdaCanary10Percent5Minutes`
- `CodeDeployDefault.LambdaCanary10Percent10Minutes`
- `CodeDeployDefault.LambdaCanary10Percent15Minutes`
- `CodeDeployDefault.LambdaCanary10Percent30Minutes`
- `CodeDeployDefault.LambdaLinear10PercentEvery1Minute`
- `CodeDeployDefault.LambdaLinear10PercentEvery2Minutes`
- `CodeDeployDefault.LambdaLinear10PercentEvery3Minutes`
- `CodeDeployDefault.LambdaLinear10PercentEvery10Minutes`

**ECS:**
- `CodeDeployDefault.ECSAllAtOnce`
- `CodeDeployDefault.ECSCanary10Percent5Minutes`
- `CodeDeployDefault.ECSCanary10Percent15Minutes`
- `CodeDeployDefault.ECSLinear10PercentEvery1Minutes`
- `CodeDeployDefault.ECSLinear10PercentEvery3Minutes`

## ECS Deployment Model (Blue/Green)

For `computePlatform: ECS`, `CreateDeployment` performs a full blue/green traffic shift against a real ECS service and ELB v2 listener:

1. Parses the AppSpec (JSON, `revisionType: AppSpecContent`) to extract the target task definition, container name, and port
2. Creates a **green task set** on the ECS service (via `CreateTaskSet`) pointing to the new task definition, registered in the green target group. For a service that uses the `CODE_DEPLOY` deployment controller it also starts the task set's tasks, and the deployment fails if they do not all run. The service's own scheduler leaves them alone until the task set is primary
3. Runs lifecycle hook Lambdas in order: `BeforeInstall` → (install) → `AfterInstall` → `BeforeAllowTraffic` → (traffic shift) → `AfterAllowTraffic`
4. **Traffic shift** — atomically updates the ELB v2 listener's default forward rule:
   - `ECSAllAtOnce`: immediately shifts 100% of traffic to the green target group
   - `ECSCanary*`: shifts the canary percentage first, waits a short interval (capped at 5 s in emulator), then shifts to 100%
   - `ECSLinear*`: shifts traffic in equal increments (capped at 2 s per step in emulator)
5. Promotes the green task set to **PRIMARY** on the ECS service, which then takes the green task set's task definition and target group, and deletes the original blue task set. The service's scheduler stops the blue tasks once the green ones run. A green task set that is not promoted is deleted, and its tasks stop, after any listener that already shifted is moved back. The two target groups of the pair swap roles with every deployment: the replacement uses the one the service is not serving from
6. Marks the deployment `Succeeded`; if any lifecycle hook reports `Failed`, the deployment is marked `Failed`

**Compute platform resolution**: `computePlatform` is set on the Application at creation time. The deployment group inherits it — you do not pass `computePlatform` to `CreateDeploymentGroup`.

### ECS AppSpec Format

```json
{
  "version": 0.0,
  "Resources": [{
    "TargetService": {
      "Type": "AWS::ECS::Service",
      "Properties": {
        "TaskDefinition": "my-task:2",
        "LoadBalancerInfo": {
          "ContainerName": "app",
          "ContainerPort": 80
        }
      }
    }
  }],
  "Hooks": [
    { "BeforeInstall": "my-before-install-hook" },
    { "AfterInstall": "my-after-install-hook" },
    { "BeforeAllowTraffic": "my-before-traffic-hook" },
    { "AfterAllowTraffic": "my-after-traffic-hook" }
  ]
}
```

All hook fields are optional.

### ECS Deployment Group Configuration

```json
{
  "applicationName": "my-ecs-app",
  "deploymentGroupName": "my-ecs-group",
  "deploymentConfigName": "CodeDeployDefault.ECSAllAtOnce",
  "serviceRoleArn": "arn:aws:iam::000000000000:role/codedeploy-role",
  "deploymentStyle": {
    "deploymentType": "BLUE_GREEN",
    "deploymentOption": "WITH_TRAFFIC_CONTROL"
  },
  "ecsServices": [{
    "clusterName": "my-cluster",
    "serviceName": "my-service"
  }],
  "loadBalancerInfo": {
    "targetGroupPairInfoList": [{
      "targetGroups": [
        { "name": "my-blue-tg" },
        { "name": "my-green-tg" }
      ],
      "prodTrafficRoute": {
        "listenerArns": ["arn:aws:elasticloadbalancing:..."]
      }
    }]
  }
}
```

The ECS service must be created with `deploymentController.type: EXTERNAL`.

## Lambda Deployment Model

For `computePlatform: Lambda`, `CreateDeployment` performs real traffic shifting:

1. Reads the deployment group's `deploymentStyle` and `deploymentConfigName` to determine the traffic shift strategy
2. For **canary** and **linear** strategies: updates the Lambda alias `RoutingConfig` to route a percentage to the new function version, waits the configured interval, then shifts to 100%
3. For **all-at-once**: shifts directly to 100% of the new version
4. Invokes `BeforeAllowTraffic` lifecycle hook Lambda (if configured) and waits for `PutLifecycleEventHookExecutionStatus` callback
5. Invokes `AfterAllowTraffic` lifecycle hook Lambda (if configured) and waits for the callback
6. If any lifecycle hook reports `Failed`, auto-rolls back the alias to the previous version and marks the deployment `Failed`

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CODEDEPLOY_ENABLED` | `true` | Enable or disable the service |

## CLI Examples

### Lambda

```bash
# Create a Lambda application
aws --endpoint-url http://localhost:4566 deploy create-application \
  --application-name my-app \
  --compute-platform Lambda

# Create a deployment group for Lambda
aws --endpoint-url http://localhost:4566 deploy create-deployment-group \
  --application-name my-app \
  --deployment-group-name my-group \
  --deployment-config-name CodeDeployDefault.LambdaCanary10Percent5Minutes \
  --service-role-arn arn:aws:iam::000000000000:role/codedeploy-role \
  --deployment-style deploymentType=BLUE_GREEN,deploymentOption=WITH_TRAFFIC_CONTROL

# Start a Lambda deployment
aws --endpoint-url http://localhost:4566 deploy create-deployment \
  --application-name my-app \
  --deployment-group-name my-group \
  --revision 'revisionType=AppSpecContent,appSpecContent={content="{\"version\":0.0,\"Resources\":[{\"myFunction\":{\"Type\":\"AWS::Lambda::Function\",\"Properties\":{\"Name\":\"my-function\",\"Alias\":\"live\",\"CurrentVersion\":\"1\",\"TargetVersion\":\"2\"}}}]}"}'
```

### ECS Blue/Green

```bash
# Create an ECS application
aws --endpoint-url http://localhost:4566 deploy create-application \
  --application-name my-ecs-app \
  --compute-platform ECS

# Create a deployment group (listener ARN from ELB v2)
aws --endpoint-url http://localhost:4566 deploy create-deployment-group \
  --application-name my-ecs-app \
  --deployment-group-name my-ecs-group \
  --deployment-config-name CodeDeployDefault.ECSAllAtOnce \
  --service-role-arn arn:aws:iam::000000000000:role/codedeploy-role \
  --ecs-services clusterName=my-cluster,serviceName=my-service \
  --load-balancer-info 'targetGroupPairInfoList=[{targetGroups=[{name=blue-tg},{name=green-tg}],prodTrafficRoute={listenerArns=[<listener-arn>]}}]'

# Start an ECS blue/green deployment
aws --endpoint-url http://localhost:4566 deploy create-deployment \
  --application-name my-ecs-app \
  --deployment-group-name my-ecs-group \
  --revision 'revisionType=AppSpecContent,appSpecContent={content="{\"version\":0.0,\"Resources\":[{\"TargetService\":{\"Type\":\"AWS::ECS::Service\",\"Properties\":{\"TaskDefinition\":\"my-task:2\",\"LoadBalancerInfo\":{\"ContainerName\":\"app\",\"ContainerPort\":80}}}}]}"}'

# Poll deployment status
aws --endpoint-url http://localhost:4566 deploy get-deployment --deployment-id <id>

# List deployment targets
aws --endpoint-url http://localhost:4566 deploy list-deployment-targets --deployment-id <id>

# Get target details
aws --endpoint-url http://localhost:4566 deploy batch-get-deployment-targets \
  --deployment-id <id> \
  --target-ids <target-id>

# List built-in deployment configs
aws --endpoint-url http://localhost:4566 deploy list-deployment-configs
```
