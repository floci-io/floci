#!/usr/bin/env python3
"""Tests for fetch_ecs_conditions.py, on pages in the Service Authorization Reference's and the developer guide's
markup."""
from __future__ import annotations

import pytest

import fetch_ecs_conditions as f

NAMESPACE_ARN = "arn:${Partition}:servicediscovery:${Region}:${Account}:namespace/${NamespaceId}"
NAMESPACE_ROW = ("Filters access by the ARN of AWS Cloud Map namespace which is defined in the Service Connect "
                 "Configuration")


def row(first: str, second: str) -> str:
    return f'<tr><td><a id="key-{first}">{first}</a></td><td><p>{second}</p></td><td>ARN</td></tr>'


def page(prefix: str, keys: str = "", types: str = "") -> str:
    return (f'<p>(service prefix: <code class="code">{prefix}</code>)</p>'
            f"<table><tr><th>Resource types</th><th>ARN</th></tr>{types}</table>"
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{keys}</table>")


TAGS_ROW = "Filters access by the enableECSManagedTags configuration of your Amazon ECS task or Amazon ECS service"
KEYS = (row("ecs:cluster", "Filters access by the ARN of an Amazon ECS cluster")
        + row("ecs:namespace", NAMESPACE_ROW)
        + row("ecs:enable-ecs-managed-tags", TAGS_ROW)
        + row("ecs:task-cpu", "Filters access by the task cpu, as an integer with 1024 = 1 vCPU, provided in the "
                              "request"))
TYPES = (row("namespace", NAMESPACE_ARN)
         + row("service", "arn:${Partition}:servicediscovery:${Region}:${Account}:service/${ServiceId}"))
INDEX = ('<a href="./list_amazonelasticcontainerservice.html">Amazon Elastic Container Service (ecs)</a>'
         '<a href="./list_servicediscovery.html">AWS Cloud Map (servicediscovery)</a>'
         '<a href="./list_awscloudmapdiscovery.html">AWS Cloud (cloud)</a>')


def policy(key: str, value: str, *actions: str) -> str:
    listed = ", ".join(f'"ecs:{action}"' for action in actions)
    return (f'<pre class="programlisting"><code class="json "><span>{{</span> "Statement": [ <span>{{</span> '
            f'"Effect": "Allow", "Action": [ {listed} ], "Resource": "*", "Condition": <span>{{</span> '
            f'"StringEquals": <span>{{</span> "{key}": "<code class="replaceable">{value}</code>" }} }} }} ] }}'
            f"</code></pre>")


FLAG = ('<p>You can turn on the ECS Exec feature for your services and standalone tasks by specifying the '
        '<code class="code">--enable-execute-command</code> flag when using one of the following AWS CLI commands: '
        '<a href="create-service.html"><code class="code">create-service</code></a>, '
        '<a href="update-service.html"><code class="code">update-service</code></a>, '
        '<a href="start-task.html"><code class="code">start-task</code></a>, or '
        '<a href="run-task.html"><code class="code">run-task</code></a>.</p>')
EXEC = ('<pre><code>"family": "ecs-exec-task" }</code></pre><h3>Turning on ECS Exec for your tasks and services</h3>'
        + FLAG + "<p>With the following IAM policy, users can only launch tasks when ECS Exec is turned off.</p>"
        + policy("ecs:enable-execute-command", "false", "RunTask", "StartTask", "CreateService", "UpdateService")
        + policy("ecs:container-name", "production-app", "ExecuteCommand"))
MEMBER = ('<p>When creating or updating a cluster, you have the option to use the condition key '
          '<code class="code">fargateEphemeralStorageKmsKeyId</code>. This condition key allows customers to have more '
          'granular control of the IAM policies.</p>')
STORAGE = (MEMBER + policy("ecs:fargate-ephemeral-storage-kms-key", "a1b2", "CreateCluster", "UpdateCluster")
           + policy("ecs:fargate-ephemeral-storage-kms-key", "true", "CreateCluster", "UpdateCluster"))


def pages(ecs: str | None = None, index: str = INDEX, cloud_map: str | None = None, exec_page: str = EXEC,
          storage: str = STORAGE):
    return {f.PAGE: page("ecs", KEYS) if ecs is None else ecs, f.INDEX: index,
            f.SERVICE_PAGES[0]: page("servicediscovery", types=TYPES) if cloud_map is None else cloud_map,
            f.EXEC: exec_page, f.STORAGE: storage}.__getitem__


def test_a_key_given_as_the_arn_of_another_services_resource_is_read_as_that_services_type():
    # The longest service name the row starts with is its service ("AWS Cloud Map", not "AWS Cloud"), and ECS's own
    # cluster names no other service.
    assert [entry for entry in f.build(pages())["keys"] if "namespace" in entry] == [
        {"key": "ecs:namespace", "service": "AWS Cloud Map", "namespace": "servicediscovery", "type": "namespace",
         "arn": NAMESPACE_ARN, "row": NAMESPACE_ROW}]


def test_the_keys_whose_members_a_row_or_the_guide_names_are_read_from_them():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    # A row naming a member as botocore spells it; a unit ("1 vCPU") names none.
    assert keys["ecs:enable-ecs-managed-tags"] == {
        "key": "ecs:enable-ecs-managed-tags", "member": "enableECSManagedTags", "row": TAGS_ROW}
    assert "ecs:task-cpu" not in keys
    # The member the page on Fargate ephemeral storage names as the condition key, on the actions of its policies.
    assert keys["ecs:fargate-ephemeral-storage-kms-key"] == {
        "key": "ecs:fargate-ephemeral-storage-kms-key", "member": "fargateEphemeralStorageKmsKeyId",
        "operations": ["CreateCluster", "UpdateCluster"],
        "sentence": "When creating or updating a cluster, you have the option to use the condition key "
                    "fargateEphemeralStorageKmsKeyId.", "page": f.STORAGE}
    # The flag ECS Exec is turned on with, spelled as the key, on the actions of the commands taking it, which its
    # policy names; the page's policy of another key is not the flag's.
    assert keys["ecs:enable-execute-command"] == {
        "key": "ecs:enable-execute-command", "flag": "enable-execute-command",
        "operations": ["CreateService", "RunTask", "StartTask", "UpdateService"],
        "commands": ["create-service", "run-task", "start-task", "update-service"],
        "sentence": "You can turn on the ECS Exec feature for your services and standalone tasks by specifying the "
                    "--enable-execute-command flag when using one of the following AWS CLI commands: create-service, "
                    "update-service, start-task, or run-task.", "page": f.EXEC}


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="lists no services"):
        f.build(pages(index=""))
    with pytest.raises(ValueError, match="gives itself no prefix"):
        f.build(pages(ecs=KEYS))
    with pytest.raises(ValueError, match="not servicediscovery"):
        f.build(pages(cloud_map=page("cloudmap", types=TYPES)))
    with pytest.raises(ValueError, match="starts with none of the resource types"):
        f.build(pages(cloud_map=page("servicediscovery", types=TYPES.replace(">namespace<", ">ns<"))))
    with pytest.raises(ValueError, match="gives no key as the ARN of another service's resource"):
        f.build(pages(ecs=page("ecs", KEYS.replace("AWS Cloud Map", "Amazon Route 53"))))
    # A service whose page the script does not read.
    with pytest.raises(ValueError, match="add it to SERVICE_PAGES"):
        f.build(pages(index=INDEX.replace("list_servicediscovery.html", "list_cloudmap.html")))
    # A row naming two members.
    with pytest.raises(ValueError, match="not one member"):
        f.build(pages(ecs=page("ecs", KEYS.replace("configuration of", "and propagateTags configurations of"))))
    # The guide's pages: no member named as the condition key, a second key in the policies, a policy of other
    # actions, no flag, or no policy of the key spelled as the flag.
    with pytest.raises(ValueError, match="not one each"):
        f.build(pages(storage=STORAGE.replace("use the condition key", "use the key")))
    with pytest.raises(ValueError, match="not one each"):
        f.build(pages(storage=STORAGE + policy("ecs:cluster", "a", "CreateCluster")))
    with pytest.raises(ValueError, match="not of ECS actions"):
        f.build(pages(storage=STORAGE + policy("ecs:fargate-ephemeral-storage-kms-key", "a", "CreateCluster")
                      .replace('"ecs:CreateCluster"', '"kms:CreateKey"')))
    with pytest.raises(ValueError, match="names 0 AWS CLI flags"):
        f.build(pages(exec_page=EXEC.replace("by specifying", "by giving")))
    with pytest.raises(ValueError, match="no policy of ecs:enable-execute-command"):
        f.build(pages(exec_page=EXEC.replace('"ecs:enable-execute-command"', '"ecs:enable-exec"')))
    with pytest.raises(ValueError, match="not of the commands"):
        f.build(pages(exec_page=EXEC.replace('"ecs:UpdateService"', '"ecs:DeleteService"')))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    cloud_map = page("servicediscovery", types=TYPES)
    assert not f.stale(vendored, page("ecs", KEYS), INDEX, cloud_map, EXEC, STORAGE)
    assert f.stale(vendored, page("ecs", KEYS.replace("which is defined", "defined")), INDEX, cloud_map, EXEC, STORAGE)
    assert f.stale(vendored, page("ecs", KEYS), INDEX, cloud_map, EXEC,
                   STORAGE.replace("creating or updating", "creating"))
