#!/usr/bin/env python3
"""Tests for fetch_bedrock_agentcore_conditions.py, on pages in the Service Authorization Reference's and the AgentCore
developer guide's markup."""
from __future__ import annotations

import pytest

import fetch_bedrock_agentcore_conditions as f


def row(key: str, said: str) -> str:
    return f'<tr><td><a id="key-{key}">bedrock-agentcore:{key}</a></td><td><p>{said}</p></td><td>String</td></tr>'


ROWS = {"actorId": "Filters access by Actor Id", "namespace": "Filters access by namespace",
        "sessionId": "Filters access by Memory Session Id",
        "sourceNamespace": "Filters access by the source namespace of the memory records in the request",
        "strategyId": "Filters access by Memory Strategy Id", "namespaceVariable/${VariableName}": f.CUSTOM_ROW}


def reference(**changed: str) -> str:
    return f"<table>{''.join(row(key, said) for key, said in {**ROWS, **changed}.items())}</table>"


def code(name: str) -> str:
    return f'<code class="code">{name}</code>'


GUIDE = (f"<li><p><strong>Writing memory records</strong> – The {code('namespaces')} of each record in "
         f"{code('BatchCreateMemoryRecords')} and\n {code('BatchUpdateMemoryRecords')}, and {code('sourceNamespaces')} "
         f"in {code('BatchUpdateMemoryRecords')}.</p></li><li><p><strong>IAM policies</strong> – The values for "
         f"condition keys such as {code('bedrock-agentcore:namespace')} and "
         f"{code('bedrock-agentcore:namespacePath')}. Use the same normalized value that your application sends, for "
         f"example {code('/summaries/agent1/')}.</p></li><p>In addition to the built-in variables ({code('actorId')}, "
         f"{code('sessionId')}, {code('memoryStrategyId')}), you can define custom namespace variables to represent "
         f"dimensions.</p><p>You define them using the {code('namespaceKeys')} parameter, and supply their values at "
         f"runtime through the {code('extractionConfig.namespaceVariables')} field in the "
         f'<a href="API_CreateEvent.html">CreateEvent</a> operation.</p>')


def built(page: str | None = None, guide: str = GUIDE) -> list[dict]:
    return f.build({f.PAGE: reference() if page is None else page, f.GUIDE: guide}.__getitem__)["keys"]


def test_each_key_is_paired_with_the_member_the_guide_names():
    keys = {entry["key"].removeprefix(f.NAMESPACE): entry for entry in built()}
    # actorId and sessionId, which members are named as, are left to be read by name.
    assert list(keys) == ["namespace", "namespaceVariable/${VariableName}", "sourceNamespace", "strategyId"]
    assert keys["namespace"]["member"] == "namespaces"
    assert keys["namespace"]["operations"] == ["BatchCreateMemoryRecords", "BatchUpdateMemoryRecords"]
    assert keys["sourceNamespace"]["member"] == "sourceNamespaces"
    assert keys["sourceNamespace"]["operations"] == ["BatchUpdateMemoryRecords"]
    assert keys["strategyId"]["member"] == "memoryStrategyId" and "operations" not in keys["strategyId"]
    assert keys["namespaceVariable/${VariableName}"]["path"] == "extractionConfig.namespaceVariables"


@pytest.mark.parametrize("old, new, problem", [
    ("Writing memory records", "Storing memory records", "0 times, not once"),
    ("Use the same normalized value", "Use a value", "0 times, not once"),
    (f"{code('sourceNamespaces')} in {code('BatchUpdateMemoryRecords')}", code("sourceNamespaces"),
     "without its operations"),
    (code("sourceNamespaces"), code("originNamespaces"), "no key the records' originNamespaces is the plural of"),
    (f", {code('memoryStrategyId')}", "", "no key by the words of a built-in variable"),
    ("field in the", "member of the", "0 times, not once"),
])
def test_a_guide_worded_otherwise_is_refused(old, new, problem):
    assert old in GUIDE
    with pytest.raises(ValueError, match=problem):
        built(guide=GUIDE.replace(old, new))


def test_a_reference_worded_otherwise_is_refused():
    with pytest.raises(ValueError, match="no key by the words of a built-in variable"):
        built(reference(strategyId="Filters access by the strategy"))
    with pytest.raises(ValueError, match="gives 0 keys the value of a custom namespace variable"):
        built(reference(**{"namespaceVariable/${VariableName}": "Filters access by a variable"}))
    with pytest.raises(ValueError, match="no table of condition keys"):
        built("")


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build({f.PAGE: reference(), f.GUIDE: GUIDE}.__getitem__)
    assert not f.stale(vendored, reference(), GUIDE)
    assert f.stale(vendored, reference(namespace="Filters access by a namespace"), GUIDE)
