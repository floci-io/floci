#!/usr/bin/env python3
"""Tests for fetch_apigateway_invoke_permissions.py, on pages in the Amazon API Gateway developer guide's markup."""
from __future__ import annotations

import pytest

import fetch_apigateway_invoke_permissions as f

AUTHENTICATED = ("To allow an API caller to invoke the API or refresh its caching, you must create IAM policies that\n"
                 "        permit a specified API caller to invoke the API method for which user authentication is\n"
                 '        enabled. The API developer sets the method\'s <code class="code">authorizationType</code> '
                 'property to <code class="code">AWS_IAM</code> to require that the caller submit the user\'s '
                 "credentials to be authenticated. Then, you attach the policy to a user, role, or group.")
ACTIONS = ('The IAM <code class="code">Action</code> element contains the required API Gateway API executing actions.'
           ' These actions include <code class="code">execute-api:Invoke</code> or '
           '<code class="code">execute-api:InvalidateCache</code>, where <code class="code">execute-api</code> '
           "designates the underlying API execution component of API Gateway.")
# The page breaks each item's words over lines.
BREAK = "\n                            "
FORMAT_ITEMS = [f"<b>*</b>, which represents all of the following{BREAK}actions.",
                f"<b>Invoke</b>, used to invoke an API upon a client{BREAK}request.",
                f"<b>InvalidateCache</b>, used to invalidate API cache{BREAK}upon a client request."]
ROUTE = ("When IAM authorization is enabled, clients must use SigV4. API Gateway invokes your API route only if the "
         'client has\n            <code class="code">execute-api</code> permission for the route.')
NO_POLICY = "Resource policies aren't currently supported for HTTP APIs."


def page(content: str) -> str:
    """A guide page: its navigation, which names the sections too, then its own content."""
    return ('<div id="left-column"><a href="#api-gateway-control-access-iam-permissions-model-for-calling-api">x</a>'
            f'</div><div id="main-col-body">{content}<div class="prev-next">next</div>')


def rest_page(paragraphs: list[str] | None = None, section_id: str =
              "api-gateway-control-access-iam-permissions-model-for-calling-api") -> str:
    said = [AUTHENTICATED, ACTIONS] if paragraphs is None else paragraphs
    return page('<h2 id="api-gateway-control-access-iam-permissions-model-for-managing-api">Managing</h2>'
                f"<p>{ACTIONS}</p>"
                f'<h2 id="{section_id}">API Gateway permissions model for invoking an API</h2>'
                + "".join(f"<p>{paragraph}</p>" for paragraph in said)
                + '<h2 id="next">Next</h2><p>Something else.</p>')


def format_page(entries: list[str] | None = None) -> str:
    listed = FORMAT_ITEMS if entries is None else entries
    return page('<h3 id="api-gateway-iam-policy-action-format-for-executing-api">Action format</h3>'
                '<p>where action is an available API-executing action:</p><div class="itemizedlist">'
                '<ul class="itemizedlist">'
                + "".join(f'<li class="listitem">\n<p>{entry}</p>\n</li>' for entry in listed)
                + '</ul></div><h3 id="api-gateway-iam-policy-resource-format-for-executing-api">Resource format</h3>'
                '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>A stage.</p></li></ul>'
                "</div>")


def http_page(paragraphs: list[str] | None = None) -> str:
    said = [ROUTE, NO_POLICY] if paragraphs is None else paragraphs
    return page("".join(f"<p>{paragraph}</p>" for paragraph in said))


def test_the_rest_permissions_model_is_copied_with_its_verb_its_authorization_type_and_its_actions():
    assert f.build(rest_page(), format_page(), http_page())["rest"] == {
        "page": f.REST_PAGE,
        "paragraph": "To allow an API caller to invoke the API or refresh its caching, you must create IAM policies "
                     "that permit a specified API caller to invoke the API method for which user authentication is "
                     "enabled. The API developer sets the method's authorizationType property to AWS_IAM to require "
                     "that the caller submit the user's credentials to be authenticated. Then, you attach the policy "
                     "to a user, role, or group.",
        "verb": "invoke",
        "authorizationType": "AWS_IAM",
        "actionsParagraph": "The IAM Action element contains the required API Gateway API executing actions. These "
                            "actions include execute-api:Invoke or execute-api:InvalidateCache, where execute-api "
                            "designates the underlying API execution component of API Gateway.",
        "actions": ["execute-api:Invoke", "execute-api:InvalidateCache"]}


def test_every_action_the_format_lists_is_copied_with_its_use():
    assert f.build(rest_page(), format_page(), http_page())["actionFormat"] == {"page": f.FORMAT_PAGE, "actions": [
        {"action": "*", "use": "which represents all of the following actions."},
        {"action": "Invoke", "use": "used to invoke an API upon a client request."},
        {"action": "InvalidateCache", "use": "used to invalidate API cache upon a client request."}]}


def test_an_item_whose_tag_changed_is_still_read():
    listed = f.build(rest_page(), format_page(), http_page())["actionFormat"]
    changed = format_page().replace('<li class="listitem">\n<p><b>InvalidateCache',
                                    '<li class="listitem new" id="cache">\n<p><b>InvalidateCache')
    assert changed != format_page()
    assert f.build(rest_page(), changed, http_page())["actionFormat"] == listed


def test_the_http_route_sentence_is_copied_with_its_namespace_and_the_note_on_policies():
    built = f.build(rest_page(), format_page(), http_page())
    assert built["http"] == {
        "page": f.HTTP_PAGE,
        "sentence": "API Gateway invokes your API route only if the client has execute-api permission for the route.",
        "namespace": "execute-api",
        "resourcePolicies": NO_POLICY}
    assert built["_source"]["pages"] == [f.REST_PAGE, f.FORMAT_PAGE, f.HTTP_PAGE]


@pytest.mark.parametrize(("changed", "message"), [
    ((rest_page(section_id="moved"), format_page(), http_page()), "has no section on invoking an API"),
    ((rest_page([ACTIONS]), format_page(), http_page()),
     "the paragraph on invoking a method under user authentication 0 times"),
    ((rest_page([AUTHENTICATED, AUTHENTICATED, ACTIONS]), format_page(), http_page()),
     "the paragraph on invoking a method under user authentication 2 times"),
    # The actions read only up to a list the pattern does not know: no match, rather than fewer actions.
    ((rest_page([AUTHENTICATED, ACTIONS.replace("</code> or ", "</code>, execute-api:ManageConnections, or ")]),
      format_page(), http_page()), "the paragraph naming a policy's actions 0 times"),
    ((rest_page(), page("<p>No list.</p>"), http_page()), "has no list of the actions' format"),
    ((rest_page(), format_page([*FORMAT_ITEMS, "<b>Connect</b> lets a client connect."]), http_page()),
     "lists an action as 'Connect lets a client connect.', which gives no action and use"),
    ((rest_page(), format_page(FORMAT_ITEMS[:1]), http_page()), "lists no action"),
    ((rest_page(), format_page().replace("</li></ul>", "</ul>"), http_page()), "in an item it does not close"),
    ((rest_page(), format_page(), http_page([NO_POLICY])), "the sentence naming a route's permission 0 times"),
    ((rest_page(), format_page(), http_page([ROUTE])), "the note on resource policies 0 times"),
])
def test_a_page_whose_layout_or_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(*changed)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(rest_page(), format_page(), http_page())
    assert not f.stale(vendored, rest_page(), format_page(), http_page())
    assert f.stale(vendored, rest_page(), format_page(FORMAT_ITEMS[:2]), http_page())
    assert f.stale(vendored, rest_page(), format_page(),
                   http_page([ROUTE.replace("execute-api", "apigateway"), NO_POLICY]))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, rest_page(), format_page(), http_page())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_guide(tmp_path, monkeypatch, capsys):
    served = {f.REST_PAGE: rest_page(), f.FORMAT_PAGE: format_page(), f.HTTP_PAGE: http_page()}
    output = tmp_path / "apigateway-invoke-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    served[f.FORMAT_PAGE] = format_page(FORMAT_ITEMS[:2])
    assert f.main(["--verify"], fetch=served.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon API Gateway developer guide" in capsys.readouterr().err
