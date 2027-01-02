#!/usr/bin/env python3
"""Vendor what AWS says of throttling a hot partition key of a DynamoDB table or index into
tools/aws/sources/dynamodb-throttling.json, which the throttling of the native DynamoDB backend follows, except where its code names an answer measured on AWS.

RULES names each rule, its page, how its first sentence starts and how many sentences it has. The script copies them as
they stand. A page without them is refused, so a reworded rule fails rather than leaving the code following one AWS no
longer states.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_throttling.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_dynamodb_throttling.py --verify  # online: the pages still say what the file does
"""
from __future__ import annotations

import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from vendored_sources import fetch_url, sentences_from

GUIDE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/"
API = "https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/"
KEY_RANGE = GUIDE + "throttling-key-range-limit-exceeded-mitigation.html"
INDEX = GUIDE + "gsi-throttling.html"
CAPACITY = GUIDE + "burst-adaptive-capacity.html"
TRANSACT = API + "API_TransactWriteItems.html"
BATCH_GET = API + "API_BatchGetItem.html"
INSIGHTS = GUIDE + "contributorinsights_HowItWorks.html"
# What a rule is about: the page, the start of its first sentence, the number of sentences.
RULES = {
    "partitionLimits": (GUIDE + "bp-partition-key-design.html",
                        "Every partition in a DynamoDB table is designed to deliver", 1),
    "readsAndWritesApart": (KEY_RANGE, "DynamoDB's partition-level throttling operates independently", 1),
    "burst": (CAPACITY, "DynamoDB currently retains up to five minutes", 1),
    "reason": (API + "API_ThrottlingReason.html", "KeyRangeThroughputExceeded: The request rate directed at", 1),
    "provisionedTableError": (GUIDE + "throttling-diagnosing-workflow.html",
                              "For example, consider this scenario where you receive the following exception "
                              "ProvisionedThroughputExceededException", 1),
    "provisionedTableMode": (TRANSACT, "This Message is received when provisioned throughput is exceeded is on", 1),
    "onDemandTableMode": (TRANSACT, "This message is returned when writes get throttled on an On-Demand table", 1),
    "onDemandTableError": (GUIDE + "Programming.Errors.html",
                           "For tables using on-demand mode, this exception might be returned", 1),
    "indexError": (INDEX, "GSI partition limits exceeded: Happens when individual GSI partitions", 2),
    "indexBlocksTableWrite": (INDEX, "If a GSI doesn't have sufficient capacity to handle these updates", 1),
    "tableAndIndexesNeedCapacity": (GUIDE + "GSI.html", "For a table write to succeed, the provisioned throughput", 2),
    "untouchedIndex": (GUIDE + "GSI.html", "If a write to a table does not require a global secondary index", 1),
    "failedCondition": (GUIDE + "WorkingWithItems.html", "If a ConditionExpression evaluates to false during", 2),
    "ttlDeletes": (GUIDE + "TTL.html", "DynamoDB automatically deletes expired items within a few days", 1),
    "imports": (GUIDE + "S3DataImport.HowItWorks.html", "Import from Amazon S3 does not consume write capacity", 1),
    "bulkPuts": (GUIDE + "BulkPutItems.HowItWorks.html", "The writes run on a separate path and consume none of", 1),
    "provisionedTableMessage": (TRANSACT, "The level of configured provisioned throughput for the table was", 2),
    "provisionedIndexMessage": (TRANSACT, "The level of configured provisioned throughput for one or more global", 2),
    "onDemandTableMessage": (TRANSACT, "Throughput exceeds the current capacity of your table or index.", 3),
    "onDemandIndexMessage": (TRANSACT, "Throughput exceeds the current capacity for one or more global", 2),
    "batchWriteAndTransaction": (KEY_RANGE, "When individual items within a BatchWriteItem request are throttled", 3),
    "batchWriteOfNothing": (API + "API_BatchWriteItem.html",
                            "If BatchWriteItem cannot process any items due to throttling", 1),
    "batchRead": (BATCH_GET, "If none of the items can be processed due to insufficient provisioned throughput", 2),
    "readOfMissingItem": (BATCH_GET, "Requests for nonexistent items consume the minimum read capacity units", 1),
    "indexReads": (KEY_RANGE, "The consumption rate of one or more partitions in your DynamoDB GSI exceeds the "
                              "partition's read throughput limit", 1),
    "replayedTransaction": (TRANSACT, "Subsequent TransactWriteItems calls with the same client token return", 1),
    "provisionedCancellationCode": (TRANSACT, "Code: ProvisionedThroughputExceeded", 1),
    "onDemandCancellationCode": (TRANSACT, "Code: ThrottlingError", 1),
    "batchStatementCodes": (API + "API_BatchStatementError.html", "Valid Values: ConditionalCheckFailed |", 1),
    "throttleCount": (INSIGHTS, "DynamoDB measures throttle frequency using ThrottleCount", 1),
    "throttledItems": (INSIGHTS, "If a table or global secondary index includes sort keys, each throttled item", 1),
    "throttledIndexWrites": (INSIGHTS, "Write throttling caused by insufficient write capacity for a global", 2),
    "insightsWithoutPartiQL": (INSIGHTS, "DynamoDB CloudWatch Contributor Insights does not support PartiQL", 1),
    "throttledRulesStay": (INSIGHTS, "Throttled keys CloudWatch rules remain intact", 1),
}
FIELDS = tuple(RULES)
SOURCES = tuple(dict.fromkeys(page for page, _, _ in RULES.values()))
OUTPUT = vendored_sources.REPO_ROOT / "tools/aws/sources/dynamodb-throttling.json"


def build(fetch) -> dict:
    pages = {url: fetch(url) for url in SOURCES}
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(vendored_sources.REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "When DynamoDB throttles a partition key and what it answers, copied as the pages say it.",
        },
        **{name: sentences_from(pages[url], url, opening, count) for name, (url, opening, count) in RULES.items()},
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the DynamoDB developer guide and API reference", None,
                                lambda built: f"{sum(len(built[field]['sentences']) for field in FIELDS)} sentences")


if __name__ == "__main__":
    sys.exit(main())
