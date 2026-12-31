# Testcontainers for .NET

The `Floci.Testcontainers.*` packages integrate the Floci emulators with [Testcontainers for .NET](https://dotnet.testcontainers.org/). Each cloud has a typed builder and per-service configuration records.

Targets `net8.0`, `net9.0`, `net10.0`, `netstandard2.0` and `netstandard2.1`.

## Installation

Install the package for the cloud your test uses:

```bash
dotnet add package Floci.Testcontainers.Aws
dotnet add package Floci.Testcontainers.Az
dotnet add package Floci.Testcontainers.Gcp
dotnet add package Floci.Testcontainers.Oci
```

These packages are published to [nuget.org](https://www.nuget.org/packages/Floci.Testcontainers.Aws). Each brings in the shared `Floci.Testcontainers.Core` package. AWS code uses the `Floci.Testcontainers.Aws` namespace; the other namespaces match their package names.

## Basic usage with xUnit

The container implements the Testcontainers builder pattern. Use `IAsyncLifetime` so it starts once per test class:

```csharp
using Amazon.S3;
using Amazon.S3.Model;
using Floci.Testcontainers.Aws;
using Xunit;

public sealed class S3Tests : IAsyncLifetime
{
    private readonly FlociContainer _floci = new FlociBuilder("floci/floci:latest").Build();

    public Task InitializeAsync() => _floci.StartAsync();

    public Task DisposeAsync() => _floci.DisposeAsync().AsTask();

    [Fact]
    public async Task CreatesAndListsBucket()
    {
        using var s3 = new AmazonS3Client(
            _floci.AccessKey,
            _floci.SecretKey,
            new AmazonS3Config
            {
                ServiceURL = _floci.GetEndpoint(),
                AuthenticationRegion = _floci.Region,
                ForcePathStyle = true,
            });

        await s3.PutBucketAsync(new PutBucketRequest { BucketName = "my-bucket" });

        var buckets = await s3.ListBucketsAsync();
        Assert.Contains(buckets.Buckets, b => b.BucketName == "my-bucket");
    }
}
```

`GetEndpoint()` returns `http://localhost:<mapped-port>/`. `Region`, `AccountId`, `AvailabilityZone`, `AccessKey` and `SecretKey` expose the container's identity defaults.

## SQS example

```csharp
using Amazon.SQS;
using Amazon.SQS.Model;
using Floci.Testcontainers.Aws;
using Xunit;

public sealed class SqsTests : IAsyncLifetime
{
    private readonly FlociContainer _floci = new FlociBuilder("floci/floci:latest").Build();

    public Task InitializeAsync() => _floci.StartAsync();

    public Task DisposeAsync() => _floci.DisposeAsync().AsTask();

    private AmazonSQSClient CreateClient() => new(
        _floci.AccessKey,
        _floci.SecretKey,
        new AmazonSQSConfig
        {
            ServiceURL = _floci.GetEndpoint(),
            AuthenticationRegion = _floci.Region,
        });

    [Fact]
    public async Task SendsAndReceivesMessage()
    {
        using var sqs = CreateClient();

        var queueUrl = (await sqs.CreateQueueAsync(
            new CreateQueueRequest { QueueName = "orders" })).QueueUrl;

        await sqs.SendMessageAsync(new SendMessageRequest
        {
            QueueUrl = queueUrl,
            MessageBody = """{"event":"order.placed"}""",
        });

        var received = await sqs.ReceiveMessageAsync(new ReceiveMessageRequest
        {
            QueueUrl = queueUrl,
            MaxNumberOfMessages = 1,
        });

        Assert.Single(received.Messages);
    }
}
```

## DynamoDB example

```csharp
using Amazon.DynamoDBv2;
using Amazon.DynamoDBv2.Model;
using Floci.Testcontainers.Aws;
using Xunit;

public sealed class DynamoDbTests : IAsyncLifetime
{
    private readonly FlociContainer _floci = new FlociBuilder("floci/floci:latest").Build();

    public Task InitializeAsync() => _floci.StartAsync();

    public Task DisposeAsync() => _floci.DisposeAsync().AsTask();

    [Fact]
    public async Task PutsAndGetsItem()
    {
        using var dynamo = new AmazonDynamoDBClient(
            _floci.AccessKey,
            _floci.SecretKey,
            new AmazonDynamoDBConfig
            {
                ServiceURL = _floci.GetEndpoint(),
                AuthenticationRegion = _floci.Region,
            });

        await dynamo.CreateTableAsync(new CreateTableRequest
        {
            TableName = "Orders",
            AttributeDefinitions = [new AttributeDefinition("id", ScalarAttributeType.S)],
            KeySchema = [new KeySchemaElement("id", KeyType.HASH)],
            BillingMode = BillingMode.PAY_PER_REQUEST,
        });

        await dynamo.PutItemAsync(new PutItemRequest
        {
            TableName = "Orders",
            Item = new()
            {
                ["id"] = new AttributeValue { S = "order-1" },
                ["status"] = new AttributeValue { S = "placed" },
            },
        });

        var response = await dynamo.GetItemAsync(new GetItemRequest
        {
            TableName = "Orders",
            Key = new() { ["id"] = new AttributeValue { S = "order-1" } },
        });

        Assert.Equal("placed", response.Item["status"].S);
    }
}
```

## Configuring services

Each service has a `record` config with `init` properties. Pass it to the matching `With…` method on the builder; set its typed properties to configure the service.

```csharp
var floci = new FlociBuilder("floci/floci:latest")
    .WithRegion("eu-west-2")
    .WithAccountId("123456789012")
    .WithSqs(new SqsConfig { VisibilityTimeout = 60, MaxMessageSize = 131072 })
    .WithS3(new S3Config { Enabled = true })
    .Build();
```

Configs map onto Floci's `FLOCI_SERVICES_<SERVICE>_<SETTING>` environment variables. `ENABLED` is always sent; the rest only when the service is enabled.

## Container-based services

RDS, Lambda, ElastiCache, ECS, EC2 and ECR make Floci spawn real sibling containers through the Docker daemon. Their configs opt into mounting the Docker socket and into publishing ports 1:1, because Floci returns `endpoint=localhost:<port>` literally.

```csharp
var floci = new FlociBuilder("floci/floci:latest")
    .WithRds(new RdsConfig { Enabled = true, ProxyBasePort = 7010 })
    .Build();
```

A few things to know:

- Sibling containers are managed by Floci, not by Ryuk. They are named after the resource, so delete the resource in teardown (`DeleteDBInstanceAsync`, `DeleteFunctionAsync`, `DeleteReplicationGroupAsync`) or the container is left behind.
- **On macOS, avoid the default RDS `ProxyBasePort` of 7000**: AirPlay Receiver listens on `*:7000`. Use 7010, as above.
- Connect to `127.0.0.1` rather than `localhost` so the client does not resolve to IPv6, and disable SSL (`SSL Mode=Disable`): Floci's RDS proxy does not negotiate TLS.
- The first Lambda invocation may pull its runtime image. Give the client a timeout that allows for image downloads and startup.

## Running the tests

Integration tests need a running Docker daemon.

```bash
dotnet build          # must stay warning-free
dotnet test           # requires Docker
```

Under [Colima](https://github.com/abiosoft/colima) on macOS, the host socket path cannot be bind-mounted into a container, which breaks Ryuk. Point Testcontainers at the in-VM path instead, with no code change required:

```bash
export DOCKER_HOST="unix:///Users/<you>/.colima/default/docker.sock"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE="/var/run/docker.sock"
```

Container-backed tests can flake when many Floci containers start at once, so the suite disables xUnit's test parallelization.

## Typed configuration across clouds

!!! note "Upcoming module release"

    The expanded service configurations below target the next module release. Check the package's release notes before using a new config class or property with an older installed package.

Each cloud package provides its own builder and config records. Set `Enabled = false` on a service config to disable it. Use `WithEnvironment` after a typed config for an explicit environment override.

```csharp
using Floci.Testcontainers.Az;
using Floci.Testcontainers.Gcp;
using Floci.Testcontainers.Oci;

await using var azure = new FlociAzBuilder("floci/floci-az:latest")
    .WithArm(new ArmConfig { Enabled = true })
    .WithAuthorization(new AuthorizationConfig { Enabled = true })
    .WithDeployments(new DeploymentsConfig { Enabled = true })
    .WithManagementGroups(new ManagementGroupsConfig { Enabled = false })
    .WithResourceGraph(new ResourceGraphConfig { Enabled = true })
    .WithFunctions(new FunctionsConfig
    {
        Mocked = true,
        ContainerIdleTimeoutSeconds = 45,
    })
    .WithEnvironment("FLOCI_AZ_SERVICES_FUNCTIONS_CONTAINER_IDLE_TIMEOUT_SECONDS", "60")
    .Build();

await using var google = new FlociGcpBuilder("floci/floci-gcp:latest")
    .WithCloudBilling(new CloudBillingConfig { Enabled = true })
    .Build();

await using var oracle = new FlociOciBuilder("floci/floci-oci:latest")
    .WithOrganizations(new OciOrganizationsConfig { Enabled = false })
    .WithPsql(new PsqlConfig
    {
        Mock = true,
        BasePort = 18432,
        PortsCount = 3,
        ReadyTimeoutSeconds = 90,
    })
    .Build();
```

Call `StartAsync()` on the container your test uses. `await using` disposes it after the test. The OCI organization config is named `OciOrganizationsConfig`; AWS has a separate `OrganizationsConfig`.

`PsqlConfig.Mock = true` keeps database operations in mock mode. With `Mock = false`, provisioning a DB system starts a PostgreSQL sibling container and requires Docker access. Delete the DB system through the OCI SDK during teardown; use the endpoint and CA certificate returned by its connection details for a TLS connection.

The [Azure](https://github.com/floci-io/testcontainers-floci-dotnet/tree/main/src/Floci.Testcontainers.Az), [GCP](https://github.com/floci-io/testcontainers-floci-dotnet/tree/main/src/Floci.Testcontainers.Gcp) and [OCI](https://github.com/floci-io/testcontainers-floci-dotnet/tree/main/src/Floci.Testcontainers.Oci) source directories contain the config records and their defaults. See the module's [configuration guide](https://github.com/floci-io/testcontainers-floci-dotnet#service-configuration) for shared settings.

## Source and changelog

[github.com/floci-io/testcontainers-floci-dotnet](https://github.com/floci-io/testcontainers-floci-dotnet)
