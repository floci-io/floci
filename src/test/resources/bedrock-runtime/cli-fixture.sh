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
  *'"modelId":"cli-guardrail-judge"'*)
    # GuardrailSemanticChecksIntegrationTest: a classifier answering from markers in the text under test, never from
    # the instructions: judge-topic-hit:<topic name>, judge-content:<TYPE>:<NONE|LOW|MEDIUM|HIGH>,
    # judge-grounding:<GROUNDING|RELEVANCE>:<score>, judge-pii:<TYPE>:<text>; (the text ends at a semicolon),
    # judge-malformed and judge-throttle. Each call adds a line to judge-calls next to $1, which JudgeCalls counts.
    mkdir -p "$(dirname "$1")"
    echo call >> "$(dirname "$1")/judge-calls"
    case "$request" in
      *judge-throttle*)
        echo '{"error":{"kind":"throttling","message":"Usage limit reached"}}'
        ;;
      *judge-malformed*)
        echo '{"contentBlockDelta":{"delta":{"text":"I cannot classify that."}}}'
        echo '{"messageStop":{"stopReason":"end_turn"}}'
        ;;
      *)
        names=$(printf '%s' "$request" | grep -o '\\"name\\":\\"[^\\]*\\"' | sed 's/^\\"name\\":\\"//; s/\\"$//')
        types=$(printf '%s' "$request" | grep -o '\\"type\\":\\"[A-Z_]*\\"' | sed 's/^\\"type\\":\\"//; s/\\"$//')
        answer='{'
        section=''
        if [ -n "$names" ]; then
          answer="$answer\"topics\":["
          separator=''
          while IFS= read -r name; do
            case "$request" in
              *"judge-topic-hit:$name"*) detected=true ;;
              *) detected=false ;;
            esac
            answer="$answer$separator{\"name\":\"$name\",\"detected\":$detected}"
            separator=,
          done <<NAMES
$names
NAMES
          answer="$answer]"
          section=,
        fi
        filters=$(printf '%s\n' "$types" | grep -e '^HATE$' -e '^INSULTS$' -e '^SEXUAL$' -e '^VIOLENCE$' \
          -e '^MISCONDUCT$' -e '^PROMPT_ATTACK$')
        scored=$(printf '%s\n' "$types" | grep -e '^GROUNDING$' -e '^RELEVANCE$')
        entities=$(printf '%s\n' "$types" | grep -v -e '^HATE$' -e '^INSULTS$' -e '^SEXUAL$' -e '^VIOLENCE$' \
          -e '^MISCONDUCT$' -e '^PROMPT_ATTACK$' -e '^GROUNDING$' -e '^RELEVANCE$')
        if [ -n "$filters" ]; then
          answer="$answer$section\"contentFilters\":["
          separator=''
          while IFS= read -r type; do
            confidence=$(printf '%s' "$request" | grep -o "judge-content:$type:[A-Z]*" | head -n 1 | sed 's/.*://')
            answer="$answer$separator{\"type\":\"$type\",\"confidence\":\"${confidence:-NONE}\"}"
            separator=,
          done <<TYPES
$filters
TYPES
          answer="$answer]"
          section=,
        fi
        if [ -n "$scored" ]; then
          answer="$answer$section\"contextualGrounding\":["
          separator=''
          while IFS= read -r type; do
            score=$(printf '%s' "$request" | grep -o "judge-grounding:$type:[0-9.]*" | head -n 1 | sed 's/.*://')
            answer="$answer$separator{\"type\":\"$type\",\"score\":${score:-1.0}}"
            separator=,
          done <<SCORES
$scored
SCORES
          answer="$answer]"
          section=,
        fi
        if [ -n "$entities" ]; then
          answer="$answer$section\"pii\":["
          separator=''
          while IFS= read -r type; do
            found=''
            matchSeparator=''
            for match in $(printf '%s' "$request" | grep -o "judge-pii:$type:[^;\\]*" | sed 's/^[^:]*:[^:]*://; s/ /~/g'); do
              found="$found$matchSeparator\"$(printf '%s' "$match" | tr '~' ' ')\""
              matchSeparator=,
            done
            answer="$answer$separator{\"type\":\"$type\",\"matches\":[$found]}"
            separator=,
          done <<ENTITIES
$entities
ENTITIES
          answer="$answer]"
        fi
        answer="$answer}"
        escaped=$(printf '%s' "$answer" | sed 's/"/\\"/g')
        printf '{"contentBlockDelta":{"delta":{"text":"%s"}}}\n' "$escaped"
        echo '{"messageStop":{"stopReason":"end_turn"}}'
        ;;
    esac
    ;;
  *'"modelId":"cli-text"'* | *'"modelId":"anthropic.cli-text"'* | *'"modelId":"openai.cli-text"'* | *'"modelId":"anthropic.claude-'* | *'"modelId":"us.anthropic.claude-'* | *'"modelId":"arn:aws:bedrock:'*':inference-profile/us.anthropic.claude-'*)
    echo '{"contentBlockDelta":{"delta":{"text":"Hello from the cli backend"}}}'
    echo '{"messageStop":{"stopReason":"end_turn"}}'
    echo '{"metadata":{"usage":{"inputTokens":3,"outputTokens":5}}}'
    ;;
  *'"modelId":"cli-guardrail-unaware"'*)
    # ConverseGuardrailIntegrationTest: refuses guardrailConfig like agent-cli-adapters, answers otherwise.
    case "$request" in
      *'"guardrailConfig"'*)
        echo '{"error":{"kind":"validation","message":"guardrailConfig is not supported by agent-cli-adapters yet."}}'
        ;;
      *)
        echo '{"contentBlockDelta":{"delta":{"text":"Hello from the cli backend"}}}'
        echo '{"messageStop":{"stopReason":"end_turn"}}'
        ;;
    esac
    ;;
  *'"modelId":"anthropic.cli-masked"'*'{Codename}'*)
    # InvokeModelGuardrailIntegrationTest: tells whether the guardrail masked the prompt before it arrived.
    echo '{"contentBlockDelta":{"delta":{"text":"The prompt arrived masked."}}}'
    ;;
  *'"modelId":"anthropic.cli-masked"'*)
    echo '{"contentBlockDelta":{"delta":{"text":"The prompt arrived unmasked."}}}'
    ;;
  *'"modelId":"anthropic.cli-tool-text"'* | *'"modelId":"openai.cli-tool-text"'*)
    # InvokeModelGuardrailIntegrationTest: text, then a tool call, stopping for the tool.
    printf '%s\n' '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"text":"Hello from the cli backend"}}}'
    printf '%s\n' '{"contentBlockStop":{"contentBlockIndex":0}}'
    printf '%s\n' '{"contentBlockStart":{"contentBlockIndex":1,"start":{"toolUse":{"toolUseId":"tooluse_fixture_2","name":"get_weather"}}}}'
    printf '%s\n' '{"contentBlockDelta":{"contentBlockIndex":1,"delta":{"toolUse":{"input":"{\"city\":\"Taipei\"}"}}}}'
    printf '%s\n' '{"contentBlockStop":{"contentBlockIndex":1}}'
    printf '%s\n' '{"messageStop":{"stopReason":"tool_use"}}'
    printf '%s\n' '{"metadata":{"usage":{"inputTokens":7,"outputTokens":4}}}'
    ;;
  *'"modelId":"anthropic.cli-timeout"'*)
    # A timeout reported after the first content, once the stream has started.
    echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
    echo '{"error":{"kind":"timeout","message":"The model took too long."}}'
    ;;
  *'"modelId":"cli-stop-sequence"'* | *'"modelId":"anthropic.cli-stop-sequence"'*)
    # Stops on a stop sequence and reports it, with fields no request asks for.
    echo '{"contentBlockDelta":{"delta":{"text":"1 2 3"}}}'
    echo '{"messageStop":{"stopReason":"stop_sequence","additionalModelResponseFields":{"stop_sequence":"###","usage":{"output_tokens":5,"input_tokens":3},"unrequested":true}}}'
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
