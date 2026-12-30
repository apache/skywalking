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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base;

import com.google.common.base.Strings;
import com.google.common.hash.Hashing;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.manual.relation.service.ServiceRelationServerSideMetrics;
import org.apache.skywalking.oap.server.core.analysis.manual.service.ServiceTraffic;
import org.apache.skywalking.oap.server.core.analysis.metrics.CPMMetrics;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class IndexControllerTimeSeriesTest {

    private static final IndexController CONTROLLER = IndexController.INSTANCE;

    @BeforeEach
    public void clearRegister() {
        TimeSeriesFixture.clearRegister();
    }

    @AfterEach
    public void turnOff() {
        CONTROLLER.setEnableMetricsTimeSeries(false);
        CONTROLLER.setLogicSharding(false);
        TimeSeriesFixture.clearRegister();
    }

    @Test
    public void seriesIdOfAWriteEqualsTheOneOfARead() {
        CONTROLLER.setEnableMetricsTimeSeries(true);
        final Model merged = model("service_cpm", DownSampling.Minute, CPMMetrics.class, true);
        IndexController.LogicIndicesRegister.registerRelation(merged, CONTROLLER.getTableName(merged));

        assertSeriesId("service_cpm_c3ZjLTAwMDE=.1", merged, "c3ZjLTAwMDE=.1");
        assertSeriesId("service_cpm_c3ZjLTAwMDE=_20261218_.1", merged, "c3ZjLTAwMDE=_20261218_.1");

        final String longEntity = Strings.repeat("a", 600);
        final String fullId = "service_cpm_" + longEntity;
        assertSeriesId(
            fullId.substring(0, 128) + "_" + Hashing.sha256().hashString(fullId, StandardCharsets.UTF_8),
            merged, longEntity
        );

        assertEquals("service_cpm_", writtenSeriesId(merged, null));
        assertEquals("service_cpm_", CONTROLLER.seriesId("service_cpm", ""));

        CONTROLLER.setLogicSharding(true);
        final Model standalone = model(
            "index_controller_ts_test_standalone", DownSampling.Minute, ServiceRelationServerSideMetrics.class, true);
        IndexController.LogicIndicesRegister.registerRelation(standalone, CONTROLLER.getTableName(standalone));

        assertSeriesId("c3ZjLTAwMDE=.1", standalone, "c3ZjLTAwMDE=.1");
    }

    @Test
    public void metricTableColumnOfTheMergedAndTheShardedModes() {
        final Model function = model("index_controller_ts_test_function", DownSampling.Minute, CPMMetrics.class, true);
        final Model relation = model(
            "index_controller_ts_test_relation", DownSampling.Minute, ServiceRelationServerSideMetrics.class, true);
        assertEquals(
            Map.of(IndexController.LogicIndicesRegister.METRIC_TABLE_NAME, "index_controller_ts_test_function"),
            CONTROLLER.appendTableColumn(function, new HashMap<>()));
        assertEquals(
            Map.of(IndexController.LogicIndicesRegister.METRIC_TABLE_NAME, "index_controller_ts_test_relation"),
            CONTROLLER.appendTableColumn(relation, new HashMap<>()));

        CONTROLLER.setLogicSharding(true);
        assertEquals(
            Map.of(IndexController.LogicIndicesRegister.METRIC_TABLE_NAME, "index_controller_ts_test_function"),
            CONTROLLER.appendTableColumn(function, new HashMap<>()));
        assertEquals(Map.of(), CONTROLLER.appendTableColumn(relation, new HashMap<>()));
    }

    @Test
    public void timestampsOfTheTimeBucketsAreTheirUTCTimes() {
        for (final String zone : List.of("UTC", "Pacific/Auckland", "America/Los_Angeles")) {
            withDefaultTimeZone(zone, () -> {
                assertEquals(Instant.parse("2026-12-28T10:30:15Z").toEpochMilli(),
                             IndexController.timeSeriesTimestamp(20261228103015L), zone);
                assertEquals(Instant.parse("2026-12-28T10:30:00Z").toEpochMilli(),
                             IndexController.timeSeriesTimestamp(202612281030L), zone);
                assertEquals(Instant.parse("2026-12-28T10:00:00Z").toEpochMilli(),
                             IndexController.timeSeriesTimestamp(2026122810L), zone);
                assertEquals(Instant.parse("2026-12-28T00:00:00Z").toEpochMilli(),
                             IndexController.timeSeriesTimestamp(20261228L), zone);
                // The points of the day index of 20261228 stay in that UTC day.
                assertEquals(Instant.parse("2026-12-28T23:59:00Z").toEpochMilli(),
                             IndexController.timeSeriesTimestamp(202612282359L), zone);
            });
        }
        // 02:30 doesn't exist in Los Angeles on 2026-03-08, yet it and 03:30 stay two different points.
        withDefaultTimeZone("America/Los_Angeles", () -> {
            assertEquals(Instant.parse("2026-03-08T02:30:00Z").toEpochMilli(),
                         IndexController.timeSeriesTimestamp(202603080230L));
            assertEquals(Instant.parse("2026-03-08T03:30:00Z").toEpochMilli(),
                         IndexController.timeSeriesTimestamp(202603080330L));
        });
    }

    @Test
    public void appendsTheTimeSeriesColumns() {
        CONTROLLER.setEnableMetricsTimeSeries(true);
        final Model minute = model(
            "index_controller_ts_test_columns", DownSampling.Minute, CPMMetrics.class, true);
        final Model hour = model(
            "index_controller_ts_test_columns_hour", DownSampling.Hour, CPMMetrics.class, true);
        final long tenOClock = Instant.parse("2026-12-18T10:00:00Z").toEpochMilli();
        final Set<String> ids = new HashSet<>();
        for (final String zone : List.of("UTC", "Pacific/Auckland", "America/Los_Angeles")) {
            withDefaultTimeZone(zone, () -> {
                final Map<String, Object> minuteColumns = CONTROLLER.appendTimeSeriesColumns(
                    minute, metrics("c3ZjLTAwMDE=.1", 202612181000L), new HashMap<>());
                assertEquals("minute", minuteColumns.get(IndexController.TS_GRANULARITY));
                assertEquals(tenOClock, minuteColumns.get(IndexController.TS_TIMESTAMP), zone);
                ids.add(TimeSeriesIds.id(TimeSeriesIds.Layout.TSID_HASH, Map.of(
                    IndexController.TS_SERIES_ID, (String) minuteColumns.get(IndexController.TS_SERIES_ID),
                    IndexController.TS_GRANULARITY, (String) minuteColumns.get(IndexController.TS_GRANULARITY)
                ), (Long) minuteColumns.get(IndexController.TS_TIMESTAMP)));

                final Map<String, Object> hourColumns = CONTROLLER.appendTimeSeriesColumns(
                    hour, metrics("c3ZjLTAwMDE=.1", 2026121810L), new HashMap<>());
                assertEquals("hour", hourColumns.get(IndexController.TS_GRANULARITY));
                assertEquals(tenOClock, hourColumns.get(IndexController.TS_TIMESTAMP), zone);
            });
        }
        assertEquals(1, ids.size(), ids::toString);
    }

    @Test
    public void metadataMetricsUseTheMetaTable() {
        final Model traffic = model(
            "index_controller_ts_test_traffic", DownSampling.Minute, ServiceTraffic.class, false);
        final Model oal = model("index_controller_ts_test_oal", DownSampling.Minute, CPMMetrics.class, true);

        CONTROLLER.setEnableMetricsTimeSeries(true);
        assertEquals("metrics-meta", CONTROLLER.getTableName(traffic));
        assertEquals("metrics-all", CONTROLLER.getTableName(oal));

        CONTROLLER.setEnableMetricsTimeSeries(false);
        assertEquals("metrics-all", CONTROLLER.getTableName(traffic));
        assertEquals("metrics-all", CONTROLLER.getTableName(oal));
    }

    @Test
    public void rejectsATableOfBothKinds() {
        CONTROLLER.setEnableMetricsTimeSeries(true);
        final String table = "index_controller_ts_test_mixed";
        IndexController.LogicIndicesRegister.registerRelation(
            model("index_controller_ts_test_mixed_oal", DownSampling.Minute, CPMMetrics.class, true), table);

        final Model traffic = model(
            "index_controller_ts_test_mixed_traffic", DownSampling.Minute, ServiceTraffic.class, false);
        assertThrows(
            IllegalArgumentException.class,
            () -> IndexController.LogicIndicesRegister.registerRelation(traffic, table)
        );
    }

    private static void assertSeriesId(final String expected, final Model model, final String entityId) {
        assertEquals(expected, writtenSeriesId(model, entityId));
        assertEquals(expected, CONTROLLER.seriesId(model.getName(), entityId));
    }

    private static Object writtenSeriesId(final Model model, final String entityId) {
        return CONTROLLER.appendTimeSeriesColumns(model, metrics(entityId, 202612181000L), new HashMap<>())
                         .get(IndexController.TS_SERIES_ID);
    }

    private static void withDefaultTimeZone(final String zone, final Runnable run) {
        final TimeZone defaultTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone(zone));
        try {
            run.run();
        } finally {
            TimeZone.setDefault(defaultTimeZone);
        }
    }

    private static ServiceRelationServerSideMetrics metrics(final String entityId, final long timeBucket) {
        final ServiceRelationServerSideMetrics metrics = new ServiceRelationServerSideMetrics();
        metrics.setEntityId(entityId);
        metrics.setTimeBucket(timeBucket);
        return metrics;
    }

    private static Model model(final String name,
                               final DownSampling downSampling,
                               final Class<?> streamClass,
                               final boolean timeRelativeID) {
        return new Model(name, List.of(), 0, downSampling, false, streamClass, timeRelativeID, null, null, null);
    }
}
