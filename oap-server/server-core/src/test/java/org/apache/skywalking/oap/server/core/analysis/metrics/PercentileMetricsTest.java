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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class PercentileMetricsTest {
    private int precision = 10; //ms

    @Test
    public void percentileTest() {
        PercentileMetricsTest.PercentileMetricsMocker metricsMocker = new PercentileMetricsTest.PercentileMetricsMocker();

        metricsMocker.combine(110, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(95, precision);
        metricsMocker.combine(99, precision);
        metricsMocker.combine(50, precision);
        metricsMocker.combine(50, precision);
        metricsMocker.combine(50, precision);
        metricsMocker.combine(50, precision);
        metricsMocker.combine(50, precision);
        metricsMocker.combine(75, precision);
        metricsMocker.combine(75, precision);

        metricsMocker.calculate();

        Assertions.assertArrayEquals(new int[] {
            70,
            90,
            90,
            90,
            110
        }, metricsMocker.getValues());
    }

    @Test
    public void percentileTest2() {
        PercentileMetricsTest.PercentileMetricsMocker metricsMocker = new PercentileMetricsTest.PercentileMetricsMocker();

        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);
        metricsMocker.combine(90, precision);

        metricsMocker.calculate();

        Assertions.assertArrayEquals(new int[] {
            90,
            90,
            90,
            90,
            90
        }, metricsMocker.getValues());
    }

    @Test
    public void percentileTest3() {
        PercentileMetricsTest.PercentileMetricsMocker metricsMocker = new PercentileMetricsTest.PercentileMetricsMocker();

        metricsMocker.combine(90, precision);
        metricsMocker.combine(110, precision);

        metricsMocker.calculate();

        Assertions.assertArrayEquals(new int[] {
            90,
            110,
            110,
            110,
            110
        }, metricsMocker.getValues());
    }

    @Test
    public void percentileTest4() {
        PercentileMetricsTest.PercentileMetricsMocker metricsMocker = new PercentileMetricsTest.PercentileMetricsMocker();

        metricsMocker.combine(0, precision);
        metricsMocker.combine(0, precision);

        metricsMocker.calculate();

        Assertions.assertArrayEquals(new int[] {
            0,
            0,
            0,
            0,
            0
        }, metricsMocker.getValues());
    }

    @Test
    public void p99OfMergedHistogramsAboveIntegerMaxValue() {
        final PercentileMetricsMocker minute = histogram(1_568_000L, 32_000L);
        minute.calculate();
        Assertions.assertEquals(1000, minute.getValues()[4]);

        final PercentileMetricsMocker day = histogram(0L, 0L);
        for (int i = 0; i < 1440; i++) {
            day.combine(minute);
            day.calculate();
        }
        Assertions.assertEquals(2_304_000_000L, day.getDataset().sumOfValues());
        Assertions.assertEquals(1000, day.getValues()[4]);
    }

    @Test
    public void p99RankBeyondFloatPrecision() {
        // The rank is 99,000,099, below Integer.MAX_VALUE.
        Assertions.assertEquals(10, p99(99_000_099L, 1_000_001L));
        Assertions.assertEquals(1000, p99(99_000_098L, 1_000_002L));
    }

    @Test
    public void p99OfLongMaxValueObservations() {
        // 99% of Long.MAX_VALUE.
        final long rank = 9_131_138_316_486_228_049L;
        Assertions.assertEquals(10, p99(rank, Long.MAX_VALUE - rank));
        Assertions.assertEquals(1000, p99(rank - 1, Long.MAX_VALUE - rank + 1));
    }

    private int p99(final long at10ms, final long at1000ms) {
        final PercentileMetricsMocker metrics = histogram(at10ms, at1000ms);
        metrics.calculate();
        return metrics.getValues()[4];
    }

    private PercentileMetricsMocker histogram(final long at10ms, final long at1000ms) {
        final PercentileMetricsMocker metrics = new PercentileMetricsMocker();
        metrics.setPrecision(precision);
        metrics.getDataset().put("1", at10ms);
        metrics.getDataset().put("100", at1000ms);
        return metrics;
    }

    public class PercentileMetricsMocker extends PercentileMetrics {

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
        public void deserialize(RemoteData remoteData) {

        }

        @Override
        public RemoteData.Builder serialize() {
            return null;
        }
    }
}
