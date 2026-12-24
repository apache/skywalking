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

import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.util.TimeoutMode;
import com.linecorp.armeria.server.ServiceRequestContext;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;

/**
 * Answers the requests of every stream route: limits how many run at once, and runs each on a blocking thread.
 */
@Slf4j
public class StreamResponder {
    /**
     * How much later than the stream's own timeout the server gives the request up. In between, the timeout is reported
     * as an event of the stream; the server could only cut the response off.
     */
    private static final Duration REQUEST_TIMEOUT_MARGIN = Duration.ofSeconds(5);
    /**
     * How long a stream still counts after everything was written, while its client has not taken all of it.
     */
    private static final Duration LAST_WRITE_TIMEOUT = Duration.ofSeconds(5);

    private final int maxConcurrentStreams;
    private final Semaphore permits;
    private final QueryStreamOptions options;
    private final int maxFollowStreams;
    /**
     * Apart from {@link #permits}, because a stream that follows keeps its permit for as long as a user watches it.
     */
    private final Semaphore followPermits;
    private final QueryStreamOptions followOptions;

    /**
     * @param maxConcurrentStreams how many streams that do not follow their source run at once
     * @param options              how such a stream runs
     * @param maxFollowStreams     how many streams that follow their source run at once, besides the others
     * @param maxFollowTime        how long such a stream may follow
     */
    public StreamResponder(final int maxConcurrentStreams, final QueryStreamOptions options,
                           final int maxFollowStreams, final Duration maxFollowTime) {
        this.maxConcurrentStreams = maxConcurrentStreams;
        this.permits = new Semaphore(maxConcurrentStreams);
        this.options = options;
        this.maxFollowStreams = maxFollowStreams;
        this.followPermits = new Semaphore(maxFollowStreams);
        this.followOptions = new QueryStreamOptions(maxFollowTime, options.getProgressInterval());
    }

    /**
     * @param ctx      the request
     * @param source   the name of the source, in the header event
     * @param rowEvent the name of the event that carries one row
     * @param follow   whether the stream stays open for rows that do not exist yet
     * @param query    starts the query
     * @param <T>      the row type
     * @return the response, which is written while the source is read
     */
    <T> HttpResponse respond(final ServiceRequestContext ctx, final String source, final String rowEvent,
                             final boolean follow, final Query<T> query) {
        final Semaphore available = follow ? followPermits : permits;
        if (!available.tryAcquire()) {
            return StreamResponse.problem(
                HttpStatus.TOO_MANY_REQUESTS,
                follow ? "all " + maxFollowStreams + " streams that may follow at once are in use"
                    : "all " + maxConcurrentStreams + " streams that may run at once are in use");
        }
        final QueryStreamOptions streamOptions = follow ? followOptions : options;
        final HttpResponseWriter writer = HttpResponse.streaming();
        final CompletableFuture<Void> worked = new CompletableFuture<>();
        final CompletableFuture<Void> sent = new CompletableFuture<>();
        ctx.log().whenComplete().thenRun(() -> sent.complete(null));
        // The last rows can still be on their way to a slow client when the worker is done with them. The wait for them
        // needs a limit of its own: a client that stops reading but stays can keep a response open after the server's
        // timeout.
        worked.thenCompose(done -> sent.completeOnTimeout(null, LAST_WRITE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
              .whenComplete((ignored, cause) -> available.release());
        try {
            ctx.setRequestTimeout(TimeoutMode.SET_FROM_NOW, streamOptions.getTimeout().plus(REQUEST_TIMEOUT_MARGIN));
            final StreamResponse<T> response =
                new StreamResponse<>(writer, source, rowEvent, follow, query, streamOptions);
            ctx.whenRequestCancelling().thenRun(response::refuseUnstarted);
            ctx.blockingTaskExecutor().execute(() -> {
                try {
                    response.run();
                } finally {
                    worked.complete(null);
                }
            });
        } catch (RuntimeException e) {
            // The executor took no task, so nothing else completes it.
            worked.complete(null);
            throw e;
        }
        return writer;
    }

    /**
     * Starts the query of a stream.
     *
     * @param <T> the row type
     */
    @FunctionalInterface
    interface Query<T> {
        QueryStream<T> open(QueryStreamOptions options) throws IOException;
    }
}
