#!/usr/bin/env python3
"""Tests for fetch_iot_broker_permissions.py, on the AWS IoT Core developer guide's page in its markup."""
from __future__ import annotations

import json

import pytest

import fetch_iot_broker_permissions as f
import vendored_sources

SAID = {
    "iot:Connect": 'Represents the permission to connect. The <code class="code">iot:Connect</code> permission is '
                   'checked every time a <code class="code">CONNECT</code> request is sent to the broker.',
    "iot:DeleteConnection": 'The <code class="code">iot:DeleteConnection</code> permission is checked every time a '
                            'request is made to forcibly disconnect a client.',
    "iot:Publish": "This permission is checked every time a PUBLISH request is sent to the broker. You can use this.",
    "iot:Receive": 'The <code class="code">iot:Receive</code> permission is confirmed every time a message is '
                   'delivered to a client. Because this permission is checked on every delivery, you can use it.',
    "iot:RetainPublish": "Represents the permission to publish an MQTT message with the RETAIN flag set.",
    "iot:Subscribe": "This permission is checked every time a SUBSCRIBE request is sent to the broker.",
}


def page(**changed: str | None) -> str:
    said = {**SAID, **{"iot:" + name: text for name, text in changed.items()}}
    return "<html><body><dl>" + "".join(
        f'<dt><span class="term"><code class="code">{action}</code></span></dt> <dd> <p>{text}</p> </dd>'
        for action, text in said.items() if text is not None) + "</dl></body></html>"


def test_each_action_the_broker_checks_is_copied_with_what_it_is_checked_for():
    built = f.build({f.PAGE: page()}.__getitem__)
    # iot:DeleteConnection is checked for a request to an API, not to the broker.
    assert [{key: each[key] for key in each if key != "sentence"} for each in built["actions"]] == [
        {"action": "iot:Connect", "request": "CONNECT"}, {"action": "iot:Publish", "request": "PUBLISH"},
        {"action": "iot:Receive", "delivery": True}, {"action": "iot:RetainPublish", "flag": "RETAIN"},
        {"action": "iot:Subscribe", "request": "SUBSCRIBE"}]
    assert built["actions"][3]["sentence"] == SAID["iot:RetainPublish"]
    assert not f.stale(built, {f.PAGE: page()})


@pytest.mark.parametrize("changed, message", [
    ({"Connect": None}, "wording changed"), ({"Publish": "Checked for a PUBLISH."}, "wording changed"),
    ({"Receive": None}, "wording changed"), ({"RetainPublish": None}, "wording changed"),
    ({"Unsubscribe": SAID["iot:Subscribe"]}, "wording changed"),
    ({"Publish": SAID["iot:Connect"]}, "not an action it speaks of")])
def test_a_page_leaving_a_request_out_or_giving_it_twice_fails(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build({f.PAGE: page(**changed)}.__getitem__)


def test_verify_compares_the_vendored_file_with_the_page(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "broker.json")
    assert f.main([], lambda url: page()) == 0
    assert len(json.loads(f.OUTPUT.read_text())["actions"]) == 5
    assert f.main(["--verify"], lambda url: page()) == 0
    changed = page(RetainPublish=SAID["iot:RetainPublish"].replace("RETAIN", "DUP"))
    assert f.main(["--verify"], lambda url: changed) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err
