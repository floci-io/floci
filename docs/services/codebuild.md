# CodeBuild

Floci implements the CodeBuild API — stored-state management plus real build execution inside Docker containers.

**Protocol:** JSON 1.1 — `POST /` with `X-Amz-Target: CodeBuild_20161006.<Action>`

**ARN formats:**

- `arn:aws:codebuild:<region>:<account>:project/<name>`
- `arn:aws:codebuild:<region>:<account>:report-group/<name>`
- `arn:aws:codebuild:<region>:<account>:token/<type>-<uuid>`
- `arn:aws:codebuild:<region>:<account>:build/<project>:<uuid>`

## Supported Operations (29 total)

### Projects

| Operation | Notes |
|---|---|
| `CreateProject` | Stores project config; requires `name`, `source.type`, `artifacts.type`, `environment`, `serviceRole` |
| `UpdateProject` | Partial update — only supplied fields are modified |
| `DeleteProject` | Removes project by name |
| `BatchGetProjects` | Returns found projects and a `projectsNotFound` list |
| `ListProjects` | Returns project names in the region, with optional name, creation-time, or last-modified-time sorting |
| `UpdateProjectVisibility` | Stores `PUBLIC_READ` or `PRIVATE` and the `resourceAccessRole`; a public project gets a `publicProjectAlias` |
| `InvalidateProjectCache` | Answers for a stored project; builds keep no cache between runs, so there is none to reset |

### Webhooks

| Operation | Notes |
|---|---|
| `CreateWebhook` | Returns the payload URL and, except for Bitbucket, the secret; see [Webhook deliveries](#webhook-deliveries) |
| `UpdateWebhook` | Changes the members it is given; `rotateSecret` makes a new secret and returns it |
| `DeleteWebhook` | Removes the project's webhook; succeeds when it has none |

### Resource Policies

| Operation | Notes |
|---|---|
| `PutResourcePolicy` | Stores the policy of a project or report group; see [Sharing](#sharing) |
| `GetResourcePolicy` | Returns the stored policy |
| `DeleteResourcePolicy` | Removes the policy; succeeds when there is none |

### Build Execution

| Operation | Notes |
|---|---|
| `StartBuild` | Launches a real Docker container using the project's image; runs buildspec phases (`INSTALL`, `PRE_BUILD`, `BUILD`, `POST_BUILD`); returns immediately with `IN_PROGRESS` status |
| `BatchGetBuilds` | Returns current build state; poll until `buildComplete` is `true` |
| `ListBuilds` | Returns all build IDs in the region, most recent first |
| `ListBuildsForProject` | Returns build IDs for a specific project |
| `StopBuild` | Signals a running build to stop; build transitions to `STOPPED` |
| `RetryBuild` | Starts a new build using the same config as a completed build; returns a new build record |
| `BatchDeleteBuilds` | Deletes ended builds and answers their ARNs; a running one is in `buildsNotDeleted` with `BUILD_IN_PROGRESS` |

### Report Groups

| Operation | Notes |
|---|---|
| `CreateReportGroup` | Stores report group config |
| `UpdateReportGroup` | Partial update by ARN |
| `DeleteReportGroup` | Removes report group by ARN |
| `BatchGetReportGroups` | Returns found report groups and a `reportGroupsNotFound` list |
| `ListReportGroups` | Returns all report group ARNs in the region |

### Source Credentials

| Operation | Notes |
|---|---|
| `ImportSourceCredentials` | Stores server type and auth type; deduplicated by `serverType+authType`; token is accepted but not returned |
| `ListSourceCredentials` | Returns stored credential metadata (no tokens) |
| `DeleteSourceCredentials` | Removes source credentials by ARN |

### Images

| Operation | Notes |
|---|---|
| `ListCuratedEnvironmentImages` | Returns a static list of standard CodeBuild images for AL2 and Ubuntu |

## Build Execution Model

Each `StartBuild` call:

1. Pulls the project's Docker image (e.g. `public.ecr.aws/docker/library/alpine:latest`)
2. Starts a container with the working directories pre-created
3. Injects source files into the container via `docker cp` (`NO_SOURCE` builds skip this step)
4. Executes buildspec phases sequentially inside the container via `docker exec`
5. Streams phase output to CloudWatch Logs under `/aws/codebuild/<project>`
6. Extracts artifact files from the container via `docker cp` and uploads them to S3 if `artifacts.type=S3`
7. Marks the build complete with `SUCCEEDED`, `FAILED`, or `STOPPED`

Source injection and artifact extraction both use the Docker API's archive copy endpoints — no bind mounts are required. This works correctly when Floci itself runs inside a Docker container (Docker-in-Docker).

### VPC (`vpcConfig`)

CodeBuild runs a build of a project with a `vpcConfig` with a network interface in one of the project's subnets. Floci puts the build container on that VPC's Docker network, at an address leased from the first subnet, before the first phase runs, the way it places EC2 instances, VPC-configured Lambda functions and MWAA environments, so a build reaches a database or anything else in the VPC by its private IP. The container keeps the network it was created on as well. A subnet EC2 does not know, or `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED=false`, leaves it there alone. Security groups are not enforced, as for EC2. While a build runs, `DeleteSubnet` refuses its subnet and `DeleteVpc` its VPC (`DependencyViolation`), as the build's network interface does on AWS; a project's `vpcConfig` alone holds none. `BatchGetBuilds` returns the project's `vpcConfig` on each build.

## Webhook Deliveries

`CreateWebhook` stores the webhook and returns a `payloadUrl` on Floci's own address, under `/_floci/codebuild/webhooks`, with the secret that signs its deliveries. Floci never calls the source provider, so it registers nothing there and returns no `url`: add the payload URL and the secret to the repository's webhook settings yourself, with the content type `application/json`, or send a delivery from a test. As on AWS, a `GITHUB` project needs a source credential (`ImportSourceCredentials`, or the project's own `source.auth`) unless `manualCreation` is true.

GitHub and GitHub Enterprise Server deliveries are received. One whose `X-Hub-Signature-256` header does not match the secret is refused with 403, and a URL that is no longer a webhook's answers 404. Any other delivery is answered with what it did:

```bash
PAYLOAD='{"ref":"refs/heads/main","after":"0123abcd","commits":[]}'
SIGNATURE=$(printf %s "$PAYLOAD" | openssl dgst -sha256 -hmac "$SECRET" | sed 's/.* //')
curl -X POST "$PAYLOAD_URL" -H 'Content-Type: application/json' -H 'X-GitHub-Event: push' \
  -H "X-Hub-Signature-256: sha256=$SIGNATURE" -d "$PAYLOAD"
# {"message":"Build started","buildId":"my-project:..."}
```

- **Filter groups**: a build starts when every filter of any one group passes. Patterns are RE2 expressions, and `excludeMatchedPattern` passes what does not match. A filter whose value the delivery does not hold does not pass, such as `FILE_PATH` on a pull request, for which AWS asks GitHub. Without filter groups, pushes and opened, reopened or updated pull requests start a build, limited by `branchFilter`.
- **Pull requests**: `pullRequestBuildPolicy` applies as on AWS, where the default asks for a comment approval on every pull request. A delivery names the role of the repository's owner only, so another contributor's pull request starts no build until the policy's `requiresCommentApproval` is `DISABLED`, or `FORK_PULL_REQUESTS` for a branch of the repository itself. Approving by comment is not supported.
- **The build** has the commit as its `sourceVersion`, or `pr/<number>` for a pull request, and gets the `CODEBUILD_WEBHOOK_*` variables. Its source is not cloned from GitHub, so give the project an inline buildspec.

Deliveries of GitLab, Bitbucket and Buildkite, batch builds and GitHub Actions runners start nothing. Their webhooks are stored and returned.

## Sharing

`PutResourcePolicy` accepts the policy of a project or a report group of the caller's account and refuses, as CodeBuild does, any action that the user guide does not list for [sharing](https://docs.aws.amazon.com/codebuild/latest/userguide/project-sharing.html) that type. With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` the stored policy is part of the decision on a request for that resource. An operation reads projects and report groups of the caller's own account only, so a shared one is not returned to the account it is shared with. The policy goes with its project or report group.

## The Build's Credentials

A build runs as its project's `serviceRole`, as CodeBuild uses the service role for every operation it performs on the account's behalf. Floci mints a session of that role in the project's account, named `AWSCodeBuild-<build id after the project's name>`, so `aws sts get-caller-identity` inside the build answers `arn:aws:sts::<account>:assumed-role/<role name>/AWSCodeBuild-<id>`, and with `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` the role's policies decide what the build may call. Floci puts no access keys of its own in the build's environment.

How the session reaches the build depends on the Docker network the build joins, `FLOCI_SERVICES_CODEBUILD_DOCKER_NETWORK`, else `FLOCI_DOCKER_NETWORK`, else Floci's own when Floci runs in a container:

- **On a user-defined network**, the session is served the way CodeBuild serves it: the build gets `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI` and none of `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`, `AWS_CONTAINER_CREDENTIALS_FULL_URI` or `AWS_CONTAINER_AUTHORIZATION_TOKEN`, and the AWS SDKs and CLI read the role's credentials at `http://169.254.170.2$AWS_CONTAINER_CREDENTIALS_RELATIVE_URI`, with no code change. Floci serves that address with the same credentials server and per-network proxy container ECS task roles use (see [ECS](ecs.md#task-iam-role-credentials)), and gives the build's container its own address in `169.254.0.0/16` so it can reach it. Reads near expiry return a fresh session at the same path, and the path answers nothing once the build has ended.
- **On Docker's default bridge**, where no container can hold a link-local address, the same session is handed as `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` and `AWS_SESSION_TOKEN`, so the build still runs as the role; these keys are not renewed during the build, and they expire after `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_TTL_SECONDS` (6 hours by default), which a build on the bridge should not outlive.

A build whose project's role does not exist in its account fails in `PROVISIONING`, before its first command, with `CLIENT_ERROR` and the message CodeBuild gives, `CodeBuild is not authorized to perform: sts:AssumeRole on <role ARN>`. A build on a user-defined network whose endpoint cannot be served, as where the Docker runtime does not honour link-local addresses, is handed its session as the three keys instead, with a warning. A variable of any of these names that the project, the buildspec or `StartBuild` sets still reaches the build.

Unlike CodeBuild, Floci does not evaluate the role's trust policy: a role that does not trust `codebuild.amazonaws.com` is still assumed.

## Buildspec Support

Floci parses the `buildspec.yml` embedded in the project or provided via `buildspecOverride`. Supported fields:

- `phases` — `install`, `pre_build`, `build`, `post_build` command lists
- `artifacts.files` — list of file patterns to collect; supports `**/*` glob, specific filenames, and path patterns
- `artifacts.base-directory` — base directory for artifact collection (default: `$CODEBUILD_SRC_DIR`)

## Artifact Upload

When `artifacts.type=S3`, collected files are uploaded to the configured S3 bucket. The bucket must exist (created via `CreateBucket`). File paths in S3 match the relative path from the artifact base directory.

Floci collects artifacts only from the source directory it copies out of the build container, `$CODEBUILD_SRC_DIR`. As in the [buildspec reference](https://docs.aws.amazon.com/codebuild/latest/userguide/build-spec-ref.html), `base-directory` is relative to the original build location and each `files` entry is relative to it or to the base directory. An absolute path or glob pattern, or one that climbs out of the source directory (through `..` or a symbolic link), fails the `UPLOAD_ARTIFACTS` phase with `CLIENT_ERROR`, and the build ends `FAILED`. Every entry is checked, even when the base directory is missing or nothing matches. To publish a file from elsewhere in the container, copy it under the source directory in a build command.

## CloudFormation

`AWS::CodeBuild::Project` applies `Triggers` as the project's webhook, and `Visibility` with `ResourceAccessRole`; a template that drops them removes the webhook and makes the project private. `AWS::CodeBuild::SourceCredential` imports a real source credential, and `Ref` returns its ARN. A new `Token` updates it in place, a new `ServerType` or `AuthType` replaces it, and `Username` is not stored. As on AWS, a stack whose GitHub project asks for a webhook fails without a credential, so make the project depend on it.

## IAM Condition Keys

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, the CodeBuild condition keys that name a path of request members are read from the member at that path, as the [user guide](https://docs.aws.amazon.com/codebuild/latest/userguide/action-context-keys.html) describes them: `codebuild:vpcConfig.vpcId` holds a `CreateProject` or `UpdateProject` request's `vpcConfig.vpcId`, and `codebuild:environment.environmentVariables.name` each of its environment variables' names. A key holding a variable is read under each identifier the request gives: `codebuild:secondarySources/mySecondSource.location` holds the location of the secondary source whose `sourceIdentifier` is `mySecondSource`, and the same goes for `secondaryArtifacts/${artifactIdentifier}`, `fileSystemLocations/${identifier}` and `environment.environmentVariables/${name}.value`. The buildspec keys, which the guide says check only that the field exists, and the keys of `StartBuild` and `StartBuildBatch`, which send `...Override` members, are not read yet.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CODEBUILD_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS` | `false` | Allow builds with `privilegedMode` to run their container with Docker privilege on the host |

A project or a `StartBuild` override may set `environment.privilegedMode`, but `StartBuild` (and a
CodePipeline CodeBuild action) refuses such a build with `InvalidInputException` unless the Floci
operator sets `FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS=true`. A privileged container
can take over the Docker host, so enable this only when everyone who can start builds is trusted,
for example to run Docker inside a build. `privilegedModeOverride` replaces the project's setting
for one build, as on AWS, so `privilegedModeOverride: false` runs a privileged project's build
unprivileged without the switch. The setting is fixed when the build starts: a later
`UpdateProject` does not change it.

Every request body of an operation Floci serves, including the one an `AWS::CodeBuild::Project`
stack resource sends, is checked against botocore's CodeBuild request shapes, vendored by
`tools/aws/regen_codebuild_shapes.py`, before it is read; an operation Floci does not serve is
answered with `InvalidAction` whatever its body holds. A boolean member given anything but a JSON
boolean or the text `true` or `false` in any case (`"fAlsE"` is read as false), such as
`"privilegedMode": 1` or `"privilegedModeOverride": 1`, is refused with `SerializationException`,
so it cannot reach a project or a build as `true` while its condition key, such as
`codebuild:environment.privilegedMode`, carries no value. A structure, list or map of the wrong
kind is refused the same way. CodeBuild's own wording for this error has not been measured; Floci
answers as KMS's JSON deserializer was measured to, `NUMBER_VALUE can not be converted to a
Boolean` for a number.

## CLI Examples

```bash
# Create a project with S3 artifacts
aws --endpoint-url http://localhost:4566 codebuild create-project \
  --name my-project \
  --source type=NO_SOURCE \
  --artifacts type=S3,location=my-bucket \
  --environment type=LINUX_CONTAINER,image=public.ecr.aws/docker/library/alpine:latest,computeType=BUILD_GENERAL1_SMALL \
  --service-role arn:aws:iam::000000000000:role/codebuild-role

# Start a build with inline buildspec
aws --endpoint-url http://localhost:4566 codebuild start-build \
  --project-name my-project \
  --buildspec-override 'version: 0.2
phases:
  build:
    commands:
      - echo hello > output.txt
artifacts:
  files:
    - output.txt'

# Poll until complete
aws --endpoint-url http://localhost:4566 codebuild batch-get-builds --ids <build-id>

# List all builds
aws --endpoint-url http://localhost:4566 codebuild list-builds

# List curated images
aws --endpoint-url http://localhost:4566 codebuild list-curated-environment-images
```
