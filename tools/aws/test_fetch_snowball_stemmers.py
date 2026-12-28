"""Tests for tools/aws/fetch_snowball_stemmers.py, offline."""
import fetch_snowball_stemmers as f


def fake(url: str) -> str:
    if url.endswith("voc.txt"):
        return "".join(f"word{i}\n" for i in range(120))
    if url.endswith("output.txt"):
        return "".join(f"stem{i}\n" for i in range(120))
    return url


def redirect(monkeypatch, tmp_path):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "main")
    monkeypatch.setattr(f, "TEST_OUTPUT", tmp_path / "test")


def test_every_language_gets_its_algorithm_stopwords_and_a_sample_of_its_vocabulary(monkeypatch, tmp_path):
    redirect(monkeypatch, tmp_path)
    assert f.main([], fake) == 0
    assert (tmp_path / "main/dutch.sbl").read_text() == f.ALGORITHMS + "algorithms/dutch.sbl"
    assert (tmp_path / "main/dutch-stopwords.txt").read_text() == f.STOPWORDS + "dutch_stop.txt"
    assert (tmp_path / "test/dutch.tsv").read_text() == "word0\tstem0\nword50\tstem50\nword100\tstem100\n"
    assert len(list((tmp_path / "main").iterdir())) == 2 * len(f.LANGUAGES) + 1


def test_a_changed_or_missing_file_fails_the_verification(monkeypatch, tmp_path):
    redirect(monkeypatch, tmp_path)
    f.main([], fake)
    assert f.main(["--verify"], fake) == 0
    (tmp_path / "main/english.sbl").write_text("edited")
    assert f.main(["--verify"], fake) == 1
    (tmp_path / "main/english.sbl").unlink()
    assert f.main(["--verify"], fake) == 1


def test_a_source_that_cannot_be_read_changes_nothing(monkeypatch, tmp_path):
    redirect(monkeypatch, tmp_path)

    def refuse(url: str) -> str:
        raise OSError("no network")
    assert f.main([], refuse) == 2
    assert not (tmp_path / "main").exists()
