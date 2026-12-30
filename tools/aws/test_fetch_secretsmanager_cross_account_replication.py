"""Tests for fetch_secretsmanager_cross_account_replication.py."""
import json

import pytest

import fetch_secretsmanager_cross_account_replication as f

CREATES = ("To create the replica secret, the replica-account owner needs `secretsmanager:CreateSecret` and "
           "`secretsmanager:PutResourcePolicy`.")
ASSOCIATES = ("To associate a replica, the primary-account owner needs `secretsmanager:AssociateCrossAccountReplica` "
              "and `secretsmanager:GetSecretValue` on the primary secret, `secretsmanager:"
              "AcceptCrossAccountReplication` on the replica secret, `kms:Decrypt` on the primary secret's KMS key, "
              "and `kms:Encrypt` on the replica secret's KMS key.")
CONTEXT = ("its permission policy allows `kms:Decrypt` on the primary secret's key and `kms:Encrypt` on the replica "
           "secret's key, each scoped by the SecretARN encryption context")
PERMISSIONS = f"""## Permissions
+ {CREATES} See [the page](https://docs.aws.amazon.com/a.html).
+ {ASSOCIATES}

With a [replication role](https://docs.aws.amazon.com/b.html), {CONTEXT}.
"""
NAMED = ("When you create the replica secret, Secrets Manager attaches a system-managed resource policy named "
         "`cross-account-replication` to it.")
POLICY = {"Version": "2012-10-17", "Statement": [{"Effect": "Allow"}]}
SHOWN = "**Example system-managed resource policy on the replica secret**"
CREATE = f"""{NAMED} It is read-only.

{SHOWN}

```
{json.dumps(POLICY, indent=2)}
```
"""
STOP = ("Because `StopReplicationToReplica` removes a resource policy, the caller needs "
        "`secretsmanager:DeleteResourcePolicy` in addition to `secretsmanager:StopReplicationToReplica`. To limit the "
        "delete permission to the managed policy, use the `secretsmanager:PolicyName` condition key.")
PAGES = {f.PERMISSIONS_PAGE: PERMISSIONS, f.CREATE_PAGE: CREATE, f.STOP_PAGE: STOP}


def test_each_step_is_copied_with_the_secret_or_key_each_action_is_needed_on():
    built = f.build(PAGES.__getitem__)
    assert [(step["does"], step["owner"], step["needs"]) for step in built["steps"]] == [
        ("create the replica secret", "replica", [
            {"action": "secretsmanager:CreateSecret"}, {"action": "secretsmanager:PutResourcePolicy"}]),
        ("associate a replica", "primary", [
            {"action": "secretsmanager:AssociateCrossAccountReplica", "on": "primary secret"},
            {"action": "secretsmanager:GetSecretValue", "on": "primary secret"},
            {"action": "secretsmanager:AcceptCrossAccountReplication", "on": "replica secret"},
            {"action": "kms:Decrypt", "keyOf": "primary secret"},
            {"action": "kms:Encrypt", "keyOf": "replica secret"}])]
    assert [step["sentence"] for step in built["steps"]] == [CREATES, ASSOCIATES]
    assert (built["context"]["key"], built["context"]["uses"]) == (
        "SecretARN", {"kms:Decrypt": "primary secret", "kms:Encrypt": "replica secret"})
    assert (built["managedPolicy"]["name"], built["managedPolicy"]["document"]) == ("cross-account-replication", POLICY)
    assert (built["policyName"]["action"], built["policyName"]["key"]) == (
        "secretsmanager:DeleteResourcePolicy", "secretsmanager:PolicyName")


@pytest.mark.parametrize("page, said, changed", [
    # A step in another form, or a group of its actions read only in part.
    (f.PERMISSIONS_PAGE, CREATES, CREATES.replace("needs", "must have")),
    (f.PERMISSIONS_PAGE, "on the replica secret,", "for the replica secret,"),
    (f.PERMISSIONS_PAGE, "each scoped by", "scoped by"),
    (f.CREATE_PAGE, "system-managed resource policy named", "policy named"),
    (f.CREATE_PAGE, SHOWN, SHOWN.replace("replica", "primary")),
    (f.CREATE_PAGE, SHOWN, "**Example**"),
    (f.STOP_PAGE, "To limit the delete permission", "To limit it"),
    # Said twice.
    (f.STOP_PAGE, STOP, STOP + "\n" + STOP),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(page, said, changed):
    assert said in PAGES[page]
    with pytest.raises(ValueError):
        f.build({**PAGES, page: PAGES[page].replace(said, changed)}.__getitem__)


def test_the_file_is_stale_when_a_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build(PAGES.__getitem__)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, f.STOP_PAGE: STOP.replace(":PolicyName", ":Policy")})


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
