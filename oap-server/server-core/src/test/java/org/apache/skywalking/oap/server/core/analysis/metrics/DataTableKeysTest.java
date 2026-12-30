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

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.RemoteData;
import org.apache.skywalking.oap.server.core.storage.StorageID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Percentile and histogram tables share their key strings across rows, and give the same keys as before.
 */
public class DataTableKeysTest {

    @Test
    public void numbersAreTheirDecimalStringAndSharedBelow1024() {
        for (int i = -3; i < 5_000; i++) {
            assertEquals(String.valueOf(i), DataTableKeys.of(i));
        }
        for (int i = 0; i < 1024; i++) {
            assertSame(DataTableKeys.of(i), DataTableKeys.of(i));
        }
        assertNotSame(DataTableKeys.of(1024), DataTableKeys.of(1024));
    }

    @Test
    public void canonicalReturnsTheSharedKeyOnlyForAnEqualKey() {
        assertSame(DataTableKeys.of(17), DataTableKeys.canonical(new String("17".toCharArray())));
        assertSame(DataTableKeys.of(0), DataTableKeys.canonical(new String("0".toCharArray())));
        assertSame(DataTableKeys.percentileLabel(4), DataTableKeys.canonical(new String("{p=99}".toCharArray())));
        for (String key : new String[] {"017", "1024", "99999", "-1", "{p=42}", "{status=200}", "abc", ""}) {
            final String fresh = new String(key.toCharArray());
            assertSame(fresh, DataTableKeys.canonical(fresh), key);
        }
    }

    @Test
    public void percentileLabelsAreWhatDataLabelWrites() {
        for (int i = 0; i < PercentileMetrics2.RANKS.length; i++) {
            final DataLabel label = new DataLabel();
            label.put(DataLabel.PERCENTILE_LABEL_NAME, String.valueOf(PercentileMetrics2.RANKS[i]));
            assertEquals(label.toString(), DataTableKeys.percentileLabel(i));
        }
    }

    @Test
    public void tablesReadFromStorageShareTheirKeys() {
        final DataTable a = new DataTable(new String("10,3|{p=50},700|2048,1".toCharArray()));
        final DataTable b = new DataTable(new String("10,4|{p=50},800|2048,2".toCharArray()));
        assertSame(key(a, "10"), key(b, "10"));
        assertSame(key(a, "{p=50}"), key(b, "{p=50}"));
        assertNotSame(key(a, "2048"), key(b, "2048"));
        assertEquals(3L, a.get("10"));
        assertEquals(700L, a.get("{p=50}"));
    }

    @Test
    public void percentile2RowsShareTheirKeysAndKeepTheirValues() {
        final List<Percentile2> rows = new ArrayList<>();
        for (int r = 0; r < 2; r++) {
            final Percentile2 row = new Percentile2();
            for (int latency : new int[] {110, 90, 95, 99, 50, 50, 50, 50, 50, 75, 75}) {
                row.combine(latency, 10);
            }
            row.calculate();
            rows.add(row);
        }
        final DataTable values = rows.get(0).getPercentileValues();
        assertEquals(Set.of("{p=50}", "{p=75}", "{p=90}", "{p=95}", "{p=99}"), values.keys());
        assertEquals(70L, values.get("{p=50}"));
        assertEquals(90L, values.get("{p=75}"));
        assertEquals(110L, values.get("{p=99}"));
        assertSame(key(values, "{p=90}"), key(rows.get(1).getPercentileValues(), "{p=90}"));
        assertSame(key(rows.get(0).getDataset(), "5"), key(rows.get(1).getDataset(), "5"));
    }

    @Test
    public void percentileRowsShareTheirKeys() {
        final PercentileMetricsTest outer = new PercentileMetricsTest();
        final PercentileMetricsTest.PercentileMetricsMocker first = outer.new PercentileMetricsMocker();
        final PercentileMetricsTest.PercentileMetricsMocker second = outer.new PercentileMetricsMocker();
        for (PercentileMetricsTest.PercentileMetricsMocker row : List.of(first, second)) {
            row.combine(90, 10);
            row.combine(120, 10);
            row.calculate();
        }
        assertSame(key(first.getPercentileValues(), "0"), key(second.getPercentileValues(), "0"));
        assertSame(key(first.getDataset(), "12"), key(second.getDataset(), "12"));
    }

    @Test
    public void histogramRowsShareTheirBucketKeys() {
        final Histogram first = new Histogram();
        final Histogram second = new Histogram();
        first.combine(250, 100, 20);
        second.combine(5000, 100, 20);
        assertEquals(21, first.getDataset().keys().size());
        assertEquals(Long.valueOf(1), first.getDataset().get("200"));
        assertEquals(Long.valueOf(1), second.getDataset().get("2000"));
        assertSame(key(first.getDataset(), "200"), key(second.getDataset(), "200"));
        assertSame(key(first.getDataset(), "1000"), key(second.getDataset(), "1000"));
        // Buckets from 1024 up get a string per row, as before.
        assertNotSame(key(first.getDataset(), "2000"), key(second.getDataset(), "2000"));
    }

    @Test
    public void p99HandlesRanksExceedingIntegerMaxValueAndLongProductOverflow() {
        final Percentile2 minute = new Percentile2();
        minute.setPrecision(10);
        minute.getDataset().put("1", 1_568_000L);
        minute.getDataset().put("100", 32_000L);
        minute.calculate();
        assertEquals(1000L, minute.getValue().get("{p=99}"));

        final Percentile2 day = new Percentile2();
        day.setPrecision(10);
        for (int i = 0; i < 1440; i++) {
            day.combine(minute);
        }
        day.calculate();
        assertEquals(10L, day.getValue().get("{p=50}"));
        assertEquals(1000L, day.getValue().get("{p=99}"));

        // total * 99 exceeds Long.MAX_VALUE when total = 1e17.
        final Percentile2 huge = new Percentile2();
        huge.setPrecision(10);
        huge.getDataset().put("1", 98_000_000_000_000_000L);
        huge.getDataset().put("100", 2_000_000_000_000_000L);
        huge.calculate();
        assertEquals(10L, huge.getValue().get("{p=50}"));
        assertEquals(1000L, huge.getValue().get("{p=99}"));
    }

    private static String key(DataTable table, String key) {
        for (String k : table.keys()) {
            if (k.equals(key)) {
                return k;
            }
        }
        throw new AssertionError("no key " + key + " in " + table.keys());
    }

    private static class Percentile2 extends PercentileMetrics2 {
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

    private static class Histogram extends HistogramMetrics {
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
