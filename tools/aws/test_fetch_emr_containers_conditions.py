#!/usr/bin/env python3
"""Tests for fetch_emr_containers_conditions.py, on pages in the Service Authorization Reference's and the EMR on EKS
API reference's markup."""
from __future__ import annotations

import pytest

import fetch_emr_containers_conditions as f

TEMPLATE_ARN = "arn:${Partition}:emr-containers:${Region}:${Account}:/jobtemplates/${JobTemplateId}"


def row(first: str, second: str) -> str:
    return f'<tr><td><a id="key-{first}">{first}</a></td><td><p>{second}</p></td><td>ARN</td></tr>'


KEYS = (row("emr-containers:ExecutionRoleArn", "Filters access by the execution role arn present in the request")
        + row("emr-containers:JobTemplateArn", "Filters access by the job template arn present in the request"))
TYPES = (row("jobTemplate", TEMPLATE_ARN)
         + row("virtualCluster", "arn:${Partition}:emr-containers:${Region}:${Account}:/virtualclusters/"
                                 "${VirtualClusterId}"))


def page(keys: str = KEYS, types: str = TYPES) -> str:
    return (f"<table><tr><th>Resource types</th><th>ARN</th></tr>{types}</table>"
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{keys}</table>")


def parameter(name: str, said: str) -> str:
    return (f'<dt id="emroneks-StartJobRun-request-{name}"><span class="term"><b>{name}</b></span></dt>\n'
            f"<dd><p>{said}</p><p>Type: String</p></dd>")


PARAMETERS = (parameter("executionRoleArn", "The execution role ARN for the job run.")
              + parameter("jobTemplateId", "The job template ID to be used to start the job run."))


def pages(sar: str | None = None, api: str = PARAMETERS):
    return {f.PAGE: page() if sar is None else sar, f.API_PAGE: api}.__getitem__


def test_a_key_given_as_the_arn_of_a_resource_the_request_gives_by_its_id_is_read_from_that_id():
    keys = f.build(pages())["keys"]
    assert keys == [{"key": "emr-containers:JobTemplateArn", "operation": "StartJobRun", "member": "jobTemplateId",
                     "type": "jobTemplate", "arn": TEMPLATE_ARN,
                     "row": "Filters access by the job template arn present in the request",
                     "memberSentence": "The job template ID to be used to start the job run."}]


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="layout changed"):
        f.build(pages(page(types="")))
    with pytest.raises(ValueError, match="no resource types"):
        f.build(pages(page(types=row("jobTemplate", "A job template"))))
    with pytest.raises(ValueError, match="no request parameters"):
        f.build(pages(api=""))
    # A resource the request gives neither by its ID nor as an ARN, or one whose type's ARN ends in another variable.
    with pytest.raises(ValueError, match="0 parameters as the job template ID"):
        f.build(pages(api=PARAMETERS.replace("The job template ID to be used", "The template used")))
    with pytest.raises(ValueError, match=r"not one parameter and an ARN ending in \$\{JobTemplateId}"):
        f.build(pages(page(types=row("jobTemplate", TEMPLATE_ARN.replace("JobTemplateId", "TemplateId")))))
    with pytest.raises(ValueError, match="gives no key as the ARN of a resource"):
        f.build(pages(page(keys=row("emr-containers:JobTemplateArn", "Filters access by the job template"))))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, page(), PARAMETERS)
    assert f.stale(vendored, page(), PARAMETERS.replace("to be used to start", "used to start"))
