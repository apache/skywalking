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

package org.apache.skywalking.oap.server.core.analysis.meter.function.sum;

import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.analysis.meter.function.AcceptableValue;
import org.apache.skywalking.oap.server.core.analysis.meter.function.BucketedValues;
import org.apache.skywalking.oap.server.core.analysis.meter.function.PercentileArgument;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataTable;
import org.apache.skywalking.oap.server.core.analysis.metrics.IntList;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.storage.type.HashMapConverter;
import org.apache.skywalking.oap.server.core.storage.type.StorageBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class SumHistogramPercentileFunctionTest {

    private static final long[] BUCKETS = new long[] {
        0,
        50,
        100,
        250
    };

    private static final int[] RANKS = new int[] {
        50,
        90
    };

    @BeforeAll
    public static void setup() {
        MeterEntity.setNamingControl(
            new NamingControl(512, 512, 512, new EndpointNameGrouping()));
    }

    @AfterAll
    public static void tearDown() {
        MeterEntity.setNamingControl(null);
    }

    @Test
    public void testFunction() {
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    BUCKETS,
                    new long[] {
                        10,
                        20,
                        30,
                        40
                    }
                ),
                RANKS
            )
        );

        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    BUCKETS,
                    new long[] {
                        10,
                        20,
                        30,
                        40
                    }
                ),
                RANKS
            )
        );

        inst.calculate();
        final DataTable values = inst.getValue();
        /**
         * Expected percentile dataset
         * <pre>
         *     0  , 20
         *     50 , 40
         *     100, 60 <- P50
         *     250, 80 <- P90
         * </pre>
         */
        Assertions.assertEquals(new DataTable("{p=50},100|{p=90},250"), values);
    }

    @Test
    public void testSerialization() {
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    BUCKETS,
                    new long[] {
                        10,
                        20,
                        30,
                        40
                    }
                ),
                RANKS
            )
        );

        PercentileFunctionInst inst2 = new PercentileFunctionInst();
        inst2.deserialize(inst.serialize().build());

        assertEquals(inst, inst2);
        assertEquals(inst.getSummation(), inst2.getSummation());
        assertEquals(inst.getRanks(), inst2.getRanks());
        assertEquals(0, inst2.getPercentileValues().size());
    }

    @Test
    public void testBuilder() throws IllegalAccessException, InstantiationException {
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    BUCKETS,
                    new long[] {
                        10,
                        20,
                        30,
                        40
                    }
                ),
                RANKS
            )
        );
        inst.calculate();

        final StorageBuilder storageBuilder = inst.builder().newInstance();

        // Simulate the storage layer do, convert the datatable to string.
        final HashMapConverter.ToStorage toStorage = new HashMapConverter.ToStorage();
        storageBuilder.entity2Storage(inst, toStorage);
        final Map<String, Object> map = toStorage.obtain();
        map.put(
            SumHistogramPercentileFunction.SUMMATION,
            ((DataTable) map.get(SumHistogramPercentileFunction.SUMMATION)).toStorageData()
        );
        map.put(
            SumHistogramPercentileFunction.VALUE,
            ((DataTable) map.get(SumHistogramPercentileFunction.VALUE)).toStorageData()
        );
        map.put(
            SumHistogramPercentileFunction.RANKS,
            ((IntList) map.get(SumHistogramPercentileFunction.RANKS)).toStorageData()
        );

        final SumHistogramPercentileFunction inst2 = (SumHistogramPercentileFunction) storageBuilder.storage2Entity(
            new HashMapConverter.ToEntity(map));
        assertEquals(inst, inst2);
        // HistogramFunction equal doesn't include dataset.
        assertEquals(inst.getPercentileValues(), inst2.getPercentileValues());
        assertEquals(inst.getRanks(), inst2.getRanks());
    }

    @Test
    public void testFunctionWithLabel() {
        BucketedValues valuesA = new BucketedValues(
            BUCKETS,
            new long[] {
                10,
                20,
                30,
                40
            }
        );
        valuesA.getLabels().put("url", "localhost:3306/swtestA");
        valuesA.getLabels().put("instance", "instance1");
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                valuesA,
                RANKS
            )
        );
        BucketedValues valuesB = new BucketedValues(
            BUCKETS,
            new long[] {
                30,
                40,
                20,
                10
            }
        );
        valuesB.getLabels().put("url", "localhost:3306/swtestB");
        valuesB.getLabels().put("instance", "instance2");
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                valuesB,
                RANKS
            )
        );

        inst.calculate();
        final DataTable values = inst.getPercentileValues();
        /**
         * Expected percentile dataset
         * <pre>
         *     0  , 20
         *     50 , 40
         *     100, 60 <- P50
         *     250, 80 <- P90
         * </pre>
         */
        assertEquals(
            new DataTable(
                "{url=localhost:3306/swtestB,instance=instance2,p=50},50|{url=localhost:3306/swtestA,instance=instance1,p=50},100|{url=localhost:3306/swtestB,instance=instance2,p=90},100|{url=localhost:3306/swtestA,instance=instance1,p=90},250"),
            values
        );
    }

    @Test
    public void testOverflowBucketUsesHighestFiniteBound() {
        // P99 falls in +Inf (Long.MAX_VALUE); report the last finite upper bound, not MAX_VALUE.
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    new long[] {10, 100, Long.MAX_VALUE},
                    new long[] {50, 45, 5}
                ),
                new int[] {50, 99}
            )
        );
        inst.calculate();
        // P50 lands in the first finite bucket; P99 lands in +Inf and must not leak Long.MAX_VALUE.
        Assertions.assertEquals(new DataTable("{p=50},10|{p=99},100"), inst.getValue());
    }

    @Test
    public void testNegativeInfiniteBucketSortsWithoutThrowing() {
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    new long[] {Long.MIN_VALUE, 25, Long.MAX_VALUE},
                    new long[] {1, 49, 50}
                ),
                new int[] {50, 99}
            )
        );
        inst.calculate();
        Assertions.assertEquals(new DataTable("{p=50},25|{p=99},25"), inst.getValue());
    }

    @Test
    public void testLabeledNegativeInfiniteCompatibility() {
        BucketedValues first = new BucketedValues(
            new long[] {Long.MIN_VALUE, 25, Long.MAX_VALUE},
            new long[] {1, 10, 5}
        );
        first.getLabels().put("url", "/a");
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(first, new int[] {90})
        );
        BucketedValues second = new BucketedValues(
            new long[] {Long.MIN_VALUE, 25, Long.MAX_VALUE},
            new long[] {2, 20, 10}
        );
        second.getLabels().put("url", "/a");
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(second, new int[] {90})
        );
        inst.calculate();
        Assertions.assertEquals(new DataTable("{url=/a,p=90},25"), inst.getValue());
    }

    @Test
    public void testFunctionWithNoData() {
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    BUCKETS,
                    new long[] {
                        0,
                        0,
                        0,
                        0
                    }
                ),
                RANKS
            )
        );

        inst.calculate();
        // No samples observed in any bucket — every rank should report 0
        // rather than collapsing to the smallest bucket boundary.
        Assertions.assertEquals(new DataTable("{p=50},0|{p=90},0"), inst.getValue());
    }

    @Test
    public void testFunctionWithNoDataAndLabels() {
        BucketedValues bucketedValues = new BucketedValues(
            BUCKETS,
            new long[] {
                0,
                0,
                0,
                0
            }
        );
        bucketedValues.getLabels().put("service_name", "ai-gateway");
        PercentileFunctionInst inst = new PercentileFunctionInst();
        inst.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                bucketedValues,
                RANKS
            )
        );

        inst.calculate();
        Assertions.assertEquals(
            new DataTable("{service_name=ai-gateway,p=50},0|{service_name=ai-gateway,p=90},0"),
            inst.getValue()
        );
    }

    @Test
    public void testP99LargeCounts() {
        final PercentileFunctionInst day = new PercentileFunctionInst();
        day.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    new long[] {10, 1000},
                    new long[] {1_568_000L * 1440L, 32_000L * 1440L}
                ),
                new int[] {50, 99}
            )
        );
        day.calculate();
        Assertions.assertEquals(new DataTable("{p=50},10|{p=99},1000"), day.getValue());

        // total * 99 exceeds Long.MAX_VALUE when total = 1e17.
        final PercentileFunctionInst huge = new PercentileFunctionInst();
        huge.accept(
            MeterEntity.newService("service-test", Layer.GENERAL),
            new PercentileArgument(
                new BucketedValues(
                    new long[] {10, 1000},
                    new long[] {98_000_000_000_000_000L, 2_000_000_000_000_000L}
                ),
                new int[] {50, 99}
            )
        );
        huge.calculate();
        Assertions.assertEquals(new DataTable("{p=50},10|{p=99},1000"), huge.getValue());
    }

    private static class PercentileFunctionInst extends SumHistogramPercentileFunction {
        @Override
        public AcceptableValue<PercentileArgument> createNew() {
            return new SumHistogramPercentileFunctionTest.PercentileFunctionInst();
        }
    }
}
