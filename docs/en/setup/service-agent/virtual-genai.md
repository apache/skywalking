# Virtual GenAI

Virtual GenAI represents the Generative AI service nodes detected by [server agents' plugins](server-agents.md). The performance
metrics of the GenAI operations are from the GenAI client-side perspective.

For example, a Spring AI plugin in the Java agent could detect the latency of a chat completion request.
As a result, SkyWalking would show traffic, latency, success rate, token usage (input/output), and estimated cost in the GenAI dashboard.

# Data Sources
Virtual GenAI metrics are derived from distributed tracing data. SkyWalking OAP can ingest and analyze trace data adhering to GenAI semantic conventions from the following sources:

1. Native SkyWalking Traces via SkyWalking Java Agent
2. OpenTelemetry format trace 
3. Zipkin format Traces

## Span Contract

The GenAI operation span should have the following properties:
- It is an **Exit** span
- **Span's layer == GENAI**
- Tag key = `gen_ai.provider.name`, value = The Generative AI provider, e.g. openai, anthropic, ollama
- Tag key = `gen_ai.response.model`, value = The name of the GenAI model, e.g. gpt-4o, claude-3-5-sonnet
- Tag key = `gen_ai.usage.input_tokens`, value = The number of tokens used in the GenAI input (prompt)
- Tag key = `gen_ai.usage.output_tokens`, value = The number of tokens used in the GenAI response (completion)
- Tag key = `gen_ai.response.time_to_first_chunk`, value = The duration in seconds, such as `0.457`, until the first chunk of the response is received (streaming requests only). SkyWalking Java Agent 9.7 and 9.8 report `gen_ai.server.time_to_first_token` instead, in milliseconds, which is still read, see the note on time to first token under [Semantic Conventions and Compatibility](#semantic-conventions-and-compatibility)
- If the GenAI service is a remote API (e.g. OpenAI), the span's peer should be the network address (IP or domain) of the GenAI server.

## Provider Configuration

SkyWalking uses `gen-ai-config.yml` to map model names to providers and configure cost estimation.

SkyWalking uses `gen_ai.provider.name`, then the legacy `gen_ai.system` tag. If neither names a provider, SkyWalking
matches the model name against `prefix-match` rules. For example, a model name starting with `gpt` is mapped to `openai`.

To configure cost estimation, add `models` with pricing under the provider:


```yaml
providers:
- provider: openai
  prefix-match:
    - gpt
  models:
    - name: gpt-4o
      aliases: [gpt-4o-20*]
      input-estimated-cost-per-m: 2.5    # estimated cost per 1,000,000 input tokens
      output-estimated-cost-per-m: 10    # estimated cost per 1,000,000 output tokens
```

### How SkyWalking selects a price

Model names and aliases match exactly unless they end in `*`. For example, `gpt-4o` matches only
`gpt-4o`, and the alias `gpt-4o-20*` also covers `gpt-4o-2024-08-06`. An exact match wins over
any wildcard. Among wildcards, the longest matching prefix wins.

Prefer exact names. A wildcard can silently assign the wrong price to a future model or a variant
with a different price. Keep the prefix as narrow as possible. For example, `gpt-5.4-20*` covers
dated versions while `gpt-5.4-*` also covers `gpt-5.4-mini`.

SkyWalking selects the price only from providers that configured the best match.

- With one provider, SkyWalking uses its price even if the span names another provider or none.
- With several providers, set `gen_ai.provider.name` to one of them to select its price.
  SkyWalking uses `gen_ai.system` only if the provider tag is missing or blank.
  A provider inferred from `prefix-match` cannot resolve a shared price.
- If no model matches, or a shared price remains ambiguous, the call has no estimated cost. SkyWalking still counts
  calls, latency and token usage.

The estimated cost metrics cover only the calls with a cost above zero. A call without a price or without tokens does not
lower the average, and a provider or model with no such call has no cost data.
Costs are rounded to a millionth of the currency unit, so the cost of a call with only a few tokens can round to zero.

## Metrics

The following metrics are available at the **provider** (service) level:
- `gen_ai_provider_cpm` - Calls per minute
- `gen_ai_provider_sla` - Success rate
- `gen_ai_provider_resp_time` - Average response time
- `gen_ai_provider_latency_percentile` - Latency percentiles
- `gen_ai_provider_input_tokens_sum / avg` - Input token usage
- `gen_ai_provider_output_tokens_sum / avg` - Output token usage
- `gen_ai_provider_total_estimated_cost / avg_estimated_cost` - Estimated cost of the calls that have one

The following metrics are available at the **model** (service instance) level:
- `gen_ai_model_call_cpm` - Calls per minute
- `gen_ai_model_sla` - Success rate
- `gen_ai_model_latency_avg / percentile` - Latency
- `gen_ai_model_ttft_avg / percentile` - Time to first token (streaming only)
- `gen_ai_model_input_tokens_sum / avg` - Input token usage
- `gen_ai_model_output_tokens_sum / avg` - Output token usage
- `gen_ai_model_total_estimated_cost / avg_estimated_cost` - Estimated cost of the calls that have one

## Requirement

### Version
`SkyWalking Java Agent` version >= 9.7

### Semantic Conventions and Compatibility
The tag keys used in Virtual GenAI follow the **OpenTelemetry GenAI Semantic Conventions**. SkyWalking OAP identifies GenAI-related spans based on the following criteria depending on the data source:

* **SkyWalking Native Agent**: Requires an **Exit** span with `SpanLayer == GENAI` and relevant `gen_ai.*` tags. If a `chat` call fails before the provider returns `gen_ai.response.model`, OAP counts the failure under `gen_ai.request.model` when present. With Spring AI, setting the model on the prompt makes the requested model available to the agent.
* **OTLP / Zipkin Traces**: A span is identified as a GenAI operation when it names a model and is a model call, whatever `service.layer` its resource sets, if any.

**Note on OTLP / Zipkin Span Identification**:

1. **The model**: `gen_ai.response.model`, or `gen_ai.request.model` when the span has no response model. A call that failed before the provider answered carries only the requested model, and is counted as a failed call of that model. The requested name can differ from the name the provider answers with, such as an alias and the dated version behind it, so the failed calls of a model can be listed under another model name than its successful ones.
2. **The operation**: a span whose `gen_ai.operation.name` describes no model call of its own is not counted: `fetch_response`, `create_agent`, `execute_tool`, `plan`, `retrieval`, `user_speech`, the memory operations (`search_memory`, `create_memory`, `update_memory`, `upsert_memory`, `delete_memory`, `create_memory_store`, `delete_memory_store`), and every name that starts with `invoke_`, such as `invoke_agent` and `invoke_workflow`. These spans can repeat the model and the token usage of the model calls made under them, or of a call made earlier, so counting them would count the same tokens twice. A span with any other operation name, or with none, is counted.

**Note on Time to First Token**:
The time to first token is read from `gen_ai.response.time_to_first_chunk`, the span attribute the OpenTelemetry GenAI semantic conventions define for it, a number of seconds, and reported in milliseconds. It is read the same way from the spans of a SkyWalking agent and from OTLP and Zipkin spans.

A span without `gen_ai.response.time_to_first_chunk` is read for `gen_ai.server.time_to_first_token`, in milliseconds. SkyWalking Java Agent 9.7 and 9.8 report the time to first token under that tag, and so do OTLP and Zipkin producers that followed the earlier version of this page. The OpenTelemetry GenAI semantic conventions give that name to a metric, not to a span attribute, so a new producer should report `gen_ai.response.time_to_first_chunk`. When a span carries both, `gen_ai.response.time_to_first_chunk` is used.

**Note on OTLP / Zipkin Provider Identification**:
To ensure broad compatibility with different OpenTelemetry instrumentation versions, SkyWalking OAP identifies the GenAI provider using the following prioritized logic:

1. **`gen_ai.provider.name`**: SkyWalking first looks for this tag (the latest OTel semantic convention).
2. **`gen_ai.system`**: If the above is missing, it falls back to this legacy tag for backward compatibility with older instrumentation (e.g., current OTel Python auto-instrumentation).
3. **Prefix Matching**: If neither tag is present, SkyWalking attempts to identify the provider by matching the model name against the `prefix-match` rules defined in the `gen-ai-config.yml`.

**Note on AI evaluation of OTLP spans**:
[AI evaluation](../backend/ai-evaluation.md) of OTLP spans stored natively (`otlpTraceStorage: otlp`, the default) is made by the `otlp-ai-evaluation` TAL rule. A TAL rule sees only the spans of the layer it is declared for, and this one is declared for `OTLP_GENERAL`, so it sees only the spans of services whose resource sets `service.layer=OTLP_GENERAL`. A GenAI application whose spans should be evaluated sets it, for example `OTEL_RESOURCE_ATTRIBUTES=service.layer=OTLP_GENERAL`. The Virtual GenAI metrics do not need it, and neither does the evaluation of Zipkin spans or of OTLP spans stored as Zipkin spans.
