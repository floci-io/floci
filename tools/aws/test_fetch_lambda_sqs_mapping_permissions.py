import json

import pytest

import fetch_lambda_sqs_mapping_permissions as f

SENTENCE = ("The AWSLambdaSQSQueueExecutionRole AWS managed policy includes the permissions that Lambda needs to read "
            "from your Amazon SQS queue.")

PAGE = """<div id="main-col-body">
<h2 id="events-sqs-queueconfig">Configuring a queue to use with Lambda</h2>
<p>The AWSLambdaBasicExecutionRole AWS managed policy includes the permissions that Lambda needs to read from your
   Amazon CloudWatch log.</p>
<h2 id="events-sqs-permissions">Setting up Lambda execution role permissions</h2>
<p>The <a href="https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AWSLambdaSQSQueueExecutionRole.html">
   AWSLambdaSQSQueueExecutionRole</a> AWS managed policy includes the permissions that Lambda needs to read
   from your Amazon SQS queue. You can add this managed policy to your function's
   <a href="./lambda-intro-execution-role.html">execution role</a>.</p>
<p>Optionally, if you're using an encrypted queue, you also need to add the following permission to your execution
   role:</p>
<h2 id="events-sqs-eventsource">Creating an SQS event source mapping</h2>
</div>"""


INTRODUCTION = "<p>Your execution role must have permissions for the destination:</p>"
QUEUE_ITEM = """<li class="listitem">
<p><b>For an SQS destination:</b> <a href="https://docs.aws.amazon.com/API_SendMessage.html">sqs:SendMessage</a></p>
</li>"""
BUCKET_ITEM = """<li class="listitem">
<p><b>For an S3 destination:</b> <a href="https://docs.aws.amazon.com/API_PutObject.html"> s3:PutObject</a> and
   <a href="https://docs.aws.amazon.com/ListObjectsV2.html">s3:ListBucket</a></p>
</li>"""
DESTINATION_PAGE = f"""<h2 id="on-failure-destination-console">Configuring destinations for failed invocations</h2>
<ul><li><p>For an SNS destination: sns:Subscribe</p></li></ul>
{INTRODUCTION}
<div class="itemizedlist">
<ul class="itemizedlist">{QUEUE_ITEM}{BUCKET_ITEM}</ul></div>
<p>If you've enabled encryption with your own KMS key for an S3 destination, your function's execution role must also
   have permission to call kms:GenerateDataKey.</p>
<ul><li><p>For an SNS destination: sns:Publish</p></li></ul>"""


def pages(page: str = PAGE, kinesis: str = DESTINATION_PAGE, dynamodb: str = DESTINATION_PAGE) -> dict[str, str]:
    return dict(zip(f.PAGES, (page, kinesis, dynamodb), strict=True))


def test_copies_the_sentence_naming_the_policy_with_the_policy_service_and_resource_it_reads():
    document = f.build(pages().__getitem__)
    assert document["executionRole"] == {"page": f.PAGE, "sentence": SENTENCE,
                                         "policy": "AWSLambdaSQSQueueExecutionRole", "service": "Amazon SQS",
                                         "resource": "queue"}
    assert not f.stale(document, pages())
    assert f.stale(document, pages(PAGE.replace("AWSLambdaSQSQueueExecutionRole</a>", "AWSLambdaSQSRole</a>")))


def test_refuses_a_page_without_the_section_on_the_execution_role():
    with pytest.raises(ValueError, match="no section on the execution role"):
        f.read_role(PAGE.replace('id="events-sqs-permissions"', 'id="events-sqs-role"'))


@pytest.mark.parametrize("page", [
    # The sentence is worded otherwise, or names no resource.
    PAGE.replace("includes the permissions that Lambda needs to read", "has what Lambda needs to read"),
    PAGE.replace("Amazon SQS queue.", "Amazon SQS."),
    # The section names a policy twice.
    PAGE.replace("<p>Optionally", f"<p>{SENTENCE}</p><p>Optionally"),
])
def test_refuses_a_section_that_does_not_name_one_policy(page):
    with pytest.raises(ValueError, match="names the managed policy of the execution role"):
        f.read_role(page)


def test_the_vendored_file_names_the_sqs_queue_execution_policy():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["executionRole"]["policy"] == "AWSLambdaSQSQueueExecutionRole"
    assert vendored["executionRole"]["resource"] == "queue"


def test_copies_each_item_of_the_list_under_its_sentence_with_its_destination_and_actions():
    document = f.build(pages().__getitem__)
    assert document["destinations"] == [
        {"text": "For an SQS destination: sqs:SendMessage", "destination": "SQS", "actions": ["sqs:SendMessage"]},
        {"text": "For an S3 destination: s3:PutObject and s3:ListBucket", "destination": "S3",
         "actions": ["s3:PutObject", "s3:ListBucket"]}]
    assert not f.stale(document, pages())
    changed = DESTINATION_PAGE.replace("s3:ListBucket", "s3:GetBucketLocation")
    assert f.stale(document, pages(kinesis=changed, dynamodb=changed))


@pytest.mark.parametrize("page", [
    DESTINATION_PAGE.replace("must have permissions for the destination:", "needs permissions for the destination:"),
    DESTINATION_PAGE + DESTINATION_PAGE,
])
def test_refuses_a_page_that_does_not_give_one_destination_list(page):
    with pytest.raises(ValueError, match="times, not once: its layout changed"):
        f.build(pages(kinesis=page, dynamodb=page).__getitem__)


def test_refuses_an_empty_list():
    with pytest.raises(ValueError, match="lists no destination"):
        f.read_destinations(f.DESTINATION_PAGES[0], DESTINATION_PAGE.replace(QUEUE_ITEM + BUCKET_ITEM, ""))


@pytest.mark.parametrize("item", [
    "For an SQS destination: SendMessage",
    "For an SQS destination: sqs:SendMessage on the queue",
    "For an SQS destination:",
    "SQS: sqs:SendMessage",
])
def test_refuses_an_item_worded_otherwise(item):
    with pytest.raises(ValueError, match="its wording changed"):
        f.read_destinations(f.DESTINATION_PAGES[0], DESTINATION_PAGE.replace(QUEUE_ITEM, f"<li><p>{item}</p></li>"))


def test_refuses_pages_that_give_different_lists():
    with pytest.raises(ValueError, match="services-dynamodb-errors.html gives other permissions"):
        f.build(pages(dynamodb=DESTINATION_PAGE.replace(QUEUE_ITEM, "")).__getitem__)


def test_the_vendored_file_gives_the_actions_on_a_bucket():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {each["destination"]: each["actions"] for each in vendored["destinations"]}["S3"] == [
        "s3:PutObject", "s3:ListBucket"]
