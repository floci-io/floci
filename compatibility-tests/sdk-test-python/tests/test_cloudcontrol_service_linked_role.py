"""Cloud Control returns the IAM role name in both service-linked role models."""

import json

import boto3


def test_service_linked_role_models(aws_config, client_config, iam_client, unique_name):
    type_name = "AWS::IAM::ServiceLinkedRole"
    desired = {
        "AWSServiceName": "autoscaling.amazonaws.com",
        "CustomSuffix": unique_name,
        "Description": "Scaling test",
    }
    cloudcontrol = boto3.client("cloudcontrol", config=client_config, **aws_config)
    event = cloudcontrol.create_resource(TypeName=type_name, DesiredState=json.dumps(desired))["ProgressEvent"]
    token = event["RequestToken"]
    cloudcontrol.get_waiter("resource_request_success").wait(
        RequestToken=token, WaiterConfig={"Delay": 1, "MaxAttempts": 30}
    )
    created = cloudcontrol.get_resource_request_status(RequestToken=token)["ProgressEvent"]
    name = created["Identifier"]
    try:
        role = iam_client.get_role(RoleName=name)["Role"]
        read = cloudcontrol.get_resource(TypeName=type_name, Identifier=name)["ResourceDescription"]
        assert read["Identifier"] == name
        expected = {"RoleName": role["RoleName"], "Description": desired["Description"]}
        assert json.loads(created["ResourceModel"]) == expected
        assert json.loads(read["Properties"]) == expected
    finally:
        cloudcontrol.delete_resource(TypeName=type_name, Identifier=name)
