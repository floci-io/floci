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
  *'"modelId":"cli-tool"'*'"toolResult":'*)
    # The turn after a tool call: keeps the request next to $1 for the test to read, then answers.
    printf '%s' "$request" > "$(dirname "$1")/tool-result-request.json"
    printf '%s\n' '{"contentBlockDelta":{"delta":{"text":"It is sunny in Taipei."}}}'
    printf '%s\n' '{"messageStop":{"stopReason":"end_turn"}}'
    ;;
  *'"modelId":"cli-tool"'*)
    # Calls the get_weather tool, its input split over two fragments.
    printf '%s\n' '{"messageStart":{"role":"assistant"}}'
    printf '%s\n' '{"contentBlockStart":{"contentBlockIndex":0,"start":{"toolUse":{"toolUseId":"tooluse_fixture_1","name":"get_weather"}}}}'
    printf '%s\n' '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"toolUse":{"input":"{\"city\":"}}}}'
    printf '%s\n' '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"toolUse":{"input":"\"Taipei\"}"}}}}'
    printf '%s\n' '{"contentBlockStop":{"contentBlockIndex":0}}'
    printf '%s\n' '{"messageStop":{"stopReason":"tool_use"}}'
    printf '%s\n' '{"metadata":{"usage":{"inputTokens":7,"outputTokens":4}}}'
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
