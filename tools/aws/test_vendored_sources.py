#!/usr/bin/env python3
"""Tests for vendored_sources.py, the flow every fetcher using it shares, through each of them and on its own."""

from __future__ import annotations

import email.message
import http.client
import io
import json
import urllib.error

import pytest

import fetch_apigateway_roles
import fetch_batch_roles
import fetch_bedrock_guardrail_permissions
import fetch_bedrock_managed_agents_routes
import fetch_bedrock_prompt_permissions
import fetch_bedrock_reranking_permissions
import fetch_bedrock_responses_routes
import fetch_bedrock_scope_permissions
import fetch_dynamodb_global_tables_permissions
import fetch_dynamodb_request_keys
import fetch_dynamodb_required_permissions
import fetch_dynamodb_stream_view_type
import fetch_glue_iceberg_rest_translations
import fetch_iam_access_denied_messages
import fetch_iam_principal_types
import fetch_instance_scheduler_permissions
import fetch_lambda_permissions
import fetch_iam_slr_refusals
import fetch_required_resource_types
import fetch_resource_policy_requirements
import fetch_s3tables_conditions
import fetch_s3tables_iceberg_rest_members
import fetch_s3tables_iceberg_rest_translations
import fetch_tagging_api_permissions
import fetch_tagging_api_request_keys
import regen_iam_authorized_actions
import regen_request_condition_keys
import vendored_sources

FETCHERS = (fetch_bedrock_guardrail_permissions, fetch_bedrock_managed_agents_routes, fetch_bedrock_prompt_permissions,
            fetch_bedrock_reranking_permissions, fetch_bedrock_responses_routes, fetch_bedrock_scope_permissions,
            fetch_dynamodb_global_tables_permissions, fetch_dynamodb_request_keys, fetch_dynamodb_required_permissions,
            fetch_dynamodb_stream_view_type,
            fetch_glue_iceberg_rest_translations, fetch_iam_access_denied_messages, fetch_iam_principal_types,
            fetch_iam_slr_refusals, fetch_instance_scheduler_permissions, fetch_lambda_permissions,
            fetch_resource_policy_requirements, fetch_s3tables_conditions, fetch_s3tables_iceberg_rest_members,
            fetch_s3tables_iceberg_rest_translations, fetch_tagging_api_permissions, fetch_tagging_api_request_keys)


def unreachable(url: str) -> str:
    raise OSError("offline")


@pytest.mark.parametrize("fetcher", FETCHERS, ids=lambda fetcher: fetcher.__name__)
@pytest.mark.parametrize("argv", [[], ["--verify"]])
def test_an_unreachable_source_fails_with_its_own_status_and_writes_nothing(fetcher, argv, monkeypatch, tmp_path):
    monkeypatch.setattr(fetcher, "OUTPUT", tmp_path / "vendored.json")
    assert fetcher.main(argv, fetch=unreachable) == 2
    assert not (tmp_path / "vendored.json").exists()


def test_a_file_is_stale_once_a_field_it_compares_differs_its_date_aside():
    vendored = {"_source": {"retrieved": "2000-01-01"}, "kept": 1, "other": 2}
    assert not vendored_sources.stale(vendored, {"_source": {}, "kept": 1, "other": 3}, ("kept",))
    assert vendored_sources.stale(vendored, {"_source": {}, "kept": 1, "other": 3}, ("kept", "other"))


def test_the_file_is_written_from_every_source_read_and_then_verified_against_them(monkeypatch, tmp_path, capsys):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    output = tmp_path / "vendored.json"
    served = {"a": "1", "b": "2"}

    def run(argv: list[str]) -> int:
        return vendored_sources.run(argv, "Vendor a and b.", "/x/fetch_ab.py", output, ("a", "b"), ("sum",),
                                    served.__getitem__, lambda fetch: {"sum": int(fetch("a")) + int(fetch("b"))},
                                    "the pages", "ab-sync", lambda built: f"sum {built['sum']}")

    assert run([]) == 0
    assert json.loads(output.read_text()) == {"sum": 3}
    assert run(["--verify"]) == 0
    served["b"] = "5"
    assert run(["--verify"]) == 1
    assert "vendored.json no longer matches the pages: run tools/aws/fetch_ab.py and then make ab-sync" in (
        capsys.readouterr().err)


def test_a_file_the_code_reads_names_no_make_target_to_run_after(monkeypatch, tmp_path, capsys):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    output = tmp_path / "vendored.json"
    output.write_text(json.dumps({"sum": 0}))
    assert vendored_sources.run(["--verify"], "Vendor a.", "/x/fetch_a.py", output, ("a",), ("sum",),
                                {"a": "1"}.__getitem__, lambda fetch: {"sum": int(fetch("a"))}, "the pages", None,
                                lambda built: "") == 1
    assert capsys.readouterr().err.rstrip().endswith("no longer matches the pages: run tools/aws/fetch_a.py")


def test_sources_a_function_reads_are_the_pages_one_leads_to(monkeypatch, tmp_path):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    output = tmp_path / "vendored.json"
    served = {"index": "a b", "a": "1", "b": "2"}

    def read(fetch) -> dict[str, str]:
        return {url: fetch(url) for url in ["index", *fetch("index").split()]}

    def run(argv: list[str], fetch) -> int:
        return vendored_sources.run(argv, "Vendor the pages an index lists.", "/x/fetch_index.py", output, read,
                                    ("sum",), fetch, lambda pages: {"sum": sum(int(pages(url))
                                                                               for url in pages("index").split())},
                                    "the pages", None, lambda built: f"sum {built['sum']}")

    assert run([], served.__getitem__) == 0
    assert json.loads(output.read_text()) == {"sum": 3}
    served["index"] = "a"
    assert run(["--verify"], served.__getitem__) == 1
    assert run(["--verify"], unreachable) == 2


def _refused(code: int, retry_after: str | None = None) -> urllib.error.HTTPError:
    headers = email.message.Message()
    if retry_after is not None:
        headers["Retry-After"] = retry_after
    return urllib.error.HTTPError("https://pages.test/page", code, "refused", headers, io.BytesIO(b""))


def _answers(*outcomes):
    """A stand-in for urlopen that gives each outcome in turn: a page's bytes, or an error to raise. Returns it with
    the URLs it was asked for."""
    asked, queue = [], list(outcomes)

    def opener(request, timeout):
        asked.append(request.full_url)
        outcome = queue.pop(0)
        if isinstance(outcome, Exception):
            raise outcome
        return io.BytesIO(outcome)

    return opener, asked


URL = "https://pages.test/page"


def test_a_page_is_asked_for_once_by_the_checks_that_share_a_directory(monkeypatch, tmp_path):
    monkeypatch.setenv(vendored_sources.PAGES_VARIABLE, str(tmp_path / "pages"))
    opener, asked = _answers(b"the page", b"as JSON", b"another")

    assert [vendored_sources.fetch_bytes(URL, opener=opener) for _ in range(2)] == [b"the page"] * 2
    # Another request for it may be answered otherwise.
    assert vendored_sources.fetch_bytes(URL, headers={"Accept": "application/json"}, opener=opener) == b"as JSON"
    assert vendored_sources.fetch_bytes(URL + "2", opener=opener) == b"another"
    assert asked == [URL, URL, URL + "2"]
    assert len(list((tmp_path / "pages").iterdir())) == 3


def test_a_page_that_cannot_be_read_is_not_kept(monkeypatch, tmp_path):
    monkeypatch.setenv(vendored_sources.PAGES_VARIABLE, str(tmp_path))
    opener, asked = _answers(_refused(404), b"the page")

    with pytest.raises(urllib.error.HTTPError):
        vendored_sources.fetch_bytes(URL, opener=opener)
    assert vendored_sources.fetch_bytes(URL, opener=opener) == b"the page"
    assert asked == [URL, URL]


def test_each_page_is_asked_for_when_no_directory_is_named(monkeypatch):
    monkeypatch.delenv(vendored_sources.PAGES_VARIABLE, raising=False)
    opener, asked = _answers(b"before", b"after")

    assert [vendored_sources.fetch_bytes(URL, opener=opener) for _ in range(2)] == [b"before", b"after"]
    assert asked == [URL, URL]


def test_a_request_to_github_carries_the_token_where_it_is_set_and_no_other_does(monkeypatch):
    seen = []

    def opener(request, timeout):
        seen.append((request.full_url, request.get_header("Authorization"),
                     request.unredirected_hdrs.get("Authorization")))
        return io.BytesIO(b"the page")

    monkeypatch.delenv(vendored_sources.PAGES_VARIABLE, raising=False)
    monkeypatch.setenv(vendored_sources.GITHUB_TOKEN_VARIABLE, "job-token")
    for url in ("https://api.github.com/repos/aws/aws-emulator/contents/x",
                "https://raw.githubusercontent.com/aws/aws-emulator/main/x",
                "https://codeload.github.com/aws/api-models-aws/tar.gz/refs/heads/main",
                "http://api.github.com/repos/aws/x", "https://docs.aws.amazon.com/x.html",
                "https://api.github.com.pages.test/x"):
        vendored_sources.fetch_bytes(url, opener=opener)
    vendored_sources.fetch_bytes("https://api.github.com/x", headers={"Authorization": "Bearer mine"}, opener=opener)
    monkeypatch.delenv(vendored_sources.GITHUB_TOKEN_VARIABLE)
    vendored_sources.fetch_bytes("https://api.github.com/y", opener=opener)

    # GitHub's hosts alone, over HTTPS, get the token, and none follows a redirect to another host.
    assert seen == [
        ("https://api.github.com/repos/aws/aws-emulator/contents/x", "Bearer job-token", "Bearer job-token"),
        ("https://raw.githubusercontent.com/aws/aws-emulator/main/x", "Bearer job-token", "Bearer job-token"),
        ("https://codeload.github.com/aws/api-models-aws/tar.gz/refs/heads/main", "Bearer job-token",
         "Bearer job-token"),
        ("http://api.github.com/repos/aws/x", None, None),
        ("https://docs.aws.amazon.com/x.html", None, None),
        ("https://api.github.com.pages.test/x", None, None),
        ("https://api.github.com/x", "Bearer mine", None),
        ("https://api.github.com/y", None, None)]


def test_a_429_is_asked_again_after_the_seconds_its_retry_after_names():
    opener, asked = _answers(_refused(429, "3"), b"the page")
    slept: list[float] = []

    assert vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append) == b"the page"
    assert slept == [3.0]
    assert asked == [URL, URL]


def test_a_503_is_asked_again_after_the_wait_to_the_http_date_its_retry_after_names():
    opener, _ = _answers(_refused(503, "Tue, 14 Nov 2023 22:13:30 GMT"), b"the page")
    slept: list[float] = []

    vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append, now=lambda: 1700000000.0)

    assert slept == [10.0]


@pytest.mark.parametrize("status", [502, 504])
def test_an_answer_of_a_gateway_is_asked_again_too(status):
    opener, asked = _answers(_refused(status), b"the page")
    slept: list[float] = []

    assert vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append) == b"the page"
    assert slept == [2.0]
    assert asked == [URL, URL]


@pytest.mark.parametrize("failure", [
    ConnectionResetError(104, "Connection reset by peer"),
    http.client.RemoteDisconnected("Remote end closed connection without response"),
    urllib.error.URLError(ConnectionRefusedError(111, "Connection refused")),
    urllib.error.URLError(BrokenPipeError(32, "Broken pipe")),
    ConnectionAbortedError(103, "Software caused connection abort"),
])
def test_a_page_whose_connection_is_refused_or_breaks_is_asked_again(failure):
    opener, asked = _answers(failure, b"the page")
    slept: list[float] = []

    assert vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append) == b"the page"
    assert slept == [2.0]
    assert asked == [URL, URL]


def test_a_connection_reset_while_the_page_is_read_is_asked_again():
    class Reset(io.BytesIO):
        def read(self, *args):
            raise ConnectionResetError(104, "Connection reset by peer")

    responses = [Reset(), io.BytesIO(b"the page")]
    slept: list[float] = []

    assert vendored_sources.fetch_bytes(URL, opener=lambda request, timeout: responses.pop(0),
                                        sleep=slept.append) == b"the page"
    assert slept == [2.0]


def test_without_a_retry_after_each_wait_is_twice_the_last():
    opener, asked = _answers(_refused(429), _refused(503), *[_refused(429)] * 3, b"the page")
    slept: list[float] = []

    assert vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append) == b"the page"
    assert slept == [2.0, 4.0, 8.0, 16.0, 32.0]
    assert len(asked) == 6


def test_a_page_that_stays_refused_fails_once_its_attempts_are_spent():
    opener, asked = _answers(*[_refused(429)] * vendored_sources.ATTEMPTS)
    slept: list[float] = []

    with pytest.raises(urllib.error.HTTPError) as failed:
        vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append)

    assert failed.value.code == 429
    assert len(asked) == vendored_sources.ATTEMPTS
    assert len(slept) == vendored_sources.ATTEMPTS - 1


def test_waits_stop_once_they_would_pass_the_total_bound_without_sleeping_past_it():
    opener, asked = _answers(_refused(429, "100"), _refused(429, "100"), b"the page")
    slept: list[float] = []

    with pytest.raises(urllib.error.HTTPError):
        vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append)

    assert slept == [100.0]
    assert len(asked) == 2


def test_a_single_wait_past_the_bound_fails_at_once():
    opener, asked = _answers(_refused(429, str(int(vendored_sources.WAIT_LIMIT_SECONDS) + 1)), b"the page")
    slept: list[float] = []

    with pytest.raises(urllib.error.HTTPError):
        vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append)

    assert slept == []
    assert len(asked) == 1


@pytest.mark.parametrize("failure", [
    _refused(404),
    urllib.error.URLError(OSError(-2, "Name or service not known")),
    TimeoutError("The read operation timed out"),
])
def test_any_other_failure_is_raised_at_once_and_not_asked_again(failure):
    opener, asked = _answers(failure, b"the page")
    slept: list[float] = []

    with pytest.raises(OSError) as failed:
        vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append)

    assert failed.value is failure
    assert slept == []
    assert len(asked) == 1


def test_a_retry_policy_asks_again_for_any_failure_in_the_given_number_of_tries():
    opener, asked = _answers(OSError("timed out"), OSError("connection reset"), b"the page")
    slept: list[float] = []

    assert vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append, attempts=3,
                                        retry=lambda error: True) == b"the page"
    assert slept == [2.0, 4.0]
    assert len(asked) == 3


def test_a_retry_after_is_read_only_for_an_answer_asked_again_by_itself():
    opener, _ = _answers(_refused(404, "30"), _refused(429, "30"), b"the page")
    slept: list[float] = []

    assert vendored_sources.fetch_bytes(URL, opener=opener, sleep=slept.append,
                                        retry=lambda error: True) == b"the page"
    assert slept == [2.0, 30.0]


@pytest.mark.parametrize("fetch", [vendored_sources.fetch_url, fetch_apigateway_roles.fetch_url,
                                   fetch_batch_roles.fetch_url])
def test_a_fetcher_reading_a_page_as_text_asks_again_for_a_refused_one(fetch, monkeypatch):
    opener, asked = _answers(_refused(503), "the page\u2019s text".encode("utf-8"))
    slept: list[float] = []
    monkeypatch.setattr(vendored_sources.urllib.request, "urlopen", opener)
    monkeypatch.setattr(vendored_sources.time, "sleep", slept.append)

    assert fetch(URL) == "the page\u2019s text"
    assert slept == [2.0]
    assert asked == [URL, URL]


def test_the_request_carries_the_agent_and_the_headers_given():
    requests = []

    def opener(request, timeout):
        requests.append(request)
        return io.BytesIO(b"{}")

    vendored_sources.fetch_bytes(URL, "floci-test", headers={"Accept": "application/json"}, opener=opener,
                                 timeout=30)

    assert requests[0].get_header("User-agent") == "floci-test"
    assert requests[0].get_header("Accept") == "application/json"


def test_each_member_has_a_line_and_the_last_no_comma():
    assert vendored_sources.member_lines({"A": {"type": "string"}, "B": [1, 2]}, "    ") == [
        '    "A": {"type": "string"},', '    "B": [1, 2]']
    assert vendored_sources.member_lines({}, "  ") == []


def test_an_opened_object_has_a_line_for_each_of_its_members():
    document = {"_source": {"pages": ["one", "two"]}, "types": {"A": {"b": [1, {"c": None}]}, "D": {}}, "none": {},
                "said": "\u201cso\u201d"}
    assert vendored_sources.render_rows(document) == r"""{
  "_source": {
    "pages": ["one", "two"]
  },
  "types": {
    "A": {"b": [1, {"c": null}]},
    "D": {}
  },
  "none": {},
  "said": "\u201cso\u201d"
}
"""
    for opened in range(5):
        assert json.dumps(json.loads(vendored_sources.render_rows(document, opened))) == json.dumps(document)


@pytest.mark.parametrize("generator", [fetch_required_resource_types, regen_iam_authorized_actions,
                                       regen_request_condition_keys], ids=lambda module: module.__name__)
def test_a_vendored_table_is_as_its_generator_writes_it(generator):
    text = generator.OUTPUT.read_text(encoding="utf-8")
    assert generator.render(json.loads(text)) == text
