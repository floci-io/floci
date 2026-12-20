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


def pages(page: str = PAGE) -> dict[str, str]:
    return {f.PAGE: page}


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
