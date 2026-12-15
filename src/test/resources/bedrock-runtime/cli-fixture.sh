#!/bin/sh
# Stands in for the bedrock-runtime cli command in BedrockRuntimeCliIntegrationTest.
# The model ID picks the behavior. $1 is the file where cli-slow writes its child's pid.
request=$(cat)
case "$request" in
  *'"profileModelIds":['*)
    # An application inference profile: answers with the model ids Floci sent, comma-separated.
    ids=$(printf '%s' "$request" | sed -n 's/.*"profileModelIds":\[\([^]]*\)\].*/\1/p' | tr -d '"')
    echo "{\"contentBlockDelta\":{\"delta\":{\"text\":\"profileModelIds=$ids\"}}}"
    echo '{"messageStop":{"stopReason":"end_turn"}}'
    echo '{"metadata":{"usage":{"inputTokens":3,"outputTokens":5}}}'
    ;;
  *'"modelId":"cli-text"'* | *'"modelId":"anthropic.cli-text"'* | *'"modelId":"openai.cli-text"'*)
    echo '{"contentBlockDelta":{"delta":{"text":"Hello from the cli backend"}}}'
    echo '{"messageStop":{"stopReason":"end_turn"}}'
    echo '{"metadata":{"usage":{"inputTokens":3,"outputTokens":5}}}'
    ;;
  *'"modelId":"cli-throttled"'* | *'"modelId":"anthropic.cli-throttled"'*)
    echo '{"error":{"kind":"throttling","message":"Usage limit reached"}}'
    ;;
  *'"modelId":"cli-throttled-retry"'*)
    echo '{"error":{"kind":"throttling","message":"Usage limit reached","retryAfterSeconds":7}}'
    ;;
  *'"modelId":"cli-crash"'*)
    echo 'session expired' >&2
    exit 2
    ;;
  *'"modelId":"cli-slow"'* | *'"modelId":"anthropic.cli-slow"'*)
    # Start the child and record it before the delta that tells the test to disconnect.
    sleep 60 &
    echo $! > "$1"
    echo '{"contentBlockDelta":{"delta":{"text":"first"}}}'
    wait
    ;;
  *)
    echo '{"error":{"kind":"validation","message":"Unknown test model."}}'
    ;;
esac
