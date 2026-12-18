"""What a fetcher of a vendored source does with its sources once it knows how to build the vendored file from them:
read them all, then rewrite the file from them, or, with --verify, say whether it still says what they do.

    def main(argv=None, fetch=fetch_url) -> int:
        return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build, ...)

A fetcher whose sources lead to others (a list of operations to each operation's page) gives a function reading them
all in place of the tuple of its sources.

A source that cannot be read fails with status 2, so a caller tells an unreachable source from a stale file (1).
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Callable

REPO_ROOT = Path(__file__).resolve().parents[2]


def stale(vendored: dict, built: dict, fields: tuple[str, ...]) -> bool:
    """Whether a fresh build gives any of `fields` otherwise than the vendored file, its date aside."""
    return any(vendored.get(field) != built[field] for field in fields)


def run(argv: list[str] | None, doc: str, script: str, output: Path,
        sources: tuple[str, ...] | Callable[[Callable[[str], str]], dict[str, str]],
        fields: tuple[str, ...], fetch: Callable[[str], str], build: Callable[[Callable[[str], str]], dict],
        origin: str, sync: str | None, counted: Callable[[dict], str]) -> int:
    """Read every one of `sources` with `fetch`, or every page the function `sources` reads with it, by URL, then write
    the file `build` makes of them to `output`, saying what it holds (`counted`), or, with --verify, compare its
    `fields` with the vendored file's. `origin` names the sources in what is printed, and `sync` the make target that
    regenerates what reads the file, None when the code reads it."""
    parser = argparse.ArgumentParser(description=doc.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help=f"online: the vendored file matches {origin}")
    args = parser.parse_args(argv)
    try:
        read = sources(fetch) if callable(sources) else {url: fetch(url) for url in sources}
    except OSError as e:
        print(f"error: could not read {origin} ({e})", file=sys.stderr)
        return 2
    built = build(read.__getitem__)
    relative = output.relative_to(REPO_ROOT)
    if args.verify:
        if stale(json.loads(output.read_text(encoding="utf-8")), built, fields):
            then = f" and then make {sync}" if sync else ""
            print(f"error: {relative} no longer matches {origin}: run tools/aws/{Path(script).name}{then}",
                  file=sys.stderr)
            return 1
        print(f"{relative} matches {origin}")
        return 0
    output.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {relative} ({counted(built)})")
    return 0
