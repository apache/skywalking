# Streaming Query API

The streaming query API returns the rows of a query over HTTP while the storage finds them. Use it for large results, heavy
traces, and clients that must not hold a whole result in memory. For a small page the [GraphQL API](query-protocol.md) is
as fast and remains the right choice.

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
| `header` | once, first | `source`: the name in the route.<br/>`incremental`: whether the storage streams the result, always `true` for traces.<br/>`limit`: the most rows the stream returns.<br/>`idsMayRepeat`: whether a trace may be in more than one row, see below.<br/>`retrievedTimeRange`: the time range that was read, in milliseconds.<br/>`progressIntervalMs`: how often a `progress` line comes while there are no rows, in milliseconds. |
| `trace` | once per row | `traceId`, and `spans` with the fields of the GraphQL type `Span`, in the order `queryTraces` returns them. |
| `progress` | after the header, when no row came for `progressIntervalMs` | `rows`: the rows sent so far. |
| `trailer` | once, last, on success only | `rows`: the rows sent.<br/>`completion`: `EXHAUSTED` when every matching row was sent, `LIMIT_REACHED` when the query returned `limit` rows and there are more. |
| `error` | once, last, on failure only | The object described in [Errors](#errors). |

**The result is complete only when the trailer arrived.** A stream that ends with an `error` line, or with neither, returned
a part of the result.

**`LIMIT_REACHED` guarantees a next page, and `EXHAUSTED` that there is none**, at the time of the query. OAP reads one row
more than `limit` to know it, and does not send that row. A page that is full and also the last one ends with `EXHAUSTED`.

`idsMayRepeat` is `true` when the traces are read from more than one lifecycle stage of BanyanDB. A trace with segments in
two stages can then be in two rows, each with different spans, and the second can be on another page. An attached event is
left out when its span is in the other row. The GraphQL `queryTrace` returns such a trace complete.

Ignore events and members you do not know. New ones may be added.

## Errors

A failure before the header has its own HTTP status and an `application/problem+json` body
([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)):

```json
{"type":"about:blank","title":"Bad Request","status":400,"detail":"unknown field condition.serviceID"}
```

| Status | When |
|---|---|
| 400 | The body is not valid JSON, has an unknown field or a value that is not valid, or misses a required field. |
| 429 | OAP already serves `maxConcurrentStreams` streams. |
| 500 | The storage failed, or refused the query. BanyanDB reads the first 100,000 rows of a query, and the row that OAP reads after the page has to be one of them. |
| 501 | The storage cannot stream the query, see [which storages stream](#which-storages-stream). |
| 503 | The query took longer than `timeout`. |

After the header, when the status is already sent, the same object is the `error` line.

## Slow clients and proxies

OAP asks the storage for more rows only after the client has taken the ones before, except for the last write.
For a slow client OAP holds one or two messages of the storage and what the connections buffer, never the whole result. A
message has up to 256 traces or about 2 MiB, or one trace when that is larger. A client that disconnects stops the stream
and the storage. The time a client takes counts toward `timeout`.

A proxy between the client and OAP must not buffer the response. OAP sends `X-Accel-Buffering: no`, which turns the buffer
of nginx off. The read timeout of the proxy must be longer than `timeout`: nothing is sent before the header.

## Settings

```yaml
query-stream:
  selector: ${SW_QUERY_STREAM:default}
  default:
    maxConcurrentStreams: ${SW_QUERY_STREAM_MAX_CONCURRENT_STREAMS:50}
    timeout: ${SW_QUERY_STREAM_TIMEOUT:60}
    progressInterval: ${SW_QUERY_STREAM_PROGRESS_INTERVAL:10}
```

See the [configuration vocabulary](../setup/backend/configuration-vocabulary.md) for each setting.
`SW_QUERY_STREAM=-` turns the API off.
