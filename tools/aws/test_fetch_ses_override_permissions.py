#!/usr/bin/env python3
"""Tests for fetch_ses_override_permissions.py, on a page in the Amazon SES developer guide's markup."""
from __future__ import annotations

import pytest

import fetch_ses_override_permissions as f

PARAMETER = ('<p>Configuration overrides let you change selected settings for a single email sending request. You '
             'specify them in the\n                <code class="code">ConfigurationOverrides</code> parameter of the '
             '<code class="code">SendEmail</code> and\n                <code class="code">SendBulkEmail</code> '
             'operations. An override applies only to the messages in the request that contains it.</p>')
MEMBERS = ('<p>A configuration override is a set of values that take precedence. Each member of the\n'
           '                <code class="code">ConfigurationOverrides</code> parameter is a category of settings that '
           'you can\n            override. You include only the categories that you want to change.</p>')
TABLE = ('<div class="table-container"><div class="table-contents"><table id="d0e1"><thead>\n<tr>\n'
         '<th>Category</th>\n<th>Settings that you can override</th>\n</tr>\n</thead>\n<tr>\n'
         '<td tabindex="-1"><code class="code">Tracking</code></td>\n<td tabindex="-1">\n'
         '<p>Open and click tracking for the messages in the request, through\n the <code class="code">'
         'OpenTrackingEnabled</code> and\n <code class="code">ClickTrackingEnabled</code> settings.</p>\n</td>\n'
         '</tr>\n</table></div></div>')
OWN = ('<p>Permission to send the email, such as <code class="code">ses:SendEmail</code> or\n'
       '                        <code class="code">ses:SendBulkEmail</code> on the identity and configuration set that '
       'the\n                    request uses.</p>')
ANYWHERE = ('<p>Permission for the <code class="code">ses:ApplyTrackingConfigurationOverrides</code> action.\n'
            '                    This action has no SES resource of its own, so you must grant it on\n'
            '                        <code class="code">"Resource": "*"</code>.</p>')
KEYS_LIST = ('<p><code class="code">ses:OpenTrackingEnabled</code></p>',
             '<p><code class="code">ses:ClickTrackingEnabled</code></p>')


def listed(*items: str) -> str:
    return ('\n        <div class="itemizedlist">\n        <ul class="itemizedlist">'
            + "".join(f'<li class="listitem">\n                {item}\n            </li>' for item in items)
            + "</ul></div>")


def requires(*items: str) -> str:
    return ('<p>Because a tracking override changes tracking behavior at send time, SES\n            authorizes it '
            'separately from the send itself. A request that contains a\n                <code class="code">'
            'Tracking</code> override requires both of the following:</p>' + listed(*(items or (OWN, ANYWHERE))))


def keys(*items: str) -> str:
    return ('<p>To allow some tracking overrides but not others, use the following condition keys\n'
            '                with the <code class="code">ses:ApplyTrackingConfigurationOverrides</code> action. Each key'
            '\n                carries the value that the request supplied.</p>' + listed(*(items or KEYS_LIST)))


def page(*parts: str) -> str:
    return ('<html><body><nav>Amazon SES</nav><div id="main-col-body">' + "".join(parts)
            + '</div><div id="js_error_message"></div></body></html>')


def served(*parts: str):
    return {f.PAGE: page(*(parts or (PARAMETER, MEMBERS, TABLE, requires(), keys())))}.__getitem__


def test_each_sentence_row_requirement_and_key_list_is_copied_with_what_it_names():
    built = f.build(served())
    assert built["_source"]["page"] == f.PAGE
    assert built["_source"]["fetcher"] == "tools/aws/fetch_ses_override_permissions.py"
    assert built["parameter"] == {
        "sentence": "You specify them in the ConfigurationOverrides parameter of the SendEmail and SendBulkEmail "
                    "operations.",
        "parameter": "ConfigurationOverrides", "operations": ["SendEmail", "SendBulkEmail"]}
    assert built["members"] == {
        "sentence": "Each member of the ConfigurationOverrides parameter is a category of settings that you can "
                    "override.",
        "parameter": "ConfigurationOverrides"}
    assert built["categories"] == [{
        "category": "Tracking",
        "words": "Open and click tracking for the messages in the request, through the OpenTrackingEnabled and "
                 "ClickTrackingEnabled settings.",
        "settings": ["OpenTrackingEnabled", "ClickTrackingEnabled"]}]
    assert built["requirements"] == [{
        "sentence": "A request that contains a Tracking override requires both of the following:",
        "category": "Tracking",
        "items": ["Permission to send the email, such as ses:SendEmail or ses:SendBulkEmail on the identity and "
                  "configuration set that the request uses.",
                  'Permission for the ses:ApplyTrackingConfigurationOverrides action. This action has no SES resource '
                  'of its own, so you must grant it on "Resource": "*".'],
        "own": ["ses:SendEmail", "ses:SendBulkEmail"],
        "on": ["identity", "configuration-set"],
        "action": "ses:ApplyTrackingConfigurationOverrides"}]
    assert built["conditionKeys"] == [{
        "sentence": "To allow some tracking overrides but not others, use the following condition keys with the "
                    "ses:ApplyTrackingConfigurationOverrides action. Each key carries the value that the request "
                    "supplied.",
        "action": "ses:ApplyTrackingConfigurationOverrides",
        "keys": ["ses:OpenTrackingEnabled", "ses:ClickTrackingEnabled"]}]


def test_every_requirement_and_key_list_of_the_page_is_copied():
    second = requires().replace("Tracking</code> override", "Delivery</code> override").replace(
        "ApplyTrackingConfigurationOverrides", "ApplyDeliveryConfigurationOverrides")
    built = f.build(served(PARAMETER, MEMBERS, TABLE, requires(), keys(), second,
                           keys().replace("ApplyTracking", "ApplyDelivery")))
    assert [each["category"] for each in built["requirements"]] == ["Tracking", "Delivery"]
    assert [each["action"] for each in built["conditionKeys"]] == ["ses:ApplyTrackingConfigurationOverrides",
                                                                    "ses:ApplyDeliveryConfigurationOverrides"]


@pytest.mark.parametrize("parts, message", [
    ((MEMBERS, TABLE, requires(), keys()), "sentences saying where a request carries overrides"),
    ((PARAMETER, PARAMETER, MEMBERS, TABLE, requires(), keys()), "2 sentences saying where a request carries"),
    ((PARAMETER, TABLE, requires(), keys()), "what each member of the overrides parameter is"),
    ((PARAMETER, MEMBERS, TABLE.replace("Settings that you can override", "Settings"), requires(), keys()),
     "has no table"),
    ((PARAMETER, MEMBERS, TABLE.replace(" settings.", "."), requires(), keys()), "names no settings"),
    ((PARAMETER, MEMBERS, TABLE, keys()), "says no request containing an override requires"),
    ((PARAMETER, MEMBERS, TABLE, requires(OWN), keys()), "not the send's own permission"),
    ((PARAMETER, MEMBERS, TABLE, requires(OWN, ANYWHERE, ANYWHERE), keys()), "not the send's own permission"),
    ((PARAMETER, MEMBERS, TABLE, requires(OWN, ANYWHERE.replace('"Resource": "*"', "the configuration set")),
      keys()), "not the send's own permission"),
    ((PARAMETER, MEMBERS, TABLE, requires(OWN.replace("identity and configuration set", "identity"), ANYWHERE),
      keys()), "not the send's own permission"),
    ((PARAMETER, MEMBERS, TABLE, requires(), keys(KEYS_LIST[0], "<p>Any tracking setting</p>")),
     "not condition keys"),
    ((PARAMETER, MEMBERS, TABLE, requires()), "names no condition keys"),
])
def test_a_page_whose_wording_changed_is_refused(parts, message):
    with pytest.raises(ValueError, match=message):
        f.build(served(*parts))


def test_a_page_without_its_main_column_is_refused():
    with pytest.raises(ValueError, match="has no main column"):
        f.build({f.PAGE: "<html><body>" + PARAMETER + "</body></html>"}.__getitem__)


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, served())
    assert f.stale(vendored, served(PARAMETER, MEMBERS, TABLE, requires(), keys(KEYS_LIST[0])))
    assert f.stale(vendored, served(PARAMETER.replace(" and\n", ", SendRawEmail, and\n"), MEMBERS, TABLE,
                                    requires(), keys()))
    # The date it was read on alone is no change.
    assert not f.stale({**vendored, "_source": {**vendored["_source"], "retrieved": "2000-01-01"}}, served())
