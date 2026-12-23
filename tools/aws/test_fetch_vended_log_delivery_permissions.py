"""Tests for fetch_vended_log_delivery_permissions.py."""
import json

import pytest

import fetch_vended_log_delivery_permissions as f

AUTHORIZATION = ("some services require explicit authorization that customers are allowed to send logs from their "
                 "resources, as an additional layer of security. This policy authorizes the "
                 "`AllowVendedLogDeliveryForResource` action for resources that vend logs within that service.")
LOGS = f"""# Service-specific permissions

In addition to the destination-specific permissions listed in the previous sections, {AUTHORIZATION} For these
services, use the following policy.
"""
DENIED = ("**Access Denied on `PutDeliverySource`** – The caller needs the `logs:PutDeliverySource` and "
          "`s3:AllowVendedLogDeliveryForResource` permission.")
S3 = f"""## Permission errors

+ {DENIED}
+ **Access Denied on `CreateDelivery`** – The caller needs the `logs:CreateDelivery` permission.
"""
CALLS = ("the user or role that calls `PutDeliverySource` (or turns on **Tracing** in the console) must have the "
         "`context:AllowVendedLogDeliveryForResource` permission for the Agent Context, in addition to")
PASSES = "Pass the Agent Context ARN as the `resourceArn`"
CONTEXT = f"""**Grant permissions.** To enable trace delivery, {CALLS} the permissions required to deliver to X-Ray.

1.  **Call `PutDeliverySource`.** {PASSES} and specify `TRACES` as the `logType`.
"""
PAGES = {f.LOGS_PAGE: LOGS, f.S3_PAGE: S3, f.CONTEXT_PAGE: CONTEXT}


def test_the_action_and_the_sentences_naming_its_operation_are_copied():
    built = f.build(PAGES.__getitem__)
    assert built["authorization"] == {"action": "AllowVendedLogDeliveryForResource", "sentence": AUTHORIZATION}
    assert built["callers"] == [
        {"page": f.S3_PAGE, "operation": "PutDeliverySource", "own": "logs:PutDeliverySource",
         "action": "s3:AllowVendedLogDeliveryForResource", "sentence": DENIED},
        {"page": f.CONTEXT_PAGE, "operation": "PutDeliverySource",
         "action": "context:AllowVendedLogDeliveryForResource", "resource": "Agent Context",
         "member": "resourceArn", "sentence": CALLS, "passes": PASSES}]


@pytest.mark.parametrize("url, changed", [
    # A sentence reworded, or said twice.
    (f.LOGS_PAGE, LOGS.replace("explicit authorization", "authorization")),
    (f.LOGS_PAGE, LOGS.replace(AUTHORIZATION, AUTHORIZATION + " " + AUTHORIZATION)),
    (f.CONTEXT_PAGE, CONTEXT.replace("must have the", "needs the")),
    (f.CONTEXT_PAGE, CONTEXT.replace(PASSES, "Pass its ARN")),
    # The S3 page naming no operation refused without the action, or two.
    (f.S3_PAGE, S3.replace(DENIED, "")),
    (f.S3_PAGE, S3 + "+ " + DENIED.replace("PutDeliverySource", "UpdateDeliverySource") + "\n"),
    # An action of another name, or the ARN of another resource than the one the action is for.
    (f.CONTEXT_PAGE, CONTEXT.replace("context:AllowVendedLogDeliveryForResource", "context:PutTrace")),
    (f.CONTEXT_PAGE, CONTEXT.replace("Pass the Agent Context ARN", "Pass the Ontology ARN")),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(url, changed):
    assert changed != PAGES[url]
    with pytest.raises(ValueError):
        f.build({**PAGES, url: changed}.__getitem__)


def test_the_file_is_stale_when_a_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build(PAGES.__getitem__)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, f.CONTEXT_PAGE: CONTEXT.replace("`resourceArn`", "`sourceArn`")})


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
