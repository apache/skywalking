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

import java.util.Arrays;

/**
 * The received values of one series, kept for one counter call of one rule, in the order of their time. Not
 * thread-safe: the caller holds the lock of the instance for a write and the reads that belong to it.
 */
final class SeriesWindow {
    /** An older value must be at least this much older, because rates divide by whole seconds. */
    static final long MIN_ELAPSED_MILLIS = 1000;
    /** Values kept beyond the oldest one in use, for a push that arrives late. */
    private static final int KEPT_FOR_LATE_PUSH = 2;

    private long[] times = new long[4];
    private double[] values = new double[4];
    private int size;

    /**
     * Stores a received value. A value with the same time, such as that of a repeated request, is replaced.
     *
     * @param time  the time of the sample in milliseconds
     * @param value the received value
     * @return the position of the value
     */
    int put(final long time, final double value) {
        final int found = positionOf(time);
        if (found >= 0) {
            values[found] = value;
            return found;
        }
        final int position = -found - 1;
        if (size == times.length) {
            times = Arrays.copyOf(times, size * 2);
            values = Arrays.copyOf(values, size * 2);
        }
        System.arraycopy(times, position, times, position + 1, size - position);
        System.arraycopy(values, position, values, position + 1, size - position);
        times[position] = time;
        values[position] = value;
        size++;
        return position;
    }

    /**
     * @param time        the time of the newer value
     * @param rangeMillis the range of the function
     * @return the position of the value nearest to the start of the range, the older one of two equally near, or -1
     */
    int nearestToRangeStart(final long time, final long rangeMillis) {
        final long start = time - rangeMillis;
        int nearest = -1;
        for (int i = 0; i < size && times[i] <= time - MIN_ELAPSED_MILLIS; i++) {
            if (nearest >= 0 && Math.abs(start - times[i]) >= Math.abs(start - times[nearest])) {
                break;
            }
            nearest = i;
        }
        return nearest;
    }

    /**
     * @param time the time of the newer value
     * @return the position of the last value before it, or -1
     */
    int previous(final long time) {
        final int found = positionOf(time - MIN_ELAPSED_MILLIS);
        return found >= 0 ? found : -found - 2;
    }

    /**
     * @param from the time after which the values are removed
     * @param to   the time from which on they stay
     */
    void removeBetween(final long from, final long to) {
        final int first = firstFrom(from + 1);
        final int kept = Math.max(first, firstFrom(to));
        System.arraycopy(times, kept, times, first, size - kept);
        System.arraycopy(values, kept, values, first, size - kept);
        size -= kept - first;
    }

    int firstFrom(final long time) {
        final int found = positionOf(time);
        return found >= 0 ? found : -found - 1;
    }

    /**
     * Drops what no later push can need.
     *
     * @param oldestUsed the position of the oldest value the current push has used
     */
    void dropOlderThan(final int oldestUsed) {
        final int dropped = oldestUsed - KEPT_FOR_LATE_PUSH;
        if (dropped <= 0) {
            return;
        }
        System.arraycopy(times, dropped, times, 0, size - dropped);
        System.arraycopy(values, dropped, values, 0, size - dropped);
        size -= dropped;
    }

    /**
     * @param time a time in milliseconds
     * @return the position of the value with this time, or a negative number
     */
    int positionOf(final long time) {
        return Arrays.binarySearch(times, 0, size, time);
    }

    void clear() {
        size = 0;
    }

    long timeAt(final int position) {
        return times[position];
    }

    double valueAt(final int position) {
        return values[position];
    }

    int size() {
        return size;
    }
}
