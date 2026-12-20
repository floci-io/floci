#!/usr/bin/env python3
"""Tests for fetch_bedrock_reranking_permissions.py, on pages in the Amazon Bedrock user guide's and API reference's
markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_reranking_permissions as f
import vendored_sources

RERANK = "bedrock:InvokeModel, optionally scoped to the reranking models"
BOTH = ("bedrock:InvokeModel, optionally scoped to the reranking models and to the models to use for generating "
        "responses.")
ROWS = [
    ("Use reranking independently", ["bedrock:Rerank", RERANK], None),
    ("Use reranking in a <b>Retrieve</b> workflow", ["bedrock:Retrieve"], ["bedrock:Rerank", RERANK]),
    ("Use reranking in a <b>RetrieveAndGenerate</b> workflow",
     ["bedrock:RetrieveAndGenerate", "bedrock:Rerank", BOTH], None),
]
DIRECTLY = ('<p>To use <a href="https://docs.aws.amazon.com/bedrock/latest/APIReference/API_agent-runtime_Rerank.html">'
            'Rerank</a> directly with a list of sources, the user role needs permissions to use both the '
            '<code class="code">bedrock:Rerank</code> and <code class="code">bedrock:InvokeModel</code> actions. '
            'Similarly, to prevent usage of a reranking model, you must deny permissions for both actions.</p>')
RERANKER = "The ARN of the reranker model."
GENERATOR = "The ARN of the foundation model or inference profile used to generate a response."


def cell(permissions: list[str] | None) -> str:
    if permissions is None:
        return '<td tabindex="-1">N/A</td>'
    return ('<td tabindex="-1">\n<div class="itemizedlist">\n<ul class="itemizedlist">'
            + "".join(f'<li class="listitem">\n<p>{each}</p>\n</li>' for each in permissions)
            + "</ul></div>\n</td>")


def prerequisites(rows=None, directly: str = DIRECTLY) -> str:
    header = ("<thead>\n<tr>\n<th>Use case</th>\n<th>User permissions needed</th>\n"
              "<th>Amazon Bedrock Knowledge Bases service role permissions needed</th>\n</tr>\n</thead>")
    body = "".join(f'\n<tr>\n<td tabindex="-1">{use}</td>\n{cell(user)}\n{cell(role)}\n</tr>'
                   for use, user, role in (ROWS if rows is None else rows))
    return f'<html><body>{directly}<table id="d0e1">{header}{body}</table></body></html>'


def member(owner: str, name: str, said: str, kind: str = "<p>Type: String</p>") -> str:
    return (f'<dt id="bedrock-{owner}-{name}"><span class="term">\n<b>\n{name}\n</b>\n</span></dt>\n'
            f'<dd>\n<p>{said}</p>\n{kind}\n<p>Required: Yes</p>\n</dd>')


def of(shape: str, array: bool = False) -> str:
    return (f'<p>Type: {"Array of " if array else ""}<a href="./API_agent-runtime_{shape}.html">{shape}</a> '
            f'object{"s" if array else ""}</p>')


def api(*members: str) -> str:
    return "<html><body><dl>" + "".join(members) + "</dl></body></html>"


def request(operation: str) -> str:
    return f"agent-runtime_{operation}-request"


def shape(name: str) -> str:
    return f"Type-agent-runtime_{name}"


def pages(reranker: str = RERANKER, generator: str = GENERATOR, kind: str = "<p>Type: String</p>") -> dict[str, str]:
    """The client's operations and the pages their requests lead to: Rerank naming its reranker model, and
    RetrieveAndGenerate the model generating its response and, in each knowledge base of a list, a reranker model."""
    reranking = api(member(shape("RerankingConfiguration"), "bedrockRerankingConfiguration",
                           "Contains configurations for an Amazon Bedrock reranker.",
                           of("BedrockRerankingConfiguration")))
    bedrock = api(member(shape("BedrockRerankingConfiguration"), "modelArn", reranker, kind))
    return {
        f.OPERATIONS_PAGE: ('<ul><li class="listitem">\n<p>\n<a href="./API_agent-runtime_Rerank.html">Rerank</a>\n'
                            '</p>\n</li><li class="listitem">\n<p>\n<a href="./API_agent-runtime_RetrieveAndGenerate'
                            '.html">RetrieveAndGenerate</a>\n</p>\n</li></ul>'),
        f.api_page("Rerank"): api(
            member(request("Rerank"), "rerankingConfiguration", "Contains configurations for reranking.",
                   of("RerankingConfiguration")),
            # A member of the response, under another owner, is not walked: its page is not served.
            member("agent-runtime_Rerank-response", "results", "An array of objects.", of("RerankResult", True))),
        f.api_page("RetrieveAndGenerate"): api(
            member(request("RetrieveAndGenerate"), "knowledgeBases", "The knowledge bases.",
                   of("KnowledgeBase", True))),
        f.api_page("KnowledgeBase"): api(
            member(shape("KnowledgeBase"), "modelArn", generator),
            member(shape("KnowledgeBase"), "rerankingConfiguration", "Contains configurations for reranking.",
                   of("RerankingConfiguration"))),
        f.api_page("RerankingConfiguration"): reranking,
        f.api_page("BedrockRerankingConfiguration"): bedrock,
    }


def served(prerequisites_page: str | None = None, **api_pages):
    return {f.PAGE: prerequisites() if prerequisites_page is None else prerequisites_page,
            **pages(**api_pages)}.__getitem__


def test_each_use_of_reranking_is_copied_with_its_operation_and_permissions():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE, f.OPERATIONS_PAGE]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_bedrock_reranking_permissions.py"
    invoke = {"action": "bedrock:InvokeModel", "permission": RERANK, "models": ["reranking"]}
    assert built["uses"] == [
        {"useCase": "Use reranking independently", "operation": "Rerank",
         "user": [{"action": "bedrock:Rerank", "permission": "bedrock:Rerank"}, invoke], "serviceRole": [],
         "sentence": "To use Rerank directly with a list of sources, the user role needs permissions to use both the "
                     "bedrock:Rerank and bedrock:InvokeModel actions."},
        {"useCase": "Use reranking in a Retrieve workflow", "operation": "Retrieve",
         "user": [{"action": "bedrock:Retrieve", "permission": "bedrock:Retrieve"}],
         "serviceRole": [{"action": "bedrock:Rerank", "permission": "bedrock:Rerank"}, invoke]},
        {"useCase": "Use reranking in a RetrieveAndGenerate workflow", "operation": "RetrieveAndGenerate",
         "user": [{"action": "bedrock:RetrieveAndGenerate", "permission": "bedrock:RetrieveAndGenerate"},
                  {"action": "bedrock:Rerank", "permission": "bedrock:Rerank"},
                  {"action": "bedrock:InvokeModel", "permission": BOTH, "models": ["reranking", "generating"]}],
         "serviceRole": []},
    ]


def test_each_string_member_naming_a_model_is_copied_with_its_path_a_list_step_being_a_star():
    assert f.build(served())["members"] == [
        {"operation": "Rerank", "path": "rerankingConfiguration.bedrockRerankingConfiguration.modelArn",
         "model": "reranking", "sentence": RERANKER},
        {"operation": "RetrieveAndGenerate", "path": "knowledgeBases.*.modelArn", "model": "generating",
         "sentence": GENERATOR},
        {"operation": "RetrieveAndGenerate",
         "path": "knowledgeBases.*.rerankingConfiguration.bedrockRerankingConfiguration.modelArn",
         "model": "reranking", "sentence": RERANKER},
    ]


@pytest.mark.parametrize("words", ["The ARN of the reranker model to use.", "The ARN of the Bedrock reranking model."])
def test_each_wording_the_reference_names_a_reranker_model_in_is_read(words):
    members = f.build(served(reranker=words))["members"]
    assert [each["sentence"] for each in members if each["model"] == "reranking"] == [words, words]


@pytest.mark.parametrize("prerequisites_page, message", [
    (prerequisites([("Use reranking in a <b>Retrieve</b> flow", ["bedrock:Retrieve"], None)]), "names no operation"),
    (prerequisites([ROWS[0], ("Use reranking in a <b>Retrieve</b> workflow",
                              ["bedrock:InvokeModel, optionally scoped to the embedding models"], None)]),
     "names no models"),
    (prerequisites([ROWS[0], ("Use reranking in a <b>Retrieve</b> workflow", ["bedrock:Retrieve on *"], None)]),
     "does not read"),
    (prerequisites([("Use reranking independently", ["bedrock:Rerank"], None)]), "its table gives"),
    (prerequisites(directly=DIRECTLY.replace("https://docs.aws.amazon.com/bedrock/latest/APIReference/"
                                             "API_agent-runtime_Rerank.html", "#rerank")), "without linking"),
    (prerequisites(directly=DIRECTLY.replace("directly with", "with")), "not one"),
    (prerequisites(directly=DIRECTLY + DIRECTLY), "not one"),
    ("<html><body>" + DIRECTLY + "</body></html>", "0 tables"),
])
def test_a_page_whose_wording_or_layout_changed_is_refused(prerequisites_page, message):
    with pytest.raises(ValueError, match=message):
        f.build(served(prerequisites_page))


@pytest.mark.parametrize("api_pages", [
    {"reranker": "The ARN of the reranking model that orders the results."},
    {"generator": "The ARN of the model used to generate a response."},
    {"kind": '<p>Type: <a href="./API_agent-runtime_ModelArn.html">ModelArn</a> object</p>'},
])
def test_a_member_naming_a_model_in_other_words_or_of_another_type_is_refused(api_pages):
    with pytest.raises(ValueError, match="does not read"):
        f.build(served(**api_pages))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(served())
    pages_now = {url: served()(url) for url in [f.PAGE, *pages()]}
    assert not f.stale(vendored, pages_now)
    assert f.stale(vendored, {**pages_now, f.PAGE: prerequisites(ROWS[:2])})
    assert f.stale(vendored, {**pages_now, **{url: page for url, page in pages(
        reranker="The ARN of the reranker model to use.").items()}})
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, pages_now)


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_pages(tmp_path, monkeypatch, capsys):
    pages_now = {f.PAGE: prerequisites(), **pages()}
    output = tmp_path / "bedrock-reranking-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages_now.__getitem__) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["uses"][0]["operation"] == "Rerank"
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 0
    pages_now[f.PAGE] = prerequisites(ROWS[:2])
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon Bedrock user guide" in capsys.readouterr().err
