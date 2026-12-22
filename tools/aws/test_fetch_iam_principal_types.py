#!/usr/bin/env python3
"""Tests for fetch_iam_principal_types.py, on a page in the IAM User Guide's markup."""
from __future__ import annotations

import pytest

import fetch_iam_principal_types as f

PAGE = ('<pre class="programlisting"><code class="nohighlight">'
        "&lt;principal_map&gt; = <span>{</span> &lt;principal_map_entry&gt;, &lt;principal_map_entry&gt;, ... }\n\n"
        '&lt;principal_map_entry&gt; = ("AWS" | "Federated" | "Service" | "CanonicalUser") :   \n'
        "    [&lt;principal_id_string&gt;, &lt;principal_id_string&gt;, ...]\n</code></pre>")


def page(served: str = PAGE):
    return {f.PAGE: served}.__getitem__


def test_the_types_are_read_in_the_grammar_order_with_their_rule():
    built = f.build(page())
    assert built["principalTypes"] == {
        "types": ["AWS", "Federated", "Service", "CanonicalUser"],
        "rule": '<principal_map_entry> = ("AWS" | "Federated" | "Service" | "CanonicalUser") :'}


@pytest.mark.parametrize("served", [
    PAGE.replace("&lt;principal_map_entry&gt; = (", "&lt;principal_map_entry&gt; := ("),
    PAGE.replace('"AWS" | ', '"AWS", '),
    PAGE + PAGE,
])
def test_a_page_giving_the_rule_otherwise_or_twice_is_refused(served):
    with pytest.raises(ValueError, match="principal map entry"):
        f.build(page(served))


def test_the_file_is_stale_when_the_page_names_another_type():
    vendored = f.build(page())
    assert not f.stale(vendored, PAGE)
    assert f.stale(vendored, PAGE.replace('"CanonicalUser"', '"CanonicalUser" | "Other"'))
