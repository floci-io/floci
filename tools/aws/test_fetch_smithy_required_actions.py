#!/usr/bin/env python3
"""Tests for fetch_smithy_required_actions.py, on archives laid out as AWS's Smithy API models repository is."""
from __future__ import annotations

import http.server
import io
import json
import tarfile
import threading
import urllib.request

import pytest

import fetch_smithy_required_actions as f


def model(namespace: str | None, **operations: dict) -> dict:
    service = {"type": "service", "traits": {"aws.api#service": {"sdkId": "Svc", **(
        {"arnNamespace": namespace} if namespace else {})}}}
    return {"smithy": "2.0", "shapes": {"com.amazonaws.svc#Svc": service, **{
        f"com.amazonaws.svc#{name}": {"type": "operation", "traits": traits} for name, traits in operations.items()}}}


def archive(**models: dict) -> bytes:
    held = io.BytesIO()
    with tarfile.open(fileobj=held, mode="w:gz") as tar:
        for path, content in {"api-models-aws-main/README.md": b"models", **{
                f"api-models-aws-main/models/{name}/service/2020-01-01/{name}-2020-01-01.json":
                    json.dumps(content).encode() for name, content in models.items()}}.items():
            info = tarfile.TarInfo(path)
            info.size = len(content)
            tar.addfile(info, io.BytesIO(content))
    return held.getvalue()


LAMBDA = model("lambda", CreateWebFunction={"aws.iam#requiredActions": ["lambda:PassNetworkConnector", "iam:PassRole"]},
               PutResourcePolicy={"aws.iam#iamAction": {"requiredActions": ["lambda:AddPermission"]},
                                  "aws.iam#requiredActions": ["lambda:RemovePermission"]},
               GetFunction={"aws.iam#iamAction": {"documentation": "Grants permission to get a function"}})


def test_each_operations_required_actions_are_read_by_its_services_namespace_and_its_name():
    built = f.build(archive(svc=LAMBDA, unnamed=model(None, Run={"aws.iam#requiredActions": ["svc:Other"]})), "abc")
    # An operation requiring nothing, and a model whose service names no namespace, give none.
    assert built["requiredActions"] == {
        "lambda:CreateWebFunction": ["iam:PassRole", "lambda:PassNetworkConnector"],
        "lambda:PutResourcePolicy": ["lambda:AddPermission", "lambda:RemovePermission"]}
    assert built["_source"]["commit"] == "abc"


def test_models_whose_layout_or_traits_changed_are_refused():
    with pytest.raises(ValueError, match="holds no model requiring an action"):
        f.build(archive(svc=model("lambda", GetFunction={})), "abc")
    with pytest.raises(ValueError, match="which are no actions"):
        f.build(archive(svc=model("lambda", Run={"aws.iam#requiredActions": ["PassRole"]})), "abc")


def test_the_file_is_stale_when_the_models_say_something_else():
    vendored = f.build(archive(svc=LAMBDA), "abc")
    assert not f.stale(vendored, archive(svc=LAMBDA), "def")
    changed = model("lambda", CreateWebFunction={"aws.iam#requiredActions": ["iam:PassRole"]})
    assert f.stale(vendored, archive(svc=changed), "def")


API = "https://api.github.com/repos/aws/api-models-aws/commits/main"


@pytest.mark.parametrize("url", [
    API,
    "https://api.github.com/repos/aws/api-models-aws/git/commits/main",
])
def test_the_token_goes_to_the_api_host_over_https(url):
    assert f.github_auth_headers(url, {"GITHUB_TOKEN": "t0ken"}) == {"Authorization": "Bearer t0ken"}


@pytest.mark.parametrize("url", [
    "https://codeload.github.com/aws/api-models-aws/tar.gz/refs/heads/main",
    "https://raw.githubusercontent.com/aws/api-models-aws/main/README.md",
    "https://api.github.com.example.test/repos/aws/api-models-aws/commits/main",
    "http://api.github.com/repos/aws/api-models-aws/commits/main",
])
def test_the_token_goes_to_no_other_host_or_scheme(url):
    assert f.github_auth_headers(url, {"GITHUB_TOKEN": "t0ken"}) == {}


@pytest.mark.parametrize("environ", [{}, {"GITHUB_TOKEN": ""}])
def test_no_header_without_the_variable(environ):
    assert f.github_auth_headers(API, environ) == {}


def test_the_token_is_dropped_when_a_redirect_names_another_host():
    handler = f._DropAuthorizationOnOtherHosts()
    request = urllib.request.Request(API, headers={"Authorization": "Bearer t0ken"})

    same_host = handler.redirect_request(request, None, 302, "Found", {},
                                         "https://api.github.com/repos/aws/api-models-aws/commits/other")
    other_host = handler.redirect_request(request, None, 302, "Found", {},
                                          "https://objects.example.test/archive")

    assert same_host.get_header("Authorization") == "Bearer t0ken"
    assert not other_host.has_header("Authorization")


def test_a_redirect_to_another_host_is_followed_without_the_token():
    seen = {}

    class Server(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            seen[self.path] = self.headers.get("Authorization")
            if self.path == "/first":
                self.send_response(302)
                self.send_header("Location", f"http://localhost:{self.server.server_port}/second")
                self.end_headers()
            else:
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"ok")

        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Server)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        request = urllib.request.Request(f"http://127.0.0.1:{server.server_port}/first",
                                         headers={"Authorization": "Bearer t0ken"})
        with f._OPENER.open(request, timeout=10) as response:
            assert response.read() == b"ok"
    finally:
        server.shutdown()
        server.server_close()

    assert seen == {"/first": "Bearer t0ken", "/second": None}
