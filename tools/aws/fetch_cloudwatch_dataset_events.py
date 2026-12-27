#!/usr/bin/env python3
"""Vendor what the Amazon CloudWatch user guide says acts on an account's CloudWatch Dataset into
tools/aws/sources/cloudwatch-dataset-events.json, a source of the IAM tables.

The Service Authorization Reference gives cloudwatch:PutMetricData, cloudwatch:GetMetricData and cloudwatch:ListMetrics
the resource type `dataset`, and no request member of botocore's names a dataset: what a request acts on is said by
the user guide, in three pages this script copies as they stand.

- "CloudWatch data events in CloudTrail", the table of every CloudWatch data event and the data resource type CloudTrail
  logs it under, a row's event qualified where the page qualifies it, its notes, and its example event of metrics sent
  through the OTLP endpoint, with the dataset ARN it records:

      PutMetricData (metrics sent through the OpenTelemetry Protocol (OTLP) endpoint)    AWS::CloudWatch::Dataset
      QueryMetrics                                                                       AWS::CloudWatch::Dataset

      https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/logging_cw_api_calls.html

- "Encryption at rest for OTel metrics and profiles", which says what a Dataset is, that "The default dataset is the
  only supported dataset", and the format of its ARN:

      https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/cmk-encryption.html

- "Publish custom metrics", the OTLP endpoint metrics are sent to, and the permission sending them needs:

      https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/metrics-otel-send.html

Every row of the table is copied, whatever its resource type. A table, sentence or example whose layout or wording
changed is refused rather than read short, so a refresh never drops a check. Nothing in the output is written by
hand, and tools/aws/regen_iam_request_resources.py reads it against the Service Reference's types and formats.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cloudwatch_dataset_events.py           # rewrite the vendored file
    python3 tools/aws/fetch_cloudwatch_dataset_events.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

GUIDE = "https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/"
EVENTS_PAGE = GUIDE + "logging_cw_api_calls.html"
DATASET_PAGE = GUIDE + "cmk-encryption.html"
ENDPOINT_PAGE = GUIDE + "metrics-otel-send.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cloudwatch-dataset-events.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))

EVENTS_HEADING_RE = re.compile(r'<h2 id="CloudWatch-data-plane-events">CloudWatch data events in CloudTrail</h2>')
NEXT_HEADING_RE = re.compile(r"<h2[ >]")
HEADERS = ["Data event", "Data resource type"]
EVENT_RE = re.compile(r"^[A-Z][A-Za-z]+$")
RESOURCE_TYPE_RE = re.compile(r"^AWS::CloudWatch::[A-Z][A-Za-z]+$")
# A row's event qualified by what it is sent through: "(metrics sent through the OpenTelemetry Protocol (OTLP)
# endpoint)".
QUALIFIER_RE = re.compile(r"^\((?P<sent>[a-z][a-z ]*[a-z]) sent through the OpenTelemetry Protocol \(OTLP\) "
                          r"endpoint\)$")
NOTE_RE = re.compile(r'<div class="awsdocs-note-text">(?P<note>.*?)</div>', re.S)
EXAMPLE_RE = re.compile(r"<p>(?P<sentence>The following is an example of a CloudTrail event for a "
                        r"<code class=\"code\">(?P<event>[A-Za-z]+)</code> operation for metrics that were sent using "
                        r"the OpenTelemetry Protocol \(OTLP\)\.)</p>\s*<pre[^>]*>(?P<pre>.*?)</pre>", re.S)
DATASET_HEADING_RE = re.compile(r'<h2 id="cmk-encryption-dataset-overview">What is a CloudWatch Dataset</h2>')
ONLY_DATASET_RE = re.compile(r"\bThe (?P<id>[a-z]+) dataset is the only supported dataset\.")
ARN_FORMAT_RE = re.compile(r"^arn:\{partition\}:cloudwatch:\{region\}:\{account-id\}:dataset/(?P<id>[a-z]+)$")
ENDPOINT_HEADING_RE = re.compile(r'<h2 id="metrics-otel-send-endpoint">CloudWatch OTLP endpoint</h2>')
IAM_HEADING_RE = re.compile(r'<h2 id="metrics-otel-send-iam">IAM permissions required</h2>')
ENDPOINT_SENTENCE = "Send metrics to the CloudWatch OTLP endpoint in your Region:"
ENDPOINT_URL_RE = re.compile(r"^https://(?P<prefix>[a-z]+)\.\{region\}\.amazonaws\.com(?P<path>(?:/[a-z0-9]+)+)$")
PERMISSION_RE = re.compile(r"^The identity sending (?P<sent>[a-z]+) needs the (?P<action>cloudwatch:[A-Za-z]+) "
                           r"permission\.(?= |$)")


def text(fragment: str) -> str:
    """A fragment of a page as text: a placeholder the page sets apart as replaceable kept in braces, tags dropped and
    spaces collapsed."""
    braced = re.sub(r'<code class="replaceable">(?:<span>\{</span>)?\{?([^<{}]*)\}?</code>', r"{\1}", fragment)
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", braced))).strip()


def section(page: str, heading: re.Pattern, url: str) -> str:
    """The part of a page under a heading, up to the next heading of its level."""
    found = heading.search(page)
    if not found:
        raise ValueError(f"{url} has no section {heading.pattern!r}: its layout changed")
    rest = page[found.end():]
    following = NEXT_HEADING_RE.search(rest)
    return rest[:following.start()] if following else rest


def read_events(page: str) -> list[dict]:
    """Every row of the data-events table: its event, what the page says it is sent through where it qualifies one,
    and the data resource type CloudTrail logs it under."""
    events = section(page, EVENTS_HEADING_RE, EVENTS_PAGE)
    table = re.search(r"<table[^>]*>(?P<table>.*?)</table>", events, re.S)
    if not table:
        raise ValueError(f"{EVENTS_PAGE} gives no table of data events: its layout changed")
    headers = [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", table.group("table"), re.S)]
    if headers != HEADERS:
        raise ValueError(f"the data-events table's columns are {headers}, not {HEADERS}: its layout changed")
    rows = []
    for row in re.findall(r"<tr>(.*?)</tr>", table.group("table"), re.S):
        cells = re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)
        if not cells:
            continue
        if len(cells) != len(HEADERS):
            raise ValueError(f"a row of the data-events table has {len(cells)} cells: its layout changed")
        event = re.match(r'\s*<p><code class="code">([^<]*)</code>(?P<rest>.*?)</p>\s*$', cells[0], re.S)
        resource_type = text(cells[1])
        if not event or not EVENT_RE.match(event.group(1)) or not RESOURCE_TYPE_RE.match(resource_type):
            raise ValueError(f"the data-events table gives '{text(row)}', which is not an event and a CloudWatch "
                             f"resource type: its wording changed")
        entry = {"event": event.group(1)}
        rest = text(event.group("rest"))
        if rest:
            qualifier = QUALIFIER_RE.match(rest)
            if not qualifier:
                raise ValueError(f"the data-events table qualifies {event.group(1)} as '{rest}', which says nothing "
                                 f"is sent through the OTLP endpoint: its wording changed")
            entry["sent"] = qualifier.group("sent")
            entry["through"] = "OTLP endpoint"
        entry["resourceType"] = resource_type
        rows.append(entry)
    if not rows:
        raise ValueError("the data-events table gives no rows: its layout changed")
    return rows


def read_notes(page: str) -> list[str]:
    """The sentences of the notes under the data-events table, each paragraph as it stands."""
    notes = [text(paragraph) for note in NOTE_RE.finditer(section(page, EVENTS_HEADING_RE, EVENTS_PAGE))
             for paragraph in re.findall(r"<p>(.*?)</p>", note.group("note"), re.S)]
    if not notes:
        raise ValueError(f"{EVENTS_PAGE} gives no note under its data-events table: its layout changed")
    return notes


def read_example(page: str) -> dict:
    """The page's example event of metrics sent through the OTLP endpoint: its sentence, its event name, the protocol
    it records and the resources it records."""
    found = EXAMPLE_RE.search(page)
    if not found:
        raise ValueError(f"{EVENTS_PAGE} gives no example event of metrics sent through the OTLP endpoint: its layout "
                         f"changed")
    try:
        event = json.loads(html.unescape(re.sub(r"<[^>]+>", "", found.group("pre"))))
    except ValueError as e:
        raise ValueError(f"{EVENTS_PAGE}'s example event of metrics sent through the OTLP endpoint is not JSON "
                         f"({e}): its layout changed") from e
    resources = event.get("resources")
    if event.get("eventName") != found.group("event") or not isinstance(resources, list) or not resources \
            or not all(isinstance(resource, dict) and set(resource) == {"type", "ARN"} for resource in resources):
        raise ValueError(f"{EVENTS_PAGE}'s example event of metrics sent through the OTLP endpoint names no "
                         f"{found.group('event')} event with resources: its wording changed")
    return {"sentence": text(found.group("sentence")), "eventName": event["eventName"],
            "additionalEventData": event.get("additionalEventData"), "resources": resources}


def read_dataset(page: str) -> dict:
    """What the page says a Dataset is: its paragraph, the one dataset it says is supported, and its ARN's format."""
    dataset = section(page, DATASET_HEADING_RE, DATASET_PAGE)
    paragraphs = [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", dataset, re.S)]
    only = [(paragraph, found) for paragraph in paragraphs for found in [ONLY_DATASET_RE.search(paragraph)] if found]
    formats = [found for paragraph in paragraphs for found in [ARN_FORMAT_RE.match(paragraph)] if found]
    if len(only) != 1 or len(formats) != 1 or only[0][1].group("id") != formats[0].group("id"):
        raise ValueError(f"{DATASET_PAGE} does not say once which one dataset is supported and give its ARN's format "
                         f"once: its wording changed")
    return {"sentence": only[0][0], "id": only[0][1].group("id"), "arnFormat": formats[0].group(0)}


def read_endpoint(page: str) -> dict:
    """The OTLP endpoint the page sends metrics to, its endpoint prefix and path, and the permission it says sending
    them needs."""
    endpoint = section(page, ENDPOINT_HEADING_RE, ENDPOINT_PAGE)
    sentences = [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", endpoint, re.S)]
    urls = [text(pre) for pre in re.findall(r"<pre[^>]*>(.*?)</pre>", endpoint, re.S)]
    url = ENDPOINT_URL_RE.match(urls[0]) if len(urls) == 1 else None
    if ENDPOINT_SENTENCE not in sentences or not url:
        raise ValueError(f"{ENDPOINT_PAGE} does not give the one OTLP endpoint metrics are sent to: its wording "
                         f"changed")
    permissions = [found for paragraph in re.findall(r"<p>(.*?)</p>", section(page, IAM_HEADING_RE, ENDPOINT_PAGE),
                                                     re.S)
                   for found in [PERMISSION_RE.match(text(paragraph))] if found]
    if len(permissions) != 1 or permissions[0].group("sent") != "metrics":
        raise ValueError(f"{ENDPOINT_PAGE} does not say once which permission sending metrics needs: its wording "
                         f"changed")
    return {"sentence": ENDPOINT_SENTENCE, "url": url.group(0), "endpointPrefix": url.group("prefix"),
            "path": url.group("path"), "sent": "metrics", "permission": permissions[0].group(0),
            "action": permissions[0].group("action")}


def build(events_page: str, dataset_page: str, endpoint_page: str) -> dict:
    return {
        "_source": {
            "pages": [EVENTS_PAGE, DATASET_PAGE, ENDPOINT_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the user guide's table of CloudWatch data events and the resource type CloudTrail "
                    "logs it under, its notes and its example event of metrics sent through the OTLP endpoint; the "
                    "one dataset the guide says is supported and its ARN's format; and the OTLP endpoint metrics "
                    "are sent to, with the permission sending them needs, copied as they stand.",
        },
        "events": read_events(events_page),
        "notes": read_notes(events_page),
        "example": read_example(events_page),
        "dataset": read_dataset(dataset_page),
        "endpoint": read_endpoint(endpoint_page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, str, str]:
    """The data-events page, the dataset page and the OTLP endpoint page."""
    return fetch(EVENTS_PAGE), fetch(DATASET_PAGE), fetch(ENDPOINT_PAGE)


def stale(vendored: dict, events_page: str, dataset_page: str, endpoint_page: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(events_page, dataset_page, endpoint_page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source") \
        or vendored.get("_source", {}).get("pages") != built["_source"]["pages"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon CloudWatch user guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon CloudWatch user guide does: "
                  f"run tools/aws/fetch_cloudwatch_dataset_events.py and then make iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon CloudWatch user guide")
        return 0
    built = build(*pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['events'])} events)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
