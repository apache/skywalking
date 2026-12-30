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

import java.time.Duration;
import java.time.format.DateTimeParseException;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.ToString;

/**
 * {@code increase(range)}, {@code rate(range)} or {@code irate()}: which older value of a series it takes, and what it
 * makes of the difference between the two.
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
@EqualsAndHashCode
@ToString
public final class CounterFunction {
    /** Pushes of a fixed interval come with some milliseconds of jitter. */
    private static final long JITTER_MILLIS = 500;

    private enum Kind {
        INCREASE, RATE, IRATE
    }

    private final Kind kind;
    private final long rangeMillis;

    public static CounterFunction increase(final String range) {
        return new CounterFunction(Kind.INCREASE, parseRange(range));
    }

    public static CounterFunction rate(final String range) {
        return new CounterFunction(Kind.RATE, parseRange(range));
    }

    public static CounterFunction irate() {
        return new CounterFunction(Kind.IRATE, 0);
    }

    private static long parseRange(final String range) {
        final long millis;
        try {
            millis = Duration.parse(range).toMillis();
        } catch (final DateTimeParseException e) {
            throw new IllegalArgumentException("'" + range + "' is no duration such as 'PT1M'", e);
        }
        if (millis <= 0) {
            throw new IllegalArgumentException("The range '" + range + "' must be longer than 0");
        }
        return millis;
    }

    /**
     * @param window the window of the series
     * @param time   the time of the newer value
     * @return the position of the older value to compare with, or -1 when there is none
     */
    int olderValue(final SeriesWindow window, final long time) {
        return kind == Kind.IRATE ? window.previous(time) : window.nearestToRangeStart(time, rangeMillis);
    }

    /**
     * An increase over another time than the range is scaled to the range, but only once the series is known for the
     * whole range: before that, the growth since it was first seen is all there is.
     *
     * @param elapsedMillis the time between the two values
     * @param knownMillis   the time since the series was first seen
     * @return true if the difference has to be scaled to the range
     */
    boolean isScaled(final long elapsedMillis, final long knownMillis) {
        return kind == Kind.INCREASE
            && knownMillis >= rangeMillis - JITTER_MILLIS
            && Math.round(elapsedMillis / 1000d) * 1000 != rangeMillis;
    }

    /**
     * @param difference    the newer value minus the older one
     * @param elapsedMillis the time between the two values, at least one second
     * @param scaled        the result of {@link #isScaled}
     * @return the result of the function
     */
    double resultOf(final double difference, final long elapsedMillis, final boolean scaled) {
        if (kind == Kind.INCREASE) {
            return scaled ? difference * rangeMillis / elapsedMillis : difference;
        }
        return difference / (elapsedMillis / 1000d);
    }

    /**
     * @param elapsedMillis the time between the two values, at least one second
     * @param scaled        the result of {@link #isScaled}
     * @return what one unit of difference adds to the result, to compare series with different older times
     */
    double factorOf(final long elapsedMillis, final boolean scaled) {
        if (kind == Kind.INCREASE) {
            return scaled ? (double) rangeMillis / elapsedMillis : 1;
        }
        return 1d / (elapsedMillis / 1000d);
    }

    long distanceToRange(final long elapsedMillis) {
        return Math.abs(elapsedMillis - rangeMillis);
    }

    long getRangeMillis() {
        return rangeMillis;
    }
}
