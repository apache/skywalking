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

import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.Test;

import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.METRIC_TABLE;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.PLAIN_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_PLAIN_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_SYNTHETIC_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.SYNTHETIC_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.SERIES_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TIMESTAMP;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class TimeSeriesIdsTest {
    /**
     * The routing hash {@code TsidExtractingIdFieldMapperTests} of Elasticsearch fixes for its pinned values.
     */
    private static final int ROUTING_HASH = 7;

    /**
     * Bytes layout SYNTHETIC appends to the {@code _tsid}: the reversed timestamp and the routing hash.
     */
    private static final int SYNTHETIC_SUFFIX_LENGTH = 12;

    private static final long DEFAULT_TIMESTAMP = Instant.parse("2022-01-01T01:00:00Z").toEpochMilli();

    /**
     * The keyword-only cases of {@code TsidExtractingIdFieldMapperTests} in Elasticsearch v9.6.0.
     */
    private static final List<PinnedCase> PINNED_CASES = List.of(
        new PinnedCase(
            Map.of("r1", "cat"), DEFAULT_TIMESTAMP,
            "BwAAAKjcFfi45iV3AAABfhMmioA",
            "JJSLNivCxv3hDTQtWd6qGUwGlT_5e6_NYGOZWULpmMG9IAlZlH___oHs2XV_AAAABw"
        ),
        new PinnedCase(
            Map.of("r1", "cat"), Instant.parse("2022-01-01T01:00:01Z").toEpochMilli(),
            "BwAAAKjcFfi45iV3AAABfhMmjmg",
            "JJSLNivCxv3hDTQtWd6qGUwGlT_5e6_NYGOZWULpmMG9IAlZlH___oHs2XGXAAAABw"
        ),
        new PinnedCase(
            Map.of("r1", "cat"), Instant.parse("1970-01-01T00:00:00Z").toEpochMilli(),
            "BwAAAKjcFfi45iV3AAAAAAAAAAA",
            "JJSLNivCxv3hDTQtWd6qGUwGlT_5e6_NYGOZWULpmMG9IAlZlH__________AAAABw"
        ),
        new PinnedCase(
            Map.of("r1", "cat"), Instant.parse("-9998-01-01T00:00:00Z").toEpochMilli(),
            "BwAAAKjcFfi45iV3__6oggRgGAA",
            "JJSLNivCxv3hDTQtWd6qGUwGlT_5e6_NYGOZWULpmMG9IAlZlIABV337n-f_AAAABw"
        ),
        new PinnedCase(
            Map.of("r1", "cat"), Instant.parse("9998-01-01T00:00:00Z").toEpochMilli(),
            "BwAAAKjcFfi45iV3AADmaSK9hAA",
            "JJSLNivCxv3hDTQtWd6qGUwGlT_5e6_NYGOZWULpmMG9IAlZlH__GZbdQnv_AAAABw"
        ),
        new PinnedCase(
            Map.of("r2", "cat"), DEFAULT_TIMESTAMP,
            "BwAAAB0iuE1-sOQpAAABfhMmioA",
            "JNY_frTR9GmCbhXgK4Y8W44GlT_5e6_NYGOZWULpmMG9IAlZlH___oHs2XV_AAAABw"
        ),
        new PinnedCase(
            Map.of("o.r3", "cat"), DEFAULT_TIMESTAMP,
            "BwAAAC1h1gf2J5a8AAABfhMmioA",
            "JEyfZsJIp3UNyfWG-4SjKFIGlT_5e6_NYGOZWULpmMG9IAlZlH___oHs2XV_AAAABw"
        ),
        new PinnedCase(
            Map.of("r1", "cat", "k1", "dog"), DEFAULT_TIMESTAMP,
            "BwAAACrEiVgZlSsYAAABfhMmioA",
            "KJQKpjU9U63jhh-eNJ1f8bipyU08BpU_-ZJxnTYtoe9Lsg-QvzL-qOZ___6B7Nl1fwAAAAc"
        ),
        new PinnedCase(
            Map.of("r1", "cat", "k1", "pumpkin"), DEFAULT_TIMESTAMP,
            "BwAAAG8GX8-0QcFxAAABfhMmioA",
            "KJQKpjU9U63jhh-eNJ1f8bibzw1JBpU_-VsHjSz5HC1yy_swPEM1iGp___6B7Nl1fwAAAAc"
        ),
        new PinnedCase(
            Map.of("r1", "cat", "k1", ""), DEFAULT_TIMESTAMP,
            "BwAAAMna58i6D-Q6AAABfhMmioA",
            "KJQKpjU9U63jhh-eNJ1f8bhaCD7uBpU_-SWGG0Uv9tZ1mLO2gi9rC1J___6B7Nl1fwAAAAc"
        ),
        new PinnedCase(
            Map.of("r1", "cat", "k2", "dog"), DEFAULT_TIMESTAMP,
            "BwAAAFqlzAuv-06kAAABfhMmioA",
            "KB9H-tGrL_UzqMcqXcgBtzypyU08BpU_-ZJxnTYtoe9Lsg-QvzL-qOZ___6B7Nl1fwAAAAc"
        ),
        new PinnedCase(
            Map.of("r1", "cat", "o.k3", "dog"), DEFAULT_TIMESTAMP,
            "BwAAAC_VhridAKDUAAABfhMmioA",
            "KGXATwN7ISd1_EycFRJ9h6qpyU08BpU_-ZJxnTYtoe9Lsg-QvzL-qOZ___6B7Nl1fwAAAAc"
        ),
        new PinnedCase(
            Map.of("o.r3", "cat", "o.k3", "dog"), DEFAULT_TIMESTAMP,
            "BwAAAEwfL7x__2oPAAABfhMmioA",
            "KJaYZVZz8plfkEvvPBpi1EWpyU08BpU_-ZJxnTYtoe9Lsg-QvzL-qOZ___6B7Nl1fwAAAAc"
        )
    );

    @Test
    public void tsidEqualsThePinnedValuesOfElasticsearch() {
        for (final PinnedCase c : PINNED_CASES) {
            final byte[] synthetic = Base64.getUrlDecoder().decode(c.synthetic);
            final byte[] expected = Arrays.copyOf(synthetic, synthetic.length - SYNTHETIC_SUFFIX_LENGTH);
            assertArrayEquals(expected, TimeSeriesIds.tsid(c.dimensions), c.dimensions.toString());
        }
    }

    @Test
    public void tsidHashIdEqualsThePinnedValuesOfElasticsearch() {
        for (final PinnedCase c : PINNED_CASES) {
            assertEquals(
                c.tsidHash,
                TimeSeriesIds.id(TimeSeriesIds.Layout.TSID_HASH, c.dimensions, c.timestamp, ROUTING_HASH),
                c.dimensions + " @ " + c.timestamp
            );
        }
    }

    @Test
    public void syntheticIdEqualsThePinnedValuesOfElasticsearch() {
        for (final PinnedCase c : PINNED_CASES) {
            assertEquals(
                c.synthetic,
                TimeSeriesIds.id(TimeSeriesIds.Layout.SYNTHETIC, c.dimensions, c.timestamp, ROUTING_HASH),
                c.dimensions + " @ " + c.timestamp
            );
        }
    }

    /**
     * The {@code _id}s the bulk responses of Elasticsearch 8.18.8 (layout TSID_HASH) and 9.6.0 (layout SYNTHETIC) gave the documents
     * of two and of three dimensions.
     */
    @Test
    public void idEqualsTheBulkResponseOfElasticsearch() {
        final Map<String, String> sorted = new LinkedHashMap<>();
        sorted.put(IndexController.TS_GRANULARITY, "minute");
        sorted.put(IndexController.TS_SERIES_ID, SERIES_ID);
        final Map<String, String> reversed = new LinkedHashMap<>();
        reversed.put(IndexController.TS_SERIES_ID, SERIES_ID);
        reversed.put(IndexController.TS_GRANULARITY, "minute");
        for (final Map<String, String> dimensions : List.of(sorted, reversed)) {
            assertEquals(
                TSID_HASH_ID,
                TimeSeriesIds.id(TimeSeriesIds.Layout.TSID_HASH, dimensions, TIMESTAMP),
                dimensions.keySet().toString()
            );
            assertEquals(
                SYNTHETIC_ID,
                TimeSeriesIds.id(TimeSeriesIds.Layout.SYNTHETIC, dimensions, TIMESTAMP),
                dimensions.keySet().toString()
            );
        }
        final Map<String, String> table = Map.of(
            IndexController.TS_GRANULARITY, "minute", IndexController.TS_SERIES_ID, SERIES_ID,
            IndexController.LogicIndicesRegister.METRIC_TABLE_NAME, METRIC_TABLE);
        assertEquals(TABLE_TSID_HASH_ID, TimeSeriesIds.id(TimeSeriesIds.Layout.TSID_HASH, table, TIMESTAMP));
        assertEquals(TABLE_SYNTHETIC_ID, TimeSeriesIds.id(TimeSeriesIds.Layout.SYNTHETIC, table, TIMESTAMP));
    }

    /**
     * The {@code _id}s the bulk responses of Elasticsearch 8.5.0 and 8.12.2 (layout PLAIN_TSID_HASH) gave the documents
     * of two dimensions, of three dimensions, of a non-ASCII series and of series of 206 and 506 bytes, whose length
     * takes two bytes.
     */
    @Test
    public void plainTsidHashIdEqualsTheBulkResponseOfElasticsearch() {
        final Map<String, String> table = Map.of(
            IndexController.TS_GRANULARITY, "minute", IndexController.TS_SERIES_ID, SERIES_ID,
            IndexController.LogicIndicesRegister.METRIC_TABLE_NAME, METRIC_TABLE);
        final Map<String, String> nonAscii = Map.of(
            IndexController.TS_GRANULARITY, "minute", IndexController.TS_SERIES_ID, "service_cpm_\u670d\u52a1\u00e4\ud83d\ude80.1");
        final Map<Map<String, String>, String> cases = Map.of(
            Map.of(IndexController.TS_GRANULARITY, "minute", IndexController.TS_SERIES_ID, SERIES_ID), PLAIN_TSID_HASH_ID,
            table, TABLE_PLAIN_TSID_HASH_ID,
            nonAscii, "Snikf1dYNrQzIRrNAAABoob8IEA",
            Map.of(IndexController.TS_GRANULARITY, "minute",
                   IndexController.TS_SERIES_ID, "service_cpm_" + "long-entity-".repeat(16) + ".1"),
            "1C_9sNDb-_gJnEGtAAABoob8IEA",
            Map.of(IndexController.TS_GRANULARITY, "minute",
                   IndexController.TS_SERIES_ID, "service_cpm_" + "long-entity-".repeat(41) + ".1"),
            "qMnqL5TlI2QIn9anAAABoob8IEA");
        cases.forEach((dimensions, expected) -> assertEquals(
            expected, TimeSeriesIds.id(TimeSeriesIds.Layout.PLAIN_TSID_HASH, dimensions, TIMESTAMP), dimensions::toString));
    }

    /**
     * The series IDs built from the {@code _id} of any of the pinned timestamps of one series give the pinned
     * {@code _id} of every other one.
     */
    @Test
    public void seriesIdsEqualTheIdOfEveryTimestamp() {
        // The pinned cases of r1=cat at five timestamps.
        final List<PinnedCase> cat = PINNED_CASES.subList(0, 5);
        final Map<String, String> dimensions = Map.of(
            IndexController.TS_GRANULARITY, "minute", IndexController.TS_SERIES_ID, SERIES_ID);
        final Random random = new Random(20261218L);
        for (final TimeSeriesIds.Layout layout : List.of(TimeSeriesIds.Layout.TSID_HASH, TimeSeriesIds.Layout.SYNTHETIC)) {
            for (final PinnedCase from : cat) {
                final TimeSeriesIds.SeriesIds ids = new TimeSeriesIds.SeriesIds(
                    layout, TimeSeriesIds.id(layout, from.dimensions, from.timestamp, ROUTING_HASH));
                for (final PinnedCase to : cat) {
                    assertEquals(layout == TimeSeriesIds.Layout.TSID_HASH ? to.tsidHash : to.synthetic, ids.id(to.timestamp),
                                 layout + " " + from.timestamp + " -> " + to.timestamp);
                }
            }
        }
        final Map<TimeSeriesIds.Layout, String> fixtureIds = Map.of(
            TimeSeriesIds.Layout.TSID_HASH, TSID_HASH_ID, TimeSeriesIds.Layout.SYNTHETIC, SYNTHETIC_ID,
            TimeSeriesIds.Layout.PLAIN_TSID_HASH, PLAIN_TSID_HASH_ID);
        for (final TimeSeriesIds.Layout layout : TimeSeriesIds.Layout.values()) {
            final TimeSeriesIds.SeriesIds ids = TimeSeriesIds.SeriesIds.of(layout, dimensions);
            assertEquals(fixtureIds.get(layout), ids.id(TIMESTAMP));
            for (int i = 0; i < 1000; i++) {
                final long timestamp = random.nextLong();
                assertEquals(TimeSeriesIds.id(layout, dimensions, timestamp), ids.id(timestamp),
                             layout + " @ " + timestamp);
            }
        }
    }

    @RequiredArgsConstructor
    private static class PinnedCase {
        private final Map<String, String> dimensions;
        private final long timestamp;
        private final String tsidHash;
        private final String synthetic;
    }
}
