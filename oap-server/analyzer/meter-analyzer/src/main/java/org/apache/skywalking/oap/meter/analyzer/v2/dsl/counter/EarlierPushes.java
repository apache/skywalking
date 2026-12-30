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

/**
 * The earlier pushes of a group, as far as the windows of its series still have them. A new series of the group, such as
 * a status code that shows up for the first time, was 0 in each of them.
 */
final class EarlierPushes {
    private final SeriesWindow zeros = new SeriesWindow();
    /** A series whose first value is older than this is not new in the group, but as old as the group itself. */
    private long newFrom = Long.MAX_VALUE;
    private long knownSince = Long.MAX_VALUE;
    /** The same for the results of each inner function of a chain. */
    private long[] innerKnownSince = new long[0];

    void add(final long time) {
        zeros.put(time, 0);
    }

    /**
     * @param second the time of the second value of a series, {@link Long#MIN_VALUE} if it was known before this push
     */
    void addSecondValue(final long second) {
        newFrom = Math.min(newFrom, second);
    }

    void addKnownSince(final long since, final long[] innerSince) {
        knownSince = Math.min(knownSince, since);
        if (innerKnownSince.length == 0) {
            innerKnownSince = innerSince.clone();
            return;
        }
        for (int i = 0; i < innerSince.length; i++) {
            innerKnownSince[i] = Math.min(innerKnownSince[i], innerSince[i]);
        }
    }

    boolean hasKnownSeries() {
        return newFrom == Long.MIN_VALUE;
    }

    boolean isNew(final long firstReceived) {
        return firstReceived >= newFrom;
    }

    int size() {
        return zeros.size();
    }

    long timeAt(final int position) {
        return zeros.timeAt(position);
    }

    long getKnownSince() {
        return knownSince;
    }

    long getInnerKnownSince(final int inner) {
        return innerKnownSince[inner];
    }
}
