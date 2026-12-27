#!/usr/bin/env python3
"""Vendor the Snowball project's stemming algorithms and stopword lists of the languages S3 Vectors analyzes text in,
into src/main/resources/text/snowball, which TextAnalyzer reads.

S3 Vectors' language analyzers apply stemming and remove common stopwords, and AWS does not say whose. Snowball
publishes both for the seven European languages of the ten: each algorithm as a program in its own small language,
which SnowballProgram runs as it stands, and each language's list of stopwords, which Apache Lucene distributes with
the notice of its license. Chinese, Japanese and Korean have neither.

    https://github.com/snowballstem/snowball/tree/v3.2.1/algorithms
    https://github.com/apache/lucene/tree/releases/lucene/10.6.1

And every fiftieth word of the vocabulary Snowball publishes to check an implementation with, beside its stem, into
src/test/resources/text/snowball. Each source is read at a release or a commit, so it never changes: to take a newer
one, change it here and run the script again. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_snowball_stemmers.py           # rewrite the vendored files
    python3 tools/aws/fetch_snowball_stemmers.py --verify  # online: the vendored files are the sources'
"""
from __future__ import annotations

import argparse
import sys
import urllib.request
from pathlib import Path

ALGORITHMS = "https://raw.githubusercontent.com/snowballstem/snowball/v3.2.1/"
STOPWORDS = ("https://raw.githubusercontent.com/apache/lucene/releases/lucene/10.6.1/lucene/analysis/common/src/"
             "resources/org/apache/lucene/analysis/snowball/")
VOCABULARIES = ("https://raw.githubusercontent.com/snowballstem/snowball-data/"
                "349520d63565a72d7255f9afb487414230acd4eb/")
LANGUAGES = ("dutch", "english", "french", "german", "italian", "portuguese", "spanish")
EVERY = 50
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/text/snowball"
TEST_OUTPUT = REPO_ROOT / "src/test/resources/text/snowball"


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def sample(words: str, stems: str) -> str:
    """Every fiftieth word of a vocabulary with its stem, a tab between them."""
    pairs = list(zip(words.split("\n"), stems.split("\n"), strict=True))
    return "".join(f"{word}\t{stem}\n" for word, stem in pairs[::EVERY] if word)


def build(fetch=fetch_url) -> dict[Path, str]:
    """Each vendored file with what it holds."""
    files = {OUTPUT / "COPYING": fetch(ALGORITHMS + "COPYING")}
    for language in LANGUAGES:
        files[OUTPUT / f"{language}.sbl"] = fetch(f"{ALGORITHMS}algorithms/{language}.sbl")
        files[OUTPUT / f"{language}-stopwords.txt"] = fetch(f"{STOPWORDS}{language}_stop.txt")
        files[TEST_OUTPUT / f"{language}.tsv"] = sample(fetch(f"{VOCABULARIES}{language}/voc.txt"),
                                                        fetch(f"{VOCABULARIES}{language}/output.txt"))
    return files


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored files are the sources'")
    args = parser.parse_args(argv)
    try:
        files = build(fetch)
    except OSError as e:
        print(f"error: could not read the Snowball sources ({e})", file=sys.stderr)
        return 2
    if args.verify:
        different = [path for path, text in files.items()
                     if not path.exists() or path.read_text(encoding="utf-8") != text]
        for path in different:
            print(f"error: {path.name} is not its source: run make snowball-sync", file=sys.stderr)
        return 1 if different else 0
    for path, text in files.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
    print(f"wrote {len(files)} files")
    return 0


if __name__ == "__main__":
    sys.exit(main())
