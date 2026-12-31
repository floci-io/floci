#!/usr/bin/env python3
"""Tests for fetch_bedrock_managed_agents_routes.py, on pages in the Amazon Bedrock user guide's and the Service
Authorization Reference's markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_managed_agents_routes as f
import test_fetch_bedrock_responses_routes as responses
import vendored_sources

ENDPOINT = ('<p>The base URL is <code class="code">https://bedrock.<code class="replaceable">region</code>'
            '.amazonaws.com/anthropic/v1</code>. Every path in this reference is relative to it.</p>'
            '<p>Sign every request with SigV4, with the signing service name <code class="code">bedrock</code> and the '
            "endpoint's Region. Anthropic's SDKs sign for you.</p>")
NAMING = ('<p>Each operation is authorized as its own IAM action, named <code class="code">bedrock:<code '
          'class="replaceable">Verb</code>Anthropic<code class="replaceable">Noun</code></code>, such as <code '
          'class="code">bedrock:CreateAnthropicSession</code>. An operation on a resource is authorized on that '
          "resource's ARN. The list operations are authorized on the project ARN, and the creates on <code "
          'class="code"><code class="replaceable">project-arn</code>/anthropic-<code class="replaceable">type</code>/*'
          '</code>.</p>')
HEADER = ('<td><p><code class="code">anthropic-workspace-id</code></p></td><td><p>No</p></td><td><p>The Amazon Bedrock '
          'project, as a project ID such as <code class="code">default</code> or <code class="code">proj_...</code>, '
          'or a project ARN. Without it, the request goes to the <code class="code">default</code> project. A resource '
          'is found only in its own project.</p></td>')
OPERATIONS = (
    ("Create an agent", "POST /agents"),
    ("List agents", "GET /agents"),
    ("Get an agent", "GET /agents/{id}"),
    ("List an agent's versions", "GET /agents/{id}/versions"),
    ("List events", "GET /sessions/{id}/events"),
    ("Stream events", "GET /sessions/{id}/events/stream"),
    ("List a thread's events", "GET /sessions/{id}/threads/{thread_id}/events"),
    ("Stream a thread's events", "GET /sessions/{id}/threads/{thread_id}/stream"),
    ("Get a project's encryption configuration", "GET /bedrock/encryption_configuration"),
    ("Tag an agent, memory store, or session",
     "POST /agents/{id}/tags, POST /memory_stores/{id}/tags, POST /sessions/{id}/tags"),
    ("Untag an agent, memory store, or session",
     "POST /agents/{id}/untag, POST /memory_stores/{id}/untag, POST /sessions/{id}/untag"),
    ("List an agent's, memory store's, or session's tags",
     "GET /agents/{id}/tags, GET /memory_stores/{id}/tags, GET /sessions/{id}/tags"),
)
TYPES = ('<p>Set a resource\'s tags when you create it. Or set them later with its tag routes, where <code '
         'class="code">&lt;type&gt;</code> is <code class="code">agents</code>, <code '
         'class="code">memory_stores</code>, or <code class="code">sessions</code>:</p>')
REQUESTS = (
    ('POST /&lt;type&gt;/{id}/tags</code> with <code class="code">{"tags": {"team": "blue"}}', "bedrock:TagResource"),
    ('POST /&lt;type&gt;/{id}/untag</code> with <code class="code">{"tag_keys": ["team"]}', "bedrock:UntagResource"),
    ("GET /&lt;type&gt;/{id}/tags", "bedrock:ListTagsForResource"),
)
ENCRYPTION = ('<tr><td><p><code class="code">GET /bedrock/encryption_configuration</code></p></td><td><p><code '
              'class="code">bedrock:GetAnthropicEncryptionConfiguration</code></p></td><td><p>arn</p></td></tr>')
SENTENCES = ('<p>The tool runner signs its connection with a role that needs only <code class="code">'
             'bedrock:CreateAnthropicSessionConnection</code> on the session.</p>'
             '<p>The tag operations use the shared actions <code class="code">bedrock:TagResource</code>, <code '
             'class="code">bedrock:UntagResource</code>, and <code class="code">bedrock:ListTagsForResource</code>, '
             'which <code class="code">bedrock:*Anthropic*</code> does not grant.</p>')
ACTIONS = {
    "CreateAnthropicAgent": "create an Anthropic managed agent",
    "ListAnthropicAgents": "list the Anthropic managed agents in a project",
    "GetAnthropicAgent": "get an Anthropic managed agent",
    "ListAnthropicAgentVersions": "list the versions of an Anthropic managed agent",
    "GetAnthropicSessionEvents": "read the events of an Anthropic managed agent session",
    "GetAnthropicSessionEventsWithResponseStream": "stream the events of an Anthropic managed agent session",
    "GetAnthropicSessionThreadEvents": "read the events of a thread of an Anthropic managed agent session",
    "GetAnthropicSessionThreadEventsWithResponseStream": "stream the events of a thread of an Anthropic managed agent "
                                                         "session",
    "GetAnthropicEncryptionConfiguration": "get the encryption configuration of a project for Anthropic managed agents",
    "CreateAnthropicSessionConnection": "connect a tool runner to an Anthropic managed agent session",
    "GetFoundationModel": "get the details of a foundation model",
}
PAIRED = [
    ("GET", "/anthropic/v1/bedrock/encryption_configuration", "bedrock:GetAnthropicEncryptionConfiguration", "table"),
    ("POST", "/anthropic/v1/agents", "bedrock:CreateAnthropicAgent", "step 1"),
    ("GET", "/anthropic/v1/agents", "bedrock:ListAnthropicAgents", "step 1"),
    ("GET", "/anthropic/v1/agents/{id}", "bedrock:GetAnthropicAgent", "step 1"),
    ("GET", "/anthropic/v1/agents/{id}/versions", "bedrock:ListAnthropicAgentVersions", "step 1"),
    # A path ending in `stream` names what the action's `WithResponseStream` does, not a word of its own.
    ("GET", "/anthropic/v1/sessions/{id}/events/stream", "bedrock:GetAnthropicSessionEventsWithResponseStream",
     "step 1"),
    ("GET", "/anthropic/v1/sessions/{id}/threads/{thread_id}/stream",
     "bedrock:GetAnthropicSessionThreadEventsWithResponseStream", "step 2"),
    ("GET", "/anthropic/v1/sessions/{id}/events", "bedrock:GetAnthropicSessionEvents", "step 3"),
    ("GET", "/anthropic/v1/sessions/{id}/threads/{thread_id}/events", "bedrock:GetAnthropicSessionThreadEvents",
     "step 3"),
]


def table(heading: tuple[str, ...], rows: str) -> str:
    return ("<table><thead><tr>" + "".join(f"<th><p>{cell}</p></th>" for cell in heading) + "</tr></thead>" + rows
            + "</table>")


def code(routes: str) -> str:
    return ", ".join(f'<code class="code">{route.replace("{", "<span>{</span>")}</code>'
                     for route in routes.split(", "))


def page(endpoint: str = ENDPOINT, naming: str = NAMING, header: str = HEADER,
         operations: tuple[tuple[str, str], ...] = OPERATIONS,
         heading: tuple[str, ...] = ("Operation", "Method and path", "Successful response"),
         encryption: str = ENCRYPTION, sentences: str = SENTENCES) -> str:
    rows = "".join(f"<tr><td><p>{name}</p></td><td><p>{code(routes)}</p></td><td><p>Agent</p></td></tr>"
                   for name, routes in operations)
    return ("<html><body>" + endpoint + naming + table(("Header", "Required", "Description"), f"<tr>{header}</tr>")
            + table(heading, rows) + table(("Operation", "IAM action", "Resource"), encryption) + sentences
            + "</body></html>")


def security(types: str = TYPES, requests: tuple[tuple[str, str], ...] = REQUESTS,
             heading: tuple[str, ...] = ("Request", "IAM action")) -> str:
    rows = "".join(f'<tr><td><p><code class="code">{request.replace("{", "<span>{</span>")}</code></p></td>'
                   f'<td><p><code class="code">{action}</code></p></td></tr>' for request, action in requests)
    return "<html><body>" + types + table(heading, rows) + "</body></html>"


def reference(actions: dict[str, str] = ACTIONS) -> str:
    rows = "".join(f'<tr><td rowspan="1"><p><span id="list_bedrock-action-{name}"></span><a href="x">{name}</a></p>'
                   f'</td><td rowspan="1"><p>Grants permission to {said}</p></td><td><p>type</p></td></tr>'
                   for name, said in actions.items())
    return f"<html><body><table><thead><tr><th>Actions</th></tr></thead>{rows}</table></body></html>"


def pages(**changed) -> dict[str, str]:
    apart = ("actions", "types", "requests", "requested")
    return {f.PAGE: page(**{key: value for key, value in changed.items() if key not in apart}),
            f.REFERENCE: reference(changed.get("actions", ACTIONS)), f.RESPONSES: responses.page(),
            f.SECURITY: security(changed.get("types", TYPES), changed.get("requests", REQUESTS),
                                 changed.get("requested", ("Request", "IAM action")))}


def test_each_route_is_paired_with_the_action_the_reference_describes_it_as():
    built = f.build(pages().__getitem__)
    assert built["endpoint"] == {
        "sentence": "The base URL is https://bedrock.region.amazonaws.com/anthropic/v1.",
        "endpointPrefix": "bedrock", "path": "/anthropic/v1",
        "signing": "Sign every request with SigV4, with the signing service name bedrock and the endpoint's Region.",
        "signingName": "bedrock"}
    assert built["naming"]["namespace"] == "bedrock" and built["naming"]["word"] == "Anthropic"
    assert built["naming"]["on"]["lists"] == "project" and built["naming"]["on"]["creates"] == "*"
    assert built["project"]["header"] == "anthropic-workspace-id"
    assert built["project"]["default"]["id"] == "default"
    # An action of another word is no Claude Managed Agents action.
    assert "GetFoundationModel" not in built["actions"]
    assert [(route["method"], route["path"], route["action"], route["by"])
            for route in built["authorized"]["routes"]] == PAIRED
    assert built["unrouted"] == [{
        "action": "bedrock:CreateAnthropicSessionConnection",
        "sentence": "The tool runner signs its connection with a role that needs only "
                    "bedrock:CreateAnthropicSessionConnection on the session."}]
    assert built["tags"]["actions"] == ["bedrock:TagResource", "bedrock:UntagResource", "bedrock:ListTagsForResource"]
    assert built["tags"]["types"] == {
        "page": f.SECURITY,
        "sentence": "Or set them later with its tag routes, where <type> is agents, memory_stores, or sessions:",
        "types": ["agents", "memory_stores", "sessions"]}
    # Each tag row is the action of the request of the security page's table whose routes it gives.
    assert [(row["action"], row["request"]) for row in built["tags"]["rows"]] == [
        ("bedrock:TagResource", 'POST /<type>/{id}/tags with {"tags": {"team": "blue"}}'),
        ("bedrock:UntagResource", 'POST /<type>/{id}/untag with {"tag_keys": ["team"]}'),
        ("bedrock:ListTagsForResource", "GET /<type>/{id}/tags")]
    assert [route["path"] for route in built["tags"]["rows"][0]["routes"]] == [
        "/anthropic/v1/agents/{id}/tags", "/anthropic/v1/memory_stores/{id}/tags", "/anthropic/v1/sessions/{id}/tags"]


@pytest.mark.parametrize(("changed", "message"), [
    ({"endpoint": ENDPOINT.replace("The base URL is", "Send requests to")}, "base URLs"),
    ({"endpoint": ENDPOINT.replace("signing service name", "service name")}, "signing names"),
    ({"naming": NAMING.replace("its own IAM action", "an IAM action")}, "naming the operations' actions"),
    ({"naming": NAMING.replace("An operation on a resource is authorized on that resource's ARN. ", "")},
     "authorized on its ARN"),
    ({"naming": NAMING.replace("/anthropic-<code", "/claude-<code")}, "names its actions with 'Anthropic'"),
    ({"header": HEADER.replace("Without it, the request goes", "Without it, it goes")}, "headers naming the project"),
    ({"heading": ("Operation", "Route", "Successful response")}, "0 operations tables"),
    ({"operations": (*OPERATIONS[:2], ("Get an agent", "GET agents/{id}"), *OPERATIONS[3:])}, "in a wording"),
    # A row no action is left for, and one that two fit alike.
    ({"operations": (*OPERATIONS, ("Delete an agent", "DELETE /agents/{id}"))}, "Delete an agent"),
    ({"actions": {**ACTIONS, "ReadAnthropicAgent": "get an Anthropic managed agent"}}, r"Get an agent \(GET"),
    # An action no row is paired with that no sentence names.
    ({"actions": {**ACTIONS, "ArchiveAnthropicAgent": "archive an Anthropic managed agent"}},
     "ArchiveAnthropicAgent, which no row"),
    ({"actions": {**ACTIONS, "GetAnthropicAgent": "Allows getting an agent"}}, "describes GetAnthropicAgent"),
    ({"actions": {"GetFoundationModel": "get the details of a foundation model"}}, "no action named with"),
    ({"encryption": ENCRYPTION.replace("bedrock:GetAnthropicEncryptionConfiguration", "the get action")},
     "the action 'the get action'"),
    ({"sentences": SENTENCES.replace("which <code", "and <code")}, "tag operations' actions"),
    # A row of several routes that are no tag routes, one missing a type's route, and a tag row fewer than the shared
    # actions.
    ({"operations": (*OPERATIONS, ("Get an agent's or a session's usage", "GET /agents/{id}/usage, "
                                                                          "GET /sessions/{id}/usage"))},
     "'Get an agent's or a session's usage' several routes, the routes of 0 requests"),
    ({"operations": (*OPERATIONS[:-1], ("List an agent's or session's tags", "GET /agents/{id}/tags, "
                                                                             "GET /sessions/{id}/tags"))},
     "'List an agent's or session's tags' several routes, the routes of 0 requests"),
    ({"operations": OPERATIONS[:-1]}, r"the tag requests \['GET /<type>/\{id\}/tags'\], whose routes no row"),
    # A sentence naming an action no tag row is of.
    ({"sentences": SENTENCES.replace("UntagResource</code>, and", 'UntagResource</code>, <code class="code">'
                                     "bedrock:GetResourceTags</code>, and")},
     r"and names \['bedrock:TagResource', 'bedrock:UntagResource', 'bedrock:GetResourceTags'"),
    # The security page in other words, two requests of one action, and two requests of the same routes.
    ({"types": TYPES.replace("where <code", "for <code")}, "sentences listing the types of the tag routes"),
    ({"requested": ("Route", "IAM action")}, "0 tables of the tag routes' requests"),
    ({"types": TYPES + table(("Request", "IAM action"), "")}, "2 tables of the tag routes' requests"),
    ({"requests": (*REQUESTS[:2], ("GET /&lt;type&gt;/{id}/tags", "the list action"))},
     "the action 'the list action'"),
    ({"requests": (*REQUESTS[:2], ("GET /&lt;type&gt;/{id}/tags", "bedrock:TagResource"))},
     r"of the actions \['bedrock:TagResource', 'bedrock:UntagResource', 'bedrock:TagResource'\]"),
    ({"requests": (*REQUESTS, ("GET /&lt;type&gt;/{id}/tags", "bedrock:GetResourceTags"))}, "the routes of 2 requests"),
    # A request of the table whose routes no row of the API reference gives, of a sentence's action or another.
    ({"requests": (*REQUESTS, ("PUT /&lt;type&gt;/{id}/tags", "bedrock:TagResource"))},
     r"the tag requests \['PUT /<type>/\{id\}/tags'\], whose routes no row"),
    ({"requests": (*REQUESTS, ("GET /&lt;type&gt;/{id}/labels", "bedrock:GetResourceLabels"))},
     "whose routes no row"),
])
def test_pages_whose_wording_changed_are_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(**changed).__getitem__)


def test_the_default_project_is_read_from_the_responses_api_page():
    reworded = {**pages(), f.RESPONSES: responses.page(project=responses.PROJECT.replace("is accepted only as",
                                                                                         "takes"))}
    with pytest.raises(ValueError, match="project header"):
        f.build(reworded.__getitem__)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages().__getitem__)
    assert not f.stale(vendored, pages())
    assert f.stale(vendored, pages(actions={**ACTIONS, "GetAnthropicAgent": "read an Anthropic managed agent"}))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, pages())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_pages(tmp_path, monkeypatch, capsys):
    pages_now = pages()
    output = tmp_path / "bedrock-managed-agents-routes.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages_now.__getitem__) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["authorized"]["routes"][1]["action"] == \
        "bedrock:CreateAnthropicAgent"
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 0
    # The default project has another ID.
    pages_now[f.RESPONSES] = responses.page(project=responses.PROJECT.replace('<code class="code">default</code>',
                                                                              "primary"))
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Claude Managed Agents API reference" in capsys.readouterr().err
