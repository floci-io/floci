# Testcontainers — Node.js / TypeScript

The `@floci/testcontainers` package integrates Floci with [Testcontainers for Node.js](https://node.testcontainers.org/). It works with any test runner that supports `async`/`await` — Jest, Vitest, Mocha, and others.

## Installation

```sh
npm install --save-dev @floci/testcontainers
```

```sh
# yarn
yarn add --dev @floci/testcontainers

# pnpm
pnpm add -D @floci/testcontainers
```

## Basic usage — Jest

```typescript
import { FlociContainer, StartedFlociContainer } from "@floci/testcontainers";
import { S3Client, CreateBucketCommand, ListBucketsCommand } from "@aws-sdk/client-s3";

describe("S3", () => {
    let floci: StartedFlociContainer;

    beforeAll(async () => {
        floci = await new FlociContainer().start();
    });

    afterAll(async () => {
        await floci.stop();
    });

    it("should create and list a bucket", async () => {
        const s3 = new S3Client({
            endpoint: floci.getEndpoint(),
            region: floci.getRegion(),
            credentials: {
                accessKeyId: floci.getAccessKey(),
                secretAccessKey: floci.getSecretKey(),
            },
            forcePathStyle: true,
        });

        await s3.send(new CreateBucketCommand({ Bucket: "my-bucket" }));

        const { Buckets } = await s3.send(new ListBucketsCommand({}));
        expect(Buckets?.some(b => b.Name === "my-bucket")).toBe(true);
    });
});
```

## SQS example

```typescript
import { FlociContainer, StartedFlociContainer } from "@floci/testcontainers";
import {
    SQSClient,
    CreateQueueCommand,
    SendMessageCommand,
    ReceiveMessageCommand,
} from "@aws-sdk/client-sqs";

describe("SQS", () => {
    let floci: StartedFlociContainer;
    let sqs: SQSClient;

    beforeAll(async () => {
        floci = await new FlociContainer().start();
        sqs = new SQSClient({
            endpoint: floci.getEndpoint(),
            region: floci.getRegion(),
            credentials: {
                accessKeyId: floci.getAccessKey(),
                secretAccessKey: floci.getSecretKey(),
            },
        });
    });

    afterAll(async () => {
        await floci.stop();
    });

    it("should send and receive a message", async () => {
        const { QueueUrl } = await sqs.send(
            new CreateQueueCommand({ QueueName: "orders" })
        );

        await sqs.send(
            new SendMessageCommand({
                QueueUrl,
                MessageBody: JSON.stringify({ event: "order.placed" }),
            })
        );

        const { Messages } = await sqs.send(
            new ReceiveMessageCommand({ QueueUrl, MaxNumberOfMessages: 1 })
        );

        expect(Messages).toHaveLength(1);
        expect(JSON.parse(Messages![0].Body!).event).toBe("order.placed");
    });
});
```

## DynamoDB example

```typescript
import { FlociContainer, StartedFlociContainer } from "@floci/testcontainers";
import {
    DynamoDBClient,
    CreateTableCommand,
    PutItemCommand,
    GetItemCommand,
} from "@aws-sdk/client-dynamodb";

describe("DynamoDB", () => {
    let floci: StartedFlociContainer;
    let dynamo: DynamoDBClient;

    beforeAll(async () => {
        floci = await new FlociContainer().start();
        dynamo = new DynamoDBClient({
            endpoint: floci.getEndpoint(),
            region: floci.getRegion(),
            credentials: {
                accessKeyId: floci.getAccessKey(),
                secretAccessKey: floci.getSecretKey(),
            },
        });
    });

    afterAll(async () => {
        await floci.stop();
    });

    it("should put and get an item", async () => {
        await dynamo.send(
            new CreateTableCommand({
                TableName: "Orders",
                AttributeDefinitions: [{ AttributeName: "id", AttributeType: "S" }],
                KeySchema: [{ AttributeName: "id", KeyType: "HASH" }],
                BillingMode: "PAY_PER_REQUEST",
            })
        );

        await dynamo.send(
            new PutItemCommand({
                TableName: "Orders",
                Item: {
                    id: { S: "order-1" },
                    status: { S: "placed" },
                },
            })
        );

        const { Item } = await dynamo.send(
            new GetItemCommand({
                TableName: "Orders",
                Key: { id: { S: "order-1" } },
            })
        );

        expect(Item?.status?.S).toBe("placed");
    });
});
```

## Vitest

The same pattern works with Vitest — replace `describe`/`it`/`expect` with their Vitest equivalents (the API is identical):

```typescript
import { describe, it, expect, beforeAll, afterAll } from "vitest";
import { FlociContainer, StartedFlociContainer } from "@floci/testcontainers";
import { S3Client, CreateBucketCommand, ListBucketsCommand } from "@aws-sdk/client-s3";

describe("S3", () => {
    let floci: StartedFlociContainer;

    beforeAll(async () => {
        floci = await new FlociContainer().start();
    });

    afterAll(async () => {
        await floci.stop();
    });

    it("should create a bucket", async () => {
        const s3 = new S3Client({
            endpoint: floci.getEndpoint(),
            region: floci.getRegion(),
            credentials: {
                accessKeyId: floci.getAccessKey(),
                secretAccessKey: floci.getSecretKey(),
            },
            forcePathStyle: true,
        });

        await s3.send(new CreateBucketCommand({ Bucket: "vitest-bucket" }));

        const { Buckets } = await s3.send(new ListBucketsCommand({}));
        expect(Buckets?.some(b => b.Name === "vitest-bucket")).toBe(true);
    });
});
```

## Reusing the container across test files

Start the container once in a global setup file and expose the endpoint via an environment variable or a shared module so individual test files don't each start their own container.

=== "Jest — globalSetup"

    ```typescript
    // jest.global-setup.ts
    import { FlociContainer, StartedFlociContainer } from "@floci/testcontainers";

    let floci: StartedFlociContainer;

    export async function setup() {
        floci = await new FlociContainer().start();
        process.env.FLOCI_ENDPOINT = floci.getEndpoint();
    }

    export async function teardown() {
        await floci?.stop();
    }
    ```

    ```json
    // jest.config.json
    {
      "globalSetup": "./jest.global-setup.ts"
    }
    ```

=== "Vitest — globalSetup"

    ```typescript
    // vitest.global-setup.ts
    import { FlociContainer, StartedFlociContainer } from "@floci/testcontainers";

    let floci: StartedFlociContainer;

    export async function setup() {
        floci = await new FlociContainer().start();
        process.env.FLOCI_ENDPOINT = floci.getEndpoint();
    }

    export async function teardown() {
        await floci?.stop();
    }
    ```

    ```typescript
    // vitest.config.ts
    import { defineConfig } from "vitest/config";

    export default defineConfig({
        test: {
            globalSetup: "./vitest.global-setup.ts",
        },
    });
    ```

## Typed configuration across clouds

!!! note "Upcoming module release"

    The expanded service configurations below target the next module release. Check the package's release notes before using a new config class or property with an older installed package.

Cloud-specific configs are exported through the `az`, `gcp` and `oci` namespaces. `disableAllServices()` disables the registered configs; enable the ones your test needs with their typed setters. Existing positional constructor arguments retain their meaning, with additional settings appended.

```typescript
import {
    FlociAzContainer, FlociGcpContainer, FlociOciContainer,
    az, gcp, oci,
} from "@floci/testcontainers";

const azure = new FlociAzContainer()
    .disableAllServices()
    .withArmConfig(new az.ArmConfig())
    .withAuthorizationConfig(new az.AuthorizationConfig())
    .withDeploymentsConfig(new az.DeploymentsConfig())
    .withManagementGroupsConfig(new az.ManagementGroupsConfig(false))
    .withResourceGraphConfig(new az.ResourceGraphConfig())
    .withFunctionsConfig(new az.FunctionsConfig(true, true, undefined, false, 45))
    .withEnv("FLOCI_AZ_SERVICES_FUNCTIONS_CONTAINER_IDLE_TIMEOUT_SECONDS", "60");

const google = new FlociGcpContainer()
    .disableAllServices()
    .withCloudBillingConfig(new gcp.CloudBillingConfig());

const oracle = new FlociOciContainer()
    .disableAllServices()
    .withPsqlConfig(new oci.PsqlConfig(true, true, undefined, 18432, 3, 90));
```

Call `start()` on the builder your test uses, then call `stop()` on the returned started container in teardown. A config's first argument controls `enabled`. For OCI PSQL the second controls `mock`; the example enables mock mode and customizes the sibling port range and startup timeout. Use `mock = false` when the test provisions a real PostgreSQL DB system, and delete that resource through the OCI SDK before stopping the emulator. Trust the CA returned in its connection details when connecting with TLS.

Typed configs emit the emulator's accepted environment names. Apply `withEnv` after the final typed setter to supply the setting your test needs. Container-backed services select the Docker socket from the final configuration. Their child port ranges belong to those child containers.

See the [Azure](https://github.com/floci-io/testcontainers-floci-node/tree/main/src/az/config), [GCP](https://github.com/floci-io/testcontainers-floci-node/tree/main/src/gcp/config) and [OCI](https://github.com/floci-io/testcontainers-floci-node/tree/main/src/oci/config) configs for fields and defaults, and the [module guide](https://github.com/floci-io/testcontainers-floci-node#service-configuration) for shared settings.

## Source and changelog

[github.com/floci-io/testcontainers-floci-node](https://github.com/floci-io/testcontainers-floci-node)
