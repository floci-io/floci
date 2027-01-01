"""What a fetcher of a vendored source does with its sources once it knows how to build the vendored file from them:
read them all, then rewrite the file from them, or, with --verify, say whether it still says what they do.

    def main(argv=None, fetch=fetch_url) -> int:
        return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build, ...)

A fetcher whose sources lead to others (a list of operations to each operation's page) gives a function reading them
all in place of the tuple of its sources.

A source that cannot be read fails with status 2, so a caller tells an unreachable source from a stale file (1).

It also has how a fetcher copies the sentences of a rule from a page (sentences_from), and how a generator writes the
members of a table, one to a line (member_lines).
"""

from __future__ import annotations

import argparse
import hashlib
import html
import json
import os
import re
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from email.utils import parsedate_to_datetime
from pathlib import Path
from typing import Callable

REPO_ROOT = Path(__file__).resolve().parents[2]

# A page that answers 429 (too many requests), 502, 503 or 504 (its server, or one behind it, has no answer now) is
# asked for again after the wait its Retry-After header names, or after 2, 4, 8, 16 and 32 seconds when it names none.
# So is a page whose connection is refused or breaks. Five repeats and two minutes of waiting at most for one page: past
# either bound the page fails, as one that cannot be read does.
RETRY_STATUSES = (429, 502, 503, 504)
ATTEMPTS = 6
WAIT_LIMIT_SECONDS = 120.0

# The hosts GitHub serves a repository's API, its files and its archives from, and the variable naming a token a request
# to one of them carries where it is set, as the CI job sets it to the job's own: GitHub refuses a request carrying
# none past 60 an hour from one address ("HTTP Error 403: rate limit exceeded"), and a runner shares its address with
# other jobs. The token goes to these hosts alone, over HTTPS, and never on to a page one of them redirects to.
GITHUB_HOSTS = ("api.github.com", "raw.githubusercontent.com", "codeload.github.com")
GITHUB_TOKEN_VARIABLE = "GITHUB_TOKEN"

# The variable naming a directory in which the checks of one run keep the pages they read, so that one does not ask AWS
# for a page another has read. The CI job sets it to a directory of its own. Unset, each page is asked for.
PAGES_VARIABLE = "FLOCI_AWS_PAGES"


def asked_again_when_refused(error: OSError) -> bool:
    """Whether a failure is one a page is asked for again after: an answer with one of RETRY_STATUSES, or a connection
    that is refused or breaks, which urlopen wraps when it happens before the request is sent."""
    if isinstance(error, urllib.error.HTTPError):
        return error.code in RETRY_STATUSES
    return isinstance(error.reason if isinstance(error, urllib.error.URLError) else error, ConnectionError)


def fetch_bytes(url: str, agent: str = "floci-tools", *, headers: dict[str, str] | None = None,
                attempts: int = ATTEMPTS, retry: Callable[[OSError], bool] = asked_again_when_refused,
                timeout: float = 60, opener: Callable | None = None, sleep: Callable[[float], None] | None = None,
                now: Callable[[], float] | None = None) -> bytes:
    """The page at `url`: the one an earlier check of the run has kept (PAGES_VARIABLE), or else asked for (`_ask`)."""
    kept = _kept_page(url, agent, headers)
    if kept is not None and kept.exists():
        return kept.read_bytes()
    page = _ask(url, agent, headers, attempts, retry, timeout, opener, sleep, now)
    if kept is not None:
        kept.parent.mkdir(parents=True, exist_ok=True)
        # Renamed into place, so that a check running at the same time never reads half a page.
        with tempfile.NamedTemporaryFile(dir=kept.parent, delete=False) as written:
            written.write(page)
        os.replace(written.name, kept)
    return page


def _kept_page(url: str, agent: str, headers: dict[str, str] | None) -> Path | None:
    """Where the page is kept, named by all that a request for it says, or None when pages are not kept."""
    directory = os.environ.get(PAGES_VARIABLE)
    if not directory:
        return None
    request = json.dumps([url, agent, sorted((headers or {}).items())])
    return Path(directory) / hashlib.sha256(request.encode("utf-8")).hexdigest()


def _ask(url: str, agent: str, headers: dict[str, str] | None, attempts: int, retry: Callable[[OSError], bool],
         timeout: float, opener: Callable | None, sleep: Callable[[float], None] | None,
         now: Callable[[], float] | None) -> bytes:
    """The page at `url`, asked for again within `attempts` tries and the bounds above, while `retry` says so for its
    failure. Any other failure is raised at once, and so is the last one once the tries or the bounds are spent. A
    Retry-After is read for RETRY_STATUSES only; any other retried failure waits as the backoff says. A request to one
    of GITHUB_HOSTS carries the token GITHUB_TOKEN_VARIABLE names, where it is set and the request carries none."""
    opener = opener or urllib.request.urlopen
    sleep = sleep or time.sleep
    now = now or time.time
    waited = 0.0
    for attempt in range(1, attempts + 1):
        request = urllib.request.Request(url, headers={"User-Agent": agent, **(headers or {})})
        token = os.environ.get(GITHUB_TOKEN_VARIABLE)
        address = urllib.parse.urlsplit(url)
        if token and address.scheme == "https" and address.hostname in GITHUB_HOSTS \
                and not request.has_header("Authorization"):
            request.add_unredirected_header("Authorization", f"Bearer {token}")
        try:
            with opener(request, timeout=timeout) as response:
                return response.read()
        except OSError as error:
            if attempt == attempts or not retry(error):
                raise
            wait = _wait_for(error, attempt, now)
            if isinstance(error, urllib.error.HTTPError):
                error.close()
            if waited + wait > WAIT_LIMIT_SECONDS:
                raise
            sleep(wait)
            waited += wait
    raise AssertionError("unreachable: the last attempt returns or raises")


def fetch_url(url: str) -> str:
    """The text of the page at `url`, asked for again as `fetch_bytes` does."""
    return fetch_bytes(url).decode("utf-8")


def _wait_for(error: OSError, attempt: int, now: Callable[[], float]) -> float:
    """The seconds Retry-After names for one of RETRY_STATUSES, as a number or an HTTP date, else the try's backoff."""
    named = None
    if isinstance(error, urllib.error.HTTPError) and error.code in RETRY_STATUSES and error.headers is not None:
        named = error.headers.get("Retry-After")
    if named:
        try:
            return max(0.0, float(named))
        except ValueError:
            try:
                return max(0.0, parsedate_to_datetime(named).timestamp() - now())
            except (TypeError, ValueError):
                pass
    return float(2 ** attempt)


def member_lines(members: dict, indent: str) -> list[str]:
    """The members of a JSON object with a line to each, the last without a comma, so a changed member is a changed
    line of the vendored file."""
    lines = [f"{indent}{json.dumps(name)}: {json.dumps(value)}" for name, value in members.items()]
    return [line + "," for line in lines[:-1]] + lines[-1:]


def stale(vendored: dict, built: dict, fields: tuple[str, ...]) -> bool:
    """Whether a fresh build gives any of `fields` otherwise than the vendored file, its date aside."""
    return any(vendored.get(field) != built[field] for field in fields)


def sentences_from(page: str, url: str, opening: str, count: int) -> dict:
    """`count` sentences from the one starting with `opening`, from the paragraph of the page that holds them, as text."""
    for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S):
        text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", paragraph))).strip()
        # A sentence can end inside a quotation.
        sentences = re.split(r"(?:(?<=\.)|(?<=\.\"))\s+(?=[A-Z])", text)
        for index, sentence in enumerate(sentences):
            if sentence.startswith(opening):
                found = sentences[index:index + count]
                if len(found) < count:
                    raise ValueError(f"{url} says '{opening}' without the rest of the rule: its wording changed")
                return {"page": url, "sentences": found}
    raise ValueError(f"{url} no longer says '{opening}': its wording changed")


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
