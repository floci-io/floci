#!/usr/bin/env python3
"""Tests for fetch_apigateway_guide.py, on pages in the Amazon API Gateway Developer Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_apigateway_guide as f

SETUP = f.GUIDE + "integration-request-basic-setup.html"
OTHER = f.GUIDE + "welcome.html"
FORMAT = ("arn:aws:apigateway:api-region:lambda:path//2015-03-31/functions/arn:aws:lambda:lambda-region:account-id:"
          "function:lambda-function-name/invocations")
PATH_SENTENCE = ("The part after <code>arn:aws:apigateway:api-region:lambda:path/</code>, namely, "
                 "<code>/2015-03-31/functions/arn:aws:lambda:lambda-region:account-id:function:lambda-function-name/"
                 "invocations</code>, is the REST API URI path of the Lambda <code>Invoke</code> action. If you use "
                 "the API Gateway console to set up the Lambda integration, API Gateway creates the ARN.")


def page(lead: str, written: str, sentence: str) -> str:
    return (f'<div id="main-col-body"><h1 id="t">Set up an integration request</h1><p>{lead}</p>'
            f'<pre class="programlisting"><code class="nohighlight">{written}</code></pre><p>{sentence}</p></div>'
            '<awsdocs-copyright></awsdocs-copyright>')


PAGES = {SETUP: page(f.INVOKE_LEAD, FORMAT, PATH_SENTENCE),
         OTHER: '<div id="main-col-body"><p>API Gateway is a service.</p></div><awsdocs-copyright>'}
TOC = json.dumps({"contents": [{"href": url.removeprefix(f.GUIDE)} for url in PAGES]})


def test_the_uri_a_lambda_integration_invokes_by_is_the_format_the_guide_gives_and_its_path_the_one_it_names():
    built = f.build(PAGES)

    assert built["lambdaInvokeUri"] == {
        "page": SETUP, "format": FORMAT,
        "sentence": "The part after arn:aws:apigateway:api-region:lambda:path/, namely, /2015-03-31/functions/"
                    "arn:aws:lambda:lambda-region:account-id:function:lambda-function-name/invocations, is the REST "
                    "API URI path of the Lambda Invoke action.",
        "prefix": "arn:aws:apigateway:api-region:lambda:path/",
        "path": "/2015-03-31/functions/arn:aws:lambda:lambda-region:account-id:function:lambda-function-name/"
                "invocations",
        "action": "Invoke"}
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]
    assert [statement["page"] for statement in built["corpus"]["statements"]].count(OTHER) == 1


def test_a_guide_wording_the_format_or_the_path_otherwise_is_refused():
    with pytest.raises(ValueError, match="gives 0 blocks"):
        f.build({**PAGES, SETUP: page("The ARN looks like this:", FORMAT, PATH_SENTENCE)})
    with pytest.raises(ValueError, match="in 0 places"):
        f.build({**PAGES, SETUP: page(f.INVOKE_LEAD, FORMAT, PATH_SENTENCE.replace("REST API URI path", "path"))})


def test_a_format_that_is_not_the_prefix_and_the_path_it_names_is_refused():
    with pytest.raises(ValueError, match="not the prefix and the path"):
        f.build({**PAGES, SETUP: page(f.INVOKE_LEAD, FORMAT.replace("invocations", "invoke"), PATH_SENTENCE)})


def test_the_whole_guide_is_fetched_by_its_table_of_contents(tmp_path, monkeypatch):
    served = {f.GUIDE + "toc-contents.json": TOC, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "apigateway-guide.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    assert json.loads(f.OUTPUT.read_text(encoding="utf-8"))["lambdaInvokeUri"] == f.build(PAGES)["lambdaInvokeUri"]
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    changed = {**served, OTHER: served[OTHER].replace("a service", "a managed service")}
    assert f.main(["--verify"], fetch=changed.__getitem__) == 1


def test_the_vendored_file_gives_the_uri_the_guide_does():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))

    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_apigateway_guide.py"
    assert vendored["lambdaInvokeUri"]["action"] == "Invoke"
    assert vendored["lambdaInvokeUri"]["format"] == (vendored["lambdaInvokeUri"]["prefix"]
                                                     + vendored["lambdaInvokeUri"]["path"])
    assert len({statement["page"] for statement in vendored["corpus"]["statements"]}) > 400
