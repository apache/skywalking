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

package org.apache.skywalking.oap.server.storage.plugin.jdbc.common.dao;

import java.util.List;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.manual.service.ServiceTraffic;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.joda.time.DateTime;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JDBCMetricsDAOTest {
    private static final int TTL = 7;
    private static final DateTime TODAY = new DateTime(2026, 12, 31, 0, 0);

    private final JDBCMetricsDAO dao = new JDBCMetricsDAO(null, null);

    @Test
    void cachedRowExpiresWithItsDayTableAtAnyTimeOfDay() {
        for (final DownSampling downSampling : List.of(DownSampling.Minute, DownSampling.Hour)) {
            for (int hour = 0; hour < 24; hour++) {
                final DateTime now = TODAY.plusHours(hour).plusMinutes(30);
                for (int rowHour = 0; rowHour < 24; rowHour++) {
                    final String message = downSampling + " row of hour " + rowHour + " at " + now;
                    // The table that is dropped today, and the oldest one that is still read.
                    assertTrue(isExpired(downSampling, TODAY.minusDays(TTL).plusHours(rowHour), now, TTL), message);
                    assertFalse(isExpired(downSampling, TODAY.minusDays(TTL - 1).plusHours(rowHour), now, TTL), message);
                }
            }
        }
    }

    @Test
    void lastMinuteOfADayBelongsToThatDay() {
        final DateTime afterMidnight = TODAY.plusMinutes(1);
        assertTrue(isExpired(DownSampling.Minute, TODAY.minusDays(TTL - 1).minusMinutes(1), afterMidnight, TTL));
        assertFalse(isExpired(DownSampling.Minute, TODAY.minusDays(TTL - 1), afterMidnight, TTL));
        assertFalse(isExpired(DownSampling.Minute, TODAY.minusDays(TTL - 1), TODAY.plusDays(1).minusMinutes(1), TTL));
    }

    @Test
    void ttlOfOneDayKeepsToday() {
        final DateTime now = TODAY.plusHours(12);
        assertTrue(isExpired(DownSampling.Minute, TODAY.minusMinutes(1), now, 1));
        assertFalse(isExpired(DownSampling.Minute, TODAY, now, 1));
        assertFalse(isExpired(DownSampling.Minute, now, now, 1));
        assertFalse(isExpired(DownSampling.Day, TODAY, now, 1));
        assertTrue(isExpired(DownSampling.Day, TODAY.minusDays(1), now, 1));
    }

    private boolean isExpired(final DownSampling downSampling, final DateTime row, final DateTime now, final int ttl) {
        final Model model = new Model(
            ServiceTraffic.INDEX_NAME, List.of(), 0, downSampling, false, ServiceTraffic.class, false, null, null, null);
        final ServiceTraffic service = new ServiceTraffic();
        service.setTimeBucket(TimeBucket.getTimeBucket(row.getMillis(), downSampling));
        return dao.isExpiredCache(model, service, now.getMillis(), ttl);
    }
}
