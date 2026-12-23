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

package org.apache.skywalking.library.banyandb.v1.client;

import com.google.common.base.Preconditions;
import io.grpc.Context;
import io.grpc.Status;
import java.io.Closeable;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.apache.skywalking.banyandb.bydbql.v1.BanyandbBydbql;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel;
import org.apache.skywalking.library.banyandb.v1.client.grpc.HandleExceptionsWith;
import org.apache.skywalking.library.banyandb.v1.client.grpc.exception.BanyanDBException;
import org.apache.skywalking.library.banyandb.v1.client.grpc.exception.InternalException;

/**
 * The rows of a BydbQL statement, as the server merges them: one header, any number of chunks and progress events, and
 * one trailer. The result is complete only when {@link #next()} has returned null. A stream that failed, or ended
 * without a trailer, throws, and the rows read before are only a part of the result.
 *
 * <p>One thread reads, with {@link #header()} first. The server is asked for its next event when the one before has
 * been taken, so a reader that pauses holds the server's scans back. {@link #close()} may be called by any thread; it
 * cancels the scans and makes a read that is waiting for the server fail.
 *
 * @param <T> the row type of the statement's model
 */
public final class BydbQLStream<T> implements Closeable {
    private final Context.CancellableContext context;
    private final BanyandbBydbql.StreamQueryResultType resultType;
    private final BanyandbBydbql.StreamQueryResponse.EventCase chunkCase;
    private final Function<BanyandbBydbql.StreamQueryResponse, List<T>> chunkRows;
    private final Iterator<BanyandbBydbql.StreamQueryResponse> events;
    private BanyandbModel.StreamHeader header;
    private BanyandbModel.StreamCompletion completion;
    private long rowCount;

    /**
     * @param call       starts the call; it runs in a gRPC context of this stream's own, which {@link #close()} cancels
     * @param resultType the row type the header has to announce
     * @param chunkCase  the event that carries rows of that type
     * @param chunkRows  the rows of that event
     */
    BydbQLStream(final HandleExceptionsWith.SupplierWithIO<Iterator<BanyandbBydbql.StreamQueryResponse>, BanyanDBException> call,
                 final BanyandbBydbql.StreamQueryResultType resultType,
                 final BanyandbBydbql.StreamQueryResponse.EventCase chunkCase,
                 final Function<BanyandbBydbql.StreamQueryResponse, List<T>> chunkRows) throws BanyanDBException {
        this.resultType = resultType;
        this.chunkCase = chunkCase;
        this.chunkRows = chunkRows;
        this.context = Context.current().withCancellation();
        final Context previous = context.attach();
        try {
            this.events = HandleExceptionsWith.callAndTranslateApiException(call);
        } catch (BanyanDBException e) {
            context.cancel(e);
            throw e;
        } finally {
            context.detach(previous);
        }
    }

    /**
     * Waits until the server has accepted the statement.
     *
     * @return the header of the stream, the same one on every call
     * @throws BanyanDBException if the server refused the statement
     */
    public BanyandbModel.StreamHeader header() throws BanyanDBException {
        if (header != null) {
            return header;
        }
        final BanyandbBydbql.StreamQueryResponse event = read();
        if (event == null || !event.hasHeader()) {
            throw broken("the first event is not a header but " + (event == null ? "the end" : event.getEventCase()));
        }
        if (event.getHeader().getResultType() != resultType) {
            throw broken("expected " + resultType + " but got " + event.getHeader().getResultType());
        }
        final BanyandbModel.StreamHeader received = event.getHeader().getHeader();
        switch (received.getResultSemantics()) {
            case STREAM_RESULT_SEMANTICS_QUERY_EQUIVALENT:
            case STREAM_RESULT_SEMANTICS_TRACE_EQUAL_KEY_RUNS:
            case STREAM_RESULT_SEMANTICS_STREAM_TIMESTAMP_WINDOW:
                break;
            default:
                throw broken("unknown result semantics " + received.getResultSemanticsValue());
        }
        // A short-circuited query is not scanned. It is an empty result only when every group was fine.
        if (received.getShortCircuit()) {
            for (final Map.Entry<String, BanyandbModel.Status> group : received.getGroupStatusesMap().entrySet()) {
                if (group.getValue() != BanyandbModel.Status.STATUS_SUCCEED) {
                    throw broken("group " + group.getKey() + " was not queried: " + group.getValue());
                }
            }
        }
        header = received;
        return header;
    }

    /**
     * Waits for the next rows.
     *
     * @return the next rows in the order of the statement; an empty list when the server only reported that it is still
     * working; null when the result is complete
     * @throws BanyanDBException if the stream failed, was closed or ended without a trailer
     */
    @Nullable
    public List<T> next() throws BanyanDBException {
        Preconditions.checkState(header != null, "the header has not been read");
        if (completion != null) {
            return null;
        }
        final BanyandbBydbql.StreamQueryResponse event = read();
        if (event == null) {
            throw broken("the stream ended without a trailer");
        }
        if (event.getEventCase() == chunkCase) {
            final List<T> rows = chunkRows.apply(event);
            rowCount += rows.size();
            return rows;
        }
        switch (event.getEventCase()) {
            case PROGRESS:
                return Collections.emptyList();
            case TRAILER:
                final BanyandbModel.StreamCompletion received = event.getTrailer().getCompletion();
                if (received != BanyandbModel.StreamCompletion.STREAM_COMPLETION_EXHAUSTED
                    && received != BanyandbModel.StreamCompletion.STREAM_COMPLETION_LIMIT_REACHED
                    && received != BanyandbModel.StreamCompletion.STREAM_COMPLETION_SHORT_CIRCUITED) {
                    throw broken("unknown completion " + event.getTrailer().getCompletionValue());
                }
                final long sentRowCount = event.getTrailer().getStats().getRows();
                if (sentRowCount != rowCount) {
                    throw broken("the server sent " + sentRowCount + " rows but " + rowCount + " arrived");
                }
                // The trailer alone does not prove success: the call can still end with an error status.
                if (read() != null) {
                    throw broken("an event follows the trailer");
                }
                completion = received;
                return null;
            default:
                throw broken("unexpected event " + event.getEventCase());
        }
    }

    /**
     * @return why the result is complete
     * @throws IllegalStateException before {@link #next()} has returned null
     */
    public BanyandbModel.StreamCompletion completion() {
        Preconditions.checkState(completion != null, "the result is not complete");
        return completion;
    }

    @Override
    public void close() {
        context.cancel(null);
    }

    @Nullable
    private BanyandbBydbql.StreamQueryResponse read() throws BanyanDBException {
        return HandleExceptionsWith.callAndTranslateApiException(() -> events.hasNext() ? events.next() : null);
    }

    private BanyanDBException broken(final String reason) {
        close();
        return new InternalException(
            "invalid BydbQL stream: " + reason, null, Status.Code.INTERNAL, false);
    }
}
