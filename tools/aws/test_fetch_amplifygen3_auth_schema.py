"""Tests for tools/aws/fetch_amplifygen3_auth_schema.py, offline."""
import fetch_amplifygen3_auth_schema as f


def test_the_file_is_the_source(tmp_path):
    output = tmp_path / "schema.json"
    assert f.main([], fetch=lambda url: "{}\n", output=output) == 0
    assert output.read_text(encoding="utf-8") == "{}\n"
    assert f.main(["--verify"], fetch=lambda url: "{}\n", output=output) == 0
    assert f.main(["--verify"], fetch=lambda url: '{"a": 1}\n', output=output) == 1


def test_a_source_that_does_not_answer_changes_nothing(tmp_path):
    def fail(url):
        raise OSError("gone")

    output = tmp_path / "schema.json"
    assert f.main([], fetch=fail, output=output) == 2
    assert not output.exists()
