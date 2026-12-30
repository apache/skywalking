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

import com.google.common.collect.ImmutableMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeriesWindowsTest {
    private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);
    private static final long HOUR = TimeUnit.HOURS.toMillis(1);

    private final AtomicLong clock = new AtomicLong(5 * HOUR);
    private final SeriesWindows windows = windowsOf(CounterFunction.increase("PT1M"));

    @Test
    void forgetsTheSeriesNobodyWritesAnyMore() {
        for (int pod = 0; pod < 20_000; pod++) {
            windows.read(key(pod), 0, pod);
        }
        for (int minute = 1; minute <= 59; minute++) {
            clock.addAndGet(MINUTE);
            windows.read(key(0), minute * MINUTE, minute);
            windows.removeIdleSeries();
        }
        assertEquals(20_000, windows.size());
        for (int minute = 60; minute <= 75; minute++) {
            clock.addAndGet(MINUTE);
            windows.read(key(0), minute * MINUTE, minute);
            windows.removeIdleSeries();
        }
        assertEquals(1, windows.size());
        // Also without a further push of the metric.
        clock.addAndGet(HOUR + 1);
        windows.removeIdleSeries();
        assertEquals(0, windows.size());
    }

    @Test
    void aSeriesThatComesBackAfterTheIdleTimeIsNew() {
        windows.read(key(1), 0, 100);
        clock.addAndGet(HOUR);
        assertTrue(windows.read(key(1), HOUR, 200).hasResult());
        clock.addAndGet(HOUR + 1);
        assertFalse(windows.read(key(1), 2 * HOUR + 1, 300).hasResult());
    }

    @Test
    void aLongRangeIsKeptForTwiceItsTime() {
        final SeriesWindows daily = windowsOf(CounterFunction.increase("PT24H"));
        daily.read(key(1), 0, 100);
        clock.addAndGet(47 * HOUR);
        daily.removeIdleSeries();
        assertEquals(1, daily.size());
        clock.addAndGet(9 * HOUR);
        daily.removeIdleSeries();
        assertEquals(0, daily.size());
    }

    @Test
    void replayedDataIsKeptByTheClockAndNotByItsOwnTime() {
        for (int minute = 0; minute <= 24 * 60; minute++) {
            windows.read(key(1), minute * MINUTE, minute * 60);
            windows.removeIdleSeries();
        }
        assertEquals(60, windows.read(key(1), (24 * 60 + 1) * MINUTE, (24 * 60 + 1) * 60).applyFunction());
    }

    /** Several senders push to one rule while idle series are removed: every push sees its own series only. */
    @Test
    void concurrentPushesAndCleanupsDoNotDisturbEachOther() throws Exception {
        final int senders = 8;
        final int pushes = 20_000;
        final AtomicBoolean done = new AtomicBoolean();
        final ExecutorService pool = Executors.newFixedThreadPool(senders + 1);
        try {
            final Future<?> cleaner = pool.submit(() -> {
                while (!done.get()) {
                    clock.addAndGet(HOUR / 10);
                    windows.removeIdleSeries();
                }
            });
            final List<Future<Integer>> running = new ArrayList<>();
            for (int sender = 1; sender <= senders; sender++) {
                final int growth = sender;
                running.add(pool.submit(() -> {
                    int compared = 0;
                    for (int i = 0; i < pushes; i++) {
                        final CounterValue value = windows.read(key(growth), i * MINUTE, (double) i * growth);
                        if (value.hasResult()) {
                            assertEquals(growth, value.applyFunction());
                            compared++;
                        }
                    }
                    return compared;
                }));
            }
            for (final Future<Integer> sender : running) {
                assertTrue(sender.get(1, TimeUnit.MINUTES) > 0);
            }
            done.set(true);
            cleaner.get(1, TimeUnit.MINUTES);
        } finally {
            done.set(true);
            pool.shutdownNow();
        }
    }

    private SeriesWindows windowsOf(final CounterFunction function) {
        return new SeriesWindows(new CounterFunction[] {function}, clock::get);
    }

    private static SeriesKey key(final int pod) {
        return new SeriesKey("r", ImmutableMap.of("pod", String.valueOf(pod)));
    }
}
