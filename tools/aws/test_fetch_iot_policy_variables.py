#!/usr/bin/env python3
"""Tests for fetch_iot_policy_variables.py, on pages in the IoT developer guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_iot_policy_variables as f


def items(*bodies: str) -> str:
    """An itemized list as the guide lays one out."""
    return ('<div class="itemizedlist">\n <ul class="itemizedlist">'
            + "".join(f'<li class="listitem">\n {body}\n </li>' for body in bodies) + "</ul></div>")


BASIC = ('<html><body><p>AWS IoT Core defines the following basic policy variables:</p>'
         + items('<p><code class="code">aws:SourceIp</code>: The IP address of the client connected to\n the AWS IoT '
                 'Core message broker.</p>',
                 '<p><code class="code">iot:ClientId</code>: The client ID used to connect to the\n AWS IoT Core '
                 'message broker.</p>',
                 '<p><code class="code">iot:DomainName</code>: The domain name of the client connected\n to AWS IoT '
                 'Core.</p>')
         + "</body></html>")
ATTACHED = ('<p><code class="code">iot:Connection.Thing.IsAttached: ["true"]</code> enforces that only the devices '
            'that are both registered.This variable has values <code class="code">true</code> or\n <code '
            'class="code">false</code> indicating that the connecting thing is attached\n to the certificate or Amazon '
            'Cognito identity in the registry using <a href="https://docs.aws.amazon.com/iot/latest/apireference/'
            'API_AttachThingPrincipal.html">AttachThingPrincipal</a> API. Thing name is taken as client Id.\n </p>')
THING = ('<html><body><ul><li><p>If non-exclusive thing association is in place, when you\'re replacing thing names with '
         'thing policy variables, the value of <code class="code">clientId</code> in the MQTT connect message or the '
         'TLS connection must exactly match the\n thing name.</p></li></ul>'
         '<p>The following thing policy variables are available:</p>'
         + items('<p><code class="code">iot:Connection.Thing.ThingName</code></p>\n <p>This resolves to the name of the '
                 'thing.</p>',
                 '<p><code class="code">iot:Connection.Thing.Attributes[<code class="replaceable">attributeName</code>]'
                 '</code></p>\n <p>This resolves to the value of the specified attribute.</p>',
                 '<p><code class="code">iot:Connection.Thing.IsAttached</code></p>\n ' + ATTACHED)
         + "</body></html>")
EVENT = ('<html><body><p> When AWS IoT Core invokes your authorizer, it triggers the associated Lambda.</p>'
         '<pre class="programlisting"><div class="code-btn-container"></div><code class="json "><span>{</span>\n'
         '    "token" :"aToken",\n'
         '    "protocolData": <span>{</span>\n'
         '        "tls" : <span>{</span>\n'
         '            "serverName": "serverName" // The server name indication (SNI) <code class="code">host_name'
         '</code> string.\n'
         '        },\n'
         '        "http": <span>{</span>\n'
         '            "headers": <span>{</span>\n'
         '                "#<span>{</span>name}": "#<span>{</span>value}"\n'
         '            },\n'
         '            "queryString": "?#<span>{</span>name}=#<span>{</span>value}"\n'
         '        },\n'
         '        "mqtt": <span>{</span>\n'
         '            "username": "myUserName",\n'
         '            "clientId": "myClientId" // Included in the event only when the device sends the value.\n'
         '        }\n'
         '    },\n'
         '    "connectionMetadata": <span>{</span>\n'
         '        "id": UUID // The connection ID.\n'
         '    },\n'
         '}</code></pre></body></html>')
DOMAIN = ('<html><body><p>AWS IoT Core uses SNI to apply domain configurations. They also must pass a server name that '
          'is identical to the domain name that you specify in the domain configuration. To test this service, use '
          'the SDKs.</p></body></html>')
REGISTRY = ('<html><body><p>You can use this function to dynamically access and utilize thing registry information '
            '(including attributes, thing types, and group memberships) by calling <code class="code">DescribeThing'
            '</code> and <code class="code">ListThingGroupsForThing</code> APIs directly within AWS IoT rules.</p>'
            '</body></html>')
PAGES = {f.BASIC_PAGE: BASIC, f.THING_PAGE: THING, f.EVENT_PAGE: EVENT, f.DOMAIN_PAGE: DOMAIN,
         f.REGISTRY_PAGE: REGISTRY}


def pages(overrides: dict | None = None):
    served = {**PAGES, **(overrides or {})}
    return lambda url: served[url]


def test_each_variable_is_copied_with_what_the_pages_name():
    built = f.build(pages())
    assert built["basic"] == [
        {"variable": "aws:SourceIp", "row": "The IP address of the client connected to the AWS IoT Core message broker."},
        {"variable": "iot:ClientId", "row": "The client ID used to connect to the AWS IoT Core message broker."},
        {"variable": "iot:DomainName", "row": "The domain name of the client connected to AWS IoT Core.",
         "sentence": "AWS IoT Core uses SNI to apply domain configurations. They also must pass a server name that is "
                     "identical to the domain name that you specify in the domain configuration. To test this service, "
                     "use the SDKs.",
         "field": "tls.serverName"}]
    assert [entry["variable"] for entry in built["thing"]] == [
        "iot:Connection.Thing.ThingName", "iot:Connection.Thing.Attributes[attributeName]",
        "iot:Connection.Thing.IsAttached"]
    assert built["thing"][1]["replaceable"] == "attributeName"
    assert built["thing"][2]["operation"] == "AttachThingPrincipal"
    assert built["thingName"]["field"] == "clientId"
    assert built["registry"]["operation"] == "DescribeThing"


def test_the_event_fields_are_the_protocol_data_leaves_with_their_comments():
    assert f.build(pages())["event"] == [
        {"field": "tls.serverName", "comment": "The server name indication (SNI) host_name string."},
        {"field": "http.queryString"},
        {"field": "mqtt.username"},
        {"field": "mqtt.clientId", "comment": "Included in the event only when the device sends the value."}]


def test_a_reworded_basic_list_is_refused():
    with pytest.raises(ValueError, match="has no paragraph saying"):
        f.build(pages({f.BASIC_PAGE: BASIC.replace("defines the following", "has these")}))


def test_a_list_that_does_not_follow_its_paragraph_is_refused():
    moved = THING.replace("are available:</p>", "are available:</p><p>Note.</p>")
    with pytest.raises(ValueError, match="gives no list right after"):
        f.build(pages({f.THING_PAGE: moved}))


def test_an_item_in_other_markup_is_refused():
    added = BASIC.replace("</ul>", '<li><p><code class="code">iot:New</code>: A new variable.</p></li></ul>')
    with pytest.raises(ValueError, match="lists an item after .* in other markup"):
        f.build(pages({f.BASIC_PAGE: added}))


def test_a_thing_page_no_longer_naming_the_attach_call_is_refused():
    with pytest.raises(ValueError, match="which call attaches a thing"):
        f.build(pages({f.THING_PAGE: THING.replace("in the registry using", "in the registry with")}))


def test_a_reworded_thing_name_sentence_is_refused():
    with pytest.raises(ValueError, match="which value of the connection the thing name is"):
        f.build(pages({f.THING_PAGE: THING.replace("must exactly match", "should match")}))


def test_a_domain_sentence_naming_no_event_field_is_refused():
    reworded = EVENT.replace("The server name indication", "The SNI")
    with pytest.raises(ValueError, match="names no one variable and one field"):
        f.build(pages({f.EVENT_PAGE: reworded}))


def test_a_reworded_domain_or_registry_page_is_refused():
    with pytest.raises(ValueError, match="server name a client passes"):
        f.build(pages({f.DOMAIN_PAGE: DOMAIN.replace("identical to", "the same as")}))
    with pytest.raises(ValueError, match="attributes and type"):
        f.build(pages({f.REGISTRY_PAGE: REGISTRY.replace("by calling", "through")}))


def test_an_event_without_protocol_data_is_refused():
    with pytest.raises(ValueError, match="gives no protocolData fields"):
        f.build(pages({f.EVENT_PAGE: EVENT.replace('"protocolData"', '"data"')}))


def test_verify_reports_a_stale_file(tmp_path, monkeypatch, capsys):
    output = tmp_path / "iot-policy-variables.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages()) == 0
    assert f.main(["--verify"], fetch=pages()) == 0
    stale = json.loads(output.read_text())
    stale["thingName"]["field"] = "username"
    output.write_text(json.dumps(stale))
    assert f.main(["--verify"], fetch=pages()) == 1
    assert "no longer says what the pages do" in capsys.readouterr().err
