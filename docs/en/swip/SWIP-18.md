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
│        │◄────────────────│   otlp-traces ► OTLP trace query ────┼─► BanyanDB, Elasticsearch, JDBC
└────────┘ HTTP/1.1 or     │   logs ────► LogQueryService ────────┼─► BanyanDB, Elasticsearch, JDBC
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
{"header":{"source":"traces","incremental":true,"limit":1000,"idsMayRepeat":false,"retrievedTimeRange":{"startTime":1798012800000,"endTime":1798013760000}}}
{"trace":{"traceId":"a1b2","spans":[{"traceId":"a1b2","segmentId":"…","spanId":0,"…":"…"}]}}
{"trace":{"traceId":"c3d4","spans":[{"traceId":"c3d4","segmentId":"…","spanId":0,"…":"…"}]}}
{"progress":{"rows":2}}
{"trailer":{"rows":2,"completion":"EXHAUSTED"}}
```

| Event | Occurs | Members |
|---|---|---|
| `header` | once, first | `source`; `incremental`, see [Sources that cannot stream](#sources-that-cannot-stream); `limit`, the most rows the stream returns, absent when there is no limit; `idsMayRepeat`, see [Rows](#rows); `retrievedTimeRange`, in milliseconds, absent when the source has none |
| `trace`, `otlpTrace`, `log` | once per row | the row, see [Rows](#rows) |
| `progress` | after the header, when no line was sent for a while | `rows`, the rows sent so far |
| `trailer` | once, last, on success only | `rows`, the rows sent; `completion` |
| `error` | once, last, on failure only | the problem object of [Errors](#errors) |

`completion` is one of:

| Value | Meaning |
|---|---|
| `EXHAUSTED` | Every matching row was sent. |
| `LIMIT_REACHED` | The query returned `limit` rows, so the next page may have more. |
| `SOURCE_ENDED` | Follow only: the source has ended, such as a container that stopped. |
| `TIME_LIMIT` | Follow only: the longest time a stream may follow has passed. The client may open a new one. |

**A result is complete only when its trailer arrived.** A stream that ends with an `error` line, or with neither, delivered
a part of the result, and a client must not present it as the whole. A client that reads page by page asks for the next one
when `completion` is `LIMIT_REACHED`.

A client ignores an event, or a member of an event, that it does not know. This is how the contract grows: a new kind of
row or a new header member does not break it.

### Rows

- A `trace` row has `traceId` and `spans`, whose elements are the GraphQL `Span` type, sorted as `queryTraces` returns them.
  A trace is never split over two lines.
- An `otlpTrace` row is one element of `traces` in the answer of the TraceQL search, see [OTLP traces](#otlp-traces).
- A `log` row is the GraphQL `Log` type. `timestamp` is in milliseconds for both log sources. (The GraphQL
  `ondemandPodLogs` returns seconds.)
- Rows come in the order the condition asks for, and in time order for Pod logs.

When a BanyanDB group has more than one lifecycle stage, one trace can have segments in two of them. The storage merges
the pieces of a trace only when they are adjacent in the order of the query, so the stream may return the same `traceId`
twice, with different spans. `idsMayRepeat` is then `true`. Each row counts toward `limit`, so the second can be on another
page. An event attached to a span is left out when the storage returns it in another row than the span. OAP does not join
the rows, because that needs the whole result in memory. `queryTrace` returns such a trace complete, and the TraceQL trace
lookup does so for an OTLP trace.

### Errors

Before the header, a failure has its own HTTP status and an `application/problem+json` body
([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)), as the AI agent conversation routes have:

| Status | When |
|---|---|
| 400 | The body is not valid JSON, has an unknown field, misses a required one, has a TraceQL expression that OAP does not support, or asks a source to follow that cannot. |
| 404 | Pod logs: the instance has no Pod, or the Pod or the container does not exist. |
| 429 | OAP already serves as many streams as it is configured to. |
| 500 | The source failed. |
| 501 | The storage does not have the query of the route, see [Sources that cannot stream](#sources-that-cannot-stream). |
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
stream, because nothing is sent before the header, nor while OAP waits for a source that cannot stream. For a stream that
follows, it must be longer than the progress interval.

### Flow control and cancellation

OAP pulls. It asks the source for rows at most one write ahead of what the client has taken, so a slow client holds back
the source: gRPC flow control stops the BanyanDB scans, and TCP flow control stops the Kubernetes API. OAP holds the
rows in flight and never the result.

A client that disconnects cancels the source at once, also while OAP is waiting for its next row. The same happens when the
stream ends for any other reason.

Both hold for a source that streams. [Sources that cannot stream](#sources-that-cannot-stream) says what is left of them for
the others.

### Limits

| Setting of `query-stream` | Default | Meaning |
|---|---|---|
| `maxConcurrentStreams` | 50 | Streams served at once, all sources together. On a JDK before 25 each one occupies a thread of the pool that the GraphQL queries use too, 200 threads at most, so streams must not be able to take them all. |
| `timeout` | 60 seconds | The longest a stream that does not follow may take. |
| `progressInterval` | 10 seconds | How often a stream without rows to send sends a `progress` line, once its header was sent. BanyanDB may take a longer interval than it is asked for. A source that cannot stream does not keep an interval. |
| `maxFollowTime` | 1800 seconds | The longest a stream may follow. |

### Sources that cannot stream

Every route streams to the client. Only BanyanDB also streams to OAP, so only there does a query of a storage run end to end
without a result waiting in between. For a storage that has the query of a route but cannot stream it, OAP waits for the
ordinary, blocking query, then sends its rows in the same events, with `incremental` set to `false` in the header. The client
needs one implementation, and a route becomes incremental without a change to it once the storage can stream.

| Route | Incremental | Not incremental | Not supported, 501 |
|---|---|---|---|
| `traces` | BanyanDB with trace `StreamQuery` | BanyanDB without it | Elasticsearch, OpenSearch, JDBC |
| `otlp-traces` | BanyanDB with trace `StreamQuery` | BanyanDB without it, Elasticsearch, OpenSearch, JDBC | - |
| `logs` | BanyanDB with stream-model `StreamQuery` | BanyanDB without it, Elasticsearch, OpenSearch, JDBC | - |
| `pod-logs` | always, from Kubernetes | - | - |

What a client and OAP notice of it:

| | Incremental | Not incremental |
|---|---|---|
| The first row is sent | as soon as the source has it | after the whole query |
| OAP holds | the rows in flight | the whole result |
| A slow client | holds the source back | has no effect on the query |
| A client that disconnects | stops the query | leaves the query to run to its end, as a GraphQL query does |

Elasticsearch, OpenSearch and JDBC store segments and have no `queryTraces`. A page there can only count segments, so the
segments of one trace can be on several pages, and a page can have fewer traces than it asks for. The `traces` route does not
imitate the query with that. It answers 501, as `queryTraces` fails there. `hasQueryTracesV2Support` tells a client beforehand
for both, and `queryBasicTraces` with `queryTrace` stay the way to read traces from these storages. `otlp-traces` does not have
this limit: there, these storages already group the matching spans by trace before they apply the limit.

OAP decides by the API version that BanyanDB reports. The releases 0.11.x and 0.12.0 report 0.11 and do not have `StreamQuery`,
so OAP runs the ordinary query at once. From 0.12 on OAP calls `StreamQuery`. A server that does not have it, or not for this
kind of statement, answers `UNIMPLEMENTED` before any output, and OAP runs the ordinary query then. The version alone is not
enough there: development builds of BanyanDB 0.13 report 0.12 with and without the call.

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

- `query` is what `q` of `GET /otlp/api/search` accepts, with the same meaning, and `queryDuration` is required. Without `query`
  every trace of the time range matches.
- An `otlpTrace` row has `traceID`, `rootServiceName`, `rootTraceName`, `startTimeUnixNano`, `durationMs`, `spanSets` and
  `serviceStats`, as the search returns them, so a client uses one mapping for both. It is made from the compact copy of each
  span, not from the whole span, and `GET /otlp/api/v2/traces/{traceId}` stays the way to read a whole trace.
- An attribute always keeps its own type. The search renders an attribute as text when its type differs between the traces of
  one answer, because Grafana needs one type per column. A stream cannot know the types of the rows that follow.
- There is no page number, because TraceQL has none. `LIMIT_REACHED` means that more traces may match.

### On-demand Pod logs

The route keeps the rules of the GraphQL `ondemandPodLogs`: it is off unless `SW_ENABLE_ON_DEMAND_POD_LOG` is set, finds
the Pod through the instance's `namespace` and `pod` properties, and needs no permission beyond the `get` on `pods/log` it
has today. While it is off, the route does not exist and answers 404. The differences come from streaming:

- Lines are filtered and sent one at a time. There is no 10,000-line cap and no copy of the log in memory.
- `serviceInstanceId`, and `duration` with its `start`, `end` and `step`, are required. The GraphQL type has them optional,
  but its resolver fails without them.
- With `follow`, the stream starts at `duration.start` and stays open past `duration.end`. Without it, it ends there.
- The Kubernetes API sends nothing while a container is quiet, so OAP times the `progress` lines itself.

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

BanyanDB does not need to be upgraded, and the `traces` route needs BanyanDB. What a BanyanDB without `StreamQuery` and the
other storages do is described in [Sources that cannot stream](#sources-that-cannot-stream).

## General usage docs

```shell
curl -N -X POST http://127.0.0.1:12800/query/stream/traces -H 'Content-Type: application/json' -d '{
  "condition": {
    "queryDuration": {"start": "2026-12-23 0800", "end": "2026-12-23 0815", "step": "MINUTE"},
    "traceState": "ALL", "queryOrder": "BY_START_TIME", "paging": {"pageNum": 1, "pageSize": 1000}
  }
}'
```

Delivery is in steps, each usable on its own: the module with the traces route, then Pod logs, then logs, then the UI.
