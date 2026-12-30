"""Classic cookie stickiness policies are stored, enabled for a listener and reported."""

from contextlib import closing

import boto3
import pytest
from botocore.exceptions import ClientError


def _error_code(call):
    with pytest.raises(ClientError) as raised:
        call()
    return raised.value.response["Error"]["Code"]


def test_stickiness_policies_round_trip(aws_config, client_config, ec2_client, unique_name):
    duration, app = "my-duration-cookie-policy", "my-app-cookie-policy"
    created = False
    with closing(boto3.client("elb", config=client_config, **aws_config)) as elb:
        try:
            subnet = ec2_client.describe_subnets()["Subnets"][0]["SubnetId"]
            elb.create_load_balancer(
                LoadBalancerName=unique_name,
                Subnets=[subnet],
                Listeners=[
                    {"Protocol": "HTTP", "LoadBalancerPort": 80, "InstancePort": 8080},
                    {"Protocol": "TCP", "LoadBalancerPort": 9000, "InstancePort": 9000},
                ],
            )
            created = True

            elb.create_lb_cookie_stickiness_policy(
                LoadBalancerName=unique_name, PolicyName=duration, CookieExpirationPeriod=60
            )
            elb.create_app_cookie_stickiness_policy(
                LoadBalancerName=unique_name, PolicyName=app, CookieName="my-app-cookie"
            )
            assert _error_code(lambda: elb.create_lb_cookie_stickiness_policy(
                LoadBalancerName=unique_name, PolicyName=app
            )) == "DuplicatePolicyName"

            described = {
                policy["PolicyName"]: policy
                for policy in elb.describe_load_balancer_policies(LoadBalancerName=unique_name)[
                    "PolicyDescriptions"
                ]
            }
            assert described == {
                duration: {
                    "PolicyName": duration,
                    "PolicyTypeName": "LBCookieStickinessPolicyType",
                    "PolicyAttributeDescriptions": [
                        {"AttributeName": "CookieExpirationPeriod", "AttributeValue": "60"}
                    ],
                },
                app: {
                    "PolicyName": app,
                    "PolicyTypeName": "AppCookieStickinessPolicyType",
                    "PolicyAttributeDescriptions": [
                        {"AttributeName": "CookieName", "AttributeValue": "my-app-cookie"}
                    ],
                },
            }
            assert _error_code(lambda: elb.describe_load_balancer_policies(
                LoadBalancerName=unique_name, PolicyNames=["missing"]
            )) == "PolicyNotFound"

            elb.set_load_balancer_policies_of_listener(
                LoadBalancerName=unique_name, LoadBalancerPort=80, PolicyNames=[duration]
            )
            assert _error_code(lambda: elb.set_load_balancer_policies_of_listener(
                LoadBalancerName=unique_name, LoadBalancerPort=81, PolicyNames=[duration]
            )) == "ListenerNotFound"
            assert _error_code(lambda: elb.set_load_balancer_policies_of_listener(
                LoadBalancerName=unique_name, LoadBalancerPort=80, PolicyNames=["missing"]
            )) == "PolicyNotFound"
            assert _error_code(lambda: elb.set_load_balancer_policies_of_listener(
                LoadBalancerName=unique_name, LoadBalancerPort=9000, PolicyNames=[duration]
            )) == "InvalidConfigurationRequest"

            balancer = elb.describe_load_balancers(LoadBalancerNames=[unique_name])[
                "LoadBalancerDescriptions"
            ][0]
            enabled = {
                row["Listener"]["LoadBalancerPort"]: row["PolicyNames"]
                for row in balancer["ListenerDescriptions"]
            }
            assert enabled == {80: [duration], 9000: []}
            assert balancer["Policies"]["LBCookieStickinessPolicies"] == [
                {"PolicyName": duration, "CookieExpirationPeriod": 60}
            ]
            assert balancer["Policies"]["AppCookieStickinessPolicies"] == [
                {"PolicyName": app, "CookieName": "my-app-cookie"}
            ]

            assert _error_code(lambda: elb.delete_load_balancer_policy(
                LoadBalancerName=unique_name, PolicyName=duration
            )) == "InvalidConfigurationRequest"
            elb.set_load_balancer_policies_of_listener(
                LoadBalancerName=unique_name, LoadBalancerPort=80, PolicyNames=[]
            )
            elb.delete_load_balancer_policy(LoadBalancerName=unique_name, PolicyName=duration)
            remaining = elb.describe_load_balancer_policies(LoadBalancerName=unique_name)[
                "PolicyDescriptions"
            ]
            assert [policy["PolicyName"] for policy in remaining] == [app]
        finally:
            if created:
                elb.delete_load_balancer(LoadBalancerName=unique_name)


def test_sample_policies_are_described_without_a_load_balancer_name(aws_config, client_config):
    with closing(boto3.client("elb", config=client_config, **aws_config)) as elb:
        samples = elb.describe_load_balancer_policies()["PolicyDescriptions"]
        names = [policy["PolicyName"] for policy in samples]
        assert "ELBSample-ELBDefaultCipherPolicy" in names
        assert "ELBSample-OpenSSLDefaultCipherPolicy" in names
        assert all(
            policy["PolicyTypeName"] == "SSLNegotiationPolicyType"
            for policy in samples
            if policy["PolicyName"].startswith("ELBSample-")
        )
