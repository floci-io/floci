"""The operations each API Gateway condition key is available during, as the Service Authorization Reference's two
pages give them."""
import json

import pytest

import fetch_apigateway_conditions as f

V1, V2 = f.PAGES


def row(key: str, description: str) -> str:
    return (f'<tr><td tabindex="-1"><a id="list_apigateway-{key}"></a><a href="#">{key}</a></td>'
            f'<td tabindex="-1">{description}</td><td tabindex="-1">String</td></tr>')


def page(*rows: str) -> str:
    return ('<html><body><h2 id="list_apigateway-policy-keys">Condition keys</h2><table><tr><th>Condition keys</th>'
            '<th>Description</th><th>Type</th></tr><tr><td>aws:RequestTag/${TagKey}</td><td>Filters access by '
            'tags</td><td>String</td></tr>' + "".join(rows) + "</table></body></html>")


V1_PAGE = page(
    row("apigateway:Request/ApiName", "Filters access by API name. Available during the CreateRestApi and "
                                      "UpdateRestApi operations"),
    row("apigateway:Request/ApiKeyRequired", "Filters access by whether an API key is required or not. Available "
                                             "during the CreateMethod and PutMethod operations. Also available as a "
                                             "collection during import and reimport"),
    row("apigateway:Request/RouteAuthorizationType", "Filters access by authorization type. Available during the "
                                                     "CreateMethod and PutMethod operations Also available as a "
                                                     "collection during import"),
    row("apigateway:Request/StageName", "Filters access by stage name of the deployment that you attempt to create. "
                                        "Available during the CreateDeployment operation"),
    row("apigateway:Resource/ApiName", "Filters access by API name of the existing RestApi resource. Available "
                                       "during UpdateRestApi and DeleteRestApi operations"))
V2_PAGE = page(
    row("apigateway:Request/AuthorizerType", "Filters access by type of authorizer in the request, for example "
                                             "REQUEST or JWT. Available during CreateAuthorizer and UpdateAuthorizer. "
                                             "Also available during import and reimport as an ArrayOfString"),
    row("apigateway:Request/EndpointType", "Filters access by endpoint type. Available during the CreateDomainName, "
                                           "UpdateDomainName, CreateApi, and UpdateApi operations"),
    row("apigateway:Request/PortalDisplayName", "Filters access by a Portal's Display Name that is passed in the "
                                                "request"))


def build(v1: str = V1_PAGE, v2: str = V2_PAGE) -> dict:
    return f.build({V1: v1, V2: v2}.__getitem__)


def test_every_key_of_both_pages_is_copied_with_its_client_and_the_operations_its_row_names():
    keys = {(entry["model"], entry["key"]): entry["operations"] for entry in build()["keys"]}
    assert keys == {
        ("apigateway", "apigateway:Request/ApiKeyRequired"): ["CreateMethod", "PutMethod"],
        ("apigateway", "apigateway:Request/ApiName"): ["CreateRestApi", "UpdateRestApi"],
        ("apigateway", "apigateway:Request/RouteAuthorizationType"): ["CreateMethod", "PutMethod"],
        ("apigateway", "apigateway:Request/StageName"): ["CreateDeployment"],
        ("apigateway", "apigateway:Resource/ApiName"): ["UpdateRestApi", "DeleteRestApi"],
        ("apigatewayv2", "apigateway:Request/AuthorizerType"): ["CreateAuthorizer", "UpdateAuthorizer"],
        ("apigatewayv2", "apigateway:Request/EndpointType"): ["CreateDomainName", "UpdateDomainName", "CreateApi",
                                                              "UpdateApi"],
        ("apigatewayv2", "apigateway:Request/PortalDisplayName"): []}
    # A global key is the IAM user guide's, not the page's.
    assert all(entry["key"].startswith("apigateway:") for entry in build()["keys"])


def test_each_row_is_copied_as_it_stands():
    entry = next(entry for entry in build()["keys"] if entry["key"] == "apigateway:Request/StageName")
    assert entry["row"] == ("Filters access by stage name of the deployment that you attempt to create. Available "
                            "during the CreateDeployment operation")


@pytest.mark.parametrize(("v1", "v2", "message"), [
    (page(row("apigateway:Request/ApiName", "Available during the createRestApi operations")), V2_PAGE,
     "cannot read"),
    (page(row("apigateway:Request/ApiName", "Available during CreateRestApi. Available during UpdateRestApi")),
     V2_PAGE, "cannot read"),
    (page(row("apigateway:Resource/ApiName", "Available during UpdateRestApi")), V2_PAGE,
     "gives no key on what a request carries"),
    ("<html><body>moved</body></html>", V2_PAGE, "has no table of condition keys"),
])
def test_a_page_whose_layout_changed_is_refused(v1, v2, message):
    with pytest.raises(ValueError, match=message):
        build(v1, v2)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = build()
    assert not f.stale(vendored, V1_PAGE, V2_PAGE)
    assert f.stale(vendored, V1_PAGE.replace("UpdateRestApi operations", "PatchRestApi operations"), V2_PAGE)
    assert f.stale(vendored, V1_PAGE, V2_PAGE.replace("CreateAuthorizer and", "CreateAuthorizers and"))


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_pages(tmp_path, monkeypatch, capsys):
    output = tmp_path / "apigateway-condition-keys.json"
    output.write_text(json.dumps(build()), encoding="utf-8")
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    assert f.main(["--verify"], fetch={V1: V1_PAGE, V2: V2_PAGE}.__getitem__) == 0
    assert f.main(["--verify"], fetch={V1: V1_PAGE.replace("ApiName", "ApiTitle"), V2: V2_PAGE}.__getitem__) == 1
    assert "no longer says what the Service Authorization Reference does" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("offline")

    assert f.main(["--verify"], fetch=unreachable) == 2


def test_the_vendored_file_gives_both_pages_keys():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    keys = {(entry["model"], entry["key"]): entry["operations"] for entry in vendored["keys"]}
    assert keys[("apigateway", "apigateway:Request/DisableExecuteApiEndpoint")][0] == "CreateRestApi"
    assert keys[("apigatewayv2", "apigateway:Request/ApiKeyRequired")] == ["CreateRoute", "UpdateRoute"]
    assert vendored["_source"]["pages"] == list(f.PAGES)
