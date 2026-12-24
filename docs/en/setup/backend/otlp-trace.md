# OpenTelemetry Trace Format

SkyWalking receives traces in OTLP format through the `otlp-traces` handler of the OpenTelemetry receiver.
The handler stores them in one of two ways, selected by `receiver-otel.default.otlpTraceStorage`:

| `otlpTraceStorage` | What is stored                                                                                                   | Query API                                                                                  |
|--------------------|------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------|
| `otlp` (default)   | The span as it arrived, with its resource and instrumentation scope, in the `otlp_span` record; only the resource's `service.layer` is set to the registered layer, `UNDEFINED` otherwise. | The TraceQL `/otlp` datasource, served to Grafana Tempo as native OTLP.                     |
| `zipkin`           | Spans converted to Zipkin v2 and handed to the Zipkin receiver, the only mode of earlier releases. Follows the [Zipkin Exporter](https://github.com/open-telemetry/opentelemetry-specification/blob/v1.63.0/specification/trace/sdk_exporters/zipkin.md#summary) conversion rules. | [Zipkin query API](./zipkin-trace.md#zipkin-query), Lens UI, and the TraceQL `/zipkin` datasource. |

Span listeners such as the GenAI analyzer run in both modes. In `otlp` mode they read the OTLP span directly
instead of its Zipkin conversion. [AI evaluation](ai-evaluation.md) samples a span through the `otlp-ai-evaluation`
TAL rule in `otlp` mode, for the services that set `service.layer=OTLP_GENERAL`, and through its span listener, on
the Zipkin conversion, in `zipkin` mode.

## Supported Protocols

Both **OTLP/gRPC** and **OTLP/HTTP** are supported for traces, logs, and metrics:

| Signal  | OTLP/gRPC (port 11800)       | OTLP/HTTP (port 12800)  |
|---------|------------------------------|-------------------------|
| Traces  | gRPC `TraceService/Export`    | `POST /v1/traces`       |
| Logs    | gRPC `LogsService/Export`     | `POST /v1/logs`         |
| Metrics | gRPC `MetricsService/Export`  | `POST /v1/metrics`      |

OTLP/HTTP supports both `application/x-protobuf` and `application/json` content types.

## Zipkin conversion mode

1. Make sure to enable the **otlp-traces** handler in the OTLP receiver of `application.yml`.
```yaml
receiver-otel:
  selector: default
  default:
    enabledHandlers: otlp-traces
    otlpTraceStorage: zipkin
```

2. Enable the Zipkin receiver and the Zipkin query in `application.yml`, they hold the storage and the query of the
   converted spans. The OAP refuses to start when `otlp-traces` runs in this mode with `receiver-zipkin` disabled.

3. Read [deploy Lens UI documentation](./zipkin-trace.md#lens-ui) to query the traces, or enable the
   TraceQL `/zipkin` datasource for Grafana, see [TraceQL Service](../../api/traceql-service.md).

The conversion is lossy, because the Zipkin v2 model is smaller than OTLP. What the Zipkin copy cannot keep:

- **Span kind.** Zipkin has `CLIENT`, `SERVER`, `PRODUCER` and `CONSUMER` only. An OTLP `SPAN_KIND_INTERNAL` span is
  stored without a kind and reads back as `SPAN_KIND_UNSPECIFIED`; the receiver adds a `span.kind=internal` tag so the
  information is searchable as an ordinary tag, but the TraceQL `kind` intrinsic cannot match it.
- **Attribute types.** Every attribute becomes a string tag, so an integer such as `http.response.status_code` reads
  back as `"200"`.
- **Events and links.** An event becomes a Zipkin annotation; when it carries attributes they are flattened into the
  annotation value as `name|{attributes}|droppedCount`. A link becomes an `otlp.link.<n>` tag holding the trace and
  span ids in decimal, the trace state and the flattened attributes.
- **Resource and instrumentation scope.** Resource attributes are merged into the span tags, and the scope name and
  version are kept as `otel.library.name` and `otel.library.version` tags.

Choose the [native OTLP mode](#native-otlp-mode) when any of these matters.

## Native OTLP mode

```yaml
receiver-otel:
  selector: default
  default:
    enabledHandlers: otlp-traces
    otlpTraceStorage: otlp
    otlpTraceSearchableTags: resource.deployment.environment.name,resource.deployment.environment,resource.service.namespace,resource.service.version,resource.k8s.namespace.name,resource.k8s.cluster.name,span.http.request.method,span.http.response.status_code,span.url.path,span.rpc.method,span.rpc.grpc.status_code,span.db.system.name,span.db.namespace,span.messaging.system,span.messaging.destination.name,span.peer.service
    otlpTracesListResultTags: span.http.request.method,span.http.response.status_code
    otlpTraceSampleRate: 10000
    otlpTraceMaxSpansPerSecond: 0

traceQL:
  selector: default
  default:
    enableDatasourceOTLP: true
    restContextPathOTLP: /otlp
```

The Zipkin receiver and query modules are not needed in this mode.

| Setting                      | Environment variable                 | Meaning                                                                                                                                                                              |
|------------------------------|--------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `otlpTraceStorage`           | `SW_OTEL_TRACE_STORAGE`              | `otlp`, the default, stores the native span. `zipkin` converts to Zipkin v2 as earlier releases did. Any other value fails the boot.                                               |
| `otlpTraceSearchableTags`    | `SW_OTEL_TRACE_SEARCHABLE_TAG_KEYS`  | Attribute keys offered by tag autocomplete (`/api/v2/search/tags`), each written with its TraceQL scope, `resource.<key>` or `span.<key>`, and listed under that scope; an entry without a scope fails the boot. List low-cardinality attributes only: every distinct value is stored once per day. Every resource and span attribute is indexed for equality search regardless of this list.                        |
| `otlpTracesListResultTags`   | `SW_TRACEQL_OTLP_TRACES_LIST_RESULT_TAGS` | Attribute keys that the compact copy of each stored span keeps besides the `otlpTraceSearchableTags` ones, each written with its TraceQL scope, `resource.<key>` or `span.<key>`; an entry without a scope fails the boot when the `otlp-traces` handler is enabled. Besides `data_binary`, the span exactly as received, `otlp_span` stores `span_compact`: the same single-span `ResourceSpans` with only the resource and span attributes this list or `otlpTraceSearchableTags` names, and without the span's events and links and its scope's attributes. The TraceQL trace list reads this copy and shows every attribute it kept, so it shows the `otlpTraceSearchableTags` attributes too, not only the ones listed here. |
| `otlpTraceSampleRate`        | `SW_OTEL_TRACE_SAMPLE_RATE`          | Head sampling by trace id, precision 1/10000. `10000` keeps every trace.                                                                                                              |
| `otlpTraceMaxSpansPerSecond` | `SW_OTEL_TRACE_MAX_SPANS_PER_SECOND` | Spans per second accepted before the receiver drops the rest. `0` means no limit. Dropped spans are counted in `spans_dropped_count` with `reason=rate_limited`, see [Self-observability](#self-observability). |

### Service name

The service name is taken from the resource attributes in this order: `service.name`, `faas.name`,
`k8s.deployment.name`, `process.executable.name`. The attributes themselves are not rewritten. A span whose resource
carries none of these keys is rejected and reported in the OTLP `partial_success` response, it is never stored as an
anonymous span.

### Service group

`otlpServiceGroupKeys` (`SW_OTEL_RECEIVER_OTLP_SERVICE_GROUP`) groups OTLP services in OAP's `group::name` convention,
the one `agent::` names follow, from a resource attribute. It lists attribute keys, comma separated, in order of
preference; the first key a resource carries a value for is the group, and the keys after it are not read:

```yaml
receiver-otel:
  default:
    otlpServiceGroupKeys: service.namespace,k8s.namespace.name
```

| Resource attributes | Service in OAP |
|---|---|
| `service.name=cart`, `service.namespace=opentelemetry-demo`, `k8s.namespace.name=otel-demo` | `opentelemetry-demo::cart` |
| `service.name=billing`, `k8s.namespace.name=finance` | `finance::billing` |
| `service.name=legacy` | `legacy` |

The grouped name is the service everywhere OAP names one: the [trace analysis](trace-analyzer.md), its metrics,
instances, endpoints and topology; the stored span, in both storage modes, so a TraceQL search names the service as
the layer does, `{resource.service.name="opentelemetry-demo::cart"}`; and the OTLP logs, which are filed under it.
The resource attributes are stored as sent, `service.name` and the grouping attribute among them, so
`{resource.service.namespace="opentelemetry-demo"}` still finds the group's traces; only `service.layer` is stored as
the registered layer it names, `UNDEFINED` otherwise, as the [service catalog](../../api/traceql-service.md) files it. A query names each span's
service by the grouped name: a search lists it as the span's `service.name`, and a trace fetched by id carries it as
its resource's `service.name`, the other resource attributes as sent. In the `zipkin` storage mode the stored service
is lower case, since Zipkin lowercases every service name, so a group value with capitals, `service.namespace=Shop`,
gives `Shop::cart` in the analysis and the logs but `shop::cart` in the stored span and the query; Kubernetes
namespace names are always lower case.

A caller that dials the host `cart` still reaches the grouped `cart`: the trace analyzer learns a network address alias
from the two spans of a call, keyed by the caller and the address it dialed, so `shop::frontend` dialing `cart:7070`
reaches `shop::cart` and `outlet::frontend` dialing the same `cart:7070` reaches `outlet::cart`, see [Address-named
peers](../../concepts-and-designs/tal-otlp.md#address-named-peers). No host is matched against service names or
Kubernetes DNS, so the group needs no particular relation to the namespace for this, and a callee is named only once
one of its caller's calls has been paired; the calls before then are drawn to the address-named node, which the
topology query folds onto the service once the row lands. To pin which TAL rules analyze the
spans, set their resource's `service.layer` to a registered layer name and declare TAL rules for that layer. Only
those rules run. An unknown layer name is logged and its spans are not
analyzed. See [Layer](../../concepts-and-designs/tal-otlp.md#layer). The group has no cluster part either: the namespace `shop` of two Kubernetes
clusters groups both clusters' `cart` as one `shop::cart`.

Pick an attribute that holds one low-cardinality value per service, such as `service.namespace`,
`deployment.environment.name` or `k8s.namespace.name`; a value that changes per pod or per request splits a service
into many, and a service whose spans carry the attribute only some of the time is split into its grouped and its
plain name. A `service.name` the SDK grouped already, `shop::cart`, is kept, and a value that holds `::` itself groups
nothing. Empty, the default, groups nothing.

### What is stored

Every span is stored as a single-span `ResourceSpans` message, so the query returns the exact resource,
instrumentation scope, attributes, events, links and status the SDK sent, except that each resource's `service.name`
is the service the span was stored under: grouped, and through the naming rules below. A few columns are extracted for
search: service name and instance (`service.instance.id`), instrumentation scope name, span name,
kind, status code, `peer.service`, start time and duration. The service, span and peer names go through the core
module's naming rules first, the length limits and the endpoint grouping rules SkyWalking applies to its own
services and endpoints, so a TraceQL `name` matches the grouped name while the stored span keeps the original. Every resource attribute is indexed as a
`resource.<key>=<value>` tag and every span attribute as a `span.<key>=<value>` tag, so a scoped TraceQL attribute
matches its own scope only and an unscoped `.<key>` matches either.

Beside the whole span, each span is stored a second time as `span_compact`: the same message with only the resource and
span attributes `otlpTracesListResultTags` or `otlpTraceSearchableTags` names, plus the resource's `service.layer`
that the receiver sets, and without the span's events and links and its scope's attributes. The TraceQL search reads this copy to build its trace list, see
[TraceQL Service](../../api/traceql-service.md#search-results), and so do the tag name and value lookups narrowed by a
`q` filter, see [Tag Names and Values](../../api/traceql-service.md#tag-names-and-values). The searchable keys are kept
so that a filtered lookup offers the keys the unfiltered one offers from autocomplete; as a result the trace list
shows them too. Opening a trace reads the whole span.

The BanyanDB storage keeps the spans in the `otlpTrace` group, see [BanyanDB TTL](../../banyandb/ttl.md)
for its default retention and [BanyanDB storage](./storages/banyandb.md) for the group settings.
The JDBC storages add an `otlp_span_tag` table for the tag index.

### Query

Point a Grafana Tempo datasource at `http://<oap-host>:3200/otlp`, see
[Use Grafana As The UI](./ui-grafana.md#tempo-data-source). The supported TraceQL subset and the HTTP API are
described in [TraceQL Service](../../api/traceql-service.md#otlp-native-trace).

For a large trace list, the [streaming query API](../../api/streaming-query.md#otlp-traces) returns the traces of the same
search one by one, while the storage finds them. It needs BanyanDB 0.13 or later, and works without the `traceQL` module.

The status module exposes the same queries with the execution trace for debugging under
`/debugging/query/otlp/api/search` and `/debugging/query/otlp/api/v2/trace`, see
[Status APIs](./admin-api/status.md).

## Analysis

Every accepted span also goes through the [Trace Analysis Language](../../concepts-and-designs/tal.md) rules for
[OpenTelemetry spans](../../concepts-and-designs/tal-otlp.md) of the `trace-analyzer` module, in both storage modes and before the head sampling and the rate limit above. The shipped
rule file analyzes the spans whose resource carries `service.layer=OTLP_GENERAL`, and registers their services under
that layer with their metrics, topology and slow statements; every other span is only stored. See [OpenTelemetry
Trace Analysis](trace-analyzer.md#enabling-the-analysis-for-an-application) for how an application enables it, the
settings, and what it produces.

## Self-observability

The `otlp-traces` handler reports these metrics on the OAP's [telemetry](backend-telemetry.md) endpoint, in both
storage modes. The [OAP self-observability](dashboards-so11y.md) MAL rules turn them into the `meter_oap_*` metrics
named in the last column.

Every metric counts spans, not export requests, as the OTLP log metrics count log records.

| Metric | Labels | Meaning | Meter |
|--------|--------|---------|-------|
| `trace_in_latency` | `protocol`: `otlp-grpc`, `otlp-http` | Latency of processing 1,000 spans, observed for each span as its own latency × 1,000, because one span takes microseconds, below the smallest histogram bucket. A span's latency covers the span listeners, the TAL rules, and storing it natively or converting it to Zipkin. Its count is the spans received from resources with a service name. Shared with the agent (`grpc`, `http`, `kafka`) and Zipkin (`zipkin-http`, `zipkin-kafka`) receivers, in the same per-span unit | `meter_oap_instance_trace_count`, `meter_oap_instance_trace_latency_percentile` (ms per 1,000 spans), by `protocol`; `meter_oap_otel_spans_received`, the two OTLP protocols summed |
| `otel_spans_rejected` | | Spans rejected because their resource names no service, see [Service name](#service-name) | `meter_oap_otel_spans_rejected` |
| `spans_dropped_count` | `protocol`: `otlp-grpc`, `otlp-http`; `reason` | Spans received but not stored, by reason, see below. Shared with the Zipkin (`zipkin-http`, `zipkin-kafka`) receiver | `meter_oap_instance_spans_dropped_count` by `protocol`, `meter_oap_instance_spans_dropped_by_reason` by `protocol` and `reason`; `meter_oap_otel_spans_dropped`, the two OTLP protocols summed |
| `trace_analysis_error_count` | `protocol`: `otlp-grpc`, `otlp-http` | Export requests that failed as a whole: an OTLP/HTTP body that does not parse, or an error that escaped the per-span handling. Shared with the agent (`grpc`) and Zipkin (`zipkin-http`, `zipkin-kafka`) receivers | `meter_oap_instance_trace_analysis_error_count` |

In Zipkin mode the Zipkin receiver stores the converted spans of an export request as one batch, after their
`trace_in_latency` observations, so the time spent storing them is not in the span latency.

The `reason` of a dropped span is one of:

- `sampled`: left out by the head sampling, `otlpTraceSampleRate` in native mode, the Zipkin receiver's `sampleRate`
  in Zipkin mode.
- `rate_limited`: over the spans per second limit, `otlpTraceMaxSpansPerSecond` in native mode, the Zipkin
  receiver's `maxSpansPerSecond` in Zipkin mode.
- `store_failed`: native mode, an error while storing the span.
- `process_failed`: an error in the span listeners or, in Zipkin mode, while converting or processing the span. Only
  that span is lost; the rest of the export request is processed.

A span that the span listeners or a TAL rule decide not to persist is not counted as dropped.
