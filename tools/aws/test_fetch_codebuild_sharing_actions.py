#!/usr/bin/env python3
"""Tests for fetch_codebuild_sharing_actions.py, on pages in the layout of the AWS CodeBuild User Guide."""
from __future__ import annotations

import json

import pytest

import fetch_codebuild_sharing_actions as f
import vendored_sources

PAGE = '''# Share build projects

## Share a project
<a name="project-sharing-share"></a>

**To share a project that you own (CodeBuild command)**
<a name="codebuild-command"></a>

1. Create a file named `policy.json` and copy the following into it.

   ```json
   {
     "Version":"2012-10-17",\t\t \t \t
     "Statement":[{
       "Effect":"Allow",
       "Action":[
         "codebuild:BatchGetProjects",
         "codebuild:BatchGetBuilds"],
       "Resource":"{{arn:aws:iam::*:role/Service*}}"
     }]
   }
   ```

1. Update `policy.json` with the project ARN.

   ```json
   {
     "Version":"2012-10-17",
     "Statement":[{
       "Effect":"Allow",
       "Principal":{"AWS": ["123456789012"]},
       "Action":[
         "codebuild:BatchGetProjects",
         "codebuild:BatchGetBuilds"],
       "Resource":"arn:aws:codebuild:us-west-2:123456789012:project/my-project"
     }]
   }
   ```

1. Get the AWS RAM resource share ARN.

   ```json
   {"resources": [{"arn": "<project-arn>", "type": "<type>"}]}
   ```

## Access CodeBuild projects shared with you
<a name="project-sharing-access-prereqs"></a>

```json
{"Effect": "Allow", "Resource": ["*"], "Action": ["codebuild:StartBuild"]}
```
'''
REPORTS = (PAGE.replace(":project/my-project", ":report-group/my-report-group")
           .replace("codebuild:BatchGetProjects", "codebuild:BatchGetReportGroups")
           .replace("codebuild:BatchGetBuilds", "codebuild:DescribeTestCases"))


def fetch(projects: str = PAGE, reports: str = REPORTS):
    return dict(zip(f.SOURCES, (projects, reports))).__getitem__


def test_the_actions_of_each_page_are_read_under_the_type_its_policy_names():
    built = f.build(fetch())
    # StartBuild is in a policy of the consumer's own role, which is put on no resource.
    assert built["actions"] == {"project": ["codebuild:BatchGetBuilds", "codebuild:BatchGetProjects"],
                                "report-group": ["codebuild:BatchGetReportGroups", "codebuild:DescribeTestCases"]}
    assert built["_source"]["pages"] == list(f.SOURCES)


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("(CodeBuild command)", "(command)"), "no longer says how to share"),
    (lambda page: page.replace("```json", "```"), "gives no policy"),
    (lambda page: page.replace(":codebuild:us-west-2", ":s3:us-west-2"), "not of one type"),
    (lambda page: page.replace('"codebuild:BatchGetBuilds"],', '"codebuild:StopBuild"],', 1), "different actions"),
])
def test_a_page_laid_out_otherwise_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(fetch(changed(PAGE)))


def test_the_vendored_file_is_stale_once_a_page_allows_another_action():
    built = f.build(fetch())
    assert not vendored_sources.stale(built, f.build(fetch()), f.FIELDS)
    page = PAGE.replace("codebuild:BatchGetBuilds", "codebuild:StopBuild")
    assert vendored_sources.stale(built, f.build(fetch(page)), f.FIELDS)


def test_verify_compares_the_vendored_file_with_stub_pages(capsys):
    assert f.main(["--verify"], fetch=fetch()) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_the_vendored_file_holds_the_guides_actions():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))["actions"]
    assert set(vendored) == {"project", "report-group"}
    assert "codebuild:BatchGetProjects" in vendored["project"]
    assert "codebuild:BatchGetReportGroups" in vendored["report-group"]
