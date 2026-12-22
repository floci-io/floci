#!/usr/bin/env python3
"""Tests for regen_aps_default_scraper_configuration.py, on a page in the AMP user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_aps_default_scraper_configuration as r

SAMPLE = ("global:\n   scrape_interval: 30s\nscrape_configs:\n  - job_name: pod_exporter\n"
          "    relabel_configs:\n      - regex: &#39;(.+?)(:\\d+)?&#39;\n        replacement: $1:10249\n")


def page(sample: str = SAMPLE, heading: str = "<p><b>Sample configuration file</b></p>") -> str:
    return ('<html><body><div id="main-col-body"><h2 id="AMP-collector-create">Create a scraper</h2>'
            '<pre class="programlisting"><code class="yaml ">global: {}</code></pre>'
            '<h2 id="AMP-collector-configuration">Scraper configuration</h2><p>Supported configuration</p>'
            f'{heading}<p>The following is a sample YAML configuration file.</p>'
            '<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
            '<awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli (yaml)-->'
            f'<code class="yaml ">{sample}</code></pre>'
            '<h2 id="AMP-collector-troubleshoot">Troubleshooting</h2><pre><code>other: 1</code></pre>'
            '</div><div id="main-col-footer"></div></body></html>')


def test_the_sample_of_the_configuration_section_is_copied_as_printed():
    assert r.build(page())["configuration"] == ("global:\n   scrape_interval: 30s\nscrape_configs:\n"
                                                "  - job_name: pod_exporter\n    relabel_configs:\n"
                                                "      - regex: '(.+?)(:\\d+)?'\n        replacement: $1:10249\n")


@pytest.mark.parametrize("built_page, problem", [
    (page(heading="<p><b>Example</b></p>"), "has no sample configuration file"),
    (page().replace('id="AMP-collector-configuration"', 'id="AMP-collector-setup"'),
     "has no Scraper configuration section"),
    (page(sample="scrape_configs:\n  - job_name: a\n"), "has the top-level keys"),
    (page(sample="global:\n  scrape_interval: 30s\n"), "has the top-level keys"),
    (page(sample="global:\n\tscrape_interval: 30s\nscrape_configs: []\n"), "indented with tabs"),
    (page(sample="   "), "is empty"),
])
def test_a_reworded_page_is_refused(built_page, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(built_page)


def test_stale_compares_the_configuration_only():
    built = r.build(page())
    assert not r.stale(dict(built, _source={"retrieved": "2000-01-01"}), page())
    assert r.stale(built, page(sample=SAMPLE.replace("30s", "60s")))


def test_check_names_a_configuration_without_global_and_scrape_configs():
    assert r.check(r.build(page())) == []
    assert r.check({"configuration": ""}) == ["the configuration is empty"]
    assert r.check({}) == ["the configuration is empty"]
    assert r.check({"configuration": "scrape_configs: []\n"}) == [
        "the configuration has the top-level keys ['scrape_configs'], not global and scrape_configs"]


def test_the_rendered_file_reads_back_as_built():
    built = r.build(page())
    assert json.loads(r.render(built)) == built


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_aps_default_scraper_configuration.py"
    assert "job_name: pod_exporter" in vendored["configuration"]
