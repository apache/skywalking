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
 * One received series in the windows of one counter call: its values, and since when it is known. A write and the reads
 * that belong to it are one step under the lock of the series.
 */
final class Series {
    private final SeriesWindow window = new SeriesWindow();
    /** Every value before it is a 0 of {@link #startAtZero}. */
    private long firstReceived = Long.MAX_VALUE;
    private long knownSince = Long.MAX_VALUE;
    private long lastWritten;
    /** No push was compared yet since the first value came, so it is not known whether it has a known group. */
    private boolean isNew;
    private boolean removed;
    /** Null as long as no chained functions were applied. */
    private InnerResults[] innerResults;

    /** What is known about the results of an inner function of a chain, which are calculated again for every push. */
    private static final class InnerResults {
        private long since = Long.MAX_VALUE;
        /** The oldest one the next function has used last. It never needs an older one. */
        private long usedFrom = Long.MIN_VALUE;
    }

    /**
     * Stores a value without a result for it.
     *
     * @param time        the time of the sample
     * @param value       the received value
     * @param clockMillis the clock of the OAP
     * @param idleMillis  the time after which a series nobody wrote is forgotten
     * @return false if the series was removed meanwhile and has to be looked up again
     */
    synchronized boolean store(final long time, final double value, final long clockMillis, final long idleMillis) {
        if (removed) {
            return false;
        }
        write(time, value, clockMillis, idleMillis);
        return true;
    }

    /**
     * Stores a value and compares it with the older one the functions ask for.
     *
     * @param functions   the functions applied to the series one after the other, the inner one first
     * @param time        the time of the sample
     * @param value       the received value
     * @param clockMillis the clock of the OAP
     * @param idleMillis  the time after which a series nobody wrote is forgotten
     * @return the value now and at the start of the range, or null if the series was removed meanwhile and has to be
     *     looked up again
     */
    synchronized CounterValue read(final CounterFunction[] functions, final long time, final double value,
                                   final long clockMillis, final long idleMillis) {
        if (removed) {
            return null;
        }
        write(time, value, clockMillis, idleMillis);
        final CounterValue result = compare(functions, time, value);
        if (!isNew) {
            return result;
        }
        isNew = false;
        return result.withInKnownGroup(earlier -> startAtZero(earlier, functions, time, value));
    }

    private CounterValue compare(final CounterFunction[] functions, final long time, final double value) {
        if (functions.length > 1) {
            return readChain(functions, time);
        }
        final CounterFunction function = functions[0];
        final int older = function.olderValue(window, time);
        if (older < 0) {
            return CounterValue.withoutOlder(function, value, this, time);
        }
        final double start = window.valueAt(older);
        final long elapsed = time - window.timeAt(older);
        window.dropOlderThan(older);
        if (start > value) {
            return CounterValue.restarted(function, value, this, time);
        }
        return CounterValue.of(
            function, value, start, elapsed, function.isScaled(elapsed, time - knownSince), this, time);
    }

    /**
     * This series is new in a group that is known already, such as a status code that shows up for the first time. It
     * was 0 in every earlier push of the group, as if its sender had sent that.
     */
    private synchronized CounterValue startAtZero(final EarlierPushes earlier, final CounterFunction[] functions,
                                                  final long time, final double value) {
        if (earlier.isNew(firstReceived)) {
            for (int i = 0; i < earlier.size() && earlier.timeAt(i) < firstReceived; i++) {
                window.put(earlier.timeAt(i), 0);
            }
        }
        if (window.timeAt(0) < firstReceived) {
            knownSince = Math.min(knownSince, earlier.getKnownSince());
            for (int i = 0; i < functions.length - 1; i++) {
                innerResults[i].since = Math.min(innerResults[i].since, earlier.getInnerKnownSince(i));
                innerResults[i].usedFrom = Long.MIN_VALUE;
            }
        }
        return compare(functions, time, value);
    }

    /**
     * @param time        the time of the value of this push
     * @param inFirstPush true if the first value of the series came with this push
     * @param earlier     gets the times of all values before it
     */
    synchronized void addPushesBefore(final long time, final boolean inFirstPush, final EarlierPushes earlier) {
        for (int i = 0; i < window.size() && window.timeAt(i) < time; i++) {
            earlier.add(window.timeAt(i));
        }
        if (inFirstPush) {
            // The senders in one push can have different times, so an older value alone does not make the others new.
            // A series that starts when this one has its second value was not there at the first.
            final int second = window.firstFrom(firstReceived + 1);
            earlier.addSecondValue(second < window.size() ? window.timeAt(second) : Long.MAX_VALUE);
        } else {
            earlier.addSecondValue(Long.MIN_VALUE);
        }
        earlier.addKnownSince(knownSince, innerResults == null
            ? new long[0] : Arrays.stream(innerResults).mapToLong(known -> known.since).toArray());
    }

    /**
     * For {@code r.increase('PT1M').increase('PT5M')} the two values are the results of the inner function now and at
     * the start of the outer range. Both are calculated from the received values, no result is stored.
     */
    private CounterValue readChain(final CounterFunction[] functions, final long time) {
        final int last = functions.length - 1;
        if (innerResults == null) {
            innerResults = new InnerResults[last];
            Arrays.setAll(innerResults, i -> new InnerResults());
        }
        final SeriesWindow[] inputs = new SeriesWindow[functions.length];
        inputs[0] = window;
        for (int i = 0; i < last; i++) {
            inputs[i + 1] = resultsOf(functions[i], inputs[i], i);
        }
        final CounterFunction function = functions[last];
        final int now = inputs[last].positionOf(time);
        if (now < 0) {
            final boolean hasNoOlder = functions[0].olderValue(window, time) < 0;
            return hasNoOlder || inputs[1].positionOf(time) >= 0
                ? CounterValue.withoutOlder(function, 0, this, time) : CounterValue.restarted(function, 0, this, time);
        }
        final double value = inputs[last].valueAt(now);
        final int older = function.olderValue(inputs[last], time);
        if (older < 0) {
            return CounterValue.withoutOlder(function, value, this, time);
        }
        final double start = inputs[last].valueAt(older);
        final long elapsed = time - inputs[last].timeAt(older);
        long used = time;
        for (int i = last; i >= 0; i--) {
            used = inputs[i].timeAt(functions[i].olderValue(inputs[i], used));
            if (i > 0) {
                innerResults[i - 1].usedFrom = used;
            }
        }
        window.dropOlderThan(window.positionOf(used));
        return CounterValue.of(
            function, value, start, elapsed, function.isScaled(elapsed, time - innerResults[last - 1].since), this,
            time);
    }

    /**
     * Calculates the results of an inner function, but none older than the last one that was used: the received values
     * that tell whether it had a result can be dropped already.
     */
    private SeriesWindow resultsOf(final CounterFunction function, final SeriesWindow input, final int inner) {
        final InnerResults known = innerResults[inner];
        final long inputSince = inner == 0 ? knownSince : innerResults[inner - 1].since;
        final SeriesWindow results = new SeriesWindow();
        for (int i = 0; i < input.size(); i++) {
            final long time = input.timeAt(i);
            if (time < known.usedFrom) {
                continue;
            }
            final int older = function.olderValue(input, time);
            // Only a received value is a counter, whose fall is a restart. A growth rises and falls.
            if (older < 0 || inner == 0 && input.valueAt(older) > input.valueAt(i)) {
                continue;
            }
            final long elapsed = time - input.timeAt(older);
            results.put(time, function.resultOf(input.valueAt(i) - input.valueAt(older), elapsed,
                function.isScaled(elapsed, time - inputSince)));
            known.since = Math.min(known.since, time);
        }
        return results;
    }

    private void write(final long time, final double value, final long clockMillis, final long idleMillis) {
        if (firstReceived != Long.MAX_VALUE && clockMillis - lastWritten > idleMillis) {
            window.clear();
            firstReceived = Long.MAX_VALUE;
            knownSince = Long.MAX_VALUE;
            innerResults = null;
        }
        lastWritten = clockMillis;
        if (time < firstReceived) {
            // A value that comes late shows that the zeros after it were wrong.
            window.removeBetween(time, firstReceived);
            firstReceived = time;
            knownSince = Math.min(knownSince, time);
            isNew = true;
        }
        window.put(time, value);
    }

    synchronized boolean removeIfIdle(final long clockMillis, final long idleMillis) {
        removed = clockMillis - lastWritten > idleMillis;
        return removed;
    }
}
