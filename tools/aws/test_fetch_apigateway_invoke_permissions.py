#!/usr/bin/env python3
"""Tests for fetch_apigateway_invoke_permissions.py, on pages in the Amazon API Gateway developer guide's markup."""
from __future__ import annotations

import re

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
SIMILAR = ('IAM authorization in WebSocket APIs is similar to that for <a href="./x.html">REST\n                APIs</a>, '
           "with the following exceptions:")
WEBSOCKET_ACTIONS = ('<p>The <code class="code">execute-api</code> action supports <code class="code">ManageConnections'
                     '</code> in\n addition to existing actions (<code class="code">Invoke</code>,\n <code class="code">'
                     'InvalidateCache</code>). <code class="code">ManageConnections</code> controls access to\n the '
                     "@connections API.</p>")


def arn(resource: str) -> str:
    """An ARN format as the page writes one in a code block, its copy button first and each placeholder marked."""
    marked = re.sub(r"\{([a-z-]+)\}", r'<code class="replaceable">\1</code>', resource)
    return ('<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
            '<awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli (none)--><code class="nohighlight">'
            f"arn:aws:execute-api:{marked}</code></pre>")


ROUTE_FORMAT = f"<p>WebSocket routes use a different ARN format:</p>\n{arn('{region}:{account-id}:{api-id}/{stage-name}/{route-key}')}"
CONNECTIONS_FORMAT = ("<p>The <code class=\"code\">@connections</code> API uses the same ARN format as REST\n APIs:</p>"
                      + arn("{region}:{account-id}:{api-id}/{stage-name}/POST/@connections"))
WEBSOCKET_ITEMS = [WEBSOCKET_ACTIONS, ROUTE_FORMAT, CONNECTIONS_FORMAT]
SIGNED = ('When you use IAM\n authorization, you must sign requests with <a href="https://x">Signature Version 4\n '
          "(SigV4)</a>.")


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


def websocket_page(items: list[str] | None = None, opening: str = SIMILAR, signed: str = SIGNED) -> str:
    listed = WEBSOCKET_ITEMS if items is None else items
    return page(f'<h1 id="apigateway-websocket-control-access-iam">IAM</h1><p>{opening}</p><div class="itemizedlist">'
                '<ul class="itemizedlist">'
                + "".join(f'<li class="listitem">\n{entry}\n</li>' for entry in listed)
                + '</ul></div><div class="awsdocs-note awsdocs-important"><div class="awsdocs-note-text">'
                f"<p>{signed}</p></div></div><p>For example, you could set up the following policy.</p>")


def pages(**changed: str) -> tuple[str, str, str, str]:
    """The four pages, each as the guide gives it unless `changed` gives another."""
    return (changed.get("rest", rest_page()), changed.get("format", format_page()), changed.get("http", http_page()),
            changed.get("websocket", websocket_page()))


def test_the_rest_permissions_model_is_copied_with_its_verb_its_authorization_type_and_its_actions():
    assert f.build(*pages())["rest"] == {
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
    assert f.build(*pages())["actionFormat"] == {"page": f.FORMAT_PAGE, "actions": [
        {"action": "*", "use": "which represents all of the following actions."},
        {"action": "Invoke", "use": "used to invoke an API upon a client request."},
        {"action": "InvalidateCache", "use": "used to invalidate API cache upon a client request."}]}


def test_an_item_whose_tag_changed_is_still_read():
    listed = f.build(*pages())["actionFormat"]
    changed = format_page().replace('<li class="listitem">\n<p><b>InvalidateCache',
                                    '<li class="listitem new" id="cache">\n<p><b>InvalidateCache')
    assert changed != format_page()
    assert f.build(*pages(format=changed))["actionFormat"] == listed


def test_the_http_route_sentence_is_copied_with_its_namespace_and_the_note_on_policies():
    built = f.build(*pages())
    assert built["http"] == {
        "page": f.HTTP_PAGE,
        "sentence": "API Gateway invokes your API route only if the client has execute-api permission for the route.",
        "namespace": "execute-api",
        "resourcePolicies": NO_POLICY}
    assert built["_source"]["pages"] == [f.REST_PAGE, f.FORMAT_PAGE, f.HTTP_PAGE, f.WEBSOCKET_PAGE]


def test_the_websocket_page_is_copied_with_each_exception_and_its_formats_placeholders():
    assert f.build(*pages())["webSocket"] == {
        "page": f.WEBSOCKET_PAGE,
        "paragraph": "IAM authorization in WebSocket APIs is similar to that for REST APIs, with the following "
                     "exceptions:",
        "like": "REST APIs",
        "actions": {"item": "The execute-api action supports ManageConnections in addition to existing actions "
                            "(Invoke, InvalidateCache). ManageConnections controls access to the @connections API.",
                    "namespace": "execute-api", "added": "ManageConnections", "existing": ["Invoke", "InvalidateCache"]},
        "routeFormat": {"item": "WebSocket routes use a different ARN format:",
                        "format": "arn:aws:execute-api:{region}:{account-id}:{api-id}/{stage-name}/{route-key}"},
        "connectionsFormat": {"item": "The @connections API uses the same ARN format as REST APIs:",
                              "format": "arn:aws:execute-api:{region}:{account-id}:{api-id}/{stage-name}/POST/"
                                        "@connections"},
        "signing": "When you use IAM authorization, you must sign requests with Signature Version 4 (SigV4)."}


def test_the_websocket_exceptions_are_read_in_any_order():
    assert f.build(*pages(websocket=websocket_page(WEBSOCKET_ITEMS[::-1])))["webSocket"] == \
        f.build(*pages())["webSocket"]


@pytest.mark.parametrize(("changed", "message"), [
    (pages(rest=rest_page(section_id="moved")), "has no section on invoking an API"),
    (pages(rest=rest_page([ACTIONS])), "the paragraph on invoking a method under user authentication 0 times"),
    (pages(rest=rest_page([AUTHENTICATED, AUTHENTICATED, ACTIONS])),
     "the paragraph on invoking a method under user authentication 2 times"),
    # The actions read only up to a list the pattern does not know: no match, rather than fewer actions.
    (pages(rest=rest_page([AUTHENTICATED, ACTIONS.replace("</code> or ", "</code>, execute-api:ManageConnections, or ")])),
     "the paragraph naming a policy's actions 0 times"),
    (pages(format=page("<p>No list.</p>")), "has no list of the actions' format"),
    (pages(format=format_page([*FORMAT_ITEMS, "<b>Connect</b> lets a client connect."])),
     "lists an action as 'Connect lets a client connect.', which gives no action and use"),
    (pages(format=format_page(FORMAT_ITEMS[:1])), "lists no action"),
    (pages(format=format_page().replace("</li></ul>", "</ul>")), "in an item it does not close"),
    (pages(http=http_page([NO_POLICY])), "the sentence naming a route's permission 0 times"),
    (pages(http=http_page([ROUTE])), "the note on resource policies 0 times"),
    (pages(websocket=websocket_page(opening="IAM authorization in WebSocket APIs works its own way.")),
     "the opening on IAM authorization 0 times"),
    (pages(websocket=page(f"<p>{SIMILAR}</p><p>{SIGNED}</p>")), "has no list of exceptions"),
    (pages(websocket=websocket_page([*WEBSOCKET_ITEMS, "<p>Routes may be private.</p>"])),
     "lists the exception 'Routes may be private.', which this fetcher does not read"),
    # The existing actions read only in the form given: another is no match, rather than fewer actions.
    (pages(websocket=websocket_page([WEBSOCKET_ACTIONS.replace("</code>,\n", "</code> and\n"), *WEBSOCKET_ITEMS[1:]])),
     "lists the exception 'The execute-api action supports ManageConnections"),
    (pages(websocket=websocket_page([*WEBSOCKET_ITEMS, ROUTE_FORMAT])), "twice"),
    (pages(websocket=websocket_page(WEBSOCKET_ITEMS[:1] + WEBSOCKET_ITEMS[2:])), "lists no exception giving routeFormat"),
    (pages(websocket=websocket_page([WEBSOCKET_ACTIONS, ROUTE_FORMAT.split("\n")[0], CONNECTIONS_FORMAT])),
     "gives an ARN format in 0 blocks"),
    (pages(websocket=websocket_page([WEBSOCKET_ACTIONS, ROUTE_FORMAT + arn("{region}"), CONNECTIONS_FORMAT])),
     "gives an ARN format in 2 blocks"),
    (pages(websocket=websocket_page().replace("</li></ul>", "</ul>")), "in an item it does not close"),
    (pages(websocket=websocket_page(signed="Sign requests.")), "the note on signing 0 times"),
])
def test_a_page_whose_layout_or_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(*changed)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(*pages())
    assert not f.stale(vendored, *pages())
    assert f.stale(vendored, *pages(format=format_page(FORMAT_ITEMS[:2])))
    assert f.stale(vendored, *pages(http=http_page([ROUTE.replace("execute-api", "apigateway"), NO_POLICY])))
    assert f.stale(vendored, *pages(websocket=websocket_page(
        [WEBSOCKET_ACTIONS, ROUTE_FORMAT.replace("route-key", "route-id"), CONNECTIONS_FORMAT])))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, *pages())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_guide(tmp_path, monkeypatch, capsys):
    served = {f.REST_PAGE: rest_page(), f.FORMAT_PAGE: format_page(), f.HTTP_PAGE: http_page(),
              f.WEBSOCKET_PAGE: websocket_page()}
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
