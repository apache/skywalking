# Envoy Gateway Monitoring

[Envoy Gateway](https://gateway.envoyproxy.io/) manages Envoy Proxy fleets implementing the Kubernetes Gateway API.
SkyWalking monitors both planes through `receiver-otel` without requiring changes to Envoy Gateway itself:

- **Control Plane (`Layer.ENVOY_GATEWAY_CP`)**: observes `envoy-gateway` controller deployments and pods (xDS snapshot
  creations/updates/publications, NACKs, endpoint refreshes, `watchable` runner queues, CRD status updates, Kubernetes
  resource reconciliation, debounce batches, Wasm cache, and Go runtime/process/workqueue/Kubernetes client metrics).
- **Data Plane (`Layer.ENVOY_GATEWAY`)**: observes managed Envoy Proxy fleets per `Gateway` service, per proxy pod
  instance, and per xDS upstream cluster endpoint (`envoy_cluster_name`), together with sampled OTLP access logs and
  distributed traces.

## Data Flow

- **Metrics (Control Plane + Data Plane)**: An OpenTelemetry Collector scrapes `envoy-gateway` pods on
  `:19001/metrics` (`job_name=envoy-gateway-controlplane`) and managed Envoy Proxy pods on `:19001/stats/prometheus`
  (`job_name=envoy-gateway-proxy`), then exports them over OTLP gRPC to SkyWalking OAP (`:11800`). Scraping
  `:19001/metrics` gives full coverage of both Envoy Gateway controller metrics and Go runtime (`go_*`), process
  (`process_*`), `workqueue_*`, and `rest_client_*` metrics.
- **Access Logs and Distributed Traces**: The `EnvoyProxy` CRD configures Envoy's native OpenTelemetry `accessLog`
  (`service.layer=ENVOY_GATEWAY`) and `tracing` (`service.layer=OTLP_GENERAL`) sinks to push directly to SkyWalking OAP
  (`:11800`).

The bundled rules (`envoy-gateway/*` in `receiver-otel.default.enabledOtelMetricsRules` and `envoy-gateway` in
`log-analyzer.default.lalFiles`) are enabled by default in `application.yml`. The global
`receiver-otel.default.otlpLogSearchableTags` default is left unchanged (`level,severity,ai_route_type`); see
[Step 3](#step-3-skywalking-oap-configuration) to opt into indexing `http.status_code` and `response.flag`.

## Step 1: Configure OpenTelemetry Collector for Control-Plane and Data-Plane Metrics

Configure two Prometheus scrape jobs in the OpenTelemetry Collector — `envoy-gateway-controlplane` scraping
`envoy-gateway` pods on `:19001/metrics` and `envoy-gateway-proxy` scraping managed Envoy Proxy pods on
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

## Step 2: Configure Envoy Proxy OTLP Access Logs and Tracing (`EnvoyProxy` CRD)

Requires Envoy Gateway `>= v1.7.0` for `openTelemetry.resourceAttributes` on `accessLog` and `tracing`.

Attach an `EnvoyProxy` resource per `Gateway` via `Gateway.spec.infrastructure.parametersRef` (attach it to
`GatewayClass.spec.parametersRef` only when `mergeGateways: true`). The `accessLog` sink emits static
`resourceAttributes` so each `Gateway` needs its own `service.name`, whereas `tracing` automatically derives a
default `service.name` of `<gateway>.<namespace>` (or `<gatewayclass>` when `mergeGateways: true`) in Envoy Gateway
(`internal/gatewayapi/listener.go`), so `tracing.provider.serviceName` should be omitted:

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

Note: If `EnvoyProxy` references `skywalking-oap` across namespaces, create a Gateway API `ReferenceGrant` in the
`skywalking` namespace permitting `EnvoyProxy` from the gateway namespace to reference the `skywalking-oap` `Service`.

## Step 3: SkyWalking OAP Configuration

`envoy-gateway/*` MAL rules and the `envoy-gateway` LAL rule are enabled by default in `application.yml`.
The global `otlpLogSearchableTags` default stays unchanged (`level,severity,ai_route_type`) to avoid extra indexing
cost for deployments not running Envoy Gateway. To enable tag filtering and autocomplete on `http.status_code` and
`response.flag` for sampled Envoy Gateway access logs, set `SW_OTEL_LOG_SEARCHABLE_TAG_KEYS` explicitly:

```yaml
receiver-otel:
  selector: ${SW_OTEL_RECEIVER:default}
  default:
    enabledHandlers: ${SW_OTEL_RECEIVER_ENABLED_HANDLERS:"otlp-traces,otlp-metrics,otlp-logs"}
    enabledOtelMetricsRules: ${SW_OTEL_RECEIVER_ENABLED_OTEL_METRICS_RULES:"...,envoy-gateway/*,..."}
    # Optional: override via SW_OTEL_LOG_SEARCHABLE_TAG_KEYS=level,severity,ai_route_type,http.status_code,response.flag
    otlpLogSearchableTags: ${SW_OTEL_LOG_SEARCHABLE_TAG_KEYS:level,severity,ai_route_type}

log-analyzer:
  selector: ${SW_LOG_ANALYZER:default}
  default:
    lalFiles: ${SW_LOG_LAL_FILES:"...,envoy-gateway,..."}
```

## Entity Model

| Layer | Entity | Source | Example |
|---|---|---|---|
| `ENVOY_GATEWAY_CP` | `Service` | `service_name` | `envoy-gateway.envoy-gateway-system` |
| `ENVOY_GATEWAY_CP` | `ServiceInstance` | `service_instance_id` | `envoy-gateway-6b8d7f9c4-x9k2p` |
| `ENVOY_GATEWAY` | `Service` | `service_name` (prefixed with `envoy-gateway::` at ingest) | `envoy-gateway::my-gateway.default` |
| `ENVOY_GATEWAY` | `ServiceInstance` | `service_instance_id` (or `k8s.pod.name` in access logs) | `envoy-default-my-gateway-64f87c9d-7lm2q` |
| `ENVOY_GATEWAY` | `Endpoint` | `envoy_cluster_name` | `httproute/default/backend/rule/0` |

Data-plane rules exclude internal HTTP Connection Manager prefixes (`admin|eg-stats-http|eg-ready-http`), internal
listener addresses on ports `19001` and `19003` (`.*_(19001|19003)` on `downstream_cx_active`), internal clusters
(`xds_cluster|prometheus_stats|wasm_cluster|ratelimit_cluster|EmptyCluster|sds_.*|otel_metric_sink_.*|metrics_otel_.*|accesslog_.*|tracing|tracing/.*`),
and the gateway's own zone-aware local cluster (`<namespace>/<gateway>` in default mode, or `<gatewayclass>` when
`mergeGateways: true`, compared dynamically against `service_name` so real `mergeBackends` clusters of the same
`<namespace>/<name>` shape are preserved).

> **Note on route names containing dots (`.`):** Envoy's default Prometheus stats tag extraction splits cluster stat
> names on `.` (e.g. `^cluster\.((.+?)\.)`). A `HTTPRoute` or `TCPRoute` name containing a literal `.` breaks that
> extraction, so its `envoy_cluster_*` metrics lose the full cluster name and do not match the expected endpoint.
> Avoid dots in Gateway API route names when you want per-route upstream metrics.

## Metric Catalog

> **Multi-pod queries:** Metrics that retain `service_instance_id` for cumulative counter safety store one series per
> pod. When writing custom MQE queries for a service-wide or endpoint-wide total across pods, wrap the metric with
> `aggregate_labels(<metric>, sum)` (applies to Control Plane, Data Plane Service, and Data Plane Endpoint sections).

### Control Plane (`ENVOY_GATEWAY_CP`)

Prefix: `meter_envoy_gw_cp_sv_` (service) and `meter_envoy_gw_cp_ins_` (instance). Durations are converted from seconds
to milliseconds.

> **Version note:** On Envoy Gateway `v1.10.1`, the following three `xds_*` metrics do not exist yet and require a
> release after `v1.10.1`: `xds_snapshot_publications_total` (`xds_snapshot_publish_rate`),
> `xds_endpoint_refresh_duration_seconds` (`xds_endpoint_refresh_latency_percentile`), and
> `xds_endpoint_refresh_skipped_total` (`xds_endpoint_refresh_skipped_rate`).

| Metric Suffix | Unit | Description |
|---|---|---|
| `xds_snapshot_create_rate` | ops/s | xDS snapshot creations/s by `status` |
| `xds_snapshot_update_rate` | ops/s | xDS snapshot updates/s by `status` (`nodeID` stripped) |
| `xds_snapshot_publish_rate` | ops/s | xDS snapshot publications/s by `path` and `status` |
| `xds_nack_rate` | ops/min | Proxy xDS NACK rejections/min by `typeURL` (`nodeID` stripped) |
| `xds_endpoint_refresh_latency_percentile` | ms | Endpoint fast-path refresh duration percentiles (P50/P75/P90/P95/P99) |
| `xds_endpoint_refresh_skipped_rate` | ops/min | Skipped endpoint fast-path refreshes/min by `path` and `reason` |
| `watchable_subscribe_rate` | ops/s | Watchable items handled/s by `runner` and `status` |
| `watchable_publish_rate` | ops/s | Watchable items published/s by `runner` |
| `watchable_subscribe_latency_percentile` | ms | Watchable handling latency percentiles (P50/P75/P90/P95/P99) |
| `watchable_panics_rate` | count/min | Recovered panics/min in watchable queues |
| `status_update_rate` | ops/s | Gateway API CRD status updates/s by `kind` and `status` |
| `status_update_latency_percentile` | ms | CRD status update latency percentiles (P50/P75/P90/P95/P99) |
| `resource_apply_rate` | ops/s | Managed K8s resource applies/s by `kind` and `status` (`name` stripped) |
| `resource_apply_latency_percentile` | ms | Managed K8s resource apply latency percentiles (P50/P75/P90/P95/P99) |
| `resource_delete_rate` | ops/s | Managed K8s resource deletes/s by `kind` and `status` (`name` stripped) |
| `reconcile_debounce_pending` | count | Pending enqueue count per flushed debounce batch (service uses `MAX` for leader-elected HA) |
| `reconcile_debounce_delay_percentile` | ms | Debounce hold delay percentiles (P50/P90/P99) |
| `wasm_cache_entries` | count | Cached remote Wasm modules |
| `wasm_remote_fetch_rate` | ops/min | Remote Wasm fetches/min by `status` |
| `wasm_cache_lookup_rate` | ops/min | Wasm cache lookups/min by `hit` |
| `cpu_usage` | % | Controller CPU usage percentage |
| `resident_memory` | bytes | Controller resident memory |
| `go_heap_inuse` | bytes | Go heap memory in use |
| `go_goroutines` | count | Active goroutines |
| `workqueue_depth` | count | Controller-runtime workqueue depth by `name` |
| `k8s_client_latency_avg` | ms | Kubernetes API client average request latency |

### Data Plane Service & Instance (`ENVOY_GATEWAY`)

Prefix: `meter_envoy_gw_sv_` (service) and `meter_envoy_gw_ins_` (instance). Envoy duration histograms are in
milliseconds and use `histogram('le', TimeUnit.MILLISECONDS)`.

| Metric Suffix | Unit | Description |
|---|---|---|
| `downstream_http_rps` | req/s | Downstream HTTP/gRPC requests/s |
| `downstream_http_status_rps` | req/s | Downstream HTTP responses/s by `envoy_response_code_class` |
| `downstream_http_latency_avg` | ms | Average downstream HTTP request duration |
| `downstream_http_latency_percentile` | ms | Downstream HTTP latency percentiles (P50/P75/P90/P95/P99) |
| `downstream_http_cx_active` | count | Active downstream HTTP connections |
| `downstream_cx_active` | count | Total active downstream listener connections |
| `downstream_http_rx_bytes_rate` | bytes/s | Downstream HTTP ingress bandwidth |
| `downstream_http_tx_bytes_rate` | bytes/s | Downstream HTTP egress bandwidth |
| `downstream_tcp_cx_rate` | conn/s | New downstream TCP connections/s |
| `downstream_tcp_rx_bytes_rate` | bytes/s | Downstream TCP ingress bandwidth |
| `downstream_tcp_tx_bytes_rate` | bytes/s | Downstream TCP egress bandwidth |
| `upstream_rq_rps` | req/s | Upstream requests/s across non-internal clusters |
| `upstream_rq_status_rps` | req/s | Upstream responses/s by `envoy_response_code_class` |
| `upstream_latency_percentile` | ms | Upstream latency percentiles (P50/P75/P90/P95/P99) |
| `upstream_cx_active` | count | Active upstream connections |
| `upstream_rq_timeout_rate` | req/min | Upstream request timeouts/min |
| `upstream_rq_retry_rate` | req/min | Upstream retries/min |
| `upstream_cx_connect_fail_rate` | conn/min | Upstream connection failures/min |
| `ratelimit_limited_rate` | req/min | Rate-limited requests/min (local + global) |
| `xds_connected_state` | state | Proxy xDS connection state (`1` = connected, `0` = disconnected) |
| `warming_clusters` | count | Clusters currently warming |
| `xds_update_rejected_rate` | ops/min | CDS/LDS xDS updates rejected/min |
| `tls_cert_expire_remaining_days` | days | Days remaining until the earliest TLS certificate expires |
| `server_live` | state | Envoy server live gauge |
| `server_uptime` *(instance only)* | s | Envoy process uptime in seconds |
| `memory_allocated` *(instance only)* | bytes | Envoy allocated memory |
| `memory_heap_size` *(instance only)* | bytes | Envoy heap size |
| `worker_threads` *(instance only)* | count | Configured Envoy worker threads |

### Data Plane Endpoint (`ENVOY_GATEWAY`)

Prefix: `meter_envoy_gw_ep_` (per `envoy_cluster_name`).

| Metric Suffix | Unit | Description |
|---|---|---|
| `upstream_rq_rps` | req/s | Requests/s to the cluster |
| `upstream_rq_status_rps` | req/s | Responses/s by `envoy_response_code_class` |
| `upstream_latency_avg` | ms | Average upstream request latency |
| `upstream_latency_percentile` | ms | Upstream latency percentiles (P50/P75/P90/P95/P99) |
| `upstream_cx_active` | count | Active upstream connections |
| `upstream_rx_bytes_rate` | bytes/s | Upstream ingress bandwidth |
| `upstream_tx_bytes_rate` | bytes/s | Upstream egress bandwidth |
| `membership_total` | count | Total upstream endpoints in the cluster (`AVG` across proxy pods) |
| `membership_healthy` | count | Healthy upstream endpoints (`MIN` across proxy pods to surface partial outages) |
| `membership_degraded` | count | Degraded upstream endpoints (`MAX` across proxy pods) |
| `outlier_ejections_active` | count | Currently ejected upstream endpoints (`MAX` across proxy pods) |
| `circuit_breaker_overflow_rate` | count/min | Circuit-breaker connection and pending-request overflows/min |
| `upstream_rq_timeout_rate` | req/min | Upstream request timeouts/min |
| `upstream_rq_retry_rate` | req/min | Upstream retries/min |

## Access Log Sampling

The shipped `lal/envoy-gateway.yaml` rule processes OTLP access logs under `layer: ENVOY_GATEWAY`:

- Fast `2xx`/`3xx` HTTP responses and healthy TCP/TLS connections (`response_code == 0` and `protocol == "-"`) with
  structured attributes and without Envoy response flags or transport/termination failure attributes are dropped.
- Abnormal HTTP requests (`response_code < 100` or `>= 400`, including `0` when `protocol != "-"` because no HTTP
  response was sent), non-empty `response_flags` other than `-`, `upstream_transport_failure_reason`, or
  `connection_termination_details` are persisted with a `6000 rpm` rate limit. Failed TCP/TLS connections with
  `response_code == 0` and `protocol == "-"` are kept without extracting a synthetic `http.status_code=0` tag.
- Slow HTTP requests (`duration >= 1000` ms, excluding healthy TCP/TLS connections with `protocol == "-"`) are
  persisted with an `1800 rpm` rate limit.
- Unstructured text logs missing all five structured filter attributes are preserved with an `1800 rpm` rate limit under `:unstructured` so custom text-only formats are not silently dropped.
- When `log.service` lacks the `envoy-gateway::` prefix, it is prefixed to isolate `ENVOY_GATEWAY` from `OTLP_GENERAL` under the same `shortName`.
- When `log.serviceInstance` is absent, `k8s.pod.name` populates `instance`.
- `endpoint` is populated only from non-empty `upstream_cluster` (other than `-`). `route_name` stays in the raw log tags.
- `http.status_code` and `response.flag` are extracted onto the sampled log tags; set
  `SW_OTEL_LOG_SEARCHABLE_TAG_KEYS=level,severity,ai_route_type,http.status_code,response.flag` to index them for
  search and tag autocomplete.

## OTLP Trace & Service Hierarchy Correlation

When `EnvoyProxy` exports OTLP traces with `service.layer: OTLP_GENERAL`, `tal/otlp-general.yaml` constructs the
`caller -> <gateway>.<namespace> -> <backend>` topology. Both `LogRecord.trace_id` and `LogRecord.span_id` emitted by
Envoy's OTLP access logger are stored by `receiver-otel` for log-to-trace correlation.

In Horizon UI, the **OTLP Traces** tab lists all services under `serviceLayer: OTLP_GENERAL`. Inside
`Envoy Gateway`, select `<gateway>.<namespace>` (without the `envoy-gateway::` prefix, or `<gatewayclass>` when
`mergeGateways: true`, matching Envoy Gateway's default tracing `service.name`) in the **Service** selector, or click
the trace link (`↗ trace`) on any sampled access log in **Logs**. From `OTLP_GENERAL`'s **Topology** view, use
Service Hierarchy on the `<gateway>.<namespace>` node to jump into `Envoy Gateway`.

`hierarchy-definition.yml` connects the layers automatically:

- `OTLP_GENERAL` (level 3) -> `ENVOY_GATEWAY` (level 2, `short-name`)
- `ENVOY_AI_GATEWAY` (level 3) -> `ENVOY_GATEWAY` (level 2, `lower-short-name-remove-ns`) and `K8S_SERVICE` (level 0, `lower-short-name-remove-ns`)
- `ENVOY_GATEWAY` (level 2) -> `K8S_SERVICE` (level 0, `short-name`):
  - In `GatewayNamespace` deploy mode (`provider.kubernetes.deploy.type: GatewayNamespace`), the proxy Kubernetes
    `Service` is created in the `Gateway`'s namespace and named `<gateway>` (`<gateway>.<namespace>`), so it
    matches `ENVOY_GATEWAY` automatically out of the box.
  - In the default `ControllerNamespace` deploy mode, the proxy Kubernetes `Service` is created in the controller
    namespace and named `envoy-<namespace>-<gateway>-<hash>`, which does not match by default; it matches only when
    the `Gateway` itself also lives in the controller namespace and `EnvoyProxy.spec.provider.kubernetes.envoyService.name`
    is set to `<gateway>`.
- `ENVOY_GATEWAY_CP` (level 2) -> `K8S_SERVICE` (level 0, `short-name`)
