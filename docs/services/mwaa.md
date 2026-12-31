# MWAA (Amazon Managed Workflows for Apache Airflow)

**Protocol:** REST-JSON
**Endpoint:** `http://localhost:4566/` (path-routed via JAX-RS)

MWAA signs requests as `airflow` (its SigV4 signing name) but registers under the `mwaa` endpoint id, the same signing-name/endpoint-id split as Bedrock Runtime — both are registered so credential-scope lookups resolve correctly either way.

## Supported Operations

| Operation | Description |
|---|---|
| `CreateEnvironment` | Create a new MWAA environment |
| `GetEnvironment` | Describe an environment by name |
| `ListEnvironments` | List environment names, 25 a page at most (`MaxResults`, `NextToken`) |
| `UpdateEnvironment` | Change an environment's settings, its Airflow version included |
| `DeleteEnvironment` | Delete an environment |
| `CreateWebLoginToken` | Get a token + URL for the Airflow UI |
| `CreateCliToken` | Get a token for the `/aws_mwaa/cli` bridge |
| `InvokeRestApi` | Call the environment's Apache Airflow REST API |
| `TagResource` | Add tags to an environment (via the shared tags controller) |
| `UntagResource` | Remove tags from an environment (via the shared tags controller) |
| `ListTagsForResource` | List tags on an environment (via the shared tags controller) |

`CreateEnvironment`, `UpdateEnvironment` and `ListEnvironments` requests are checked against the member types, required members, lengths, patterns and enum values of botocore's MWAA model. A request that breaks one fails with `ValidationException`, which names the member and never quotes its value. `tools/aws/regen_mwaa_shapes.py` vendors the constraints; `make aws-data-sync` regenerates them and `make aws-data-check` checks for drift.

## Modes

### Mock mode (`mock: true`)

Environment metadata is stored in-process. No Docker containers are started. The environment transitions directly to `AVAILABLE` on creation. Use this in CI or whenever you only need the MWAA API shape, not a real Airflow instance.

### Real mode (`mock: false`, default)

Floci starts two containers per environment:

- `floci-aws-mwaa-<account>.<region>.<name>-db`: a private `postgres` metadata database, never given a published host port; it's only ever reached by the sibling Airflow container over the Docker network.
- `floci-aws-mwaa-<account>.<region>.<name>-airflow`: a real `apache/airflow` container running **LocalExecutor**, with all of Airflow's processes in one container: the scheduler, triggerer and `webserver` on Airflow 2, and the scheduler, triggerer, `dag-processor` and `api-server` on Airflow 3. `AirflowVersion` genuinely selects the image tag (`apache/airflow:<version>-python3.11` for versions through 2.10.x, `apache/airflow:<version>-python3.12` from 2.11.0 onward, 3.x included, matching the Airflow/Python pairing real Amazon MWAA runs for each version), validated against `supported-versions`. The default list holds every version Amazon MWAA offers (2.7.2, 2.8.1, 2.9.2, 2.10.1, 2.10.3, 2.11.0, 2.11.2, 3.0.6, 3.2.1 and 3.3.1) plus 2.10.5, 2.9.3 and 2.8.4, which Floci offered before and real MWAA does not. A request that names no version gets the latest one, 3.3.1, as on AWS; set `FLOCI_SERVICES_MWAA_DEFAULT_VERSION` to keep another. On Airflow 3 the Flask-AppBuilder auth manager, Airflow 2's own, holds the `admin` account. Unlike some Floci services where a requested version is echoed back but not actually applied, MWAA always runs the exact Airflow version requested.

`AirflowConfigurationOptions` is applied too, not just echoed back: each `section.key` entry becomes an `AIRFLOW__SECTION__KEY` environment variable on the Airflow container, the same mechanism real Amazon MWAA uses, so a DAG's `conf.get("section", "key")` sees the configured value. A malformed key (missing the `section.key` dot) or one that would collide with a variable Floci itself manages (the executor, database connection, or security keys) is skipped and logged, rather than silently breaking the environment's required wiring. `core.multi_team` and `triggerer.queues_enabled`, which Amazon MWAA does not let you set, fail with `ValidationException` on Airflow 3.2 and later. `UpdateEnvironment` replaces the whole set of options with the one it names (see [Updates](#updates)).

Legacy environments retain the region recorded in their ARN. A request in another region does not
adopt that environment; recreate it in the requested region instead.

Once Airflow's unauthenticated `/health` endpoint (`/api/v2/monitor/health` on Airflow 3) reports `metadatabase`, `scheduler` and `triggerer`, and on Airflow 3 `dag_processor`, as `"healthy"`, the environment transitions to `AVAILABLE`. With the option `mwaa.triggerer_enabled` set to `False` no triggerer starts, and none is waited for. If the Postgres or Airflow container instead exits before that (a startup script or `airflow db migrate` failing partway through, or Postgres itself dying), the same poller detects the stopped container and transitions the environment to `CREATE_FAILED` rather than polling dead containers forever.

When an environment's images are not on the Docker host yet, `CreateEnvironment` answers at once and Floci downloads them in the background. The environment is `CREATING` meanwhile, and `CREATE_FAILED` if they cannot be downloaded.

If the Postgres or Airflow container of an `AVAILABLE` environment stops, for example when the Docker host runs out of memory, Floci starts both again on the volumes and secrets the environment kept. It reports `MAINTENANCE` meanwhile, then `AVAILABLE` on the same webserver URL (a new one if its port was taken meanwhile), or `UNAVAILABLE` if the containers do not come back.

### Web/CLI proxy

Floci runs its own HTTP proxy per environment (published on a host port from the configured range) that fronts the real Airflow webserver: every request is forwarded through to Airflow as-is, **except** `POST /aws_mwaa/cli`, which the proxy intercepts itself. It validates the `Authorization: Bearer <CliToken>` from `CreateCliToken`, valid for 60 seconds as on AWS, then runs supported Amazon MWAA Airflow CLI commands inside the container via `docker exec` and returns the AWS-documented `{stdout, stderr}` (base64) shape. Unsupported commands return an error in `stderr` without reaching the container. The supported commands match the [Amazon MWAA CLI lists](https://docs.aws.amazon.com/mwaa/latest/userguide/airflow-cli-command-reference.html) for Airflow v2 and v3, which differ (v3 has `assets` and `backfill create`, and no `roles` or `dags backfill`); as in the v2 list, `providers notifications` needs Airflow 2.8 or later, so a 2.7.2 environment refuses it. `Environment.WebserverUrl` and the URL returned by `CreateWebLoginToken` both point at this proxy, so Airflow-UI browsing and the CLI-token flow go through the same place.

### Web login (`CreateWebLoginToken`)

The token from `CreateWebLoginToken` works the way Amazon MWAA's [Apache Airflow REST API guide](https://docs.aws.amazon.com/mwaa/latest/userguide/access-mwaa-apache-airflow-rest-api.html) describes. POST it as the `token` form field to `/aws_mwaa/login` on the `WebServerHostname`. The proxy signs in to Airflow's own login form as the caller's [Airflow user](#airflow-roles), and answers `302` to `/home` with Airflow's `session` cookie. That cookie opens the Airflow UI and the REST API, for example `GET /api/v1/dags` or `POST /api/v1/dags/{dag_id}/dagRuns`. A token is valid for 60 seconds, as on AWS. An unknown or expired token gets `401`. `IamIdentity` in the answer names the caller, for example `assumed-role/Admin/your-name` or `user/alice`, and is `root` for credentials that belong to no IAM identity.

On Airflow 3, as in that guide, the path is `/pluginsv2/aws_mwaa/login` and the answer is `200` with an Airflow API token in the `_token` cookie. Send it as `Authorization: Bearer <token>` to the REST API, which is `/api/v2` there. The token lasts 12 hours, unless the `api_auth.jwt_expiration_time` configuration option says otherwise.

With `floci.tls.enabled`, `WebserverUrl` and `WebServerHostname` name an `https` endpoint, and the proxy serves TLS with Floci's own server certificate, so a client that builds `https://{WebServerHostname}` (as AWS's sample code does) reaches it.

### REST API (`InvokeRestApi`)

`InvokeRestApi` calls the environment's own Airflow and returns its status and JSON answer as `RestApiStatusCode` and `RestApiResponse`, with no web login needed. `Path` is relative to the root of the API, which is `/api/v1` on Airflow 2 and `/api/v2` on Airflow 3, so it is `/dags` on both. An Airflow `4xx` answer comes back as `RestApiClientException` and a `5xx` one as `RestApiServerException`, both carrying the same two members. As on AWS, a call that takes over 10 seconds or a response over 6 MB fails; the guide does not name the error, and Floci answers `RestApiServerException` without the two members.

The call runs as the caller's [Airflow user](#airflow-roles). An environment that is not `AVAILABLE`, or any environment in mock mode, has no Airflow to call and gets `ResourceNotFoundException`.

### Airflow roles

With [IAM enforcement](iam.md) on, `CreateWebLoginToken` and `InvokeRestApi` are checked on `arn:aws:airflow:<region>:<account>:role/<environment>/<role>` for each of Airflow's default roles, `Admin`, `Op`, `User`, `Viewer` and `Public`, as the policies in Amazon MWAA's [user guide](https://docs.aws.amazon.com/mwaa/latest/userguide/access-policies.html) name them. A caller allowed none of them gets `AccessDeniedException`. One allowed some signs in as an Airflow user of their own that has exactly those default roles: for `assumed-role/Dev/ana` it is `assumed-role:Dev:ana`, which `AirflowIdentity` in the answer of `CreateWebLoginToken` names. Floci creates the user at the first sign-in and sets its roles at each later one, so a default role added in the Airflow UI goes again, and a custom role stays, as [on AWS](https://docs.aws.amazon.com/mwaa/latest/userguide/limit-access-to-dags.html). The user's sign-ins share those roles: a later one with other roles changes what an earlier session may do.

With enforcement off everyone signs in as the environment's `admin` user. So does the account's root user, unless a service control policy keeps one of the roles from them.

### Startup scripts (`StartupScriptS3Path`)

If configured, the script is fetched from S3 at environment-creation time and injected into the Airflow container before it starts. It runs first, then `requirements.txt` is installed, then `airflow db migrate` and the triggerer, scheduler and webserver start, matching real MWAA's ordering. Variables the script exports (a private index URL for `pip`, for example) are still set when `requirements.txt` installs, at creation and on every later reinstall. Two behaviors worth knowing about since they're not obvious from the API surface:

- The `airflow` OS user is granted passwordless `sudo` inside the container specifically so scripts using `sudo apt-get ...`-style commands (the pattern shown in AWS's own startup-script documentation) work — the stock `apache/airflow` image ships `sudo` but requires a password by default, so without this grant any `sudo` line would hang.
- A fixed set of Floci-managed environment variables (the Fernet key, the database connection string, the executor setting, and the AWS-SDK-redirection variables described below) are snapshotted before the script runs and restored immediately after, so a script that touches one of these — intentionally or not — can't break the environment. This mirrors real MWAA's "reserved environment variables" behavior.
- A script that fails (non-zero exit, or fails to inject at all) fails `CreateEnvironment` outright, matching real MWAA gating environment creation on startup-script success.

### Plugins (`PluginsS3Path`)

`plugins.zip` is fetched from S3 when the environment is created and unpacked into `/usr/local/airflow/plugins`, Airflow's plugins folder, before the startup script and `requirements.txt` run. Both can use what is in it, for example `--find-links /usr/local/airflow/plugins` for Python wheels, and files keep the permissions the archive holds. A file that is not in S3 or is not a zip archive fails the environment's creation. When Floci starts the containers again and the file is gone from S3, the environment comes back without its plugins.

### Execution role (`ExecutionRoleArn`)

DAG code, the startup script and the plugins call AWS as the environment's execution role, with no code change: `GetCallerIdentity` answers `assumed-role/<role>/AmazonMWAA-airflow`, as on AWS, and with [IAM enforcement](iam.md) on, the role's policies decide what they may do. The Airflow container serves the role's session on its own loopback address, which `AWS_CONTAINER_CREDENTIALS_FULL_URI` names and the AWS SDKs and CLI read; Amazon MWAA serves it at `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI`. Floci replaces the session before it ends (`FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_TTL_SECONDS`, 6 hours by default), also in containers that ran on while Floci restarted. Keys that DAG code or the startup script sets itself come first, as on AWS.

The role must exist in the environment's account when its containers start. With none, Floci logs a warning and the code runs with placeholder credentials of the environment's account, which no policy limits, as for a Lambda function whose role Floci does not know; an `UpdateEnvironment` that names another role, or a restart of Floci that starts the containers again, picks it up. The role's trust policy is not checked. Floci itself reads the DAGs and files from S3 without the role, so a role that cannot read the bucket does not stop them.

### S3 object versions

`PluginsS3ObjectVersion`, `RequirementsS3ObjectVersion` and `StartupScriptS3ObjectVersion` name the version of each file to use. AWS requires the version of a plugins or requirements file; Floci reads the latest when a request names none. An update that changes `SourceBucketArn` drops the versions it does not name, and one that changes the path of a file drops that file's version.

### CloudWatch Logs (`LoggingConfiguration`)

Each enabled log type gets the log group AWS gives it, `airflow-<name>-DAGProcessing`, `-Scheduler`, `-Task`, `-WebServer` or `-Worker`, and `GetEnvironment` names it in `CloudWatchLogGroupArn`. In mock mode the groups exist too, but stay empty. Deleting the environment leaves them. Log streams are named as Amazon MWAA's own images name them:

| Log group | Streams |
|---|---|
| `Task` | one for each task attempt, `dag_id=.../run_id=.../task_id=.../attempt=1.log`, with `_` for each `:` |
| `Scheduler` | `scheduler_<host>_<time>.log`, `triggerer_<host>_<time>.log` |
| `DAGProcessing` | `scheduler_<file>.log` for each DAG file and `dag_processor_manager.log`; on Airflow 3 `scheduler_dag_processor_<file>.log` and `dag-processor-manager.log` |
| `WebServer` | `webserver_<host>_<time>.log` |

The startup script's output (`startup_script_execution_<host>_<time>.log`) and pip's (`requirements_install_<host>_<time>.log`) go to `Scheduler`, `WebServer` and `Worker`, each if enabled, since Amazon MWAA runs both on all three. `Worker` gets nothing else: tasks run inside the scheduler, so what a worker would log is in `Scheduler`.

A line is sent when its level is `LogLevel` or above, and one that names no level, such as a traceback's, goes with the line before it. The startup script's and pip's lines are always sent. A change through `UpdateEnvironment` applies to the next line, except that one to or from `DEBUG` replaces the containers, as Airflow logs at that level only when started with it. Lines arrive a few seconds after they are written. A log group you delete is created again only when you disable its log type and enable it again.

### Customer managed key (`KmsKey`)

`CreateEnvironment` takes the ID or the ARN of a KMS key and `GetEnvironment` returns it as given. The key must be an enabled, symmetric customer managed key of the environment's account and Region. As on AWS, an alias or a multi-Region key is refused, and the key cannot be changed later. The environment gets on it the four grants the user guide lists, `mwaa-grant-for-env-mgmt-role-<name>`, `mwaa-grant-for-lambda-exec-<name>`, `mwaa-grant-for-cfn-mgmt-<name>` and `mwaa-fargate-access-for-<name>`, for `airflow.<region>.amazonaws.com`; deleting the environment removes them. A log group created for the environment names the key in `kmsKeyId`. Without `KmsKey`, AWS uses a key of its own, and `GetEnvironment` returns none.

With [IAM enforcement](iam.md) on, the caller needs `kms:DescribeKey` and `kms:CreateGrant` on the key, as Amazon MWAA asks KMS for both on their behalf. Each request is decided on the caller's policies and the key's, with `kms:ViaService` `airflow.<region>.amazonaws.com`, and each grant with its principals and operations (`kms:GranteePrincipal`, `kms:RetiringPrincipal`, `kms:GrantOperations`). A caller refused one gets `AccessDeniedException` with KMS's message and no environment. `tools/aws/fetch_mwaa_kms_permissions.py` vendors the policy and the grants from the MWAA user guide. The policy also covers managing an environment, so what a creation needs of it is what the CloudFormation resource's create handler needs too.

The environment's containers and volumes on your machine are not encrypted with the key, and disabling it does not stop the environment.

### Customer-managed endpoints (`EndpointManagement`)

With `EndpointManagement` `CUSTOMER`, `CreateEnvironment` leaves the environment `PENDING`, with nothing running, until you create its VPC endpoints. `GetEnvironment` returns the services to create them to: `DatabaseVpcEndpointService`, and `WebserverVpcEndpointService` when `WebserverAccessMode` is `PRIVATE_ONLY`. Each needs an available endpoint of type `Interface` that covers every subnet of the environment. Within seconds of the last one the environment is `CREATING` again, then `AVAILABLE`. As on AWS, one without its endpoints after 72 hours is `CREATE_FAILED`.

```bash
SERVICE=$(aws mwaa get-environment --name my-environment \
  --query Environment.DatabaseVpcEndpointService --output text)
aws ec2 create-vpc-endpoint --vpc-id vpc-1 --vpc-endpoint-type Interface \
  --service-name "$SERVICE" --subnet-ids subnet-1 subnet-2
```

The endpoints can be in another account, such as the owner's of a shared VPC, and the `PENDING` [event](#status-change-events) carries both service names, for a function that creates them. This works in mock mode too. The endpoints only gate the create: Airflow reaches its database without them, and deleting them later changes nothing. With `SERVICE`, the default, Floci neither creates endpoints in your VPC nor returns service names.

### IAM Identity Center (`IdentityCenterConfiguration`)

With an `IdentityCenterConfiguration`, an environment's users sign in to the Airflow UI with [IAM Identity Center](ssoadmin.md) instead of a web login token. It holds the URL of the access portal (`StartUrl`) and the identity store (`IdentityStoreId`), both required. As on AWS, it needs Airflow 3.3.1 or later and a `WebserverAccessMode` other than `PRIVATE_ONLY`, which Floci otherwise refuses with `ValidationException`, and `InvokeRestApi` then fails, with `ValidationException` too. `UpdateEnvironment` can add it or change its values, which replaces the containers, but cannot remove it.

Opening the webserver URL leads to a **Sign in to Airflow** page. It shows a one-time code and a link to confirm it at, Floci's `/device` page, and goes on by itself once the code is confirmed. The user needs a Permission Set assigned for the environment's account, directly or through a group; one with several selects the role to use. The session lasts as long as the Permission Set's, or `aws_mwaa.session_duration_minutes` (720 unless set) if that is shorter, and a copy of its token stops working then too. After a restart of Floci everyone signs in again.

Floci's `/device` page confirms every code as one user, the one whose ID `FLOCI_SERVICES_SSOOIDC_LOCAL_PRINCIPAL_ID` holds, so set it to a user of the identity store. Floci's own instance is in the default Region, and an environment in another Region cannot sign in with it, as on AWS.

```bash
aws mwaa update-environment --name my-environment \
  --identity-center-configuration StartUrl=https://example.awsapps.com/start,IdentityStoreId=$STORE_ID
```

With [IAM enforcement](iam.md) on, each request a user makes in the Airflow UI or its REST API is checked as `airflow:AccessAirflowResource` on the environment, with the policies of the role they signed in with and the condition keys AWS documents: `airflow:ResourceType`, `airflow:ResourceAction`, `airflow:ResourceId`, `airflow:DagAccessEntity` and `airflow:TeamNames`, the names of the user's groups. A request they do not allow gets `403`. The DAG list asks for `LIST` and the home page for `GET`, both without a `ResourceId`, so allow both:

```json
{
  "Effect": "Allow",
  "Action": "airflow:AccessAirflowResource",
  "Resource": "arn:aws:airflow:us-east-1:000000000000:environment/my-environment",
  "Condition": {
    "StringEquals": {
      "airflow:ResourceType": "DAG",
      "airflow:ResourceAction": ["GET", "LIST"]
    }
  }
}
```

A changed policy applies once the Permission Set is provisioned again, without a new sign-in; a changed group at the next one. The menu shows every page, also those the role cannot open. Without enforcement everyone who signs in is an Airflow Admin, whichever role they select. As on AWS, Airflow's Security menu is not available. Signing out of IAM Identity Center does not end a session in Airflow.

### Multi-team environments (`Teams`)

An environment with IAM Identity Center can have up to 20 teams, each with a DAG folder of its own (`SourceBucketArn` and `DagS3Path`) beside the environment's, which all users share. Floci turns on Airflow's multi-team mode, syncs each team's folder from its bucket and gives a user the teams named exactly as one of their groups in the identity store, as they are when the user signs in. A user sees and uses the DAGs, variables, connections and pools of their own teams and the shared ones, and gets `403` for another team's, in the Airflow UI and in its REST API.

```bash
aws mwaa update-environment --name my-environment --teams '{
  "AddOrUpdate": {"ml-ops": {"SourceBucketArn": "arn:aws:s3:::my-bucket", "DagS3Path": "teams/ml-ops/"}},
  "Remove": ["analytics"]
}'
```

Adding or removing a team replaces the containers; another folder for one does not. What belonged to a removed team stays in Airflow's database but nobody can reach it, also once the last team is gone and Airflow is back in single-team mode. Without `IdentityCenterConfiguration`, with folders that overlap as S3 prefixes (`dags` and `dags-team-a/` do, `dags/` and `dags-team-a/` do not), or with a team both added and removed in one update, the request fails with `ValidationException`.

As on AWS, this keeps teams apart in the UI and the REST API only: every team's DAG code runs in the same Airflow with the environment's execution role. While an environment has teams, its `dag_processor.dag_bundle_config_list` option is ignored. In CloudFormation, a team the template's `Teams` no longer names is removed, an empty `Teams` removes them all, and a template without `Teams` leaves them as they are.

### AWS SDK calls from DAG code

The Airflow container is pointed back at Floci itself (`AWS_ENDPOINT_URL`, region, the [execution role's](#execution-role-executionrolearn) credentials) using the same mechanism Lambda and ECS containers already use to reach the emulator, so a DAG's own `boto3.client("s3")`/`boto3.client("secretsmanager")` calls resolve against Floci instead of attempting to reach real AWS.

### VPC (`NetworkConfiguration`)

Amazon MWAA runs an environment's workers in the subnets its `NetworkConfiguration` names. Floci puts the Airflow container on that VPC's Docker network, at an address leased from the first subnet, the way it places EC2 instances and VPC-configured Lambda functions, so a DAG reaches an EC2 instance, or anything else in the VPC, by its private IP. The container keeps the network it was created on, where its metadata database is. A subnet EC2 does not know, or `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED=false`, leaves it there alone. Security groups are not enforced, as for EC2. As on AWS, `DeleteSubnet` refuses a subnet an environment uses (`DependencyViolation`), and `UpdateEnvironment` changes only the security groups: an environment's subnets, and so its VPC, are fixed at creation.

!!! note "Docker socket required"
    Real mode starts Docker containers. Mount the Docker socket and set the Docker network so containers can reach each other.

```yaml
services:
  floci:
    image: floci/floci:latest
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    ports:
      - "4566:4566"
      - "8700-8799:8700-8799"
    environment:
      FLOCI_SERVICES_MWAA_DOCKER_NETWORK: my_project_default
```

Publishing the proxy range, as above, makes each environment's `WebserverUrl` reachable from the host. Floci still hands out ports from a range its own container publishes, since each proxy listens inside Floci's container, and skips a port in it another container publishes. Floci finds its own container by its hostname, so leave `hostname:` unset or set it to the container's name.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_MWAA_ENABLED` | `true` | Enable the MWAA service |
| `FLOCI_SERVICES_MWAA_MOCK` | `false` | Metadata-only mode (no Docker) |
| `FLOCI_SERVICES_MWAA_DEFAULT_POSTGRES_IMAGE` | `postgres:16-alpine` | Metadata-database Docker image |
| `FLOCI_SERVICES_MWAA_SUPPORTED_VERSIONS` | `3.3.1,3.2.1,3.0.6,2.11.2,2.11.0,2.10.5,2.10.3,2.10.1,2.9.3,2.9.2,2.8.4,2.8.1,2.7.2` | Comma-separated `AirflowVersion` allow-list; `CreateEnvironment` rejects any other value |
| `FLOCI_SERVICES_MWAA_DEFAULT_VERSION` | `3.3.1` | `AirflowVersion` used when the request omits one; when the list above leaves it out, the latest version in the list |
| `FLOCI_SERVICES_MWAA_PROXY_BASE_PORT` | `8700` | First port in the web/CLI proxy range |
| `FLOCI_SERVICES_MWAA_PROXY_MAX_PORT` | `8799` | Last port in the web/CLI proxy range |
| `FLOCI_SERVICES_MWAA_DATA_PATH` | `./data/mwaa` | Host data directory root |
| `FLOCI_SERVICES_MWAA_DOCKER_NETWORK` | *(unset)* | Docker network for the Postgres/Airflow containers (falls back to the global `FLOCI_DOCKER_NETWORK`, then Floci's own network) |
| `FLOCI_SERVICES_MWAA_KEEP_RUNNING_ON_SHUTDOWN` | `false` | Leave Postgres/Airflow containers running after Floci stops |
| `FLOCI_SERVICES_MWAA_DAG_SYNC_INTERVAL_SECONDS` | `30` | How often to poll S3 for DAG and `requirements.txt` changes |
| `FLOCI_SERVICES_MWAA_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish the `AmazonMWAA` and `AWS/MWAA` metrics of running environments once a minute |
| `FLOCI_SERVICES_MWAA_INSTALL_REQUIREMENTS` | `true` | Install `RequirementsS3Path` (via `pip install -r`) before Airflow starts, and again when it changes |

## DAG and requirements sync

Every `dag-sync-interval-seconds`, Floci lists the environment's `DagS3Path` prefix in the bucket referenced by `SourceBucketArn` and copies any changed files into the container's `/usr/local/airflow/dags`, Airflow's DAG folder on Amazon MWAA too, reusing Floci's existing in-process S3 emulation rather than any new AWS-facing surface. `RequirementsS3Path`, if set, is fetched at creation and installed inside the container after the startup script and before Airflow starts, so a DAG can import its packages from the first parse. A `requirements.txt` with no `--constraint` (or `-c`) line, of its own or in a file it includes with `-r`, is installed under the constraints Apache Airflow publishes for the environment's version, as on AWS. The later images hold that file; for an earlier version, such as 2.7.2, `pip` downloads it from GitHub, so without access to GitHub add a `--constraint` line of your own. If that first install fails, the first DAG-sync pass logs pip's exit code and installs the file again. After that it is installed again whenever its content changes, unless `RequirementsS3ObjectVersion` pins it. Every install stops after 15 minutes, and reinstalls run in the background, one at a time per environment, so a slow one never holds up the DAG sync. A broken DAG file or a failing `pip install` is logged but never fails the environment, matching real MWAA behavior.

## Updates

An `UpdateEnvironment` that changes `AirflowVersion`, `AirflowConfigurationOptions`, `ExecutionRoleArn`, whether a log type is at `DEBUG`, or the bucket, path or version of the requirements, startup script or plugins file replaces the environment's containers, as on AWS. The call returns at once and the environment is `UPDATING` until Airflow is healthy with the new settings, then `AVAILABLE`. Its web server does not answer meanwhile, and running tasks are stopped. The metadata database, the DAGs and the webserver URL stay. Any other change, or a request that names the values the environment already has, takes effect at once and leaves the containers running. In mock mode every change does.

A version change goes to any supported version of the same major version, up or down. Between Airflow 2 and 3 it goes through 2.11, as on AWS: 2.10.3 to 3.0.6 fails with `ValidationException`, 2.10.3 to 2.11.2 and then to 3.0.6 works. The environment is `CREATING_SNAPSHOT` while Floci copies the metadata database, beside the original on the same volume.

When the containers do not start with the new settings, exit before Airflow is healthy, or are not healthy after 1,100 seconds, the limit in Amazon MWAA's own images, the environment is `ROLLING_BACK` while they start again with the settings, and after a version change the database, from before. It then ends `UPDATE_FAILED`, which is ready to use, or `UNAVAILABLE` if that fails too. `LastUpdate` holds the outcome: `PENDING`, `SUCCESS` or `FAILED`, with the reason in `Error`. An update that was running when Floci stopped is rolled back at the next start. As at creation, a failing `pip install` does not fail an update.

An environment that is `UPDATING`, `CREATING_SNAPSHOT`, `ROLLING_BACK` or `DELETING` takes no update, and one still being created, `PENDING` or under `MAINTENANCE` takes none that replaces its containers: both fail with `ValidationException`. `WorkerReplacementStrategy` is returned in `LastUpdate`, but `GRACEFUL` stops running tasks too, as they run in the container that is replaced.

## Status change events

Each time an environment's status changes, Floci sends an `MWAA Environment Status Change` event from `aws.airflow` to the default EventBridge bus of its account and Region, so a rule can wait for `AVAILABLE` or alert on `UPDATE_FAILED`:

```json
{
  "source": ["aws.airflow"],
  "detail-type": ["MWAA Environment Status Change"],
  "detail": {"status": ["AVAILABLE", "CREATE_FAILED", "UPDATE_FAILED"]}
}
```

AWS publishes the source and the type, but no example of the event. Floci's `detail` is the environment as `GetEnvironment` returns it, its members in lower camel case (`name`, `status`, `networkConfiguration.subnetIds`), which is how the Lambda function in the Amazon MWAA user guide reads it. `AirflowConfigurationOptions` is left out, as the API marks it sensitive. An environment that Floci deletes ends with `DELETED`.

## CloudWatch metrics

Once a minute Floci publishes the metrics of every running environment in both of Amazon MWAA's namespaces, so dashboards and alarms on them work with no `PutMetricData`. Mock mode publishes none.

`AmazonMWAA` holds Airflow's own metrics, such as `RunningTasks`, `SchedulerHeartbeat` and `TaskInstanceDuration`, under the names, units and dimensions of the user guide's tables plus `Environment`. Which ones there are depends on the Airflow version. Airflow sends them to a collector in its container, and each is stamped with the minute it was sent in. `metrics.metrics_allow_list`, `metrics.metrics_block_list` and `metrics.statsd_on` choose the ones that reach CloudWatch; other `metrics.*` options have no effect, as on AWS. In the metrics of a task, a DAG ID with a dot in it is split at the first one, since Airflow joins the DAG and the task with a dot too.

`AWS/MWAA` holds what Floci measures:

| Metric | Dimensions besides `Environment` | Source |
|---|---|---|
| `CPUUtilization`, `MemoryUtilization`, `NetworkRxBytes`, `NetworkTxBytes` | `Cluster`: `Scheduler`, `BaseWorker`, `WebServer` | The Airflow container |
| `CPUUtilization`, `FreeableMemory`, `NetworkReceiveThroughput`, `NetworkTransmitThroughput`, `DatabaseConnections` | `DatabaseRole`: `WRITER` | The metadata database |
| `RunningTasks`, `QueuedTasks`, `ApproximateAgeOfOldestTask` | none | Airflow's task instances |

One container runs all of Airflow, so its three clusters show the same values, and there are none for additional workers or web servers. CPU is the share of the whole machine's.

An environment that an older Floci started, and that kept running, has no Airflow metrics until its containers are started again.

## Restarts

With persistent storage (any `FLOCI_STORAGE_MODE` other than `memory`), an environment comes back when Floci starts again, with its metadata database as it was: DAG runs, connections, variables and the admin user. Shutdown removes the environment's Postgres and Airflow containers, unless `FLOCI_SERVICES_MWAA_KEEP_RUNNING_ON_SHUTDOWN` keeps them, and keeps their volumes. Floci keeps the secrets the database was set up with (its password, the Fernet key Airflow encrypts connections and variables with, and the admin password) in `mwaa-environment-runtime.json` beside the environments; `GetEnvironment` never returns them.

At startup each environment reports `MAINTENANCE`, or `CREATING` if it was still being created, and its containers come back in the background, without Floci waiting for them to report itself ready. Containers that outlived Floci, kept running or left behind when Floci was killed, are taken over, except an Airflow 3.0 one from a Floci that did not yet give callers an Airflow user of their own. Otherwise new ones start on the kept volumes with the kept secrets, running the startup script and installing `requirements.txt` as at creation. The web proxy comes back on the port `WebserverUrl` names, or on a new one, which `WebserverUrl` then names, when that port is taken. The environment turns `AVAILABLE` once Airflow reports healthy, as after `CreateEnvironment`. Its first DAG sync then compares the DAG folder with `DagS3Path`, so a DAG deleted from S3 while Floci was stopped is removed. One whose containers do not start, or exit before Airflow is healthy, is `UNAVAILABLE` and is tried again at the next start; one that was still being created is `CREATE_FAILED`. An environment deleted while its containers come back reads `DELETING` and keeps its name until its containers are up and removed with its volumes; one still `DELETING` when Floci stops is removed at the next start. An environment stored by an older Floci, which kept none of those secrets, gets them back from a container left under its name, if one is; with none left, its volumes went at the shutdown then and it starts on empty ones, and one whose volumes are still there is left `UNAVAILABLE` rather than started on new ones. Containers and volumes named before the `floci-aws-` prefix are found too: taken over, removed, or started on. When Docker cannot say which containers or volumes are left, the environment's restore fails and nothing is removed. Web login and CLI tokens do not survive a restart.

In memory mode the environments are gone after a restart, so shutdown removes their volumes too.

## ARN Format

```
arn:aws:airflow:<region>:<accountId>:environment/<name>
```

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create an environment
aws mwaa create-environment \
  --name my-environment \
  --execution-role-arn arn:aws:iam::000000000000:role/mwaa-role \
  --source-bucket-arn arn:aws:s3:::my-mwaa-bucket \
  --dag-s3-path dags \
  --network-configuration SubnetIds=subnet-1,subnet-2,SecurityGroupIds=sg-1 \
  --airflow-version 3.3.1

# Get the environment (poll Status until AVAILABLE)
aws mwaa get-environment --name my-environment

# List environments
aws mwaa list-environments

# Get a web login token
aws mwaa create-web-login-token --name my-environment

# Get a CLI token, then call the bridge directly
aws mwaa create-cli-token --name my-environment
curl -s -X POST "http://localhost:<proxyPort>/aws_mwaa/cli" \
  -H "Authorization: Bearer <CliToken>" \
  -H "Content-Type: text/plain" \
  --data-raw "dags list"

# Call the Airflow REST API
aws mwaa invoke-rest-api --name my-environment --path /dags --method GET
aws mwaa invoke-rest-api --name my-environment --path /variables --method POST \
  --body '{"key": "my-key", "value": "my-value"}'

# Tag the environment
aws mwaa tag-resource \
  --resource-arn arn:aws:airflow:us-east-1:000000000000:environment/my-environment \
  --tags env=dev,team=platform

# Delete the environment
aws mwaa delete-environment --name my-environment
```

## Java SDK Example

```java
MwaaClient mwaa = MwaaClient.builder()
    .endpointOverride(URI.create("http://localhost:4566"))
    .region(Region.US_EAST_1)
    .credentialsProvider(StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test", "test")))
    .build();

// Create environment
CreateEnvironmentResponse created = mwaa.createEnvironment(r -> r
    .name("my-environment")
    .executionRoleArn("arn:aws:iam::000000000000:role/mwaa-role")
    .sourceBucketArn("arn:aws:s3:::my-mwaa-bucket")
    .dagS3Path("dags")
    .networkConfiguration(n -> n
        .subnetIds("subnet-1", "subnet-2")
        .securityGroupIds("sg-1"))
    .airflowVersion("3.3.1"));

// Get environment
GetEnvironmentResponse described = mwaa.getEnvironment(r -> r
    .name("my-environment"));

System.out.println(described.environment().statusAsString()); // AVAILABLE

// List environments
List<String> names = mwaa.listEnvironments(r -> {}).environments();

// Tag resource
mwaa.tagResource(r -> r
    .resourceArn(created.arn())
    .tags(Map.of("team", "platform")));

// Delete environment
mwaa.deleteEnvironment(r -> r.name("my-environment"));
```

## CloudFormation

`AWS::MWAA::Environment` creates, updates and deletes a real environment through the same code as the API. A create or an update waits until the environment is `AVAILABLE`, or `PENDING` with [customer-managed endpoints](#customer-managed-endpoints-endpointmanagement), so the same template can create those, and fails if it ends `CREATE_FAILED` or `UPDATE_FAILED`. `Ref` returns the environment's name, and `Fn::GetAtt` gives `Arn`, `WebserverUrl`, the endpoint services of customer-managed endpoints and the log group of each enabled log type, such as `LoggingConfiguration.TaskLogs.CloudWatchLogGroupArn`.

A new `Name` replaces the environment. Changing `KmsKey`, `EndpointManagement` or the subnets needs a new `Name` too, as on AWS. An update that fails rolls back.

## Not Implemented

The following are current, known gaps:

- No per-component `MWAA_AIRFLOW_COMPONENT` environment variable. Real MWAA runs the startup script separately on webserver, scheduler, and worker; Floci runs the webserver, scheduler and triggerer (and the DAG processor on Airflow 3) together in one container, so there's no per-component distinction to expose.
- `EnvironmentClass`, `MinWorkers`, `MaxWorkers`, `Schedulers`, `MinWebservers`, `MaxWebservers` and `WeeklyMaintenanceWindowStart` are stored and returned but change nothing: one container with LocalExecutor runs every task, with one web server, no Celery workers, no autoscaling and no maintenance.
- The [IAM Identity Center](#iam-identity-center-identitycenterconfiguration) sign-in does not need the `identitystore` permissions AWS requires in the Permission Set, and its access checks are not in CloudTrail as `CheckAuthorization`.
- `EphemeralStorage*`, `ActiveConnectionCount` and the database's disk metrics are not in `AWS/MWAA`.
