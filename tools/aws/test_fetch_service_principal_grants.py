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


ALERT_MANAGER = AMP_GUIDE + "AMP-alertmanager-receiver-AMPpermission.html"
REGIONAL = """<table id="d0e1"><caption>Opt-in Regions and their Regional service principals</caption><thead>
<tr><th>Region name</th><th>Region</th><th>Regional service principal</th></tr></thead>
<tr><td tabindex="-1">Africa (Cape Town)</td><td tabindex="-1">af-south-1</td>
<td tabindex="-1">af-south-1.aps.amazonaws.com</td></tr>
<tr><td tabindex="-1">Europe (Milan)</td><td tabindex="-1">eu-south-1</td>
<td tabindex="-1">eu-south-1.aps.amazonaws.com</td></tr></table>
<table><thead><tr><th>Region</th><th>Endpoint</th></tr></thead><tr><td>us-east-1</td><td>x</td></tr></table>"""


CHAINING = f.GUIDES[2] + "authorizing-redshift-service-chaining-roles.html"
ROLE_CHAIN = """<title>Chaining IAM roles in Amazon Redshift - Amazon Redshift</title>
<pre class="programlisting"><code class="json">{"Version":"2012-10-17", "Statement": [
  {"Sid": "Stmt1487639602000", "Effect": "Allow", "Action": ["sts:AssumeRole"],
   "Resource": "arn:aws:iam::111122223333:role/RoleB"}]}</code></pre>
<pre class="programlisting"><code class="json">{"Version":"2012-10-17", "Statement": [
  {"Effect": "Allow", "Action": "sts:AssumeRole",
   "Principal": {"AWS": "arn:aws:iam::111122223333:role/RoleA"}}]}</code></pre>
<pre class="programlisting"><code class="json">{"Version":"2012-10-17", "Statement": [
  {"Effect": "Allow", "Action": "sts:AssumeRole", "Principal": {"AWS": "arn:aws:iam::123456789012:root"}}]}</code></pre>
<pre class="programlisting"><code class="sql">copy venue from 's3://companyb/redshift/venue_pipe_'
iam_role 'arn:aws:iam::123456789012:role/RoleA,arn:aws:iam::210987654321:role/RoleB';</code></pre>"""


REDSHIFT_GUIDE = f.GUIDES[2]
ATTACHING = REDSHIFT_GUIDE + "copy-unload-iam-role-associating-with-clusters.html"
ATTACHED = """<li><p>An IAM role can be associated with an Amazon Redshift cluster only if
    both the IAM role and the cluster are owned by the same AWS account.</p></li>"""
REDSHIFT_TOC = json.dumps({"contents": [{"href": url.split("/")[-1]} for url in (
    REDSHIFT_GUIDE + "db-auditing.html", CHAINING, ATTACHING)]})
AUDIT = REDSHIFT_GUIDE + "db-auditing.html"
OPT_IN = """<p>Regions that aren't enabled by default, also known as "opt-in" Regions,
    require a Region-specific service principal name. For these, the
    service-principal name includes the region, in the format
    <code class="code">redshift.region.amazonaws.com</code>.
    For example, <code class="code">redshift.ap-east-1.amazonaws.com</code> for the Asia Pacific (Hong Kong) Region.</p>"""

AUDIT_POLICY = """<pre class="programlisting"><code class="json">{"Version":"2012-10-17", "Statement": [
  {"Sid": "Put bucket policy needed for audit logging", "Effect": "Allow",
   "Principal": {"Service": "redshift.amazonaws.com"}, "Action": ["s3:PutObject", "s3:GetBucketAcl"],
   "Resource": ["arn:aws:s3:::AuditLogs", "arn:aws:s3:::AuditLogs/*"]}]}</code></pre>"""


ROLE_GUIDE = f.ROLE_GUIDES["redshift"][0]
STREAMING = ROLE_GUIDE + "materialized-view-streaming-ingestion-getting-started.html"
SCHEMA = ROLE_GUIDE + "r_CREATE_EXTERNAL_SCHEMA.html"
SPECTRUM = ROLE_GUIDE + "c-spectrum-iam-policies.html"
STREAMING_SAYS = ("Create an IAM role with a trust policy that allows your Amazon Redshift cluster or Amazon Redshift "
                  "Serverless workgroup to assume the role.")
STREAMING_ROLE = """<title>IAM role, Amazon Redshift.</title><p>Prepare. Create an <b>IAM role</b> with a trust policy
that allows your Amazon Redshift cluster or Amazon Redshift Serverless workgroup to assume the role. Then:</p>
<pre class="programlisting"><code class="json">{"Version":"2012-10-17", "Statement": [
  {"Sid": "ReadStream", "Effect": "Allow", "Action": ["kinesis:GetRecords", "kinesis:ListShards"],
   "Resource": "arn:aws:kinesis:*:111122223333:stream/*"},
  {"Sid": "ListStream", "Effect": "Allow", "Action": "kinesis:ListStreams", "Resource": "*"},
  {"Effect": "Allow", "Principal": {"Service": "redshift.amazonaws.com"}, "Action": "s3:GetBucketNotification",
   "Resource": "arn:aws:s3:::amzn-s3-demo-bucket"}]}</code></pre>"""


CONNECTOR = f.ROLE_GUIDES["amplifygen3"][0] + "customize-your-app-vpc.html"
CONNECTOR_SAYS = "An IAM role, called the operator role, that Amplify assumes to create network interfaces."
CONNECTOR_ROLE = f"""<p>{CONNECTOR_SAYS}</p>
<pre class="programlisting"><code class="json">{{"Version": "2012-10-17", "Statement": [{{"Effect": "Allow",
   "Principal": {{"Service": "network-connectors.amplifygen3.amazonaws.com"}}, "Action": "sts:AssumeRole"}}]}}</code></pre>
<pre class="programlisting"><code class="json">{{"Version": "2012-10-17", "Statement": [{{"Effect": "Allow",
   "Action": "ec2:CreateNetworkInterface", "Resource": ["arn:aws:ec2:<region>:<account>:subnet/*"]}}]}}</code></pre>"""
CONNECTOR_POLICY = {"page": CONNECTOR, "actions": ["ec2:CreateNetworkInterface"],
                    "resources": ["arn:aws:ec2:<region>:<account>:subnet/*"]}
HOSTING_GUIDE = f.GUIDES[4]
DEPLOYING = HOSTING_GUIDE + "deploy-with-sdks.html"
DEPLOY_POLICY = """<pre class="programlisting"><code class="json">{"Version":"2012-10-17", "Statement": [
  {"Effect": "Allow", "Principal": {"Service": "amplify.amazonaws.com"}, "Action": "s3:GetObject",
   "Resource": "arn:aws:s3:::amzn-s3-demo-website-bucket/prefix/*"}]}</code></pre>"""

LOGS_GUIDE = f.GUIDES[5]
DELIVERING = LOGS_GUIDE + "AWS-logs-infrastructure-V2-S3.html"


def pages(ses: str = SES, topic_keys: str = TOPIC_KEYS) -> dict[str, str]:
    site = {url: IAM if "IAM" in url else SES.replace("ses.amazonaws.com", "s3.amazonaws.com") for url in f.PAGES}
    site.update({GUIDE + "toc-contents.json": TOC, RECEIVING: ses, FIREHOSE: ROLE, f.TOPIC_KEYS_PAGE: topic_keys,
                 AMP_GUIDE + "toc-contents.json": AMP_TOC, COLLECTOR: SCRAPER_TRUSTS, CHAINING: ROLE_CHAIN,
                 REDSHIFT_GUIDE + "toc-contents.json": REDSHIFT_TOC, AUDIT: AUDIT_POLICY + OPT_IN,
                 ROLE_GUIDE + "toc-contents.json": json.dumps({"contents": [
                     {"href": url.split("/")[-1]} for url in (STREAMING, SCHEMA, SPECTRUM)]}),
                 SCHEMA: "<p>You can chain up to 10\n roles. You can chain up to 10 roles.</p>",
                 SPECTRUM: "<title>Chaining</title><p>You can chain a maximum of 10 roles.</p>", ATTACHING: ATTACHED,
                 f.DELEGATION_PAGE: f"<p>{f.DELEGATION} For example, you can't add cross-account access.</p>",
                 STREAMING: STREAMING_ROLE,
                 f.GUIDES[3] + "toc-contents.json": json.dumps({"contents": [{"href": CONNECTOR.split("/")[-1]}]}),
                 CONNECTOR: CONNECTOR_ROLE.replace("<region>", "&lt;region&gt;").replace("<account>", "&lt;account&gt;"),
                 HOSTING_GUIDE + "toc-contents.json": json.dumps({"contents": [{"href": DEPLOYING.split("/")[-1]}]}),
                 DEPLOYING: DEPLOY_POLICY,
                 LOGS_GUIDE + "toc-contents.json": json.dumps({"contents": [{"href": DELIVERING.split("/")[-1]}]}),
                 DELIVERING: DEPLOY_POLICY.replace("amplify.", "delivery.logs.").replace("GetObject", "PutObject"),
                 SCRIPT: '<pre>export PRINCIPAL=ses.amazonaws.com\necho {"broken"</pre>',
                 "https://docs.aws.amazon.com/ses/latest/dg/configure-sns-notifications.html#encrypted":
                     '<link rel="canonical" href="https://docs.aws.amazon.com/ses/latest/dg/'
                     'configure-sns-notifications.html"/>'})
    site[ALERT_MANAGER] += REGIONAL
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
    assert {grant["page"] for grant in document["grants"]} - set(f.PAGES) == {
        RECEIVING, FIREHOSE, COLLECTOR, AUDIT, CONNECTOR, DEPLOYING, DELIVERING}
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
    assert [grant for grant in document["awsPrincipalGrants"] if grant["page"] == COLLECTOR] == [
        {"page": COLLECTOR, "principals": ["arn:aws:iam::111122223333:role/Source"], "actions": ["sts:AssumeRole"],
         "resources": [], "conditions": {"StringEquals": {
             "sts:ExternalId": "arn:aws:aps:aws-region:111122223333:scraper/scraper-id"}}}]
    site = pages()
    site[COLLECTOR] = SCRAPER_TRUSTS.replace("role/Source", "role/Other")
    assert f.stale(document, site)


def test_copies_the_policy_and_the_trust_of_a_hop_of_a_chain_of_roles():
    document = f.build(pages().__getitem__)
    assert document["roleChains"] == [{
        "service": "redshift", "page": CHAINING,
        "policies": [{"principals": [], "actions": ["sts:AssumeRole"],
                      "resources": ["arn:aws:iam::111122223333:role/RoleB"], "conditions": {}}],
        "trusts": [{"principals": ["arn:aws:iam::111122223333:role/RoleA"], "actions": ["sts:AssumeRole"],
                    "resources": [], "conditions": {}},
                   {"principals": ["arn:aws:iam::123456789012:root"], "actions": ["sts:AssumeRole"],
                    "resources": [], "conditions": {}}],
        "limits": [{"page": SCHEMA, "maximum": 10}, {"page": SPECTRUM, "maximum": 10}],
        "attached": {"page": ATTACHING, "sentence": " ".join(f._text(ATTACHED).split())}}]
    assert document["roleDelegation"] == {"page": f.DELEGATION_PAGE, "sentence": f.DELEGATION}
    site = pages()
    site[SCHEMA] = site[SCHEMA].replace("10", "12")
    assert f.stale(document, site)
    site = pages()
    site[CHAINING] = ROLE_CHAIN.replace("role/RoleA\"", "role/Other\"")
    assert f.stale(document, site)


def test_leaves_out_the_number_of_roles_a_guides_changelog_keeps_from_before():
    site = pages()
    history = ROLE_GUIDE + "document-history.html"
    contents = json.loads(site[ROLE_GUIDE + "toc-contents.json"])["contents"] + [{"href": "document-history.html"}]
    site[ROLE_GUIDE + "toc-contents.json"] = json.dumps({"contents": contents})
    site[history] = "<title>Document history - Amazon Redshift</title><p>You can chain up to 8 roles.</p>"
    limits = f.build(site.__getitem__)["roleChains"][0]["limits"]
    assert limits == [{"page": SCHEMA, "maximum": 10}, {"page": SPECTRUM, "maximum": 10}]
    site[history] = site[history].replace("Document history", "Chains")
    assert {"page": history, "maximum": 8} in f.build(site.__getitem__)["roleChains"][0]["limits"]


@pytest.mark.parametrize(("old", "new"), [
    ('"Sid": "Stmt1487639602000", "Effect": "Allow"', '"Sid": "Stmt1487639602000", "Effect": "Deny"'),
    ('"AWS":', '"Service":')])
def test_refuses_a_page_on_chains_of_roles_missing_either_half_of_a_hop(old, new):
    site = pages()
    site[CHAINING] = ROLE_CHAIN.replace(old, new)
    with pytest.raises(ValueError, match="does not give both"):
        f.build(site.__getitem__)


@pytest.mark.parametrize(("page", "old", "message"), [
    (CHAINING, "Chaining IAM roles in", "a layout changed"), (ATTACHING, "same AWS account", "a layout changed"),
    (f.DELEGATION_PAGE, "single partition", "its wording changed")])
def test_refuses_guides_no_longer_saying_what_a_chain_of_roles_has_to_be(page, old, message):
    site = pages()
    site[page] = site[page].replace(old, "other")
    with pytest.raises(ValueError, match=message):
        f.build(site.__getitem__)
    site = pages()
    site[SCHEMA] = site[SPECTRUM] = "<p>No limit here.</p>"
    with pytest.raises(ValueError, match="a layout changed"):
        f.build(site.__getitem__)


def test_copies_the_role_policy_a_page_gives_beside_its_trust_with_the_source_the_trust_names():
    assert f.build(pages().__getitem__)["rolePolicies"] == [
        {"page": FIREHOSE, "service": "ses", "actions": ["firehose:PutRecordBatch"],
         "resources": ["arn:aws:firehose:us-east-1:111122223333:deliverystream/delivery-stream-name"],
         "sources": ["arn:aws:ses:delivery-region:111122223333:configuration-set/set-name"]},
        dict(CONNECTOR_POLICY, service="network-connectors.amplifygen3", sources=[])]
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


IMPORT = GUIDE + "sending-email-suppression-list.html"
ARCHIVED = f.ARCHIVES[GUIDE] + "sending-email-suppression-list.md"
STEPS = """<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem">
    <p>Give SES permission to read the Amazon S3 object.</p>
    <p>When applied to an Amazon S3 bucket, the following policy gives SES
        permission to read that bucket. For more information, see <a href="https://example.com">Bucket policies</a>.</p>
</li><li class="listitem">
    <p>Give SES permission to use your AWS KMS key.</p>
    <p>If the Amazon S3 object is encrypted with an AWS KMS key, you need to give Amazon SES permission to use the AWS KMS
        key. SES can only attain permission from a customer managed key, not a default KMS key.</p>
    <pre class="programlisting"><code class="json">{"Sid": "AllowSESToDecrypt", "Effect": "Allow",
      "Principal": {"Service": "ses.amazonaws.com"}, "Action": ["kms:Decrypt"], "Resource": "*"}</code></pre>
</li><li class="listitem">
    <p><span id="CIJ"></span>Use the <a href="https://docs.aws.amazon.com/ses/latest/APIReference-V2/API_CreateImportJob.html"\
>CreateImportJob</a> operation in the SES API v2.</p>
</li></ul></div>"""
SOURCE = """+ Give Amazon SES permission to read the Amazon S3 object\\.

  When applied to an Amazon S3 bucket, the following policy gives Amazon SES permission to read that bucket\\. For more
  information, see [Bucket policies](https://example.com)\\.

  ```
  {"Version": "2012-10-17", "Statement": [{"Sid": "AllowSESGet", "Effect": "Allow",
    "Principal": {"Service": "ses.amazonaws.com"}, "Action": "s3:GetObject",
    "Resource": "arn:aws:s3:::BUCKET-NAME/OBJECT-NAME",
    "Condition": {"StringEquals": {"aws:Referer": "AWSACCOUNTID"}}}]}
  ```
"""


def test_a_procedure_gives_its_statements_to_the_operation_it_ends_in_an_announced_one_from_the_archive():
    # The SES developer guide's import steps announce the bucket policy and no longer show it; its archived source
    # shows it under the same sentence, the service spelled "Amazon SES".
    grants = f.read_operation_grants(IMPORT, STEPS, {ARCHIVED: SOURCE}.__getitem__)
    assert grants == [
        {"page": IMPORT, "service": "ses", "actions": ["s3:GetObject"],
         "resources": ["arn:aws:s3:::BUCKET-NAME/OBJECT-NAME"], "operation": "CreateImportJob",
         "conditions": {"StringEquals": {"aws:Referer": "AWSACCOUNTID"}}, "archived": ARCHIVED},
        {"page": IMPORT, "service": "ses", "actions": ["kms:Decrypt"], "resources": ["*"],
         "operation": "CreateImportJob", "conditions": {}}]


def test_a_procedure_ending_in_no_operation_gives_none():
    ending = STEPS.replace("Use the <a", "See the <a")
    assert f.read_operation_grants(IMPORT, ending, {}.__getitem__) == []


def test_a_step_holding_a_list_is_read_whole_and_an_item_opens_whatever_its_attributes():
    # The key step lists the key types before its policy, and the last step's item carries an id: the procedure still
    # ends in the operation, and the policy after the nested list is the step's.
    nested = STEPS.replace(
        "not a default KMS key.</p>",
        'not a default KMS key.</p><ul class="itemizedlist"><li class="listitem"><p>A symmetric key.</p></li>'
        '<li class="listitem"><p>An asymmetric key.</p></li></ul>').replace(
        '</li><li class="listitem">\n    <p><span id="CIJ">',
        '</li><li class="listitem" id="last">\n    <p><span id="CIJ">')
    assert nested.count('<ul class="itemizedlist">') == 2 and 'id="last"' in nested
    assert f.read_operation_grants(IMPORT, nested, {ARCHIVED: SOURCE}.__getitem__) == \
        f.read_operation_grants(IMPORT, STEPS, {ARCHIVED: SOURCE}.__getitem__)


def test_a_list_never_closed_fails_the_fetch():
    with pytest.raises(ValueError, match="never closed"):
        f.read_operation_grants(IMPORT, STEPS.replace("</li></ul></div>", "</li></div>"),
                                {ARCHIVED: SOURCE}.__getitem__)


def test_an_archive_not_saying_the_announcing_sentence_or_showing_no_policy_is_refused():
    with pytest.raises(ValueError, match="does not say 'When applied to an Amazon S3 bucket"):
        f.read_operation_grants(IMPORT, STEPS, {ARCHIVED: SOURCE.replace("read that bucket", "read it")}.__getitem__)
    with pytest.raises(ValueError, match="shows no policy under"):
        f.read_operation_grants(IMPORT, STEPS, {ARCHIVED: SOURCE.split("```")[0]}.__getitem__)
    with pytest.raises(ValueError, match="with a block that is no JSON"):
        f.read_operation_grants(IMPORT, STEPS, {ARCHIVED: SOURCE.replace('"Version"', "Version")}.__getitem__)


def test_build_reads_the_procedures_of_every_guide_page_and_their_archived_sources():
    site = pages()
    site[GUIDE + "toc-contents.json"] = json.dumps({"contents": [
        {"href": "receiving-email-permissions.html", "contents": [
            {"href": "event-publishing-add-event-destination-firehose.html"}, {"href": "getting-started.html"},
            {"href": "sending-email-suppression-list.html"}]}]})
    site.update({IMPORT: STEPS, ARCHIVED: SOURCE})
    site[GUIDE + "getting-started.html"] = KEY_ARN
    document = f.build(site.__getitem__)
    assert [(grant["operation"], grant["actions"], "archived" in grant) for grant in document["operationGrants"]] == [
        ("CreateImportJob", ["s3:GetObject"], True), ("CreateImportJob", ["kms:Decrypt"], False)]
    assert ("AWSACCOUNTID", GUIDE + "getting-started.html") in {(field["value"], field["page"])
                                                                 for field in document["accountFields"]}
    assert not f.stale(document, site)
    assert f.stale(document, {**site, ARCHIVED: SOURCE.replace("AWSACCOUNTID", "OTHER")})


def test_reads_each_row_of_a_table_of_regional_service_principals_and_no_other_table():
    assert f.read_regional_principals(ALERT_MANAGER, REGIONAL) == [
        {"page": ALERT_MANAGER, "region": "af-south-1", "principal": "af-south-1.aps.amazonaws.com"},
        {"page": ALERT_MANAGER, "region": "eu-south-1", "principal": "eu-south-1.aps.amazonaws.com"}]
    site = pages()
    # Listed in PAGES and in the guide's contents both, the page is read once.
    site[AMP_GUIDE + "toc-contents.json"] = json.dumps({"contents": [
        {"href": "prom-msk-integration.html"}, {"href": "AMP-alertmanager-receiver-AMPpermission.html"}]})
    document = f.build(site.__getitem__)
    assert [(row["region"], row["principal"]) for row in document["regionalPrincipals"]] == [
        ("af-south-1", "af-south-1.aps.amazonaws.com"), ("eu-south-1", "eu-south-1.aps.amazonaws.com")]
    assert not f.stale(document, site)
    site[ALERT_MANAGER] = site[ALERT_MANAGER].replace("<td tabindex=\"-1\">Europe (Milan)", "<td>Europe")
    assert not f.stale(document, site)
    site[ALERT_MANAGER] = site[ALERT_MANAGER].replace("eu-south-1</td>", "eu-central-2</td>").replace(
        "eu-south-1.aps", "eu-central-2.aps")
    assert f.stale(document, site)


def test_refuses_a_row_whose_principal_does_not_name_its_region():
    with pytest.raises(ValueError, match="af-south-1"):
        f.read_regional_principals(ALERT_MANAGER, REGIONAL.replace("af-south-1.aps", "us-east-1.aps"))
    with pytest.raises(ValueError, match="no host name naming its Region"):
        f.read_regional_principals(ALERT_MANAGER, REGIONAL.replace("af-south-1.aps.amazonaws.com", "af-south-1 aps"))


def test_refuses_a_row_without_a_cell_for_each_column():
    merged = REGIONAL.replace('<td tabindex="-1">Europe (Milan)</td><td tabindex="-1">eu-south-1</td>',
                              '<td tabindex="-1" colspan="2">Europe (Milan) eu-south-1</td>')
    with pytest.raises(ValueError, match="a row of 2 cells"):
        f.read_regional_principals(ALERT_MANAGER, merged)


def test_reads_a_row_of_any_partition_leaving_its_suffix_to_the_generator():
    china = REGIONAL.replace(">af-south-1<", ">cn-north-1<").replace(
        "af-south-1.aps.amazonaws.com", "cn-north-1.aps.amazonaws.com.cn")
    assert f.read_regional_principals(ALERT_MANAGER, china)[0] == {
        "page": ALERT_MANAGER, "region": "cn-north-1", "principal": "cn-north-1.aps.amazonaws.com.cn"}


def test_refuses_pages_giving_no_table_of_regional_service_principals():
    site = pages()
    site[ALERT_MANAGER] = site[ALERT_MANAGER].replace(REGIONAL, "")
    with pytest.raises(ValueError, match="no page read gives a table of Regional service principals"):
        f.build(site.__getitem__)


def test_the_vendored_file_gives_amps_regional_service_principals_for_its_opt_in_regions():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    amp = {(row["region"], row["principal"]) for row in vendored["regionalPrincipals"] if row["page"] == ALERT_MANAGER}
    assert ("af-south-1", "af-south-1.aps.amazonaws.com") in amp
    assert all(principal == region + ".aps.amazonaws.com" for region, principal in amp)


def test_reads_the_form_a_page_gives_the_principal_of_an_opt_in_region():
    assert f.read_opt_in_principal_formats(AUDIT, OPT_IN) == [
        {"page": AUDIT, "format": "redshift.region.amazonaws.com"}]
    assert f.read_opt_in_principal_formats(ALERT_MANAGER, REGIONAL) == []
    site = pages()
    document = f.build(site.__getitem__)
    assert document["optInPrincipalFormats"] == [{"page": AUDIT, "format": "redshift.region.amazonaws.com"}]
    site[AUDIT] = AUDIT_POLICY + OPT_IN.replace("redshift.region.", "redshift.region.api.")
    assert f.stale(document, site)


def test_refuses_pages_giving_no_form_of_an_opt_in_regions_principal():
    site = pages()
    site[AUDIT] = AUDIT_POLICY + OPT_IN.replace("in the format", "such as")
    with pytest.raises(ValueError, match="no page read gives the form of an opt-in Region's service principal"):
        f.build(site.__getitem__)


def test_refuses_an_opt_in_form_with_no_label_for_the_region():
    with pytest.raises(ValueError, match="no one label for the Region"):
        f.read_opt_in_principal_formats(AUDIT, OPT_IN.replace("redshift.region.", "redshift."))


def test_the_vendored_file_gives_redshifts_audit_logging_statement_and_its_opt_in_principal():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {"page": AUDIT, "format": "redshift.region.amazonaws.com"} in vendored["optInPrincipalFormats"]
    assert [grant["actions"] for grant in vendored["grants"] if grant["page"] == AUDIT] == [
        ["s3:PutObject", "s3:GetBucketAcl"]]


KEY_PAGE = GUIDE + "receiving-email-action-s3.html"
KEY_ARN = """<p>If you use the SES API, you can specify the default KMS key by providing an ARN in the form of
    <code class="code">arn:aws:kms:REGION:AWSACCOUNTID:alias/aws/ses</code>. For example, if your AWS account ID is
    123456789012 and you want to use the default KMS key in the us-east-1 region, the ARN of the default KMS key would
    be arn:aws:kms:us-east-1:123456789012:alias/aws/ses.</p>
    <p><code class="code">arn:aws:workmail:<code class="replaceable">region</code>:<code class="replaceable">account_ID\
</code>:organization/<code class="replaceable">organization_ID</code></code>, as "arn:aws:ses:$AWS_REGION:$ACCOUNT_ID:\
identity/*" and "arn:aws:iam::aws:policy/AmazonSESFullAccess", and arn:aws:kms:REGION:AWSACCOUNTID:key/x again.</p>"""


def test_reads_each_value_a_page_spells_in_the_account_field_of_an_arn_that_is_no_account_id():
    # An account ID is digits; a value with a letter in the field is what the page writes where it names no account.
    assert f.read_account_fields(KEY_PAGE, KEY_ARN) == [
        {"page": KEY_PAGE, "value": "AWSACCOUNTID", "arn": "arn:aws:kms:REGION:AWSACCOUNTID:"},
        {"page": KEY_PAGE, "value": "account_ID", "arn": "arn:aws:workmail:region:account_ID:"},
        {"page": KEY_PAGE, "value": "$ACCOUNT_ID", "arn": "arn:aws:ses:$AWS_REGION:$ACCOUNT_ID:"},
        {"page": KEY_PAGE, "value": "aws", "arn": "arn:aws:iam::aws:"}]
    assert f.read_account_fields(KEY_PAGE, "<p>arn:aws:s3:::bucket/key, arn:aws:sns:us-east-1:111122223333:t</p>") \
        == []


def test_the_vendored_file_gives_an_import_job_the_bucket_and_key_statements_its_guide_does():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    imports = {(grant["page"].rsplit("/", 1)[1], tuple(grant["actions"]), json.dumps(grant["conditions"]))
               for grant in vendored["operationGrants"]
               if grant["service"] == "ses" and grant["operation"] == "CreateImportJob"}
    assert imports == {
        ("sending-email-suppression-list.html", ("s3:GetObject",), '{"StringEquals": {"aws:Referer": "AWSACCOUNTID"}}'),
        ("sending-email-suppression-list.html", ("kms:Decrypt",), "{}"),
        ("sending-email-list-management.html", ("s3:GetObject",), '{"StringEquals": {"aws:Referer": "AWSACCOUNTID"}}'),
        ("sending-email-list-management.html", ("kms:Decrypt",), "{}")}
    assert {"page": KEY_PAGE, "value": "AWSACCOUNTID", "arn": "arn:aws:kms:REGION:AWSACCOUNTID:"} \
        in vendored["accountFields"]


def test_the_vendored_file_lets_each_service_a_guide_grants_it_publish_to_a_topic():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    published = {grant["service"] for grant in vendored["grants"]
                 if any(action.lower() == "sns:publish" for action in grant["actions"])}
    assert published == {"iam", "ses", "s3", "aps", "events"}


def test_the_vendored_file_gives_the_roles_a_scraper_assumes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {grant["page"] for grant in vendored["grants"] if grant["service"] == "scraper.aps"} == {
        AMP_GUIDE + "AMP-collector-how-to.html", AMP_GUIDE + "prom-msk-integration.html",
        AMP_GUIDE + "prom-opensearch-integration.html"}
    assert {grant["page"] for grant in vendored["awsPrincipalGrants"] if grant["page"].startswith(AMP_GUIDE)
            and any("sts:ExternalId" in conditioned for conditioned in grant["conditions"].values())} == {
        AMP_GUIDE + "AMP-collector-how-to.html", AMP_GUIDE + "prom-msk-integration.html",
        AMP_GUIDE + "prom-opensearch-integration.html"}


def test_the_vendored_file_lets_sns_deliver_to_a_queue_and_a_function():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    delivered = {action.lower() for grant in vendored["grants"] if grant["service"] == "sns"
                 for action in grant["actions"]}
    assert {"sqs:sendmessage", "lambda:invokefunction"} <= delivered


def test_copies_the_statements_of_the_role_a_guides_page_says_its_service_uses_with_the_sentence_saying_so():
    built = f.build(pages().__getitem__)
    assert built["guideRolePolicies"] == [
        {"page": STREAMING, "service": "redshift", "actions": ["kinesis:GetRecords", "kinesis:ListShards"],
         "resources": ["arn:aws:kinesis:*:111122223333:stream/*"], "sentence": STREAMING_SAYS},
        {"page": STREAMING, "service": "redshift", "actions": ["kinesis:ListStreams"], "resources": ["*"],
         "sentence": STREAMING_SAYS},
        dict(CONNECTOR_POLICY, service="amplifygen3", sentence=CONNECTOR_SAYS)]
    # What such a page lets the service do on a resource is of another subject than the pages `grants` is read from.
    assert not any(grant["page"] == STREAMING for grant in built["grants"])


def test_a_page_naming_no_role_of_the_service_gives_none_and_a_guide_giving_none_is_refused():
    site = pages()
    site[STREAMING] = STREAMING_ROLE.replace("<b>IAM role</b>", "IAM user")
    assert f.read_guide_role_policies("redshift", "Amazon Redshift", STREAMING, site[STREAMING]) == []
    with pytest.raises(ValueError, match="gives the policy of a role Amazon Redshift uses"):
        f.build(site.__getitem__)


def test_every_page_of_a_role_guide_is_read():
    assert STREAMING in f.fetch_all(pages().__getitem__)
