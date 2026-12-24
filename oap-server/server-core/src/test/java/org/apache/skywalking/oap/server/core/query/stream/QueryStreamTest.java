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
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class QueryStreamTest {
    private static final List<Integer> PROGRESS = Collections.emptyList();

    @Test
    void aConverterCanLeaveARowOut() throws IOException {
        final QueryStream<String> stream = evenOnly(Duration.ofHours(1), List.of(1, 2, 3, 4));

        assertEquals(List.of("2", "4"), stream.next());
        assertNull(stream.next());
    }

    @Test
    void aBatchLeftOutAsAWholeIsNotReportedAsProgress() throws IOException {
        final QueryStream<String> stream = evenOnly(
            Duration.ofHours(1), List.of(1), List.of(3), List.of(4), PROGRESS, List.of(5));

        assertEquals(List.of("4"), stream.next());
        assertEquals(Collections.emptyList(), stream.next());
        assertNull(stream.next());
    }

    @Test
    void batchesLeftOutForAnIntervalAreReportedAsProgress() throws IOException {
        final QueryStream<String> stream = evenOnly(Duration.ofNanos(1), List.of(1), List.of(3), List.of(4));

        assertEquals(Collections.emptyList(), stream.next());
        assertEquals(Collections.emptyList(), stream.next());
        assertEquals(List.of("4"), stream.next());
        assertNull(stream.next());
    }

    @Test
    void aSourceWithoutAnIntervalReportsNoProgress() throws IOException {
        final QueryStream<String> stream = evenOnly(null, List.of(1), List.of(4));

        assertEquals(List.of("4"), stream.next());
        assertNull(stream.next());
    }

    private static QueryStream<String> evenOnly(final Duration progressInterval,
                                                final List<Integer>... batches) throws IOException {
        final QueryStream<Integer> source = mock(QueryStream.class);
        when(source.header()).thenReturn(QueryStreamHeader.builder().progressInterval(progressInterval).build());
        when(source.map(any())).thenCallRealMethod();
        final int[] read = {0};
        when(source.next()).thenAnswer(ignored -> read[0] < batches.length ? batches[read[0]++] : null);
        return source.map(row -> row % 2 == 0 ? String.valueOf(row) : null);
    }
}
