# Streaming Query API

The streaming query API returns the rows of a query over HTTP while the storage finds them. Use it for large results, heavy
traces, logs that are still being written, and clients that must not hold a whole result in memory. For a small page the [GraphQL API](query-protocol.md),
or the [TraceQL search](traceql-service.md#otlp-native-trace) for OTLP traces, is as fast and remains the right choice.

It works the same over HTTP/1.1 and HTTP/2, with or without TLS, on the port that serves GraphQL: the core REST port
(default `12800`), or the port of the [query server](../setup/backend/backend-expose.md#query-server) when it has one.

## Traces

`POST /query/stream/traces` returns traces with their spans, the same as the GraphQL `queryTraces`.

```shell
curl -N -X POST http://127.0.0.1:12800/query/stream/traces -H 'Content-Type: application/json' -d '{
  "condition": {
    "queryDuration": {"start": "2026-12-23 0800", "end": "2026-12-23 0815", "step": "MINUTE"},
    "traceState": "ALL",
    "queryOrder": "BY_START_TIME",
    "paging": {"pageNum": 1, "pageSize": 1000}
  }
}'
```

`condition` is the GraphQL input `TraceQueryCondition`, with the same names, formats and required fields. It needs
`queryDuration`, `traceId`, or both. An unknown field is refused, so a misspelled one cannot widen the query unnoticed.

### Which storages stream

| Storage | `/query/stream/traces` | Instead, in GraphQL |
|---|---|---|
| BanyanDB since 0.13, which reports API version 0.12 or later | The traces, as the storage merges them. A slow client holds back the scans, and a client that disconnects stops them. | |
| Older BanyanDB | 501 | `queryTraces` |
| Elasticsearch, OpenSearch, JDBC | 501 | `queryBasicTraces` and `queryTrace` |

The last ones store segments and can only page by segments, so they have no query for whole traces.

### Check whether the stream is available

There is no separate call for this. Send the query, and choose the API by the status of the answer:

| Status | Why | What the client uses |
|---|---|---|
| 200 | OAP and the storage stream the query. | The stream. |
| 501 | The storage cannot stream it, see the table above. | GraphQL: `queryTraces` when `hasQueryTracesV2Support` is `true`, otherwise `queryBasicTraces` and `queryTrace`. |
| 404 | OAP is older than 11.2.0, or its `query-stream` module is off. | The same as for 501. |

OAP answers 501 before it queries the storage, so the attempt costs next to nothing. Any other status says nothing about
whether the stream is available, see [Errors](#errors). In particular, a request with an empty body gets 400 on every storage.

A client can remember the answer, but not forever. It changes when BanyanDB is upgraded: OAP reads the version when it connects,
so restart OAP after an upgrade from 0.12 or older.

## OTLP traces

`POST /query/stream/otlp-traces` returns the trace list of the TraceQL search, `GET /otlp/api/search`, for the OpenTelemetry
spans that OAP [stores natively](../setup/backend/otlp-trace.md#native-otlp-mode), which is the default. It finds nothing
when OAP converts the spans to Zipkin.

```shell
curl -N -X POST http://127.0.0.1:12800/query/stream/otlp-traces -H 'Content-Type: application/json' -d '{
  "condition": {
    "query": "{ resource.service.name = \"frontend\" && duration > 1s }",
    "queryDuration": {"start": "2026-12-23 0800", "end": "2026-12-23 0815", "step": "MINUTE"},
    "queryOrder": "BY_START_TIME",
    "limit": 1000,
    "spansPerSpanSet": 3
  }
}'
```

| Field of `condition` | Required | Meaning |
|---|---|---|
| `query` | no | A TraceQL expression, what `q` is in the search. It supports the [same fields](traceql-service.md#traceql-field-mapping), and an unsupported expression gets 400. Without it, every trace of the time range matches. |
| `queryDuration` | yes | The time range, in the format of GraphQL. With `"coldStage": true` it reads the cold stage of BanyanDB. |
| `queryOrder` | no | `BY_START_TIME`, the default, or `BY_DURATION`. The order is that of the spans, as in the storage: the trace with the newest or the longest span comes first. `durationMs` is the time of the whole trace, so it does not always descend. The search has the order `BY_START_TIME` only. |
| `limit` | yes | The most traces to return. TraceQL has no pages: after `LIMIT_REACHED`, use a larger limit or a shorter time range. |
| `spansPerSpanSet` | no | The most matching spans to list per trace, what `spss` is in the search. The default is 3. |

A row is one element of `traces` in the answer of the search, with these differences:

- `rootFound` is added. It tells whether the root span is among the spans that `serviceStats` counts, even when `spanSets` does
  not list it. As in the [search](traceql-service.md#search-results), a span that was stored without a compact copy is not among them. When
  `rootFound` is `false`, `rootServiceName` and `rootTraceName` are those of the first of these spans.
- A number or a boolean keeps its own type. The search renders it as text when another span of the answer has the attribute in
  another type, or does not have it. In both, arrays, maps and bytes are text, and so are `service.name`, `span.kind` and `status`,
  which always come from the span itself and not from an attribute of that name.
- A span has only its own attributes. The search adds an empty one for each attribute that only other spans of the trace have.

The search [leaves out](traceql-service.md#search-results) a trace that the storage found, but in which no single span matches
the whole expression. So does the stream, but the trace counts toward `limit`. A stream can therefore end with
`LIMIT_REACHED` after fewer rows than `limit`, and a larger limit can find only traces that are left out too.

The route streams on the [same storages](#which-storages-stream) as the native traces, and answers 501 on the others. A client that gets
501, or 404 from an older OAP, uses the TraceQL search, which every storage has. The search needs the `traceQL` module with its
[OTLP data source](traceql-service.md#otlp-native-trace), and so does `GET /otlp/api/v2/traces/{traceID}`, which opens a trace of
the list. The stream does not need the module.

## Pod logs

`POST /query/stream/pod-logs` returns the log of a container straight from Kubernetes. It is off unless
`SW_ENABLE_ON_DEMAND_POD_LOG` is `true`, and answers a plain 404 while it is off. See [On Demand Pod Logs](../setup/backend/on-demand-pod-log.md)
for the setup, and for what enabling it exposes.

```shell
curl -N -X POST http://127.0.0.1:12800/query/stream/pod-logs -H 'Content-Type: application/json' -d '{
  "condition": {
    "serviceInstanceId": "c2hvcA==.1_Y2FydC0w",
    "container": "app",
    "duration": {"start": "2026-12-23 0800", "end": "2026-12-23 0815", "step": "MINUTE"}
  },
  "follow": true
}'
```

`condition` is the GraphQL input `OndemandLogQueryCondition`. `serviceInstanceId`, `container` and `duration` are required.
`keywordsOfContent` and `excludingKeywordsOfContent` are regular expressions for the whole content, `[container] line`.
Use `.*` for any text. A repeated group, such as `(.|\s)*`, cannot match a long line, and the stream ends with an `error`.

| `follow` | The stream |
|---|---|
| `false`, the default | Returns the lines of `duration` and ends. |
| `true` | Returns the lines since the start of `duration`, then every new line as the container writes it. The end of `duration` is required, but does not end the stream. It ends when the container stops, when the client disconnects, or after `maxFollowTime`. |

It differs from the GraphQL `ondemandPodLogs` in these points: `timestamp` is in milliseconds and not in seconds, a line
keeps a tab that it starts with, as in a Java stack trace, there is no limit of 10,000 lines, and OAP does not hold the log
in memory. The stream stops exactly at the end of `duration`, while the GraphQL query also returns the lines of the second
that starts there. A very long line is cut into rows of about 1 MiB, and the regular expressions are applied to each of them.

A stream that follows counts toward `maxFollowStreams` for as long as it is open, and not toward `maxConcurrentStreams`.

Kubernetes returns what the node still has in the current log file of the container. Lines from before the last rotation of
the file are missing, in the GraphQL query too.

## Response

`200 OK` with `Content-Type: application/x-ndjson`: one JSON object per line, each with one member, whose name is the type
of the event.

```
{"header":{"source":"traces","incremental":true,"limit":1000,"idsMayRepeat":false,"retrievedTimeRange":{"startTime":1798012800000,"endTime":1798013760000},"progressIntervalMs":10000}}
{"trace":{"traceId":"a1b2","spans":[{"traceId":"a1b2","segmentId":"...","spanId":0,"...":"..."}]}}
{"progress":{"rows":1}}
{"trace":{"traceId":"c3d4","spans":[{"traceId":"c3d4","segmentId":"...","spanId":0,"...":"..."}]}}
{"trailer":{"rows":2,"completion":"EXHAUSTED"}}
```

| Event | Occurs | Members |
|---|---|---|
| `header` | once, first | `source`: the name in the route.<br/>`incremental`: whether the source streams the result, always `true` today.<br/>`limit`: the most rows the stream returns, absent when there is no limit.<br/>`idsMayRepeat`: whether a trace may be in more than one row, see below.<br/>`retrievedTimeRange`: the time range that was read, in milliseconds, absent for a stream that follows.<br/>`progressIntervalMs`: how often a `progress` line comes while there are no rows, in milliseconds. |
| `trace` | once per row of traces | `traceId`, and `spans` with the fields of the GraphQL type `Span`, in the order `queryTraces` returns them. |
| `otlpTrace` | once per row of OTLP traces | An element of `traces` in the answer of the TraceQL search, and `rootFound`, see [OTLP traces](#otlp-traces). |
| `log` | once per row of Pod logs | The fields of the GraphQL type `Log`. Only `timestamp`, `contentType` and `content` have a value. |
| `progress` | after the header, when no row came for `progressIntervalMs` | `rows`: the rows sent so far. |
| `trailer` | once, last, on success only | `rows`: the rows sent.<br/>`completion`: `EXHAUSTED` when every matching row was sent, `LIMIT_REACHED` when the query returned `limit` rows and there are more. A stream that follows ends with `SOURCE_ENDED` when the container stopped, or with `TIME_LIMIT` after `maxFollowTime`; open a new one to go on. |
| `error` | once, last, on failure only | The object described in [Errors](#errors). |

**The result is complete only when the trailer arrived.** A stream that ends with an `error` line, or with neither, returned
a part of the result.

**`LIMIT_REACHED` guarantees a next page, and `EXHAUSTED` that there is none**, at the time of the query. OAP reads one row
more than `limit` to know it, and does not send that row. A page that is full and also the last one ends with `EXHAUSTED`.
For OTLP traces, `LIMIT_REACHED` only says that the storage has more, because a trace can be [left out](#otlp-traces).

`idsMayRepeat` is `true` when the traces are read from more than one lifecycle stage of BanyanDB. A trace with segments in
two stages can then be in two rows, each with different spans, and the second can be on another page. An attached event is
left out when its span is in the other row. The GraphQL `queryTrace` returns such a trace complete. For an OTLP trace,
`GET /otlp/api/v2/traces/{traceID}` does. Of its rows, only the one with the root span has `rootFound` set to `true`, and the
`serviceStats` of the rows add up.

Ignore events and members you do not know. New ones may be added.

## Errors

A failure before the header has its own HTTP status and an `application/problem+json` body
([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)):

```json
{"type":"about:blank","title":"Bad Request","status":400,"detail":"unknown field condition.serviceID"}
```

| Status | When |
|---|---|
| 400 | The body is not valid JSON, has an unknown field or a value that is not valid, misses a required field, has a TraceQL expression that is not supported, or asks to follow traces. |
| 404 | Pod logs: the feature is off, the service instance does not exist or has no Pod, or the Pod or the container does not exist or has not started yet. |
| 429 | OAP already serves `maxConcurrentStreams` streams, or `maxFollowStreams` that follow. |
| 500 | The storage or Kubernetes failed, or the storage refused the query. BanyanDB reads the first 100,000 rows of a query, and the row that OAP reads after the page has to be one of them. |
| 501 | The storage cannot stream the query, see [which storages stream](#which-storages-stream). |
| 503 | The query took longer than `timeout`, or Kubernetes did not answer in time. |

After the header, when the status is already sent, the same object is the `error` line.

## Slow clients and proxies

OAP asks the storage for more rows only after the client has taken the ones before, except for the last write.
For a slow client OAP holds one or two messages of the storage and what the connections buffer, never the whole result. A
message has up to 256 traces or about 2 MiB, or one trace when that is larger. A client that disconnects stops the stream
and the storage. For Pod logs both reach Kubernetes. The time a client takes counts toward `timeout`.

A proxy between the client and OAP must not buffer the response. OAP sends `X-Accel-Buffering: no`, which turns the buffer
of nginx off. The read timeout of the proxy must be longer than `timeout`: nothing is sent before the header. A stream that
follows needs more than `progressInterval` once the header has arrived. Before it, OAP looks up the service instance and waits
for the answer of Kubernetes, for 10 seconds at most unless `KUBERNETES_REQUEST_TIMEOUT`, in milliseconds, is set in the
environment of OAP.

## Settings

```yaml
query-stream:
  selector: ${SW_QUERY_STREAM:default}
  default:
    maxConcurrentStreams: ${SW_QUERY_STREAM_MAX_CONCURRENT_STREAMS:50}
    timeout: ${SW_QUERY_STREAM_TIMEOUT:60}
    progressInterval: ${SW_QUERY_STREAM_PROGRESS_INTERVAL:10}
    maxFollowStreams: ${SW_QUERY_STREAM_MAX_FOLLOW_STREAMS:50}
    maxFollowTime: ${SW_QUERY_STREAM_MAX_FOLLOW_TIME:1800}
    enableOnDemandPodLog: ${SW_ENABLE_ON_DEMAND_POD_LOG:false}
```

See the [configuration vocabulary](../setup/backend/configuration-vocabulary.md) for each setting.
`SW_QUERY_STREAM=-` turns the API off.
