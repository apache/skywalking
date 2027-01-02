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
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;

/**
 * The wall clock of OAP, as the common reference to tell whether the time of incoming data is plausible.
 */
@RequiredArgsConstructor
public class ServerClock {
    /**
     * Only the instant of the clock is read. {@link TimeBucket} applies the time zone.
     */
    public static final ServerClock SYSTEM = new ServerClock(Clock.systemUTC());

    /**
     * Data of the next minute is on time, when the clock of its sender is slightly ahead of the OAP clock.
     */
    public static final int TOLERATED_MINUTES_AHEAD = 1;

    private final Clock clock;

    /**
     * Compare a minute time bucket with the current minute of OAP.
     *
     * @param minuteTimeBucket in the format of yyyyMMddHHmm
     * @param toleratedMinutes the number of minutes the bucket may be ahead
     * @return true if the bucket is more than the tolerated minutes ahead of the current minute.
     */
    public boolean isAhead(final long minuteTimeBucket, final int toleratedMinutes) {
        final long now = clock.millis();
        // Time buckets are in local time, which goes back when the daylight saving time ends. The limit is then earlier
        // than the current minute, so both have to be compared.
        return minuteTimeBucket > TimeBucket.getMinuteTimeBucket(now)
            && minuteTimeBucket > TimeBucket.getMinuteTimeBucket(now + TimeUnit.MINUTES.toMillis(toleratedMinutes));
    }
}
