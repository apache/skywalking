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

import com.google.common.base.Preconditions;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.http.AsyncBody;
import io.fabric8.kubernetes.client.http.BufferUtil;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.http.Interceptor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.oap.server.core.query.input.OndemandLogQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamHeader;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamTimeoutException;
import org.apache.skywalking.oap.server.core.query.type.ContentType;
import org.apache.skywalking.oap.server.core.query.type.Log;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;

/**
 * The log of a container, read line by line from the Kubernetes API. The API is asked for the next part of the response
 * only when a read needs it, so a reader that pauses holds Kubernetes back.
 *
 * <p>It does not use the {@code watchLog()} of the Kubernetes client, which returns the body of a refusal as if it were
 * the log.
 */
class PodLogStream implements QueryStream<Log> {
    /**
     * A container may never end its line, such as one that draws a progress bar. A line is cut into rows once
     * this much of it, or a little more, has arrived.
     */
    static final int MAX_LINE_BYTES = 1024 * 1024;
    /**
     * How long after the deadline the HTTP client may end the request, so that it is not the first to do so.
     */
    private static final long TRANSPORT_MARGIN_MILLIS = 5_000;
    /**
     * The names come from an agent, and become a part of the path.
     */
    private static final Pattern KUBERNETES_NAME = Pattern.compile("[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?");

    private final KubernetesClient client;
    private final String namespace;
    private final String pod;
    private final String container;
    private final long startTimestamp;
    private final long endTimestamp;
    private final Predicate<String> contentFilter;
    private final boolean follow;
    private final long deadlineNanos;
    private final Duration progressInterval;

    private final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
    /**
     * Whether Kubernetes was asked for a part that is not taken yet.
     */
    private boolean requested;
    private volatile boolean closed;
    private volatile CompletableFuture<HttpResponse<AsyncBody>> response;
    private AsyncBody body;
    private QueryStreamHeader header;
    private boolean complete;

    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    /**
     * Whether the line continues one that was cut.
     */
    private boolean continued;
    private long lastTimestamp;

    PodLogStream(final KubernetesClient client, final String namespace, final String pod,
                 final OndemandLogQueryCondition condition, final Predicate<String> contentFilter, final boolean follow,
                 final long deadlineNanos, final Duration progressInterval) {
        this.client = client;
        this.namespace = namespace;
        this.pod = pod;
        this.container = condition.getContainer();
        this.startTimestamp = condition.getDuration().getStartTimestamp();
        this.endTimestamp = condition.getDuration().getEndTimestamp();
        this.contentFilter = contentFilter;
        this.follow = follow;
        this.deadlineNanos = deadlineNanos;
        this.progressInterval = progressInterval;
        this.lastTimestamp = startTimestamp;
    }

    @Override
    public QueryStreamHeader header() throws IOException {
        if (header != null) {
            return header;
        }
        if (!KUBERNETES_NAME.matcher(namespace).matches() || !KUBERNETES_NAME.matcher(pod).matches()) {
            throw new StreamSourceNotFoundException("the Pod of the service instance has a name that is not valid");
        }
        final long startNanos = System.nanoTime();
        final long leftMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - startNanos);
        if (leftMillis <= 0) {
            throw new QueryStreamTimeoutException("no time was left to ask Kubernetes", null);
        }
        final int requestTimeout = client.getConfiguration().getRequestTimeout();
        final long answerMillis = requestTimeout > 0 ? Math.min(requestTimeout, leftMillis) : leftMillis;
        final long answerUntilNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(answerMillis);
        requestLog(answerMillis, leftMillis);
        final HttpResponse<AsyncBody> answer = awaitAnswer(answerMillis, answerUntilNanos);
        body = answer.body();
        if (!answer.isSuccessful()) {
            throw refusal(answer.code(), answerUntilNanos);
        }
        header = QueryStreamHeader
            .builder()
            .incremental(true)
            .retrievedTimeRange(follow ? null : new RetrievedTimeRange(startTimestamp, endTimestamp))
            .progressInterval(progressInterval)
            .build();
        return header;
    }

    @Override
    public List<Log> next() throws IOException {
        Preconditions.checkState(header != null, "the header has not been read");
        final long untilNanos = Math.min(deadlineNanos, System.nanoTime() + progressInterval.toNanos());
        final List<Log> rows = new ArrayList<>();
        while (rows.isEmpty() && !complete) {
            // Lines that are all filtered out can arrive faster than they are read, and the wait would never end.
            final Received part = System.nanoTime() - untilNanos < 0 ? receive(untilNanos) : null;
            if (part == null) {
                return rows;
            }
            if (part.failure != null) {
                throw new IOException("Kubernetes ended the log early: " + part.failure.getMessage(), part.failure);
            }
            if (part.bytes == null) {
                addRow(line.size(), true, rows);
                complete = true;
            } else {
                splitLines(part.bytes, rows);
            }
        }
        return rows.isEmpty() ? null : rows;
    }

    @Override
    public QueryStreamCompletion completion() {
        Preconditions.checkState(complete, "the result is not complete");
        return follow ? QueryStreamCompletion.SOURCE_ENDED : QueryStreamCompletion.EXHAUSTED;
    }

    @Override
    public void close() {
        closed = true;
        cancelRequest();
    }

    private void cancelRequest() {
        final CompletableFuture<HttpResponse<AsyncBody>> sent = response;
        if (sent != null) {
            sent.cancel(true);
            sent.thenAccept(answer -> answer.body().cancel());
        }
    }

    private void requestLog(final long answerMillis, final long leftMillis) throws IOException {
        checkNotClosed();
        final HttpClient http =
            client.getHttpClient()
                  .newBuilder()
                  .addOrReplaceInterceptor("POD_LOG", new Interceptor() {
                      @Override
                      public void after(final HttpRequest request, final HttpResponse<?> answer,
                                        final AsyncBody.Consumer<List<ByteBuffer>> consumer) {
                          // The client sends the request again with new credentials after a 401, and drops the answer to
                          // that without closing it when it comes too late.
                          if (closed) {
                              ((AsyncBody) answer.body()).cancel();
                          }
                      }
                  })
                  .build();
        final HttpRequest request =
            http.newHttpRequestBuilder()
                .uri(logUri())
                // Only this ends a request that is never answered, closing this stream does not. Since JDK 26 it
                // includes the time to read the response.
                .timeout(Runtime.version().feature() < 26 ? answerMillis : leftMillis + TRANSPORT_MARGIN_MILLIS,
                         TimeUnit.MILLISECONDS)
                .build();
        response = http.consumeBytes(
            request, (buffers, ignored) -> received.add(new Received(BufferUtil.toArray(buffers), null)));
        response.thenAccept(answer -> answer.body().done().whenComplete(
            (ignored, failure) -> received.add(new Received(null, failure))));
        // The client may have read its credentials meanwhile, so close() does not wait for it and can have come first.
        if (closed) {
            cancelRequest();
        }
    }

    private URI logUri() {
        return URI.create(
            client.getMasterUrl() + "api/v1/namespaces/" + namespace + "/pods/" + pod + "/log"
                + "?container=" + URLEncoder.encode(container, StandardCharsets.UTF_8)
                + "&timestamps=true"
                + "&sinceTime=" + Instant.ofEpochMilli(startTimestamp)
                + (follow ? "&follow=true" : ""));
    }

    /**
     * Kubernetes answers at once, also when the container is quiet.
     */
    private HttpResponse<AsyncBody> awaitAnswer(final long answerMillis, final long untilNanos) throws IOException {
        try {
            return response.get(untilNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw noAnswer(answerMillis, e);
        } catch (CancellationException e) {
            throw new IOException("the stream is closed", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof HttpTimeoutException) {
                throw noAnswer(answerMillis, e);
            }
            throw new IOException("the Kubernetes API cannot be read: " + e.getCause(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while Kubernetes answered", e);
        }
    }

    private QueryStreamTimeoutException noAnswer(final long answerMillis, final Exception cause) {
        return new QueryStreamTimeoutException("Kubernetes did not answer within " + answerMillis + " ms", cause);
    }

    private IOException refusal(final int code, final long untilNanos) throws IOException {
        final ByteArrayOutputStream status = new ByteArrayOutputStream();
        for (Received part = receive(untilNanos);
             part != null && part.bytes != null && status.size() < MAX_LINE_BYTES;
             part = receive(untilNanos)) {
            status.writeBytes(part.bytes);
        }
        String reason = "Kubernetes answered " + code;
        if (status.size() > 0) {
            final String text = status.toString(StandardCharsets.UTF_8);
            try {
                reason += ": " + client.getKubernetesSerialization().unmarshal(text, Status.class).getMessage();
            } catch (RuntimeException e) {
                reason += ": " + text;
            }
        }
        // 400 is how Kubernetes says that the container does not exist, or has not started yet.
        return code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_BAD_REQUEST
            ? new StreamSourceNotFoundException(reason) : new IOException(reason);
    }

    /**
     * @return the next part of the response, or null when there is none until then
     */
    private Received receive(final long untilNanos) throws IOException {
        checkNotClosed();
        if (!requested) {
            requested = true;
            body.consume();
        }
        final Received part;
        try {
            part = received.poll(untilNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the log", e);
        }
        checkNotClosed();
        requested = part == null;
        return part;
    }

    private void checkNotClosed() throws IOException {
        if (closed) {
            throw new IOException("the stream is closed");
        }
    }

    private void splitLines(final byte[] bytes, final List<Log> rows) {
        int from = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] != '\n') {
                continue;
            }
            line.write(bytes, from, i - from);
            from = i + 1;
            addRow(line.size(), true, rows);
            if (complete) {
                return;
            }
        }
        line.write(bytes, from, bytes.length - from);
        if (line.size() >= MAX_LINE_BYTES) {
            addRow(endOfCut(line.toByteArray()), false, rows);
        }
    }

    /**
     * Take the first bytes of the line, and add them as a row if they match.
     *
     * @param lineEnds whether the line ends after them, or is cut
     */
    private void addRow(final int length, final boolean lineEnds, final List<Log> rows) {
        final boolean lineStarts = !continued;
        continued = !lineEnds;
        final byte[] bytes = line.toByteArray();
        line.reset();
        line.write(bytes, length, bytes.length - length);

        String text = new String(bytes, 0, length, StandardCharsets.UTF_8);
        if (lineEnds && text.endsWith("\r")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.isEmpty()) {
            return;
        }
        final int space = lineStarts ? text.indexOf(' ') : -1;
        if (space > 0) {
            try {
                lastTimestamp = OffsetDateTime.parse(text.substring(0, space)).toInstant().toEpochMilli();
                text = text.substring(space + 1);
            } catch (DateTimeParseException e) {
                // Not a line of the container but a message of the kubelet. It keeps its place among the lines.
            }
        }
        if (!follow && lastTimestamp >= endTimestamp) {
            complete = true;
            return;
        }
        final String content = "[" + container + "] " + text;
        if (!contentFilter.test(content)) {
            return;
        }
        final Log row = new Log();
        row.setTimestamp(lastTimestamp);
        row.setContentType(ContentType.TEXT);
        row.setContent(content);
        rows.add(row);
    }

    /**
     * @return the length of the bytes without the last character when that may not be complete, or may be a part of the
     * end of the line
     */
    private static int endOfCut(final byte[] bytes) {
        if (bytes[bytes.length - 1] == '\r') {
            return bytes.length - 1;
        }
        for (int i = bytes.length - 1; i >= bytes.length - 4 && bytes[i] < 0; i--) {
            if ((bytes[i] & 0xC0) == 0xC0) {
                return i;
            }
        }
        return bytes.length;
    }

    /**
     * A part of the response, or its end when it has no bytes.
     */
    @RequiredArgsConstructor
    private static final class Received {
        private final byte[] bytes;
        private final Throwable failure;
    }
}
