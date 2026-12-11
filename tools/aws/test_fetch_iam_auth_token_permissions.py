#!/usr/bin/env python3
"""Tests for fetch_iam_auth_token_permissions.py, on pages in the ElastiCache and MemoryDB guides' markup."""
from __future__ import annotations

import json

import pytest

import fetch_iam_auth_token_permissions as f

EC = f.PAGES["elasticache"]
MDB = f.PAGES["memorydb"]


def grant(action: str, resources: str) -> str:
    return ('<p>To use AWS IAM with ElastiCache, you first need to create a user with authentication mode set to IAM. '
            'The IAM identity needs an associated policy to grant the <code class="code">' + action + '</code> action '
            'to the ' + resources + '. Once configured, you can create an IAM authentication token.\n  </p>')


def policy(document: dict | str, example_id: str = "abc") -> str:
    code = document if isinstance(document, str) else json.dumps(document, indent=2)
    # The page sets a value the reader replaces apart, inside the code.
    code = code.replace("123456789012", '<code class="replaceable">123456789012</code>')
    return (f'<pre class="programlisting" data-example-id="{example_id}"><div class="code-btn-container"><div '
            f'class="btn-copy-code" title="Copy"><awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli '
            f'(json)--><code class="json "><code class="userinput">{code}</code>\n</code></pre>')


def statement(action: str, resources: list[str]) -> dict:
    return {"Effect": "Allow", "Action": [action], "Resource": resources}


TRUST = policy({"Version": "2012-10-17", "Statement": {"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::1:root"},
                                                       "Action": "sts:AssumeRole"}}, "trust")
CLI = '<pre class="programlisting"><code class="nohighlight">aws elasticache create-user --user-id iam-user-01</code></pre>'
EC_RESOURCES = ["arn:aws:elasticache:us-east-1:123456789012:serverlesscache:cache-01",
                "arn:aws:elasticache:us-east-1:123456789012:user:iam-user-01"]
MDB_RESOURCES = ["arn:aws:memorydb:us-east-1:123456789012:cluster/cluster-01",
                 "arn:aws:memorydb:us-east-1:123456789012:user/iam-user-01"]


# The ElastiCache guide's limitation listing the global condition keys a token connection carries, as its page sets it.
INTRO = ('<li class="listitem"><p>Currently, IAM authentication supports the following global condition context keys:'
         '</p>\n               <div class="itemizedlist">')
SERVERLESS_KEYS = ('<li class="listitem"><p>When using IAM authentication with serverless caches with a VPC endpoint, '
                   '<code class="code">aws:VpcSourceIp</code>, <code class="code">aws:SourceVpc</code>, '
                   '<code class="code">aws:SourceVpce</code>, \n                    <code class="code">aws:CurrentTime'
                   '</code>, <code class="code">aws:EpochTime</code>, and <code class="code">aws:ResourceTag/%s</code> '
                   '(from associated serverless caches and users) are supported.</p></li>')
GROUP_KEYS = ('<li class="listitem"><p>When using IAM authentication with replication groups, <code class="code">'
              'aws:SourceIp</code>\n                    and <code class="code">aws:ResourceTag/%s</code> (from associated '
              'replication groups and users) are supported.</p></li>')


def listed(*sentences: str) -> str:
    return INTRO + '<ul class="itemizedlist">' + "".join(sentences) + "</ul></div>"


EC_CONTEXT = listed(SERVERLESS_KEYS, GROUP_KEYS)
# The MemoryDB guide names no keys.
MDB_CONTEXT = ("<li class=\"listitem\"><p>Currently, IAM authentication doesn't support all global condition context "
               "keys. For more information about global condition context keys, see AWS global condition context keys "
               "in the IAM User Guide.</p></li>")


def page(sentence: str, examples: list[str], context: str = "") -> str:
    return '<h1 id="auth-iam">Authenticating with IAM</h1>' + sentence + context + "".join(examples)


def ec_page(sentence: str | None = None, examples: list[str] | None = None, context: str = EC_CONTEXT) -> str:
    return page(sentence if sentence is not None else grant("elasticache:Connect", "ElastiCache cache and ElastiCache "
                                                                                   "user"),
                examples if examples is not None
                else [CLI, TRUST, policy({"Version": "2012-10-17",
                                          "Statement": [statement("elasticache:Connect", EC_RESOURCES)]})],
                context)


def mdb_page(sentence: str | None = None, examples: list[str] | None = None) -> str:
    return page(sentence if sentence is not None else grant("memorydb:Connect", "MemoryDB cluster and MemoryDB user"),
                examples if examples is not None
                else [CLI, TRUST, policy({"Version": "2012-10-17",
                                          "Statement": [statement("memorydb:connect", MDB_RESOURCES)]})],
                MDB_CONTEXT)


def served(ec: str | None = None, mdb: str | None = None):
    return {EC: ec if ec is not None else ec_page(), MDB: mdb if mdb is not None else mdb_page()}.__getitem__


def test_each_namespace_is_copied_with_its_sentence_its_action_its_example_and_its_condition_keys():
    built = f.build(served())
    assert built["namespaces"] == [
        {"namespace": "elasticache", "page": EC,
         "sentence": "The IAM identity needs an associated policy to grant the elasticache:Connect action to the "
                     "ElastiCache cache and ElastiCache user.",
         "action": "elasticache:Connect", "example": [statement("elasticache:Connect", EC_RESOURCES)],
         "contextKeys": [
             {"sentence": "When using IAM authentication with serverless caches with a VPC endpoint, aws:VpcSourceIp, "
                          "aws:SourceVpc, aws:SourceVpce, aws:CurrentTime, aws:EpochTime, and aws:ResourceTag/%s "
                          "(from associated serverless caches and users) are supported.",
              "resources": "serverless caches with a VPC endpoint",
              "keys": ["aws:VpcSourceIp", "aws:SourceVpc", "aws:SourceVpce", "aws:CurrentTime", "aws:EpochTime",
                       "aws:ResourceTag/%s"]},
             {"sentence": "When using IAM authentication with replication groups, aws:SourceIp and aws:ResourceTag/%s "
                          "(from associated replication groups and users) are supported.",
              "resources": "replication groups", "keys": ["aws:SourceIp", "aws:ResourceTag/%s"]}]},
        {"namespace": "memorydb", "page": MDB,
         "sentence": "The IAM identity needs an associated policy to grant the memorydb:Connect action to the "
                     "MemoryDB cluster and MemoryDB user.",
         # The example spells the action in lower case, which names the same action.
         "action": "memorydb:Connect", "example": [statement("memorydb:connect", MDB_RESOURCES)],
         # The MemoryDB guide says only that "IAM authentication doesn't support all global condition context keys".
         "contextKeys": []}]
    assert built["_source"]["pages"] == [EC, MDB]


@pytest.mark.parametrize(("changed", "message"), [
    (served(ec=ec_page(sentence="<p>ElastiCache checks nothing.</p>")), "in 0 sentences, not one"),
    (served(ec=ec_page(sentence=grant("elasticache:Connect", "cache and user") * 2)), "in 2 sentences, not one"),
    (served(mdb=mdb_page(sentence=grant("elasticache:Connect", "MemoryDB cluster and MemoryDB user"))),
     "which is no memorydb: action"),
    (served(ec=ec_page(examples=[CLI, TRUST])), "gives 0 example policies granting elasticache:Connect"),
    (served(ec=ec_page(examples=[policy({"Statement": [statement("elasticache:Connect", EC_RESOURCES)]}),
                                 policy({"Statement": [statement("elasticache:Connect", EC_RESOURCES[:1])]},
                                        "second")])),
     "gives 2 example policies granting elasticache:Connect"),
    (served(ec=ec_page(examples=[policy({"Statement": [{"Effect": "Allow", "Action": "elasticache:Connect",
                                                         "Resource": "*"}]})])), "does not allow it on resources by ARN"),
    (served(mdb=mdb_page(examples=[policy({"Statement": [{"Effect": "Deny", "Action": "memorydb:Connect",
                                                          "Resource": MDB_RESOURCES}]})])),
     "does not allow it on resources by ARN"),
    (served(ec=ec_page(context=listed(GROUP_KEYS.replace("are supported", "work")))), "whose wording changed"),
    (served(ec=ec_page(context=listed(GROUP_KEYS.replace(" and <code", " or <code")))), "whose wording changed"),
    (served(ec=ec_page(context=listed('<li class="listitem"><p>For replication groups, aws:SourceIp is supported.'
                                      '</p></li>'))), "in no sentence this script reads"),
])
def test_a_page_whose_layout_or_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(changed)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, served())
    assert f.stale(vendored, served(mdb=mdb_page(examples=[policy(
        {"Statement": [statement("memorydb:Connect", MDB_RESOURCES[:1])]})])))
    assert f.stale(vendored, served(ec=ec_page(context=listed(GROUP_KEYS))))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, served())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_guides(tmp_path, monkeypatch, capsys):
    pages = {EC: ec_page(), MDB: mdb_page()}
    output = tmp_path / "iam-auth-token-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages.__getitem__) == 0
    assert f.main(["--verify"], fetch=pages.__getitem__) == 0
    pages[MDB] = mdb_page(sentence=grant("memorydb:Connect", "MemoryDB cluster and its user"))
    assert f.main(["--verify"], fetch=pages.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the ElastiCache and MemoryDB guides" in capsys.readouterr().err
