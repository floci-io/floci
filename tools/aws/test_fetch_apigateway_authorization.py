#!/usr/bin/env python3
"""Tests for fetch_apigateway_authorization.py, on pages in the Service Authorization Reference's and the API Gateway
Developer Guide's markup."""
from __future__ import annotations

import pytest

import fetch_apigateway_authorization as f

V1, V2 = (entry["page"] for entry in f.ACTION_PAGES)


def action_row(prefix: str, action: str, description: str) -> str:
    return (f'<tr>\n<td rowspan="2" tabindex="-1">\n<p>\n<span id="{prefix}-action-{action}"></span>\n'
            f'<a href="https://docs.aws.amazon.com/apigateway/latest/api/API_Operations.html">{action}</a>\n</p>\n'
            f'</td>\n<td rowspan="2" tabindex="-1"><p>{description}</p></td>\n'
            f'<td tabindex="-1"><p><a href="#{prefix}-resource-DomainName">DomainName</a></p></td>\n</tr>')


# The operations table names actions too, by link, never by the span an action's own row has.
OPERATION_ROW = ('<tr><td rowspan="4" tabindex="-1"><p><span id="list_apigateway-operation-CreateDomainName"></span>'
                 'CreateDomainName</p></td><td tabindex="-1"><p><a href="#list_apigateway-action-POST">apigateway:POST'
                 '</a></p></td><td tabindex="-1"><p></p></td></tr>')
V1_PAGE = ('<table>' + action_row("list_apigateway", "AddCertificateToDomain",
                                  "Grants permission to add certificates for mutual TLS authentication to a domain "
                                  "name. This is an additional authorization control for managing the DomainName "
                                  "resource due to the sensitive nature of mTLS")
           + action_row("list_apigateway", "PATCH", "Grants permission to update a particular resource")
           + '</table><table>' + OPERATION_ROW + '</table>')
V2_PAGE = '<table>' + action_row("list_apigatewayv2", "CreateAccessAssociation",
                                 "Grants permission to create an access association") + '</table>'
TAGGING_PAGE = ('<div id="main-col-body"><p>To get the tags for a resource, the user must have <code class="code">GET'
                '</code> permissions for that resource. To update the tags for a resource, the user must have \n'
                '        <code class="code">PATCH</code> permissions for that resource.</p></div>')
POLICY_PAGE = ('<div id="main-col-body"><h1 class="topictitle" id="openapi-extensions-policy">'
               'x-amazon-apigateway-policy</h1><div class="awsdocs-page-header-container"></div><p>Specifies a '
               'resource policy for a REST API. To learn more about resource\n            policies, see '
               '<a href="./a.html">Control access</a>.</p>'
               '<h2 id="openapi-extensions-policy-example">Example</h2><pre class="programlisting"><div '
               'class="code-btn-container"></div><code class="nohighlight">"x-amazon-apigateway-policy": <span>{</span>'
               '\n    "Version": "2012-10-17"</code></pre></div>')
PAGES = {V1: V1_PAGE, V2: V2_PAGE, f.TAGGING_PAGE: TAGGING_PAGE, f.POLICY_PAGE: POLICY_PAGE}


def test_every_action_of_both_pages_is_copied_with_its_description_and_its_client():
    built = f.build(lambda url: PAGES[url])
    assert [(action["model"], action["action"]) for action in built["actions"]] == [
        ("apigateway", "AddCertificateToDomain"), ("apigateway", "PATCH"),
        ("apigatewayv2", "CreateAccessAssociation")]
    assert built["actions"][0]["description"].startswith("Grants permission to add certificates for mutual TLS "
                                                         "authentication to a domain name.")
    assert [action["page"] for action in built["actions"]] == [V1, V1, V2]


def test_the_tagging_sentence_and_the_policy_extension_are_copied_as_they_stand():
    built = f.build(lambda url: PAGES[url])
    assert built["tagging"] == {"page": f.TAGGING_PAGE, "action": "PATCH", "sentence": "To update the tags for a "
                                "resource, the user must have PATCH permissions for that resource."}
    assert built["policy"] == {"page": f.POLICY_PAGE, "extension": "x-amazon-apigateway-policy",
                               "description": "Specifies a resource policy for a REST API. To learn more about "
                                              "resource policies, see Control access .",
                               "example": '"x-amazon-apigateway-policy":'}


@pytest.mark.parametrize("url, page, message", [
    (V1, "<table></table>", "lists no action"),
    (V1, V1_PAGE + action_row("list_apigateway", "PATCH", "Again"), "lists an action twice"),
    (V1, action_row("list_apigateway", "PATCH", ""), "lists no action"),
    (f.TAGGING_PAGE, '<div id="main-col-body"><p>Tags need permissions.</p></div>', "updating a resource's tags"),
    (f.POLICY_PAGE, '<div id="main-col-body"><h1>Policies</h1></div>', "resource policy"),
    (f.POLICY_PAGE, POLICY_PAGE.replace('"x-amazon-apigateway-policy":', '{"x-amazon-apigateway-policy":'),
     "as a key of the definition"),
])
def test_a_page_whose_layout_changed_fails_the_fetch(url, page, message):
    with pytest.raises(ValueError, match=message):
        f.build(lambda each: page if each == url else PAGES[each])


def test_the_vendored_file_is_stale_only_where_the_pages_now_say_something_else():
    built = f.build(lambda url: PAGES[url])
    assert not f.stale({**built, "_source": {"retrieved": "2000-01-01"}}, PAGES)
    assert f.stale({**built, "tagging": {**built["tagging"], "action": "PUT"}}, PAGES)


def test_each_page_is_fetched_once():
    fetched: list[str] = []
    (pages,) = f.fetch_all(lambda url: fetched.append(url) or PAGES[url])
    assert sorted(fetched) == sorted(PAGES) and pages == PAGES
