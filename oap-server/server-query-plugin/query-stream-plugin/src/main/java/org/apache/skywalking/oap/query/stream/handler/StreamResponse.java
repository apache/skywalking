/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.skywalking.oap.query.stream.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.ResponseHeaders;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamHeader;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamTimeoutException;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamUnsupportedException;

/**
 * One streamed response: a line for the header, for each row, and for the trailer or the error that ends it. It asks the
 * source for its next rows only when all but the last write of the rows before are sent, so a slow client holds the
 * source back instead of filling the memory.
 *
 * @param <T> the row type
 */
@Slf4j
class StreamResponse<T> {
    private static final MediaType NDJSON = MediaType.parse("application/x-ndjson");
    private static final MediaType PROBLEM = MediaType.parse("application/problem+json");
    /**
     * Rows are written together up to about this size, so that small rows do not each wait for the client.
     */
    private static final int WRITE_BYTES = 64 * 1024;

    private final HttpResponseWriter writer;
    private final String source;
    private final String rowEvent;
    private final boolean follow;
    private final StreamResponder.Query<T> query;
    private final QueryStreamOptions options;
    private final long deadlineNanos;
    /**
     * Whether the status is chosen. The one who sets it writes the response headers.
     */
    private final AtomicBoolean started = new AtomicBoolean();
    private ByteArrayOutputStream lines = new ByteArrayOutputStream();
    /**
     * Whether {@link #run()} chose the status 200, so a failure is reported as an event.
     */
    private boolean streaming;
    private long rows;

    StreamResponse(final HttpResponseWriter writer, final String source, final String rowEvent,
                   final boolean follow, final StreamResponder.Query<T> query, final QueryStreamOptions options) {
        this.writer = writer;
        this.source = source;
        this.rowEvent = rowEvent;
        this.follow = follow;
        this.query = query;
        this.options = options;
        this.deadlineNanos = System.nanoTime() + options.getTimeout().toNanos();
    }

    static HttpResponse problem(final HttpStatus status, final String detail) {
        return HttpResponse.of(status, PROBLEM, HttpData.wrap(problemBody(status, detail)));
    }

    /**
     * Read the source and write the response, on the calling thread.
     */
    void run() {
        if (!writer.isOpen()) {
            return;
        }
        try (QueryStream<T> stream = open()) {
            // Completed also by a client that disconnects. Closing the source ends a read that waits for it below.
            writer.whenComplete().handle((ignored, cause) -> {
                stream.close();
                return null;
            });
            final QueryStreamHeader header = stream.header();
            if (!start()) {
                return;
            }
            addLine("header", new StreamEvents.Header(source, header));
            send();
            for (List<T> next = stream.next(); next != null; next = stream.next()) {
                if (next.isEmpty()) {
                    addLine("progress", new StreamEvents.Progress(rows));
                }
                for (final T row : next) {
                    addLine(rowEvent, row);
                    rows++;
                    if (lines.size() >= WRITE_BYTES) {
                        send();
                    }
                }
                send();
            }
            end("trailer", new StreamEvents.Trailer(rows, stream.completion()));
        } catch (Throwable e) {
            // An Error too: the executor drops it, and the client would wait for the end of the stream until the timeout.
            if (follow && streaming && isPastDeadline() && e instanceof QueryStreamTimeoutException) {
                // Only the time ends a stream that follows a source which does not end.
                end("trailer", new StreamEvents.Trailer(rows, QueryStreamCompletion.TIME_LIMIT));
            } else {
                fail(e);
            }
        }
    }

    /**
     * Answer a request that is given up while the source has not accepted the query yet. Without it the server answers
     * with its own page.
     */
    void refuseUnstarted() {
        if (started.compareAndSet(false, true)) {
            writeProblem(HttpStatus.SERVICE_UNAVAILABLE, timeoutMessage());
        }
    }

    /**
     * Start the query with the time that is left. The request may have waited for its thread.
     */
    private QueryStream<T> open() throws IOException {
        checkDeadline();
        return query.open(new QueryStreamOptions(
            Duration.ofNanos(deadlineNanos - System.nanoTime()), options.getProgressInterval()));
    }

    /**
     * Choose the status 200.
     *
     * @return false when the request has been answered already
     * @throws QueryStreamTimeoutException if the source took all the time there is
     */
    private boolean start() throws QueryStreamTimeoutException {
        checkDeadline();
        if (!started.compareAndSet(false, true)) {
            return false;
        }
        streaming = true;
        writer.write(ResponseHeaders.builder(HttpStatus.OK)
                                    .contentType(NDJSON)
                                    .add(HttpHeaderNames.CACHE_CONTROL, "no-store")
                                    // nginx passes a response on as it arrives when it has this header
                                    .add("x-accel-buffering", "no")
                                    .build());
        return true;
    }

    private void addLine(final String event, final Object value) throws JsonProcessingException {
        lines.writeBytes(StreamJson.writeEvent(event, value));
        lines.write('\n');
    }

    private HttpData takeLines() {
        final HttpData data = HttpData.wrap(lines.toByteArray());
        // Not reset, which would keep a buffer as large as the largest row until the end of the stream.
        lines = new ByteArrayOutputStream();
        return data;
    }

    /**
     * Write the collected lines and wait until the server takes them, which it does once the write before is sent.
     */
    private void send() throws IOException {
        if (lines.size() == 0) {
            return;
        }
        checkDeadline();
        if (!writer.tryWrite(takeLines())) {
            throw new IOException("the response is closed");
        }
        try {
            writer.whenConsumed().get(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while the client read the response", e);
        } catch (ExecutionException e) {
            throw new IOException("the response is closed", e);
        } catch (TimeoutException e) {
            throw new QueryStreamTimeoutException(timeoutMessage(), e);
        }
    }

    /**
     * A source that answers each read in time can still take too long as a whole.
     */
    private void checkDeadline() throws QueryStreamTimeoutException {
        if (isPastDeadline()) {
            throw new QueryStreamTimeoutException(timeoutMessage(), null);
        }
    }

    private boolean isPastDeadline() {
        return System.nanoTime() - deadlineNanos >= 0;
    }

    private void fail(final Throwable e) {
        if (!writer.isOpen()) {
            log.debug("The {} stream ended after {} rows, the client has gone", source, rows, e);
            return;
        }
        final HttpStatus status;
        if (e instanceof QueryStreamTimeoutException) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
            log.warn("The {} stream ended after {} rows: {}", source, rows, e.getMessage());
        } else if (e instanceof QueryStreamUnsupportedException) {
            status = HttpStatus.NOT_IMPLEMENTED;
            log.debug("The {} stream is not supported: {}", source, e.getMessage());
        } else if (e instanceof StreamSourceNotFoundException) {
            status = HttpStatus.NOT_FOUND;
            log.debug("The {} stream has no source: {}", source, e.getMessage());
        } else {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
            log.error("The {} stream failed after {} rows", source, rows, e);
        }
        if (!streaming) {
            if (started.compareAndSet(false, true)) {
                writeProblem(status, e.getMessage());
            }
            return;
        }
        end("error", new StreamEvents.Problem(status, e.getMessage()));
    }

    /**
     * Write the last line and close the response. What is left in the buffer are whole rows that came before it.
     */
    private void end(final String event, final Object value) {
        try {
            addLine(event, value);
            writer.tryWrite(takeLines());
            writer.close();
        } catch (JsonProcessingException impossible) {
            writer.close(impossible);
        }
    }

    private void writeProblem(final HttpStatus status, final String detail) {
        writer.tryWrite(ResponseHeaders.of(status, HttpHeaderNames.CONTENT_TYPE, PROBLEM));
        writer.tryWrite(HttpData.wrap(problemBody(status, detail)));
        writer.close();
    }

    private static byte[] problemBody(final HttpStatus status, final String detail) {
        try {
            return StreamJson.write(new StreamEvents.Problem(status, detail));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String timeoutMessage() {
        return "the stream took longer than the " + options.getTimeout().toSeconds() + " seconds allowed";
    }
}
