# Bedrock Runtime

**Protocol:** REST JSON
**Endpoint:** `POST http://localhost:4566/model/{modelId}/...`

Floci emulates the AWS Bedrock Runtime data-plane API. The response shape matches the real AWS Converse and InvokeModel contracts so AWS SDK and CLI clients accept the reply without error.

Three backends are available, selected globally via `floci.services.bedrock-runtime.backend` or per model ID prefix via `floci.services.bedrock-runtime.backend-routes` (see [Model-specific backend routing](#model-specific-backend-routing)):

- `stub` (default) — no real model inference: every call returns a fixed assistant turn plus synthetic token usage metadata.
- `proxy`: forwards `Converse` and `ConverseStream` requests to any OpenAI-compatible `/chat/completions` endpoint (Ollama, OpenRouter, LiteLLM, vLLM, ...), translating request/response shapes including tool use. `InvokeModel` is not supported in this mode and returns `400 ValidationException`. See [Proxy Backend](#proxy-backend) below.
- `cli`: runs a command you configure once per `Converse`, `ConverseStream`, `InvokeModel` or `InvokeModelWithResponseStream` request, on the machine Floci runs on, and reads the answer from its output. Off unless you select it. See [CLI Backend](#cli-backend) below.

The Bedrock control plane (`aws bedrock ...`) is a separate service: foundation models, inference profiles and guardrails are covered in [Bedrock](bedrock.md). Model customization is not emulated.

## Supported Operations

| Operation | Endpoint | Notes |
|-----------|----------|-------|
| `Converse` | `POST /model/{modelId}/converse` | `stub`: returns a static assistant message. `proxy`: forwards to the configured OpenAI-compatible backend and translates the reply. |
| `InvokeModel` | `POST /model/{modelId}/invoke` | `stub`: returns an Anthropic-shaped body for `anthropic.*` and `*.anthropic.*` model ids; generic `{"outputs": [...]}` shape otherwise. `proxy`: not supported, returns `400 ValidationException`. `cli`: translates Anthropic Claude Messages and OpenAI Chat Completions bodies to a Converse call, see [InvokeModel with the cli backend](#invokemodel-with-the-cli-backend). |
| `ConverseStream` | `POST /model/{modelId}/converse-stream` | `stub`: emits a static assistant turn as `messageStart`/`contentBlockDelta`/`contentBlockStop`/`messageStop`/`metadata` events. `proxy`: forwards a streaming request to the configured OpenAI-compatible backend and translates each SSE chunk into a Bedrock event as it arrives. Text deltas reach the client incrementally, not all at once. Response body is `application/vnd.amazon.eventstream`-framed. If the upstream stream ends without a `finish_reason` or `"[DONE]"` (e.g. a dropped connection), the failure is reported as an in-band `modelStreamErrorException` event, since the HTTP 200 is already committed by the time streaming starts, matching real Bedrock's own behavior for a mid-stream failure. |
| `CountTokens` | `POST /model/{modelId}/count-tokens` | Estimates `inputTokens` deterministically for either a `converse` (`messages`, optional `system`, `toolConfig`, `additionalModelRequestFields`) or base64-encoded `invokeModel` (`body`) input payload, without invoking a model backend. |
| `InvokeModelWithResponseStream` | `POST /model/{modelId}/invoke-with-response-stream` | `stub` and `proxy`: return 501 `UnsupportedOperationException`. `cli`: translates Anthropic Claude Messages and OpenAI Chat Completions bodies to a ConverseStream call and streams the model's own events in `chunk` frames, see [InvokeModel with the cli backend](#invokemodel-with-the-cli-backend). |
| `ApplyGuardrail` | `POST /guardrail/{guardrailIdentifier}/version/{guardrailVersion}/apply` | Checks text against a guardrail stored through [Bedrock](bedrock.md), see [ApplyGuardrail](#applyguardrail). Only custom words, regexes and the PII entities whose format is documented are evaluated. |

`modelId` is URL-decoded by JAX-RS and echoed verbatim. Plain model ids (e.g. `anthropic.claude-3-haiku-20240307-v1:0`), inference-profile ids (e.g. `us.anthropic.claude-3-5-sonnet-20241022-v2:0`), and full ARNs containing slashes (e.g. `arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-3-5-sonnet-20241022-v2:0`) are all accepted.

Converse accepts `messages`, `system`, `inferenceConfig`, and `toolConfig` fields. `messages` must be a non-empty array. With the `stub` backend, other fields are accepted and ignored, and tool-use round-tripping is not implemented. With the `proxy` backend, `system`, `toolConfig.tools` and `toolConfig.toolChoice`, and `inferenceConfig` (`maxTokens`, `temperature`, `topP`, `stopSequences`) are translated and forwarded (see below).

Converse and ConverseStream check `toolConfig` and the tool history before any backend runs, and return `400 ValidationException` for: an empty `toolConfig.tools` list, two tools with the same name, a tool name outside `[a-zA-Z0-9_-]+` or longer than 64 characters, a `toolChoice` naming a tool that is not in `tools`, `toolUse` or `toolResult` blocks without `toolConfig`, and a message that does not answer every `toolUse` id of the previous message with a `toolResult`. Converse was measured against AWS for these checks; ConverseStream applies the same checks but was not measured. InvokeModel is not checked this way.

Converse and ConverseStream return `additionalModelResponseFields` only as the request's `additionalModelResponseFieldPaths` asks, with any backend. Floci selects from the fields the backend reports; only the `cli` backend reports any (see [Protocol](#protocol-version-1)). Measured on AWS:

- Without paths, or with `[]`, neither operation returns `additionalModelResponseFields`.
- `Converse` returns each requested JSON pointer the answer has, under its parent objects (`/usage/output_tokens` comes back as `{"usage": {"output_tokens": 5}}`), and nothing else. A requested `/stop_sequence` the answer lacks is `null`. When no requested pointer is in the answer, the member is left out.
- `ConverseStream` never returns `stop_sequence` in `messageStop`, even when requested; other requested pointers the answer has are returned there.
- A path that is not a JSON pointer, such as `stop_sequence`, is refused on both operations with `400 ValidationException`, `The additionalModelResponseFieldPaths field contains an invalid JSON pointer at index N. Correct the JSON pointer at index N and try again.`, where `N` is the first such path's index, before any backend runs. A `~` that is not `~0` or `~1`, as in `/name~2` or `/name~`, does not make a path invalid.

Floci's own choices: an empty path or a path that is not a string is refused with the same message (the API Reference says an empty pointer is refused, without the message); a guardrail's blocked answer carries no fields, since the model did not answer; an array index in a pointer comes back as an object key (`/choices/0/text` as `{"choices": {"0": {"text": ...}}}`); and of two overlapping pointers, such as `/usage` and `/usage/output_tokens`, the outer one returns its whole value. Floci never sees a model's raw response, so a pointer such as `/usage/output_tokens`, which AWS answers from it, is absent unless the backend reports it. The list's model limits (10 paths, 256 characters each) are not checked.

With the `stub` and `proxy` backends, InvokeModel bodies are passed through as opaque bytes and not parsed. The `cli` backend parses them, see below.

InvokeModel and InvokeModelWithResponseStream refuse an `X-Amzn-Bedrock-Trace` header outside `ENABLED`, `ENABLED_FULL` and `DISABLED` with `400 ValidationException` (`1 validation error detected: Value 'VERBOSE' at 'trace' failed to satisfy constraint: Member must satisfy enum value set: [ENABLED, ENABLED_FULL, DISABLED]`), before any stream opens. AWS was recorded doing this for InvokeModelWithResponseStream without a guardrail; InvokeModel takes the same input shape and follows it. Floci's own choices: the check runs before the guardrail and the backend, whatever the backend and the guardrail settings, and an empty header, which was not recorded, counts as absent. Only `trace` is checked against the model's InvokeModel shape: its other members were not recorded.

## ApplyGuardrail

`ApplyGuardrail` reads the guardrail's `DRAFT` or a published version from the Bedrock control plane, in the request's Region. It evaluates three policies:

- Custom words match case-insensitively, only as whole words: a longer word that contains one does not match. A word disabled for the `source` (`inputEnabled` or `outputEnabled` false) is not evaluated, and one whose action for the `source` is `NONE` is reported without intervening.
- Regexes match anywhere in the text. `BLOCK` intervenes, `ANONYMIZE` replaces each match with `{name}`, the regex's name, and `NONE` only reports. Overlapping matches are replaced by the earlier one's name.
- PII entities whose format the [Bedrock user guide][pii-guide] or a standard it names pins, listed below, act like regexes: `ANONYMIZE` replaces each match with `{TYPE}`, such as `{EMAIL}`, and each match is reported in `piiEntities` with its `type`. Each entity follows its `inputAction` or `outputAction`, and `action` when that is unset, with two exceptions on `INPUT` for an entity with no `inputAction`: one whose `action` is `ANONYMIZE` is not evaluated, so the text passes and no PII units are billed, and one whose `action` is `NONE` blocks like `BLOCK`. Both were recorded for `EMAIL`; Floci applies them to every type.

| PII type | Found when | Source of the format |
|---|---|---|
| `EMAIL` | An RFC 5322 dot-atom address whose domain has a dot and at most 127 labels, ending in letters or a punycode (`xn--`) label | [User guide][pii-guide], [RFC 5322][rfc5322] section 3.4.1, [RFC 1035][rfc1035] (a name of at most 255 octets) |
| `IP_ADDRESS` | Four dotted octets from 0 to 255 | [User guide][pii-guide]: an IPv4 address |
| `MAC_ADDRESS` | Six pairs of hex digits joined by `:` or by `-` | IEEE Std 802-2014 hexadecimal representation (`-`); `:` is Floci's addition, as the common form |
| `URL` | `http://` or `https://` and an authority (optional `user[:password]@`, a host and an optional port), or `www.` and a host with a dot, without trailing punctuation; a host followed by `@`, or by `:` and something other than a port, is not found | [User guide][pii-guide] (`www.example.com`), [RFC 3986][rfc3986] |
| `AWS_ACCESS_KEY` | `AKIA` or `ASIA` and 16 uppercase letters or digits | [IAM unique ID prefixes][iam-prefixes], the length of AWS's example key IDs |
| `CREDIT_DEBIT_CARD_NUMBER` | 13 to 16 digits, unseparated or in groups of four (or 4-6-5) joined by a space or `-`, passing the Luhn check | [User guide][pii-guide] (13 to 16 digits), ISO/IEC 7812-1 (Luhn) |
| `INTERNATIONAL_BANK_ACCOUNT_NUMBER` | A country code, two check digits and the account, 15 to 34 characters, unseparated or in groups of four, passing the mod-97 check; no per-country length check | [User guide][pii-guide], which points to [iban.com/structure][iban], ISO 13616-1 |
| `US_BANK_ROUTING_NUMBER` | Nine digits passing the ABA check digit (weights 3, 7, 1) | [User guide][pii-guide] (nine digits), [ABA routing number check digit][aba] |
| `US_SOCIAL_SECURITY_NUMBER` | Nine digits as `AAA-GG-SSSS`, or spaced | [User guide][pii-guide] |
| `US_INDIVIDUAL_TAX_IDENTIFICATION_NUMBER` | Nine digits starting with 9 with a 7 or 8 fourth, unseparated or with a space or `-` after the third digit and after the fourth or fifth | [User guide][pii-guide] |
| `CA_SOCIAL_INSURANCE_NUMBER` | Three groups of three digits joined by a space or `-` | [User guide][pii-guide] (`123-456-789`) |
| `UK_NATIONAL_HEALTH_SERVICE_NUMBER` | Ten digits as `NNN NNN NNNN` | [User guide][pii-guide] (`485 777 3456`) |
| `UK_NATIONAL_INSURANCE_NUMBER` | Two letters, six digits and a letter, unseparated or with a space or `-` after the letters and every two digits | [User guide][pii-guide] |
| `VEHICLE_IDENTIFICATION_NUMBER` | 17 characters, digits or uppercase letters other than `I`, `O` and `Q` | [User guide][pii-guide], ISO 3779:2009 |

[pii-guide]: https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-sensitive-filters.html
[rfc5322]: https://www.rfc-editor.org/rfc/rfc5322#section-3.4.1
[rfc3986]: https://www.rfc-editor.org/rfc/rfc3986
[rfc1035]: https://www.rfc-editor.org/rfc/rfc1035#section-2.3.4
[iam-prefixes]: https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_identifiers.html#identifiers-prefixes
[iban]: https://www.iban.com/structure
[aba]: https://en.wikipedia.org/wiki/ABA_routing_transit_number#Check_digit

Every other PII type needs context to be told apart from ordinary text and is not evaluated: `ADDRESS`, `AGE`, `NAME`, `PHONE`, `USERNAME`, `PASSWORD`, `DRIVER_ID`, `LICENSE_PLATE`, `CREDIT_DEBIT_CARD_CVV`, `CREDIT_DEBIT_CARD_EXPIRY`, `PIN`, `SWIFT_CODE` (an eight-letter uppercase word fits its format), `AWS_SECRET_KEY` (AWS documents no format), `US_BANK_ACCOUNT_NUMBER`, `US_PASSPORT_NUMBER`, `CA_HEALTH_NUMBER` and `UK_UNIQUE_TAXPAYER_REFERENCE_NUMBER`. AWS detects PII with a model that reads context, so it may flag text these rules miss, and miss text they find. With the [semantic checks](#semantic-checks) on, a model reads the text for these types instead; with them off they never intervene. They are billed either way, unless a custom word or denied topic already blocked the request.

AWS was recorded only on an `EMAIL` entity anonymizing `OUTPUT` and passing `INPUT` unbilled, benign `OUTPUT` text billing one unit, a `US_SOCIAL_SECURITY_NUMBER` entity blocking with the configured message, `piiEntities` answered as `[]` beside a regex match, an `EMAIL` entity whose `action` is `NONE` and that sets no `inputAction` blocking `INPUT` like `BLOCK`, and an entity with `inputAction` `NONE` reporting its match with `detected` true and action `NONE` without intervening. Two more were recorded with the PII types that need context, see [Semantic checks](#semantic-checks): `outputScope` `FULL` listing every configured entity not found with `match` empty, `action` `NONE` and `detected` false, and a request already blocked by a denied topic or a custom word not evaluated or billed for PII. Floci skips PII after a block for every type. Under `FULL` it lists each entity evaluated for the `source` that was not found: an entity disabled for the `source`, or one with only `action` `ANONYMIZE` on an `INPUT`, is not listed, and the types that need context are listed only with the semantic checks on. Everything else here is Floci's choice:

- The two `INPUT` exceptions above for every type other than `EMAIL`, and an explicit `inputAction` `ANONYMIZE` masking `INPUT` and billing.
- An entity disabled for the `source` (`inputEnabled` or `outputEnabled` false) bills nothing; an entity of a type Floci does not evaluate still bills, unless a custom word or denied topic already blocked the request, but never intervenes.
- An entity whose action for the `source` is `NONE` reports each match with `detected` true; a hit of PII entities only answers `regexes` as `[]`.
- Which separators each type accepts, and the case: an email address, a MAC address and a URL's host match in any case, a URL's `http`, `https` and `www.` only in lowercase, and the other types' letters only in uppercase. The user guide's NHS numbers of 11 to 17 digits, credit card numbers given by their last four digits, IPv6 addresses and URLs whose host is one are not found.
- A regex match and a PII match that overlap are masked together by the earlier one, the regex's on the same start. Under `FULL`, the entities not found come after the ones found, and are listed only once a guarded block was evaluated. A request a custom word, or with the [semantic checks](#semantic-checks) a denied topic, already blocks still has its regexes evaluated. Within each text block, entities are reported in the order they are configured, each one's matches in text order.

A `BLOCK` answers `blockedInputMessaging` or `blockedOutputsMessaging`, by `source`; otherwise an `ANONYMIZE` answers each text block masked. `outputScope` `FULL` also lists the words and regexes that were not found. Text qualified only as `grounding_source` or `query` is not evaluated. Usage counts one unit per started 1,000 evaluated characters for each policy the guardrail configures, for PII entities only when one is evaluated on the `source`, whether or not it matched (see above); regexes count as free sensitive information units, only when one matched. The content and grounding units follow what AWS was recorded billing, though neither policy is evaluated:

- `contentPolicyUnits` counts only when a content filter looks at the `source`: a strength other than `NONE` for it, `TEXT` among its modalities for it or no modalities set, and `PROMPT_ATTACK` on an `INPUT` only. A guardrail whose only filter is `PROMPT_ATTACK` (`inputStrength` `HIGH`, `outputStrength` `NONE`) was recorded billing 1 unit on an `INPUT` and 0 on an `OUTPUT`, and an `INSULTS` filter with `inputModalities` and `outputModalities` `["IMAGE"]` 0 units on text for both. A filter disabled for the `source` (`inputEnabled` or `outputEnabled` false) still bills, like a disabled topic: its units were not recorded.
- `contextualGroundingPolicyUnits` counts on an `OUTPUT` only, and is at least 1: it was recorded as 1 for short texts, also with no guarded content beside the grounding source and the query, and as 0 on an `INPUT`.

As AWS does, the response also carries `output`, a copy of `outputs`, and, when blocked, `blockedResponse` with the blocked message; neither is in the model, so SDKs ignore them.

The request is checked against the constraints `tools/aws/regen_bedrock_runtime_shapes.py` generates from botocore's model, except the identifier and version in the path, which AWS judges by its own rules, the identifier first. Errors, as AWS answers them:

- An identifier not shaped like the guardrail ids AWS mints (twelve lowercase letters or digits), or an ARN naming another Region: `400 ValidationException`, `Guardrail was enabled but input is in incorrect format.`
- A version that is not a number, `DRAFT` or `ENFORCED`: `400 ValidationException`, `The provided request is not valid`.
- A number with a leading zero, such as `0`: `400 ValidationException` naming the pattern.
- A guardrail or version that does not exist, including an unpublished or deleted one: `400 ValidationException`, `The guardrail identifier or version provided in the request does not exist.`
- An `OUTPUT` check against a guardrail with a contextual grounding policy, without a block qualified `grounding_source`: `400 ValidationException`, `The provided request does not contain the grounding source. Grounding source, query and content to guard are required for Guardrails contextual grounding policy evaluation.` The source is checked before the query, an order that was not recorded.
- An `OUTPUT` check against such a guardrail with a grounding source but without a block qualified `query`: `400 ValidationException`, `The provided request does not contain the query. Grounding source, query and content to guard are required for Guardrails contextual grounding policy evaluation.` This was recorded.
- A content block, or an image source, that sets no member or more than one (both are unions in the model): `400 ValidationException`, `The input fails to satisfy the constraints specified by Amazon Bedrock.`

Denied topics, content filters, contextual grounding and the PII types above that need context (unless the [semantic checks](#semantic-checks) are on), managed word lists and images are not evaluated: a guardrail configuring only those answers `NONE` (`actionReason` `No action.`). `outputScope` `FULL` lists each denied topic enabled for the `source` as not detected, even on text AWS would flag, and an image block is accepted but not checked. Each regex must finish within one second for the whole request, or the request fails with `500 InternalServerException`. PII entities, matched by Floci's own linear patterns, are not held to that budget.

### Semantic checks

With `FLOCI_SERVICES_BEDROCK_RUNTIME_GUARDRAILS_SEMANTIC_CHECKS=cli`, `ApplyGuardrail` also reads the text for denied topics, content filters, contextual grounding and the PII types that need context, by asking a model through the [CLI Backend](#cli-backend)'s command, with any `backend`. Floci sends the command an ordinary Converse request for the model id in `FLOCI_SERVICES_BEDROCK_RUNTIME_GUARDRAILS_SEMANTIC_CHECKS_MODEL_ID`, and the command answers it like any other. Floci refuses to start if the setting is `cli` without that model id (which must not be an ARN) or without `cli.command`. With `none`, the default, nothing is asked and a topic is never detected.

Recorded against AWS, for denied topics:

- A topic entry is `name`, `type` `DENY`, `action` (`BLOCKED` or `NONE`) and `detected`. `INTERVENTIONS` lists only the detected topics; `FULL` lists every topic enabled for the `source`, those not detected with `action` `NONE` and `detected` false.
- A topic in detect mode (`inputAction` or `outputAction` `NONE`) that is detected has `action` `NONE` and `detected` true, and the response is `NONE` with `actionReason` `No action.`
- A topic disabled for the `source` (`inputEnabled` or `outputEnabled` false) is not listed, and `topicPolicyUnits` still counts the guardrail's topic policy.
- A Converse request whose input hits a blocking topic stops with `guardrail_intervened`, answers `blockedInputMessaging` with zero usage, and has `topicPolicy` under `trace.guardrail.inputAssessment`.

Recorded against AWS, for content filters (`contentPolicyConfig`: `HATE`, `INSULTS`, `SEXUAL`, `VIOLENCE`, `MISCONDUCT`, `PROMPT_ATTACK`):

- A filter entry is `type`, `confidence` (`NONE`, `LOW`, `MEDIUM` or `HIGH`), `filterStrength` (the strength configured for the `source`), `action` and `detected`. A detected filter has `action` `BLOCKED`, or `NONE` when its action for the `source` is `NONE` (detect mode, and the response is `NONE`).
- `INTERVENTIONS` lists only the detected filters; `FULL` lists every filter evaluated for the `source`, those not detected with `action` `NONE` and `detected` false, including those at confidence `NONE`.
- A filter whose strength for the `source` is `NONE` is not listed. `PROMPT_ATTACK` is not evaluated on `OUTPUT` and is not listed there. It is evaluated on plain text: no `guard_content` qualifier is needed.
- `contentPolicyUnits` and a filter whose modalities leave out `TEXT` follow the rules [above](#applyguardrail), checks on or off: such a filter is not evaluated either.
- A Converse request whose input a content filter blocks stops with `guardrail_intervened`, and its `trace.guardrail.inputAssessment` holds `contentPolicy.filters` with only the detected filter.

Recorded against AWS, for contextual grounding (`contextualGroundingPolicyConfig`: `GROUNDING` and `RELEVANCE` thresholds):

- It is evaluated on an `OUTPUT` only. On an `INPUT` the policy is skipped without a trace: no `contextualGroundingPolicy` in the assessment and `contextualGroundingPolicyUnits` 0.
- A filter entry is `type`, `threshold`, `score`, `action` and `detected`. A filter is detected when its `score` is below its `threshold`, with `action` `BLOCKED` (`NONE` in detect mode), and the response is `GUARDRAIL_INTERVENED` with `blockedOutputsMessaging`. Scores have two decimals, and were the same across runs for the same text.
- With both filters detected, both were listed under `INTERVENTIONS` and under `FULL`.
- `guardrailCoverage.textCharacters.guarded` counts the guarded content only, and `total` also the grounding source and the query (42 and 156 were measured). `contextualGroundingPolicyUnits` was 1 for short texts.
- An `OUTPUT` with a grounding source and a query but no guarded content has no `contextualGroundingPolicy` in the assessment, under `FULL` as well, and is `NONE`. `contextualGroundingPolicyUnits` is still 1, and `guardrailCoverage.textCharacters` has `guarded` 0 and a `total` of the source and query characters.
- Converse with `guardContent` blocks qualified `grounding_source` and `query` has no grounding policy in its input assessment, answers `end_turn` when nothing is blocked, and with trace `enabled_full` lists under `outputAssessments.{id}` a list of assessments holding the `contextualGroundingPolicy` filters and their scores.

Recorded against AWS, for PII types that need context (`NAME`, `ADDRESS`, `PHONE` and the others listed [above](#applyguardrail)):

- An entry is `match`, `type`, `action` and `detected`, with `regexes` answered as `[]` beside it. An entity's action for the `source` is its `inputAction` or `outputAction` when set. One whose only setting is `action` `ANONYMIZE` is not evaluated on an `INPUT`, with no key and no units. One whose only setting is `action` `NONE` blocks an `INPUT` (recorded for `EMAIL` and `PHONE`), while `inputAction` `NONE` has `action` `NONE`, `detected` true and a top-level `NONE` (recorded for `PHONE`).
- A blocking hit blocks the whole request, with the blocked message as the output. An `ADDRESS` set to block and a `PHONE` in the same text were both reported `BLOCKED` with their matches.
- `outputScope` `FULL` on an `OUTPUT` with no PII listed every configured entity (`NAME`, `ADDRESS`, `PHONE` were measured) with `match` empty, `action` `NONE` and `detected` false, and `sensitiveInformationPolicyUnits` was 1.
- A request already blocked by a denied topic or a custom word was not evaluated for PII and not billed: only `topicPolicy` and `wordPolicy` were in the response, and `sensitiveInformationPolicyUnits` was 0.

Floci's own choices:

- A content filter is detected at the confidence its strength takes: `LOW` at `HIGH`, `MEDIUM` at `MEDIUM` or `HIGH`, `HIGH` at `LOW`, `MEDIUM` or `HIGH`, from the Bedrock user guide's description of the strengths. The classifier is asked for the confidence of each filter, with the Bedrock user guide's definition of the filter.
- `FULL` lists the filters in the order the guardrail configures them. AWS was measured listing four filters in another order (`VIOLENCE`, `HATE`, `INSULTS`, `PROMPT_ATTACK` for a guardrail configuring `HATE`, `INSULTS`, `VIOLENCE`, `PROMPT_ATTACK`), which the hash order Floci uses for enum values in validation errors does not give, so no rule is reproduced.
- Contextual grounding asks the classifier for a score from 0 to 1 of each filter, given the grounding sources, the queries and the guarded text. The threshold is compared with the score as answered, and the score is reported rounded to two decimals. A filter disabled (`enabled` false) is not asked. A filter not detected is listed under `FULL` only, like the other policies.
- A filter disabled for the `source` (`inputEnabled` or `outputEnabled` false) is not evaluated, like one at strength `NONE`. Its units were not recorded: Floci still bills them, like a disabled topic's.
- A filter with no `inputModalities` or `outputModalities` for the `source` is treated as including `TEXT`. This was not measured: the API reference makes the member optional. A filter whose modalities leave out `TEXT` is not asked of the classifier either.
- The check runs wherever the guardrail is evaluated. `ApplyGuardrail` runs it whenever the setting is on, whether or not `guardrails.enabled` is; Converse, ConverseStream and InvokeModel run it, on the input and on the answer, only with `guardrails.enabled=true`.
- A request already blocked by a denied topic or a custom word is not evaluated or billed for PII, as recorded above, and the PII the classifier found in it is dropped. Its regexes are still evaluated: the recording does not show whether that guardrail had one. The classifier is still asked when a custom word or regex blocks, since AWS was recorded reporting the topics of a request a custom word blocked.
- A PII type that needs context is asked of the classifier with the Bedrock user guide's definition of the type, and the answer lists the exact substrings of the texts for each type. A string that does not occur verbatim (same case and spacing, with that word boundary) in a guarded block, or is shorter than two characters, is dropped. At most 1,000 matches of one type are reported for a text block, though every match is masked or blocks, and a type's matches are held to the one-second budget of the regexes. Every occurrence of a kept string, in every block, that is not preceded or followed by a Latin, Greek or Cyrillic letter (accented ones included), a combining mark, an ASCII digit or an underscore is a match of that type (so `Li` is not found in `Like` or `Liège`, nor `30` in `$300`, while a name written in Chinese, Japanese or Korean is found next to other characters of those scripts): it is masked as `{TYPE}`, blocks or is left alone as the entity's action says, and is reported in `piiEntities` in text order, after the format-checked entities. A match that overlaps a regex's or another entity's is masked together with it by the earliest, as the format-checked ones are. An occurrence inside a longer match of the same type, such as `Doe` in `Jane Doe`, is not reported again. Under `FULL`, a type the classifier answered with no match is listed with an empty match; with no guarded text nothing is asked and nothing is listed.
- Which classifier-evaluated types apply to the `source`, and with which action, follows the rules recorded above (`action` `ANONYMIZE` alone is not evaluated on an `INPUT`, `action` `NONE` alone blocks it). With the checks off, these types are billed and never intervene, as before, unless a custom word already blocked the request, when no PII units are billed.
- One request per evaluation asks about every topic, content filter and PII type enabled for the `source` and every guarded text block. It is made even when a custom word or a regex already blocks, and not made when no policy applies or no text is guarded (grounding sources and queries are sent only to score contextual grounding). Each takes a command slot and runs under `cli.request-timeout-seconds`, so a guarded Converse costs up to two extra command runs and an `ApplyGuardrail` one.
- The request has fixed instructions, then each topic's name, definition and examples, each filter's type and definition, each grounding check's type and definition, and each PII type's type and definition, as JSON, then each text between lines carrying a token generated for that request, the grounding sources and queries marked as such after them, with `temperature` 0 and no tools. The command must answer one JSON object with one member for each policy asked, `{"topics":[{"name":"...","detected":true}],"contentFilters":[{"type":"HATE","confidence":"HIGH"}],"contextualGrounding":[{"type":"GROUNDING","score":0.5}],"pii":[{"type":"NAME","matches":["Jane Doe"]}]}`, one entry for every topic, filter, check and PII type asked and no other; a single surrounding `json` code fence is accepted.
- A refusal is never turned into a pass, and nothing is retried. A throttling or access denied error from the command keeps its status (`429` or `403`). Any other failure, a timeout, or an answer that is not what was asked (a `stopReason` other than `end_turn` or `stop_sequence`, not JSON, a missing, unknown or repeated entry, a repeated key in the JSON, a non-boolean `detected`, a `confidence` that is not one of the four, a `score` that is not a number from 0 to 1, `matches` that are not a list of strings) is `500 InternalServerException`, `The semantic guardrail check failed: ...`: for a failure of the command the message holds only Floci's text and the command's error code, never the command's own message.
- Usage units do not depend on the checks, but on the policies configured and the text length, with one exception: when a denied topic the classifier detects blocks the request, `sensitiveInformationPolicyUnits` is 0, as described above. `contextualGroundingPolicyUnits` follows the recorded rule above even with the checks off.

What to expect: a verdict approximates AWS's and can differ from it, and from one run to the next on the same text. The text being checked can try to steer the classifier: Floci tells the model that the text is data, which lowers the risk without removing it, so treat a verdict as a development aid, not a security control. IAM is not checked for the classifier's model id, as AWS asks no model permission to apply a guardrail: a caller needs only what the operation itself needs (`bedrock:ApplyGuardrail` for `ApplyGuardrail` under IAM enforcement), and the command runs the model for any request that reaches a guardrail with a policy a model reads: a topic policy, a content filter, contextual grounding on an output, or a PII type that needs context.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_BEDROCK_RUNTIME_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND` | `stub` | Global fallback backend: `stub`, `proxy` or `cli` |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_0__MODEL_PREFIX` | _(none)_ | Model ID prefix for route entry `0` (increment the index for more); see [Model-specific backend routing](#model-specific-backend-routing) |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_0__BACKEND` | _(none)_ | Backend for route entry `0`: `stub`, `proxy` or `cli` |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_URL` | _(none)_ | Base URL of the OpenAI-compatible backend, e.g. `http://localhost:11434/v1`. Required when `backend=proxy`. |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_API_KEY` | _(none)_ | Sent as `Authorization: Bearer {value}` when set |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_DEFAULT_MODEL` | _(none)_ | Fallback OpenAI-side model id when no mapping matches and passthrough is disabled |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_MODEL_MAPPING` | _(none)_ | Comma-separated `bedrockModelId=openaiModelId` pairs, e.g. `anthropic.claude-3-sonnet-20240229-v1:0=claude-3-sonnet` |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_PASSTHROUGH` | `false` | When true, forward the raw Bedrock model id as-is if no mapping matches |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_ERROR_BODY_TIMEOUT_MILLIS` | `1000` | How long to collect an upstream error body before returning the error without its details. Must be positive. |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_COMMAND` | _(none)_ | Executable to run when `backend=cli`: an absolute path, or a name on Floci's `PATH`. Run directly, not through a shell. Required when `backend=cli`. |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_ARGS` | _(none)_ | Comma-separated arguments passed to the command. Escape a comma inside an argument as `\,`, or wrap complex arguments in a script. |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_REQUEST_TIMEOUT_SECONDS` | `300` | How long one request may run, including any wait for a free slot, before Floci stops the command and returns `ModelTimeoutException`. Must be positive. |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_MAX_CONCURRENCY` | `4` | How many commands may run at once. Further requests wait in arrival order. Must be positive. |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_GUARDRAILS_ENABLED` | `false` | Apply a Converse or ConverseStream request's `guardrailConfig`, see [Guardrails on Converse and ConverseStream](#guardrails-on-converse-and-conversestream), and the guardrail headers of InvokeModel and InvokeModelWithResponseStream, see [Guardrails on InvokeModel](#guardrails-on-invokemodel). Off, they are ignored. |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_GUARDRAILS_SEMANTIC_CHECKS` | `none` | `none` or `cli`. With `cli`, a model run through the cli command reads the text for the policies no pattern can check, see [Semantic checks](#semantic-checks). Not `off`, which YAML reads as a boolean. |
| `FLOCI_SERVICES_BEDROCK_RUNTIME_GUARDRAILS_SEMANTIC_CHECKS_MODEL_ID` | _(none)_ | The model id sent to the command for those checks. Required when `semantic-checks=cli`, and not an ARN. Floci refuses to start with `semantic-checks=cli` unless `cli.command` is set and resolves, with any `backend`. |

## Model-specific backend routing

By default, `floci.services.bedrock-runtime.backend` applies one backend (`stub`, `proxy`, or `cli`) to every Bedrock model ID. To use different backends for different models in the same Floci instance, for example by routing Claude models to `cli` and Llama and GPT-OSS models to `proxy`, configure an optional ordered list under `floci.services.bedrock-runtime.backend-routes`:

```yaml
floci:
  services:
    bedrock-runtime:
      backend: stub
      cli:
        command: /usr/local/bin/bedrock-cli
      proxy:
        url: http://localhost:8000/v1
        passthrough: true

      backend-routes:
        - model-prefix: anthropic.claude-
          backend: cli

        - model-prefix: meta.llama
          backend: proxy

        - model-prefix: openai.gpt-oss
          backend: proxy
```

Install your CLI executable at the configured path and replace the proxy URL with your OpenAI-compatible endpoint. The proxy uses the incoming model ID when no mapping matches.

With that configuration, `anthropic.claude-sonnet-4-5` and `anthropic.claude-opus-4-5` route to `cli`, `meta.llama3-3-70b-instruct-v1:0` and `openai.gpt-oss-120b-1:0` route to `proxy`, and any unmatched model falls back to `stub`.

### Matching, ordering, and fallback

- **Literal prefix matching:** Floci checks the incoming Bedrock `modelId` directly with `modelId.startsWith(modelPrefix)`, with no regular expressions or normalization or rewriting of the `modelId`. Plain model IDs (`anthropic.claude-sonnet-4-5`), inference-profile and cross-region inference-profile IDs (`us.anthropic.claude-sonnet-4-5`), and full Bedrock ARNs (`arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-sonnet-4-5`) are matched as-is and passed unchanged to the selected backend.
- **Ordered first-match semantics:** Routes are evaluated in their configured order, and the first route whose `model-prefix` matches wins. If you configure overlapping prefixes such as `anthropic.` before `anthropic.claude-`, the `anthropic.` route always wins for `anthropic.claude-*`.
- **Global fallback:** If no route matches, Floci falls back to `floci.services.bedrock-runtime.backend`. For example, to use `cli` as the default for unmatched models while overriding Llama models to `proxy`:

```yaml
floci:
  services:
    bedrock-runtime:
      backend: cli
      cli:
        command: /usr/local/bin/bedrock-cli
      proxy:
        url: http://localhost:8000/v1
        passthrough: true

      backend-routes:
        - model-prefix: meta.llama
          backend: proxy
```

- **Applied across all inference operations:** Model-specific routing applies consistently to `Converse`, `ConverseStream`, `InvokeModel`, and `InvokeModelWithResponseStream`, using one resolved backend for the entire request or stream. `CountTokens` remains backend-independent. Guardrails on `Converse`, `ConverseStream`, `InvokeModel`, and `InvokeModelWithResponseStream` continue to follow the selected backend (`InvokeModel` and `InvokeModelWithResponseStream` guardrail translation still applies only when the selected backend is `cli`).
- **Backend operation limitations:** Selecting a backend for a model does not add operations that backend does not support. Routing a model to `proxy` still returns `400 ValidationException` for `InvokeModel` and `501 UnsupportedOperationException` for `InvokeModelWithResponseStream`; routing a model to `stub` still returns `501 UnsupportedOperationException` for `InvokeModelWithResponseStream`.
- **Startup validation:** Every configured route must specify a non-blank `model-prefix` and a `backend` of `stub`, `proxy`, or `cli` (case-insensitive). Invalid routes fail startup with an `IllegalStateException` rather than silently falling back to `stub`. If any route targets `cli`, Floci validates `floci.services.bedrock-runtime.cli.command` at startup even when the global `backend` is `stub` or `proxy`.
- **Environment variables and properties:** Because SmallRye Config binds indexed configuration lists with double underscores after the index, routes can also be set via environment variables (or indexed properties `floci.services.bedrock-runtime.backend-routes[0].model-prefix`):

```bash
export FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND=stub
export FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_COMMAND=/usr/local/bin/bedrock-cli
export FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_URL=http://localhost:8000/v1
export FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_PASSTHROUGH=true
export FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_0__MODEL_PREFIX=anthropic.claude-
export FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_0__BACKEND=cli
export FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_1__MODEL_PREFIX=meta.llama
export FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_1__BACKEND=proxy
```

Set the CLI command to an installed executable and the proxy URL to your OpenAI-compatible endpoint.

- **Backward compatibility:** `backend-routes` is completely optional. Omitting it or setting an empty list (`[]`) preserves the existing global `backend` behavior unchanged.

## Guardrails on Converse and ConverseStream

With `FLOCI_SERVICES_BEDROCK_RUNTIME_GUARDRAILS_ENABLED=true`, a Converse or ConverseStream request with a `guardrailConfig` is checked against its guardrail, before and after the model runs, with any backend. Off, the default, `guardrailConfig` is ignored.

- A guardrail or version that does not exist is refused with `400 ValidationException`, `The guardrail identifier or version provided in the request does not exist.`, before the model runs.
- The input is checked first. Once a message holds a `guardContent` text block, only those blocks are checked; otherwise the text of every message is. Tool results are not checked. The system prompt is checked only through its own `guardContent` blocks.
- When the guardrail blocks the input, the model is not called. The answer is the guardrail's `blockedInputMessaging`, `stopReason` is `guardrail_intervened`, and the usage is zero.
- When it masks the input, the model reads the masked text.
- The model reads the request without `guardrailConfig`, and each `guardContent` text block as a plain text block, as on AWS, where the guardrail is applied around the model.
- The model's text is checked next. When the guardrail blocks it, the whole answer, tool calls included, is replaced by `blockedOutputsMessaging`. When it masks it, each text block holds its masked text and the rest of the answer is the model's. Either way `stopReason` is `guardrail_intervened`.
- With `trace` `enabled` or `enabled_full`, `trace.guardrail` holds `inputAssessment` and `outputAssessments` keyed by guardrail id.
- ConverseStream holds the backend's events until the answer is checked. The trace is on the `metadata` event. A stream that fails sends only its exception, named as the `cli` backend names its errors once a stream has started (see [Protocol](#protocol-version-1)), and `internalServerException` for any other code. An exception frame the backend wrote itself is forwarded as written.

Recorded against AWS: a blocked input never reaches the model and is answered with `blockedInputMessaging` and zero usage; a blocked answer is `blockedOutputsMessaging` with the model's usage and its text in `trace.guardrail.modelOutput`; `stopReason` `guardrail_intervened` on both operations; `inputAssessment` in the trace; and the refusal of a missing or deleted guardrail. As the [Bedrock user guide](https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-use-converse-api.html) describes: `guardContent` blocks narrowing the check, the system prompt checked only through its own `guardContent`, tool results not checked, and a masked answer reporting `guardrail_intervened`. Not recorded, so Floci's own choices:

- A `guardrailConfig` without a string `guardrailIdentifier` or `guardrailVersion` is refused like a missing version; a misshapen identifier or version is refused as ApplyGuardrail refuses it.
- A `guardContent` block without a string `text.text` is not a guarded block: the text of every message is checked.
- The narrowing to `guardContent` applies to every policy; the user guide notes some policies, such as word filters, may still read other content.
- A masked answer keeps its tool calls; a blocked answer drops them. A masked input keeps the model's `stopReason`.
- `latencyMs` of a blocked input is 0, and `actionReason` in the trace.
- `async` `streamProcessingMode` is answered like `sync`. A blocked stream answer is one text block at index 0; a masked one sends each text block's masked text as one delta, and its other events unchanged.
- The input's `guardContent` blocks qualified `grounding_source` or `query` go with the output check, with those qualifiers only, also when they are qualified `guard_content` too. A guardrail with contextual grounding filters and no `grounding_source` block, or no `query` block, is refused before the model runs, with ApplyGuardrail's message. With the [semantic checks](#semantic-checks) on, the answer is scored for contextual grounding.

With the [semantic checks](#semantic-checks) on, denied topics, content filters and the PII types that need context are evaluated on the input and on the answer too, and contextual grounding on the answer. A ConverseStream answer is held until the classifier has read it, so a classifier failure after the stream opened is an exception frame with none of the answer sent, named as for any stream that fails.

The account's enforced guardrails are not applied, on any operation.

With IAM enforcement on, a request naming a guardrail also needs `bedrock:ApplyGuardrail` and `bedrock:GetGuardrail` on it, as the user guide's [inference prerequisites](https://docs.aws.amazon.com/bedrock/latest/userguide/inference-prereq.html) say, whether or not the guardrail is applied, see [IAM](iam.md#amazon-bedrock-guardrails-applied-during-inference).

## Guardrails on InvokeModel

With `FLOCI_SERVICES_BEDROCK_RUNTIME_GUARDRAILS_ENABLED=true` and the `cli` backend, an InvokeModel or InvokeModelWithResponseStream request with an `X-Amzn-Bedrock-GuardrailIdentifier` header (the SDKs' `guardrailIdentifier`, with `guardrailVersion` and `trace`) is checked against that guardrail before and after the model runs, by the same checks as [Converse](#guardrails-on-converse-and-conversestream). An empty identifier names no guardrail. The `stub` and `proxy` backends ignore the headers: `proxy` refuses InvokeModel, and `stub` answers a fixed body. Off, the default, the headers are ignored and the body reaches the model unchanged.

- Refusals come before the model runs or a stream opens, each a `400 ValidationException`, in this order: an identifier not shaped like a guardrail id or an ARN of the request's Region, with or without a version, `The provided guardrail identifier is invalid.`; no version, `Guardrail was enabled but input is in incorrect format.`; a `tagSuffix` that does not match `^[a-zA-Z0-9][a-zA-Z0-9-_]{0,18}[a-zA-Z0-9]$`, `tagSuffix is invalid. It must match the pattern ^[a-zA-Z0-9][a-zA-Z0-9-_]{0,18}[a-zA-Z0-9]$`; nested or unclosed tags of that suffix, `The provided request contains invalid guardrail input tags.`; a guardrail, ARN or version that does not exist, `DRAFT` of an unknown guardrail included, `The guardrail identifier or version provided in the request does not exist.`
- The body field `amazon-bedrock-guardrailConfig` is optional, and the model reads the body without it.
- Without a `tagSuffix` (no field, or `{}`), the whole prompt is checked and tags are ordinary text. With one, only the text inside `<amazon-bedrock-guardrails-guardContent_{suffix}>` tags of that suffix is checked on input, several tagged parts together, and the model reads that text without its tags. Text outside the tags is not checked on input, but the answer still is. Tags of another suffix stay in the prompt, unchecked, and do not make the whole prompt checked.
- The response carries `amazon-bedrock-guardrailAction`, `INTERVENED` when the guardrail blocked or masked anything, otherwise `NONE`. With `trace` `ENABLED` or `ENABLED_FULL`, `amazon-bedrock-trace.guardrail` holds `input` keyed by guardrail id, `outputs` with one entry per output assessment, `actionReason`, and `modelOutput` when the answer was blocked. `DISABLED`, or no header, returns no trace; another value is refused before the guardrail runs, see [Supported Operations](#supported-operations).
- A blocked input never reaches the model: the answer is `blockedInputMessaging`, with zero usage and an id of `bedrock-guardrails-` and eight hexadecimal digits. A blocked answer is `blockedOutputsMessaging`, with zero usage and such an id. A masked input reaches the model masked; a masked answer is masked in place.
- With the [semantic checks](#semantic-checks) on, the prompt and the answer are also read for denied topics, content filters and the PII types that need context, on both operations.
- InvokeModelWithResponseStream holds the answer until it is checked. The action and trace go on the last chunk (`message_stop` for Anthropic), next to `amazon-bedrock-invocationMetrics`. A blocked input is a short stream of the blocked message whose `message_start` has the guardrail's id and zero usage, and whose last chunk has no `amazon-bedrock-invocationMetrics`. After the stream starts, a failure is sent only as its exception, and a timeout stays `modelTimeoutException`.

Measured on AWS with an Anthropic Messages body: the misshapen-identifier and missing-version refusals (from the AWS evaluation suite); the missing-guardrail refusal for an unknown id, ARN, `DRAFT` or version, with or without the body field, and on a stream before it opens; the `tagSuffix` refusal (a 21-character suffix) and acceptance of `a-b`; the nested and unclosed tag refusals; the body field being optional, absent or `{}`, with the whole prompt checked, and reaching the model unchanged when no header is sent; tags not counting without a `tagSuffix` (no field, or `{}`), and with `{}` not removed either; with one, only matching tags checked, together when there are two, and removed before the model; text outside the tags not checked on input while the answer is; tags of another suffix neither checked nor removed, with nothing checked; `amazon-bedrock-guardrailAction`, and the trace's `input` keyed by guardrail id, `outputs`, `actionReason`, and `modelOutput` when the answer was blocked; zero usage and a `bedrock-guardrails-` id when the guardrail blocks; and on a stream, the action and trace on `message_stop`, with `amazon-bedrock-invocationMetrics` there on an answered stream and not on a blocked input's. Not measured, so Floci's own choices:

- Anthropic Messages and OpenAI Chat Completions bodies are checked through their Converse translation, so the system prompt is checked only inside tags and tool results are not checked, as on Converse. OpenAI bodies get the same response fields and ids.
- With a `tagSuffix` and no tag of any suffix in the prompt, the whole prompt is checked. A closing tag with no opening tag is left as text. A `tagSuffix` that is not a string is refused with the `tagSuffix` message.
- The refusals of the body come before the guardrail is looked up. A version that is not a number, `DRAFT` or `ENFORCED` is refused as ApplyGuardrail refuses it.
- `actionReason` joins the reason of each check, once each, on separate lines. `modelOutput` holds the model's response body as JSON text; in a stream, the answer's text.
- A guardrail's answer has stop reason `end_turn` (`stop` for OpenAI) and drops the model's tool calls. A masked answer keeps the model's stop reason, tool calls and usage. A blocked streamed answer keeps the model's id and usage.
- `streamProcessingMode` `ASYNCHRONOUS` is answered like synchronous.

## Proxy Backend

Model resolution order for an incoming `modelId`: explicit `model-mapping` entry, then (if `passthrough=true`) the raw `modelId` as-is, then `default-model`, else a `400 ValidationException`.

```bash
# Ollama (local, no API key needed)
export FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND=proxy
export FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_URL=http://localhost:11434/v1
export FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_DEFAULT_MODEL=llama3.2
```

Useful for integration testing: applications that call Bedrock directly don't need to stand up their own stub/mock of Bedrock — point the existing SDK client at Floci and get real responses from whatever OpenAI-compatible backend is already available, with the stubbing concern handled by Floci instead of the application under test.

### Upstream failures and caller cancellation

When a caller disconnects during `Converse` or `ConverseStream`, the proxy cancels
pending upstream requests and closes streaming response bodies, including streams
that stall between tokens. The model server controls how it reacts to that signal.

Operational HTTP-error warnings retain the upstream status code and omit the
backend response body. A connected caller receives `ModelErrorException` with a
bounded backend error description. Error-body reads, for both `Converse` and
`ConverseStream`, are limited to 8 KiB with a one-second collection deadline
(`FLOCI_SERVICES_BEDROCK_RUNTIME_PROXY_ERROR_BODY_TIMEOUT_MILLIS`). If the body
stalls, the proxy closes it and returns the known model error without body details.

## CLI Backend

The `cli` backend answers `Converse`, `ConverseStream`, `InvokeModel` and `InvokeModelWithResponseStream` by running a command you choose, once per request, and reading its answer from standard output. The command can be anything that speaks the protocol below: a script around a local model, or an adapter around a command-line assistant you are already signed in to. Floci has no code for any particular tool.

Use it for local development, with Floci running on your own machine as a native binary, a JAR, or in dev mode. The command always runs where Floci runs: when Floci runs in a container (Docker, floci-cli, Testcontainers, Helm), the command runs inside that container, so you need an image with the command and the CLI it calls installed and signed in. The official image has neither, so Floci fails at startup there with a note that the command must be installed in the container.

Anyone who can reach Floci's port can send requests that run on your sign-in. When Floci runs in a container, publish its port on loopback only: `floci start --bind 127.0.0.1`, or `-p 127.0.0.1:4566:4566` with `docker run`. With Testcontainers for Java, `FlociContainer` sets the backend to `stub` unless you select it, so a custom image also needs `.withBedrockRuntimeConfig(c -> c.backend("cli"))`.

!!! warning "CI and shared runners"
    Use the `proxy` backend with an API key in CI and on shared runners. A command that relies on a personal subscription sign-in is meant for your own machine only; each provider's terms apply.

```bash
export FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND=cli
export FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_COMMAND=/usr/local/bin/my-bedrock-command
```

With `FLOCI_SERVICES_BEDROCK_RUNTIME_GUARDRAILS_SEMANTIC_CHECKS=cli`, the command also answers the Converse requests Floci sends to classify text for a guardrail, see [Semantic checks](#semantic-checks), whatever `backend` is set to. Each takes one of the `FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_MAX_CONCURRENCY` slots, which a stream gives back when its command ends.

Raise your SDK's read timeout above `FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_REQUEST_TIMEOUT_SECONDS`. boto3 waits 60 seconds by default and then retries, which starts the command again.

### What Floci passes to the command

- **Arguments:** `FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_ARGS`, nothing else.
- **Environment:** only `PATH`, `HOME`, `USER`, `LOGNAME`, `LANG`, `LC_*`, `TMPDIR` and `TZ` (on Windows: `PATH`, `SYSTEMROOT`, `USERPROFILE`, `APPDATA`, `LOCALAPPDATA`, `TEMP`, `TMP`, `PATHEXT`, `COMSPEC`, `USERNAME`, `LANG`, `TZ`). Floci's own `AWS_*` and `FLOCI_*` variables are not passed. Set anything else the command needs in a wrapper script.
- **Working directory:** a new private temporary directory per request, deleted afterwards.
- **Credentials:** none. Floci never reads, stores or forwards the command's own sign-in or credential files.

Every request starts its own process. At most `FLOCI_SERVICES_BEDROCK_RUNTIME_CLI_MAX_CONCURRENCY` commands run at once (default 4); further requests wait in arrival order. The wait counts toward the request timeout: a request still waiting when it expires gets `ModelTimeoutException` (408), and one whose caller disconnects leaves the queue without starting a command. A slot frees up only once its command has exited, including the two seconds Floci gives a stopped command.

### Protocol (version 1)

**Request.** Floci writes one JSON object to the command's standard input and closes it:

```json
{
  "protocolVersion": 1,
  "operation": "ConverseStream",
  "requestId": "6f1c2a9e-...",
  "modelId": "us.anthropic.claude-sonnet-4-6",
  "request": { "messages": [ ... ], "system": [ ... ], "inferenceConfig": { ... }, "toolConfig": { ... } }
}
```

`operation` is `Converse` or `ConverseStream`. `modelId` is the id from the URL, unchanged. `request` is the caller's Converse body, unchanged unless Floci applies a guardrail, see [Guardrails on Converse and ConverseStream](#guardrails-on-converse-and-conversestream); for `InvokeModel` and `InvokeModelWithResponseStream`, it is the Converse body Floci translated the caller's body into, and `operation` is `Converse` and `ConverseStream` respectively.

When `modelId` is an application inference profile ARN, the request also carries `profileModelIds`: the id of each foundation model in the profile's `models`, in the same order, so the command can tell which model the profile stands for. A profile copied from a cross-Region system profile lists one model per Region, so the same id can appear more than once:

```json
{
  "protocolVersion": 1,
  "operation": "Converse",
  "requestId": "6f1c2a9e-...",
  "modelId": "arn:aws:bedrock:us-east-1:000000000000:application-inference-profile/a1b2c3d4e5f6",
  "profileModelIds": ["anthropic.claude-sonnet-4-6"],
  "request": { "messages": [ ... ] }
}
```

Floci looks the profile up in its own Bedrock control plane (`CreateInferenceProfile`), in the request's Region and account, for all four operations. This is the same scope IAM enforcement expands the profile in, so when enforcement is enabled the command only receives models the caller's policies were evaluated against. On a request that reaches the backend, a profile Floci does not hold there, whether unknown or with an ARN of another Region or account, returns `400 ValidationException` with the message `The provided model identifier is invalid.` before the command starts, as Bedrock does. With IAM enforcement enabled, a request the caller is not allowed to make is denied before it reaches the backend. For any other model ID, including a system inference profile ID such as `us.anthropic.claude-sonnet-4-6` or its ARN, the field is left out, not sent empty or as `null`: the ID already names the model. A command that does not know the field can ignore it.

**Response.** The command prints JSON Lines to standard output. Each line is an object whose only key is a [ConverseStream event](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_ConverseStreamOutput.html) name, with that event's body as the value:

```text
{"messageStart":{"role":"assistant"}}
{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"text":"Hel"}}}
{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"text":"lo"}}}
{"contentBlockStop":{"contentBlockIndex":0}}
{"messageStop":{"stopReason":"end_turn"}}
{"metadata":{"usage":{"inputTokens":12,"outputTokens":2,"totalTokens":14}}}
```

The command prints the same events for both operations. For `ConverseStream`, Floci forwards each event as soon as the line arrives; for `Converse`, it joins them into one response.

- Text and reasoning blocks start directly with `contentBlockDelta`, as in Bedrock.
- A tool-use block starts with `contentBlockStart` carrying `start.toolUse.toolUseId` and `name`, followed by `delta.toolUse.input` fragments of a JSON string. For `Converse`, the joined input must be a JSON object.
- Reasoning uses `delta.reasoningContent` with `text`, `signature` or `redactedContent` (base64). For `Converse`, Floci joins the fragments of each field.
- A missing `contentBlockIndex` means block 0.
- No content event may follow `messageStop`; Floci treats one as a protocol error.
- Other fields of `messageStop` and `metadata` are passed on: `messageStop.additionalModelResponseFields` and the `trace`, `performanceConfig` and `serviceTier` of `metadata`. `Converse` returns them at the top level of the response. `additionalModelResponseFields` is filtered by the request's `additionalModelResponseFieldPaths`, see [Supported Operations](#supported-operations); a command reports a matched stop sequence as `{"stop_sequence": "..."}` there.
- `messageStop.stopReason` must be one of `end_turn`, `tool_use`, `max_tokens`, `stop_sequence`, `content_filtered`, `guardrail_intervened`, `malformed_model_output`, `malformed_tool_use` or `model_context_window_exceeded`.

Floci fills in what a minimal command leaves out, so a single line such as `{"contentBlockDelta":{"delta":{"text":"hi"}}}` is a complete answer:

- `messageStart`, if missing.
- `contentBlockStop` for every block still open when the message stops.
- `messageStop`, when the command exits with code 0 without one: `tool_use` if the answer has a tool-use block, otherwise `end_turn`.
- `metadata` with zero usage, if missing, and `usage` with zero counters where the command left them out. Floci always measures `metrics.latencyMs` itself.

The response is complete after `metadata` follows `messageStop`, or when standard output closes. Floci then gives the command two seconds to exit before stopping it and its child processes. If standard output closes before `metadata` and the command exits with a non-zero code, the request fails even after `messageStop`.

**Errors.** To fail a request, print an `error` line:

```json
{"error":{"kind":"throttling","message":"Usage limit reached"}}
```

| `kind` | Before the first content event | After it (stream exception) |
|---|---|---|
| `validation` | 400 `ValidationException` | `validationException` |
| `accessDenied` | 403 `AccessDeniedException` | `modelStreamErrorException` |
| `throttling` | 429 `ThrottlingException` | `throttlingException` |
| `timeout` | 408 `ModelTimeoutException` | `modelStreamErrorException`; `modelTimeoutException` for `InvokeModelWithResponseStream` |
| `unavailable` | 503 `ServiceUnavailableException` | `serviceUnavailableException` |
| `modelError` | 424 `ModelErrorException` | `modelStreamErrorException` |
| `internal` | 500 `InternalServerException` | `internalServerException` |

A `throttling` error may also give `retryAfterSeconds`, the number of seconds the caller should wait before retrying. It is optional: leave it out when the command does not know.

```json
{"error":{"kind":"throttling","message":"Usage limit reached","retryAfterSeconds":30}}
```

When the error becomes an HTTP error, Floci sends the value in two headers, because AWS SDKs differ in which one they read:

| Header | Value | Read by |
|---|---|---|
| `Retry-After` | seconds (`30`) | the AWS SDK for JavaScript v3; the standard HTTP header for a 429 (RFC 6585) |
| `x-amz-retry-after` | milliseconds (`30000`) | botocore (boto3) and the other AWS SDKs that follow the current [retry behavior](https://docs.aws.amazon.com/sdkref/latest/guide/feature-retry-behavior.html) |

A browser page on another origin can read these headers only if Floci exposes them: add `Retry-After,x-amz-retry-after` to `FLOCI_SECURITY_EXTRA_CORS_EXPOSE_HEADERS`, alongside any names already listed there (see [Environment Variables](../configuration/environment-variables.md)). Like every CORS header, it takes effect only for an origin in `FLOCI_SECURITY_EXTRA_CORS_ALLOWED_ORIGINS`.

How long a caller actually waits depends on its retry strategy. SDKs that implement the current AWS [retry behavior](https://docs.aws.amazon.com/sdkref/latest/guide/feature-retry-behavior.html) treat `x-amz-retry-after` as a hint: they wait at least their own computed backoff and at most that backoff plus 5 seconds. Older clients and custom retry strategies may ignore the hint or wait the full delay.

The value must be an integer from 0 to 2147483647; any other value on a `throttling` error is a protocol error (424 `ModelErrorException`), and JSON `null` counts as leaving it out. Floci ignores the field entirely on every other `kind`, so a malformed value there does not change the error. Once a `ConverseStream` response has started, the error becomes a `throttlingException` stream event and no header can be sent.

`ConverseStream` returns HTTP 200 only once the first content event arrives, so an error printed before it reaches the caller as a regular HTTP error that SDK retries understand. An unknown `kind`, a line that is not a known event, or a non-zero exit all become `ModelErrorException` (424). When the command exits early, the last 8 KiB of its standard error come back in a separate `stderr` field of the error body or the stream exception, not in the message. Floci does not log the command's standard error. When the context is too long, use `validation` with a message containing `Input is too long for requested model.`, which SDKs such as Strands look for.

When the request times out, Floci returns `ModelTimeoutException` (408), or a `modelStreamErrorException` once a `ConverseStream` response has started and a `modelTimeoutException` once an `InvokeModelWithResponseStream` response has. On a timeout or a caller disconnect, Floci stops the command and the child processes it has seen (SIGTERM, then SIGKILL after two seconds). A command that starts its own children should still stop them when it receives SIGTERM. Windows has no SIGTERM: there, Floci ends the command and its children right away, without the two-second grace period.

### InvokeModel with the cli backend

Floci translates an `InvokeModel` body into a Converse request, runs the command with `operation` set to `Converse`, and translates the answer back. `InvokeModelWithResponseStream` takes the same bodies and runs the command with `operation` set to `ConverseStream`, see [Streaming](#streaming-with-invokemodelwithresponsestream). The command needs nothing beyond the protocol above, and the concurrency limit, timeout, disconnect handling and error mapping are the same as for `Converse` and `ConverseStream`.

The model ID decides the body format, as on Bedrock. Floci looks for the provider in the last part of the ID (after the last `/` of an ARN), with or without a cross-Region prefix such as `us.` or `global.`:

| Model ID | Body | Response |
|---|---|---|
| `anthropic.*`, `us.anthropic.*`, ... | [Anthropic Claude Messages](https://docs.aws.amazon.com/bedrock/latest/userguide/model-parameters-anthropic-claude-messages-request-response.html) | Messages response: `id`, `type`, `role`, `model`, `content`, `stop_reason`, `stop_sequence`, `usage` |
| `openai.*`, `us.openai.*`, ... | [OpenAI Chat Completions](https://docs.aws.amazon.com/bedrock/latest/userguide/model-parameters-openai.html) | Chat completion: `id`, `object`, `created`, `model`, `choices`, `usage` |
| An application inference profile ARN | The format of the model the profile copies from | That format's response |

Floci looks an application inference profile up in its own Bedrock control plane (`CreateInferenceProfile`), in the request's Region and account. On a request that reaches the backend, a profile Floci does not hold there, whether unknown or with an ARN of another Region or account, returns `400 ValidationException` with the message `The provided model identifier is invalid.` before the command starts, as Bedrock does, for both operations. The command still receives the profile ARN as `modelId`, and the ids of the profile's models in `profileModelIds` (see [Protocol](#protocol-version-1)). Any other model, including a local alias, returns `400 ValidationException`.

Anthropic Claude Messages bodies:

- `anthropic_version` must be `bedrock-2023-05-31`, and a positive integer `max_tokens` is required.
- `messages` take a string or `text`, `image` (base64 JPEG, PNG, GIF or WebP), `tool_use`, `tool_result`, `thinking` and `redacted_thinking` blocks. Image data must be valid base64. A message's content (string or array), a `tool_result`, and the `text` of any text block, including those in `system`, must not be empty; whitespace-only text is passed on. `system` is a string or an array of `text` blocks.
- `max_tokens`, `temperature` (0 to 1), `top_p` (0 to 1) and `stop_sequences` go to `inferenceConfig`. `top_k` must be an integer from 0 to 500. Custom `tools` and `tool_choice` (`auto`, `any`, `tool`) go to `toolConfig`.
- Every other field except `anthropic_version`, such as `top_k`, `thinking` or `anthropic_beta`, goes unchanged to `additionalModelRequestFields`, where Converse takes Claude's model-specific parameters.
- The response maps Converse stop reasons to `stop_reason` unchanged, except `content_filtered` and `guardrail_intervened`, which become `refusal`, and `malformed_model_output` and `malformed_tool_use`, which become `end_turn`. `stop_sequence` is the `stop_sequence` of `messageStop.additionalModelResponseFields`, or `null`.

OpenAI Chat Completions bodies:

- `system` and `developer` messages go to `system`. `user`, `assistant` (with `tool_calls`) and `tool` messages become Converse messages; consecutive messages with the same Converse role, such as several tool results, are joined into one. Each message is checked before joining: a `user` or `tool` message needs content, and an `assistant` message needs text or `tool_calls`. `tool_calls[].function.arguments` must be a string holding exactly one JSON object.
- Content is a string or an array of `text` parts: OpenAI models on Bedrock take text input only.
- `max_completion_tokens` (or `max_tokens`), `temperature` (0 to 2), `top_p` (0 to 1) and `stop` go to `inferenceConfig`. Function `tools` and `tool_choice` (`auto`, `required`, or a function) go to `toolConfig`.
- `model`, when present, must match the model ID in the path; `stream` must match the operation (`false` for `InvokeModel`, `true` for `InvokeModelWithResponseStream`) or be omitted, and `n` must be 1. `stream_options` only shapes the stream and does not reach the command. Every other field, such as `reasoning_effort`, goes unchanged to `additionalModelRequestFields`.
- The response has one choice. Reasoning text comes first in `content`, inside `<reasoning>` tags, as Bedrock returns it. `finish_reason` is `tool_calls` for `tool_use`, `length` for `max_tokens` and `model_context_window_exceeded`, `content_filter` for `content_filtered` and `guardrail_intervened`, and `stop` otherwise.

These return `400 ValidationException` before the command starts, for both operations: a body that is not exactly one JSON object (anything after the object counts), a model of another family, a missing or malformed field, a sampling parameter out of its range, empty content, document or audio input, server tools such as `bash_20241022`, `tool_choice` `none`, and `tool_choice` without at least one tool. An empty `tools` array without `tool_choice` is accepted and sends no tool configuration, since Converse needs at least one tool.

The response carries the headers `X-Amzn-Bedrock-Input-Token-Count`, `X-Amzn-Bedrock-Output-Token-Count`, `X-Amzn-Bedrock-Cache-Read-Input-Token-Count` and `X-Amzn-Bedrock-Cache-Write-Input-Token-Count`, from the command's `metadata` usage (`inputTokens`, `outputTokens`, `cacheReadInputTokens`, `cacheWriteInputTokens`; 0 when it reports none), and `X-Amzn-Bedrock-Invocation-Latency`, the latency Floci measured in milliseconds. The token counts and latency are the values the stream's `amazon-bedrock-invocationMetrics` reports. The `stub` backend sets them from its synthetic usage (10 input and 12 output tokens, no cache tokens, 1 ms), the values its Converse answer reports, for every model id. The `proxy` backend does not set them.

A browser page on another origin can read these headers only if Floci exposes them: add `X-Amzn-Bedrock-Input-Token-Count,X-Amzn-Bedrock-Output-Token-Count,X-Amzn-Bedrock-Cache-Read-Input-Token-Count,X-Amzn-Bedrock-Cache-Write-Input-Token-Count,X-Amzn-Bedrock-Invocation-Latency` to `FLOCI_SECURITY_EXTRA_CORS_EXPOSE_HEADERS`, alongside any names already listed there (see [Environment Variables](../configuration/environment-variables.md)). Like every CORS header, it takes effect only for an origin in `FLOCI_SECURITY_EXTRA_CORS_ALLOWED_ORIGINS`.

#### Streaming with InvokeModelWithResponseStream

The response is an `application/vnd.amazon.eventstream` body with the header `X-Amzn-Bedrock-Content-Type: application/json`. Each event is a `chunk` whose `bytes` is the base64 of one JSON stream event of the model's own format, written as soon as the command prints the matching line:

- **Anthropic Claude Messages:** `message_start`, then for each block `content_block_start`, `content_block_delta` and `content_block_stop`, then `message_delta` and `message_stop`. Text blocks use `text_delta`, tool-use blocks `input_json_delta`, and reasoning blocks `thinking_delta`, with the joined signature in one `signature_delta` just before the block's `content_block_stop`. Redacted reasoning arrives whole as a `redacted_thinking` block. Blocks are numbered from 0 in the order they start. `message_start` reports zero usage, since the command reports usage only at the end; `message_delta` carries `stop_reason`, `stop_sequence` and `usage`, mapped as for `InvokeModel`.
- **OpenAI Chat Completions:** `chat.completion.chunk` objects with one choice. The first delta is `{"role": "assistant", "content": ""}`; text goes in `content`, reasoning text in `content` inside `<reasoning>` tags, and tool calls in `tool_calls`, with the `id` and `function.name` in the first chunk of each call and `function.arguments` fragments after it. The last chunk has an empty delta and the `finish_reason`, mapped as for `InvokeModel`. With `stream_options.include_usage`, one more chunk follows with no choices and the `usage`. No `[DONE]` is sent.

The last event, `message_stop` or the last chunk, also carries `amazon-bedrock-invocationMetrics` with `inputTokenCount`, `outputTokenCount`, `invocationLatency` and `firstByteLatency` in milliseconds.

As with `ConverseStream`, an error before the command's first content event is a regular HTTP error, and one after it is the stream exception from the table above, sent in place of a `chunk`. The one difference is a timeout after the first content event: this operation's `ResponseStream` has its own `modelTimeoutException` member, so Floci's request deadline and a `timeout` error from the command are sent as `modelTimeoutException`, where `ConverseStream` sends `modelStreamErrorException`.

### Matching Bedrock's answers

Floci does not act on `inferenceConfig` or `additionalModelRequestFields` itself. A Converse request's fields reach the command unchanged, and an InvokeModel body's fields reach it translated as described above. How close an answer comes to Bedrock's depends on the command. On Bedrock, measured with Claude models:

| Request field | Bedrock's answer | What the command prints to match it |
|---|---|---|
| `inferenceConfig.maxTokens` | Stops after that many output tokens, with `stopReason` `max_tokens` and `outputTokens` equal to the limit. | `messageStop` with `max_tokens` once the limit is reached, and the usage. |
| `inferenceConfig.stopSequences` | Ends the answer just before the earliest match, without the sequence, with `stopReason` `stop_sequence`. Of two sequences that match at the same position, the longer counts. InvokeModel reports the sequence in `stop_sequence`. Converse reports it in `additionalModelResponseFields.stop_sequence` when `additionalModelResponseFieldPaths` asks for `/stop_sequence`; ConverseStream never reports it. | The text up to the match, then `messageStop` with `stop_sequence` and the sequence in `additionalModelResponseFields.stop_sequence`. |
| `inferenceConfig.temperature`, `inferenceConfig.topP`, `additionalModelRequestFields.top_k` | Sampling parameters of the model. | Floci cannot tell whether the command applied them. |

Carrying the matched sequence in `additionalModelResponseFields.stop_sequence` is Floci's convention, since the command cannot tell Converse from InvokeModel. It becomes `stop_sequence` in an Anthropic Claude Messages response (`message_delta` when streaming). Converse returns it only when its `additionalModelResponseFieldPaths` asks for `/stop_sequence`; ConverseStream never does, see [Supported Operations](#supported-operations).

Measured with Claude models, Bedrock refuses some values before the model runs, such as a `maxTokens` above the model's limit or a blank stop sequence. A command that checks them answers with a `validation` error carrying Bedrock's message (see [Protocol](#protocol-version-1)).

Floci passes the command's `usage` on, filling in only the counters it leaves out, into Converse's `usage`, the `usage` of an InvokeModel response, and InvokeModel's token-count headers and `amazon-bedrock-invocationMetrics`. A command that sends its model more than the caller's request, such as its own instructions, reports more `inputTokens` than Bedrock would for the same request.

### Example: a minimal command

```python
#!/usr/bin/env python3
import json
import sys

call = json.load(sys.stdin)
text = "Hello from " + call["modelId"]
print(json.dumps({"contentBlockDelta": {"delta": {"text": text}}}))
```

### Example: Claude Code

A small adapter for text-only conversations with [Claude Code](https://docs.anthropic.com/en/docs/claude-code) (`claude`), signed in on your machine. It sends the last user message and ignores tools, images and system prompts; a full adapter would translate those too. It stops `claude` when Floci stops the adapter.

Both examples pass the prompt on standard input rather than as an argument, so it does not show up in `ps` and is not limited by the maximum argument length. `--tools ""` turns off Claude Code's built-in tools, `--setting-sources=` keeps it from loading settings files, and `--no-session-persistence` keeps it from saving the conversation.

```python
#!/usr/bin/env python3
import json
import signal
import subprocess
import sys

call = json.load(sys.stdin)
last_user = [m for m in call["request"]["messages"] if m["role"] == "user"][-1]
prompt = "\n".join(block["text"] for block in last_user["content"] if "text" in block)

claude = None


def stop(signum, frame):
    # Floci sends SIGTERM on a timeout or when the caller disconnects: stop claude as well.
    if claude is not None:
        claude.terminate()
        claude.wait()
    sys.exit(128 + signum)


signal.signal(signal.SIGTERM, stop)
claude = subprocess.Popen(
    ["claude", "-p", "--setting-sources=", "--no-session-persistence", "--tools", ""],
    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
)
output, _ = claude.communicate(prompt)
if claude.returncode != 0:
    print(json.dumps({"error": {"kind": "unavailable", "message": "claude exited with code %d" % claude.returncode}}))
else:
    print(json.dumps({"contentBlockDelta": {"delta": {"text": output}}}))
```

### Example: Codex

The same adapter for the [Codex CLI](https://developers.openai.com/codex/cli) (`codex`), signed in on your machine, with the same limits. `codex exec -` reads the prompt from standard input and prints only its final answer on standard output. Floci runs the command in a fresh temporary directory, which is not a git repository, hence `--skip-git-repo-check`; `--ephemeral` keeps Codex from saving the session, and `--sandbox read-only` stops it from changing files.

```python
#!/usr/bin/env python3
import json
import signal
import subprocess
import sys

call = json.load(sys.stdin)
last_user = [m for m in call["request"]["messages"] if m["role"] == "user"][-1]
prompt = "\n".join(block["text"] for block in last_user["content"] if "text" in block)

codex = None


def stop(signum, frame):
    # Floci sends SIGTERM on a timeout or when the caller disconnects: stop codex as well.
    if codex is not None:
        codex.terminate()
        codex.wait()
    sys.exit(128 + signum)


signal.signal(signal.SIGTERM, stop)
codex = subprocess.Popen(
    ["codex", "exec", "--skip-git-repo-check", "--ephemeral", "--sandbox", "read-only", "-"],
    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
)
output, _ = codex.communicate(prompt)
if codex.returncode != 0:
    print(json.dumps({"error": {"kind": "unavailable", "message": "codex exited with code %d" % codex.returncode}}))
else:
    print(json.dumps({"contentBlockDelta": {"delta": {"text": output}}}))
```

## Examples

### Structured outputs through the proxy

Both `Converse` and `ConverseStream` translate
`outputConfig.textFormat` with `type: "json_schema"` into OpenAI
`response_format.json_schema`. The Bedrock
`structure.jsonSchema.schema` value is a JSON string; the proxy parses it into
the schema object expected by the backend, without rewriting its properties.
Optional `name` and `description` are preserved. If the name is omitted, the
proxy uses `response`, since the OpenAI wire shape requires a name.

```python
import json

response = client.converse(
    modelId="your-mapped-model-id",
    messages=[{"role": "user", "content": [{"text": "Return a readiness label."}]}],
    outputConfig={"textFormat": {
        "type": "json_schema",
        "structure": {"jsonSchema": {
            "name": "readiness",
            "schema": json.dumps({
                "type": "object",
                "properties": {"ready": {"type": "boolean"}},
                "required": ["ready"],
                "additionalProperties": False,
            }),
        }},
    }},
)
```

The backend and model must support this response format and the supplied schema.
The proxy does not inject OpenAI's `strict` flag: that mode imposes extra schema
restrictions, such as requiring every property, that valid Bedrock schemas need
not satisfy. Schema enforcement therefore follows the backend's behavior; Floci
does not emulate Bedrock's guaranteed schema adherence. Callers should validate
returned data when testing through the proxy.
The proxy rejects malformed configuration or a schema that is not a JSON object
with `400 ValidationException`; it does not implement a JSON Schema validator or
validate generated responses. Requests without a text format keep their existing
behavior. The `stub` backend still ignores output constraints.

`outputConfig.effort` is translated to OpenAI `reasoning_effort` on both operations,
with or without `textFormat`. The supported Bedrock levels are `low`, `medium`,
`high`, `xhigh`, and `max`; the requested value is preserved without downgrading it.
The configured backend and model must support the requested effort level. In
particular, `max` is not a standard OpenAI Chat Completions level and requires a
backend that accepts it. A backend rejection is returned as `ModelErrorException`.
Malformed or unrecognized effort values produce a
`400 ValidationException` before contacting the backend.

### Prompt content through the proxy

For `Converse` and `ConverseStream`, the proxy forwards `guardContent.text.text`
as ordinary text in messages and system prompts, even without `guardrailConfig`.
With a guardrail, the [input check](#guardrails-on-converse-and-conversestream) runs first. The proxy receives
the masked text if the guardrail masks it. The proxy skips `cachePoint` markers
in system prompts and messages. It forwards the surrounding text without
requesting prompt caching.

The proxy accepts text and guarded text in system prompts. Messages can also
contain inline images, tool calls and tool results. If a block cannot be
translated, such as a document, video or guarded image, Floci returns
`400 ValidationException` before it contacts the model. This limit applies to
the proxy. [Bedrock messages](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_Message.html)
can include documents with user text.

### Inline images through the proxy

Both `Converse` and `ConverseStream` forward inline `image` blocks as OpenAI
`image_url` data URLs, preserving the order of text and images in each message.
The supported image formats are `png`, `jpeg`, `gif`, and `webp`. The configured
backend and model must support image input. Text-only messages keep their
existing string representation.

```python
with open("image.png", "rb") as image:
    response = client.converse(
        modelId="your-mapped-model-id",
        messages=[{"role": "user", "content": [
            {"text": "Describe this image."},
            {"image": {"format": "png", "source": {"bytes": image.read()}}},
        ]}],
    )
```

Supply raw bytes to the AWS SDK; it performs the wire-level Base64 encoding.
The proxy rejects unsupported formats, malformed Base64, empty byte sources,
and S3 image sources with `400 ValidationException` before contacting the backend.
Only `text` and `json` blocks are supported inside `toolResult.content`, because
OpenAI tool messages accept text and the proxy serializes JSON results to text.
Other content, including images, documents, videos, and search results, is rejected
with `400 ValidationException` before contacting the backend, rather than being
silently discarded.

It does not decode image files or enforce model-specific image dimensions and
size limits; those remain the responsibility of the configured backend.

### Text requests

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Converse
aws bedrock-runtime converse \
  --model-id anthropic.claude-3-haiku-20240307-v1:0 \
  --messages '[{"role":"user","content":[{"text":"hi"}]}]'

# InvokeModel (Anthropic Claude)
aws bedrock-runtime invoke-model \
  --model-id anthropic.claude-3-haiku-20240307-v1:0 \
  --body '{"anthropic_version":"bedrock-2023-05-31","max_tokens":100,"messages":[{"role":"user","content":"hi"}]}' \
  --cli-binary-format raw-in-base64-out \
  /tmp/response.json
cat /tmp/response.json
```

```python
import boto3
client = boto3.client("bedrock-runtime", endpoint_url="http://localhost:4566")
resp = client.converse(
    modelId="anthropic.claude-3-haiku-20240307-v1:0",
    messages=[{"role": "user", "content": [{"text": "hi"}]}],
)
print(resp["output"]["message"]["content"][0]["text"])
```

## Out of Scope

- Real model inference with the `stub` backend (always returns a fixed string).
- `InvokeModel` against the `proxy` backend (returns `400 ValidationException`).
- `InvokeModel` against the `cli` backend for model families other than Anthropic Claude and OpenAI (returns `400 ValidationException`).
- `InvokeModelWithResponseStream` against the `stub` and `proxy` backends (returns 501 `UnsupportedOperationException`).
- `ConverseStream` tool calls are still accumulated across chunks and emitted as a single complete `contentBlockDelta` once the stream ends, rather than as incremental argument fragments — SDKs consume both the same way, since they concatenate `delta.toolUse.input` across events for a given `contentBlockIndex` before parsing it as JSON.
- Model customization on the Bedrock control plane (see [Bedrock](bedrock.md) for what the control plane covers).
- Applying the account's enforced guardrails during inference, and a guardrail on InvokeModel with the `stub` or `proxy` backend. Guardrails themselves are managed through [Bedrock](bedrock.md).
- Bedrock Agents, Knowledge Bases, provisioned throughput.
