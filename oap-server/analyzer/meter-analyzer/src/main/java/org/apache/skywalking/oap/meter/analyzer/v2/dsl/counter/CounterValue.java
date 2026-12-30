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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.With;

/**
 * The value of a sample on its way from the window to the counter function: the value now and the one at the start of
 * the range. Every step in between runs on both, and the function takes their difference. So {@code sum().rate()} only
 * ever compares the received series with themselves.
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class CounterValue {
    private enum Older {
        USABLE,
        /** There is none yet. */
        NONE,
        /** The value at the start of the range is from before a restart, or can't be told. The series is left out. */
        UNUSABLE
    }

    private final CounterFunction function;
    @Getter
    private final double now;
    private final double start;
    private final Older older;
    private final long elapsedMillis;
    private final boolean scaled;
    /** A series was left out, see {@link Older#UNUSABLE}. */
    @Getter
    private final boolean seriesLeftOut;
    /** The received series and the time of its value, null for the value of several. */
    private final Series series;
    private final long time;
    /** The values this one was made of, empty for the value of one received series. */
    private final List<CounterValue> parts;
    /**
     * Calculates this value again, now that its new series are known to have been 0 in the earlier pushes of their
     * group. Null when none of its series is new.
     */
    @With(AccessLevel.PACKAGE)
    private final Function<EarlierPushes, CounterValue> inKnownGroup;

    static CounterValue of(final CounterFunction function, final double now, final double start,
                           final long elapsedMillis, final boolean scaled, final Series series, final long time) {
        return new CounterValue(function, now, start, Older.USABLE, elapsedMillis, scaled, false, series, time,
            Collections.emptyList(), null);
    }

    static CounterValue withoutOlder(final CounterFunction function, final double now, final Series series,
                                     final long time) {
        return new CounterValue(function, now, 0, Older.NONE, 0, false, false, series, time,
            Collections.emptyList(), null);
    }

    static CounterValue restarted(final CounterFunction function, final double now, final Series series,
                                  final long time) {
        return new CounterValue(function, now, now, Older.UNUSABLE, 0, false, true, series, time,
            Collections.emptyList(), null);
    }

    /**
     * @param operator a step that changes one value, such as {@code * 100}
     * @return the result of the step
     */
    public CounterValue map(final DoubleUnaryOperator operator) {
        return new CounterValue(function, operator.applyAsDouble(now), operator.applyAsDouble(start), older,
            elapsedMillis, scaled, seriesLeftOut, series, time, parts,
            inKnownGroup == null ? null : earlier -> inKnownGroup.apply(earlier).map(operator));
    }

    /**
     * @param aggregation the aggregation
     * @param values      the values of one group, at least one
     * @return the value of the group. A series without a usable older value is in neither side of it.
     */
    public static CounterValue aggregate(final Aggregation aggregation, final List<CounterValue> values) {
        if (values.size() == 1) {
            return values.get(0);
        }
        return calculate(values, all -> aggregateKnown(aggregation, all));
    }

    private static CounterValue aggregateKnown(final Aggregation aggregation, final List<CounterValue> values) {
        final List<CounterValue> counted = new ArrayList<>(values.size());
        // The function is applied to the group once, with the time of the series that fits the range best.
        CounterValue nearest = null;
        for (final CounterValue value : values) {
            if (value.older == Older.USABLE) {
                counted.add(value);
                if (nearest == null || value.isNearerThan(nearest)) {
                    nearest = value;
                }
            }
        }
        if (nearest == null) {
            values.stream().filter(value -> value.older == Older.NONE).forEach(counted::add);
            if (counted.isEmpty()) {
                return values.get(0).unusable(values.get(0).now, values);
            }
            nearest = counted.get(0);
        }
        final CounterValue like = nearest;
        if (aggregation == Aggregation.MAX || aggregation == Aggregation.MIN) {
            final CounterValue extreme = extremeOf(counted, like, aggregation == Aggregation.MAX);
            return like.with(extreme.now, extreme.startLike(like), values);
        }
        return like.with(
            aggregation.of(counted.stream().mapToDouble(CounterValue::getNow)),
            aggregation.of(counted.stream().mapToDouble(value -> value.startLike(like))),
            values);
    }

    private static CounterValue calculate(final List<CounterValue> values,
                                          final Function<List<CounterValue>, CounterValue> calculation) {
        for (final CounterValue value : values) {
            if (value.inKnownGroup != null) {
                return calculateWithNew(values, calculation);
            }
        }
        return calculation.apply(values);
    }

    /**
     * New series count from 0 when others of their group are known. So they get their zeros before the values are
     * calculated, and are the same as all others then. When all are new, a larger group can still have a known one.
     */
    private static CounterValue calculateWithNew(final List<CounterValue> values,
                                                 final Function<List<CounterValue>, CounterValue> calculation) {
        final EarlierPushes earlier = new EarlierPushes();
        values.forEach(value -> value.addEarlierPushesTo(earlier));
        final CounterValue result = calculation.apply(inKnownGroup(values, earlier));
        return earlier.hasKnownSeries() ? result : result.withInKnownGroup(
            ofLargerGroup -> calculation.apply(inKnownGroup(values, ofLargerGroup)));
    }

    private static List<CounterValue> inKnownGroup(final List<CounterValue> values, final EarlierPushes earlier) {
        return values.stream()
                     .map(value -> value.inKnownGroup == null ? value : value.inKnownGroup.apply(earlier)
                         .withInKnownGroup(earlier.hasKnownSeries() ? null : value.inKnownGroup))
                     .collect(Collectors.toList());
    }

    private void addEarlierPushesTo(final EarlierPushes earlier) {
        if (series != null) {
            series.addPushesBefore(time, inKnownGroup != null, earlier);
        }
        parts.forEach(part -> part.addEarlierPushesTo(earlier));
    }

    /** The highest of several counters has no growth of its own, so max and min take the series that grows most or least. */
    private static CounterValue extremeOf(final List<CounterValue> values, final CounterValue like,
                                          final boolean highest) {
        CounterValue extreme = like;
        double extremeGrowth = like.now - like.start;
        for (final CounterValue value : values) {
            final double growth = value.now - value.startLike(like);
            if (highest ? growth > extremeGrowth : growth < extremeGrowth) {
                extreme = value;
                extremeGrowth = growth;
            }
        }
        return extreme;
    }

    /**
     * @param arithmetic the operation
     * @param right      the right side
     * @return the result of the operation
     */
    public CounterValue combine(final Arithmetic arithmetic, final CounterValue right) {
        final List<CounterValue> sides = List.of(this, right);
        return arithmetic == Arithmetic.PLUS
            ? aggregate(Aggregation.SUM, sides) : calculate(sides, known -> combineKnown(arithmetic, known));
    }

    private static CounterValue combineKnown(final Arithmetic arithmetic, final List<CounterValue> sides) {
        final CounterValue left = sides.get(0);
        final CounterValue right = sides.get(1);
        final double result = arithmetic.of(left.now, right.now);
        final boolean leftIsZero = left.now == 0 && left.start == 0;
        if (arithmetic.isMissing(left.older == Older.UNUSABLE, left.seriesLeftOut, leftIsZero,
                                 right.older == Older.UNUSABLE, right.seriesLeftOut)) {
            return left.unusable(result, sides);
        }
        if (leftIsZero && right.seriesLeftOut) {
            return left.with(0, 0, sides);
        }
        // Both sides need the past. If both are new, both were 0.
        if (left.older != right.older) {
            return left.unusable(result, sides);
        }
        if (arithmetic == Arithmetic.MINUS) {
            return left.with(result, left.start - right.startLike(left), sides);
        }
        final double past = arithmetic.of(left.start, right.start);
        if (!Double.isFinite(past)
            || Math.round(left.elapsedMillis / 1000d) != Math.round(right.elapsedMillis / 1000d)) {
            return left.unusable(result, sides);
        }
        return left.with(result, past, sides);
    }

    /**
     * @return the value of a series that restarted, although it is not lower than its older value
     */
    public CounterValue asRestarted() {
        return restarted(function, now, series, time).withInKnownGroup(
            inKnownGroup == null ? null : earlier -> inKnownGroup.apply(earlier).asRestarted());
    }

    public boolean hasResult() {
        return older == Older.USABLE;
    }

    /**
     * @return the result of the function, 0 if there is none
     */
    public double applyFunction() {
        return hasResult() ? function.resultOf(now - start, elapsedMillis, scaled) : 0;
    }

    private boolean isNearerThan(final CounterValue other) {
        final int nearer = Long.compare(
            function.distanceToRange(elapsedMillis), function.distanceToRange(other.elapsedMillis));
        if (nearer != 0) {
            return nearer < 0;
        }
        return elapsedMillis == other.elapsedMillis ? scaled && !other.scaled : elapsedMillis > other.elapsedMillis;
    }

    /**
     * Series of one group can have their older value at different times, for example when one missed a push. The
     * difference of this one is converted to the time of the other, because the function is applied to the group once.
     */
    private double startLike(final CounterValue other) {
        if (older != Older.USABLE) {
            return start;
        }
        final double factor = function.factorOf(elapsedMillis, scaled);
        final double otherFactor = function.factorOf(other.elapsedMillis, other.scaled);
        return factor == otherFactor ? start : now - (now - start) * factor / otherFactor;
    }

    private CounterValue with(final double newNow, final double newStart, final List<CounterValue> newParts) {
        return new CounterValue(function, newNow, newStart, older, elapsedMillis, scaled,
            newParts.stream().anyMatch(CounterValue::isSeriesLeftOut), null, time, newParts, null);
    }

    private CounterValue unusable(final double newNow, final List<CounterValue> newParts) {
        return new CounterValue(
            function, newNow, newNow, Older.UNUSABLE, 0, false, true, null, time, newParts, null);
    }
}
