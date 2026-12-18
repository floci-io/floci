#!/usr/bin/env python3
"""Tests for fetch_ecs_conditions.py, on pages in the Service Authorization Reference's markup."""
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


KEYS = (row("ecs:cluster", "Filters access by the ARN of an Amazon ECS cluster")
        + row("ecs:namespace", NAMESPACE_ROW)
        + row("ecs:task-cpu", "Filters access by the number of cpu units"))
TYPES = (row("namespace", NAMESPACE_ARN)
         + row("service", "arn:${Partition}:servicediscovery:${Region}:${Account}:service/${ServiceId}"))
INDEX = ('<a href="./list_amazonelasticcontainerservice.html">Amazon Elastic Container Service (ecs)</a>'
         '<a href="./list_servicediscovery.html">AWS Cloud Map (servicediscovery)</a>'
         '<a href="./list_awscloudmapdiscovery.html">AWS Cloud (cloud)</a>')


def pages(ecs: str | None = None, index: str = INDEX, cloud_map: str | None = None):
    return {f.PAGE: page("ecs", KEYS) if ecs is None else ecs, f.INDEX: index,
            f.SERVICE_PAGES[0]: page("servicediscovery", types=TYPES) if cloud_map is None else cloud_map}.__getitem__


def test_a_key_given_as_the_arn_of_another_services_resource_is_read_as_that_services_type():
    # The longest service name the row starts with is its service ("AWS Cloud Map", not "AWS Cloud"), and ECS's own
    # cluster names no other service.
    assert f.build(pages())["keys"] == [
        {"key": "ecs:namespace", "service": "AWS Cloud Map", "namespace": "servicediscovery", "type": "namespace",
         "arn": NAMESPACE_ARN, "row": NAMESPACE_ROW}]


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


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    cloud_map = page("servicediscovery", types=TYPES)
    assert not f.stale(vendored, page("ecs", KEYS), INDEX, cloud_map)
    assert f.stale(vendored, page("ecs", KEYS.replace("which is defined", "defined")), INDEX, cloud_map)
