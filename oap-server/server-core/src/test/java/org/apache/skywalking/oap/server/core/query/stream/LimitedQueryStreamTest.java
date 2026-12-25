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

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LimitedQueryStreamTest {
    private static final List<String> PROGRESS = Collections.emptyList();

    @Test
    void aRowPastTheLimitIsDroppedAndMakesTheLimitReached() throws IOException {
        final Source source = new Source(4, List.of("a", "b"), PROGRESS, List.of("c", "d"));

        assertEquals(List.of(List.of("a", "b"), PROGRESS, List.of("c")), readAll(source, 3));
        assertEquals(QueryStreamCompletion.LIMIT_REACHED, new LimitedQueryStream<>(source, 3).completion());
    }

    @Test
    void aRowPastTheLimitThatComesAloneIsNotReportedAsProgress() throws IOException {
        assertEquals(List.of(List.of("a", "b"), PROGRESS),
                     readAll(new Source(3, List.of("a", "b"), PROGRESS, List.of("c")), 2));
    }

    @Test
    void aFullPageWithoutANextOneIsExhausted() throws IOException {
        final Source source = new Source(3, List.of("a", "b"));

        assertEquals(List.of(List.of("a", "b")), readAll(source, 2));
        assertEquals(QueryStreamCompletion.EXHAUSTED, new LimitedQueryStream<>(source, 2).completion());
    }

    @Test
    void theHeaderHasTheLimitOfTheRequest() throws IOException {
        final QueryStreamHeader header = new LimitedQueryStream<>(new Source(3), 2).header();

        assertEquals(2, header.getLimit());
        assertTrue(header.isIncremental());
        assertTrue(header.isIdsMayRepeat());
    }

    @Test
    void closesTheSource() {
        final Source source = new Source(3);

        new LimitedQueryStream<>(source, 2).close();

        assertTrue(source.closed);
    }

    private static List<List<String>> readAll(final Source source, final long limit) throws IOException {
        final QueryStream<String> stream = new LimitedQueryStream<>(source, limit);
        final List<List<String>> read = new ArrayList<>();
        for (List<String> rows = stream.next(); rows != null; rows = stream.next()) {
            read.add(rows);
        }
        return read;
    }

    private static class Source implements QueryStream<String> {
        private final long limit;
        private final Iterator<List<String>> messages;
        private long rows;
        private boolean closed;

        @SafeVarargs
        private Source(final long limit, final List<String>... messages) {
            this.limit = limit;
            this.messages = Arrays.asList(messages).iterator();
        }

        @Override
        public QueryStreamHeader header() {
            return QueryStreamHeader.builder().incremental(true).limit(limit).idsMayRepeat(true).build();
        }

        @Override
        public List<String> next() {
            if (!messages.hasNext()) {
                return null;
            }
            final List<String> next = messages.next();
            rows += next.size();
            return next;
        }

        @Override
        public QueryStreamCompletion completion() {
            return rows == limit ? QueryStreamCompletion.LIMIT_REACHED : QueryStreamCompletion.EXHAUSTED;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
