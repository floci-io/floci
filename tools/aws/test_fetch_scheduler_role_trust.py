#!/usr/bin/env python3
"""Tests for fetch_scheduler_role_trust.py, on a page in the layout of the EventBridge Scheduler User Guide's."""

from __future__ import annotations

import pytest

import fetch_scheduler_role_trust as f

PAGE = """<p>The value of <code class="code">aws:SourceArn</code> must be your EventBridge Scheduler
   schedule group ARN to which you want to scope this condition.</p>
<pre class="programlisting"><!--DEBUG: cli (json)--><code class="json "><code class="userinput"><span>{</span>
  "Version":"2012-10-17",
  "Statement": [<span>{</span>
    "Effect": "Allow",
    "Principal": <span>{</span> "Service": "scheduler.amazonaws.com" },
    "Action": "sts:AssumeRole",
    "Condition": <span>{</span> "StringEquals": <span>{</span>
      "aws:SourceAccount": "<code class="replaceable">123456789012</code>",
      "aws:SourceArn": "arn:aws:scheduler:<code class="replaceable">us-west-2</code>:<code
class="replaceable">123456789012</code>:schedule-group/<code class="replaceable">your-schedule-group</code>"
    } }
  }]
}</code></code></pre>
<p>For every schedule group in the account:</p>
<pre class="programlisting"><code class="json "><span>{</span>
  "Version": "2012-10-17",
  "Statement": [<span>{</span>
    "Effect": "Allow",
    "Principal": <span>{</span> "Service": "scheduler.amazonaws.com" },
    "Action": "sts:AssumeRole",
    "Condition": <span>{</span>
      "ArnLike": <span>{</span> "aws:SourceArn": "arn:aws:scheduler:*:123456789012:schedule-group/*" },
      "StringEquals": <span>{</span> "aws:SourceAccount": "123456789012" }
    }
  }]
}</code></pre>""".replace("<code\nclass", "<code class")


def test_copies_the_policy_naming_one_schedule_group():
    built = f.build({f.PAGE: PAGE}.__getitem__)

    assert {field: built[field] for field in f.FIELDS} == {
        "principal": "scheduler.amazonaws.com",
        "action": "sts:AssumeRole",
        "conditions": {
            "aws:SourceAccount": "${123456789012}",
            "aws:SourceArn": "arn:aws:scheduler:${us-west-2}:${123456789012}:schedule-group/${your-schedule-group}",
        },
    }


@pytest.mark.parametrize("old, new, message", [
    ("schedule group ARN to which", "schedule ARN to which", "no longer says the value of aws:SourceArn"),
    ('schedule-group/<code class="replaceable">your-schedule-group</code>"', 'schedule-group/*"',
     "prints 0 trust policies naming one schedule group"),
    ('"ArnLike": <span>{</span> "aws:SourceArn"', '"ArnLike": <span>{</span> "aws:Other"', "2 different sets"),
    ('schedule-group/<code class="replaceable">your-schedule-group</code>"', 'schedule-group/mine"',
     "does not end in a group's name"),
])
def test_refuses_a_page_that_no_longer_gives_what_is_read(old, new, message):
    assert PAGE.count(old) == 1
    with pytest.raises(ValueError, match=message):
        f.build({f.PAGE: PAGE.replace(old, new)}.__getitem__)


def test_writes_the_file_then_verifies_it(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "scheduler-role-trust.json")
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)

    assert f.main([], fetch={f.PAGE: PAGE}.__getitem__) == 0
    assert f.main(["--verify"], fetch={f.PAGE: PAGE}.__getitem__) == 0
    changed = PAGE.replace("scheduler.amazonaws.com", "scheduler2.amazonaws.com")
    assert f.main(["--verify"], fetch={f.PAGE: changed}.__getitem__) == 1
    assert "no longer matches" in capsys.readouterr().err
