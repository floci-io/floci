#!/usr/bin/env python3
"""Tests for fetch_iam_auth_token_permissions.py, on pages in the ElastiCache, MemoryDB, RDS and Aurora DSQL guides'
markup."""
from __future__ import annotations

import json

import pytest

import fetch_iam_auth_token_permissions as f

DSQL = f.PAGES["dsql"]
EC = f.PAGES["elasticache"]
MDB = f.PAGES["memorydb"]
RDS = f.PAGES["rds-db"]
DSQL_POLICY = f.POLICY_PAGES["dsql"]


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


def statement(action: str, resources: list[str] | str) -> dict:
    return {"Effect": "Allow", "Action": [action], "Resource": resources}


TRUST = policy({"Version": "2012-10-17", "Statement": {"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::1:root"},
                                                       "Action": "sts:AssumeRole"}}, "trust")
CLI = '<pre class="programlisting"><code class="nohighlight">aws elasticache create-user --user-id iam-user-01</code></pre>'
EC_RESOURCES = ["arn:aws:elasticache:us-east-1:123456789012:serverlesscache:cache-01",
                "arn:aws:elasticache:us-east-1:123456789012:user:iam-user-01"]
MDB_RESOURCES = ["arn:aws:memorydb:us-east-1:123456789012:cluster/cluster-01",
                 "arn:aws:memorydb:us-east-1:123456789012:user/iam-user-01"]
RDS_USER = "arn:aws:rds-db:us-east-2:123456789012:dbuser:db-ABCDEFGHIJKL01234/db_user"
RDS_ANY = "arn:aws:rds-db:us-east-2:123456789012:dbuser:*/*"
DSQL_CLUSTER = "arn:aws:dsql:us-east-1:123456789012:cluster/my-cluster"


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


# The RDS guide's element list, as its page sets it.
RDS_SPECIFY = ('<p><code class="code">Action</code> \u2013 Specify <code class="code">rds-db:connect</code> to allow '
               'connections to the DB <span>instance</span>. </p>')
RDS_FORMAT = '<pre class="programlisting"><code class="nohighlight">arn:aws:rds-db:<i>region</i>:...</code></pre>'


def rds_page(sentence: str = RDS_SPECIFY, examples: list[str] | None = None) -> str:
    return page(sentence, examples if examples is not None
                else [policy({"Version": "2012-10-17", "Statement": [statement("rds-db:connect", [RDS_USER])]}),
                      RDS_FORMAT,
                      policy({"Version": "2012-10-17", "Statement": [statement("rds-db:connect", [RDS_ANY])]},
                             "any")])


def role_sentence(action: str, role: str) -> str:
    return (f'<p>Use <code class="code">{action}</code> if you\'re using the <code class="code">{role}</code> role. '
            f'Aurora DSQL creates and manages this role for you.</p>')


def custom_sentence(action: str) -> str:
    return (f'<p>Use <code class="code">{action}</code> if you\'re using a custom database role. You create and '
            f'manage this role by using SQL commands in your database.</p>')


def bare(action: str) -> str:
    """A statement alone, as the Aurora DSQL guide gives its sample policy actions."""
    return policy({"Effect": "Allow", "Action": action, "Resource": DSQL_CLUSTER}, action)


def dsql_page(sentences: str | None = None, examples: list[str] | None = None) -> str:
    return page(sentences if sentences is not None
                else role_sentence("dsql:DbConnectAdmin", "admin") + custom_sentence("dsql:DbConnect"),
                examples if examples is not None
                else [bare("dsql:GetCluster"), bare("dsql:DbConnectAdmin"), bare("dsql:DbConnect"),
                      policy('"dsql:DbConnectAdmin"', "action")])


# The Aurora DSQL guide's page on a cluster's resource-based policy, as it sets the sentences read.
DSQL_CONNECT = ('<p>When someone tries to connect to your Aurora DSQL cluster, AWS evaluates your resource-based policy '
                'as part of the authorization context, along with any relevant IAM policies, to determine whether the '
                'request should be allowed or rejected.</p>')
DSQL_NETWORK = ('<li class="listitem"><p><em>Network-based access control</em> \u2014 Restrict access based on the VPC or IP '
                'address that requests originate from, or block public internet access entirely. Use condition keys '
                'like <code class="code">aws:SourceVpc</code> and <code class="code">aws:SourceIp</code> to control '
                'network access.</p></li>')


def dsql_policy_page(connect: str = DSQL_CONNECT, network: str = DSQL_NETWORK) -> str:
    return '<h1>Resource-based policies for Aurora DSQL</h1><ul>' + network + "</ul>" + connect


def served(ec: str | None = None, mdb: str | None = None, rds: str | None = None, dsql: str | None = None,
           dsql_policy: str | None = None):
    return {EC: ec if ec is not None else ec_page(), MDB: mdb if mdb is not None else mdb_page(),
            RDS: rds if rds is not None else rds_page(), DSQL: dsql if dsql is not None else dsql_page(),
            DSQL_POLICY: dsql_policy if dsql_policy is not None else dsql_policy_page()}.__getitem__


def test_each_namespace_is_copied_with_its_sentences_its_actions_its_examples_and_its_condition_keys():
    built = f.build(served())
    assert built["namespaces"] == [
        {"namespace": "dsql", "page": DSQL,
         "sentence": "Use dsql:DbConnect if you're using a custom database role.",
         "action": "dsql:DbConnect",
         "roles": [{"sentence": "Use dsql:DbConnectAdmin if you're using the admin role.", "role": "admin",
                    "action": "dsql:DbConnectAdmin"}],
         # The statements alone, as the page gives them; neither the one for another action nor the action alone.
         "example": [{"Effect": "Allow", "Action": "dsql:DbConnectAdmin", "Resource": DSQL_CLUSTER},
                     {"Effect": "Allow", "Action": "dsql:DbConnect", "Resource": DSQL_CLUSTER}],
         "contextKeys": [
             {"sentence": "Network-based access control \u2014 Restrict access based on the VPC or IP address that requests "
                          "originate from, or block public internet access entirely. Use condition keys like "
                          "aws:SourceVpc and aws:SourceIp to control network access.",
              "resources": "cluster",
              "resourcesSentence": "When someone tries to connect to your Aurora DSQL cluster, AWS evaluates your "
                                   "resource-based policy as part of the authorization context",
              "keys": ["aws:SourceVpc", "aws:SourceIp"]}]},
        {"namespace": "elasticache", "page": EC,
         "sentence": "The IAM identity needs an associated policy to grant the elasticache:Connect action to the "
                     "ElastiCache cache and ElastiCache user.",
         "action": "elasticache:Connect", "roles": [], "example": [statement("elasticache:Connect", EC_RESOURCES)],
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
         "action": "memorydb:Connect", "roles": [], "example": [statement("memorydb:connect", MDB_RESOURCES)],
         # The MemoryDB guide says only that "IAM authentication doesn't support all global condition context keys".
         "contextKeys": []},
        {"namespace": "rds-db", "page": RDS,
         "sentence": "Action \u2013 Specify rds-db:connect to allow connections to the DB instance.",
         # Every example policy granting the action, in the page's order.
         "action": "rds-db:connect", "roles": [],
         "example": [statement("rds-db:connect", [RDS_USER]), statement("rds-db:connect", [RDS_ANY])],
         "contextKeys": []}]
    assert built["_source"]["pages"] == [DSQL, EC, MDB, RDS, DSQL_POLICY]


@pytest.mark.parametrize(("changed", "message"), [
    (served(ec=ec_page(sentence="<p>ElastiCache checks nothing.</p>")), "in 0 sentences, not one"),
    (served(ec=ec_page(sentence=grant("elasticache:Connect", "cache and user") * 2)), "in 2 sentences, not one"),
    (served(rds=rds_page(sentence=RDS_SPECIFY.replace("allow connections", "allow access"))),
     "in 0 sentences, not one"),
    (served(mdb=mdb_page(sentence=grant("elasticache:Connect", "MemoryDB cluster and MemoryDB user"))),
     "which is no memorydb: action"),
    (served(dsql=dsql_page(sentences=role_sentence("rds-db:connect", "admin") + custom_sentence("dsql:DbConnect"))),
     "which is no dsql: action"),
    (served(dsql=dsql_page(sentences=role_sentence("dsql:DbConnectAdmin", "admin") * 2
                           + custom_sentence("dsql:DbConnect"))), "names the action of one database role twice"),
    (served(dsql=dsql_page(sentences=role_sentence("dsql:DbConnect", "admin") + custom_sentence("dsql:DbConnect"))),
     "names one action for a database role and for every other"),
    (served(dsql=dsql_page(sentences=role_sentence("dsql:DbConnectAdmin", "admin").replace("if you're using the",
                                                                                      "when you sign in as the")
                           + custom_sentence("dsql:DbConnect"))),
     "names the action of a custom database role and of no role of its own"),
    (served(ec=ec_page(examples=[CLI, TRUST])), "gives no example policy granting elasticache:Connect"),
    (served(dsql=dsql_page(examples=[bare("dsql:DbConnect")])), "gives no example policy granting dsql:DbConnectAdmin"),
    (served(ec=ec_page(examples=[policy({"Statement": [{"Effect": "Allow", "Action": "elasticache:Connect",
                                                         "Resource": "*"}]})])), "does not allow it on resources by ARN"),
    (served(mdb=mdb_page(examples=[policy({"Statement": [{"Effect": "Deny", "Action": "memorydb:Connect",
                                                          "Resource": MDB_RESOURCES}]})])),
     "does not allow it on resources by ARN"),
    (served(ec=ec_page(context=listed(GROUP_KEYS.replace("are supported", "work")))), "whose wording changed"),
    (served(ec=ec_page(context=listed(GROUP_KEYS.replace(" and <code", " or <code")))), "whose wording changed"),
    (served(ec=ec_page(context=listed('<li class="listitem"><p>For replication groups, aws:SourceIp is supported.'
                                      '</p></li>'))), "in no sentence this script reads"),
    (served(dsql_policy=dsql_policy_page(connect="<p>Aurora DSQL evaluates the policy.</p>")),
     "in sentences whose wording changed"),
    (served(dsql_policy=dsql_policy_page(network=DSQL_NETWORK.replace("Use condition keys", "Use keys"))),
     "in sentences whose wording changed"),
    (served(dsql=dsql_page() + GROUP_KEYS), "both list condition keys"),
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
    assert f.stale(vendored, served(rds=rds_page(examples=[policy(
        {"Statement": [statement("rds-db:connect", [RDS_USER])]})])))
    assert f.stale(vendored, served(dsql_policy=dsql_policy_page(network=DSQL_NETWORK.replace(
        ' and <code class="code">aws:SourceIp</code>', ""))))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, served())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_guides(tmp_path, monkeypatch, capsys):
    pages = {EC: ec_page(), MDB: mdb_page(), RDS: rds_page(), DSQL: dsql_page(), DSQL_POLICY: dsql_policy_page()}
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
    assert "could not read the ElastiCache, MemoryDB, RDS and Aurora DSQL guides" in capsys.readouterr().err
