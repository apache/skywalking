# Agent Router (formerly Envoy AI Gateway) Monitoring

## Agent Router observability via OTLP

[Agent Router](https://theagentrouter.ai/), formerly Envoy AI Gateway, is a gateway/proxy for AI/LLM API traffic
(OpenAI, Anthropic, AWS Bedrock, Azure OpenAI, Google Gemini, etc.) built on top of Envoy Proxy and Envoy Gateway.
It natively emits GenAI metrics following
[OpenTelemetry GenAI Semantic Conventions](https://opentelemetry.io/docs/specs/semconv/gen-ai/),
and also emits MCP (Model Context Protocol) metrics and access logs via OTLP.

SkyWalking receives OTLP metrics and logs directly on its gRPC port (11800) — no OpenTelemetry
Collector is needed between Agent Router and SkyWalking OAP.

### Names kept from Envoy AI Gateway

This integration was built while the project was named Envoy AI Gateway. The rename changed only the product name:
Agent Router kept the names you deploy (the `aigateway.envoyproxy.io` API group, the `aigw` CLI) and emits the same
telemetry. SkyWalking keeps its names in the same way, so the rename needs no change to existing gateway deployments,
stored data, dashboards or alarm rules:

- the layer `ENVOY_AI_GATEWAY`
- the routing tag `job_name=envoy-ai-gateway`
- the rule files `otel-rules/envoy-ai-gateway/*` and `lal/envoy-ai-gateway.yaml`
- the metric names prefixed with `meter_envoy_ai_gw_`

### Upgrade to 11.2.0

Up to 11.1.0, these service metrics were wrong for a gateway with more than one pod. They are now stored per pod, under a
new name:

| Until 11.1.0                          | Since 11.2.0                                      |
|---------------------------------------|---------------------------------------------------|
| `meter_envoy_ai_gw_request_cpm`       | `meter_envoy_ai_gw_request_cpm_by_instance`       |
| `meter_envoy_ai_gw_input_token_rate`  | `meter_envoy_ai_gw_input_token_rate_by_instance`  |
| `meter_envoy_ai_gw_output_token_rate` | `meter_envoy_ai_gw_output_token_rate_by_instance` |
| `meter_envoy_ai_gw_mcp_request_cpm`   | `meter_envoy_ai_gw_mcp_request_cpm_by_instance`   |
| `meter_envoy_ai_gw_mcp_error_cpm`     | `meter_envoy_ai_gw_mcp_error_cpm_by_instance`     |

- **Alarm rules.** Change the rules that name an old metric before the upgrade. The OAP can fail to start with an alarm
  rule that names a metric that does not exist.
- **Dashboards.** Use Horizon UI 1.2.0 or later, whose bundled dashboard reads the new names. An installation that already
  stores its dashboards in OAP keeps the old one until you adopt the bundled one; the changelog of Horizon UI 1.2.0 has the
  steps. Change your own dashboards too, and add the pods up in the query, as described in
  [Supported Metrics](#supported-metrics).
- **Stored data.** Data stored under the old names is not carried over.

### Prerequisites
- [Agent Router](https://theagentrouter.ai/) deployed. See the
  [Agent Router getting started](https://theagentrouter.ai/docs/getting-started/) for installation.

### Data flow
1. Agent Router processes LLM API requests and MCP requests, recording GenAI metrics and MCP metrics.
2. Agent Router pushes metrics and access logs via OTLP gRPC to SkyWalking OAP.
3. SkyWalking OAP parses metrics with [MAL](../../concepts-and-designs/mal.md) rules and access logs
   with [LAL](../../concepts-and-designs/lal.md) rules.

### Set up

The MAL rules (`envoy-ai-gateway/*`) and LAL rules (`envoy-ai-gateway`) are enabled by default
in SkyWalking OAP. No OAP-side configuration is needed.

Configure Agent Router to push OTLP to SkyWalking by setting these environment variables:

| Env Var                       | Value                                               | Purpose                      |
|-------------------------------|-----------------------------------------------------|------------------------------|
| `OTEL_SERVICE_NAME`           | Per-deployment gateway name (e.g., `my-ai-gateway`) | SkyWalking service name      |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://skywalking-oap:11800`                       | SkyWalking OAP gRPC receiver |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `grpc`                                              | OTLP transport               |
| `OTEL_METRICS_EXPORTER`       | `otlp`                                              | Enable OTLP metrics push     |
| `OTEL_LOGS_EXPORTER`          | `otlp`                                              | Enable OTLP access log push  |
| `OTEL_RESOURCE_ATTRIBUTES`    | See below                                           | Routing + instance + layer   |

**Required resource attributes** (in `OTEL_RESOURCE_ATTRIBUTES`):
- `job_name=envoy-ai-gateway` — Fixed routing tag for MAL/LAL rules. Same for all Agent Router deployments.
- `service.instance.id=<instance-id>` — Instance identity. In Kubernetes, use the pod name via Downward API.
- `service.layer=ENVOY_AI_GATEWAY` — Routes access logs to the Agent Router LAL rules.

**Example:**
```bash
OTEL_SERVICE_NAME=my-ai-gateway
OTEL_EXPORTER_OTLP_ENDPOINT=http://skywalking-oap:11800
OTEL_EXPORTER_OTLP_PROTOCOL=grpc
OTEL_METRICS_EXPORTER=otlp
OTEL_LOGS_EXPORTER=otlp
OTEL_RESOURCE_ATTRIBUTES=job_name=envoy-ai-gateway,service.instance.id=pod-abc123,service.layer=ENVOY_AI_GATEWAY
```

### Supported Metrics

SkyWalking observes Agent Router as a `LAYER: ENVOY_AI_GATEWAY` service. Each gateway deployment
is a service, each pod is an instance. Metrics include per-provider, per-model and per-backend breakdowns.

Each pod pushes its own metrics, so the service metrics that count something (CPM and token rates) keep one series per
pod, with the label `service_instance_id`. So do all metrics by provider, model, backend, MCP method, capability or MCP backend.
Add the pods up in the query, with
[AggregateLabels Operation in MQE](../../api/metrics-query-expression.md#aggregatelabels-operation), such as:

```
# Requests per minute of the whole gateway
aggregate_labels(meter_envoy_ai_gw_request_cpm_by_instance, sum)

# Requests per minute by provider
aggregate_labels(meter_envoy_ai_gw_provider_request_cpm, sum(gen_ai_provider_name))

# Average latency by model
aggregate_labels(meter_envoy_ai_gw_model_latency_avg, avg(gen_ai_response_model))
```

Without the aggregation, a query returns, and an alarm rule checks, each pod on its own. The other averages and the
percentiles already cover all pods.

The averages are not weighted by the number of requests. A query over the pods gives each pod the same weight, and the
averages of the whole gateway give each push the same weight. A pod does not count while it has no requests.

A pod's requests before its first push are not shown, and neither are the first ones of a new provider, model or backend:
the first value of a counter is only the baseline of the next one.

In an hour or a day, the value of a pod is its average over the time it reported. The sum over the pods is too high for an
hour or a day in which pods were replaced.

The token rates by provider, model and backend have one series for each token type, with the label `gen_ai_token_type`.
The types overlap: `input` includes `cached_input` and `cache_creation_input`, and `output` includes `reasoning`. To get
the total, add up `input` and `output` only:

```
aggregate_labels(meter_envoy_ai_gw_provider_token_rate{gen_ai_token_type='input,output'}, sum(gen_ai_provider_name))
```

#### Service Metrics

| Monitoring Panel           | Unit       | Metric Name                                     | Description                            |
|----------------------------|------------|-------------------------------------------------|----------------------------------------|
| Request CPM                | calls/min  | meter_envoy_ai_gw_request_cpm_by_instance       | Requests per minute, failed ones too   |
| Error CPM                  | calls/min  | meter_envoy_ai_gw_error_cpm_by_instance         | Failed requests per minute             |
| Request Latency Avg        | ms         | meter_envoy_ai_gw_request_latency_avg           | Average request duration               |
| Request Latency Percentile | ms         | meter_envoy_ai_gw_request_latency_percentile    | P50/P75/P90/P95/P99                    |
| Input Token Rate           | tokens/min | meter_envoy_ai_gw_input_token_rate_by_instance  | Input (prompt) tokens per minute       |
| Output Token Rate          | tokens/min | meter_envoy_ai_gw_output_token_rate_by_instance | Output (completion) tokens per minute  |
| TTFT Avg                   | ms         | meter_envoy_ai_gw_ttft_avg                      | Time to First Token (streaming only)   |
| TTFT Percentile            | ms         | meter_envoy_ai_gw_ttft_percentile               | P50/P75/P90/P95/P99 TTFT               |
| TPOT Avg                   | ms         | meter_envoy_ai_gw_tpot_avg                      | Time Per Output Token (streaming only) |
| TPOT Percentile            | ms         | meter_envoy_ai_gw_tpot_percentile               | P50/P75/P90/P95/P99 TPOT               |

#### Provider Breakdown Metrics

| Monitoring Panel     | Unit       | Metric Name                            | Description            |
|----------------------|------------|----------------------------------------|------------------------|
| Provider Request CPM | calls/min  | meter_envoy_ai_gw_provider_request_cpm | Requests by provider   |
| Provider Token Rate  | tokens/min | meter_envoy_ai_gw_provider_token_rate  | Token rate by provider |
| Provider Latency Avg | ms         | meter_envoy_ai_gw_provider_latency_avg | Latency by provider    |

#### Model Breakdown Metrics

| Monitoring Panel  | Unit       | Metric Name                         | Description         |
|-------------------|------------|-------------------------------------|---------------------|
| Model Request CPM | calls/min  | meter_envoy_ai_gw_model_request_cpm | Requests by model   |
| Model Token Rate  | tokens/min | meter_envoy_ai_gw_model_token_rate  | Token rate by model |
| Model Latency Avg | ms         | meter_envoy_ai_gw_model_latency_avg | Latency by model    |
| Model TTFT Avg    | ms         | meter_envoy_ai_gw_model_ttft_avg    | TTFT by model       |
| Model TPOT Avg    | ms         | meter_envoy_ai_gw_model_tpot_avg    | TPOT by model       |

#### Backend Breakdown Metrics

The backend is the `AIServiceBackend` that Agent Router sent the request to, as `<namespace>/<name>`. It tells apart two
backends of the same provider, such as OpenAI and a self-hosted model server with an OpenAI-compatible API. Agent Router
sends it since 1.2; the metrics below have no data from an older one. Agent Router 1.2 sends the namespace of the route
instead of the backend's, so the name of a backend in another namespace changes with the upgrade to 1.3.

| Monitoring Panel    | Unit       | Metric Name                           | Description                |
|---------------------|------------|---------------------------------------|----------------------------|
| Backend Request CPM | calls/min  | meter_envoy_ai_gw_backend_request_cpm | Requests by backend        |
| Backend Error CPM   | calls/min  | meter_envoy_ai_gw_backend_error_cpm   | Failed requests by backend |
| Backend Token Rate  | tokens/min | meter_envoy_ai_gw_backend_token_rate  | Token rate by backend      |
| Backend Latency Avg | ms         | meter_envoy_ai_gw_backend_latency_avg | Latency by backend         |
| Backend TTFT Avg    | ms         | meter_envoy_ai_gw_backend_ttft_avg    | TTFT by backend            |
| Backend TPOT Avg    | ms         | meter_envoy_ai_gw_backend_tpot_avg    | TPOT by backend            |

#### Instance Metrics

All service-level metrics are also available per instance (pod) with `meter_envoy_ai_gw_instance_` prefix,
including per-provider, per-model and per-backend breakdowns. Their names have no `_by_instance` suffix.

### MCP Metrics

When Agent Router is configured with MCP (Model Context Protocol) routes, SkyWalking collects
MCP-specific metrics. These appear in the **MCP** tab on the service and instance dashboards.

The existing error CPM metrics count protocol or system errors (`status=error`). Separate failed CPM metrics count
tool application failures (`status=failed` when the tool returns `isError: true`). Neither includes successful calls.

#### MCP Service Metrics

| Monitoring Panel                      | Unit      | Metric Name                                             | Description                                                       |
|---------------------------------------|-----------|---------------------------------------------------------|-------------------------------------------------------------------|
| MCP Request CPM                       | calls/min | meter_envoy_ai_gw_mcp_request_cpm_by_instance           | MCP requests per minute                                           |
| MCP Request Latency Avg               | ms        | meter_envoy_ai_gw_mcp_request_latency_avg               | Average MCP request duration                                      |
| MCP Request Latency Percentile        | ms        | meter_envoy_ai_gw_mcp_request_latency_percentile        | P50/P75/P90/P95/P99                                               |
| MCP Method CPM                        | calls/min | meter_envoy_ai_gw_mcp_method_cpm                        | Requests by MCP method (initialize, tools/list, tools/call, etc.) |
| MCP Error CPM                         | calls/min | meter_envoy_ai_gw_mcp_error_cpm_by_instance             | Protocol or system errors per minute                              |
| MCP Tool Failure CPM                  | calls/min | meter_envoy_ai_gw_mcp_failed_cpm_by_instance            | Tool application failures per minute                              |
| MCP Initialization Latency Avg        | ms        | meter_envoy_ai_gw_mcp_initialization_latency_avg        | Average MCP session initialization time                           |
| MCP Initialization Latency Percentile | ms        | meter_envoy_ai_gw_mcp_initialization_latency_percentile | P50/P75/P90/P95/P99                                               |
| MCP Capabilities CPM                  | calls/min | meter_envoy_ai_gw_mcp_capabilities_cpm                  | Capabilities negotiated by type                                   |

#### MCP Backend Breakdown Metrics

| Monitoring Panel         | Unit      | Metric Name                                              | Description                          |
|--------------------------|-----------|----------------------------------------------------------|--------------------------------------|
| Backend Request CPM      | calls/min | meter_envoy_ai_gw_mcp_backend_request_cpm                | Requests by MCP backend              |
| Backend Latency Avg      | ms        | meter_envoy_ai_gw_mcp_backend_request_latency_avg        | Latency by MCP backend               |
| Backend Method CPM       | calls/min | meter_envoy_ai_gw_mcp_backend_method_cpm                 | Requests by backend and method       |
| Backend Error CPM        | calls/min | meter_envoy_ai_gw_mcp_backend_error_cpm                  | Protocol or system errors by backend |
| Backend Tool Failure CPM | calls/min | meter_envoy_ai_gw_mcp_backend_failed_cpm                 | Tool failures by MCP backend         |
| Backend Init Latency Avg | ms        | meter_envoy_ai_gw_mcp_backend_initialization_latency_avg | Init latency by backend              |

#### MCP Instance Metrics

All MCP service-level metrics are also available per instance with `meter_envoy_ai_gw_mcp_instance_` prefix. Their names
have no `_by_instance` suffix.

### Access Log Sampling

Access logs are tagged with `ai_route_type` (`llm` or `mcp`) for filtering in the log query UI.
The `ai_route_type` tag is searchable by default, through `receiver-otel.otlpLogSearchableTags`
(`SW_OTEL_LOG_SEARCHABLE_TAG_KEYS`), since the access logs arrive over OTLP.

**LLM route logs:**
- **Error responses** (HTTP status >= 400) — always persisted.
- **Upstream failures** — always persisted.
- **High token cost** (>= 10,000 total tokens) — persisted for cost anomaly detection.
- Normal successful responses with low token counts are dropped.

**MCP route logs:**
- **Error responses** (HTTP status >= 400) — always persisted.
- Normal MCP requests are dropped (MCP observability is covered by metrics).

The sampling policy can be adjusted in `lal/envoy-ai-gateway.yaml`.
