#!/usr/bin/env python3
"""Tests for fetch_bedrock_inline_agent_conditions.py, on pages in the Service Authorization Reference's and the
Amazon Bedrock API reference's markup."""
from __future__ import annotations

import pytest

import fetch_bedrock_inline_agent_conditions as f
from test_fetch_bedrock_conditions import keys_table, row

ROW = "Filters access by the Inline Agent Names, this will be used in InvokeInlineAgent API names"
FIRST = "Invokes an inline Amazon Bedrock agent using the configurations you provide with the request."


def sar(inline_row: str = ROW) -> str:
    return keys_table(row("bedrock:GuardrailIdentifier", "Filters access by the GuardrailIdentifier containing the "
                                                         "GuardrailArn or the GuardrailArn:NumericVersion")
                      + row("bedrock:InlineAgentName", inline_row))


def member(name: str, said: str, uri: bool = False) -> str:
    place = "uri-" if uri else ""
    return (f'<dt id="bedrock-agent-runtime_InvokeInlineAgent-request-{place}{name}"><span class="term"><b>'
            f"{name}</b></span></dt>\n<dd><p>{said}</p><p>Type: String</p></dd>")


def api(first: str = FIRST, members: str | None = None, operation: str = "InvokeInlineAgent") -> str:
    if members is None:
        members = (member("sessionId", "The unique identifier of the session.", uri=True)
                   + member("agentName", "The name for the agent.")
                   + member("instruction", "The instructions that tell the inline agent what it should do."))
    return (f'<h1 class="topictitle" id="API_agent-runtime_{operation}">{operation}</h1><div class="header"></div>'
            f"<p>\n  {first}\n</p>{members}")


def pages(sar_page: str | None = None, api_page: str | None = None):
    return {f.PAGE: sar() if sar_page is None else sar_page,
            f.API_PAGE: api() if api_page is None else api_page}.__getitem__


def test_the_key_is_read_from_the_top_level_member_the_page_gives_as_the_agent_s_name():
    assert f.build(pages())["keys"] == [{"key": "bedrock:InlineAgentName", "operation": "InvokeInlineAgent",
                                         "path": "agentName", "row": ROW, "operationSentence": FIRST,
                                         "memberSentence": "The name for the agent."}]


def test_a_page_saying_it_in_other_words_is_refused():
    with pytest.raises(ValueError, match="says no kind of agent its operation invokes"):
        f.build(pages(api_page=api("Invokes an Amazon Bedrock agent.")))
    with pytest.raises(ValueError, match="as the names of the Inline Agent, and .* invokes an inline flow"):
        f.build(pages(api_page=api("Invokes an inline Amazon Bedrock flow with the request.")))
    with pytest.raises(ValueError, match="0 members of InvokeInlineAgent's request as the name for the agent"):
        f.build(pages(api_page=api(members=member("agentName", "The agent's name."))))
    with pytest.raises(ValueError, match="2 members of InvokeInlineAgent's request"):
        f.build(pages(api_page=api(members=member("agentName", "The name for the agent.")
                                   + member("name", "The name for the agent."))))
    with pytest.raises(ValueError, match="gives no key as the names of a kind of agent"):
        f.build(pages(sar(inline_row="Filters access by the Inline Agent Names")))


def test_a_row_naming_an_operation_whose_page_is_not_read_is_refused():
    with pytest.raises(ValueError, match="in InvokeAgent, whose page is not .* point API_PAGE at it"):
        f.build(pages(sar(inline_row=ROW.replace("InvokeInlineAgent", "InvokeAgent"))))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, sar(), api())
    assert f.stale(vendored, sar(), api(members=member("inlineAgentName", "The name for the agent.")))
