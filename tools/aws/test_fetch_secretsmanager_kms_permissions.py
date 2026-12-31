"""Tests for fetch_secretsmanager_kms_permissions.py."""
import json

import pytest

import fetch_secretsmanager_kms_permissions as f

CALLER = ("When Secrets Manager uses a KMS key in cryptographic operations, it acts on behalf of the user who is "
          "accessing or updating the secret value.")
VIA = ("To allow the KMS key to be used only for requests that originate in Secrets Manager, in the permissions "
       "policy, you can use the [kms:ViaService condition key](https://docs.aws.amazon.com/kms#via) with the "
       "`secretsmanager.{{<Region>}}.amazonaws.com` value.")
CALLS = ("Secrets Manager calls the [Decrypt](https://docs.aws.amazon.com/kms/API_Decrypt.html) operation in response "
         "to the following Secrets Manager operations.")
READS = ("+ [GetSecretValue](https://docs.aws.amazon.com/a.html) and [BatchGetSecretValue]"
         "(https://docs.aws.amazon.com/b.html) – Secrets Manager decrypts the secret value before returning it to the "
         "caller.")
CONTEXT = ("In its [GenerateDataKey](https://docs.aws.amazon.com/g.html) and [Decrypt](https://docs.aws.amazon.com/"
           "d.html) requests to AWS KMS, Secrets Manager uses an encryption context with two name–value pairs that "
           "identify the secret and its version")
ARN = "The key is `SecretARN`. The value is the Amazon Resource Name (ARN) of the secret."
VERSION = "The key is `SecretVersionId`. The value is the version ID."
PAGE = f"""## Permissions for the KMS key
{CALLER} You can grant permissions in an IAM policy or a key policy.

{VIA}

**Decrypt**
{CALLS}
{READS} For batch commands, Secrets Manager can reuse the decrypted key.
+ PutSecretValue – Secrets Manager decrypts the existing secret value.

## Secrets Manager encryption context
{CONTEXT}, as shown in the following example.
+ **SecretARN** – The first name–value pair identifies the secret. {ARN}
+ **SecretVersionId** – The second name–value pair identifies the version of the secret. {VERSION}
"""


def test_the_request_a_read_makes_is_copied_with_what_each_sentence_names():
    built = f.build({f.PAGE: PAGE}.__getitem__)
    assert built["caller"] == {"sentence": CALLER}
    assert (built["viaService"]["key"], built["viaService"]["endpoint"]) == ("kms:ViaService", "secretsmanager")
    assert built["decrypt"]["kmsOperation"] == "Decrypt"
    assert built["decrypt"]["operations"] == ["GetSecretValue", "BatchGetSecretValue"]
    context = {key: value for key, value in built["context"].items() if key != "sentences"}
    assert context == {"named": "encryption context", "kmsOperations": ["GenerateDataKey", "Decrypt"],
                       "key": "SecretARN", "arn": "secret", "versionKey": "SecretVersionId"}
    assert built["context"]["sentences"][1:] == [ARN, VERSION]


@pytest.mark.parametrize("said, changed", [
    (CALLER, CALLER.replace("on behalf of the user", "for the service")),
    (VIA, VIA.replace("only for requests that originate in", "by")),
    (CALLS, CALLS.replace("in response to", "for")),
    (READS, READS.replace("before returning it to the caller", "")),
    (CONTEXT, CONTEXT.replace("two name", "three name")),
    (ARN, ARN.replace("Amazon Resource Name (ARN)", "name")),
    (VERSION, ""),
    # Said twice, or the reads listed elsewhere than under the operation they call.
    (ARN, ARN + " " + ARN),
    (CALLS, CALLS + "\n+ Other.\n\nAnother paragraph.\n"),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(said, changed):
    assert said in PAGE
    with pytest.raises(ValueError):
        f.build({f.PAGE: PAGE.replace(said, changed)}.__getitem__)


def test_the_file_is_stale_when_the_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build({f.PAGE: PAGE}.__getitem__)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, {f.PAGE: PAGE})
    assert f.stale(vendored, {f.PAGE: PAGE.replace("`SecretARN`", "`SecretArn`")})


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
