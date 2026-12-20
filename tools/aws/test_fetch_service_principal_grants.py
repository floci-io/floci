import json

import pytest

import fetch_service_principal_grants as f

IAM = """<p>Add the following policy statement to your SNS topic policy:</p>
<pre class="programlisting"><code class="json">{
    "Version": "2012-10-17",
    "Statement": [
        {
            "Sid": "AllowIAMServiceToPublish",
            "Effect": "Allow",
            "Principal": {
                "Service": "iam.amazonaws.com"
            },
            "Action": "SNS:Publish",
            "Resource": "arn:aws:sns:us-east-1:111122223333:TOPIC-NAME"
        }
    ]
}</code></pre>
<pre class="programlisting"><code class="nohighlight">aws iam create-delegation-request</code></pre>"""

SES = """<pre class="programlisting"><code class="json">{
  "Version":"2012-10-17",
  "Statement": [
    {"Sid": "SNSAccess", "Effect": "Allow", "Action": "sns:Publish",
     "Resource": "arn:aws:sns:us-east-1:111122223333:my-topic"}
  ]
}</code></pre>
<pre class="programlisting"><code class="json">{
  "Sid": "AllowSESToEncrypt", "Effect": "Allow", "Principal": {"Service":"ses.amazonaws.com"},
  "Action": ["kms:Decrypt", "kms:GenerateDataKey*"], "Resource": "*"
}</code></pre>
<pre class="programlisting"><code class="json">{
  "Action": "lambda:InvokeFunction", "Principal": "ses.amazonaws.com", "SourceAccount": "111122223333",
  "StatementId": "GiveSESPermissionToInvokeFunction"
}</code></pre>
<pre class="programlisting"><code class="json">{
  "Statement": [{"Effect": "Deny", "Principal": {"Service": "ses.amazonaws.com"}, "Action": "sns:Subscribe"}]
}</code></pre>"""


def pages(ses: str = SES) -> dict[str, str]:
    return {url: IAM if "IAM" in url else ses for url in f.PAGES}


def test_copies_every_statement_allowing_a_service_principal_as_the_page_gives_it():
    document = f.build(pages().__getitem__)
    iam = [grant for grant in document["grants"] if grant["service"] == "iam"]
    assert iam == [{"page": f.PAGES[0], "service": "iam", "actions": ["SNS:Publish"],
                    "resources": ["arn:aws:sns:us-east-1:111122223333:TOPIC-NAME"]}]
    ses = [grant for grant in document["grants"] if grant["page"] == f.PAGES[1]]
    assert ses == [{"page": f.PAGES[1], "service": "ses", "actions": ["kms:Decrypt", "kms:GenerateDataKey*"],
                    "resources": ["*"]},
                   {"page": f.PAGES[1], "service": "ses", "actions": ["lambda:InvokeFunction"], "resources": []}]
    assert not f.stale(document, pages())
    assert f.stale(document, pages(SES.replace("lambda:InvokeFunction", "lambda:InvokeAsync")))


def test_reads_a_policy_whose_statement_is_one_object_as_its_only_statement():
    page = """<pre class="programlisting"><code class="json">{
  "Version": "2012-10-17",
  "Statement": {"Effect": "Allow", "Principal": {"Service": "ses.amazonaws.com"}, "Action": "sns:Publish",
                "Resource": "arn:aws:sns:us-east-1:111122223333:my-topic"}
}</code></pre>"""
    assert f.read_grants(f.PAGES[1], page) == [{"page": f.PAGES[1], "service": "ses", "actions": ["sns:Publish"],
                                                "resources": ["arn:aws:sns:us-east-1:111122223333:my-topic"]}]


def test_refuses_a_page_with_no_statement_allowing_a_service_principal():
    with pytest.raises(ValueError, match="no policy statement"):
        f.read_grants(f.PAGES[1], "<p>No policies here.</p>")


def test_refuses_a_block_naming_a_service_principal_that_is_no_json():
    with pytest.raises(ValueError, match="no JSON"):
        f.read_grants(f.PAGES[1], '<pre>{"Principal": {"Service": "ses.amazonaws.com"}, ...}</pre>')


def test_the_vendored_file_lets_ses_and_iam_publish_to_a_topic():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    published = {grant["service"] for grant in vendored["grants"]
                 if any(action.lower() == "sns:publish" for action in grant["actions"])}
    assert published == {"iam", "ses"}


def test_skips_a_cli_command_naming_a_service_principal():
    page = """<pre class="programlisting"><code class="nohighlight">aws lambda add-permission \\
  --function-name my-function \\
  --action lambda:InvokeFunction \\
  --principal sns.amazonaws.com</code></pre>
<pre class="screen">{"Sid":"sns","Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},
"Action":"lambda:InvokeFunction","Resource":"arn:aws:lambda:us-east-2:123456789012:function:my-function"}</pre>"""
    assert f.read_grants(f.PAGES[-1], page) == [
        {"page": f.PAGES[-1], "service": "sns", "actions": ["lambda:InvokeFunction"],
         "resources": ["arn:aws:lambda:us-east-2:123456789012:function:my-function"]}]


def test_the_vendored_file_lets_sns_deliver_to_a_queue_and_a_function():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    delivered = {action.lower() for grant in vendored["grants"] if grant["service"] == "sns"
                 for action in grant["actions"]}
    assert {"sqs:sendmessage", "lambda:invokefunction"} <= delivered
