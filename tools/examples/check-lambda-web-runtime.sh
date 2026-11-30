#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../.."
exec ./mvnw -B -ntp -DargLine= -DfailIfNoTests=true \
    '-Dtest=LambdaWebPlatformLogTest#initStartReportsTheVersionOfTheConfiguredRuntime' test
