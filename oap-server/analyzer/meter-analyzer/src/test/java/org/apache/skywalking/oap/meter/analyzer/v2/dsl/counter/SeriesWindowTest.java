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

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SeriesWindowTest {
    private static final long MINUTE = 60_000;

    private final SeriesWindow window = new SeriesWindow();

    @Test
    void keepsTheOrderOfTheTimes() {
        window.put(2 * MINUTE, 120);
        window.put(0, 0);
        window.put(MINUTE, 60);
        assertEquals(3, window.size());
        for (int i = 0; i < 3; i++) {
            assertEquals(i * MINUTE, window.timeAt(i));
            assertEquals(i * 60, window.valueAt(i));
        }
    }

    @Test
    void replacesTheValueOfTheSameTime() {
        window.put(0, 1000);
        assertEquals(0, window.put(0, 1001));
        assertEquals(1, window.size());
        assertEquals(1001, window.valueAt(0));
    }

    @Test
    void takesTheValueNearestToTheStartOfTheRange() {
        for (int second = 0; second <= 120; second += 45) {
            window.put(second * 1000L, second);
        }
        assertEquals(0, window.nearestToRangeStart(45_000, MINUTE));
        // 30 s is asked for: 45 s is nearer than 0 s.
        assertEquals(1, window.nearestToRangeStart(90_000, MINUTE));
    }

    @Test
    void takesTheOlderOneOfTwoEquallyNear() {
        window.put(0, 0);
        window.put(40_000, 40);
        window.put(80_000, 80);
        assertEquals(0, window.nearestToRangeStart(80_000, MINUTE));
    }

    @Test
    void hasNoOlderValueWithinOneSecond() {
        window.put(0, 1);
        window.put(999, 2);
        assertEquals(-1, window.nearestToRangeStart(999, MINUTE));
        assertEquals(-1, window.previous(999));
        window.put(1000, 3);
        assertEquals(0, window.nearestToRangeStart(1000, MINUTE));
        assertEquals(0, window.previous(1000));
    }

    @Test
    void previousIsTheLastOneBeforeALatePush() {
        window.put(0, 0);
        window.put(MINUTE, 60);
        window.put(3 * MINUTE, 180);
        window.put(2 * MINUTE, 120);
        assertEquals(1, window.previous(2 * MINUTE));
        assertEquals(2, window.previous(3 * MINUTE));
    }

    @Test
    void keepsTwoValuesOlderThanTheOldestUsed() {
        for (int i = 0; i < 10; i++) {
            window.put(i * MINUTE, i);
        }
        window.dropOlderThan(1);
        assertEquals(10, window.size());
        window.dropOlderThan(8);
        assertEquals(4, window.size());
        assertEquals(6 * MINUTE, window.timeAt(0));
        assertEquals(9, window.valueAt(3));
    }
}
