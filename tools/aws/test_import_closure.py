#!/usr/bin/env python3
"""Tests for import_closure.py."""
from __future__ import annotations

from pathlib import Path

import pytest

import import_closure as c


def write(directory: Path, name: str, source: str) -> Path:
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / f"{name}.py"
    path.write_text(source, encoding="utf-8")
    return path


def test_every_module_imported_at_any_depth_is_read_wherever_the_import_is(tmp_path):
    generator = write(tmp_path, "regen_x", "import json\nimport fetch_a\n\n\ndef read():\n    import fetch_b\n")
    write(tmp_path, "fetch_a", "from helpers import text\n")
    write(tmp_path, "fetch_b", "import botocore.session\n")
    write(tmp_path, "helpers", "import re\nimport regen_x\n")
    write(tmp_path, "unrelated", "")
    assert c.closure([generator]) == sorted(
        (tmp_path / f"{name}.py").resolve() for name in ("regen_x", "fetch_a", "fetch_b", "helpers"))


def test_a_directory_a_module_puts_on_sys_path_is_imported_from(tmp_path):
    script = write(tmp_path / "slr", "fetch_docs", "import sys\nfrom pathlib import Path\n\n"
                   'sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "aws"))\n'
                   "import regen_policies\n")
    write(tmp_path / "aws", "regen_policies", "")
    tool = write(tmp_path / "aws", "regen_versions", "import sys\nfrom pathlib import Path\n\n"
                 "sys.path.insert(0, str(Path(__file__).resolve().parents[1]))\nimport java_sources\n")
    write(tmp_path, "java_sources", "")
    assert c.closure([script]) == sorted([script.resolve(), (tmp_path / "aws/regen_policies.py").resolve()])
    assert c.closure([tool]) == sorted([tool.resolve(), (tmp_path / "java_sources.py").resolve()])


def test_a_directory_a_module_assigns_a_name_at_its_top_is_imported_from(tmp_path):
    # tools/rename puts the partition tool's directory on `sys.path` by the name it gives it, inside a function.
    script = write(tmp_path / "rename", "rename_package", "import sys\nfrom pathlib import Path\n\n"
                   'PARTITION_TOOL = Path(__file__).resolve().parents[1] / "partition"\n\n\n'
                   "def classify():\n    if str(PARTITION_TOOL) not in sys.path:\n"
                   "        sys.path.insert(0, str(PARTITION_TOOL))\n    from partition_literals import code_text\n")
    literals = write(tmp_path / "partition", "partition_literals", "")
    assert c.closure([script]) == sorted([script.resolve(), literals.resolve()])
    assert c.importers([literals], tmp_path) == sorted([script.resolve(), literals.resolve()])


def test_a_sys_path_the_reader_cannot_tell_adds_no_directory(tmp_path):
    script = write(tmp_path / "slr", "fetch_docs", "import os\nimport sys\n\nsys.path.insert(0, os.environ['X'])\n"
                   "import regen_policies\n")
    write(tmp_path / "aws", "regen_policies", "")
    assert c.closure([script]) == [script.resolve()]


def test_a_module_that_does_not_parse_or_a_missing_script_is_refused(tmp_path):
    broken = write(tmp_path, "regen_x", "import fetch_a\n")
    write(tmp_path, "fetch_a", "def (\n")
    with pytest.raises(SyntaxError):
        c.closure([broken])
    with pytest.raises(ValueError, match="is no file"):
        c.closure([tmp_path / "regen_missing.py"])


def test_the_importers_of_a_module_are_every_module_importing_it_at_any_depth_but_tests(tmp_path):
    write(tmp_path / "aws", "regen_x", "import fetch_a\n")
    write(tmp_path / "aws", "regen_y", "def read():\n    from fetch_a import text\n")
    write(tmp_path / "aws", "fetch_a", "import helpers\n")
    helpers = write(tmp_path / "aws", "helpers", "")
    write(tmp_path / "aws", "regen_z", "# helpers is named here, not imported\nimport json\n")
    write(tmp_path / "aws", "test_fetch_a", "import fetch_a\n")
    write(tmp_path / "slr", "fetch_docs", "import sys\nfrom pathlib import Path\n\n"
          'sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "aws"))\nimport fetch_a\n')
    assert c.importers([helpers], tmp_path) == sorted((tmp_path / path).resolve() for path in (
        "aws/regen_x.py", "aws/regen_y.py", "aws/fetch_a.py", "aws/helpers.py", "slr/fetch_docs.py"))


def test_a_deleted_module_is_imported_by_each_module_still_importing_it(tmp_path):
    # regen_x would fail on the module the change deletes, so its checks are run; regen_y imports another module of
    # that name, one found first in the directory it puts on `sys.path`.
    write(tmp_path / "aws", "regen_x", "import gone\n")
    write(tmp_path / "aws", "regen_w", "import regen_x\n")
    write(tmp_path / "slr", "regen_y", "import sys\nfrom pathlib import Path\n\n"
          'sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "other"))\nimport gone\n')
    write(tmp_path / "other", "gone", "")
    write(tmp_path / "aws", "regen_z", "import json\n")
    gone = tmp_path / "aws/gone.py"
    assert c.importers([gone], tmp_path) == sorted((tmp_path / path).resolve() for path in (
        "aws/gone.py", "aws/regen_w.py", "aws/regen_x.py"))


def test_the_two_readings_agree_on_the_repository():
    for helper in ("tools/aws/vendored_sources.py", "tools/aws/request_shapes.py"):
        importing = set(c.importers([c.REPO_ROOT / helper]))
        for generator in ("regen_iam_authorized_actions", "regen_iam_global_condition_keys", "regen_kms_shapes"):
            script = (c.REPO_ROOT / f"tools/aws/{generator}.py").resolve()
            assert ((c.REPO_ROOT / helper).resolve() in c.closure([script])) == (script in importing), (helper,
                                                                                                   generator)


def test_main_prints_the_paths_relative_to_the_repository(capsys):
    assert c.main(["tools/aws/import_closure.py"]) == 0
    assert capsys.readouterr().out == "tools/aws/import_closure.py\n"


def test_the_generators_read_their_fetchers_through_the_modules_they_import():
    modules = {str(path.relative_to(c.REPO_ROOT))
               for path in c.closure([c.REPO_ROOT / "tools/aws/regen_iam_authorized_actions.py"])}
    assert "tools/aws/vendored_sources.py" in modules
    assert "tools/aws/fetch_apigateway_arn_formats.py" in modules
