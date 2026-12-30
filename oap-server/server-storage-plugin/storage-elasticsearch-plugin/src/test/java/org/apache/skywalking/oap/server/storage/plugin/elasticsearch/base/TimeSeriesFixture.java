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

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.library.elasticsearch.response.bulk.BulkItemResult;
import org.apache.skywalking.library.elasticsearch.response.search.SearchHit;
import org.apache.skywalking.library.elasticsearch.response.search.SearchHits;
import org.apache.skywalking.library.elasticsearch.response.search.SearchResponse;

/**
 * The sample point and the Elasticsearch answers the time series tests share. The {@code _id}s are the ones real
 * Elasticsearch generated, never computed by {@link TimeSeriesIds}.
 */
public final class TimeSeriesFixture {
    static final String SERIES_ID = "service_cpm_c3ZjLTAwMDE=.1";
    static final String ENTITY_ID = "c3ZjLTAwMDE=.1";
    static final long TIMESTAMP = 1797561000000L;
    static final long TIME_BUCKET = 202612181030L;
    /**
     * The {@code _id} real Elasticsearch 8.18.8 (layout TSID_HASH) generated for {@link #SERIES_ID}, minute, {@link #TIMESTAMP}.
     */
    static final String TSID_HASH_ID = "H4b2YIZrJtGvJxLfAAABoob8IEA";
    /**
     * The {@code _id} real Elasticsearch 9.6.0 (layout SYNTHETIC) generated for the same point as {@link #TSID_HASH_ID}.
     */
    static final String SYNTHETIC_ID =
        "KHzsQ07PcljrvcWggeelxHPsUALNCOu_f1AthT-FL4tt__ZO0mR579d___5deQPfv2D2hh8";
    /**
     * The {@code _id} real Elasticsearch 8.5.0 and 8.12.2 (layout PLAIN_TSID_HASH) generated for the same point as
     * {@link #TSID_HASH_ID}.
     */
    static final String PLAIN_TSID_HASH_ID = "H4b2YKnMMJVV_xOtAAABoob8IEA";
    static final String OTHER_ID = "H4b2YIZrJtGvJxLfAAABoob8AAA";
    /**
     * The metric table of the three dimensional point: {@link #SERIES_ID}, minute, {@link #TIMESTAMP} and this table.
     */
    static final String METRIC_TABLE = "service_cpm";
    /**
     * The {@code _id} real Elasticsearch 8.18.8 (layout TSID_HASH) generated for the three dimensional point.
     */
    static final String TABLE_TSID_HASH_ID = "YAH-_m_mxpp1uGwsAAABoob8IEA";
    /**
     * The {@code _id} real Elasticsearch 9.6.0 (layout SYNTHETIC) generated for the three dimensional point.
     */
    static final String TABLE_SYNTHETIC_ID =
        "LGTdWTzQ5IgGDe_e8leJX5XsUALNzTXVVgjrv3-8B-QnxSfhg_xrnnGUtzbKf__-XXkD37_-_gFg";
    /**
     * The {@code _id} real Elasticsearch 8.5.0 and 8.12.2 (layout PLAIN_TSID_HASH) generated for the three dimensional
     * point.
     */
    static final String TABLE_PLAIN_TSID_HASH_ID = "YAH-_lMZP7lFzeY6AAABoob8IEA";

    private TimeSeriesFixture() {
    }

    /**
     * Empties every map of {@link IndexController.LogicIndicesRegister}.
     */
    public static void clearRegister() {
        try {
            for (final String name : List.of("LOGIC_INDICES_CATALOG", "PHYSICAL_INDICES_COLUMNS", "LEGACY_COLUMNS_NAMES",
                                             "PHYSICAL_INDICES_ROLLING", "PHYSICAL_INDICES_TIME_SERIES")) {
                final Field field = IndexController.LogicIndicesRegister.class.getDeclaredField(name);
                field.setAccessible(true);
                ((Map<?, ?>) field.get(null)).clear();
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The document of {@link #SERIES_ID} as written, whose {@code _id} in layout TSID_HASH is {@link #TSID_HASH_ID}.
     */
    static Map<String, Object> writtenDoc() {
        final Map<String, Object> doc = new HashMap<>();
        doc.put(IndexController.TS_SERIES_ID, SERIES_ID);
        doc.put(IndexController.TS_GRANULARITY, "minute");
        doc.put(IndexController.TS_TIMESTAMP, TIMESTAMP);
        doc.put("entity_id", ENTITY_ID);
        doc.put("time_bucket", TIME_BUCKET);
        doc.put("value", 1L);
        return doc;
    }

    static BulkItemResult succeeded(final String index, final String id) {
        final BulkItemResult item = new BulkItemResult();
        item.setIndex(index);
        item.setId(id);
        item.setStatus(201);
        return item;
    }

    static SearchResponse searchResponse(final boolean timedOut, final int failedShards, final List<SearchHit> hits) {
        final SearchResponse.Shards shards = new SearchResponse.Shards();
        shards.setFailed(failedShards);
        final SearchHits searchHits = new SearchHits();
        searchHits.setTotal(hits.size());
        searchHits.setHits(hits);
        final SearchResponse response = new SearchResponse();
        response.setTimedOut(timedOut);
        response.setShards(shards);
        response.setHits(searchHits);
        return response;
    }
}
