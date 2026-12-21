"""Tests for fetch_rds_data_secret_permissions.py."""
import json

import pytest

import fetch_rds_data_secret_permissions as f

CALLS = ("Data API transparently calls Secrets Manager, which allows (or denies) the user's request for the "
         "secret.")
SECRET = "It then calls Secrets Manager to retrieve the value of the user's secret in the request."
MINIMUM = ("For example, the following policy shows an example of the minimum required permissions for a user to "
           "access Data API for the DB cluster identified by its ARN.")
POLICY = """{
  "Version": "2012-10-17",
  "Statement": [
    {"Sid": "SecretsManagerDbCredentialsAccess", "Effect": "Allow", "Action": ["secretsmanager:GetSecretValue"],
     "Resource": "arn:aws:secretsmanager:*:*:secret:rds-db-credentials/*"},
    {"Sid": "RDSDataServiceAccess", "Effect": "Allow",
     "Action": ["rds-data:BatchExecuteStatement", "rds-data:ExecuteStatement"],
     "Resource": "arn:aws:rds:us-east-2:{{111122223333}}:cluster:prod"}
  ]
}"""
PAGE = f"""# Authorizing access to Data API

{CALLS} {SECRET}

{MINIMUM}

```json
{POLICY}
```
"""


def test_the_calls_and_the_minimum_policy_are_copied_with_their_sentences():
    built = f.build({f.PAGE: PAGE}.__getitem__)
    assert built["calls"] == {"service": "Secrets Manager", "sentence": CALLS}
    assert built["secret"] == {"sentence": SECRET}
    assert built["minimumPolicy"]["sentence"] == MINIMUM
    assert built["minimumPolicy"]["statements"] == [
        {"actions": ["secretsmanager:GetSecretValue"],
         "resources": ["arn:aws:secretsmanager:*:*:secret:rds-db-credentials/*"]},
        {"actions": ["rds-data:BatchExecuteStatement", "rds-data:ExecuteStatement"],
         "resources": ["arn:aws:rds:us-east-2:111122223333:cluster:prod"]}]


@pytest.mark.parametrize("changed", [
    # A sentence reworded, or said twice.
    PAGE.replace("transparently calls", "calls"),
    PAGE.replace("the value of the user's secret", "the user's secret"),
    PAGE.replace("minimum required permissions", "least permissions"),
    PAGE.replace(CALLS, CALLS + " " + CALLS),
    # The secret read from another service than the one called.
    PAGE.replace("It then calls Secrets Manager", "It then calls Parameter Store"),
    # The policy gone, not JSON, of one statement, or one denying or conditioning.
    PAGE.split("```json")[0],
    PAGE.replace('"Version"', "Version"),
    PAGE.replace(POLICY, POLICY.split('    {"Sid": "RDSDataServiceAccess"')[0].rstrip().rstrip(",") + "\n  ]\n}"),
    PAGE.replace('"Sid": "RDSDataServiceAccess", "Effect": "Allow"', '"Sid": "RDSDataServiceAccess", "Effect": "Deny"'),
    PAGE.replace('"Resource": "arn:aws:rds', '"Condition": {"Bool": {"aws:SecureTransport": "true"}}, '
                                            '"Resource": "arn:aws:rds'),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(changed):
    assert changed != PAGE
    with pytest.raises(ValueError):
        f.build({f.PAGE: changed}.__getitem__)


def test_the_file_is_stale_when_the_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build({f.PAGE: PAGE}.__getitem__)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, {f.PAGE: PAGE})
    assert f.stale(vendored, {f.PAGE: PAGE.replace("cluster:prod", "cluster:test")})


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
