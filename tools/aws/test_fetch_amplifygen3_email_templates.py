"""Tests for tools/aws/fetch_amplifygen3_email_templates.py, offline."""
import hashlib
import json

import fetch_amplifygen3_email_templates as f

MODULE = '''
from typing import NamedTuple


class Spec(NamedTuple):
    required: tuple
    optional: tuple


FLOW_SPECS = {"emailOtp": Spec(("otp",), ("appName",))}
TEMPLATE_LOCALES = ("en",)


def builtin_templates():
    return {"emailOtp": "<p>{{otp}}</p>"}
'''
DIGEST = hashlib.sha256(MODULE.encode("utf-8")).hexdigest()


def run(tmp_path, *args, module=MODULE, sha256=DIGEST):
    return f.main(list(args), fetch=lambda url: module if url == f.SOURCE else "{}\n", output=tmp_path / "out.json",
                  cases=tmp_path / "test" / "cases.json", sha256=sha256)


def test_the_files_are_what_the_release_has(tmp_path):
    assert run(tmp_path) == 0
    assert json.loads((tmp_path / "out.json").read_text(encoding="utf-8")) == {
        "locales": ["en"],
        "flows": {"emailOtp": {"required": ["otp"], "optional": ["appName"], "template": "<p>{{otp}}</p>"}},
    }
    assert run(tmp_path, "--verify") == 0
    (tmp_path / "test" / "cases.json").write_text("[]", encoding="utf-8")
    assert run(tmp_path, "--verify") == 1


def test_a_module_that_nobody_read_is_not_run(tmp_path):
    assert run(tmp_path, module="raise SystemExit(9)") == 2
    assert not (tmp_path / "out.json").exists()
