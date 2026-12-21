"""SQS owner facts are copied from the API reference, with drift rejected."""
import pytest

import fetch_sqs_owner_accounts as f


def page(parameter="QueueOwnerAWSAccountId", sentence="(Optional) The AWS account ID of the account that created the queue."):
    return ('<h2 id="API_GetQueueUrl_RequestParameters">Request Parameters</h2>'
            f'<dt id="request-{parameter}"><span class="term"><b><a>{parameter}</a></b></span></dt>'
            f'<dd><p>{sentence} This is only required for another account.</p><p>Type: String</p></dd>'
            '<h2 id="API_GetQueueUrl_ResponseElements">Response Elements</h2>')


def test_copies_the_parameter_and_sentence_from_the_page():
    assert f.build(page())["owners"] == [{"operation": "GetQueueUrl", "parameter": "QueueOwnerAWSAccountId",
        "sentence": "(Optional) The AWS account ID of the account that created the queue."}]


def test_missing_or_changed_owner_contract_is_refused():
    for source in ("", page(sentence="The account to notify.")):
        with pytest.raises(ValueError, match="no queue-owner parameter"):
            f.build(source)


def test_parameter_drift_is_detected_and_dates_do_not_change_facts():
    original = f.build(page())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, page())
    assert f.stale(original, page(parameter="ChangedOwner"))
