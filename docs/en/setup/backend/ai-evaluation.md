# AI Evaluation

SkyWalking can use an external OpenAI-compatible judge model to evaluate sampled GenAI spans. The result is stored as a `GenAIEvaluationRecord`; `SCORE` tasks also produce the `gen_ai_model_evaluation_score_ppm` metric for the Virtual GenAI dashboard.

The feature is disabled by default. It applies to GenAI spans received through SkyWalking native tracing, OTLP, and Zipkin, so the corresponding GenAI instrumentation and span attributes must already be present.

## Enable the module

Set the module selector when starting OAP:

```yaml
ai-evaluation:
  selector: ${SW_AI_EVALUATION:-}
```

For the built-in provider, set `SW_AI_EVALUATION=default`. The judge configuration is read from `config/ai-evaluation.yml`. OAP remains inactive when the judge endpoint, model, API key, or system prompt is missing.

## Instrumentation prerequisites

AI evaluation only processes GenAI spans containing non-empty `gen_ai.input.messages` and `gen_ai.output.messages` attributes. Spans missing either attribute are skipped as incomplete.

For OTLP and Zipkin, OAP applies the same [operation filter as Virtual GenAI call metrics](../service-agent/virtual-genai.md#semantic-conventions-and-compatibility) before sampling. For example, when an `invoke_agent` span and its child `chat` span both name the answering model in `gen_ai.response.model`, only the `chat` span is eligible for evaluation. The agent span generates no judge request, evaluation record or score. Each model call in a trace remains eligible separately.

For Spring AI instrumented by the SkyWalking Java agent, enable message collection explicitly:

    SW_PLUGIN_SPRINGAI_COLLECT_INPUT_MESSAGES=true
    SW_PLUGIN_SPRINGAI_COLLECT_OUTPUT_MESSAGES=true

For OTLP and Zipkin ingestion, ensure the instrumentation exports the equivalent `gen_ai.input.messages` and `gen_ai.output.messages` attributes.

Which spans are sampled depends on how they arrive:

- **SkyWalking native tracing:** the `native-ai-evaluation` [TAL](../../concepts-and-designs/tal.md) rule, listed in `trace-analyzer`'s `nativeTalFiles`, samples every GenAI span of the segments the agents send.
- **OTLP stored natively** (`otlpTraceStorage: otlp`, the default): the `otlp-ai-evaluation` TAL rule, listed in `talFiles`, samples the GenAI spans of the services whose resource sets `service.layer=OTLP_GENERAL`, as every OTLP rule sees only the spans of its layer. Set the attribute on the GenAI application, for example `OTEL_RESOURCE_ATTRIBUTES=service.layer=OTLP_GENERAL`; a span of a service that sets none is not evaluated. The rule runs with the other TAL rules, before the receiver decides whether to store the span, so a span that another rule's `persist {}` or a span listener keeps out of storage is still evaluated, and with `trace-analyzer`'s `dedupWindow` above 0 a span an exporter sends again to the same OAP node, while the node still remembers it, is not evaluated again.
- **Zipkin, and OTLP stored as Zipkin spans** (`otlpTraceStorage: zipkin`): the module's span listener samples every GenAI span.

These attributes may contain user prompts and model responses, and the module sends their content to the configured judge endpoint. Review the endpoint's data handling, privacy requirements, and estimated model cost before enabling collection in production.

## Basic configuration

The shipped `ai-evaluation.yml` is a template. A minimal configuration is:

```yaml
judge:
  provider: openai
  endpoint: ${AI_EVALUATION_ENDPOINT:https://api.openai.com/v1/chat/completions}
  model: ${AI_EVALUATION_MODEL:gpt-4o-mini}
  api-key: ${AI_EVALUATION_API_KEY:}
  request-timeout-seconds: 30
  max-retries: 2
  temperature: 0.2
  max_tokens: 4096

system-prompt: |
  Return only valid JSON. Every requested task must contain value and reason.

tasks:
  - name: Faithfulness
    valueType: SCORE
    instruction: Evaluate factual grounding.
```

`provider` must currently be `openai`. The endpoint must accept the OpenAI Chat Completions request shape and return a response with `choices[0].message.content`. The API key is sent as a Bearer token.

`request-timeout-seconds` defaults to `30`. It is the deadline of each judge HTTP request, covering connecting, waiting for the response and reading the response body; a retry gets a deadline of its own. `max-retries` defaults to `2` and is limited to `5`; timeout, HTTP 429, and HTTP 5xx responses may be retried. `temperature` must be between `0` and `1`. `max_tokens` must be a positive integer.

## Sampling and queue settings

The module-level settings are configured in `application.yml` and can be supplied with environment variables:

| Setting | Environment variable | Default | Description |
| --- | --- | ---: | --- |
| Selector | `SW_AI_EVALUATION` | empty | Set to `default` to enable the module. |
| Sample rate | `SW_AI_EVALUATION_SAMPLE_RATE` | `1000000` | Deterministic PPM rate. `1000000` evaluates every eligible trace; `10000` evaluates about 1%. |
| Buffer size | `SW_AI_EVALUATION_BUFFER_SIZE` | `100` | Maximum queued evaluations before new tasks are dropped. |
| Consumer threads | `SW_AI_EVALUATION_CONSUMER_THREADS` | `8` | Number of evaluation consumers. Judge calls are I/O-bound. |
| Maximum content length | `SW_AI_EVALUATION_MAX_CONTENT_LENGTH` | `16384` | Maximum escaped characters included from each input or output message field. |

Sampling is based on the trace ID, so spans from the same trace are selected consistently. The queue is local to each OAP instance. Increase the buffer and consumer count only after checking judge capacity and OAP resource usage; a full queue drops evaluations rather than blocking trace ingestion.

## Evaluation tasks

Each task requires `name`, `valueType`, and `instruction`. Supported value types are:

* `SCORE`: a number from `0.0` to `1.0`. The stored metric uses parts per million, so `0.8` is stored as `800000`.
* `BOOLEAN`: `true` or `false`.
* `STRING`: a string. Use `allowedValues` to restrict the accepted values.
* `JSON`: a JSON object.

The judge must return one JSON object keyed by task name. OAP skips a task if either `value` or `reason` is missing or `null`. For example, a valid result looks like this:

```json
{
  "Faithfulness": {
    "value": 0.8,
    "reason": "The response is supported by the supplied context."
  }
}
```

Optional level rules can be configured under `level.score` and `level.boolean`. Under `level.boolean`, the `true` and `false` keys can be written with or without quotes. The level is persisted with each record. Invalid task results are skipped; a response with no valid task results is rejected.

## Query results

Evaluation records are available through the `queryGenAIEvaluationRecord` GraphQL query. Records retain the source trace reference, service, provider, model, operation, task, value, level, reason, judge model, and evaluation time. `SCORE` results are also available through the `gen_ai_model_evaluation_score_ppm` metric, grouped by Virtual GenAI service instance and task name.

The metric value is PPM. Divide it by `1000000` when displaying the original score.

The trace reference's `type` names the store holding the judged span, so a client reads the trace from the right place:

| `type` | Spans | Addressed by | Read through |
|---|---|---|---|
| `SKYWALKING_NATIVE` | Received from SkyWalking agents | `traceId`, `segmentId` and `spanIndex` | The SkyWalking trace query |
| `OTLP` | Received over OTLP with `receiver-otel` `otlpTraceStorage: otlp`, the default | `traceId` and `spanId` | The TraceQL OTLP datasource |
| `ZIPKIN` | Received by `receiver-zipkin`, or over OTLP with `otlpTraceStorage: zipkin` | `traceId` and `spanId` | The Zipkin query API |

One OAP can hold both `OTLP` and `ZIPKIN` spans at once, since `receiver-zipkin` runs independently of `otlpTraceStorage`. The type is decided when a span is received, so changing `otlpTraceStorage` later does not change the records already written.

## Operational considerations

Evaluation runs asynchronously after a GenAI span is sampled. A slow or unavailable judge affects evaluation throughput, not trace ingestion, but it can fill the local queue and increase dropped-evaluation counters. Monitor the `ai_evaluation_dropped_count` and `ai_evaluation_error_count` telemetry metrics when tuning the queue or judge settings.
