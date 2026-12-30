# SWIP-19 Support Envoy Gateway Monitoring

## Motivation

[Envoy Gateway](https://gateway.envoyproxy.io/) manages Envoy Proxy as a standalone or Kubernetes-native
application gateway implementing the [Kubernetes Gateway API](https://gateway-api.sigs.k8s.io/), alongside
its own Gateway API extension CRDs (`EnvoyProxy`, `EnvoyGateway`, `Backend`, `BackendTrafficPolicy`,
`ClientTrafficPolicy`, `SecurityPolicy`, and `EnvoyExtensionPolicy`).

Production Envoy Gateway deployments consist of two distinct planes with separate operational responsibilities
and failure modes:

1. **Control Plane (`envoy-gateway`)** — watches Gateway API and extension CRDs, runs staged `watchable`
   message queues (`provider`, `gateway-api`, `xds-translator`, `xds-server`, `infrastructure`), translates
   resources into xDS snapshots (`full`, `fast`, and `delete` publication paths), serves delta xDS streams
   to managed proxies, tracks proxy NACKs, reconciles managed Kubernetes resources, and writes CRD status
   conditions back to the Kubernetes API server.
2. **Data Plane (managed `envoy` proxy fleet)** — terminates downstream HTTP, gRPC, TLS, TCP, and UDP
   traffic per `Gateway` (or merged `GatewayClass`), routes requests to xDS upstream clusters, enforces
   rate-limiting, outlier detection, circuit breaking, and TLS policies, and emits metrics, structured
   access logs, and distributed traces.

SkyWalking's existing Envoy-related integrations do not cover Envoy Gateway (`#11659`):

- **Service Mesh (`Layer.MESH`, `Layer.MESH_CP`, `Layer.MESH_DP`)** — `envoy-metric` requires Envoy's
  `envoy.service.metrics.v3.MetricsService` gRPC sink, which Envoy Gateway's `EnvoyProxy` CRD does not
  expose (`ProxyMetricSink` only supports `OpenTelemetry` OTLP push alongside `/stats/prometheus`). In
  addition, `envoy-metrics-rules/envoy.yaml` hardcodes Istio cluster patterns
  (`cluster.outbound.+|cluster.inbound.+`) and Istio canonical pod labels, while
  `otel-rules/istio-controlplane.yaml` targets `istiod` (`pilot_xds_*`, `galley_*`).
- **Agent Router / Envoy AI Gateway (`Layer.ENVOY_AI_GATEWAY`, SWIP-10)** — covers only GenAI
  (`gen_ai.*`) and MCP (`mcp.*`) telemetry from the AI Gateway `ext_proc` processor, with no L4/L7 proxy
  traffic, upstream cluster health, or Envoy Gateway control-plane observability.
- **Generic OTLP Trace Topology (`Layer.OTLP_GENERAL`, `#14200`)** — documents how Envoy's OTLP spans
  (`spawn_upstream_span: true`) form caller-to-gateway-to-backend trace edges, without gateway metrics,
  upstream cluster health, access log sampling, or control-plane monitoring.

Monitoring only the Envoy data plane is also insufficient for Envoy Gateway: when a route or policy update
stalls in a control-plane `watchable` queue, fails translation, hits Kubernetes API throttling during
status or resource reconciliation, or fails a remote Wasm fetch, no new xDS snapshot is pushed and data-plane
connectivity metrics remain green while configuration changes silently fail to take effect.

This SWIP added first-class Envoy Gateway observability in SkyWalking across both planes:

1. **Control-plane metrics monitoring (`Layer.ENVOY_GATEWAY_CP`)** via OpenTelemetry Collector scraping
   `:19001/metrics` and exporting OTLP to SkyWalking OAP.
2. **Data-plane metrics monitoring (`Layer.ENVOY_GATEWAY`)** via OpenTelemetry Collector scraping
   `:19001/stats/prometheus` and exporting OTLP to SkyWalking OAP, modeling per-gateway fleets, per-pod
   proxy instances, and per-cluster route/backend endpoints.
3. **Data-plane OTLP access log analysis** via LAL rules with abnormal and slow-request sampling.
4. **End-to-end OTLP trace correlation and Service Hierarchy** linking `ENVOY_GATEWAY` and
   `ENVOY_GATEWAY_CP` with `OTLP_GENERAL`, `ENVOY_AI_GATEWAY`, and `K8S_SERVICE`.
5. **Horizon UI layer templates** for both `ENVOY_GATEWAY` and `ENVOY_GATEWAY_CP` under the `Gateways`
   menu group.

### Non-goals

- **Standalone global rate-limit service (`envoy-ratelimit`)** — the optional Redis-backed rate-limit
  service (`EnvoyGateway.rateLimit`) exposes its own domain/descriptor Prometheus metrics without native
  OTLP metric push. Proxy-side local and global rate-limit enforcement metrics emitted by Envoy itself
  are covered in `Layer.ENVOY_GATEWAY`; dedicated `envoy-ratelimit` server monitoring is out of scope.
- **Changes to `receiver-otel`, MAL, LAL, or TAL engines** — all OAP analysis lands through built-in
  `Layer` registrations, MAL/LAL YAML rules, `hierarchy-definition.yml`, and default configuration wiring.

## Architecture Graph

```text
Envoy Gateway Control Plane              Envoy Proxy Data Plane Fleet
  (envoy-gateway :19001/metrics)           (envoy pods :19001/stats/prometheus)
               |                                          |
               +--------------------+---------------------+
                                    | Prometheus scrape
                                    v
                         OpenTelemetry Collector
                      (prometheus receiver -> otlp)
               job_name=envoy-gateway-controlplane / envoy-gateway-proxy
                                    |
                                    | OTLP gRPC (:11800)
                                    v
+-------------------------------------------------------------------------+
| SkyWalking OAP (receiver-otel)                                          |
|                                                                         |
|  otlp-metrics -> MAL: otel-rules/envoy-gateway/                         |
|                  |- controlplane-service.yaml -> Layer.ENVOY_GATEWAY_CP |
|                  |- controlplane-instance.yaml                          |
|                  |- proxy-service.yaml        -> Layer.ENVOY_GATEWAY    |
|                  |- proxy-instance.yaml                                 |
|                  '- proxy-endpoint.yaml                                 |
|                                                                         |
|  otlp-logs    -> LAL: lal/envoy-gateway.yaml  -> Layer.ENVOY_GATEWAY    |
|                  (abnormal & slow access log sampling + trace context)  |
|                                                                         |
|  otlp-traces  -> TAL: tal/otlp-general.yaml   -> Layer.OTLP_GENERAL     |
|                  (caller -> gateway -> backend topology + TraceQL)      |
+-------------------------------------------------------------------------+
                                    ^
                                    | OTLP gRPC (:11800): access logs + spans
                                    | service.layer=ENVOY_GATEWAY (logs),
                                    | service.layer=OTLP_GENERAL (traces)
                                    |
               Envoy Proxy Data Plane Fleet (via EnvoyProxy CRD)
                 - envoy.access_loggers.open_telemetry
                 - envoy.tracers.opentelemetry (spawn_upstream_span: true)
```

Scraping Envoy Gateway's built-in `:19001/metrics` (control plane) and `:19001/stats/prometheus` (data plane)
endpoints via the OpenTelemetry Collector follows SkyWalking's established gateway monitoring architecture
(`APISIX`, `KONG`, `NGINX`, `ISTIO` control plane): it guarantees uniform `envoy_*` metric names across all
Envoy Gateway versions without extra proxy bootstrap flags, and captures controller Go runtime (`go_*`,
`process_*`), `workqueue_*`, and Kubernetes API client (`rest_client_*`) metrics alongside Envoy Gateway's
native `xds_*`, `watchable_*`, `status_*`, and `resource_*` series. Structured access logs and distributed
traces are pushed directly from Envoy's native OTLP sinks to SkyWalking OAP (`:11800`).

## Implemented Changes

### 1. Two New Layers: `ENVOY_GATEWAY_CP` and `ENVOY_GATEWAY`

Why two layers instead of one:

- One `envoy-gateway` control-plane deployment manages `N` independent `Gateway` data-plane fleets across
  namespaces (`1 : N`), and the two planes expose disjoint metric schemas.
- In Horizon UI, every service in a layer shares one service-list table header (`layer-header`) and one
  service dashboard (`dashboards.service`), while `entity`-attribute `visibleWhen` predicates evaluate on
  the `Instance` scope only. Mixing the control plane and data-plane gateways in one layer would leave
  half of the service-list columns blank and attach unused `Endpoints` and `Access Logs` views to the
  controller.
- Separating `ENVOY_GATEWAY_CP` and `ENVOY_GATEWAY` follows the established `MESH_CP` / `MESH_DP` split
  while placing both entries under the `Gateways` menu group in Horizon UI.

Registered two normal built-in layers (`isNormal = true`) in `Layer.java`:

```java
/**
 * Envoy Gateway control plane (envoy-gateway controller reconciling Gateway API
 * resources and serving xDS configurations to managed Envoy Proxy fleets).
 */
public static final Layer ENVOY_GATEWAY_CP = register("ENVOY_GATEWAY_CP", 58, true);

/**
 * Envoy Gateway data plane (Envoy Proxy fleets managed by Envoy Gateway).
 */
public static final Layer ENVOY_GATEWAY = register("ENVOY_GATEWAY", 59, true);
```

### 2. Entity Model and Service Hierarchy

#### 2.1 Control Plane (`Layer.ENVOY_GATEWAY_CP`)

| SkyWalking Entity | Envoy Gateway Concept | Source Label / Resource Attribute | Example |
|---|---|---|---|
| `Service` | One `envoy-gateway` controller deployment | `service_name` (`<service>.<namespace>` from Collector relabel) | `envoy-gateway.envoy-gateway-system` |
| `ServiceInstance` | One `envoy-gateway` controller pod | `service_instance_id` (pod name from Collector relabel) | `envoy-gateway-6b8d7f9c4-x9k2p` |

Routing tag: `job_name == 'envoy-gateway-controlplane'`. No `Endpoint` entity is modeled on the control plane.

#### 2.2 Data Plane (`Layer.ENVOY_GATEWAY`)

| SkyWalking Entity | Envoy Gateway Concept | Source Label / Attribute | Example |
|---|---|---|---|
| `Service` | One `Gateway` deployment (or `GatewayClass` fleet when `mergeGateways: true`) | `service_name` (prefixed with `envoy-gateway::` at ingest to isolate `serviceId` from `OTLP_GENERAL`, keeping `<gateway>.<namespace>` as `shortName`) | `envoy-gateway::eg.default` |
| `ServiceInstance` | One managed `envoy` proxy pod | `service_instance_id` (metrics) / `k8s.pod.name` fallback (OTLP access logs) | `envoy-default-eg-64f87c9d-7lm2q` |
| `Endpoint` | One xDS upstream cluster backing a Gateway API route rule or merged backend | `envoy_cluster_name` | `httproute/default/backend/rule/0` or `default/backend-svc` |

Routing tags:

- **Metrics (MAL)**: `job_name == 'envoy-gateway-proxy'`, with `service_name` mapped by Collector relabeling
  from the Envoy Gateway pod labels `gateway.envoyproxy.io/owning-gateway-name` +
  `gateway.envoyproxy.io/owning-gateway-namespace` (or `gateway.envoyproxy.io/owning-gatewayclass` when
  `mergeGateways: true`) and `service_instance_id` mapped from the pod name.
- **Access Logs (LAL)**: `service.layer == 'ENVOY_GATEWAY'` in `OpenTelemetryEnvoyProxyAccessLog.resourceAttributes`,
  with `service.name` set per `Gateway` (`<gateway>.<namespace>`, or `<gatewayclass>` when `mergeGateways: true`).
- **Traces (TAL)**: `service.layer == 'OTLP_GENERAL'` in `OpenTelemetryTracingProvider.resourceAttributes`.

**Why `Endpoint` is keyed on `envoy_cluster_name` rather than `routeStatName`:**
In Envoy Gateway, per-route stats (`BackendTrafficPolicy.spec.telemetry.metrics.routeStatName`) are
disabled by default, whereas xDS cluster stats (`envoy_cluster_name`) are always enabled:

- By default, `clusterStatName` renders `%ROUTE_KIND%/%ROUTE_NAMESPACE%/%ROUTE_NAME%/rule/%ROUTE_RULE_NUMBER%`
  (for example, `httproute/default/my-route/rule/0`), giving per-route-rule traffic, status code,
  latency, active connection, and upstream endpoint health visibility out of the box.
- When `EnvoyProxy.spec.mergeBackends` is enabled, shared backend clusters render `<namespace>/<name>`
  (matching `%BACKEND_REFS%`), naturally bounding cardinality on large multi-route gateways.
- Operators can customize `EnvoyProxy.spec.telemetry.metrics.clusterStatName` without breaking any MAL rule.

**Internal listener and cluster filtering:**
Envoy Gateway creates internal static/xDS listeners and clusters for its own readiness probes, stats
exposition, xDS control stream, and telemetry exporters. All data-plane MAL rules explicitly exclude:

- Internal HTTP Connection Manager prefixes: `envoy_http_conn_manager_prefix` matching
  `admin|eg-stats-http|eg-ready-http` (preventing Kubernetes `/ready` probes on `:19003` and
  `/stats/prometheus` scrapes on `:19001` from inflating gateway HTTP traffic).
- Internal listener addresses on `downstream_cx_active`: `envoy_listener_address` matching
  `.*_(19001|19003)` (preventing stats scrapes on `:19001` and readiness probes on `:19003` from
  counting as client connections).
- Internal clusters: `envoy_cluster_name` matching
  `xds_cluster|prometheus_stats|wasm_cluster|ratelimit_cluster|EmptyCluster|sds_.*|otel_metric_sink_.*|metrics_otel_.*|accesslog_.*|tracing|tracing/.*` (preventing
  control-plane xDS, Wasm fetch, global rate-limit, empty synthetic, SDS, and telemetry export streams from
  appearing as user `Endpoint`s or polluting upstream request metrics), plus the gateway's own zone-aware
  local cluster (`<namespace>/<gateway>` in default mode, or `<gatewayclass>` when `mergeGateways: true`,
  compared dynamically against `service_name` so real `mergeBackends` clusters of the same shape are preserved).

#### 2.3 Service Hierarchy (`hierarchy-definition.yml`)

Extended `oap-server/server-starter/src/main/resources/hierarchy-definition.yml` so operators can jump across
the traced gateway in `OTLP_GENERAL`, an AI Gateway layered on top in `ENVOY_AI_GATEWAY`, the gateway and
control-plane infrastructure in `ENVOY_GATEWAY` / `ENVOY_GATEWAY_CP`, and Kubernetes services in
`K8S_SERVICE`:

```yaml
hierarchy:
  OTLP_GENERAL:
    ENVOY_GATEWAY: short-name

  ENVOY_AI_GATEWAY:
    ENVOY_GATEWAY: lower-short-name-remove-ns
    K8S_SERVICE: lower-short-name-remove-ns

  ENVOY_GATEWAY:
    K8S_SERVICE: short-name

  ENVOY_GATEWAY_CP:
    K8S_SERVICE: short-name
```

With matching `layer-levels` (`upper.level > lower.level`):

```yaml
layer-levels:
  OTLP_GENERAL: 3
  ENVOY_AI_GATEWAY: 3
  ENVOY_GATEWAY: 2
  ENVOY_GATEWAY_CP: 2
  K8S_SERVICE: 0
```

When `<gateway>.<namespace>` is used as `service.name` (Envoy Gateway's default OTLP tracing naming
scheme, matching `K8S_SERVICE` out of the box in `GatewayNamespace` deploy mode — or in default
`ControllerNamespace` mode only when the `Gateway` itself also lives in the controller namespace with
`EnvoyProxy.spec.provider.kubernetes.envoyService.name: <gateway>`),
`OTLP_GENERAL` links to `ENVOY_GATEWAY` via `short-name` (and `ENVOY_GATEWAY` / `ENVOY_GATEWAY_CP` link to
`K8S_SERVICE` via `short-name`), while `ENVOY_AI_GATEWAY` (which defaults `OTEL_SERVICE_NAME` to
`<gateway>`) auto-matches `<gateway>.<namespace>` via `lower-short-name-remove-ns`. `OTLP_GENERAL` does not
link directly to `K8S_SERVICE` here, avoiding false edges for unrelated OTLP services that happen to use
`<name>.<namespace>`.

### 3. MAL Rules for OTLP / Prometheus Metrics

Added five rule files under `oap-server/server-starter/src/main/resources/otel-rules/envoy-gateway/`
and enabled `envoy-gateway/*` by default in `application.yml` (`enabledOtelMetricsRules`):

| File | Layer | Scope (`expSuffix`) | Metric Prefix |
|---|---|---|---|
| `controlplane-service.yaml` | `Layer.ENVOY_GATEWAY_CP` | `service(['service_name'], Layer.ENVOY_GATEWAY_CP)` | `meter_envoy_gw_cp_sv` |
| `controlplane-instance.yaml` | `Layer.ENVOY_GATEWAY_CP` | `instance(['service_name'], ['service_instance_id'], Layer.ENVOY_GATEWAY_CP)` | `meter_envoy_gw_cp_ins` |
| `proxy-service.yaml` | `Layer.ENVOY_GATEWAY` | `tag({tags -> ... 'envoy-gateway::' ...}).service(['service_name'], Layer.ENVOY_GATEWAY)` | `meter_envoy_gw_sv` |
| `proxy-instance.yaml` | `Layer.ENVOY_GATEWAY` | `tag({tags -> ... 'envoy-gateway::' ...}).instance(['service_name'], ['service_instance_id'], Layer.ENVOY_GATEWAY)` | `meter_envoy_gw_ins` |
| `proxy-endpoint.yaml` | `Layer.ENVOY_GATEWAY` | `tag({tags -> ... 'envoy-gateway::' ...}).endpoint(['service_name'], ['envoy_cluster_name'], Layer.ENVOY_GATEWAY)` | `meter_envoy_gw_ep` |

#### 3.1 Multi-Pod Aggregation, Histogram Unit, and Cardinality Rules

1. **Multi-pod cumulative counter safety:** Multiple proxy or controller pods push separate `ResourceMetrics`
   payloads asynchronously. On `Service` and `Endpoint` scopes, counter and gauge rules retain
   `service_instance_id` in `.sum([...]).rate('PT1M')` so `CounterWindow` tracks each pod's monotonic
   sequence independently without cross-pod counter-reset spikes; Horizon UI aggregates across pods at
   query time with `aggregate_labels(..., sum)` (or `aggregate_labels(..., sum(<label>))` when keeping a
   business label, following the `apisix.yaml` and `mal.md` multi-instance pattern). For
   `histogram_percentile`, per-pod bucket deltas are computed first via
   `.sum(['le', ..., 'service_instance_id']).increase('PT1M')` and then collapsed via
   `.sum(['le', ...])` before `.histogram(...)` so `PercentileFunction` sums non-negative bucket counts
   across all pods. For scalar `*_latency_avg` rules, `.rate('PT1M')` runs directly on raw samples (which
   already carry `service_instance_id`) before `.sum([...])` so `MALMetadataExtractor` does not retain
   `service_instance_id` and misclassify the metric as `LABELED_VALUE`. For binary `+` expressions,
   `proxy-service.yaml` and `proxy-instance.yaml` (`ratelimit_limited_rate`, `xds_update_rejected_rate`)
   apply `.rate('PT1M').sum(['service_name', 'service_instance_id'])` on each branch, while
   `proxy-endpoint.yaml` (`circuit_breaker_overflow_rate`) applies
   `.sum(['service_name', 'service_instance_id', 'envoy_cluster_name']).rate('PT1M')` on each branch before
   adding, so both branches share the exact same label set; retaining `service_instance_id` on service and
   endpoint rules preserves `LABELED_VALUE` for cross-pod `aggregate_labels(..., sum)` at query time. OAP's
   `OpenTelemetryMetricRequestProcessor` evaluates MAL per pod `ResourceMetrics` (a single
   `service_instance_id`): if one branch is empty `SampleFamily.plus` returns the non-empty branch, and
   when both exist their labels match (Envoy's `ClusterTrafficStats` exports both `upstream_cx_overflow`
   and `upstream_rq_pending_overflow` for every cluster).
2. **Histogram bucket units:** Control-plane Go OTel histograms record durations in **seconds** and use
   `.histogram()` (default `TimeUnit.SECONDS`, rescaled `* 1000` to milliseconds). Data-plane Envoy
   histograms (`envoy_http_downstream_rq_time`, `envoy_cluster_upstream_rq_time`) record durations in
   **milliseconds** (`0.5` .. `3600000`) and explicitly use `.histogram('le', TimeUnit.MILLISECONDS)`.
3. **High-cardinality label stripping:** Ephemeral or high-cardinality control-plane labels — `nodeID`
   (proxy pod names on `xds_snapshot_update_total` and `xds_nack_total`), `streamID`, and per-object
   `name` (on `resource_apply_total` / `resource_delete_total`) — are aggregated away at ingest. Only
   bounded operational dimensions (`status`, `typeURL`, `path`, `runner`, `kind`, `hit`,
   `envoy_response_code_class`) are preserved in `DataTable` metrics.

#### 3.2 Control Plane Metric Catalog (`ENVOY_GATEWAY_CP`)

All control-plane metrics below are scraped from `envoy-gateway`'s `:19001/metrics` endpoint via the
OpenTelemetry Collector; version- or feature-dependent widgets (such as fast-path refresh, debounce, NACK,
and Wasm fetch metrics) use `visibleWhen: { "kind": "mqe", "op": "exists" }` in Horizon UI. On Envoy Gateway
`v1.10.1`, three `xds_*` metrics do not exist yet and require a release after `v1.10.1`:
`xds_snapshot_publications_total`, `xds_endpoint_refresh_duration_seconds`, and
`xds_endpoint_refresh_skipped_total`.

| Metric (`meter_envoy_gw_cp_{sv,ins}_*`) | Unit | Source Metric & MAL Sketch | Description |
|---|---|---|---|
| `xds_snapshot_create_rate` | ops/s | `xds_snapshot_create_total` by `status` (`.rate('PT1M')`) | xDS snapshot cache creations/s by status |
| `xds_snapshot_update_rate` | ops/s | `xds_snapshot_update_total` by `status` (`nodeID` stripped, `.rate('PT1M')`) | xDS snapshot cache updates/s pushed to proxies |
| `xds_snapshot_publish_rate` | ops/s | `xds_snapshot_publications_total` by `path`, `status` (`.rate('PT1M')`) | xDS cache publications/s by path (`full`/`fast`/`delete`) |
| `xds_nack_rate` | ops/min | `xds_nack_total` by `typeURL` (`nodeID` stripped, `.rate('PT1M') * 60`) | Proxy xDS NACK rejections/min by resource `typeURL` |
| `xds_endpoint_refresh_latency_percentile` | ms | `xds_endpoint_refresh_duration_seconds` (`.histogram().histogram_percentile([50,75,90,95,99])`) | Fast-path endpoint snapshot refresh latency percentiles |
| `xds_endpoint_refresh_skipped_rate` | ops/min | `xds_endpoint_refresh_skipped_total` by `path`, `reason` (`.rate('PT1M') * 60`) | Endpoint fast-path skips/min by reason |
| `watchable_subscribe_rate` | ops/s | `watchable_subscribe_total` by `runner`, `status` (`.rate('PT1M')`) | Watchable queue items processed/s per runner |
| `watchable_publish_rate` | ops/s | `watchable_publish_total` by `runner` (`.rate('PT1M')`) | Watchable queue updates published/s per runner |
| `watchable_subscribe_latency_percentile` | ms | `watchable_subscribe_duration_seconds` (`.histogram().histogram_percentile([50,75,90,95,99])`) | Watchable queue handling latency percentiles |
| `watchable_panics_rate` | count/min | `watchable_panics_recovered_total` (`.increase('PT1M')`) | Recovered panics/min in watchable runner queues |
| `status_update_rate` | ops/s | `status_update_total` by `kind`, `status` (`.rate('PT1M')`) | Gateway API CRD status updates/s by resource kind and status |
| `status_update_latency_percentile` | ms | `status_update_duration_seconds` (`.histogram().histogram_percentile([50,75,90,95,99])`) | CRD status update latency percentiles |
| `resource_apply_rate` | ops/s | `resource_apply_total` by `kind`, `status` (`name` stripped, `.rate('PT1M')`) | Managed K8s infra resource applies/s by kind and status |
| `resource_apply_latency_percentile` | ms | `resource_apply_duration_seconds` (`.histogram().histogram_percentile([50,75,90,95,99])`) | Managed K8s resource apply latency percentiles |
| `resource_delete_rate` | ops/s | `resource_delete_total` by `kind`, `status` (`name` stripped, `.rate('PT1M')`) | Managed K8s infra resource deletes/s by kind and status |
| `reconcile_debounce_pending` | count | `reconcile_debounce_pending.max(['service_name']).downsampling(MAX)` (service; instance uses `.avg(...)`) | Merged enqueue requests per flushed debounce batch (MAX avoids standby dilution under leader election) |
| `reconcile_debounce_delay_percentile` | ms | `reconcile_debounce_delay_seconds` (`.histogram().histogram_percentile([50,90,99])`) | Debounce hold delay percentiles |
| `wasm_cache_entries` | count | `wasm_cache_entries.max([...]).downsampling(MAX)` | Cached remote Wasm modules |
| `wasm_remote_fetch_rate` | ops/min | `wasm_remote_fetch_total` by `status` (`.rate('PT1M') * 60`) | Remote Wasm module fetches/min by status |
| `wasm_cache_lookup_rate` | ops/min | `wasm_cache_lookup_total` by `hit` (`.rate('PT1M') * 60`) | Wasm cache lookups/min by hit (`true`/`false`) |
| `cpu_usage` | % | `(process_cpu_seconds_total * 100).rate('PT1M')` | Controller CPU usage percentage |
| `resident_memory` | bytes | `process_resident_memory_bytes` | Controller RSS memory |
| `go_heap_inuse` | bytes | `go_memstats_heap_inuse_bytes` | Go heap memory in use |
| `go_goroutines` | count | `go_goroutines` | Active goroutines |
| `workqueue_depth` | count | `workqueue_depth` by `name` | Controller-runtime workqueue depth |
| `k8s_client_latency_avg` | ms | `rest_client_request_duration_seconds_sum.rate('PT1M').safeDiv(rest_client_request_duration_seconds_count.rate('PT1M').valueGreater(0)) * 1000` | Kubernetes API client average request latency |

#### 3.3 Data Plane Metric Catalog (`ENVOY_GATEWAY`)

**Service (`proxy-service.yaml`) and Instance (`proxy-instance.yaml`) scopes:**

| Metric (`meter_envoy_gw_{sv,ins}_*`) | Unit | Source Metric & MAL Sketch | Description |
|---|---|---|---|
| `downstream_http_rps` | req/s | `envoy_http_downstream_rq_total` (internal HCM excluded, `.rate('PT1M')`) | Downstream HTTP/gRPC requests/s |
| `downstream_http_status_rps` | req/s | `envoy_http_downstream_rq_xx` by `envoy_response_code_class` (`.rate('PT1M')`) | Downstream HTTP responses/s by status class (`2`/`3`/`4`/`5`) |
| `downstream_http_latency_avg` | ms | `envoy_http_downstream_rq_time_sum.rate('PT1M').safeDiv(envoy_http_downstream_rq_time_count.rate('PT1M').valueGreater(0))` | Average downstream HTTP request duration |
| `downstream_http_latency_percentile` | ms | `envoy_http_downstream_rq_time` (`.histogram('le', TimeUnit.MILLISECONDS).histogram_percentile([50,75,90,95,99])`) | Downstream HTTP latency percentiles (P50–P99) |
| `downstream_http_cx_active` | count | `envoy_http_downstream_cx_active` (internal HCM excluded) | Active downstream HTTP connections |
| `downstream_cx_active` | count | `envoy_listener_downstream_cx_active` (internal listeners `19001`/`19003` excluded) | Total active downstream listener connections (HTTP + TCP/TLS) |
| `downstream_http_rx_bytes_rate` | bytes/s | `envoy_http_downstream_cx_rx_bytes_total` (`.rate('PT1M')`) | Downstream HTTP ingress bandwidth |
| `downstream_http_tx_bytes_rate` | bytes/s | `envoy_http_downstream_cx_tx_bytes_total` (`.rate('PT1M')`) | Downstream HTTP egress bandwidth |
| `downstream_tcp_cx_rate` | conn/s | `envoy_tcp_downstream_cx_total` (`.rate('PT1M')`) | New downstream TCP connections/s |
| `downstream_tcp_rx_bytes_rate` | bytes/s | `envoy_tcp_downstream_cx_rx_bytes_total` (`.rate('PT1M')`) | Downstream TCP ingress bandwidth |
| `downstream_tcp_tx_bytes_rate` | bytes/s | `envoy_tcp_downstream_cx_tx_bytes_total` (`.rate('PT1M')`) | Downstream TCP egress bandwidth |
| `upstream_rq_rps` | req/s | `envoy_cluster_upstream_rq_total` (internal clusters excluded, `.rate('PT1M')`) | Total upstream requests/s across user clusters |
| `upstream_rq_status_rps` | req/s | `envoy_cluster_upstream_rq_xx` by `envoy_response_code_class` (`.rate('PT1M')`) | Upstream responses/s by status class (`2`/`3`/`4`/`5`) |
| `upstream_latency_percentile` | ms | `envoy_cluster_upstream_rq_time` (internal clusters excluded, `.histogram('le', TimeUnit.MILLISECONDS).histogram_percentile([50,75,90,95,99])`) | Upstream response latency percentiles (P50–P99) |
| `upstream_cx_active` | count | `envoy_cluster_upstream_cx_active` (internal clusters excluded) | Active upstream connections |
| `upstream_rq_timeout_rate` | req/min | `envoy_cluster_upstream_rq_timeout` (internal clusters excluded, `.rate('PT1M') * 60`) | Upstream request timeouts/min |
| `upstream_rq_retry_rate` | req/min | `envoy_cluster_upstream_rq_retry` (internal clusters excluded, `.rate('PT1M') * 60`) | Upstream retries/min |
| `upstream_cx_connect_fail_rate` | conn/min | `envoy_cluster_upstream_cx_connect_fail` (internal clusters excluded, `.rate('PT1M') * 60`) | Upstream connection failures/min |
| `ratelimit_limited_rate` | req/min | Service & Instance: `(envoy_http_local_rate_limit_rate_limited.rate('PT1M').sum(['service_name', 'service_instance_id']) + envoy_cluster_ratelimit_over_limit.rate('PT1M').sum(['service_name', 'service_instance_id'])) * 60` | Requests rate-limited/min (local + global rate limit) |
| `xds_connected_state` | state | `envoy_control_plane_connected_state` (`1` = connected, `0` = disconnected) | Proxy connection state to `envoy-gateway` xDS server |
| `warming_clusters` | count | `envoy_cluster_manager_warming_clusters.max(['service_name']).downsampling(MAX)` | Clusters currently warming and not yet ready |
| `xds_update_rejected_rate` | ops/min | Service & Instance: `(envoy_cluster_manager_cds_update_rejected.rate('PT1M').sum(['service_name', 'service_instance_id']) + envoy_listener_manager_lds_update_rejected.rate('PT1M').sum(['service_name', 'service_instance_id'])) * 60` | CDS/LDS xDS updates rejected/min by the proxy |
| `tls_cert_expire_remaining_days` | days | `envoy_server_days_until_first_cert_expiring` (`.min([...]).downsampling(MIN)`) | Days remaining until earliest Envoy TLS certificate expiry |
| `server_live` | state | `envoy_server_live` | Envoy server live gauge (`1` = live) |
| `server_uptime` *(instance only)* | s | `envoy_server_uptime` | Envoy process uptime in seconds |
| `memory_allocated` *(instance only)* | bytes | `envoy_server_memory_allocated` | Envoy allocated memory |
| `memory_heap_size` *(instance only)* | bytes | `envoy_server_memory_heap_size` | Envoy heap size |
| `worker_threads` *(instance only)* | count | `envoy_server_concurrency` | Configured Envoy worker threads |

**Endpoint (`proxy-endpoint.yaml`, per `envoy_cluster_name`, internal clusters excluded) scope:**

| Metric (`meter_envoy_gw_ep_*`) | Unit | Source Metric & MAL Sketch | Description |
|---|---|---|---|
| `upstream_rq_rps` | req/s | `envoy_cluster_upstream_rq_total` (`.rate('PT1M')`) | Requests/s to this route/backend cluster |
| `upstream_rq_status_rps` | req/s | `envoy_cluster_upstream_rq_xx` by `envoy_response_code_class` (`.rate('PT1M')`) | Responses/s by status class (`2`/`3`/`4`/`5`) |
| `upstream_latency_avg` | ms | `envoy_cluster_upstream_rq_time_sum.rate('PT1M').safeDiv(envoy_cluster_upstream_rq_time_count.rate('PT1M').valueGreater(0))` | Average upstream latency for this cluster |
| `upstream_latency_percentile` | ms | `envoy_cluster_upstream_rq_time` (`.histogram('le', TimeUnit.MILLISECONDS).histogram_percentile([50,75,90,95,99])`) | Upstream P50/P75/P90/P95/P99 latency for this cluster |
| `upstream_cx_active` | count | `envoy_cluster_upstream_cx_active` | Active upstream connections |
| `upstream_rx_bytes_rate` | bytes/s | `envoy_cluster_upstream_cx_rx_bytes_total` (`.rate('PT1M')`) | Upstream response bytes/s received |
| `upstream_tx_bytes_rate` | bytes/s | `envoy_cluster_upstream_cx_tx_bytes_total` (`.rate('PT1M')`) | Upstream request bytes/s transmitted |
| `membership_total` | count | `envoy_cluster_membership_total` (`.avg(['service_name', 'envoy_cluster_name'])`) | Total upstream endpoints in cluster |
| `membership_healthy` | count | `envoy_cluster_membership_healthy` (`.min(['service_name', 'envoy_cluster_name']).downsampling(MIN)`) | Healthy upstream endpoints in cluster (MIN surfaces partial outages) |
| `membership_degraded` | count | `envoy_cluster_membership_degraded` (`.max(['service_name', 'envoy_cluster_name']).downsampling(MAX)`) | Degraded upstream endpoints in cluster |
| `outlier_ejections_active` | count | `envoy_cluster_outlier_detection_ejections_active` (`.max(['service_name', 'envoy_cluster_name']).downsampling(MAX)`) | Currently ejected upstream endpoints |
| `circuit_breaker_overflow_rate` | count/min | `(envoy_cluster_upstream_cx_overflow.sum(['service_name', 'service_instance_id', 'envoy_cluster_name']).rate('PT1M') + envoy_cluster_upstream_rq_pending_overflow.sum(['service_name', 'service_instance_id', 'envoy_cluster_name']).rate('PT1M')) * 60` | Circuit-breaker connection and pending-request overflows/min |
| `upstream_rq_timeout_rate` | req/min | `envoy_cluster_upstream_rq_timeout` (`.rate('PT1M') * 60`) | Upstream request timeouts/min |
| `upstream_rq_retry_rate` | req/min | `envoy_cluster_upstream_rq_retry` (`.rate('PT1M') * 60`) | Upstream retries/min |

**Illustrative MAL rule excerpt (`proxy-service.yaml`):**

```yaml
filter: "{ tags -> tags.job_name == 'envoy-gateway-proxy' }"
expSuffix: "tag({tags -> if (tags.service_name != null && !tags.service_name.startsWith('envoy-gateway::')) { tags.service_name = 'envoy-gateway::' + tags.service_name } }).service(['service_name'], Layer.ENVOY_GATEWAY)"
metricPrefix: meter_envoy_gw_sv

metricsRules:
  - name: downstream_http_rps
    exp: envoy_http_downstream_rq_total.tagNotMatch('envoy_http_conn_manager_prefix', 'admin|eg-stats-http|eg-ready-http').sum(['service_name', 'service_instance_id']).rate('PT1M')

  - name: downstream_http_status_rps
    exp: envoy_http_downstream_rq_xx.tagNotMatch('envoy_http_conn_manager_prefix', 'admin|eg-stats-http|eg-ready-http').sum(['service_name', 'service_instance_id', 'envoy_response_code_class']).rate('PT1M')

  - name: downstream_http_latency_percentile
    exp: envoy_http_downstream_rq_time.tagNotMatch('envoy_http_conn_manager_prefix', 'admin|eg-stats-http|eg-ready-http').sum(['le', 'service_name', 'service_instance_id']).increase('PT1M').sum(['le', 'service_name']).histogram('le', TimeUnit.MILLISECONDS).histogram_percentile([50,75,90,95,99])

  - name: xds_connected_state
    exp: envoy_control_plane_connected_state.min(['service_name']).downsampling(MIN)
```

### 4. Access Log Collection and Sampling via OTLP (`LAL`)

When `EnvoyProxy.spec.telemetry.accessLog` configures an `OpenTelemetry` sink without a custom format,
Envoy Gateway's translator (`internal/xds/translator/accesslog.go`) populates `envoy.access_loggers.open_telemetry`
with the 24 default `EnvoyJSONLogFields` as structured OTLP log record attributes (`start_time`, `method`,
`x-envoy-origin-path`, `protocol`, `response_code`, `response_flags`, `response_code_details`,
`connection_termination_details`, `upstream_transport_failure_reason`, `bytes_received`, `bytes_sent`,
`duration`, `x-envoy-upstream-service-time`, `x-forwarded-for`, `user-agent`, `x-request-id`,
`:authority`, `upstream_host`, `upstream_cluster`, `upstream_local_address`, `downstream_local_address`,
`downstream_remote_address`, `requested_server_name`, `route_name`) and automatically appends:

- `k8s.namespace.name: "%ENVIRONMENT(ENVOY_POD_NAMESPACE)%"`
- `k8s.pod.name: "%ENVIRONMENT(ENVOY_POD_NAME)%"`

Furthermore, when OTLP tracing is enabled on the same `EnvoyProxy`, Envoy automatically populates the
OTLP `LogRecord.trace_id` and `LogRecord.span_id` fields, which `OpenTelemetryLogHandler` extracts into
`LogMetadata.traceContext` (`traceId` and `otlpSpanId`) for direct log-to-trace correlation.

#### LAL Rule (`oap-server/server-starter/src/main/resources/lal/envoy-gateway.yaml`)

Enabled `envoy-gateway` in `log-analyzer.default.lalFiles` in `application.yml`. Left
`receiver-otel.default.otlpLogSearchableTags` at its existing default (`level,severity,ai_route_type`) so
non-gateway OTLP logs do not incur extra tag-indexing overhead; operators who want searchable tags and
autocomplete for `http.status_code` and `response.flag` can opt in via
`SW_OTEL_LOG_SEARCHABLE_TAG_KEYS=level,severity,ai_route_type,http.status_code,response.flag`.

To prevent storage bloat on high-throughput gateways while retaining diagnostic evidence, the implemented
LAL rule persists only **abnormal or slow requests** under rate-limited samplers:

1. **HTTP error responses** (`response_code < 100` or `>= 400`, including `0` when `protocol != "-"` because Envoy sent no HTTP response before disconnect/abort) — sampled up to `6000 rpm` per
   `(service, response_code)`.
2. **Envoy response flags or transport failures** (non-empty `response_flags` such as `UF`, `UO`, `UT`,
   `NR`, `RL`, `UH`, or non-empty `upstream_transport_failure_reason` /
   `connection_termination_details`) — sampled up to `6000 rpm` per `(service, response_flags)`. Failed
   TCP/TLS connections (`response_code == 0`, `protocol == "-"`) are kept without emitting a synthetic
   `http.status_code=0` tag.
3. **Slow HTTP requests** (`duration >= 1000` ms, excluding healthy TCP/TLS connections with `protocol == "-"`) — sampled up to `1800 rpm` per service.
4. **Unstructured text logs** (all five structured filter attributes empty `""`, e.g., a custom `format.text`) — sampled up to `1800 rpm` per service under `:unstructured` so logs are not silently dropped.
5. Routine fast `2xx`/`3xx` HTTP structured logs and healthy TCP/TLS logs (`response_code == 0`, `protocol == "-"`) with no Envoy failure flags are dropped at ingest.

```yaml
rules:
  - name: envoy-gateway-access-log
    layer: ENVOY_GATEWAY
    dsl: |
      filter {
        def status = tag("response_code")
        def proto = tag("protocol")
        def flags = tag("response_flags")
        def upFail = tag("upstream_transport_failure_reason")
        def termDetails = tag("connection_termination_details")
        def dur = tag("duration")
        def pod = tag("k8s.pod.name")
        def cluster = tag("upstream_cluster")
        def rawService = log.service

        if ((status != "" || flags != "" || upFail != "" || termDetails != "" || dur != "")
            && ((status == "0" && proto == "-") || status == "" || status == "-" || ((status as Integer) >= 100 && (status as Integer) < 400))
            && (flags == "" || flags == "-")
            && (upFail == "" || upFail == "-")
            && (termDetails == "" || termDetails == "-")
            && ((status == "0" && proto == "-") || dur == "" || dur == "-" || (dur as Long) < 1000)) {
          abort {}
        }

        extractor {
          if (rawService != null && rawService != "" && !rawService.startsWith("envoy-gateway::")) {
            service "envoy-gateway::" + rawService
          }
          if ((log.serviceInstance == null || log.serviceInstance == "")
              && pod != "" && pod != "-") {
            instance pod
          }
          if (cluster != "" && cluster != "-") {
            endpoint cluster
          }
          if (status != "" && status != "-" && !(status == "0" && proto == "-")) {
            tag 'http.status_code': status
          }
          if (flags != "" && flags != "-") {
            tag 'response.flag': flags
          }
        }

        sink {
          sampler {
            if (status == "" && flags == "" && upFail == "" && termDetails == "" && dur == "") {
              rateLimit("${log.service}:unstructured") {
                rpm 1800
              }
            } else if (flags != "" && flags != "-") {
              rateLimit("${log.service}:${flags}") {
                rpm 6000
              }
            } else if (!(status == "0" && proto == "-") && status != "" && status != "-" && ((status as Integer) < 100 || (status as Integer) >= 400)) {
              rateLimit("${log.service}:${status}") {
                rpm 6000
              }
            } else if (upFail != "" && upFail != "-") {
              rateLimit("${log.service}:failure") {
                rpm 6000
              }
            } else if (termDetails != "" && termDetails != "-") {
              rateLimit("${log.service}:failure") {
                rpm 6000
              }
            } else {
              rateLimit("${log.service}:slow") {
                rpm 1800
              }
            }
          }
        }
      }
```

### 5. OTLP Distributed Tracing Integration

Envoy Gateway's xDS translator (`internal/xds/translator/tracing.go` and `internal/gatewayapi/listener.go`)
automatically sets `spawn_upstream_span: true` on `HttpConnectionManager.Tracing` and defaults the OTLP
`service.name` to `<gateway-name>.<gateway-namespace>` (or `<gatewayclass>` when `mergeGateways: true`).
Leave `tracing.provider.serviceName` unset so this per-gateway default is preserved.

When `EnvoyProxy.spec.telemetry.tracing.provider.openTelemetry.resourceAttributes` sets
`service.layer: "OTLP_GENERAL"`, Envoy exports both the downstream `SERVER` span and the upstream `CLIENT`
span per request directly to OAP (`:11800`):

- SkyWalking's existing `tal/otlp-general.yaml` pairs the caller's `CLIENT` span with the gateway's
  `SERVER` span and the gateway's `CLIENT` span with the backend's `SERVER` span, rendering the real
  `caller -> <gateway>.<namespace> -> <backend>` topology without `gateways.yml`.
- Horizon UI's `envoy_gateway.json` binds its **OTLP Traces** tab to the native OTLP trace store
  (`"traces": { "sources": ["traceql-otlp"], "stores": { "traceql-otlp": { "serviceLayer": "OTLP_GENERAL" } } }`).
  Because `serviceLayer` only narrows the **Service** picker to `OTLP_GENERAL`, users find the current
  gateway there by picking its unprefixed `<gateway>.<namespace>` name (or `<gatewayclass>` when
  `mergeGateways: true`, without the `envoy-gateway::` prefix), or jump straight to a trace via the
  `↗ trace` link on any sampled access log row. Because `envoy_gateway.json` disables its own
  `topology` tab (`"topology": false`), Service Hierarchy navigation goes from the **OTLP Service
  (`OTLP_GENERAL`)** **Topology** view into **Envoy Gateway** (matching `OTLP_GENERAL -> ENVOY_GATEWAY`
  on `short-name`), and `getServiceHierarchy` exposes the same relationship via the API.

### 6. Horizon UI Layer Templates (`apache/skywalking-horizon-ui`)

Added two bundled layer templates (plus localized `.i18n.*.json` companions) under
`apps/bff/src/bundled_templates/layers/` in `apache/skywalking-horizon-ui`, both placed in
`group: "Gateways"`:

1. **`envoy_gateway.json` (`key: "ENVOY_GATEWAY"`, `alias: "Envoy Gateway"`)**:
   - `aliases`: `{ "services": "Gateways", "instances": "Proxies", "endpoints": "Clusters" }`.
   - `components`: `{ "service": true, "instances": true, "endpoints": true, "topology": false, "traces": true, "logs": true }`.
   - `log`: `{ "scope": "service", "type": "otlp" }`.
   - `traces`: `{ "sources": ["traceql-otlp"], "stores": { "traceql-otlp": { "serviceLayer": "OTLP_GENERAL" } } }`.
     `serviceLayer: "OTLP_GENERAL"` narrows the **OTLP Traces** tab **Service** picker to the
     `OTLP_GENERAL` layer, so all `OTLP_GENERAL` services appear in that dropdown. To filter traces for
     the current gateway, select the unprefixed `<gateway>.<namespace>` entry (or `<gatewayclass>` when
     `mergeGateways: true`) — matching the current `ENVOY_GATEWAY` service's `shortName` without the
     `envoy-gateway::` storage prefix (Envoy Gateway's default tracing `service.name`). Operators can also
     click `↗ trace` on any sampled access log row in the **Logs** tab to open that request's trace
     directly by `traceId` without using the picker. Because `"topology": false` on `envoy_gateway.json`,
     Service Hierarchy jump-links run from the **OTLP Service (`OTLP_GENERAL`)** **Topology** view into
     **Envoy Gateway** (`OTLP_GENERAL -> ENVOY_GATEWAY` matched on `short-name`), and are also available
     via `getServiceHierarchy`.
   - `layer-header`: Downstream HTTP RPS, Downstream Latency Avg, 5xx RPS, xDS Connected State.
   - `dashboards.service`: Overview KPIs (Live Proxies, xDS Connected State, Warming Clusters, Downstream
     HTTP RPS, 4xx/5xx RPS), Downstream HTTP/TCP traffic & P50–P99 latency & bandwidth, Upstream traffic &
     P50–P99 latency & retries/timeouts/connect failures, Rate-Limited requests, xDS CDS/LDS rejections,
     and TLS Certificate Remaining Days (`visibleWhen: mqe exists`).
   - `dashboards.instance`: Per-pod traffic, P50–P99 latency, active connections, Envoy allocated/heap
     memory, worker threads, uptime, and pod-level xDS connected state / warming clusters.
   - `dashboards.endpoint`: Per-cluster (`httproute/...` or `<ns>/<backend>`) RPS, 2xx/3xx/4xx/5xx breakdown,
     P50–P99 latency, active connections, bandwidth, healthy/degraded/total endpoints, active outlier
     ejections, retries/timeouts, and circuit-breaker overflows.
2. **`envoy_gateway_cp.json` (`key: "ENVOY_GATEWAY_CP"`, `alias: "Envoy Gateway Control Plane"`)**:
   - `aliases`: `{ "services": "Control Planes", "instances": "Controllers" }`.
   - `components`: `{ "service": true, "instances": true, "endpoints": false, "topology": false, "traces": false, "logs": false }`.
   - `layer-header`: xDS Snapshot Updates/s, Status Updates/s, Watchable Handled/s, Workqueue Depth.
   - `dashboards.service` & `dashboards.instance`: xDS Snapshot Create/Update/Publication rates (split by
     `full`/`fast`/`delete`), Proxy xDS NACK rate by `typeURL`, Fast-Path Endpoint Refresh P50–P99 latency &
     skips, Watchable Runner publish/subscribe throughput & P50–P99 duration & recovered panics, Gateway API
     Status Update throughput & P50–P99 latency by `kind`, K8s Resource Apply/Delete throughput & P50–P99
     latency by `kind`, Reconcile Debounce pending batch size & delay percentiles, Wasm remote fetch & cache
     hit rate (`visibleWhen: mqe exists`), and controller Go runtime / CPU / RSS / workqueue / K8s REST
     client latency widgets.

### 7. E2E Testing and Configuration Sync

1. Added an OAP E2E test suite under `test/e2e-v2/cases/envoy-gateway/` verifying:
   - `ENVOY_GATEWAY_CP` service and instance metrics via OpenTelemetry Collector scrape (`swctl service ls --layer ENVOY_GATEWAY_CP`
     and `swctl metrics exec` assertions).
   - `ENVOY_GATEWAY` service, multi-pod proxy instances (`replicas: 2`), and endpoint (`httproute/...`,
     `tcproute/.../rule/-1`) metrics, local (`<namespace>/<gateway>`) and internal cluster exclusion,
     rate-limiting/TCP metrics, and LAL abnormal access log persistence + healthy HTTP `200` and TCP
     `status=0, protocol="-"` log dropping.
   - Service Hierarchy linkage between `OTLP_GENERAL` and `ENVOY_GATEWAY` (plus `ENVOY_GATEWAY` / `ENVOY_GATEWAY_CP` to `K8S_SERVICE` and `ENVOY_AI_GATEWAY` rules verified by `HierarchyRuleExecutionTest` and `EnvoyGatewayMonitoringRulesTest`).
2. Synced default `application.yml` additions (`envoy-gateway/*` in `enabledOtelMetricsRules` and
   `envoy-gateway` in `lalFiles`) to `test/e2e-v2/cases/storage/expected/config-dump.yml`.
   `receiver-otel.default.otlpLogSearchableTags` remains unchanged.

## Imported Dependencies libs and their licenses.

No new dependencies. All metrics, access logs, and traces are ingested through SkyWalking's existing
`receiver-otel` module and analyzed by the built-in MAL, LAL, and TAL engines.

## Compatibility

- **Protocols and Storage:** Fully additive. No changes to query protocols, OTLP wire protocols, or storage
  schemas; `Layer` ordinals `58` (`ENVOY_GATEWAY_CP`) and `59` (`ENVOY_GATEWAY`) allocate unused slots in
  the built-in `[0, 9999]` tier.
- **Existing Integrations:** `Layer.MESH`, `Layer.MESH_CP`, `Layer.MESH_DP`, and `Layer.ENVOY_AI_GATEWAY`
  remain untouched. All new MAL rules are scoped by `job_name == 'envoy-gateway-controlplane'` or
  `job_name == 'envoy-gateway-proxy'`, and the new LAL rule is scoped to `layer: ENVOY_GATEWAY`.
- **OTLP Log Tag Indexing:** `receiver-otel.default.otlpLogSearchableTags` keeps its existing default
  (`level,severity,ai_route_type`), so non-gateway OTLP logs incur no additional indexing cost. Operators
  who want indexed search and autocomplete for gateway `http.status_code` and `response.flag` tags can
  opt in with `SW_OTEL_LOG_SEARCHABLE_TAG_KEYS=level,severity,ai_route_type,http.status_code,response.flag`.
- **GraalVM Native-Image Distribution:** All shipped MAL closures, LAL rules, and `hierarchy-definition.yml`
  auto-matching expressions use only compile-time whitelisted v2 DSL constructs, so the GraalVM precompiler
  compiles them into static bytecode at build time without reflection or runtime class generation.

## General usage docs

### Step 1: Configure OpenTelemetry Collector for Control-Plane and Data-Plane Metrics

Configure two Prometheus scrape jobs in the OpenTelemetry Collector — `envoy-gateway-controlplane` scraping
`envoy-gateway` pods on `:19001/metrics` and `envoy-gateway-proxy` scraping managed Envoy proxy pods on
`:19001/stats/prometheus` — and export OTLP metrics to SkyWalking OAP (`:11800`):

```yaml
receivers:
  prometheus:
    config:
      scrape_configs:
        - job_name: envoy-gateway-controlplane
          scrape_interval: 15s
          metrics_path: /metrics
          kubernetes_sd_configs:
            - role: pod
          relabel_configs:
            - source_labels: [__meta_kubernetes_pod_label_app_kubernetes_io_name, __meta_kubernetes_pod_label_control_plane]
              action: keep
              regex: gateway-helm;envoy-gateway
            - source_labels: [__meta_kubernetes_pod_container_port_number]
              action: keep
              regex: "19001"
            - source_labels: [__meta_kubernetes_pod_ip]
              target_label: __address__
              replacement: $1:19001
            - source_labels: [__meta_kubernetes_namespace]
              target_label: service_name
              replacement: envoy-gateway.$1
            - source_labels: [__meta_kubernetes_pod_name]
              target_label: service_instance_id

        - job_name: envoy-gateway-proxy
          scrape_interval: 15s
          metrics_path: /stats/prometheus
          kubernetes_sd_configs:
            - role: pod
          relabel_configs:
            - source_labels: [__meta_kubernetes_pod_label_app_kubernetes_io_component, __meta_kubernetes_pod_label_app_kubernetes_io_managed_by]
              action: keep
              regex: proxy;envoy-gateway
            - source_labels: [__meta_kubernetes_pod_container_name]
              action: keep
              regex: envoy
            - source_labels: [__meta_kubernetes_pod_container_port_number]
              action: keep
              regex: "19001"
            - source_labels: [__meta_kubernetes_pod_ip]
              target_label: __address__
              replacement: $1:19001
            - source_labels: [__meta_kubernetes_pod_label_gateway_envoyproxy_io_owning_gateway_name, __meta_kubernetes_pod_label_gateway_envoyproxy_io_owning_gateway_namespace]
              separator: .
              regex: (.+)\.(.+)
              target_label: service_name
              replacement: $1.$2
            - source_labels: [__meta_kubernetes_pod_label_gateway_envoyproxy_io_owning_gatewayclass]
              regex: (.+)
              target_label: service_name
              replacement: $1
            - source_labels: [__meta_kubernetes_pod_name]
              target_label: service_instance_id

processors:
  batch:

exporters:
  otlp_grpc/skywalking:
    endpoint: skywalking-oap.skywalking.svc.cluster.local:11800
    tls:
      insecure: true

service:
  pipelines:
    metrics:
      receivers: [prometheus]
      processors: [batch]
      exporters: [otlp_grpc/skywalking]
```

### Step 2: Configure Envoy Proxy OTLP Access Logs and Tracing (`EnvoyProxy` CRD)

Requires Envoy Gateway `>= v1.7.0` for `openTelemetry.resourceAttributes` on `accessLog` and `tracing`.

In the default mode (`mergeGateways: false`), attach a dedicated `EnvoyProxy` **per `Gateway`** via
`Gateway.spec.infrastructure.parametersRef`, setting that gateway's own `resourceAttributes.service.name`
to `<gateway>.<namespace>` on the `accessLog` sink. Envoy Gateway (`internal/gatewayapi/listener.go`)
derives a default per-gateway `service.name` for `tracing` only; for OTLP `accessLog`, it sends the static
`resourceAttributes` verbatim, so sharing one `EnvoyProxy` across multiple non-merged gateways on a
`GatewayClass` would collapse all their access logs into a single service. Attach `EnvoyProxy` at
`GatewayClass.spec.parametersRef` **only** when `mergeGateways: true` (setting `service.name` to
`<gatewayclass>`).

```yaml
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: my-gateway
  namespace: default
spec:
  gatewayClassName: eg
  infrastructure:
    parametersRef:
      group: gateway.envoyproxy.io
      kind: EnvoyProxy
      name: skywalking-telemetry
  listeners:
    - name: http
      protocol: HTTP
      port: 80
---
apiVersion: gateway.envoyproxy.io/v1alpha1
kind: EnvoyProxy
metadata:
  name: skywalking-telemetry
  namespace: default
spec:
  telemetry:
    accessLog:
      settings:
        - format:
            text: '[%START_TIME%] "%REQ(:METHOD)% %REQ(X-ENVOY-ORIGINAL-PATH?:PATH)% %PROTOCOL%" %RESPONSE_CODE% %RESPONSE_FLAGS% %DURATION%ms "%UPSTREAM_CLUSTER%"'
            json:
              method: "%REQ(:METHOD)%"
              x-envoy-origin-path: "%REQ(X-ENVOY-ORIGINAL-PATH?:PATH)%"
              protocol: "%PROTOCOL%"
              response_code: "%RESPONSE_CODE%"
              response_flags: "%RESPONSE_FLAGS%"
              response_code_details: "%RESPONSE_CODE_DETAILS%"
              connection_termination_details: "%CONNECTION_TERMINATION_DETAILS%"
              upstream_transport_failure_reason: "%UPSTREAM_TRANSPORT_FAILURE_REASON%"
              bytes_received: "%BYTES_RECEIVED%"
              bytes_sent: "%BYTES_SENT%"
              duration: "%DURATION%"
              x-envoy-upstream-service-time: "%RESP(X-ENVOY-UPSTREAM-SERVICE-TIME)%"
              x-request-id: "%REQ(X-REQUEST-ID)%"
              :authority: "%REQ(:AUTHORITY)%"
              upstream_host: "%UPSTREAM_HOST%"
              upstream_cluster: "%UPSTREAM_CLUSTER%"
              requested_server_name: "%REQUESTED_SERVER_NAME%"
              route_name: "%ROUTE_NAME%"
          sinks:
            - type: OpenTelemetry
              openTelemetry:
                backendRefs:
                  - name: skywalking-oap
                    namespace: skywalking
                    port: 11800
                resourceAttributes:
                  service.name: my-gateway.default
                  service.layer: ENVOY_GATEWAY
    tracing:
      samplingRate: 100
      provider:
        type: OpenTelemetry
        backendRefs:
          - name: skywalking-oap
            namespace: skywalking
            port: 11800
        openTelemetry:
          resourceAttributes:
            service.layer: OTLP_GENERAL
      customTags:
        k8s.pod.name:
          type: Environment
          environment:
            name: ENVOY_POD_NAME
```

Omit `tracing.provider.serviceName` so Envoy Gateway keeps its automatic `<gateway>.<namespace>` default
(or `<gatewayclass>` when `mergeGateways: true`), which matches the Collector's relabeled `service_name`
for metrics.

Note: If `EnvoyProxy` references `skywalking-oap` across namespaces, create a Gateway API `ReferenceGrant`
in the `skywalking` namespace permitting `EnvoyProxy` from the gateway namespace to reference the
`skywalking-oap` `Service`.

### Step 3: SkyWalking OAP Configuration

`envoy-gateway/*` MAL rules and the `envoy-gateway` LAL rule are enabled by default in `application.yml`:

```yaml
receiver-otel:
  selector: ${SW_OTEL_RECEIVER:default}
  default:
    enabledHandlers: ${SW_OTEL_RECEIVER_ENABLED_HANDLERS:"otlp-traces,otlp-metrics,otlp-logs"}
    otlpLogSearchableTags: ${SW_OTEL_LOG_SEARCHABLE_TAG_KEYS:level,severity,ai_route_type}
    enabledOtelMetricsRules: ${SW_OTEL_RECEIVER_ENABLED_OTEL_METRICS_RULES:"...,envoy-gateway/*"}

log-analyzer:
  selector: ${SW_LOG_ANALYZER:default}
  default:
    lalFiles: ${SW_LOG_LAL_FILES:"...,envoy-gateway,..."}
```

`otlpLogSearchableTags` keeps its existing default. To enable indexed search and autocomplete for gateway
access log tags, set
`SW_OTEL_LOG_SEARCHABLE_TAG_KEYS=level,severity,ai_route_type,http.status_code,response.flag`.
