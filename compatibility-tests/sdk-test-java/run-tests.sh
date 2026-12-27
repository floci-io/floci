#!/usr/bin/env bash
set -u

status=0
mvn test -Dorg.slf4j.simpleLogger.defaultLogLevel=warn "$@" || status=$?

shopt -s nullglob
reports=(target/surefire-reports/TEST-*.xml target/surefire-reports/*.txt
         target/surefire-reports/*.dump target/surefire-reports/*.dumpstream)
if (( ${#reports[@]} > 0 )); then
    results=${SDK_TEST_RESULTS_DIR:-/results}
    if ! mkdir -p -- "$results" || ! cp -- "${reports[@]}" "$results/"; then
        echo "Could not collect Java SDK test reports in $results" >&2
        if (( status == 0 )); then
            status=1
        fi
    fi
fi
exit "$status"
