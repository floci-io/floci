#!/usr/bin/env python3
"""Tests for fetch_ses_endpoint_conditions.py, on pages in the markup of SES's developer guide and API v2 reference."""
from __future__ import annotations

import pytest

import fetch_ses_endpoint_conditions as f

API = "https://docs.aws.amazon.com/ses/latest/APIReference-V2/API_{}.html"
ROW = ('<tr><td tabindex="-1"><p><code class="code">{key}</code></p></td><td tabindex="-1"><p>{said}</p></td>'
       '<td tabindex="-1"><p>{apis}</p></td></tr>')
ENDPOINT_ROW = {"key": "ses:MultiRegionEndpointId", "said": "Allows you to control what endpoint ID is used when "
                "sending\n email", "apis": "SendEmail, SendBulkEmail"}
ADDRESS_ROWS = [{"key": "ses:Recipients", "said": "Restricts the recipient addresses.", "apis": "SendEmail, SendRawEmail"},
                {"key": "ses:FromAddress", "said": "Restricts the \"From\" address.",
                 "apis": "SendEmail, SendRawEmail, SendBounce"}]
PARAMETER = ("Once you've obtained the Endpoint ID of your Global endpoint, you can update your "
             '<a href="{send}"><code class="code">SendEmail</code></a> or <a href="{bulk}"><code class="code">'
             'SendBulkEmail</code></a>\n API calls to include the Endpoint ID value for the <code class="code">'
             "endpoint-id</code>\n parameter. Here's an example of how to specify the Endpoint ID in a SendEmail API "
             "call using the AWS CLI:")
EXAMPLE = ('The API response will include the value of your Endpoint ID such as,\n <code class="code">"EndpointId": '
           '"abcdef12.g3h"</code>.')


def page(content: str) -> str:
    return f'<html><div id="main-col-body">{content}<div id="js_error_message"></div></html>'


def access(rows: list[dict] | None = None, columns: tuple = ("Condition Key", "Description", "API")) -> str:
    cells = "".join(f"<th><p>{column}</p></th>" for column in columns)
    body = "".join(ROW.format(key=row["key"], said=row["said"], apis=", ".join(
        f'<code class="code">{api}</code>' for api in row["apis"].split(", ")))
        for row in (rows if rows is not None else ADDRESS_ROWS + [ENDPOINT_ROW]))
    return page(f'<table id="d0e1"><thead><tr>{cells}</tr></thead>{body}</table>')


def endpoints(parameter: str = PARAMETER, example: str = EXAMPLE, bulk: str = API.format("SendBulkEmail")) -> str:
    return page(f'<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>{example}</p></li></ul>'
                f"</div><p>{parameter.format(send=API.format('SendEmail'), bulk=bulk)}</p>")


def reference(operation: str, members: tuple = ("FromEmailAddress", "EndpointId", "TenantName")) -> str:
    said = {"FromEmailAddress": "The email address to use as the From address.",
            "EndpointId": "The ID of the multi-region endpoint (global-endpoint).",
            "TenantName": "The name of the tenant.", "EndpointID": "Another member."}
    return "<html>" + "".join(f'<dt id="SES-{operation}-request-{member}"><span>{member}</span></dt><dd><p>'
                              f"{said[member]}</p><p>Type: String</p></dd>" for member in members) + "</html>"


def pages(**replaced) -> dict[str, str]:
    found = {f.ACCESS: access(), f.ENDPOINTS: endpoints(), API.format("SendEmail"): reference("SendEmail"),
             API.format("SendBulkEmail"): reference("SendBulkEmail")}
    found.update(replaced)
    return found


def build(read: dict[str, str]) -> dict:
    return f.build(read.__getitem__)


def test_the_key_of_what_endpoint_id_a_send_uses_is_read_from_the_member_spelled_as_its_parameter():
    built = build(pages())
    assert built["keys"] == [{
        "key": "ses:MultiRegionEndpointId", "words": "endpoint ID", "operations": ["SendBulkEmail", "SendEmail"],
        "member": "EndpointId", "parameter": "endpoint-id",
        "sentence": "Once you've obtained the Endpoint ID of your Global endpoint, you can update your SendEmail or "
                    "SendBulkEmail API calls to include the Endpoint ID value for the endpoint-id parameter.",
        "example": "abcdef12.g3h",
        "memberSentences": {"SendBulkEmail": "The ID of the multi-region endpoint (global-endpoint).",
                            "SendEmail": "The ID of the multi-region endpoint (global-endpoint)."}}]
    assert [row["key"] for row in built["rows"]] == ["ses:Recipients", "ses:FromAddress", "ses:MultiRegionEndpointId"]
    assert built["rows"][2]["apis"] == ["SendEmail", "SendBulkEmail"]


def test_read_all_reads_the_api_reference_page_of_each_api_the_endpoints_page_links():
    read = pages()
    fetched = []

    def fetch(url: str) -> str:
        fetched.append(url)
        return read[url]

    assert set(f.read_all(fetch)) == set(read)
    assert fetched[:2] == [f.ACCESS, f.ENDPOINTS]


def test_a_row_neither_page_reads_is_refused():
    rows = ADDRESS_ROWS + [ENDPOINT_ROW, {"key": "ses:Unknown", "said": "Restricts something else.",
                                          "apis": "SendEmail"}]
    with pytest.raises(ValueError, match="ses:Unknown, which neither"):
        build(pages(**{f.ACCESS: access(rows)}))


def test_a_row_on_other_apis_than_the_parameter_sentence_is_refused():
    rows = ADDRESS_ROWS + [{**ENDPOINT_ROW, "apis": "SendEmail"}]
    with pytest.raises(ValueError, match="their wording changed"):
        build(pages(**{f.ACCESS: access(rows)}))


def test_a_parameter_no_member_is_spelled_as_is_refused():
    read = pages(**{f.ENDPOINTS: endpoints(PARAMETER.replace("endpoint-id</code>", "global-endpoint</code>"))})
    with pytest.raises(ValueError, match="not one member of each API"):
        build(read)


def test_two_members_spelled_as_the_parameter_are_refused():
    read = pages(**{API.format("SendEmail"): reference("SendEmail", ("EndpointId", "EndpointID"))})
    with pytest.raises(ValueError, match="not one member of each API"):
        build(read)


def test_a_sentence_linking_other_apis_than_it_names_is_refused():
    read = pages(**{f.ENDPOINTS: endpoints(bulk=API.format("SendBulkTemplatedEmail"))})
    with pytest.raises(ValueError, match="links"):
        build(read)


def test_a_reworded_parameter_sentence_is_refused():
    read = pages(**{f.ENDPOINTS: endpoints(PARAMETER.replace("to include", "to carry"))})
    with pytest.raises(ValueError, match="0 sentences"):
        build(read)


def test_an_example_of_other_words_is_refused():
    read = pages(**{f.ENDPOINTS: endpoints(example=EXAMPLE.replace("your Endpoint ID", "your Endpoint name"))})
    with pytest.raises(ValueError, match="not of 'Endpoint ID'"):
        build(read)


def test_a_table_of_other_columns_is_refused():
    with pytest.raises(ValueError, match="has no table"):
        build(pages(**{f.ACCESS: access(columns=("Condition Key", "Description"))}))


def test_a_page_without_its_main_column_is_refused():
    with pytest.raises(ValueError, match="no main column"):
        build(pages(**{f.ACCESS: "<html></html>"}))


def test_stale_compares_what_the_pages_give_now():
    read = pages()
    vendored = build(read)

    def fetch(url: str) -> str:
        return read[url]

    assert not f.stale(vendored, read[f.ACCESS], read[f.ENDPOINTS], fetch)
    changed = {**read, API.format("SendEmail"): reference("SendEmail").replace("(global-endpoint)", "(global)")}
    assert f.stale(vendored, changed[f.ACCESS], changed[f.ENDPOINTS], changed.__getitem__)
