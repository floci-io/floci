"""Tests for fetch_lambda_permission_outputs.py, offline, on pages in the guide's layout."""
from __future__ import annotations

import html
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


REFERENCE = {"Name": "lambda", "Actions": [
    {"Name": "InvokeFunction", "ActionConditionKeys": ["lambda:EventSourceToken"]},
    {"Name": "AddPermission", "ActionConditionKeys": ["lambda:Principal"]}],
    "ConditionKeys": [{"Name": "lambda:EventSourceToken", "Types": ["String"]},
                      {"Name": "lambda:Principal", "Types": ["String"]}]}


def fetcher(pages: dict[str, str]):
    return lambda url: {f.REFERENCE: json.dumps(REFERENCE), **pages}[url]


def block(text: str) -> str:
    return f'<pre class="programlisting"><code>{html.escape(text)}</code></pre>'


def url_statement(value: str, action="lambda:InvokeFunctionUrl", effect: str = "Allow") -> dict:
    return {"Effect": effect, "Principal": "*", "Action": action,
            "Condition": {"StringEquals": {"lambda:FunctionUrlAuthType": value}}}


def test_each_command_followed_by_the_statement_it_printed_is_copied():
    built = f.build(fetcher({f.TOC_PAGE: TOC, f.GUIDE + "services.html": "<html></html>", IOT: IOT_PAGE,
                             OTHER: OTHER_PAGE}))
    assert built["examples"] == [{
        "page": IOT,
        "command": "aws lambda add-permission --function-name my-function \\\n--statement-id iot-events --action "
                   "\"lambda:InvokeFunction\" --principal iot.amazonaws.com \\\n--source-arn arn:aws:iot:us-east-1:"
                   "123456789012:rule/my-rule \\\n--source-account 123456789012",
        "statement": STATEMENT}]
    assert built["_source"]["pages"] == [f.TOC_PAGE, f.REFERENCE]
    assert built["policies"] == []
    # Only the keys of the actions the statements grant: lambda:Principal is AddPermission's own.
    assert built["keys"] == [{"key": "lambda:EventSourceToken", "types": ["String"],
                              "actions": ["lambda:InvokeFunction"]}]


def test_a_command_is_copied_with_the_statement_of_the_page_s_policy_it_creates():
    created, flagged = url_statement("NONE"), {**url_statement("NONE", "lambda:InvokeFunction"),
                                               "Condition": {"Bool": {"lambda:InvokedViaFunctionUrl": "true"}}}
    others = [url_statement("AWS_IAM"), url_statement("NONE", effect="Deny"),
              url_statement("NONE", ["lambda:InvokeFunctionUrl"]),
              {"Effect": "Allow", "Principal": "*", "Action": "lambda:InvokeFunctionUrl"}]
    by_type = "aws lambda add-permission --action lambda:InvokeFunctionUrl --principal '*' --function-url-auth-type NONE"
    by_flag = "aws lambda add-permission --action lambda:InvokeFunction --invoked-via-function-url --principal '*'"
    page = block(json.dumps({"Statement": [created, flagged, *others]})) + block(by_type) + block(by_flag)
    assert f.page_examples(OTHER, page) == ([], [{"page": OTHER, "command": by_type, "statement": created},
                                                 {"page": OTHER, "command": by_flag, "statement": flagged}])


def test_the_options_of_a_command_are_read_as_the_shell_reads_them():
    assert f.options("aws lambda add-permission \\\n  --invoked-via-function-url --action \"lambda:InvokeFunction\" "
                     "--principal '*'") == {"invoked-via-function-url": "true", "action": "lambda:InvokeFunction",
                                            "principal": "*"}


def test_a_reference_giving_the_granted_actions_no_key_is_refused():
    with pytest.raises(ValueError, match="gives none of lambda:InvokeAsync a condition key"):
        f.granted_keys(REFERENCE, {"lambda:InvokeAsync"})


def test_a_code_block_carrying_attributes_after_its_class_is_read():
    marked = IOT_PAGE.replace('<pre class="programlisting">', '<pre class="programlisting" data-example-id="8ed2">')
    assert [example["page"] for example in f.page_examples(IOT, marked)[0]] == [IOT]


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
