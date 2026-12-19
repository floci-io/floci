#!/usr/bin/env python3
"""Tests for fetch_bedrock_responses_routes.py, on a page in the Amazon Bedrock user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_responses_routes as f
import vendored_sources

BASE = ('<p>Set your base URL to\n    <code class="code">https://bedrock-runtime.'
        '<code class="replaceable">region</code>.amazonaws.com/openai/v1</code>.\n'
        '    The API is served on the following paths:</p>')
ROUTES = (
    '<code class="code">POST /openai/v1/responses</code> – create a response.',
    '<code class="code">GET /openai/v1/responses/<span>{</span>id}</code> – retrieve a stored response.',
    '<code class="code">POST /openai/v1/responses/<span>{</span>id}/cancel</code> – cancel a response that is still '
    'in progress.',
    '<code class="code">DELETE /openai/v1/responses/<span>{</span>id}</code> – delete a stored response.',
)
PERMISSIONS = ('<p>Creating a response authorizes two resources: <code class="code">bedrock:InvokeModel</code> (or\n'
               '    <code class="code">bedrock:InvokeModelWithResponseStream</code>) on the inference target, as any\n'
               '    inference request does, and <code class="code">bedrock:InvokeModel</code> on your account\'s '
               'default\n    project. Retrieving, canceling, and deleting a stored response authorize\n'
               '    <code class="code">bedrock:GetInvoke</code>, <code class="code">bedrock:CancelInvoke</code>, and\n'
               '    <code class="code">bedrock:DeleteInvoke</code> respectively, each on the project. Individual\n'
               '    response IDs are not IAM resources.</p>')
PROJECT = ('Only the default project is supported. The <code class="code">OpenAI-Project</code> header is accepted '
           'only as <code class="code">default</code> or as your own default project ARN; any other value is '
           'rejected. See <a href="#responses-api-projects">Projects</a>.')
STORED = [("GET", "/openai/v1/responses/{id}", "bedrock:GetInvoke"),
          ("POST", "/openai/v1/responses/{id}/cancel", "bedrock:CancelInvoke"),
          ("DELETE", "/openai/v1/responses/{id}", "bedrock:DeleteInvoke")]


def items(*said: str) -> str:
    return ('<div class="itemizedlist">\n<ul class="itemizedlist">'
            + "".join(f'<li class="listitem"><p>{each}</p></li>' for each in said) + "</ul></div>")


def page(base: str = BASE, routes: tuple[str, ...] = ROUTES, permissions: str = PERMISSIONS,
         project: str = PROJECT) -> str:
    return ("<html><body><p><b>Base URL and paths</b></p>" + base + items(*routes)
            + "<p><b>Permissions</b></p>" + permissions + "<p><b>Behavior differences</b></p>"
            + items("Requests are always synchronous.", project) + "</body></html>")


def test_the_routes_and_the_action_each_stored_response_route_is_authorized_as_are_copied():
    built = f.build({f.PAGE: page()}.__getitem__)
    assert built["endpoint"] == {
        "sentence": "Set your base URL to https://bedrock-runtime.region.amazonaws.com/openai/v1.",
        "endpointPrefix": "bedrock-runtime", "path": "/openai/v1"}
    assert [(route["method"], route["path"]) for route in built["routes"]] == [
        ("POST", "/openai/v1/responses"), *[(method, path) for method, path, _ in STORED]]
    assert built["routes"][2]["said"] == "cancel a response that is still in progress."
    assert built["authorized"]["on"] == "project"
    assert [(route["method"], route["path"], route["action"]) for route in built["authorized"]["routes"]] == STORED
    assert built["authorized"]["sentence"].startswith("Retrieving, canceling, and deleting a stored response")
    # The route creating a response authorizes other resources than the project, so it is paired with no action.
    assert built["project"] == {"sentences": [
        "Only the default project is supported.",
        "The OpenAI-Project header is accepted only as default or as your own default project ARN; any other value is "
        "rejected."], "id": "default"}


@pytest.mark.parametrize(("changed", "message"), [
    ({"base": BASE.replace("Set your base URL to", "Point your client at")}, "base URLs"),
    ({"routes": (*ROUTES[:1], ROUTES[1].replace(" – retrieve", ": retrieve"), *ROUTES[2:])}, "in a wording"),
    ({"routes": (*ROUTES[:1], ROUTES[1].replace("/openai/v1/", "/v1/"), *ROUTES[2:])}, "outside /openai/v1"),
    ({"routes": ()}, "lists no route"),
    ({"permissions": PERMISSIONS.replace("respectively, each on", "each on")}, "authorizing the stored-response"),
    ({"permissions": PERMISSIONS.replace("on your account's default\n    project", "on the project")},
     "account's default one"),
    ({"permissions": PERMISSIONS.replace("Retrieving, canceling, and deleting", "Retrieving and deleting")},
     "2 routes and 3 actions"),
    # A verb no route's item starts with, and one two routes' items start with.
    ({"permissions": PERMISSIONS.replace("Retrieving,", "Reading,")}, "which 0 of its routes do"),
    ({"routes": (*ROUTES[:3], ROUTES[1].replace("GET", "PUT"))}, "which 2 of its routes do"),
    ({"project": PROJECT.replace("Only the default project is supported.", "Projects are supported.")},
     "only the default project"),
    ({"project": PROJECT.replace("is accepted only as", "takes")}, "project header"),
])
def test_a_page_whose_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build({f.PAGE: page(**changed)}.__getitem__)


def test_a_stored_response_route_authorized_in_other_words_is_refused():
    reworded = PERMISSIONS.replace("Individual\n    response IDs", "Canceling a stored response authorizes "
                                   "bedrock:StopInvoke. Individual response IDs")
    with pytest.raises(ValueError, match="in a wording this script does not read"):
        f.build({f.PAGE: page(permissions=reworded)}.__getitem__)


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build({f.PAGE: page()}.__getitem__)
    assert not f.stale(vendored, {f.PAGE: page()})
    assert f.stale(vendored, {f.PAGE: page(permissions=PERMISSIONS.replace("bedrock:GetInvoke",
                                                                           "bedrock:GetResponse"))})
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, {f.PAGE: page()})


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_page(tmp_path, monkeypatch, capsys):
    pages_now = {f.PAGE: page()}
    output = tmp_path / "bedrock-responses-routes.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages_now.__getitem__) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["authorized"]["routes"][0]["action"] == "bedrock:GetInvoke"
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 0
    # The endpoint takes a project of another ID.
    pages_now[f.PAGE] = page(project=PROJECT.replace('<code class="code">default</code>', "primary"))
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon Bedrock user guide" in capsys.readouterr().err
