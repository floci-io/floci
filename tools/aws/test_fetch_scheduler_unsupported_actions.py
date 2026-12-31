#!/usr/bin/env python3
"""Tests for fetch_scheduler_unsupported_actions.py, on a page in the layout of the EventBridge Scheduler User Guide."""
from __future__ import annotations

import pytest

import fetch_scheduler_unsupported_actions as f
import vendored_sources

PAGE = '''# Using universal targets in EventBridge Scheduler

## Unsupported actions
<a name="unsupported-api-actions"></a>

 EventBridge Scheduler does not support read-only API actions that begin with the following list of prefixes: 

```text
get
batchGet
introspectOAuth2TokenWithIAM
```

 For example, `getQueueURL` is not supported.

## Examples using the universal target

```bash
aws scheduler create-schedule
```
'''


def test_the_prefixes_of_the_section_are_read_in_the_page_order():
    assert f.build(lambda url: PAGE)["prefixes"] == ["get", "batchGet", "introspectOAuth2TokenWithIAM"]


@pytest.mark.parametrize("old, new, refusal", [
    ("## Unsupported actions", "## Other", "no Unsupported actions section"),
    ("```text\nget", "```text\nput\n```\n```text\nget", "in 2 code blocks"),
    ("```text\nget\nbatchGet\nintrospectOAuth2TokenWithIAM\n```", "get", "in 0 code blocks"),
    ("get\nbatchGet", "+ get\nbatchGet", "a layout it did not use"),
    ("get\nbatchGet\nintrospectOAuth2TokenWithIAM\n", "", "lists no unsupported action"),
])
def test_a_page_laid_out_otherwise_is_refused(old, new, refusal):
    assert old in PAGE
    with pytest.raises(ValueError, match=refusal):
        f.prefixes(PAGE.replace(old, new, 1))


def test_the_vendored_file_is_stale_once_the_page_says_something_else():
    vendored = f.build(lambda url: PAGE)
    assert not vendored_sources.stale(vendored, f.build(lambda url: PAGE), f.FIELDS)
    assert vendored_sources.stale(vendored, f.build(lambda url: PAGE.replace("batchGet", "batchRead")), f.FIELDS)
