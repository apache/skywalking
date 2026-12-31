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

package org.apache.skywalking.oap.server.core.analysis.data;

import java.util.List;

import org.apache.skywalking.oap.server.core.analysis.topn.TopN;
import org.apache.skywalking.oap.server.core.storage.StorageID;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class LimitedSizeBufferedDataTest {
    @Test
    public void testPut() {
        LimitedSizeBufferedData<MockStorageData> collection = new LimitedSizeBufferedData<>(5);
        //2024-01-17 17:00:00
        collection.accept(new MockStorageData(1, 1705482000000L));
        collection.accept(new MockStorageData(3, 1705482000000L));
        collection.accept(new MockStorageData(5, 1705482000000L));
        collection.accept(new MockStorageData(7, 1705482000000L));
        collection.accept(new MockStorageData(9, 1705482000000L));

        //2024-01-17 17:00:00
        MockStorageData income = new MockStorageData(4, 1705482000000L);
        //2024-01-17 17:01:00
        MockStorageData incomeWithDifferentTimeBucket = new MockStorageData(4, 1705482060000L);

        collection.accept(income);
        collection.accept(incomeWithDifferentTimeBucket);
        int[] expected = new int[] {
            3,
            4,
            5,
            7,
            9,
            4
        };
        List<MockStorageData> result = collection.read();
        result.sort((a, b) -> {
            if (a.getTimestamp() != b.getTimestamp()) {
                return Long.compare(a.getTimestamp(), b.getTimestamp());
            }
            return Long.compare(a.getLatency(), b.getLatency());
        });
        Assertions.assertEquals(expected.length, result.size());
        int i = 0;
        for (MockStorageData data : result) {
            Assertions.assertEquals(expected[i++], data.getLatency());
        }
    }

    @Test
    public void testUnorderedLatencies() {
        final LimitedSizeBufferedData<MockStorageData> collection = new LimitedSizeBufferedData<>(2);
        final long timestamp = 1705482000000L;
        collection.accept(new MockStorageData(900, timestamp));
        collection.accept(new MockStorageData(300, timestamp));
        collection.accept(new MockStorageData(700, timestamp));

        Assertions.assertArrayEquals(new long[] {700, 900}, collection.read().stream()
            .mapToLong(TopN::getLatency).sorted().toArray());
    }

    @Test
    public void testLargeLatencyDifference() {
        final LimitedSizeBufferedData<MockStorageData> collection = new LimitedSizeBufferedData<>(1);
        final long timestamp = 1705482000000L;
        final MockStorageData slowest = new MockStorageData(1L + Integer.MAX_VALUE, timestamp);
        collection.accept(new MockStorageData(0, timestamp));
        collection.accept(slowest);

        Assertions.assertEquals(List.of(slowest), collection.read());
    }

    private static class MockStorageData extends TopN {
        private MockStorageData(final long latency, final long timestamp) {
            setLatency(latency);
            setTimestamp(timestamp);
            setEntityId("dbtest");
        }

        @Override
        public StorageID id() {
            return new StorageID().append("ID", "id");
        }
    }
}
