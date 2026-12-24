# SWIP-18 Streaming Query API for Traces, Logs and On-Demand Pod Logs

## Motivation

Every native query answers with one document. The storage collects the whole result, OAP holds it, converts it and
serializes it, and the client sees the first row only after the last one was read. That has three costs:

- **Memory and size limits.** OAP holds a complete result several times over: as the storage response, as query types and
  as JSON. A result past 50 MiB, the largest message the BanyanDB client accepts, fails instead of being returned.
- **Wasted work.** A user who closes the page or changes a condition leaves the storage and OAP finishing a result that
  nobody reads.
- **Polling where data is live.** On-demand Pod logs are a live source, but the UI has to poll them. Each poll makes OAP
  read the container's log for the whole window into one string, sort it, and keep the oldest 10,000 matching lines.

BanyanDB 0.13 adds `StreamQuery`, a server-streaming query that returns rows as they are merged, holds its scans back for a
slow reader and stops them when the reader leaves. It is implemented for the trace model
([apache/skywalking#14296](https://github.com/apache/skywalking/issues/14296)) and planned for the stream model, which
holds the logs ([apache/skywalking#14297](https://github.com/apache/skywalking/issues/14297)). The Kubernetes API follows a
container's log over one open response. OAP has no query API that can pass either of them on.

This proposal adds one streaming query contract over HTTP that every source shares, so a client implements the protocol
once and OAP has one implementation of flow control, cancellation, limits and errors.

### What streaming does and does not improve

BanyanDB's [trace benchmark](https://github.com/apache/skywalking-banyandb/blob/main/docs/design/0.13.0/streaming-api/trace-benchmark.md)
measured the storage hop alone. Through BydbQL, a scan of 100,000 spans returned its first result after 38 ms instead of
336 ms and completed in half the time, and larger scans completed where the unary query failed. A page of 100 traces did not
get faster: its first result was 4% to 9% slower at 100,000 and 1,000,000 spans.

So streaming is for large results, heavy traces, live sources, bounded memory and early cancellation. The GraphQL queries
stay, and remain the right choice for a small page.

## Architecture Graph

```
 client                      OAP                                            source
┌────────┐ POST condition  ┌──────────────────────────────────────┐
│ UI     │────────────────►│ query-stream module                  │
│ CLI    │                 │  one route per source                │
│ script │ NDJSON lines    │   traces ──► TraceQueryService ──────┼─► BanyanDB
│        │◄────────────────│   otlp-traces ► OTLP trace query ────┼─► BanyanDB
└────────┘ HTTP/1.1 or     │   logs ────► LogQueryService ────────┼─► BanyanDB
           HTTP/2          │   pod-logs ► Kubernetes client ──────┼─► Kubernetes API, log follow
                           │                                      │
                           │  shared: events, flow control,       │
                           │  cancellation, limits, errors        │
                           └──────────────────────────────────────┘
        ◄──────── a slow reader holds every hop back ────────
        ──────── a closed connection cancels every hop ─────►
```

## Proposed Changes

### Routes

| Route | Condition | Row event | Follow |
|---|---|---|---|
| `POST /query/stream/traces` | `TraceQueryCondition` | `trace` | no |
| `POST /query/stream/otlp-traces` | [a TraceQL expression](#otlp-traces) | `otlpTrace` | no |
| `POST /query/stream/logs` | `LogQueryCondition` | `log` | no |
| `POST /query/stream/pod-logs` | `OndemandLogQueryCondition` | `log` | yes |

The routes are served where the other native query APIs are, the `query-server` port or the core REST port. They belong to
a new module, `query-stream`, and not to the GraphQL provider: they share no protocol with it, and either can be removed
without the other.

`traces` is the streaming form of the GraphQL `queryTraces`, the Trace V2 query, and is served by the storages that have that
query. [Sources that cannot stream](#sources-that-cannot-stream) lists what each storage does.

### Request

The body is JSON:

```json
{
  "condition": {
    "queryDuration": {"start": "2026-12-23 0800", "end": "2026-12-23 0815", "step": "MINUTE"},
    "traceState": "ALL",
    "queryOrder": "BY_START_TIME",
    "paging": {"pageNum": 1, "pageSize": 1000}
  },
  "follow": false
}
```

- `condition` has the fields, names and value formats of the GraphQL input of the same name, and the same required fields.
  [Pod logs](#on-demand-pod-logs) require two more, and [OTLP traces](#otlp-traces), which GraphQL does not have, define their
  own. A client that already builds the GraphQL variables can send them.
- `follow` is optional and `false` by default. `true` keeps the stream open for rows that do not exist yet. Only a source
  marked in the table above accepts it.
- An unknown field is refused with 400 rather than ignored. A misspelled condition would otherwise widen the query without a
  word.

### Response

`200 OK` with `Content-Type: application/x-ndjson`. Each line is one JSON object with exactly one member, whose name is
the type of the event:

```
{"header":{"source":"traces","incremental":true,"limit":1000,"idsMayRepeat":false,"retrievedTimeRange":{"startTime":1798012800000,"endTime":1798013760000},"progressIntervalMs":10000}}
{"trace":{"traceId":"a1b2","spans":[{"traceId":"a1b2","segmentId":"…","spanId":0,"…":"…"}]}}
{"trace":{"traceId":"c3d4","spans":[{"traceId":"c3d4","segmentId":"…","spanId":0,"…":"…"}]}}
{"progress":{"rows":2}}
{"trailer":{"rows":2,"completion":"EXHAUSTED"}}
```

| Event | Occurs | Members |
|---|---|---|
| `header` | once, first | `source`; `incremental`, whether the source streams, see [Sources that cannot stream](#sources-that-cannot-stream); `limit`, the most rows the stream returns, absent when there is no limit; `idsMayRepeat`, see [Rows](#rows); `retrievedTimeRange`, in milliseconds, absent when the source has none; `progressIntervalMs`, how often a `progress` line comes while there are no rows |
| `trace`, `otlpTrace`, `log` | once per row | the row, see [Rows](#rows) |
| `progress` | after the header, when no row came for `progressIntervalMs` | `rows`, the rows sent so far |
| `trailer` | once, last, on success only | `rows`, the rows sent; `completion` |
| `error` | once, last, on failure only | the problem object of [Errors](#errors) |

`completion` is one of:

| Value | Meaning |
|---|---|
| `EXHAUSTED` | Every matching row was sent. |
| `LIMIT_REACHED` | The query returned `limit` rows, and there are more. |
| `SOURCE_ENDED` | Follow only: the source has ended, such as a container that stopped. |
| `TIME_LIMIT` | Follow only: the longest time a stream may follow has passed. The client may open a new one. |

**A result is complete only when its trailer arrived.** A stream that ends with an `error` line, or with neither, delivered
a part of the result, and a client must not present it as the whole. A client that reads page by page asks for the next one
when `completion` is `LIMIT_REACHED`. There always is one then, because OAP reads one row more than `limit` and does not send it.
A full page that is also the last one ends with `EXHAUSTED`.

A client ignores an event, or a member of an event, that it does not know. This is how the contract grows: a new kind of
row or a new header member does not break it.

### Rows

- A `trace` row has `traceId` and `spans`, whose elements are the GraphQL `Span` type, sorted as `queryTraces` returns them.
  A trace is never split over two lines.
- An `otlpTrace` row is one element of `traces` in the answer of the TraceQL search, and says whether the root span is in it,
  see [OTLP traces](#otlp-traces).
- A `log` row is the GraphQL `Log` type. `timestamp` is in milliseconds for both log sources. (The GraphQL
  `ondemandPodLogs` returns seconds.)
- Rows come in the order the condition asks for, and in time order for Pod logs.

When a BanyanDB group has more than one lifecycle stage, one trace can have segments in two of them. The storage merges
the pieces of a trace only when they are adjacent in the order of the query, so the stream may return the same `traceId`
twice, with different spans. `idsMayRepeat` is then `true`. Each row counts toward `limit`, so the second can be on another
page. An event attached to a span is left out when the storage returns it in another row than the span. OAP does not join
the rows, because that needs the whole result in memory. `queryTrace` returns such a trace complete, and the TraceQL trace
lookup does so for an OTLP trace.

### Compared with the existing queries

A trace itself is the same as in the query that exists today. What changes is what is around it: one document becomes one line
per trace, between a header and a trailer.

#### Traces: GraphQL and the stream

`queryTraces` answers with one document:

```json
{"data":{"queryTraces":{
  "traces":[
    {"spans":[{"traceId":"a1b2","segmentId":"…","spanId":0,"…":"…"}]},
    {"spans":[{"traceId":"c3d4","segmentId":"…","spanId":0,"…":"…"}]}
  ],
  "retrievedTimeRange":{"startTime":1798012800000,"endTime":1798013760000}
}}}
```

`POST /query/stream/traces` answers with lines:

```
{"header":{"source":"traces","incremental":true,"limit":1000,"idsMayRepeat":false,"retrievedTimeRange":{"startTime":1798012800000,"endTime":1798013760000},"progressIntervalMs":10000}}
{"trace":{"traceId":"a1b2","spans":[{"traceId":"a1b2","segmentId":"…","spanId":0,"…":"…"}]}}
{"trace":{"traceId":"c3d4","spans":[{"traceId":"c3d4","segmentId":"…","spanId":0,"…":"…"}]}}
{"trailer":{"rows":2,"completion":"EXHAUSTED"}}
```

| | GraphQL `queryTraces` | `POST /query/stream/traces` |
|---|---|---|
| Condition | `TraceQueryCondition` | the same |
| A trace | `spans` | `traceId` and the same `spans` |
| Fields of a span | those the query selects | all fields of the GraphQL type `Span` |
| `retrievedTimeRange` | after the traces | in the header, before them |
| Is there a next page | the client compares the number of traces with `pageSize` | `completion` in the trailer |
| The same trace twice | no | possible when `idsMayRepeat` is `true`, see [Rows](#rows) |
| A failure | `errors` in the document | an HTTP status before the header, an `error` line after it |
| `debuggingTrace` | on request | not available |

#### OTLP traces: the TraceQL search and the stream

`GET /otlp/api/search` answers with one document:

```json
{"traces":[
  {"traceID":"5b8a…","rootServiceName":"frontend","rootTraceName":"GET /cart","startTimeUnixNano":"1798012805000000000","durationMs":120,
   "spanSets":[{"matched":2,"spans":[{"spanID":"00f0…","startTimeUnixNano":"1798012805000000000","durationNanos":"120000000",
     "attributes":[{"key":"service.name","value":{"stringValue":"frontend"}},{"key":"http.response.status_code","value":{"intValue":"200"}}]}]}],
   "serviceStats":{"frontend":{"spanCount":3,"errorCount":0},"cart":{"spanCount":1,"errorCount":0}}},
  {"traceID":"9c1d…","…":"…"}
]}
```

`POST /query/stream/otlp-traces` answers with lines, and each element of `traces` is one of them, with `rootFound` added:

```
{"header":{"source":"otlp-traces","incremental":true,"limit":1000,"idsMayRepeat":false,"retrievedTimeRange":{"startTime":1798012800000,"endTime":1798013760000},"progressIntervalMs":10000}}
{"otlpTrace":{"traceID":"5b8a…","rootFound":true,"rootServiceName":"frontend","rootTraceName":"GET /cart","startTimeUnixNano":"1798012805000000000","durationMs":120,"spanSets":[{"matched":2,"spans":[…]}],"serviceStats":{"frontend":{"spanCount":3,"errorCount":0},"cart":{"spanCount":1,"errorCount":0}}}}
{"otlpTrace":{"traceID":"9c1d…","…":"…"}}
{"trailer":{"rows":2,"completion":"EXHAUSTED"}}
```

| | TraceQL `GET /otlp/api/search` | `POST /query/stream/otlp-traces` |
|---|---|---|
| Endpoint | the Tempo API, on the TraceQL port | with the other stream routes |
| Condition | `q`, `start`, `end`, `limit`, `spss` and `coldStage` in the URL | `query`, `queryDuration`, `queryOrder`, `limit` and `spansPerSpanSet` in the body; the cold stage is part of `queryDuration` |
| Order | newest first | `queryOrder`, by start time or by duration |
| A trace | `traceID`, `rootServiceName`, `rootTraceName`, `startTimeUnixNano`, `durationMs`, `spanSets`, `serviceStats` | the same, and `rootFound` |
| An attribute whose type differs between spans | text on every span of the answer | its own type on each span |
| Are there more traces | the client compares the number of traces with `limit` | `completion` in the trailer |
| The same trace twice | no | possible when `idsMayRepeat` is `true`, see [Rows](#rows) |
| A failure | an HTTP status with an `error` member | an HTTP status before the header, an `error` line after it |

### Errors

Before the header, a failure has its own HTTP status and an `application/problem+json` body
([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)), as the AI agent conversation routes have:

| Status | When |
|---|---|
| 400 | The body is not valid JSON, has an unknown field, misses a required one, has a TraceQL expression that OAP does not support, or asks a source to follow that cannot. |
| 404 | Pod logs: the instance has no Pod, or the Pod or the container does not exist or has not started yet. |
| 429 | OAP already serves as many streams as it is configured to. |
| 500 | The source failed, or refused the query, such as a page past the largest window of the storage. |
| 501 | The storage does not support the route, see [Sources that cannot stream](#sources-that-cannot-stream). |
| 503 | The source did not answer in time. |

After the header the status is already sent, so the same problem object becomes the `error` line, and the response then
ends normally.

### HTTP/1.1 and HTTP/2

The response is streamed in both HTTP versions, on the same port, with or without TLS, and the client chooses the version.
Without TLS, HTTP/2 works with prior knowledge or by an upgrade from HTTP/1.1. HTTP/1.1 carries the response as a chunked body
and HTTP/2 as data frames. There is no `Content-Length`. `application/x-ndjson` names only the format, so a client reads line
by line as the lines arrive, and does not wait for the end of the body. There is no protocol-specific code or configuration.

A proxy between the client and OAP must not buffer the response. OAP sends `X-Accel-Buffering: no`, which turns off the buffer
of nginx, and `Cache-Control: no-store`. The proxy's read timeout must be longer than the `timeout` of the
stream, because nothing is sent before the header. For a stream that follows, it must be longer than the wait for the header,
and than the progress interval.

### Flow control and cancellation

OAP pulls. It asks the source for more rows only after the client has taken the ones before, except for the last write, so a
slow client holds back the source: gRPC flow control stops the BanyanDB scans, and TCP flow control stops the Kubernetes API.
OAP holds one or two messages of the source and never the result. A message of BanyanDB has up to 256 traces or about 2 MiB,
or one trace when that is larger.

A client that disconnects cancels the source at once, also while OAP is waiting for its next row. The same happens when the
stream ends for any other reason.

### Limits

| Setting of `query-stream` | Default | Meaning |
|---|---|---|
| `maxConcurrentStreams` | 50 | Streams served at once that do not follow, all sources together. On a JDK before 25 each stream, also one that follows, occupies a thread of the pool that the GraphQL queries use too, 200 threads at most, so streams must not be able to take them all. |
| `timeout` | 60 seconds | The longest a stream that does not follow may take. |
| `progressInterval` | 10 seconds | How often a stream without rows to send sends a `progress` line, once its header was sent. BanyanDB may take a longer interval than it is asked for, and the header has the one it takes. |
| `maxFollowStreams` | 50 | Streams that follow served at once. They have a limit of their own because they stay open for as long as a user watches them, and would otherwise keep the other queries out. |
| `maxFollowTime` | 1800 seconds | The longest a stream may follow. |

### Sources that cannot stream

Of the storages only BanyanDB can stream. Elasticsearch, OpenSearch and JDBC cannot, and a route that reads from a storage answers
501 there. OAP does not collect the result of the ordinary query first and then send it as a stream: that would keep the cost
that this proposal removes, and the client gains nothing over the API that exists.

| Route | Streams from | 501 on | The client uses instead |
|---|---|---|---|
| `traces` | BanyanDB with trace `StreamQuery` | BanyanDB without it, Elasticsearch, OpenSearch, JDBC | `queryTraces` when `hasQueryTracesV2Support` is `true`, otherwise `queryBasicTraces` with `queryTrace` |
| `otlp-traces` | BanyanDB with trace `StreamQuery` | BanyanDB without it, Elasticsearch, OpenSearch, JDBC | the TraceQL search |
| `logs` | BanyanDB with stream-model `StreamQuery` | BanyanDB without it, Elasticsearch, OpenSearch, JDBC | `queryLogs` |
| `pod-logs` | Kubernetes, with any storage | - | - |

So `incremental` is `true` in every header today. It is in the contract for a source that is added later and has to collect its
result before the header.

On BanyanDB the routes only use `StreamQuery`. The one for traces needs API version 0.12, which the releases since 0.13 have.
The API version is not the release: 0.12.0 is a release of API version 0.11. The version does not tell whether `StreamQuery` has
logs, because traces came first. BanyanDB refuses the call then, and the route answers 501.

### OTLP traces

Natively stored OpenTelemetry spans are a model of their own. GraphQL does not have them. OAP searches them with TraceQL, in the
Tempo API under `/otlp`, and that API does not stream. The route streams the same search:

```json
{
  "condition": {
    "query": "{ resource.service.name = \"frontend\" && duration > 1s }",
    "queryDuration": {"start": "2026-12-23 0800", "end": "2026-12-23 0815", "step": "MINUTE"},
    "queryOrder": "BY_START_TIME",
    "limit": 1000,
    "spansPerSpanSet": 3
  }
}
```

- `query` is what `q` of `GET /otlp/api/search` accepts, with the same meaning, and `queryDuration` and `limit` are required. Without `query`
  every trace of the time range matches.
- An `otlpTrace` row is the same object as in the search, with `rootFound` added, so a client uses one mapping for both. The
  [comparison](#otlp-traces-the-traceql-search-and-the-stream) shows them side by side. It is made from the compact copy of each
  span, not from the whole span, and `GET /otlp/api/v2/traces/{traceId}` stays the way to read a whole trace.
- A number or a boolean keeps its own type. The search renders it as text when the spans of one answer differ in it,
  because Grafana needs one type per column. A stream cannot know the types of the rows that follow. For the same reason
  a span does not get an attribute with an empty value because another span has that attribute, as it does in the search.
- `rootFound` tells whether the root span is among the spans that `serviceStats` counts, listed or not. It
  can be missing because it was not reported, or, when `idsMayRepeat` is `true`, because it is in the other row of the trace.
  `rootServiceName` and `rootTraceName` are then those of the first span in the row. A client that joins the rows of a trace
  takes both names from the row with `rootFound`.
- `serviceStats` is in every row. It has the `spanCount` and the `errorCount` of each service, over all spans of the trace in the
  row and not only those that match, so a client can add up two rows of a trace. A span with the status `ERROR` counts as an error.
- There is no page number, because TraceQL has none.
- The search leaves a trace out when the storage found it but no single span in it matches the whole expression. The stream
  leaves it out too, but it counts toward `limit`. `LIMIT_REACHED` therefore means that the storage has more traces for the
  condition, and not that the search would list one of them.

### On-demand Pod logs

The route keeps the rules of the GraphQL `ondemandPodLogs`: it is off unless `SW_ENABLE_ON_DEMAND_POD_LOG` is set, finds
the Pod through the instance's `namespace` and `pod` properties, and needs no permission beyond the `get` on `pods/log` it
has today. While it is off, the route does not exist and answers 404. The differences come from streaming:

- Lines are filtered and sent one at a time. There is no 10,000-line cap and no copy of the log in memory. A very long line
  is cut into rows of about 1 MiB.
- `serviceInstanceId`, and `duration` with its `start`, `end` and `step`, are required. The GraphQL type has them optional,
  but its resolver fails without them.
- With `follow`, the stream starts at `duration.start` and stays open past `duration.end`. Without it, it ends there.
- The Kubernetes API sends nothing while a container is quiet, so OAP times the `progress` lines itself.
- The logs are read over HTTP/1.1, with a connection for each stream. The Kubernetes client that the rest of OAP shares sends
  its requests over one HTTP/2 connection. A few clients that do not read would use up its flow control window, and every
  other request of OAP to Kubernetes would wait for them.

### Adding a source

The contract is not tied to these sources. Another one, such as browser logs or Zipkin spans, adds a route, a condition and a
row event, and gets the rest from the module.

### Alternatives considered

- **GraphQL.** A GraphQL query returns one document. Subscriptions are meant for events and need another transport.
- **Server-Sent Events.** The browser's `EventSource` can only send a `GET` without a body, so it cannot carry a condition,
  and a client that uses `fetch` gains nothing from the extra framing.
- **WebSocket.** Nothing flows from the client after the request, and it needs a protocol of its own for flow control.
- **gRPC.** Browsers cannot call it without a proxy.
- **Tempo's streaming protocol for OTLP traces.** TraceQL as a language has no streaming. Tempo streams a search through the gRPC
  service `StreamingQuerier`, which Grafana uses when the streaming option of the data source is on. It would serve Grafana and
  not this contract: it is gRPC, and it has no logs. OAP also could not tell its data sources apart, because it serves
  native, Zipkin and OTLP traces on one port under three paths, and Grafana opens the gRPC connection with the host and port
  only. It can be added to the TraceQL module later, on the same storage query.
- **One JSON array.** A strict parser accepts it only when it is complete, and it has no place for an error or a trailer.

### Out of scope

- Following stored traces or logs. BanyanDB's `StreamQuery` is a finite scan.
- Resuming a broken stream. A client runs the query again.
- Streaming in the PromQL, LogQL and Tempo APIs, whose protocols are defined by other projects. The streaming option of a Tempo
  data source in Grafana stays unsupported.

## Imported Dependencies libs and their licenses.

None.

## Compatibility

The API is new. The GraphQL queries, the storage structure and the agent protocols do not change. The module is on by
default; a client that calls the routes on an OAP without them gets 404 and falls back to GraphQL.

BanyanDB does not need to be upgraded for the APIs that exist. The routes that read from it need one with `StreamQuery`. A
client uses the APIs that exist when a route answers 501, see [Sources that cannot stream](#sources-that-cannot-stream).

## General usage docs

```shell
curl -N -X POST http://127.0.0.1:12800/query/stream/traces -H 'Content-Type: application/json' -d '{
  "condition": {
    "queryDuration": {"start": "2026-12-23 0800", "end": "2026-12-23 0815", "step": "MINUTE"},
    "traceState": "ALL", "queryOrder": "BY_START_TIME", "paging": {"pageNum": 1, "pageSize": 1000}
  }
}'
```

Delivery is in steps, each usable on its own: the module with the traces route, then Pod logs, then OTLP traces, then logs, then
the UI.
