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
 */

package org.apache.skywalking.oap.meter.analyzer.v2.dsl;

import com.google.common.collect.ImmutableMap;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterWindow;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IrateTest {
    @Test
    void lateSampleDoesNotReplaceTheLatestSample() {
        assertEquals(0.0, irate("late", 20_000L, 200));
        assertEquals(0.0, irate("late", 10_000L, 180));
        assertEquals(10.0, irate("late", 30_000L, 300));
        assertEquals(4.0, irate("late", 40_000L, 340));
    }

    @Test
    void sameTimestampReplacesTheValue() {
        assertEquals(0.0, irate("same", 20_000L, 200));
        assertEquals(0.0, irate("same", 20_000L, 220));
        assertEquals(8.0, irate("same", 30_000L, 300));
    }

    @Test
    void replayAfterResetProducesTheSameRate() {
        for (int run = 0; run < 2; run++) {
            CounterWindow.INSTANCE.reset();
            assertEquals(0.0, irate("replay", 10_000L, 100));
            assertEquals(5.0, irate("replay", 20_000L, 150));
        }
    }

    private static double irate(final String series, final long timestamp, final double value) {
        final Sample sample = Sample.builder()
                                    .name("irate_test_total")
                                    .labels(ImmutableMap.of("series", series))
                                    .timestamp(timestamp)
                                    .value(value)
                                    .build();
        return SampleFamilyBuilder.newBuilder(sample).build().irate().samples[0].getValue();
    }
}
