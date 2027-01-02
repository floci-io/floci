# Amazon SageMaker

Floci emulates SageMaker control-plane APIs and runs real Docker containers for local training jobs, processing jobs and hosted endpoints. Containers use the SageMaker `/opt/ml` contract rather than mocks. Step Functions can train, deploy and invoke a model: see [Amazon SageMaker tasks](step-functions.md#amazon-sagemaker-tasks).

## Supported operations

| Area | Operations |
| --- | --- |
| Models | `CreateModel`, `DescribeModel`, `DeleteModel`, `ListModels` |
| Endpoint configs | `CreateEndpointConfig`, `DescribeEndpointConfig`, `DeleteEndpointConfig`, `ListEndpointConfigs` |
| Endpoints | `CreateEndpoint`, `DescribeEndpoint`, `UpdateEndpoint`, `DeleteEndpoint`, `ListEndpoints` |
| Training | `CreateTrainingJob`, `DescribeTrainingJob`, `ListTrainingJobs`, `StopTrainingJob` |
| Processing | `CreateProcessingJob`, `DescribeProcessingJob`, `ListProcessingJobs`, `StopProcessingJob` |
| Studio domains | `CreateDomain`, `DescribeDomain`, `ListDomains`, `UpdateDomain`, `DeleteDomain` |
| User profiles | `CreateUserProfile`, `DescribeUserProfile`, `ListUserProfiles`, `UpdateUserProfile`, `DeleteUserProfile` |
| Tags | `AddTags`, `ListTags`, `DeleteTags` |
| Runtime | `InvokeEndpoint` (`POST /endpoints/{EndpointName}/invocations`), `InvokeEndpointWithResponseStream` (`POST /endpoints/{EndpointName}/invocations-response-stream`), `InvokeEndpointAsync` (`POST /endpoints/{EndpointName}/async-invocations`) |

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: a model, an endpoint configuration, an endpoint, a
training job or a processing job by its name, as `arn:aws:sagemaker:<region>:<account>:<type>/<name>`, the ARN Floci
mints, and a tag call on its `ResourceArn`. `CreateEndpoint` and `UpdateEndpoint` are checked on the
endpoint their `EndpointName` names and the configuration their `EndpointConfigName` names, and
`ListTags` on the resource its `ResourceArn` names; the other list actions name no resource and are
checked on `*`. A create carrying `Tags` also needs `sagemaker:AddTags`. A runtime invocation is
checked as `sagemaker:InvokeEndpoint` on the endpoint its path names, by the route botocore's
SageMaker Runtime model gives it, and on the inference component its
`X-Amzn-SageMaker-Inference-Component` header names, and an asynchronous one as
`sagemaker:InvokeEndpointAsync` on the endpoint. The model of a multi-model endpoint its
`X-Amzn-SageMaker-Target-Model` header names is its `sagemaker:TargetModel` condition key, so a
policy can allow `company_a/*` alone, as the SageMaker guide's example does.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateModel` | Registers a model from `PrimaryContainer` or `Containers`; rejects an empty `Containers` array rather than dereferencing it. |
| `DescribeModel` | Returns a model by name, scoped to the calling region. |
| `DeleteModel` | Deletes a model by name, scoped to the calling region. |
| `ListModels` | Lists models for the calling region; supports `NameContains`, `CreationTimeAfter`, `CreationTimeBefore`, `MaxResults` (1-100), and `NextToken` pagination. |
| `CreateEndpointConfig` | Creates an endpoint configuration; every `ProductionVariants[].ModelName` must already exist. |
| `DescribeEndpointConfig` | Returns an endpoint configuration by name, scoped to the calling region. |
| `DeleteEndpointConfig` | Deletes an endpoint configuration by name, scoped to the calling region. |
| `ListEndpointConfigs` | Lists endpoint configurations for the calling region; supports `MaxResults` and `NextToken`. |
| `CreateEndpoint` | Starts hosting the configured model image asynchronously; the endpoint is `Creating` until the container passes its `/ping` check. |
| `DescribeEndpoint` | Returns an endpoint's status, scoped to the calling region. |
| `DeleteEndpoint` | Stops and removes the endpoint's container; a start still in flight for this endpoint discards its result instead of resurrecting the deleted record. |
| `ListEndpoints` | Lists endpoints for the calling region; supports `MaxResults` and `NextToken`. |
| `UpdateEndpoint` | Swaps an endpoint to a new endpoint configuration, restarting its container; a superseded in-flight start discards its result. |
| `CreateTrainingJob` | Runs `AlgorithmSpecification.TrainingImage` asynchronously against the `/opt/ml` contract and uploads the resulting model artifacts to S3. |
| `DescribeTrainingJob` | Returns a training job's status and its `Environment`, scoped to the calling region. |
| `ListTrainingJobs` | Lists training jobs for the calling region; supports `NameContains`, `StatusEquals`, `MaxResults`, and `NextToken`. |
| `StopTrainingJob` | Moves an `InProgress` training job to `Stopping`, and to `Stopped` once its container has stopped, keeping the model it saved; a no-op against a job already in a terminal state. |
| `CreateProcessingJob` | Runs `AppSpecification.ImageUri` asynchronously with its S3 inputs and uploads its S3 outputs. See [Processing contract](#processing-contract). |
| `DescribeProcessingJob` | Returns a processing job's request, status, times, `ExitMessage` and `FailureReason`, scoped to the calling region. |
| `ListProcessingJobs` | Lists processing jobs for the calling region; supports every filter, `SortBy`, `SortOrder`, `MaxResults`, and `NextToken`. |
| `StopProcessingJob` | Stops a processing job, which is `Stopping` until its container has ended and then `Stopped`; refused for a job in a terminal state. |
| `CreateDomain` | Creates an in-service Studio domain with its settings, VPC fields and tags. |
| `DescribeDomain` | Returns a domain by ID in the caller's account and region. |
| `ListDomains` | Lists domains in the caller's account and region with `MaxResults` and `NextToken`. |
| `UpdateDomain` | Updates supplied domain settings and network fields. |
| `DeleteDomain` | Deletes a domain after its user profiles have been removed. |
| `CreateUserProfile` | Creates a profile in an existing domain with its own user settings. |
| `DescribeUserProfile` | Returns a profile by domain ID and name. |
| `ListUserProfiles` | Lists profiles with domain and name filters, sorting and pagination. |
| `UpdateUserProfile` | Updates supplied user settings on an existing profile. |
| `DeleteUserProfile` | Deletes a profile by domain ID and name. |
| `AddTags` | Adds tags to a model, endpoint config, endpoint, training job, processing job, domain or user profile identified by ARN. |
| `ListTags` | Lists tags on a SageMaker resource identified by ARN. |
| `DeleteTags` | Removes tags by key from a SageMaker resource identified by ARN. |
<!-- floci:actions:end -->

Studio domains and user profiles are control-plane records. This emulation does not create EFS storage,
Studio applications, or an IAM Identity Center user. Domain and profile operations return `InService`
without waiting for those resources.

## Training contract

`CreateTrainingJob` starts `AlgorithmSpecification.TrainingImage` with command `train` unless `ContainerEntrypoint`/`ContainerArguments` are supplied. Floci writes SageMaker config files under `/opt/ml/input/config`, downloads channel data from S3 into `/opt/ml/input/data/<channel>`, waits for container exit, and uploads `/opt/ml/model` as `model.tar.gz` under `OutputDataConfig.S3OutputPath/<TrainingJobName>/output/`.

When the container exits with a non-zero code, the `FailureReason` in `DescribeTrainingJob` is the first 1024 characters of `/opt/ml/output/failure`, without leading or trailing whitespace. If the container did not write that file, or left it blank, `FailureReason` is the end of its stderr, or the exit code when stderr is empty too.

The variables in `Environment` are set in the training container, up to 100 of them. Floci also sets `TRAINING_JOB_NAME`, `TRAINING_JOB_ARN`, `SAGEMAKER_REGION`, `AWS_REGION`, `AWS_DEFAULT_REGION`, `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`, `AWS_ENDPOINT_URL` and `FLOCI_ENDPOINT`. AWS does not document what happens when `Environment` has a name the service sets too; in Floci the container gets Floci's value, and `DescribeTrainingJob` returns the value from the request.

`StopTrainingJob` and a job that reaches `StoppingCondition.MaxRuntimeInSeconds` send the container SIGTERM and give it 120 seconds to save its model before it is killed. What is then in `/opt/ml/model` is uploaded as usual, and the job ends as `Stopped`. The secondary status is `MaxRuntimeExceeded` when the time limit ended it.

## Processing contract

`CreateProcessingJob` runs `AppSpecification.ImageUri` in one container. `ContainerEntrypoint` and `ContainerArguments` replace the image's `ENTRYPOINT` and `CMD` as [AWS documents](https://docs.aws.amazon.com/sagemaker/latest/dg/byoc-run-image.html), and without them the image runs as it was built. An image with an AWS ECR URI is pulled from [Floci's ECR](ecr.md).

- Before the container starts, Floci writes `/opt/ml/config/processingjobconfig.json` and `/opt/ml/config/resourceconfig.json`, copies the objects under each `S3Input` to its `LocalPath` and creates the `LocalPath` of each `S3Output`.
- The container gets the `Environment` of the request, and the Region, the endpoint of Floci and placeholder credentials of the job's account for its own AWS calls. As in a training container, one that Floci sets wins over one of the request with the same name, and `DescribeProcessingJob` returns the value from the request.
- When the container exits with 0, each `S3Output` is uploaded and the job is `Completed`. Symbolic links are left out, as in AWS. Any other exit code makes the job `Failed`, with the code and the end of the log as its `FailureReason`.
- `ExitMessage` is the first 1 KB of `/opt/ml/output/message`.
- A job that passes `MaxRuntimeInSeconds` (24 hours when it is not set) ends `Stopped`.
- Logs go to the `/aws/sagemaker/ProcessingJobs` log group, in the stream `<job name>/algo-1-<epoch seconds>`.

AWS does not document what happens to the outputs of a job that fails or is stopped. Floci does not start to upload them. When the stop or the failure comes during the upload, the files already uploaded stay in S3.

A job name can't be used again in the same account and Region. An input whose prefix holds no objects is refused. `RoleArn` is stored and returned, and has no effect on the job: Floci does not check the role, and the container does not run with its credentials. With [IAM enforcement](iam.md#iam-enforcement-mode) on, the caller of `CreateProcessingJob` needs `iam:PassRole` on that role.

`CreateProcessingJob` refuses what it can't run with a `ValidationException`:

- `DatasetDefinition` (Athena and Redshift), `FeatureStoreOutput` and the `ManifestFile` data type
- the `Pipe` input mode and the `Continuous` upload mode
- `https://` S3 locations
- an `InstanceCount` above one

An input or output with `AppManaged` set is left to the application. `InstancePreferences` always selects the first type. `NetworkConfig`, `ExperimentConfig`, `VolumeSizeInGB` and the KMS keys are stored and returned, and have no effect: the container's network is not isolated and the outputs are not encrypted with `KmsKeyId`.

`DeleteProcessingJob`, the Step Functions `createProcessingJob` integration and the `AWS::SageMaker::ProcessingJob` CloudFormation type are not available.

## GPU-backed training

On AWS, `ResourceConfig.InstanceType` *is* the hardware: `ml.g5.xlarge` provisions a machine that physically has one A10G. Floci has one host with whatever cards it has, so a GPU instance type is served by substituting a local device. That substitution is off by default and the SDK request is unchanged either way.

How many accelerators each `ml.*` type carries is a property of AWS, so it ships with Floci in `sagemaker/instance-type-catalog.yaml`. Configuration covers only the local decision of which of this machine's devices may be handed out:

```yaml
floci:
  services:
    sagemaker:
      gpu:
        enabled: true
        mode: cdi            # cdi | device-ids | count
        devices:
          - nvidia.com/gpu=GPU-0e1f2a3b
```

| Setting | Meaning |
| --- | --- |
| `enabled` | Off by default. While off, every training container is CPU-only, exactly as before. |
| `mode` | How the request reaches the daemon. `cdi` names [Container Device Interface](https://github.com/cncf-tags/container-device-interface) devices, `device-ids` uses daemon device ids, and `count` asks for a number and lets the daemon choose. |
| `devices` | The devices Floci may use, for `cdi` and `device-ids`. Unset allows none, so a shared machine does not hand over every GPU by default. Name every device the same way, all by index or all by GPU UUID: a list that mixes them could name one card twice, which would count it as two, and is refused, as is one that mixes whole cards with slices of cards (`MIG-` UUIDs) or writes one index two ways (`0` and `00`). Ignored by `count`. |

EC2 instances have settings of their own under `floci.services.ec2.gpu`, so enabling one service never hands GPUs to the other (see [EC2 GPU instance types](ec2.md#gpu-instance-types)).

`mode` defaults to `cdi` because daemons differ: Podman resolves only CDI and will accept a count request while attaching no device ([containers/podman#22645](https://github.com/containers/podman/issues/22645)). Choosing CDI means a misconfiguration fails the container start rather than quietly training on CPU. Use `count` or `device-ids` against Docker.

Processing jobs follow the same settings with the instance type of their `ClusterConfig`.

Floci does not reserve configured devices across concurrent jobs. In `cdi` and `device-ids` modes, each job takes the first devices it needs from the allowlist, so two simultaneous one-GPU jobs can target the same local card and contend for memory.

A training job fails with an explanatory `FailureReason`, rather than running on CPU, when:

- the instance type belongs to a GPU family (`ml.g*`, `ml.p*`, `ml.inf*`, `ml.trn*`) that the catalog does not list, so its accelerator count is unknown
- fewer devices are allowed than the instance type needs
- `cdi` or `device-ids` is selected with no `devices` configured
- `devices` names its devices in more than one way
- `InstanceCount` is above one, since Floci runs a job as a single container

Only the accelerator is substituted. An instance type also implies vCPU and memory, which Floci does not emulate for any service: EC2 instance types are metadata for `DescribeInstanceTypes` and do not size containers, and RDS records `DBInstanceClass` without acting on it. Resource limits are applied only where an API supplies an explicit number, as Lambda's `MemorySize` does.

## Endpoint hosting

`CreateEndpoint` starts the model image as a long-lived Docker container with command `serve`, port `8080`, `/ping` health checks, and `/invocations` runtime proxying. `ModelDataUrl` artifacts are downloaded from S3 and placed in `/opt/ml/model`. An invocation passes its `Content-Type`, `Accept` and `X-Amzn-SageMaker-Target-Model` headers on to the container; Floci does not load the models of a multi-model endpoint itself.

`InvokeEndpointWithResponseStream` calls the same `/invocations` and sends each piece of the container's answer as a `PayloadPart` event as it arrives, so a container that streams its answer is seen streaming. It passes on `Content-Type`, `X-Amzn-SageMaker-Accept` (as `Accept`) and `X-Amzn-SageMaker-Custom-Attributes`, and returns the container's content type and custom attributes and the variant that answered. A container that answers 4xx or 5xx gives `ModelError` (424). Once the stream has started, an answer that breaks off ends it with `ModelStreamError` `StreamBroken`, and one that is not finished within 8 minutes with `ModelInvocationTimeExceeded`. An endpoint runs its first production variant only, so a `TargetVariant` naming another one is refused. The inference component, session, target container, inference ID and prefix-aware ID headers are accepted and have no effect.

### Asynchronous inference

An endpoint whose configuration has an `AsyncInferenceConfig` takes `InvokeEndpointAsync` only, and the other two runtime operations refuse it. The call answers 202 with the inference ID and where the outcome will be. The request then waits in the endpoint's queue, goes to the container's `/invocations`, and the answer is written to `S3OutputPath`. The input is either `Body`, up to 128,000 bytes, or an object of up to 1 GB that `InputLocation` names.

- `S3OutputPathExtension` and `Filename` shape the output's key, which is `<inference ID>.out` without them. A failure goes to `S3FailurePath` as `<inference ID>-error.out`: the container's answer when it was 4xx or 5xx, otherwise the reason. Outputs are encrypted with `KmsKeyId` when it is set.
- `SuccessTopic` and `ErrorTopic` get an `InferenceResult` message for each outcome, with the response in it when `IncludeInferenceResponseIn` asks for it and it is at most 128 KB. `CreateEndpoint` and `UpdateEndpoint` send both topics a `TestNotification`.
- `MaxConcurrentInvocationsPerInstance` limits how many invocations run at once, 4 when it is not set. An invocation that waits longer than `RequestTTLSeconds` or runs longer than `InvocationTimeoutSeconds` fails. A failed invocation is not retried.
- An endpoint keeps the `AsyncInferenceConfig` it was created or last updated with, whatever happens to its endpoint configuration afterwards. A request that waits while `UpdateEndpoint` restarts the container is sent once the endpoint is `InService` again, under the new limit, and fails when the endpoint is no longer asynchronous. Requests still waiting are lost when the endpoint is deleted or Floci restarts.
- S3 locations are read as `s3://` only. Floci does not publish the CloudWatch metrics or the data log of an asynchronous endpoint.

Endpoint container stdout and stderr are forwarded to CloudWatch Logs in the endpoint's account and Region.
The log group is `/aws/sagemaker/Endpoints/<EndpointName>`, with the hosted variant and local container ID
forming the stream name `<VariantName>/<ContainerId>`.

Endpoint containers are CPU-only for now; the `gpu` settings above apply to training and processing jobs.

Floci stops endpoint containers when it shuts down. With persistent storage, each endpoint that was `InService` or still `Creating` reports `Creating` when Floci starts again. An endpoint that was `Updating` keeps that status while its container restarts. The container starts afresh from the endpoint's saved variants and model, `ModelDataUrl` included, and the endpoint reports `InService` once `/ping` answers. If the container can't be started, the endpoint reports `Failed` with the reason, for instance when its model was deleted. A container a crash left running is replaced, a `Failed` endpoint stays as it is, and one a crash left `Deleting` is deleted with its container. Endpoint containers are named after the endpoint's account, Region and name, so endpoints of the same name in two accounts or Regions don't share one.

With persistent storage, Floci marks an `InProgress` training or processing job as `Failed` on restart. `DescribeTrainingJob` and `DescribeProcessingJob` report when the job ended and why. A job that was `Stopping` becomes `Stopped`. Jobs that already finished keep their results.

## EventBridge state changes

When EventBridge is enabled, SageMaker sends `aws.sagemaker` events to the default bus in the
resource's account and Region. The event's `resources` array contains the training job or endpoint ARN.
Delivery runs in the background on a best-effort basis. Floci logs delivery failures and drops events
when the queue is full. The SageMaker state transition has already been saved in either case.

- `SageMaker Training Job State Change` includes `detail.TrainingJobStatus` and
  `detail.SecondaryStatus`. A completed job can be matched with `"detail":{"TrainingJobStatus":["Completed"]}`.
  The detail carries the execution role when supplied, the last modification time, and the history
  of secondary statuses. It includes the model artifact's S3 URI when available and the failure reason
  when the job fails.
- `SageMaker Endpoint State Change` includes `detail.EndpointStatus` in the [AWS event format](https://docs.aws.amazon.com/sagemaker/latest/dg/automating-sagemaker-with-eventbridge.html),
  such as `IN_SERVICE`, plus the endpoint configuration name and the desired variant settings saved
  for that deployment. Endpoint creation emits `CREATING`, and an endpoint update emits `UPDATING`.

## Examples

```python
import boto3
sm = boto3.client("sagemaker", endpoint_url="http://localhost:4566", region_name="us-east-1")
sm.create_model(ModelName="m", PrimaryContainer={"Image":"my-image"}, ExecutionRoleArn="arn:aws:iam::000000000000:role/r")
sm.create_endpoint_config(EndpointConfigName="cfg", ProductionVariants=[{"VariantName":"AllTraffic","ModelName":"m","InitialInstanceCount":1,"InstanceType":"ml.t2.medium"}])
sm.create_endpoint(EndpointName="ep", EndpointConfigName="cfg")
```

```bash
aws --endpoint-url=http://localhost:4566 sagemaker list-models
```
