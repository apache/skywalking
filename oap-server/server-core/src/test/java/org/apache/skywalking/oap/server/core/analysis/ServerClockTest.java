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

package org.apache.skywalking.oap.server.core.analysis;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ServerClockTest {
    private static final ZoneId ZONE = ZoneId.of("America/New_York");

    private TimeZone defaultTimeZone;

    @BeforeEach
    public void setTimeZone() {
        defaultTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone(ZONE));
    }

    @AfterEach
    public void restoreTimeZone() {
        TimeZone.setDefault(defaultTimeZone);
    }

    @Test
    public void testMinuteBucketsAreCompared() {
        // the seconds of the current minute make no difference
        for (final int second : new int[] {0, 59}) {
            final ServerClock clock = clockAt(ZonedDateTime.of(2026, 1, 1, 10, 0, second, 0, ZONE).toInstant());
            assertFalse(clock.isAhead(202601010959L, 1));
            assertFalse(clock.isAhead(202601011000L, 1));
            assertFalse(clock.isAhead(202601011001L, 1));
            assertTrue(clock.isAhead(202601011002L, 1));

            assertFalse(clock.isAhead(202601011000L, 0));
            assertTrue(clock.isAhead(202601011001L, 0));
        }
    }

    @Test
    public void testNextMinuteIsInTheNextYear() {
        final ServerClock clock = clockAt(ZonedDateTime.of(2026, 12, 31, 23, 59, 30, 0, ZONE).toInstant());
        assertFalse(clock.isAhead(202701010000L, 1));
        assertTrue(clock.isAhead(202701010001L, 1));
    }

    @Test
    public void testDaylightSavingTimeStarts() {
        // 03:00 follows 01:59
        final ServerClock clock = clockAt(ZonedDateTime.of(2026, 3, 8, 1, 59, 30, 0, ZONE).toInstant());
        assertFalse(clock.isAhead(202603080300L, 1));
        assertTrue(clock.isAhead(202603080301L, 1));
    }

    @Test
    public void testDaylightSavingTimeEnds() {
        // 01:00 follows 01:59
        final ServerClock clock = clockAt(
            ZonedDateTime.of(2026, 11, 1, 1, 59, 30, 0, ZONE).withEarlierOffsetAtOverlap().toInstant());
        assertFalse(clock.isAhead(202611010159L, 1));
        assertTrue(clock.isAhead(202611010200L, 1));
    }

    private static ServerClock clockAt(final Instant instant) {
        return new ServerClock(Clock.fixed(instant, ZoneOffset.UTC));
    }
}
