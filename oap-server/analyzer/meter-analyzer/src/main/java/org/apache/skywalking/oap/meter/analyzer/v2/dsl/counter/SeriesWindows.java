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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The windows of one metric in one counter call of one rule, a window for each received series. The compiled rule owns
 * them, so no other rule, call or older version of the rule can write into them, and they go away with the rule.
 */
public final class SeriesWindows {
    private static final long MIN_IDLE_MILLIS = TimeUnit.HOURS.toMillis(1);
    private static final int CLEANUPS_PER_IDLE_TIME = 6;

    private final CounterFunction[] functions;
    private final long idleMillis;
    private final LongSupplier clock;
    private final ConcurrentHashMap<SeriesKey, Series> seriesByKey = new ConcurrentHashMap<>();
    private final AtomicLong nextCleanup;

    /**
     * @param functions the functions the metric goes through one after the other, the inner one first
     */
    public SeriesWindows(final CounterFunction[] functions) {
        this(functions, () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }

    SeriesWindows(final CounterFunction[] functions, final LongSupplier clock) {
        this.functions = functions.clone();
        this.clock = clock;
        long range = 0;
        for (final CounterFunction function : functions) {
            range += function.getRangeMillis();
        }
        this.idleMillis = Math.max(MIN_IDLE_MILLIS, 2 * range);
        this.nextCleanup = new AtomicLong(clock.getAsLong() + idleMillis / CLEANUPS_PER_IDLE_TIME);
    }

    /**
     * Stores a value that needs no result, because the push has a newer one of the same series.
     *
     * @param key   the received series
     * @param time  the time of the sample
     * @param value the received value
     */
    public void store(final SeriesKey key, final long time, final double value) {
        final long now = clock.getAsLong();
        while (!seriesOf(key).store(time, value, now, idleMillis)) {
            Thread.onSpinWait();
        }
    }

    /**
     * Stores a value and compares it with the older one the functions ask for.
     *
     * @param key   the received series
     * @param time  the time of the sample
     * @param value the received value
     * @return the value now and at the start of the range
     */
    public CounterValue read(final SeriesKey key, final long time, final double value) {
        final long now = clock.getAsLong();
        CounterValue result = seriesOf(key).read(functions, time, value, now, idleMillis);
        while (result == null) {
            Thread.onSpinWait();
            result = seriesOf(key).read(functions, time, value, now, idleMillis);
        }
        return result;
    }

    private Series seriesOf(final SeriesKey key) {
        final Series series = seriesByKey.get(key);
        return series == null ? seriesByKey.computeIfAbsent(key, unused -> new Series()) : series;
    }

    /**
     * Forgets the series nobody wrote for a long time. Called for every push, also when the metric is not in it, and
     * does nothing until the next cleanup is due.
     */
    public void removeIdleSeries() {
        final long now = clock.getAsLong();
        final long due = nextCleanup.get();
        if (now < due || !nextCleanup.compareAndSet(due, now + idleMillis / CLEANUPS_PER_IDLE_TIME)) {
            return;
        }
        seriesByKey.values().removeIf(series -> series.removeIfIdle(now, idleMillis));
    }

    int size() {
        return seriesByKey.size();
    }
}
