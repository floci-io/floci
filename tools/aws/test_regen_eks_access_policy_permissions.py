#!/usr/bin/env python3
"""Tests for regen_eks_access_policy_permissions.py, on a page in the EKS user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_eks_access_policy_permissions as r

KEYS = ["apiGroups", "resources", "verbs", "nonResourceURLs"]
SHAPES = [["apiGroups", "resources", "verbs"], ["nonResourceURLs", "verbs"]]
SCOPES = ["cluster", "namespace"]
TD = '<td align="left" style="text-align: left;vertical-align: top;" tabindex="-1">'


def td(*values: str, words: str = "") -> str:
    codes = ", ".join(f'<code class="code">{value}</code>' for value in values)
    return f"{TD}<p>{codes}{words}</p></td>" if values or words else f"{TD}</td>"


def table(headers: list[str], *rows: list[str]) -> str:
    head = "".join(f'<th align="left">{header}</th>' for header in headers)
    body = "".join(f"<tr>{''.join(row)}</tr>" for row in rows)
    return (f'<div class="table-container"><div class="table-contents"><table id="d0e1"><thead><tr>{head}</tr>'
            f'</thead>{body}</table></div></div>')


THREE = ["Kubernetes API groups", "Kubernetes resources", "Kubernetes verbs (permissions)"]
FOUR = ["Kubernetes API groups", "Kubernetes nonResourceURLs", "Kubernetes resources", "Kubernetes verbs (permissions)"]
VIEW = table(THREE, [td("apps"), td("deployments", "replicasets"), td("get", "list", "watch")],
             [td(), td("pods"), td("get")])
ADMIN = table(FOUR, [td("*"), td(), td("*"), td("*")], [td(), td("*"), td(), td("*")])


CLUSTER_SCOPED = ("<p>When associated to an access entry, its access scope is typically the cluster, rather than a "
                  "Kubernetes namespace.</p>")
NAMESPACE_SCOPED = ("<p>When associated to an access entry, its access scope is typically one or more Kubernetes "
                    "namespaces.</p>")


def section(name: str, content: str, arn_name: str | None = None) -> str:
    return (f'<h2 id="access-policy-permissions-{name.lower()}">{name}</h2><p>This access policy ...</p>'
            f'<p><strong>ARN</strong> – <code class="code">\n            arn:aws:eks::aws:cluster-access-policy/'
            f'{arn_name or name}</code></p>{content}')


def page(*sections: str) -> str:
    if not sections:
        sections = (section("AmazonEKSViewPolicy", VIEW),
                    section("AmazonEKSClusterAdminPolicy", CLUSTER_SCOPED + ADMIN),
                    section("AmazonEKSAutoNodePolicy", "<p>This policy includes the following permissions ...</p>"))
    return ('<html><body><div id="main-col-body"><h1>Review access policy permissions</h1>'
            '<h2 id="access-policy-permissions-list">List all policies</h2><pre><code>{"accessPolicies": [{"arn": '
            '"arn:aws:eks::aws:cluster-access-policy/AmazonEKSAdminPolicy"}]}</code></pre>'
            + "".join(sections)
            + '<h2 id="access-policy-updates">Access policy updates</h2>'
            + table(["Change", "Description", "Date"], [td("x"), td("y"), td("z")])
            + '</div><div id="main-col-footer"></div></body></html>')


def creator_page(*policies: str) -> str:
    if not policies:
        policies = ("AmazonEKSClusterAdminPolicy",)
    commands = "".join(f"<pre><code>$ aws eks disassociate-access-policy --cluster-name &lt;CLUSTER_NAME&gt; \\\n"
                       f"--policy-arn arn:aws:eks::aws:cluster-access-policy/{policy}</code></pre>"
                       for policy in policies)
    return ('<html><body><div id="main-col-body"><h2 id="iam">Identity and access</h2>'
            '<p>arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy</p>'
            '<h3 id="iam-cluster-creator">Remove the cluster-admin permissions from the cluster creator principal</h3>'
            '<p>The API gives you flexibility to only disassociate an IAM principal from an Access Policy, in this '
            f'case the <code class="code">{policies[0]}</code>.</p>{commands}'
            '<h3 id="next">Next</h3><p>arn:aws:eks::aws:cluster-access-policy/AmazonEKSEditPolicy</p>'
            '</div><div id="main-col-footer"></div></body></html>')


def built(markup: str | None = None, creator: str | None = None) -> dict:
    return r.build(page() if markup is None else markup, creator_page() if creator is None else creator, SHAPES,
                   SCOPES, "botocore test")


def test_each_table_row_is_a_rule_keyed_as_the_amp_guide_prints_rules():
    document = built()
    assert document["accessPolicies"] == [
        {"name": "AmazonEKSViewPolicy", "arn": "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy",
         "rules": [{"apiGroups": ["apps"], "resources": ["deployments", "replicasets"],
                    "verbs": ["get", "list", "watch"]},
                   {"apiGroups": [""], "resources": ["pods"], "verbs": ["get"]}]},
        {"name": "AmazonEKSClusterAdminPolicy",
         "arn": "arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy", "typicalAccessScope": "cluster",
         "rules": [{"apiGroups": ["*"], "nonResourceURLs": [""], "resources": ["*"], "verbs": ["*"]},
                   {"apiGroups": [""], "nonResourceURLs": ["*"], "resources": [""], "verbs": ["*"]}]}]


def test_a_policy_described_in_words_is_listed_apart_and_a_section_without_an_arn_is_no_policy():
    assert built()["describedInWords"] == [
        {"name": "AmazonEKSAutoNodePolicy", "arn": "arn:aws:eks::aws:cluster-access-policy/AmazonEKSAutoNodePolicy"}]


def test_a_policy_has_the_access_scope_its_section_says_it_typically_has():
    document = built(page(section("AmazonEKSAdminPolicy", NAMESPACE_SCOPED + VIEW),
                          section("AmazonEKSClusterAdminPolicy", CLUSTER_SCOPED + ADMIN),
                          section("AmazonEKSViewPolicy", VIEW)))
    assert [policy.get("typicalAccessScope") for policy in document["accessPolicies"]] == ["namespace", "cluster", None]


def test_the_cluster_creator_has_the_policy_the_best_practices_section_names_with_its_typical_scope():
    assert built()["clusterCreator"] == {
        "policy": "AmazonEKSClusterAdminPolicy",
        "arn": "arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy",
        "accessScope": {"type": "cluster"}}


@pytest.mark.parametrize("creator, problem", [
    (creator_page("AmazonEKSClusterAdminPolicy", "AmazonEKSAdminPolicy"), "names 2 access policies"),
    (creator_page("AmazonEKSAutoNodePolicy"), "gives no table"),
    (creator_page("AmazonEKSViewPolicy"), "states no typical access scope for AmazonEKSViewPolicy"),
    (creator_page().replace('id="iam-cluster-creator"', 'id="other"'), "has no section iam-cluster-creator"),
])
def test_a_reworded_creator_section_is_refused(creator, problem):
    with pytest.raises(ValueError, match=problem):
        built(creator=creator)


def test_words_in_parentheses_qualify_their_row_as_printed():
    qualified = table(THREE, [td(), td("configmaps", words=' (<code class="code">argocd-notifications-cm</code> only)'),
                              td("get")],
                      [td("coordination.k8s.io"), td("leases", words=" (kro controller lease only)"), td("patch")])
    document = built(page(section("AmazonEKSArgoCDPolicy", qualified),
                          section("AmazonEKSClusterAdminPolicy", CLUSTER_SCOPED + ADMIN)))
    assert document["accessPolicies"][0]["rules"] == [
        {"apiGroups": [""], "resources": ["configmaps"], "verbs": ["get"], "qualifier": "argocd-notifications-cm only"},
        {"apiGroups": ["coordination.k8s.io"], "resources": ["leases"], "verbs": ["patch"],
         "qualifier": "kro controller lease only"}]


def test_the_rule_keys_are_those_the_amp_guide_prints_with_lists_of_values():
    assert r.rule_shapes({"accessEntryPolicy": {"rules": [
        {"effect": "allow", "apiGroups": [""], "resources": ["pods"], "verbs": ["get"]},
        {"effect": "allow", "apiGroups": ["apps"], "resources": ["deployments"], "verbs": ["list"]},
        {"effect": "allow", "nonResourceURLs": ["/metrics"], "verbs": ["get"]}]}}) == SHAPES
    assert r.rule_keys(SHAPES) == KEYS
    with pytest.raises(ValueError, match="prints no rule"):
        r.rule_shapes({"accessEntryPolicy": {"rules": [{"effect": "allow"}]}})


def test_a_data_row_is_read_whatever_its_tag_carries():
    marked = VIEW.replace("</tr><tr>", '</tr><tr class="highlight">')
    assert marked != VIEW
    document = built(page(section("AmazonEKSViewPolicy", marked),
                          section("AmazonEKSClusterAdminPolicy", CLUSTER_SCOPED + ADMIN)))
    assert document["accessPolicies"][0]["rules"] == built()["accessPolicies"][0]["rules"]


@pytest.mark.parametrize("markup, problem", [
    (page(section("AmazonEKSViewPolicy", VIEW, arn_name="AmazonEKSEditPolicy")), "gives the section"),
    (page(section("AmazonEKSViewPolicy", table(["Kubernetes API groups", "Kubernetes kinds", "Verbs"],
                                               [td("apps"), td("Deployment"), td("get")]))),
     "names 0 of the rule keys"),
    (page(section("AmazonEKSViewPolicy", table(["Kubernetes API groups", "Kubernetes resources"],
                                               [td("apps"), td("pods")]))), "hold the keys of none of the rules"),
    (page(section("AmazonEKSViewPolicy", table(THREE, [td("apps"), td("pods")]))), "a row of 2 cells"),
    (page(section("AmazonEKSViewPolicy", table(THREE, []))), "a row of 0 cells"),
    (page(section("AmazonEKSViewPolicy", VIEW.replace("<tr><td", '<tr><th align="left">apps</th><td', 1))),
     "has 2 rows of header cells"),
    (page(section("AmazonEKSViewPolicy", VIEW), '<h2 id="access-policy-permissions-new">AmazonEKSNewPolicy</h2>'
          '<p><b>ARN</b>: arn:aws:eks::aws:cluster-access-policy/AmazonEKSNewPolicy</p>' + VIEW),
     "AmazonEKSNewPolicy, a name an access policy's ARN can end in, and gives it no ARN"),
    (page(section("AmazonEKSViewPolicy", table(THREE, [td("apps"), td("pods", words=" and more"), td("get")]))),
     "has words \"and more\" outside the values"),
    (page(section("AmazonEKSViewPolicy", table(THREE, [td("apps", words=" (a)"), td("pods", words=" (b)"),
                                                        td("get")]))), "in 2 cells"),
    (page(section("AmazonEKSViewPolicy", VIEW + VIEW)), "2 tables"),
    (page(section("AmazonEKSViewPolicy", table(THREE))), "without rows"),
    (page(section("AmazonEKSAutoNodePolicy", "<p>words</p>")), "no access policy a table"),
    (page(section("AmazonEKSClusterAdminPolicy", CLUSTER_SCOPED + CLUSTER_SCOPED + ADMIN)),
     "states 2 typical access scopes"),
    (page(section("AmazonEKSClusterAdminPolicy", CLUSTER_SCOPED.replace("the cluster", "a fleet").replace(
        "Kubernetes namespace", "group") + ADMIN)), "naming none of botocore's AccessScopeType values"),
])
def test_a_reworded_page_is_refused(markup, problem):
    with pytest.raises(ValueError, match=problem):
        built(markup)


def test_stale_compares_the_policies_only():
    document = built()
    assert not r.stale(dict(document, _source={"retrieved": "2000-01-01"}), built())
    assert r.stale(document, built(page(section("AmazonEKSViewPolicy", VIEW),
                                        section("AmazonEKSClusterAdminPolicy", CLUSTER_SCOPED + ADMIN))))


def test_check_names_what_is_malformed():
    document = built()
    assert r.check(document, SHAPES, SCOPES) == []
    assert r.check({}, SHAPES, SCOPES) == ["accessPolicies is not a list of access policies",
                                 "describedInWords is not a list of access policies",
                                 "clusterCreator does not name an access policy with rules"]
    view, admin = document["accessPolicies"]
    creator = document["clusterCreator"]
    assert r.check({"accessPolicies": [dict(view, arn="arn:aws:eks::aws:cluster-access-policy/Other"), admin],
                    "describedInWords": [], "clusterCreator": creator}, SHAPES, SCOPES) == [
        "accessPolicies[0] has the ARN arn:aws:eks::aws:cluster-access-policy/Other, not an access policy ARN of "
        "AmazonEKSViewPolicy"]
    none = "holds the keys of none of the rules the AMP guide prints"
    assert r.check({"accessPolicies": [dict(view, rules=[{"kinds": ["Pod"]}, {"verbs": []}, {"qualifier": ""}]),
                                       admin],
                    "describedInWords": [], "clusterCreator": creator}, SHAPES, SCOPES) == [
        f"accessPolicies[0].rules[0] {none}",
        "accessPolicies[0].rules[0] has the key kinds, which the AMP guide's rules do not",
        f"accessPolicies[0].rules[1] {none}",
        "accessPolicies[0].rules[1] gives verbs no list of values",
        f"accessPolicies[0].rules[2] {none}",
        "accessPolicies[0].rules[2] has a qualifier that is not words"]
    assert r.check({"accessPolicies": [dict(view, rules=[
        {"verbs": ["get"]}, {"apiGroups": [""], "resources": ["pods"]}, {"verbs": ["get"], "qualifier": "only"},
        {"nonResourceURLs": ["/metrics"], "verbs": ["get"]}]), admin],
                    "describedInWords": [], "clusterCreator": creator}, SHAPES, SCOPES) == [
        f"accessPolicies[0].rules[{number}] {none}" for number in range(3)]
    assert r.check(dict(document, accessPolicies=[view, dict(admin, typicalAccessScope="")]), SHAPES, SCOPES) == [
        "accessPolicies[1] has the typical access scope '', none of botocore's AccessScopeType values "
        "['cluster', 'namespace']",
        "clusterCreator's access scope is not its policy's typical one"]
    assert r.check(dict(document, accessPolicies=[view, dict(admin, typicalAccessScope="bogus")],
                        clusterCreator=dict(creator, accessScope={"type": "bogus"})), SHAPES, SCOPES) == [
        "accessPolicies[1] has the typical access scope 'bogus', none of botocore's AccessScopeType values "
        "['cluster', 'namespace']"]
    assert r.check(dict(document, clusterCreator=dict(creator, accessScope={"type": "namespace"})), SHAPES,
                   SCOPES) == ["clusterCreator's access scope is not its policy's typical one"]


def test_the_command_writes_and_verifies_the_file(tmp_path):
    output = tmp_path / "eks-access-policy-permissions.json"
    rules = tmp_path / "aps-eks-access-entry.json"
    rules.write_text(json.dumps({"accessEntryPolicy": {"rules": [
        {"effect": "allow", "apiGroups": [""], "resources": ["pods"], "verbs": ["get"]},
        {"effect": "allow", "nonResourceURLs": ["/metrics"], "verbs": ["get"]}]}}), encoding="utf-8")
    fetch = lambda url: creator_page() if url == r.CREATOR_PAGE else page()
    scopes = lambda data: (SCOPES, "botocore test")
    arguments = ["--output", str(output), "--rules", str(rules)]
    assert r.main(arguments, fetch=fetch, scope_types=scopes) == 0
    written = json.loads(output.read_text(encoding="utf-8"))
    assert len(written["accessPolicies"]) == 2 and written["clusterCreator"]["policy"] == "AmazonEKSClusterAdminPolicy"
    assert r.main(arguments + ["--check"], scope_types=scopes) == 0
    assert r.main(arguments + ["--verify"], fetch=fetch, scope_types=scopes) == 0
    reworded = lambda url: creator_page() if url == r.CREATOR_PAGE else page(
        section("AmazonEKSViewPolicy", VIEW), section("AmazonEKSClusterAdminPolicy", CLUSTER_SCOPED + ADMIN))
    assert r.main(arguments + ["--verify"], fetch=reworded, scope_types=scopes) == 1


def test_the_rendered_file_reads_back_as_built():
    document = built()
    assert json.loads(r.render(document)) == document


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    shapes = r.rule_shapes(json.loads(r.RULES_SOURCE.read_text(encoding="utf-8")))
    assert r.check(vendored, shapes, r.eks_access_scope_types()[0]) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_eks_access_policy_permissions.py"
    names = [policy["name"] for policy in vendored["accessPolicies"]]
    assert "AmazonEKSClusterAdminPolicy" in names and "AmazonEKSViewPolicy" in names
    assert vendored["clusterCreator"]["policy"] in names
