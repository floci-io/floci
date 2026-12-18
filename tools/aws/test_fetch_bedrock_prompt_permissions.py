#!/usr/bin/env python3
"""Tests for fetch_bedrock_prompt_permissions.py, on pages in the Amazon Bedrock user guide's and API reference's
markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_prompt_permissions as f
import vendored_sources

REQUIRED = ('<code class="code">bedrock:RenderPrompt</code> – Required to invoke a prompt from '
            '<a href="./prompt-management.html">Prompt management</a>.')
RENDERS = ('<code class="code">RenderPrompt</code> is a permission-only <a href="https://docs.aws.amazon.com/'
           'service-authorization/latest/reference/list_amazonbedrock.html#amazonbedrock-actions-as-permissions">'
           'action</a> that renders prompts, created using <a href="./prompt-management.html">Prompt management</a>, '
           'for model invocation (<code class="code">InvokeModel(WithResponseStream)</code> and '
           '<code class="code">Converse(Stream)</code>).')
PROMPT = ('If you use a prompt created through <a href="https://docs.aws.amazon.com/bedrock/latest/userguide/'
          'prompt-management.html">Prompt management</a>, specify the ARN of the prompt version. For more '
          'information, see <a href="https://docs.aws.amazon.com/bedrock/latest/userguide/prompt-management-test.html">'
          'Test a prompt using Prompt management</a>.')
RENDERING = ["Converse", "ConverseStream", "InvokeModel", "InvokeModelWithResponseStream"]


def items(*said: str) -> str:
    return ('<div class="itemizedlist">\n<ul class="itemizedlist">'
            + "".join(f'<li class="listitem">\n<p>{each}</p>\n</li>' for each in said) + "</ul></div>")


def prerequisites(required: str = REQUIRED) -> str:
    return ("<html><body><p>The following list summarizes whether you need an action:</p>" + items(
        '<code class="code">bedrock:InvokeModel</code> – Required to carry out model invocation.',
        '<code class="code">bedrock:GetInferenceProfile</code> – Required to run inference with an inference '
        'profile.',
        required) + "</body></html>")


def cloudtrail(renders: str = RENDERS) -> str:
    return ("<html><body>" + items(
        'To log <code class="code">RenderPrompt</code> calls, configure advanced event selectors to record data events '
        'for the <code class="code">AWS::Bedrock::Prompt</code> resource type. ' + renders) + "</body></html>")


def member(owner: str, name: str, said: str, kind: str = "<p>Type: String</p>") -> str:
    return (f'<dt id="bedrock-{owner}-{name}"><span class="term">\n<b>\n{name}\n</b>\n</span></dt>\n'
            f'<dd>\n{said}\n{kind}\n<p>Required: Yes</p>\n</dd>')


def model_id(operation: str, prompt: str | None = PROMPT) -> str:
    """The label of the operation's URI naming what it invokes, which the reference gives no type."""
    said = "<p>The unique identifier of the model to invoke to run inference.</p>" + items(
        "If you use a base model, specify the model ID or its ARN.",
        *([prompt] if prompt is not None else []))
    return member(f"runtime_{operation}-request-uri", "modelId", said,
                  "<p>Length Constraints: Minimum length of 1.</p>")


def api(*members: str) -> str:
    return "<html><body><dl>" + "".join(members) + "</dl></body></html>"


def pages(prompt: str = PROMPT, system: str = "<p>A system prompt.</p>",
          kind: str = "<p>Type: String</p>") -> dict[str, str]:
    """The client's operations and the pages their requests lead to: each operation rendering prompts naming one in
    its URI's modelId, Converse's messages leading to the page of their objects, and CountTokens naming none."""
    operations = [*RENDERING, "CountTokens"]
    found = {f.OPERATIONS_PAGE: "<ul>" + "".join(
        f'<li class="listitem">\n<p>\n<a href="./API_runtime_{operation}.html">{operation}</a>\n</p>\n</li>'
        for operation in operations) + "</ul>"}
    for operation in RENDERING:
        found[f.api_page(operation, f.CLIENT)] = api(
            model_id(operation, prompt),
            # A member of the response, under another owner, is not walked: its page is not served.
            member(f"runtime_{operation}-response", "output", "<p>The output.</p>",
                   '<p>Type: <a href="./API_runtime_Output.html">Output</a> object</p>'))
    found[f.api_page("Converse", f.CLIENT)] = api(
        model_id("Converse", prompt),
        member("runtime_Converse-request", "messages", "<p>The messages.</p>",
               '<p>Type: Array of <a href="./API_runtime_Message.html">Message</a> objects</p>'))
    found[f.api_page("Message", f.CLIENT)] = api(member("Type-runtime_Message", "system", system, kind))
    found[f.api_page("CountTokens", f.CLIENT)] = api(model_id("CountTokens", None))
    return found


def served(prerequisites_page: str | None = None, cloudtrail_page: str | None = None, **api_pages):
    return {f.PREREQUISITES: prerequisites() if prerequisites_page is None else prerequisites_page,
            f.CLOUDTRAIL: cloudtrail() if cloudtrail_page is None else cloudtrail_page,
            **pages(**api_pages)}.__getitem__


def test_the_action_the_operations_it_renders_prompts_for_and_each_member_naming_one_are_copied():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PREREQUISITES, f.CLOUDTRAIL, f.OPERATIONS_PAGE]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_bedrock_prompt_permissions.py"
    assert built["action"] == {"action": "bedrock:RenderPrompt", "sentence": "bedrock:RenderPrompt – Required to "
                                                                             "invoke a prompt from Prompt management."}
    assert built["renders"] == {
        "sentence": "RenderPrompt is a permission-only action that renders prompts, created using Prompt management, "
                    "for model invocation (InvokeModel(WithResponseStream) and Converse(Stream)).",
        "operations": RENDERING}
    # The label of each URI, which the reference gives no type; CountTokens names no prompt.
    assert built["members"] == [{"operation": operation, "path": "/modelId", "sentence": f.PROMPT_MEMBER}
                                for operation in RENDERING]


def test_a_member_of_the_body_naming_a_prompt_is_copied_with_its_path():
    members = f.build(served(system="<p>The system prompt.</p>" + items(PROMPT)))["members"]
    assert {"operation": "Converse", "path": "messages.*.system", "sentence": f.PROMPT_MEMBER} in members


@pytest.mark.parametrize("prerequisites_page, cloudtrail_page, message", [
    (prerequisites(REQUIRED.replace("Required to invoke", "Required to run")), None, "not one"),
    (prerequisites(REQUIRED + "</p></li><li><p>" + REQUIRED), None, "not one"),
    (None, cloudtrail(RENDERS.replace("for model invocation", "for invocation")), "not one"),
    (None, cloudtrail(RENDERS.replace("<code class=\"code\">RenderPrompt</code> is", "RenderPrompts is")),
     "gives bedrock:RenderPrompt as required"),
    (None, cloudtrail(RENDERS.replace("InvokeModel(WithResponseStream)", "InvokeModel[WithResponseStream]")),
     "does not read"),
    (None, cloudtrail(RENDERS.replace(" and <code class=\"code\">Converse(Stream)</code>", "")),
     "names a prompt in the requests of"),
])
def test_a_page_whose_wording_changed_is_refused(prerequisites_page, cloudtrail_page, message):
    with pytest.raises(ValueError, match=message):
        f.build(served(prerequisites_page, cloudtrail_page))


@pytest.mark.parametrize("api_pages", [
    {"prompt": "If you use a prompt from Prompt management, specify the prompt ARN."},
    {"system": "<p>The ARN of the prompt to use.</p>"},
    {"system": "<p>A system prompt.</p>" + items(PROMPT),
     "kind": '<p>Type: <a href="./API_runtime_PromptArn.html">PromptArn</a> object</p>'},
])
def test_a_member_saying_it_takes_a_prompt_in_other_words_or_of_another_type_is_refused(api_pages):
    with pytest.raises(ValueError, match="does not read"):
        f.build(served(**api_pages))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(served())
    pages_now = {url: served()(url) for url in [f.PREREQUISITES, f.CLOUDTRAIL, *pages()]}
    assert not f.stale(vendored, pages_now)
    assert f.stale(vendored, {**pages_now, f.PREREQUISITES: prerequisites(REQUIRED.replace(
        "bedrock:RenderPrompt", "bedrock:GetPrompt")), f.CLOUDTRAIL: cloudtrail(RENDERS.replace(
            '<code class="code">RenderPrompt</code> is', '<code class="code">GetPrompt</code> is'))})
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, pages_now)


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_pages(tmp_path, monkeypatch, capsys):
    pages_now = {f.PREREQUISITES: prerequisites(), f.CLOUDTRAIL: cloudtrail(), **pages()}
    output = tmp_path / "bedrock-prompt-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages_now.__getitem__) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["action"]["action"] == "bedrock:RenderPrompt"
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 0
    # ConverseStream no longer renders a prompt, nor names one.
    pages_now[f.CLOUDTRAIL] = cloudtrail(RENDERS.replace("Converse(Stream)", "Converse"))
    pages_now[f.api_page("ConverseStream", f.CLIENT)] = api(model_id("ConverseStream", None))
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon Bedrock user guide" in capsys.readouterr().err
