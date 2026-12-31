"""Tests for fetch_kinesis_kms_permissions.py."""
import json

import pytest

import fetch_kinesis_kms_permissions as f


def page(*parts: str) -> str:
    return f'<html><div id="main-col-body">{"".join(parts)}<div class="prev-next"></div></html>'


def caller(kind: str, action: str, *own: str) -> str:
    policy = {"Statement": [{"Effect": "Allow", "Action": [action], "Resource": "key"},
                            {"Effect": "Allow", "Action": list(own), "Resource": "stream"}]}
    return (f'<h2 id="example-{kind}-permissions">Example</h2><p>Your Kinesis stream {kind}s must have the '
            f'<code>{action}</code>\n permission.</p><pre><code>{json.dumps(policy)}</code></pre>')


KEY = page('<p>The use of the default service key for encryption does not require application of\n custom IAM '
           'permissions.</p><h2 id="sse-kms-encryption-context">Context</h2><p>It passes an encryption context. Kinesis '
           'Data Streams uses the stream ARN as the encryption context in all AWS KMS calls.</p><pre><code>'
           '"encryptionContext": <span>{</span>\n "aws:kinesis:arn": "arn:aws:kinesis:<code>region</code>:id:stream/'
           'name"\n}</code></pre>',
           caller("producer", "kms:GenerateDataKey", "kinesis:PutRecord"),
           caller("consumer", "kms:Decrypt", "kinesis:GetRecords"), '<h2 id="next">Next</h2>')
ENCRYPTION = page('<p>If you have enabled encryption with AWS managed KMS key and want to share access via a resource '
                  'policy, you must switch to using customer-managed key (CMK).</p><p>Queues work on an encrypted '
                  'stream. Because a queue delivers data, a queue consumer that calls <code>ReceiveQueueRecords</code> '
                  "or <code>ReceiveDeadLetterQueueRecords</code> on an encrypted stream needs <code>kms:Decrypt</code> "
                  "permission on the stream's AWS KMS key.</p>")
ACCESS = page('<h2 id="kinesis-using-iam-consumption-paths">Paths</h2><table><tr><th>Consumption path</th><th>Actions to '
              'grant</th></tr><tr><td>Enhanced fan-out stream consumers</td><td><code>kinesis:SubscribeToShard</code>, '
              '<code>kinesis:DescribeStreamConsumer</code></td></tr><tr><td>Queues</td><td>kinesis:CreateQueue</td>'
              '</tr></table>')
PAGES = {f.KEY_PAGE: KEY, f.ENCRYPTION_PAGE: ENCRYPTION, f.ACCESS_PAGE: ACCESS}


def test_what_each_caller_of_an_encrypted_stream_needs_is_copied():
    built = f.build(PAGES)
    assert [(each["callers"], each["action"], each["actions"]) for each in built["callers"]] == [
        ("producers", "kms:GenerateDataKey", ["kinesis:PutRecord"]),
        ("consumers", "kms:Decrypt", ["kinesis:GetRecords"])]
    assert built["consumptionPaths"] == [{"path": "Enhanced fan-out stream consumers", "actions": [
        "kinesis:SubscribeToShard", "kinesis:DescribeStreamConsumer"]}]
    assert built["queueConsumers"]["operations"] == ["ReceiveQueueRecords", "ReceiveDeadLetterQueueRecords"]
    assert (built["context"]["key"], built["context"]["arnOf"]) == ("aws:kinesis:arn", "stream")
    assert (built["keys"]["default"], built["keys"]["own"]) == ("AWS", "customer")


@pytest.mark.parametrize("url,old,new", [
    (f.KEY_PAGE, "producers must have", "producers should have"),
    (f.KEY_PAGE, "kinesis:PutRecord", "s3:PutObject"),
    (f.KEY_PAGE, '["kms:Decrypt"]', '["kms:Encrypt"]'),
    (f.KEY_PAGE, "stream consumers must", "stream producers must"),
    (f.KEY_PAGE, "does not require", "requires"),
    (f.KEY_PAGE, "in all AWS KMS calls", "in some AWS KMS calls"),
    (f.KEY_PAGE, '"aws:kinesis:arn"', '"stream"'),
    (f.KEY_PAGE, "example-consumer-permissions", "consumers"),
    (f.ENCRYPTION_PAGE, "customer-managed key", "your own key"),
    (f.ENCRYPTION_PAGE, "a queue consumer that calls", "a consumer calling"),
    (f.ACCESS_PAGE, "Actions to grant", "Actions"),
    (f.ACCESS_PAGE, "stream consumers", "readers"),
    (f.ACCESS_PAGE, "kinesis-using-iam-consumption-paths", "paths"),
])
def test_a_page_in_another_form_is_refused(url, old, new):
    assert old in PAGES[url]
    with pytest.raises(ValueError):
        f.build({**PAGES, url: PAGES[url].replace(old, new)})


def test_verify_compares_the_vendored_file_with_the_pages(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "kinesis-kms-permissions.json")
    assert f.main([], PAGES.get) == 0
    assert f.main(["--verify"], PAGES.get) == 0
    changed = {**PAGES, f.ACCESS_PAGE: ACCESS.replace("kinesis:SubscribeToShard", "kinesis:ListShards")}
    assert f.main(["--verify"], changed.get) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err


def test_an_unread_page_is_an_error():
    def unread(url):
        raise OSError("down")
    assert f.main([], unread) == 2


def test_the_vendored_file_is_what_the_script_writes():
    vendored = json.loads(f.OUTPUT.read_text())
    assert vendored["_source"]["pages"] == list(f.PAGES)
    assert "kinesis:SubscribeToShard" in [action for path in vendored["consumptionPaths"] for action in path["actions"]]
