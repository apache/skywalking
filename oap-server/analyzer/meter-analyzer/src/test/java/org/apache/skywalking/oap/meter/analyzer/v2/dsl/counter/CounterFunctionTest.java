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

package org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CounterFunctionTest {

    /** One request a second: whatever the push interval is, a minute has 60 and a second has 1. */
    @ParameterizedTest
    @ValueSource(ints = {5, 10, 15, 20, 25, 30, 40, 45, 60, 90, 300})
    void doesNotDependOnThePushInterval(final int seconds) {
        assertEquals(60, lastOf(CounterFunction.increase("PT1M"), seconds), 1e-9);
        assertEquals(1, lastOf(CounterFunction.rate("PT1M"), seconds), 1e-9);
        assertEquals(1, lastOf(CounterFunction.irate(), seconds), 1e-9);
    }

    @ParameterizedTest
    @ValueSource(longs = {1_500, 15_020, 15_999})
    void ratesUseTheFractionsOfASecond(final long millis) {
        for (final CounterFunction function : List.of(CounterFunction.rate("PT1M"), CounterFunction.irate())) {
            assertEquals(2, function.resultOf(2 * millis / 1000d, millis, false), 1e-9);
            assertEquals(1000d / millis, function.factorOf(millis, false), 1e-9);
        }
    }

    @Test
    void increaseIsNotScaledBeforeTheSeriesIsKnownForTheRange() {
        final CounterFunction increase = CounterFunction.increase("PT5M");
        assertEquals(60, increase.resultOf(60, 60_000, increase.isScaled(60_000, 60_000)));
    }

    @Test
    void increaseIsNotScaledForJitter() {
        final CounterFunction increase = CounterFunction.increase("PT1M");
        assertEquals(8, increase.resultOf(8, 60_010, increase.isScaled(60_010, 60_010)));
        assertEquals(8, increase.resultOf(8, 59_980, increase.isScaled(59_980, 119_990)));
    }

    private static double lastOf(final CounterFunction function, final int seconds) {
        final SeriesWindow window = new SeriesWindow();
        double result = 0;
        for (int i = 0; i < 40; i++) {
            final long time = i * seconds * 1000L;
            final int now = window.put(time, 100 + i * seconds);
            final int older = function.olderValue(window, time);
            if (older >= 0) {
                final long elapsed = time - window.timeAt(older);
                result = function.resultOf(
                    window.valueAt(now) - window.valueAt(older), elapsed, function.isScaled(elapsed, time));
                window.dropOlderThan(older);
            }
        }
        return result;
    }
}
