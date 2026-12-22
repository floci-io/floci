"""Tests for fetch_lambda_permission_outputs.py, offline, on pages in the guide's layout."""
from __future__ import annotations

import json

import pytest

import fetch_lambda_permission_outputs as f

IOT = f.GUIDE + "services-iot.html"
OTHER = f.GUIDE + "other.html"
TOC = json.dumps({"contents": [{"title": "Services", "href": "services.html", "contents": [
    {"title": "IoT", "href": "services-iot.html"}, {"title": "Other", "href": "other.html"},
    {"title": "IoT again", "href": "services-iot.html"}]}]})
COMMAND = ('<pre class="programlisting"><code class="nohighlight"><code class="userinput">aws lambda add-permission '
           '--function-name <code class="replaceable">my-function</code> \\\n--statement-id iot-events --action '
           '"lambda:InvokeFunction" --principal iot.amazonaws.com \\\n--source-arn arn:aws:iot:us-east-1:'
           '123456789012:rule/my-rule \\\n--source-account <code class="replaceable">123456789012</code></code>'
           '</code></pre>')
STATEMENT = {"Sid": "iot-events", "Effect": "Allow", "Principal": {"Service": "iot.amazonaws.com"},
             "Action": "lambda:InvokeFunction",
             "Resource": "arn:aws:lambda:us-east-1:123456789012:function:my-function",
             "Condition": {"ArnLike": {"AWS:SourceArn": "arn:aws:iot:us-east-1:123456789012:rule/my-rule"},
                           "StringEquals": {"AWS:SourceAccount": "123456789012"}}}
OUTPUT = ('<p>You should see the following output:</p><pre class="programlisting"><code class=""><span>{</span>\n'
          '    "Statement": ' + json.dumps(json.dumps(STATEMENT)).replace('"', "&quot;") + '\n}</code></pre>')
IOT_PAGE = ("<html><body><pre class=\"programlisting\"><code>{\"row\": \"10\"}</code></pre>" + COMMAND + OUTPUT
            + "</body></html>")
OTHER_PAGE = ('<html><body><pre class="programlisting"><code>aws lambda add-permission --function-name f '
              '--principal 123456789012</code></pre><pre class="programlisting"><code>aws lambda get-policy '
              '--function-name f</code></pre></body></html>')


def fetcher(pages: dict[str, str]):
    return lambda url: pages[url]


def test_each_command_followed_by_the_statement_it_printed_is_copied():
    built = f.build(fetcher({f.TOC_PAGE: TOC, f.GUIDE + "services.html": "<html></html>", IOT: IOT_PAGE,
                             OTHER: OTHER_PAGE}))
    assert built["examples"] == [{
        "page": IOT,
        "command": "aws lambda add-permission --function-name my-function \\\n--statement-id iot-events --action "
                   "\"lambda:InvokeFunction\" --principal iot.amazonaws.com \\\n--source-arn arn:aws:iot:us-east-1:"
                   "123456789012:rule/my-rule \\\n--source-account 123456789012",
        "statement": STATEMENT}]
    assert built["_source"]["pages"] == [f.TOC_PAGE]


def test_a_code_block_carrying_attributes_after_its_class_is_read():
    marked = IOT_PAGE.replace('<pre class="programlisting">', '<pre class="programlisting" data-example-id="8ed2">')
    assert [example["page"] for example in f.page_examples(IOT, marked)] == [IOT]


def test_every_page_the_table_of_contents_lists_is_read_once():
    assert f.guide_pages(TOC, f.GUIDE) == [f.GUIDE + "services.html", IOT, OTHER]


def test_a_statement_printed_as_an_object_is_read_as_one():
    assert f.printed_statement(json.dumps({"Statement": STATEMENT})) == STATEMENT
    assert f.printed_statement("aws lambda get-policy") is None
    assert f.printed_statement(json.dumps({"Policy": "{}"})) is None


def test_a_guide_printing_no_statement_is_refused():
    with pytest.raises(ValueError, match="prints the statement an add-permission command added"):
        f.build(fetcher({f.TOC_PAGE: TOC, f.GUIDE + "services.html": "<html></html>", IOT: OTHER_PAGE,
                         OTHER: OTHER_PAGE}))
    with pytest.raises(ValueError, match="lists no page"):
        f.build(fetcher({f.TOC_PAGE: json.dumps({"contents": []})}))
