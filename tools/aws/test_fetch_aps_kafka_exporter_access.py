"""Tests for fetch_aps_kafka_exporter_access.py."""
import json

import pytest

import fetch_aps_kafka_exporter_access as f

PREREQUISITES = ('<h2 id="prom-msk-kafka-exporter-prerequisites">Prerequisites</h2>'
                 '<p>The managed Kafka exporter does not support the following clusters:</p>'
                 '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>Amazon MSK Serverless '
                 'clusters. Serverless clusters do not accept cluster\n policies with <code class="code">kafka-cluster'
                 '</code> actions. Use the <a href="metrics-details.html">metrics that Amazon MSK sends to CloudWatch'
                 '</a> instead.</p></li><li class="listitem"><p>Clusters that do not have IAM authentication turned '
                 'on.</p></li></ul></div>')
CREATE = ('<h2 id="prom-msk-kafka-exporter-create">Create a scraper</h2>'
          '<p>To tell the scraper which cluster to collect from, you specify the cluster in the <code class="code">'
          'exporters</code> field of the request. For an Amazon MSK cluster, provide a\n <code class="code">'
          'kafkaConfiguration</code> with the <code class="code">clusterArn</code> of the cluster. You can also set '
          'a <code class="code">topicFilter</code> and a <code class="code">consumerGroupFilter</code> to select '
          'topics and consumer groups by name.</p>')
GRANTS = ('<ul class="itemizedlist"><li class="listitem"><p><code class="code">kafka-cluster:Connect</code> on the '
          'cluster</p></li><li class="listitem"><p><code class="code">kafka-cluster:DescribeTopic</code> on its '
          'topics</p></li><li class="listitem"><p><code class="code">kafka-cluster:DescribeGroup</code> on its '
          'consumer\n groups</p></li></ul>')
ACCESS = ('<h2 id="prom-msk-kafka-exporter-access">Grant the scraper access to the cluster</h2>'
          '<p>The scraper needs permission to connect to your cluster and to read its topic and consumer-group '
          'metadata. Add an Amazon MSK cluster policy that allows the scraper\'s\n service-linked role the following '
          'actions:</p><div class="itemizedlist">' + GRANTS + '</div><p>Without this policy, the scraper is '
          '<code class="code">ACTIVE</code> but does not collect Kafka metrics.</p>')
CLUSTER = "arn:aws:kafka:us-west-2:111122223333:cluster/my-cluster/cluster-id"
TOPICS = "arn:aws:kafka:us-west-2:111122223333:topic/my-cluster/cluster-id/*"
GROUPS = "arn:aws:kafka:us-west-2:111122223333:group/my-cluster/cluster-id/*"


def statement(action: str, resource: str) -> dict:
    return {"Effect": "Allow", "Principal": {"AWS": "scraper-role-arn"}, "Action": action, "Resource": resource}


POLICY_DOCUMENT = {"Version": "2012-10-17", "Statement": [
    statement("kafka-cluster:Connect", CLUSTER), statement("kafka-cluster:DescribeTopic", TOPICS),
    statement("kafka-cluster:DescribeGroup", GROUPS)]}
POLICY = ('<h3 id="prom-msk-kafka-exporter-access-role">Grant one scraper</h3>'
          '<pre class="programlisting"><code class="nohighlight">aws amp describe-scraper \\\n --scraper-id '
          '<em>scraper-id</em></code></pre><p>Save the following policy as <code>policy.json</code>.</p>'
          '<pre class="programlisting"><code class="json">'
          + json.dumps(POLICY_DOCUMENT, indent=2).replace("{", "<span>{</span>", 1) + '</code></pre>')
APPLY = '<h3 id="prom-msk-kafka-exporter-access-apply">Apply the policy</h3><p>Apply it.</p>'


def page(*parts: str) -> str:
    return f'<html><div id="main-col-body">{"".join(parts)}<div class="prev-next"></div></html>'


PAGE = page(PREREQUISITES, CREATE, ACCESS, POLICY, APPLY)


def test_the_cluster_member_the_actions_their_resources_and_the_refusal_are_copied_with_what_each_names():
    built = f.build(PAGE)
    assert {key: value for key, value in built["exporter"].items() if key != "sentence"} == {
        "member": "kafkaConfiguration", "clusterMember": "clusterArn", "cluster": "the cluster"}
    assert built["access"]["grants"] == [
        {"action": "kafka-cluster:Connect", "on": "the cluster"},
        {"action": "kafka-cluster:DescribeTopic", "on": "its topics"},
        {"action": "kafka-cluster:DescribeGroup", "on": "its consumer groups"}]
    assert built["policy"] == [
        {"action": "kafka-cluster:Connect", "resource": CLUSTER},
        {"action": "kafka-cluster:DescribeTopic", "resource": TOPICS},
        {"action": "kafka-cluster:DescribeGroup", "resource": GROUPS}]
    assert {key: value for key, value in built["refused"].items() if key != "sentence"} == {
        "clusters": "Serverless", "namespace": "kafka-cluster"}
    assert built["refused"]["sentence"] == ("Serverless clusters do not accept cluster policies with kafka-cluster "
                                            "actions.")


@pytest.mark.parametrize("changed", [
    # A section gone, or a sentence reworded.
    PAGE.replace("prom-msk-kafka-exporter-access-role", "prom-msk-kafka-exporter-grant-one"),
    PAGE.replace("provide a\n <code", "give a\n <code"),
    PAGE.replace("the following actions:", "these actions:"),
    PAGE.replace("do not accept cluster\n policies", "refuse cluster\n policies"),
    # An item that is not an action and what it is on, an action listed twice, or a second list.
    PAGE.replace("on its topics", "for its topics"),
    PAGE.replace("kafka-cluster:DescribeGroup</code>", "kafka-cluster:DescribeTopic</code>"),
    PAGE.replace("</div><p>Without", GRANTS + "</div><p>Without"),
    # A policy that is not JSON, grants several actions in a statement, or other actions than the list.
    PAGE.replace('"Statement"', "Statement"),
    PAGE.replace('"Action": "kafka-cluster:Connect"', '"Action": ["kafka-cluster:Connect"]'),
    PAGE.replace('"Action": "kafka-cluster:DescribeGroup"', '"Action": "kafka-cluster:AlterGroup"'),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(changed):
    assert changed != PAGE
    with pytest.raises(ValueError):
        f.build(changed)


def test_the_file_is_stale_when_the_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build(PAGE)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, PAGE)
    assert f.stale(vendored, PAGE.replace("group/my-cluster/cluster-id/*", "group/my-cluster/cluster-id/payments-*"))


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
