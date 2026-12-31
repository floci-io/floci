"""Exercise hosted configuration labels through the AppConfig SDK."""

from contextlib import closing

import boto3
import pytest


@pytest.fixture
def hosted_profile(aws_config, client_config, unique_name):
    with closing(boto3.client("appconfig", config=client_config, **aws_config)) as client:
        app = client.create_application(Name=unique_name)["Id"]
        try:
            profile = client.create_configuration_profile(
                ApplicationId=app, Name="config", LocationUri="hosted", Type="AWS.Freeform",
            )["Id"]
            try:
                yield client, {"ApplicationId": app, "ConfigurationProfileId": profile}
            finally:
                delete_profile(client, {"ApplicationId": app, "ConfigurationProfileId": profile})
        finally:
            client.delete_application(ApplicationId=app)


def delete_profile(client, profile):
    """Deletes the profile after its versions, since AppConfig keeps a profile that still has one."""
    for page in client.get_paginator("list_hosted_configuration_versions").paginate(**profile):
        for version in page["Items"]:
            client.delete_hosted_configuration_version(**profile, VersionNumber=version["VersionNumber"])
    client.delete_configuration_profile(**profile)


def create_version(client, profile, **options):
    response = client.create_hosted_configuration_version(
        **profile, Content=b"settings", ContentType="text/plain", **options,
    )
    with response["Content"] as content:
        assert content.read() == b"settings"
    return response


def test_label_headers_and_profile_uniqueness(hosted_profile):
    client, profile = hosted_profile
    label = "release 2.0+test"
    version = create_version(client, profile, VersionLabel=label)
    assert version["VersionLabel"] == label
    fetched = client.get_hosted_configuration_version(**profile, VersionNumber=version["VersionNumber"])
    with fetched["Content"] as content:
        assert content.read() == b"settings"
        assert fetched["VersionLabel"] == label

    for invalid in (label, "123", "v*1", "v" * 65):
        with pytest.raises(client.exceptions.BadRequestException):
            create_version(client, profile, VersionLabel=invalid)
    unlabeled = create_version(client, profile, LatestVersionNumber=version["VersionNumber"])
    assert "VersionLabel" not in unlabeled
    other = client.create_configuration_profile(
        ApplicationId=profile["ApplicationId"], Name="other", LocationUri="hosted", Type="AWS.Freeform",
    )["Id"]
    other_profile = {**profile, "ConfigurationProfileId": other}
    try:
        assert create_version(client, other_profile, VersionLabel=label)["VersionLabel"] == label
    finally:
        delete_profile(client, other_profile)


def test_retry_with_stale_latest_version_and_same_label(hosted_profile):
    client, profile = hosted_profile
    first = create_version(client, profile)
    options = {"LatestVersionNumber": first["VersionNumber"], "VersionLabel": "release-v2"}
    second = create_version(client, profile, **options)
    with pytest.raises(client.exceptions.ConflictException) as stale:
        create_version(client, profile, **options)
    assert stale.value.response["ResponseMetadata"]["HTTPStatusCode"] == 409
    with pytest.raises(client.exceptions.BadRequestException):
        create_version(client, profile, VersionLabel="release-v2", LatestVersionNumber=second["VersionNumber"])


def test_list_filters_labels_before_pagination(hosted_profile):
    client, profile = hosted_profile
    for label in ("build:10", None, "build:11", "preview"):
        create_version(client, profile, **({"VersionLabel": label} if label is not None else {}))

    def labels(**options):
        pages = client.get_paginator("list_hosted_configuration_versions").paginate(
            **profile, PaginationConfig={"PageSize": 1}, **options,
        )
        return [item.get("VersionLabel") for page in pages for item in page["Items"]]

    assert labels() == ["build:10", None, "build:11", "preview"]
    assert labels(VersionLabel="build:1") == []
    assert labels(VersionLabel="build:10") == ["build:10"]
    assert labels(VersionLabel="build:1*") == ["build:10", "build:11"]
    assert labels(VersionLabel="*") == ["build:10", "build:11", "preview"]
    token = client.list_hosted_configuration_versions(**profile, VersionLabel="build*", MaxResults=1)["NextToken"]
    for changed in ({}, {"VersionLabel": "build:*"}):
        with pytest.raises(client.exceptions.BadRequestException):
            client.list_hosted_configuration_versions(**profile, **changed, NextToken=token)


@pytest.mark.parametrize("selector", ["+1", "2"])
def test_deploy_labeled_version(hosted_profile, aws_config, client_config, selector):
    client, profile = hosted_profile
    create_version(client, profile)
    label = "+1"
    version = client.create_hosted_configuration_version(
        **profile, Content=b"second", ContentType="text/plain", VersionLabel=label,
    )
    with version["Content"] as content:
        assert content.read() == b"second"
    app = profile["ApplicationId"]
    environment = client.create_environment(ApplicationId=app, Name="local")["Id"]
    scope = {"ApplicationId": app, "EnvironmentId": environment}
    try:
        request = {**profile, "EnvironmentId": environment, "DeploymentStrategyId": "AppConfig.AllAtOnce"}
        started = client.start_deployment(**request, ConfigurationVersion=selector)
        deployment = client.get_deployment(**scope, DeploymentNumber=started["DeploymentNumber"])
        summaries = client.list_deployments(**scope)["Items"]
        assert len(summaries) == 1
        for item in (started, deployment, summaries[0]):
            assert item["ConfigurationVersion"] == "2"
            assert item["VersionLabel"] == label

        with closing(boto3.client("appconfigdata", config=client_config, **aws_config)) as data:
            token = data.start_configuration_session(
                ApplicationIdentifier=app, EnvironmentIdentifier=environment,
                ConfigurationProfileIdentifier=profile["ConfigurationProfileId"],
            )["InitialConfigurationToken"]
            latest = data.get_latest_configuration(ConfigurationToken=token)
            with latest["Configuration"] as content:
                assert content.read() == b"second"
                assert latest["VersionLabel"] == label

        legacy = client.get_configuration(
            Application=app, Environment=environment, Configuration=profile["ConfigurationProfileId"], ClientId="reader",
        )
        with legacy["Content"] as content:
            assert content.read() == b"second"
            assert legacy["ConfigurationVersion"] == "2"

        with pytest.raises(client.exceptions.ResourceNotFoundException):
            client.start_deployment(**request, ConfigurationVersion="missing-label")
        assert len(client.list_deployments(**scope)["Items"]) == 1
    finally:
        client.delete_environment(**scope)


def test_deleted_deployed_version_cannot_be_replaced(hosted_profile, aws_config, client_config):
    client, profile = hosted_profile
    original = create_version(client, profile, VersionLabel="original")
    app = profile["ApplicationId"]
    env = client.create_environment(ApplicationId=app, Name="local")["Id"]
    scope = {"ApplicationId": app, "EnvironmentId": env}
    try:
        deployment = client.start_deployment(
            **profile, EnvironmentId=env, DeploymentStrategyId="AppConfig.AllAtOnce", ConfigurationVersion="original",
        )
        client.delete_hosted_configuration_version(**profile, VersionNumber=original["VersionNumber"])
        replacement = create_version(client, profile, VersionLabel="replacement")
        assert replacement["VersionNumber"] > original["VersionNumber"]
        assert client.get_deployment(**scope, DeploymentNumber=deployment["DeploymentNumber"])["VersionLabel"] == "original"
        with pytest.raises(client.exceptions.ResourceNotFoundException):
            client.get_configuration(Application=app, Environment=env, Configuration=profile["ConfigurationProfileId"],
                                     ClientId="reader")
        with closing(boto3.client("appconfigdata", config=client_config, **aws_config)) as data:
            token = data.start_configuration_session(
                ApplicationIdentifier=app, EnvironmentIdentifier=env, ConfigurationProfileIdentifier=profile["ConfigurationProfileId"],
            )["InitialConfigurationToken"]
            response = data.get_latest_configuration(ConfigurationToken=token)
            with response["Configuration"] as content:
                assert content.read() == b""
                assert not response.get("VersionLabel")
    finally:
        client.delete_environment(**scope)
