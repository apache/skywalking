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

package org.apache.skywalking.oap.server.core.analysis.metrics;

import org.apache.skywalking.oap.server.core.remote.grpc.proto.RemoteData;
import org.apache.skywalking.oap.server.core.storage.StorageID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class PercentileMetrics2Test {
    private static final int PRECISION = 10;

    @Test
    public void testSmallCounts() {
        final PercentileMetrics2Mocker metrics = new PercentileMetrics2Mocker();
        for (final int latency : new int[] {110, 90, 95, 99, 50, 50, 50, 50, 50, 75, 75}) {
            metrics.combine(latency, PRECISION);
        }
        metrics.calculate();
        assertEquals(new DataTable("{p=50},70|{p=75},90|{p=90},90|{p=95},90|{p=99},110"), metrics.getValue());
    }

    @Test
    public void testNoObservation() {
        final PercentileMetrics2Mocker metrics = new PercentileMetrics2Mocker();
        metrics.calculate();
        assertEquals(new DataTable(), metrics.getValue());
    }

    @Test
    public void testSingleObservation() {
        final PercentileMetrics2Mocker metrics = new PercentileMetrics2Mocker();
        metrics.combine(90, PRECISION);
        metrics.calculate();
        assertEquals(new DataTable("{p=50},90|{p=75},90|{p=90},90|{p=95},90|{p=99},90"), metrics.getValue());
    }

    @Test
    public void testP99OfMergedHistogramsAboveIntegerMaxValue() {
        final PercentileMetrics2Mocker minute = histogram(1_568_000L, 32_000L);
        minute.calculate();
        assertEquals(1000L, minute.getValue().get("{p=99}"));

        final PercentileMetrics2Mocker day = histogram(0L, 0L);
        for (int i = 0; i < 1440; i++) {
            day.combine(minute);
            day.calculate();
        }
        assertEquals(2_304_000_000L, day.getDataset().sumOfValues());
        assertEquals(1000L, day.getValue().get("{p=99}"));
    }

    @Test
    public void testP99RankBeyondFloatPrecision() {
        // The rank is 99,000,099, below Integer.MAX_VALUE.
        assertEquals(10L, p99(99_000_099L, 1_000_001L));
        assertEquals(1000L, p99(99_000_098L, 1_000_002L));
    }

    @Test
    public void testP99OfLongMaxValueObservations() {
        // 99% of Long.MAX_VALUE.
        final long rank = 9_131_138_316_486_228_049L;
        assertEquals(10L, p99(rank, Long.MAX_VALUE - rank));
        assertEquals(1000L, p99(rank - 1, Long.MAX_VALUE - rank + 1));
    }

    private static long p99(final long at10ms, final long at1000ms) {
        final PercentileMetrics2Mocker metrics = histogram(at10ms, at1000ms);
        metrics.calculate();
        return metrics.getValue().get("{p=99}");
    }

    private static PercentileMetrics2Mocker histogram(final long at10ms, final long at1000ms) {
        final PercentileMetrics2Mocker metrics = new PercentileMetrics2Mocker();
        metrics.setPrecision(PRECISION);
        metrics.getDataset().put("1", at10ms);
        metrics.getDataset().put("100", at1000ms);
        return metrics;
    }

    private static class PercentileMetrics2Mocker extends PercentileMetrics2 {
        @Override
        protected StorageID id0() {
            return null;
        }

        @Override
        public Metrics toHour() {
            return null;
        }

        @Override
        public Metrics toDay() {
            return null;
        }

        @Override
        public int remoteHashCode() {
            return 0;
        }

        @Override
        public void deserialize(final RemoteData remoteData) {
        }

        @Override
        public RemoteData.Builder serialize() {
            return null;
        }
    }
}
