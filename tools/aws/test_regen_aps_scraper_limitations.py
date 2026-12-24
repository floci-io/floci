#!/usr/bin/env python3
"""Tests for regen_aps_scraper_limitations.py, on a page in the AMP user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_aps_scraper_limitations as r

INTERVAL = ('<li class="listitem">\n <p><b>Scrape interval</b> – The scraper\n config can\'t specify a scrape '
            'interval of less than 30 seconds.</p>\n</li>')
TARGETS = ('<li class="listitem">\n <p><b>Targets</b> – Targets in the\n <code class="code">static_config</code> '
           'must be specified as IP addresses.</p>\n</li>')
AUTHORIZATION = ('<li class="listitem">\n <p><b>Authorization</b> – Omit if no authorization is needed. If it is '
                 'needed, the authorization must be\n <code class="code">Bearer</code>, and must point to the file\n '
                 '<code class="code">/var/run/secrets/kubernetes.io/serviceaccount/token</code>. In other words, if '
                 'used, the authorization section must look like the following:</p>\n'
                 '<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" '
                 'title="Copy"><awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli ()-->'
                 '<code class="">    authorization:\n      type: Bearer</code></pre>\n'
                 '<div class="awsdocs-note"><div class="awsdocs-note-title"><awsui-icon name="status-info" '
                 'variant="link"></awsui-icon><div class="awsdocs-block-title">Note</div></div>'
                 '<div class="awsdocs-note-text"><p><code class="code">type: Bearer</code> is the default, so can be '
                 'omitted.</p></div></div>\n</li>')
COLLECTORS = ('<li class="listitem">\n <p><b>Collectors</b> – You can have a maximum of 10 Amazon Managed '
              'Service for Prometheus scrapers per region per account.</p>\n<div class="awsdocs-note">'
              '<div class="awsdocs-note-title"><div class="awsdocs-block-title">Note</div></div>'
              '<div class="awsdocs-note-text"><p>You can request an increase to this limit by requesting a '
              '<a href="https://example">quota increase</a>.</p></div></div>\n</li>')
ENDPOINTS = ('<li class="listitem">\n <p><b>Endpoints per scraper</b> – A scraper can scrape a maximum of 30,000 '
             '<code class="code">/metrics</code> endpoints.</p>\n</li>')
REGION = ('<li class="listitem">\n <p><b>Region</b> – Your EKS cluster, managed scraper, and workspace must all '
          'be in the same AWS Region.</p>\n</li>')


def page(configuration: str = INTERVAL + TARGETS + AUTHORIZATION, scrapers: str = REGION + COLLECTORS + ENDPOINTS,
         lead: str = r.CONFIGURATION_LEAD, limits_id: str = r.LIMITS_ID) -> str:
    return ('<html><body><div id="main-col-body">'
            '<h2 id="AMP-collector-create">Create a scraper</h2><ul class="itemizedlist"><li class="listitem">'
            '<p><b>Other</b> – A list before the section.</p></li></ul>'
            f'<h2 id="{r.CONFIGURATION_ID}">Scraper configuration</h2><p>Sample configuration file</p>'
            '<ul class="itemizedlist"><li class="listitem"><p><b>Before</b> – A list before the sentence.</p></li></ul>'
            f'<p>{lead}</p><div class="itemizedlist"><ul class="itemizedlist">{configuration}</ul></div>'
            '<h2 id="AMP-collector-troubleshoot">Troubleshooting</h2>'
            f'<h2 id="{limits_id}">Scraper limitations</h2><p>There are few limitations to the fully managed '
            'scrapers provided by\n Amazon Managed Service for Prometheus.</p>'
            f'<div class="itemizedlist"><ul class="itemizedlist">{scrapers}</ul></div>'
            '</div><div id="main-col-footer"></div></body></html>')


def test_each_list_after_its_sentence_is_copied_with_its_names_values_code_and_notes():
    document = r.build(page())
    assert document["configuration"] == [
        {"name": "Scrape interval", "text": "The scraper config can't specify a scrape interval of less than 30 "
                                            "seconds.", "code": [], "value": 30},
        {"name": "Targets", "text": "Targets in the static_config must be specified as IP addresses.",
         "code": ["static_config"], "value": None},
        {"name": "Authorization", "text": "Omit if no authorization is needed. If it is needed, the authorization "
                                          "must be Bearer, and must point to the file /var/run/secrets/kubernetes.io/"
                                          "serviceaccount/token. In other words, if used, the authorization section "
                                          "must look like the following:",
         "code": ["Bearer", "/var/run/secrets/kubernetes.io/serviceaccount/token"], "value": None,
         "listing": "    authorization:\n      type: Bearer", "note": "type: Bearer is the default, so can be omitted."},
    ]
    assert document["scrapers"] == [
        {"name": "Region", "text": "Your EKS cluster, managed scraper, and workspace must all be in the same AWS "
                                   "Region.", "code": [], "value": None},
        {"name": "Collectors", "text": "You can have a maximum of 10 Amazon Managed Service for Prometheus scrapers "
                                       "per region per account.", "code": [], "value": 10,
         "note": "You can request an increase to this limit by requesting a quota increase."},
        {"name": "Endpoints per scraper", "text": "A scraper can scrape a maximum of 30,000 /metrics endpoints.",
         "code": ["/metrics"], "value": 30000},
    ]


def test_a_bullet_giving_several_numbers_or_none_has_no_value():
    two = '<li class="listitem"><p><b>Size</b> – Between 1 and 50 megabytes.</p></li>'
    paths = '<li class="listitem"><p><b>Path</b> – Only /v1/metrics and kubernetes.default.svc:443.</p></li>'
    code = ('<li class="listitem"><p><b>Port</b> – At most 5 targets on <code class="code">10250</code>.</p>'
            '</li>')
    document = r.build(page(scrapers=two + paths + code))
    assert [item["value"] for item in document["scrapers"]] == [None, None, 5]


@pytest.mark.parametrize("markup, problem", [
    (page(lead="The following limits apply to collectors:"), "has no list after"),
    (page(limits_id="AMP-collector-limitations"), "has no section AMP-collector-limits:"),
    (page(configuration=""), "lists no limitation after"),
    (page(scrapers='<li class="listitem"><p>Scrapers are limited.</p></li>'), "without a bold name"),
    (page(scrapers='<li class="listitem"><p><b>Region</b> – </p></li>'), "the limitation Region without sentences"),
])
def test_a_reworded_page_is_refused(markup, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(markup)


def test_check_names_what_is_malformed():
    assert r.check(r.build(page())) == []
    assert r.check({}) == ["configuration lists no limitation", "scrapers lists no limitation"]
    document = r.build(page())
    document["scrapers"][1]["value"] = "10"
    document["configuration"].append(dict(document["configuration"][0]))
    del document["configuration"][1]["text"]
    assert r.check(document) == [
        "configuration has a limitation 1 without a name and sentences",
        "configuration names the limitation Scrape interval twice",
        "scrapers has a limitation Collectors whose value is not a number"]
    document = r.build(page())
    document["configuration"][2]["listing"] = {"authorization": {"type": "Bearer"}}
    document["scrapers"][1]["note"] = " "
    assert r.check(document) == [
        "configuration has a limitation Authorization whose example or note is not text",
        "scrapers has a limitation Collectors whose example or note is not text"]


def test_the_command_writes_and_verifies_the_file(tmp_path):
    output = tmp_path / "aps-scraper-limitations.json"
    fetch = lambda url: page()
    assert r.main(["--output", str(output)], fetch=fetch) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["scrapers"][1]["value"] == 10
    assert r.main(["--output", str(output), "--check"]) == 0
    assert r.main(["--output", str(output), "--verify"], fetch=fetch) == 0
    raised = lambda url: page(scrapers=COLLECTORS.replace("10", "20"))
    assert r.main(["--output", str(output), "--verify"], fetch=raised) == 1


def test_stale_compares_the_limitations_only():
    document = r.build(page())
    assert not r.stale(dict(document, _source={"retrieved": "2000-01-01"}), r.build(page()))
    assert r.stale(document, r.build(page(scrapers=REGION + COLLECTORS)))


def test_the_rendered_file_reads_back_as_built():
    document = r.build(page())
    assert json.loads(r.render(document)) == document


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_aps_scraper_limitations.py"
    assert [item["name"] for item in vendored["configuration"]][:1] == ["Scrape interval"]
