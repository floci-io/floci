#!/usr/bin/env python3
"""Writes a native build's size and memory record to the job summary.

Quarkus always writes GraalVM's build-output JSON next to the native source jar. This reads it and
appends a table to $GITHUB_STEP_SUMMARY: total image, code area, image heap, resources, reachable
types and methods, the gzip size of the binary (which tracks the compressed layer Docker Hub
reports), and how the builder fared: GC share of the build time, peak RSS against the runner's
memory, and the heap it was given.

The builder is close to the memory of the free 16 GB runners, so a GC share above the warning
threshold, or a peak RSS near the runner's memory, raises a ::warning:: annotation: the build still passes, but it is near the point where it
slows down sharply and then fails (2026-12-29: 74 percent GC, then the build watchdog aborted it).

Usage: native-build-report.py <label> [--warn-gc-percent N]. Never fails the job; with no stats file
(a build that died before writing it) it says so and exits 0.
"""

import argparse
import glob
import json
import os
import subprocess
import sys


def mib(value):
    return f"{value / 2**20:.1f} MiB"


def gib(value):
    return f"{value / 2**30:.2f} GiB"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("label")
    parser.add_argument("--warn-gc-percent", type=float, default=30.0)
    parser.add_argument("--warn-rss-percent", type=float, default=90.0)
    args = parser.parse_args()
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY", "/dev/stdout")

    found = glob.glob("target/*-native-image-source-jar/*-build-output-stats.json")
    if not found:
        message = f"No native build output stats for {args.label}: the build did not get far enough to write them."
        print(message)
        with open(summary_path, "a") as summary:
            summary.write(f"### Native build ({args.label})\n\n{message}\n\n")
        return 0

    stats = json.load(open(found[0]))
    details = stats.get("image_details", {})
    analysis = stats.get("analysis_results", {})
    usage = stats.get("resource_usage", {})
    rows = []
    if details:
        rows += [("total image", mib(details["total_bytes"])),
                 ("code area", mib(details["code_area"]["bytes"])),
                 ("image heap", mib(details["image_heap"]["bytes"]))]
        resources = details.get("image_heap", {}).get("resources")
        if resources:
            rows.append(("resources in heap", f"{mib(resources['bytes'])} ({resources['count']} files)"))
    runners = glob.glob("target/*-runner")
    if runners:
        gz = subprocess.run(f"gzip -c '{runners[0]}' | wc -c", shell=True, capture_output=True, text=True)
        if gz.returncode == 0 and gz.stdout.strip():
            rows.append(("binary gzip (Hub layer estimate)", f"{int(gz.stdout) / 1e6:.2f} MB"))
    if analysis:
        rows.append(("reachable types / methods",
                     f"{analysis['types']['reachable']} / {analysis['methods']['reachable']}"))

    gc_share = None
    rss_share = None
    gc = usage.get("garbage_collection", {})
    memory = usage.get("memory", {})
    total_secs = usage.get("total_secs")
    if gc and total_secs:
        gc_share = 100.0 * gc.get("total_secs", 0) / total_secs
        rows.append(("build time / GC time", f"{total_secs:.0f}s / {gc.get('total_secs', 0):.0f}s ({gc_share:.1f} percent GC, {gc.get('count', 0)} GCs)"))
    if gc.get("max_heap"):
        rows.append(("builder heap (max)", gib(gc["max_heap"])))
    if memory.get("peak_rss_bytes"):
        total = memory.get("system_total")
        rss_share = 100.0 * memory["peak_rss_bytes"] / total if total else None
        share = f" of {gib(total)} ({rss_share:.0f} percent)" if total else ""
        rows.append(("peak RSS", gib(memory["peak_rss_bytes"]) + share))

    with open(summary_path, "a") as summary:
        summary.write(f"### Native build ({args.label})\n\n| metric | value |\n|---|---|\n")
        summary.writelines(f"| {key} | {value} |\n" for key, value in rows)
        summary.write("\n")
    print("\n".join(f"{key}: {value}" for key, value in rows))

    if gc_share is not None and gc_share > args.warn_gc_percent:
        print(f"::warning title=native build memory ({args.label})::The builder spent {gc_share:.0f} percent of the "
              f"build in GC (threshold {args.warn_gc_percent:.0f}). It is close to its heap limit; the build slows "
              f"sharply and then fails past this point.")
    if rss_share is not None and rss_share > args.warn_rss_percent:
        print(f"::warning title=native build memory ({args.label})::The builder's peak RSS was {rss_share:.0f} percent "
              f"of the runner's memory (threshold {args.warn_rss_percent:.0f}). Past this the runner swaps or is killed.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as error:  # A report must never fail the build it reports on.
        print(f"::warning title=native build report::Could not read the native build stats: {error}")
        sys.exit(0)
