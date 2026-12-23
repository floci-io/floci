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


GUIDE = f.GUIDES[0]
RECEIVING = GUIDE + "receiving-email-permissions.html"
FIREHOSE = GUIDE + "event-publishing-add-event-destination-firehose.html"
SCRIPT = GUIDE + "getting-started.html"

ROLE = """<pre class="programlisting"><code class="json">{
  "Version": "2012-10-17",
  "Statement": [{"Effect": "Allow", "Action": ["firehose:PutRecordBatch"],
                 "Resource": ["arn:aws:firehose:us-east-1:111122223333:deliverystream/delivery-stream-name"]}]
}</code></pre>
<pre class="programlisting"><code class="json">{
  "Version": "2012-10-17",
  "Statement": [{"Effect": "Allow", "Principal": {"Service": "ses.amazonaws.com"}, "Action": "sts:AssumeRole",
                 "Condition": {"StringEquals": {"AWS:SourceAccount": "111122223333",
                   "AWS:SourceArn": "arn:aws:ses:delivery-region:111122223333:configuration-set/set-name"}}}]
}</code></pre>"""

TOPIC_KEYS = """<link rel="canonical" href="https://docs.aws.amazon.com/sns/latest/dg/sns-key-management.html"/>
<h2 id="compatibility-with-aws-services">Configure AWS KMS permissions for AWS services</h2>
<pre class="programlisting"><code class="json">{
  "Effect": "Allow",
  "Principal": {"Service": "<code class="replaceable">service</code>.amazonaws.com"},
  "Action": ["kms:GenerateDataKey*", "kms:Decrypt"], "Resource": "*"
}</code></pre>
<pre class="programlisting"><code class="json">{
  "Effect": "Allow",
  "Principal": {"Service": "<code class="replaceable">service</code>.amazonaws.com"},
  "Action": ["kms:GenerateDataKey*", "kms:Decrypt"], "Resource": "*",
  "Condition": {"ArnLike": {"aws:SourceArn": "<code class="replaceable">arn</code>"}}
}</code></pre>
<table><tr><th>Event source</th><th>Service principal</th></tr>
<tr><td><a href="https://docs.aws.amazon.com/ses/latest/dg/configure-sns-notifications.html#encrypted">Amazon
Simple Email Service</a></td><td><code>ses.amazonaws.com</code></td></tr>
<tr><td>Amazon S3 Glacier</td><td><code>glacier.amazonaws.com</code></td></tr></table>
<h2 id="next">Next</h2>
<pre class="programlisting"><code class="json">{"Effect": "Allow", "Principal": {"Service": "other.amazonaws.com"},
  "Action": "kms:Encrypt", "Resource": "*"}</code></pre>"""

TOC = json.dumps({"contents": [{"href": "receiving-email-permissions.html", "contents": [
    {"href": "event-publishing-add-event-destination-firehose.html"}, {"href": "getting-started.html"}]}]})

AMP_GUIDE = f.GUIDES[1]
COLLECTOR = AMP_GUIDE + "prom-msk-integration.html"
AMP_TOC = json.dumps({"contents": [{"href": "prom-msk-integration.html"}]})
SCRAPER_TRUSTS = """<pre class="programlisting"><code class="nohighlight">arn:aws:iam::111122223333:role/aws-service-role/\
scraper.aps.amazonaws.com/AWSServiceRoleForAmazonPrometheusScraper_1234</code></pre>
<pre class="programlisting"><code class="json">{
  "Effect": "Allow", "Principal": {"Service": ["scraper.aps.amazonaws.com"]}, "Action": "sts:AssumeRole",
  "Condition": {"ArnEquals": {"aws:SourceArn": "arn:aws:aps:aws-region:111122223333:scraper/scraper-id"},
                "StringEquals": {"AWS:SourceAccount": "111122223333"}}
}</code></pre>
<pre class="programlisting"><code class="json">{
  "Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::111122223333:role/Source"}, "Action": "sts:AssumeRole",
  "Condition": {"StringEquals": {"sts:ExternalId": "arn:aws:aps:aws-region:111122223333:scraper/scraper-id"}}
}</code></pre>"""


def pages(ses: str = SES, topic_keys: str = TOPIC_KEYS) -> dict[str, str]:
    site = {url: IAM if "IAM" in url else SES.replace("ses.amazonaws.com", "s3.amazonaws.com") for url in f.PAGES}
    site.update({GUIDE + "toc-contents.json": TOC, RECEIVING: ses, FIREHOSE: ROLE, f.TOPIC_KEYS_PAGE: topic_keys,
                 AMP_GUIDE + "toc-contents.json": AMP_TOC, COLLECTOR: SCRAPER_TRUSTS,
                 SCRIPT: '<pre>export PRINCIPAL=ses.amazonaws.com\necho {"broken"</pre>',
                 "https://docs.aws.amazon.com/ses/latest/dg/configure-sns-notifications.html#encrypted":
                     '<link rel="canonical" href="https://docs.aws.amazon.com/ses/latest/dg/'
                     'configure-sns-notifications.html"/>'})
    return site


def test_copies_every_statement_allowing_a_service_principal_as_the_page_gives_it():
    document = f.build(pages().__getitem__)
    iam = [grant for grant in document["grants"] if grant["service"] == "iam"]
    assert iam == [{"page": f.PAGES[0], "service": "iam", "actions": ["SNS:Publish"],
                    "resources": ["arn:aws:sns:us-east-1:111122223333:TOPIC-NAME"]}]
    ses = [grant for grant in document["grants"] if grant["page"] == RECEIVING]
    assert ses == [{"page": RECEIVING, "service": "ses", "actions": ["kms:Decrypt", "kms:GenerateDataKey*"],
                    "resources": ["*"]},
                   {"page": RECEIVING, "service": "ses", "actions": ["lambda:InvokeFunction"], "resources": []}]
    assert not f.stale(document, pages())
    assert f.stale(document, pages(SES.replace("lambda:InvokeFunction", "lambda:InvokeAsync")))


def test_reads_the_pages_a_guide_lists_skipping_a_script_that_names_a_service_principal():
    document = f.build(pages().__getitem__)
    assert {grant["page"] for grant in document["grants"]} - set(f.PAGES) == {RECEIVING, FIREHOSE, COLLECTOR}
    assert [grant for grant in document["grants"] if grant["page"] == SCRIPT] == []


def test_refuses_guides_that_give_no_statement_on_any_page():
    site = pages("<p>No policies here.</p>")
    site[FIREHOSE] = "<p>Nor here.</p>"
    with pytest.raises(ValueError, match="no page of " + GUIDE):
        f.build(site.__getitem__)


def test_refuses_each_guide_that_gives_no_statement_even_when_another_does():
    site = pages()
    site[COLLECTOR] = "<p>No policies here.</p>"
    with pytest.raises(ValueError, match="no page of " + AMP_GUIDE):
        f.build(site.__getitem__)


def test_copies_every_statement_allowing_an_aws_principal_with_its_conditions():
    document = f.build(pages().__getitem__)
    assert [grant for grant in document["grants"] if grant["page"] == COLLECTOR] == [
        {"page": COLLECTOR, "service": "scraper.aps", "actions": ["sts:AssumeRole"], "resources": []}]
    assert document["awsPrincipalGrants"] == [
        {"page": COLLECTOR, "principals": ["arn:aws:iam::111122223333:role/Source"], "actions": ["sts:AssumeRole"],
         "resources": [], "conditions": {"StringEquals": {
             "sts:ExternalId": "arn:aws:aps:aws-region:111122223333:scraper/scraper-id"}}}]
    site = pages()
    site[COLLECTOR] = SCRAPER_TRUSTS.replace("role/Source", "role/Other")
    assert f.stale(document, site)


def test_copies_the_role_policy_a_page_gives_beside_its_trust_with_the_source_the_trust_names():
    assert f.build(pages().__getitem__)["rolePolicies"] == [
        {"page": FIREHOSE, "service": "ses", "actions": ["firehose:PutRecordBatch"],
         "resources": ["arn:aws:firehose:us-east-1:111122223333:deliverystream/delivery-stream-name"],
         "sources": ["arn:aws:ses:delivery-region:111122223333:configuration-set/set-name"]}]
    assert f.read_role_policies(RECEIVING, SES) == []


def test_reads_what_the_key_of_an_encrypted_topic_must_allow_each_service_the_sns_guide_lists():
    assert f.build(pages().__getitem__)["topicKeys"] == {
        "page": f.TOPIC_KEYS_PAGE + "#" + f.TOPIC_KEYS_SECTION, "actions": ["kms:GenerateDataKey*", "kms:Decrypt"],
        "sources": [{"principals": ["ses"],
                     "page": "https://docs.aws.amazon.com/ses/latest/dg/configure-sns-notifications.html"}]}


def test_refuses_an_sns_guide_whose_statements_for_services_disagree():
    with pytest.raises(ValueError, match="not one list of actions"):
        f.build(pages(topic_keys=TOPIC_KEYS.replace('["kms:GenerateDataKey*", "kms:Decrypt"], "Resource": "*",\n',
                                                     '["kms:Decrypt"], "Resource": "*",\n', 1)).__getitem__)
    with pytest.raises(ValueError, match="no heading"):
        f.build(pages(topic_keys="<p>moved</p>").__getitem__)


def test_reads_a_policy_whose_statement_is_one_object_as_its_only_statement():
    page = """<pre class="programlisting"><code class="json">{
  "Version": "2012-10-17",
  "Statement": {"Effect": "Allow", "Principal": {"Service": "ses.amazonaws.com"}, "Action": "sns:Publish",
                "Resource": "arn:aws:sns:us-east-1:111122223333:my-topic"}
}</code></pre>"""
    assert f.read_grants(RECEIVING, page) == [{"page": RECEIVING, "service": "ses", "actions": ["sns:Publish"],
                                               "resources": ["arn:aws:sns:us-east-1:111122223333:my-topic"]}]


def test_skips_lambda_cli_examples_and_reads_the_policy_statement():
    command = """<pre><code>aws lambda add-permission --principal other.amazonaws.com
                 --action lambda:InvokeFunction</code></pre>"""
    policy = """<pre>{"Statement": [{"Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                "Action": "lambda:InvokeFunction", "Resource": "*"}]}</pre>"""
    assert f.read_grants("lambda-guide", command + policy) == [
        {"page": "lambda-guide", "service": "s3", "actions": ["lambda:InvokeFunction"], "resources": ["*"]}]
    with pytest.raises(ValueError, match="no policy statement"):
        f.read_grants("lambda-guide", command)


def test_refuses_a_page_with_no_statement_allowing_a_service_principal():
    with pytest.raises(ValueError, match="no policy statement"):
        f.read_grants(RECEIVING, "<p>No policies here.</p>")


def test_refuses_a_block_naming_a_service_principal_that_is_no_json():
    with pytest.raises(ValueError, match="no JSON"):
        f.read_grants(RECEIVING, '<pre>{"Principal": {"Service": "ses.amazonaws.com"}, ...}</pre>')
    assert f.read_grants(RECEIVING, '<pre>{"Principal": {"Service": "ses.amazonaws.com"}, ...}</pre>'
                         '<pre>{"Effect": "Allow", "Principal": {"Service": "ses.amazonaws.com"}, '
                         '"Action": "sns:Publish"}</pre>', required=False) == [
        {"page": RECEIVING, "service": "ses", "actions": ["sns:Publish"], "resources": []}]


def test_the_vendored_file_lets_ses_iam_s3_and_aps_publish_to_a_topic():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    published = {grant["service"] for grant in vendored["grants"]
                 if any(action.lower() == "sns:publish" for action in grant["actions"])}
    assert published == {"iam", "ses", "s3", "aps"}


def test_the_vendored_file_gives_the_roles_a_scraper_assumes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {grant["page"] for grant in vendored["grants"] if grant["service"] == "scraper.aps"} == {
        AMP_GUIDE + "AMP-collector-how-to.html", AMP_GUIDE + "prom-msk-integration.html",
        AMP_GUIDE + "prom-opensearch-integration.html"}
    assert {grant["page"] for grant in vendored["awsPrincipalGrants"]
            if any("sts:ExternalId" in conditioned for conditioned in grant["conditions"].values())} == {
        AMP_GUIDE + "AMP-collector-how-to.html", AMP_GUIDE + "prom-msk-integration.html",
        AMP_GUIDE + "prom-opensearch-integration.html"}


def test_the_vendored_file_lets_sns_deliver_to_a_queue_and_a_function():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    delivered = {action.lower() for grant in vendored["grants"] if grant["service"] == "sns"
                 for action in grant["actions"]}
    assert {"sqs:sendmessage", "lambda:invokefunction"} <= delivered
