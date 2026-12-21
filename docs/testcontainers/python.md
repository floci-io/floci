# Testcontainers — Python

The `testcontainers-floci` package integrates Floci with [Testcontainers for Python](https://testcontainers-python.readthedocs.io/). It works as a context manager and integrates naturally with pytest fixtures.

## Installation

```sh
pip install testcontainers-floci
```

```sh
# poetry
poetry add --group dev testcontainers-floci

# uv
uv add --dev testcontainers-floci
```

## Basic usage — context manager

```python
import boto3
from floci import FlociContainer


def test_s3_create_bucket():
    with FlociContainer() as floci:
        s3 = boto3.client(
            "s3",
            endpoint_url=floci.get_endpoint(),
            region_name=floci.get_region(),
            aws_access_key_id=floci.get_access_key(),
            aws_secret_access_key=floci.get_secret_key(),
        )

        s3.create_bucket(Bucket="my-bucket")

        buckets = [b["Name"] for b in s3.list_buckets()["Buckets"]]
        assert "my-bucket" in buckets
```

## Pytest fixture

Use a session-scoped fixture so the container starts once and is shared across all tests in the suite.

```python
import pytest
import boto3
from floci import FlociContainer


@pytest.fixture(scope="session")
def floci():
    with FlociContainer() as container:
        yield container


@pytest.fixture(scope="session")
def s3_client(floci):
    return boto3.client(
        "s3",
        endpoint_url=floci.get_endpoint(),
        region_name=floci.get_region(),
        aws_access_key_id=floci.get_access_key(),
        aws_secret_access_key=floci.get_secret_key(),
    )


def test_create_bucket(s3_client):
    s3_client.create_bucket(Bucket="my-bucket")
    buckets = [b["Name"] for b in s3_client.list_buckets()["Buckets"]]
    assert "my-bucket" in buckets


def test_upload_object(s3_client):
    s3_client.create_bucket(Bucket="uploads")
    s3_client.put_object(Bucket="uploads", Key="hello.txt", Body=b"hello floci")
    body = s3_client.get_object(Bucket="uploads", Key="hello.txt")["Body"].read()
    assert body == b"hello floci"
```

## SQS example

```python
import pytest
import boto3
import json
from floci import FlociContainer


@pytest.fixture(scope="session")
def floci():
    with FlociContainer() as container:
        yield container


@pytest.fixture(scope="session")
def sqs_client(floci):
    return boto3.client(
        "sqs",
        endpoint_url=floci.get_endpoint(),
        region_name=floci.get_region(),
        aws_access_key_id=floci.get_access_key(),
        aws_secret_access_key=floci.get_secret_key(),
    )


def test_send_and_receive_message(sqs_client):
    queue_url = sqs_client.create_queue(QueueName="orders")["QueueUrl"]

    sqs_client.send_message(
        QueueUrl=queue_url,
        MessageBody=json.dumps({"event": "order.placed"}),
    )

    response = sqs_client.receive_message(QueueUrl=queue_url, MaxNumberOfMessages=1)
    messages = response.get("Messages", [])

    assert len(messages) == 1
    assert json.loads(messages[0]["Body"])["event"] == "order.placed"
```

## DynamoDB example

```python
import pytest
import boto3
from floci import FlociContainer


@pytest.fixture(scope="session")
def floci():
    with FlociContainer() as container:
        yield container


@pytest.fixture(scope="session")
def dynamo_client(floci):
    return boto3.client(
        "dynamodb",
        endpoint_url=floci.get_endpoint(),
        region_name=floci.get_region(),
        aws_access_key_id=floci.get_access_key(),
        aws_secret_access_key=floci.get_secret_key(),
    )


def test_put_and_get_item(dynamo_client):
    dynamo_client.create_table(
        TableName="Orders",
        AttributeDefinitions=[{"AttributeName": "id", "AttributeType": "S"}],
        KeySchema=[{"AttributeName": "id", "KeyType": "HASH"}],
        BillingMode="PAY_PER_REQUEST",
    )

    dynamo_client.put_item(
        TableName="Orders",
        Item={"id": {"S": "order-1"}, "status": {"S": "placed"}},
    )

    item = dynamo_client.get_item(
        TableName="Orders",
        Key={"id": {"S": "order-1"}},
    )["Item"]

    assert item["status"]["S"] == "placed"
```

## Secrets Manager example

```python
def test_create_and_get_secret(floci):
    sm = boto3.client(
        "secretsmanager",
        endpoint_url=floci.get_endpoint(),
        region_name=floci.get_region(),
        aws_access_key_id=floci.get_access_key(),
        aws_secret_access_key=floci.get_secret_key(),
    )

    sm.create_secret(Name="db/password", SecretString="supersecret")
    value = sm.get_secret_value(SecretId="db/password")["SecretString"]
    assert value == "supersecret"
```

## conftest.py pattern

Place shared fixtures in `conftest.py` so every test module picks them up automatically:

```python
# conftest.py
import pytest
import boto3
from floci import FlociContainer


@pytest.fixture(scope="session")
def floci():
    with FlociContainer() as container:
        yield container


@pytest.fixture(scope="session")
def aws_clients(floci):
    kwargs = dict(
        endpoint_url=floci.get_endpoint(),
        region_name=floci.get_region(),
        aws_access_key_id=floci.get_access_key(),
        aws_secret_access_key=floci.get_secret_key(),
    )
    return {
        "s3": boto3.client("s3", **kwargs),
        "sqs": boto3.client("sqs", **kwargs),
        "dynamodb": boto3.client("dynamodb", **kwargs),
        "secretsmanager": boto3.client("secretsmanager", **kwargs),
    }
```

```python
# test_my_service.py
def test_something(aws_clients):
    s3 = aws_clients["s3"]
    s3.create_bucket(Bucket="test")
    # ...
```

## Typed configuration across clouds

!!! note "Upcoming module release"

    The expanded service configurations below target the next module release. Check the package's release notes before using a new config class or field with an older installed version.

Each cloud exports typed config dataclasses. Use keyword arguments for the fields you want to configure; existing positional arguments retain their meaning. `disable_all_services()` disables registered configs, after which typed setters enable selected services. Apply `with_env` after the final typed setter for an explicit environment override.

```python
from floci.az import FlociAzContainer
from floci.az.config import (
    ArmConfig,
    AuthorizationConfig,
    DeploymentsConfig,
    FunctionsConfig,
    ManagementGroupsConfig,
    ResourceGraphConfig,
)
from floci.gcp import FlociGcpContainer
from floci.gcp.config import CloudBillingConfig
from floci.oci import FlociOciContainer
from floci.oci.config import PsqlConfig

azure = (
    FlociAzContainer()
    .disable_all_services()
    .with_arm_config(ArmConfig())
    .with_authorization_config(AuthorizationConfig())
    .with_deployments_config(DeploymentsConfig())
    .with_management_groups_config(ManagementGroupsConfig(enabled=False))
    .with_resource_graph_config(ResourceGraphConfig())
    .with_functions_config(
        FunctionsConfig(mocked=True, container_idle_timeout_seconds=45)
    )
    .with_env("FLOCI_AZ_SERVICES_FUNCTIONS_CONTAINER_IDLE_TIMEOUT_SECONDS", "60")
)

google = (
    FlociGcpContainer()
    .disable_all_services()
    .with_cloudbilling_config(CloudBillingConfig())
)

oracle = (
    FlociOciContainer()
    .disable_all_services()
    .with_psql_config(
        PsqlConfig(mock=True, base_port=18432, ports_count=3, ready_timeout_seconds=90)
    )
)
```

Enter the container as a context manager to start it and arrange cleanup:

```python
with oracle as running:
    endpoint = running.get_endpoint()
```

`PsqlConfig(mock=True)` selects mock mode. With `mock=False`, creating a DB system provisions a real PostgreSQL sibling container and requires Docker access. Delete it through the OCI SDK during teardown; use its returned connection endpoint and CA certificate for a verified TLS connection.

The [Azure](https://github.com/floci-io/testcontainers-floci-python/tree/main/floci/az/config), [GCP](https://github.com/floci-io/testcontainers-floci-python/tree/main/floci/gcp/config) and [OCI](https://github.com/floci-io/testcontainers-floci-python/tree/main/floci/oci/config) source directories contain config fields and defaults. See the [module configuration guide](https://github.com/floci-io/testcontainers-floci-python#service-configuration) for shared settings.

## Source and changelog

[github.com/floci-io/testcontainers-floci-python](https://github.com/floci-io/testcontainers-floci-python)
