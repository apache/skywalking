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

package org.apache.skywalking.oap.server.core.query.stream;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/**
 * The rows of one query, read as the source finds them instead of all at once. The result is complete only when
 * {@link #next()} has returned null; the rows read before a failure are only a part of it.
 *
 * <p>One thread reads, with {@link #header()} first. The source is asked for more only by the next read, so a reader
 * that pauses holds it back.
 *
 * @param <T> the row type
 */
public interface QueryStream<T> extends Closeable {
    /**
     * Waits until the source has accepted the query.
     *
     * @return what is known about the result before its first row, the same on every call
     * @throws QueryStreamTimeoutException if the source did not answer in time
     * @throws IOException                 if the source refused the query or failed
     */
    QueryStreamHeader header() throws IOException;

    /**
     * Waits for the next rows.
     *
     * @return the next rows in the order of the query; an empty list when the source only reported that it is still
     * working; null when the result is complete
     * @throws QueryStreamTimeoutException if the source did not answer in time
     * @throws IOException                 if the source failed or was stopped
     */
    @Nullable
    List<T> next() throws IOException;

    /**
     * @return why the result is complete
     * @throws IllegalStateException before {@link #next()} has returned null
     */
    QueryStreamCompletion completion();

    /**
     * Stops the source, and makes a read that waits for it in another thread fail. Any thread may call it, any number
     * of times.
     */
    @Override
    void close();

    /**
     * @param converter converts one row when it is read, or leaves it out
     * @param <R>       the row type after the conversion
     * @return this stream with its rows converted; closing it closes this one
     */
    default <R> QueryStream<R> map(final RowConverter<T, R> converter) {
        final QueryStream<T> source = this;
        return new QueryStream<R>() {
            @Override
            public QueryStreamHeader header() throws IOException {
                return source.header();
            }

            @Override
            public List<R> next() throws IOException {
                final long startNanos = System.nanoTime();
                for (List<T> rows = source.next(); rows != null; rows = source.next()) {
                    final List<R> converted = new ArrayList<>(rows.size());
                    for (final T row : rows) {
                        final R result = converter.convert(row);
                        if (result != null) {
                            converted.add(result);
                        }
                    }
                    if (rows.isEmpty() || !converted.isEmpty() || isProgressDue(startNanos)) {
                        return converted;
                    }
                    // Every row was left out. The source reports no progress while it has rows, so an empty list is due
                    // once per interval, and not for each such batch.
                }
                return null;
            }

            private boolean isProgressDue(final long startNanos) throws IOException {
                final Duration interval = source.header().getProgressInterval();
                return interval != null && System.nanoTime() - startNanos >= interval.toNanos();
            }

            @Override
            public QueryStreamCompletion completion() {
                return source.completion();
            }

            @Override
            public void close() {
                source.close();
            }
        };
    }

    @FunctionalInterface
    interface RowConverter<T, R> {
        /**
         * @param row the row of the source
         * @return the converted row, or null to leave it out
         * @throws IOException if the row cannot be read
         */
        @Nullable
        R convert(T row) throws IOException;
    }
}
