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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.skywalking.library.elasticsearch.requests.search.Search;
import org.apache.skywalking.library.elasticsearch.response.Document;
import org.apache.skywalking.library.elasticsearch.response.Documents;
import org.apache.skywalking.library.elasticsearch.response.search.SearchHit;
import org.apache.skywalking.library.elasticsearch.response.search.SearchResponse;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.metrics.CPMMetrics;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesReader.Point;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;

import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.METRIC_TABLE;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.OTHER_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.PLAIN_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.SERIES_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.SYNTHETIC_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_PLAIN_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_SYNTHETIC_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TABLE_TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TIMESTAMP;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TIME_BUCKET;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.TSID_HASH_ID;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.searchResponse;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.succeeded;
import static org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesFixture.writtenDoc;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TimeSeriesReaderTest {
    /**
     * Not registered in any merged table, so the dimensions of a point are only its series and granularity.
     */
    private static final String METRIC = "time_series_reader_test";
    private static final String NAMESPACE = "tsr_ns_";
    /**
     * The series of the fixture's point, whose document the default {@code _mget} answer leaves missing.
     */
    private static final String MISSING_SERIES = SERIES_ID;
    private static final String SERIES_B = "service_cpm_c3ZjLTAwMDI=.1";
    private static final String SERIES_C = "service_cpm_c3ZjLTAwMDM=.1";
    private static final List<TimeSeriesIds.Layout> UNKNOWN =
        List.of(TimeSeriesIds.Layout.TSID_HASH, TimeSeriesIds.Layout.SYNTHETIC, TimeSeriesIds.Layout.PLAIN_TSID_HASH);
    /**
     * The {@code _id}s real Elasticsearch 8.18.8 (layout TSID_HASH) generated for {@link #MISSING_SERIES},
     * {@link #SERIES_B} and {@link #SERIES_C}, minute, {@link TimeSeriesFixture#TIMESTAMP}.
     */
    private static final Set<String> TSID_HASH_IDS =
        Set.of(TSID_HASH_ID, "TuYb6baYb-2ro0bUAAABoob8IEA", "PCwQ6YMD7hP-zlxKAAABoob8IEA");
    private static final List<TimeSeriesIds.Layout> SEARCH = List.of();

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<Map<String, List<String>>> mgets = new ArrayList<>();
    private final List<Search> searches = new ArrayList<>();
    private final List<String[]> searchedIndices = new ArrayList<>();
    /**
     * The error type a search of the index fails with, by the index name without the namespace.
     */
    private final Map<String, String> unavailable = new HashMap<>();
    private final AtomicInteger lenientSearches = new AtomicInteger();
    private ElasticSearchClient client;
    private TimeSeriesIdVerifier verifier;
    private Function<Map<String, List<String>>, Optional<Documents>> mgetAnswer;
    private Function<Search, SearchResponse> searchAnswer;
    private final CapturingAppender appender = new CapturingAppender();

    @BeforeEach
    void configure() {
        appender.start();
        ((Logger) LoggerContext.getContext(false).getLogger(TimeSeriesReader.class.getName())).addAppender(appender);
        client = mock(ElasticSearchClient.class);
        verifier = TimeSeriesIdVerifier.of(client);
        when(client.formatIndexName(anyString())).thenAnswer(invocation -> NAMESPACE + invocation.getArgument(0));
        when(client.ids(any())).thenAnswer(invocation -> {
            final Map<String, List<String>> request = invocation.getArgument(0);
            mgets.add(request);
            return mgetAnswer.apply(request);
        });
        when(client.search(any(String[].class), any())).thenAnswer(invocation -> search(invocation, false));
        when(client.search(any(String[].class), any(), any())).thenAnswer(invocation -> search(invocation, false));
        when(client.search(anyString(), any())).thenAnswer(invocation -> search(invocation, true));
        when(client.search(anyString(), any(), any())).thenAnswer(invocation -> search(invocation, false));
        // An index of layout TSID_HASH: the other layouts' _id of a document is not found.
        mgetAnswer = request -> mgetResponse(request, id -> TSID_HASH_IDS.contains(id) && !TSID_HASH_ID.equals(id)
            ? foundDocument(id) : missingDocument(id));
        searchAnswer = search -> searchResponse(false, 0, Collections.emptyList());
    }

    @AfterEach
    void removeAppender() {
        ((Logger) LoggerContext.getContext(false).getLogger(TimeSeriesReader.class.getName())).removeAppender(appender);
        appender.stop();
    }

    @Test
    void sendsTheRequestsOfTheLayout() throws Exception {
        final String known = "sw_reader_known-20261218";
        known(known);
        final Map<String, Map<String, Object>> knownResult = read(threePoints(known), 10000);
        assertEquals(1, mgets.size());
        assertEquals(3, mgets.get(0).get(known).size());
        assertTrue(mgets.get(0).get(known).contains(TSID_HASH_ID));
        assertTrue(mgets.get(0).get(known).stream().allMatch(TSID_HASH_IDS::contains));
        assertEquals(0, searches.size());
        assertEquals(Set.of(docId(SERIES_B), docId(SERIES_C)), knownResult.keySet());

        clearRequests();
        final String searched = "sw_reader_searched-20261218";
        searched(searched);
        searchAnswer = search -> searchResponse(false, 0, List.of(
            hit(searched, MISSING_SERIES), hit(searched, SERIES_B), hit(searched, SERIES_C)));
        final Map<String, Map<String, Object>> searchedResult = read(threePoints(searched), 10000);
        assertEquals(0, mgets.size());
        assertEquals(1, searches.size());
        assertEquals(0, lenientSearches.get());
        assertEquals(
            Set.of(MISSING_SERIES, SERIES_B, SERIES_C), searchedSeries(0, MISSING_SERIES, SERIES_B, SERIES_C));
        assertEquals(Set.of(docId(MISSING_SERIES), docId(SERIES_B), docId(SERIES_C)), searchedResult.keySet());
    }

    /**
     * An index of no known layout is looked up by every layout's {@code _id} of each point, learns the layout of the
     * ones found, and searches the points found by none.
     */
    @Test
    void unknownIndexIsReadByEveryIdAndLearnsTheLayoutFound() throws Exception {
        final String unknown = "sw_reader_unknown-20261218";
        searchAnswer = search -> searchResponse(false, 0, List.of(hit(unknown, MISSING_SERIES)));
        final Map<String, Map<String, Object>> result = read(threePoints(unknown), 10000);
        assertEquals(1, mgets.size());
        assertEquals(9, mgets.get(0).get(unknown).size());
        assertTrue(mgets.get(0).get(unknown).containsAll(List.of(TSID_HASH_ID, SYNTHETIC_ID, PLAIN_TSID_HASH_ID)));
        assertEquals(1, searches.size());
        assertEquals(Set.of(MISSING_SERIES), searchedSeries(0, MISSING_SERIES, SERIES_B, SERIES_C));
        assertEquals(List.of(unknown), Arrays.asList(searchedIndices.get(0)));
        assertEquals(Set.of(docId(MISSING_SERIES), docId(SERIES_B), docId(SERIES_C)), result.keySet());
        assertEquals("search", result.get(docId(MISSING_SERIES)).get("read_by"));
        assertEquals("mget", result.get(docId(SERIES_B)).get("read_by"));
        assertEquals(List.of(TimeSeriesIds.Layout.TSID_HASH), verifier.layouts(NAMESPACE + unknown));

        clearRequests();
        read(threePoints(unknown), 10000);
        assertEquals(3, mgets.get(0).get(unknown).size());
        assertEquals(0, searches.size());
    }

    /**
     * A point written and not yet refreshed in an index of layout SYNTHETIC, read before any write of this OAP: only
     * a lookup by {@code _id} sees it.
     */
    @Test
    void coldReadFindsAPointByItsSyntheticId() throws Exception {
        final String index = "sw_reader_cold-20261218";
        mgetAnswer = request -> mgetResponse(
            request, id -> SYNTHETIC_ID.equals(id) ? foundDocument(id) : missingDocument(id));
        searchAnswer = search -> {
            throw new IllegalStateException("search failed");
        };
        assertEquals(Set.of(docId(MISSING_SERIES)), read(List.of(point(index, MISSING_SERIES)), 10000).keySet());
        assertEquals(List.of(TSID_HASH_ID, SYNTHETIC_ID, PLAIN_TSID_HASH_ID), mgets.get(0).get(index));

        clearRequests();
        assertEquals(Set.of(docId(MISSING_SERIES)), read(List.of(point(index, MISSING_SERIES)), 10000).keySet());
        assertEquals(List.of(SYNTHETIC_ID), mgets.get(0).get(index));
    }

    /**
     * The same for an index of layout PLAIN_TSID_HASH, whose {@code _id}s have the length of layout TSID_HASH.
     */
    @Test
    void coldReadFindsAPointByItsPlainTsidHashId() throws Exception {
        final String index = "sw_reader_cold_plain-20261218";
        mgetAnswer = request -> mgetResponse(
            request, id -> PLAIN_TSID_HASH_ID.equals(id) ? foundDocument(id) : missingDocument(id));
        searchAnswer = search -> {
            throw new IllegalStateException("search failed");
        };
        assertEquals(Set.of(docId(MISSING_SERIES)), read(List.of(point(index, MISSING_SERIES)), 10000).keySet());

        clearRequests();
        assertEquals(Set.of(docId(MISSING_SERIES)), read(List.of(point(index, MISSING_SERIES)), 10000).keySet());
        assertEquals(List.of(PLAIN_TSID_HASH_ID), mgets.get(0).get(index));
    }

    /**
     * A point of a metric of a merged table has the table as a third dimension.
     */
    @Test
    void readsThreeDimensionalIds() throws Exception {
        IndexController.INSTANCE.setEnableMetricsTimeSeries(true);
        final Model model = new Model(METRIC_TABLE, List.of(), 0, DownSampling.Minute, false, CPMMetrics.class, true,
                                      null, null, null);
        IndexController.LogicIndicesRegister.registerRelation(model, IndexController.INSTANCE.getTableName(model));
        try {
            final String index = "sw_reader_table-20261218";
            mgetAnswer = request -> mgetResponse(
                request, id -> TABLE_SYNTHETIC_ID.equals(id) ? foundDocument(id) : missingDocument(id));
            final Map<String, Map<String, Object>> result = TimeSeriesReader.read(
                client, METRIC_TABLE, DownSampling.Minute, List.of(point(index, MISSING_SERIES)), 10000);
            assertEquals(Set.of(docId(MISSING_SERIES)), result.keySet());
            assertEquals(
                List.of(TABLE_TSID_HASH_ID, TABLE_SYNTHETIC_ID, TABLE_PLAIN_TSID_HASH_ID), mgets.get(0).get(index));
        } finally {
            IndexController.INSTANCE.setEnableMetricsTimeSeries(false);
            TimeSeriesFixture.clearRegister();
        }
    }

    /**
     * A point found by none of the computed {@code _id}s is searched.
     */
    @Test
    void pointFoundByNoIdIsSearched() throws Exception {
        final String old = "sw_reader_old-20261218";
        mgetAnswer = request -> mgetResponse(request, TimeSeriesReaderTest::missingDocument);
        searchAnswer = search -> searchResponse(false, 0, List.of(
            hit(old, MISSING_SERIES), hit(old, SERIES_B), hit(old, SERIES_C)));

        final Map<String, Map<String, Object>> result = read(threePoints(old), 10000);
        assertEquals(9, mgets.get(0).get(old).size());
        assertEquals(1, searches.size());
        assertEquals(0, lenientSearches.get());
        assertEquals(Set.of(docId(MISSING_SERIES), docId(SERIES_B), docId(SERIES_C)), result.keySet());
        assertEquals(UNKNOWN, verifier.layouts(NAMESPACE + old));
    }

    @Test
    void readsIndicesOfAKnownAndOfNoKnownLayoutTogether() throws Exception {
        final String known = "sw_reader_mixed_known-20261218";
        final String unknown = "sw_reader_mixed_unknown-20261218";
        known(known);
        mgetAnswer = request -> mgetResponse(request, id -> SYNTHETIC_ID.equals(id)
            || TSID_HASH_IDS.contains(id) && !TSID_HASH_ID.equals(id) ? foundDocument(id) : missingDocument(id));
        searchAnswer = search -> {
            throw new IllegalStateException("search failed");
        };

        final Map<String, Map<String, Object>> result = read(
            List.of(point(known, SERIES_B), point(known, SERIES_C), point(unknown, MISSING_SERIES)), 10000);
        assertEquals(1, mgets.size());
        assertEquals(2, mgets.get(0).get(known).size());
        assertTrue(mgets.get(0).get(known).stream().allMatch(TSID_HASH_IDS::contains));
        assertEquals(List.of(TSID_HASH_ID, SYNTHETIC_ID, PLAIN_TSID_HASH_ID), mgets.get(0).get(unknown));
        assertEquals(0, searches.size());
        assertEquals(Set.of(docId(MISSING_SERIES), docId(SERIES_B), docId(SERIES_C)), result.keySet());
        assertEquals(List.of(TimeSeriesIds.Layout.TSID_HASH), verifier.layouts(NAMESPACE + known));
        assertEquals(List.of(TimeSeriesIds.Layout.SYNTHETIC), verifier.layouts(NAMESPACE + unknown));
    }

    @Test
    void errorOfAnItemNextToAPointFoundLeavesOutThePointOfTheError() throws Exception {
        final String index = "sw_reader_found_and_error-20261218";
        mgetAnswer = request -> mgetResponse(request, id -> {
            if (SYNTHETIC_ID.equals(id)) {
                return failedDocument(id, "illegal_argument_exception");
            }
            return TSID_HASH_IDS.contains(id) && !TSID_HASH_ID.equals(id) ? foundDocument(id) : missingDocument(id);
        });
        assertEquals(Set.of(docId(SERIES_B), docId(SERIES_C)), read(threePoints(index), 10000).keySet());
        assertEquals(0, searches.size());
        assertEquals(List.of(TimeSeriesIds.Layout.TSID_HASH), verifier.layouts(NAMESPACE + index));
    }

    @Test
    void pointFoundByMoreThanOneIdThrows() {
        final String index = "sw_reader_both-20261218";
        mgetAnswer = request -> mgetResponse(request, TimeSeriesReaderTest::foundDocument);
        final String message =
            assertThrows(IOException.class, () -> read(List.of(point(index, MISSING_SERIES)), 10000)).getMessage();
        assertTrue(message.contains(NAMESPACE + index), message);
        assertTrue(message.contains(docId(MISSING_SERIES)), message);
        assertEquals(UNKNOWN, verifier.layouts(NAMESPACE + index));

        mgetAnswer = request -> mgetResponse(request, id -> SYNTHETIC_ID.equals(id) ? missingDocument(id) : foundDocument(id));
        assertThrows(IOException.class, () -> read(List.of(point(index, MISSING_SERIES)), 10000));
        assertEquals(UNKNOWN, verifier.layouts(NAMESPACE + index));
    }

    @Test
    void pointSearchedWithTwoIdsThrows() {
        final String index = "sw_reader_searched_both-20261218";
        searched(index);
        final SearchHit other = hit(index, MISSING_SERIES);
        other.setId("another_id");
        searchAnswer = search -> searchResponse(false, 0, List.of(hit(index, MISSING_SERIES), other));
        final String message = assertThrows(IOException.class, () -> read(
            List.of(point(index, MISSING_SERIES), point(index, SERIES_B)), 10000)).getMessage();
        assertTrue(message.contains(NAMESPACE + index), message);
        assertTrue(message.contains("is found by both _id " + MISSING_SERIES + " and another_id"), message);

        final String truncated =
            assertThrows(IOException.class, () -> read(List.of(point(index, MISSING_SERIES)), 10000)).getMessage();
        assertTrue(truncated.contains("has 2 hits for 1 points"), truncated);
    }

    @Test
    void onlyAFailedItemIsWarned() throws Exception {
        final String index = "sw_reader_warned-20261218";
        known(index);
        mgetAnswer = request -> mgetResponse(request, id -> TSID_HASH_ID.equals(id)
            ? failedDocument(id, "no_shard_available_action_exception") : missingDocument(id));
        assertTrue(read(threePoints(index), 10000).isEmpty());
        assertEquals(1, warnings(), appender.events::toString);
        assertTrue(appender.events.get(0).getMessage().getFormattedMessage().contains(
            "Failed to get 1 documents of metric " + METRIC), appender.events::toString);

        appender.events.clear();
        mgetAnswer = request -> mgetResponse(request, TimeSeriesReaderTest::missingDocument);
        assertTrue(read(threePoints(index), 10000).isEmpty());
        assertEquals(0, warnings(), appender.events::toString);

        mgetAnswer = request -> mgetResponse(request, id -> failedDocument(id, "index_not_found_exception"));
        assertTrue(read(threePoints(index), 10000).isEmpty());
        assertEquals(0, warnings(), appender.events::toString);
    }

    private long warnings() {
        synchronized (appender.events) {
            return appender.events.stream().filter(event -> event.getLevel() == Level.WARN).count();
        }
    }

    /**
     * Elasticsearch answers an {@code _id} it can't decode with an error of the item, such as
     * {@code resource_not_found_exception}, which leaves the point out of the read.
     */
    @Test
    void errorOfAnItemLeavesOutThePoint() throws Exception {
        final String index = "sw_reader_item_error-20261218";
        mgetAnswer = request -> mgetResponse(request, id -> TSID_HASH_IDS.contains(id)
            ? missingDocument(id) : failedDocument(id, "resource_not_found_exception"));
        assertTrue(read(List.of(point(index, MISSING_SERIES)), 10000).isEmpty());
        assertEquals(0, searches.size());
    }

    /**
     * A shard that isn't available fails the items of its documents only: the points of the other items are read,
     * and a point of an item failed isn't searched, which would fail on the same shard.
     */
    @Test
    void partialMgetFailureKeepsThePointsRead() throws Exception {
        final String known = "sw_reader_shard_known-20261218";
        final String unknown = "sw_reader_shard_unknown-20261218";
        known(known);
        mgetAnswer = request -> {
            final List<Document> docs = new ArrayList<>();
            request.get(known).forEach(id -> docs.add(TSID_HASH_ID.equals(id)
                ? failedDocument(id, "no_shard_available_action_exception") : foundDocument(id)));
            request.get(unknown).forEach(id -> docs.add(SYNTHETIC_ID.equals(id)
                ? failedDocument(id, "no_shard_available_action_exception") : missingDocument(id)));
            final Documents documents = new Documents();
            documents.setDocs(docs);
            return Optional.of(documents);
        };
        searchAnswer = search -> searchResponse(false, 0, List.of(
            hit(unknown, MISSING_SERIES), hit(unknown, SERIES_B), hit(unknown, SERIES_C)));

        final List<Point> points = new ArrayList<>();
        for (final String index : List.of(known, unknown)) {
            for (final String series : List.of(MISSING_SERIES, SERIES_B, SERIES_C)) {
                points.add(new Point(index, index + "_" + series, series, TIME_BUCKET, TIMESTAMP));
            }
        }
        final Map<String, Map<String, Object>> result = read(points, 10000);
        assertEquals(Set.of(known + "_" + SERIES_B, known + "_" + SERIES_C,
                            unknown + "_" + SERIES_B, unknown + "_" + SERIES_C), result.keySet());
        assertEquals("mget", result.get(known + "_" + SERIES_B).get("read_by"));
        assertEquals("search", result.get(unknown + "_" + SERIES_B).get("read_by"));
        assertEquals(1, searches.size());
        assertEquals(List.of(unknown), Arrays.asList(searchedIndices.get(0)));
        assertEquals(Set.of(SERIES_B, SERIES_C), searchedSeries(0, MISSING_SERIES, SERIES_B, SERIES_C));
    }

    /**
     * A search that fails leaves out the points of its index found by no {@code _id}, and keeps the points the
     * {@code _mget} found next to them, as the caller writes the points it reads none of as new ones.
     */
    @Test
    void failedSearchKeepsThePointsFoundByMget() throws Exception {
        final Map<String, Function<Search, SearchResponse>> failures = new LinkedHashMap<>();
        final String timedOut = "sw_reader_cold_timed_out-20261218";
        failures.put(timedOut, search -> searchResponse(true, 0, List.of(hit(timedOut, MISSING_SERIES))));
        final String failedShard = "sw_reader_cold_shard-20261218";
        failures.put(failedShard, search -> searchResponse(false, 1, List.of(hit(failedShard, MISSING_SERIES))));
        failures.put("sw_reader_cold_request-20261218", search -> {
            throw new IllegalStateException("search request failed");
        });
        for (final Map.Entry<String, Function<Search, SearchResponse>> failure : failures.entrySet()) {
            final String index = failure.getKey();
            appender.events.clear();
            clearRequests();
            searchAnswer = failure.getValue();
            final Map<String, Map<String, Object>> result = read(threePoints(index), 10000);
            assertEquals(Set.of(docId(SERIES_B), docId(SERIES_C)), result.keySet(), index);
            assertEquals("mget", result.get(docId(SERIES_B)).get("read_by"), index);
            assertEquals(1, searches.size(), index);
            assertFailedSearchIsWarned(index);
        }
        assertTrue(appender.events.get(0).getMessage().getFormattedMessage().contains("search request failed"),
                   appender.events::toString);

        final String searchFailed = "sw_reader_search_failed-20261218";
        searched(searchFailed);
        appender.events.clear();
        searchAnswer = search -> {
            throw new IllegalStateException("search failed");
        };
        assertTrue(read(threePoints(searchFailed), 10000).isEmpty());
        assertFailedSearchIsWarned(searchFailed);
        assertTrue(appender.events.get(0).getMessage().getFormattedMessage().contains("search failed"),
                   appender.events::toString);
    }

    private void assertFailedSearchIsWarned(final String index) {
        assertEquals(1, warnings(), appender.events::toString);
        final String message = appender.events.get(0).getMessage().getFormattedMessage();
        assertTrue(message.contains("of metric " + METRIC), message);
        assertTrue(message.contains(NAMESPACE + index), message);
    }

    @Test
    void failedMgetRequestThrows() {
        final String mgetFailed = "sw_reader_mget_failed-20261218";
        known(mgetFailed);
        final IllegalStateException mgetFailure = new IllegalStateException("mget failed");
        mgetAnswer = request -> {
            throw mgetFailure;
        };
        assertCausedBy(mgetFailure, assertThrows(Exception.class, () -> read(threePoints(mgetFailed), 10000)));
    }

    /**
     * An index deleted, such as by TTL, has no points and is unknown again, so its recreation may have another layout.
     */
    @Test
    void deletedIndexIsAMissingPoint() throws Exception {
        final String deleted = "sw_reader_deleted-20261218";
        known(deleted);
        mgetAnswer = request -> mgetResponse(request, id -> failedDocument(id, "index_not_found_exception"));
        assertTrue(read(threePoints(deleted), 10000).isEmpty());
        assertEquals(0, searches.size());
        assertEquals(UNKNOWN, verifier.layouts(NAMESPACE + deleted));

        mgetAnswer = request -> mgetResponse(
            request, id -> SYNTHETIC_ID.equals(id) ? foundDocument(id) : missingDocument(id));
        clearRequests();
        final Map<String, Map<String, Object>> recreated = read(List.of(point(deleted, MISSING_SERIES)), 10000);
        assertEquals(List.of(TSID_HASH_ID, SYNTHETIC_ID, PLAIN_TSID_HASH_ID), mgets.get(0).get(deleted));
        assertEquals(Set.of(docId(MISSING_SERIES)), recreated.keySet());

        final String failed = "sw_reader_deleted_other_error-20261218";
        known(failed);
        mgetAnswer = request -> {
            final List<String> ids = request.get(failed);
            final Documents documents = new Documents();
            documents.setDocs(List.of(
                foundDocument(ids.get(0)), missingDocument(ids.get(1)),
                failedDocument(ids.get(2), "illegal_argument_exception")));
            return Optional.of(documents);
        };
        assertEquals(Set.of(docId(MISSING_SERIES)), read(threePoints(failed), 10000).keySet());
    }

    @Test
    void deletedIndexIsNotSearched() throws Exception {
        final String deleted = "sw_reader_unknown_deleted-20261218";
        final String found = "sw_reader_unknown_found-20261218";
        mgetAnswer = request -> {
            final Documents documents = new Documents();
            final List<Document> docs = new ArrayList<>();
            request.get(deleted).forEach(id -> docs.add(failedDocument(id, "index_not_found_exception")));
            request.get(found).forEach(id -> docs.add(TSID_HASH_IDS.contains(id) ? foundDocument(id) : missingDocument(id)));
            documents.setDocs(docs);
            return Optional.of(documents);
        };
        searchAnswer = search -> {
            throw new IllegalStateException("search failed");
        };

        final Map<String, Map<String, Object>> result = read(List.of(
            new Point(deleted, "deleted_" + SERIES_B, SERIES_B, TIME_BUCKET + 1, TIMESTAMP + 60000L),
            point(found, SERIES_B), point(found, SERIES_C)), 10000);
        assertEquals(Set.of(docId(SERIES_B), docId(SERIES_C)), result.keySet());
        assertEquals(0, searches.size());
    }

    @Test
    void splitsASearchOver10000Points() throws Exception {
        final String index = "sw_reader_split-20261218";
        searched(index);
        final String[] series = new String[30];
        final List<Point> points = new ArrayList<>(30 * 501);
        for (int s = 0; s < series.length; s++) {
            series[s] = String.format("sw_reader_split_series_%02d", s);
            for (int t = 0; t < 501; t++) {
                points.add(new Point(index, series[s] + "_" + t, series[s], TIME_BUCKET + t, TIMESTAMP + t * 60000L));
            }
        }

        read(points, 10000);
        assertEquals(List.of(19, 11), seriesPerSearch(series, 10000));

        clearRequests();
        read(points, 1002);
        assertEquals(Collections.nCopies(15, 2), seriesPerSearch(series, 1002));

        // Elasticsearch rejects a search of more than its default index.max_result_window, 10000.
        clearRequests();
        read(points, 20000);
        assertEquals(List.of(19, 11), seriesPerSearch(series, 10000));
    }

    @Test
    void partialFailureLeavesOutThePointsOfTheFailure() throws Exception {
        final String mgetIndex = "sw_reader_partial_mget-20261218";
        known(mgetIndex);
        mgetAnswer = request -> {
            final List<String> ids = request.get(mgetIndex);
            final Document failed = missingDocument(ids.get(2));
            failed.setError(Map.of("type", "no_shard_available_action_exception"));
            final Documents documents = new Documents();
            documents.setDocs(List.of(foundDocument(ids.get(0)), missingDocument(ids.get(1)), failed));
            return Optional.of(documents);
        };
        assertEquals(Set.of(docId(MISSING_SERIES)), read(threePoints(mgetIndex), 10000).keySet());

        final String timedOutIndex = "sw_reader_partial_timed_out-20261218";
        searched(timedOutIndex);
        searchAnswer = search -> searchResponse(true, 0, List.of(hit(timedOutIndex, SERIES_B)));
        appender.events.clear();
        assertTrue(read(threePoints(timedOutIndex), 10000).isEmpty());
        assertFailedSearchIsWarned(timedOutIndex);

        final String failedShardIndex = "sw_reader_partial_shard-20261218";
        searched(failedShardIndex);
        searchAnswer = search -> searchResponse(false, 1, List.of(hit(failedShardIndex, SERIES_B)));
        appender.events.clear();
        assertTrue(read(threePoints(failedShardIndex), 10000).isEmpty());
        assertFailedSearchIsWarned(failedShardIndex);
    }

    @Test
    void searchGoesOnWithoutAnIndexDeletedMeanwhile() throws Exception {
        final String deleted = "sw_reader_search_deleted-20261218";
        final String kept = "sw_reader_search_kept-20261218";
        searched(deleted);
        searched(kept);
        unavailable.put(deleted, "index_not_found_exception");
        searchAnswer = search -> searchResponse(false, 0, List.of(hit(kept, SERIES_B)));

        final Map<String, Map<String, Object>> result = read(List.of(
            new Point(deleted, "deleted_" + SERIES_B, SERIES_B, TIME_BUCKET + 1, TIMESTAMP + 60000L),
            point(kept, SERIES_B)), 10000);
        assertEquals(Set.of(docId(SERIES_B)), result.keySet());
        assertEquals(0, lenientSearches.get());
        assertEquals(Set.of(deleted, kept), searchesByIndex().keySet());
        assertEquals(UNKNOWN, verifier.layouts(NAMESPACE + deleted));
        assertEquals(SEARCH, verifier.layouts(NAMESPACE + kept));
    }

    /**
     * Every index is searched for its own points only, and the deleted one doesn't keep the others from being read.
     */
    @Test
    void searchesEveryIndexForItsOwnPoints() throws Exception {
        final String first = "sw_reader_search_first-20261218";
        final String deleted = "sw_reader_search_gone-20261219";
        final String last = "sw_reader_search_last-20261220";
        searched(first);
        searched(deleted);
        searched(last);
        unavailable.put(deleted, "index_not_found_exception");
        final Point lastPoint = new Point(last, "last_" + SERIES_C, SERIES_C, TIME_BUCKET + 2, TIMESTAMP + 120000L);
        final SearchHit lastHit = storedHit(last, SERIES_C, 2, "minute", TIMESTAMP + 120000L);
        searchAnswer = search -> searchResponse(false, 0, List.of(hit(first, SERIES_B), lastHit));

        final Map<String, Map<String, Object>> result = read(List.of(
            point(first, SERIES_B),
            new Point(deleted, "deleted_" + MISSING_SERIES, MISSING_SERIES, TIME_BUCKET + 1, TIMESTAMP + 60000L),
            lastPoint), 10000);
        assertEquals(Set.of(docId(SERIES_B), lastPoint.getDocId()), result.keySet());
        final Map<String, Search> byIndex = searchesByIndex();
        assertEquals(Set.of(first, deleted, last), byIndex.keySet());
        assertEquals(List.of(SERIES_B), terms(byIndex.get(first), IndexController.TS_SERIES_ID));
        assertEquals(List.of(String.valueOf(TIMESTAMP)), terms(byIndex.get(first), IndexController.TS_TIMESTAMP));
        assertEquals(1, byIndex.get(first).getSize());
        assertEquals(List.of(MISSING_SERIES), terms(byIndex.get(deleted), IndexController.TS_SERIES_ID));
        assertEquals(
            List.of(String.valueOf(TIMESTAMP + 60000L)), terms(byIndex.get(deleted), IndexController.TS_TIMESTAMP));
        assertEquals(List.of(SERIES_C), terms(byIndex.get(last), IndexController.TS_SERIES_ID));
        assertEquals(
            List.of(String.valueOf(TIMESTAMP + 120000L)), terms(byIndex.get(last), IndexController.TS_TIMESTAMP));
        assertEquals(1, byIndex.get(last).getSize());
        assertEquals(0, lenientSearches.get());
        assertEquals(UNKNOWN, verifier.layouts(NAMESPACE + deleted));
        assertEquals(SEARCH, verifier.layouts(NAMESPACE + first));
        assertEquals(SEARCH, verifier.layouts(NAMESPACE + last));
    }

    @Test
    void searchOfAClosedIndexSkipsItsPoints() throws Exception {
        final String closed = "sw_reader_search_closed-20261218";
        final String open = "sw_reader_search_open-20261218";
        searched(closed);
        searched(open);
        unavailable.put(closed, "index_closed_exception");
        searchAnswer = search -> searchResponse(false, 0, List.of(hit(open, SERIES_B)));

        final Map<String, Map<String, Object>> result = read(List.of(
            new Point(closed, "closed_" + SERIES_B, SERIES_B, TIME_BUCKET + 1, TIMESTAMP + 60000L),
            point(open, SERIES_B)), 10000);
        assertEquals(Set.of(docId(SERIES_B)), result.keySet());
        assertFailedSearchIsWarned(closed);
        assertTrue(appender.events.get(0).getMessage().getFormattedMessage().contains("index_closed_exception"),
                   appender.events::toString);
        assertEquals(0, lenientSearches.get());
        assertEquals(SEARCH, verifier.layouts(NAMESPACE + closed));
    }

    @Test
    void splitsTheTimestampsOfASeriesOverTheResultWindow() throws Exception {
        final String index = "sw_reader_split_timestamps-20261218";
        searched(index);
        final List<Point> points = new ArrayList<>(101);
        final Set<String> timestamps = new HashSet<>();
        for (int t = 0; t < 101; t++) {
            points.add(new Point(index, "point_" + t, SERIES_B, TIME_BUCKET + t, TIMESTAMP + t * 60000L));
            timestamps.add(String.valueOf(TIMESTAMP + t * 60000L));
        }

        read(points, 100);
        final List<Integer> sizes = new ArrayList<>();
        final Set<String> searched = new HashSet<>();
        for (final Search search : searches) {
            final List<String> searchTimestamps = terms(search, IndexController.TS_TIMESTAMP);
            assertEquals(List.of(SERIES_B), terms(search, IndexController.TS_SERIES_ID));
            assertEquals(searchTimestamps.size(), search.getSize());
            searchTimestamps.forEach(timestamp -> assertTrue(searched.add(timestamp), timestamp + " is searched twice"));
            sizes.add(search.getSize());
        }
        assertEquals(List.of(100, 1), sizes);
        assertEquals(timestamps, searched);
    }

    @Test
    void incompleteMgetResponseThrows() {
        final String index = "sw_reader_incomplete_mget-20261218";
        known(index);

        mgetAnswer = request -> Optional.empty();
        assertThrows(IOException.class, () -> read(threePoints(index), 10000), "no response");

        mgetAnswer = request -> Optional.of(new Documents());
        assertThrows(IOException.class, () -> read(threePoints(index), 10000), "a response without docs");

        mgetAnswer = request -> mgetResponse(
            Map.of(index, request.get(index).subList(0, 2)), TimeSeriesReaderTest::missingDocument);
        assertThrows(IOException.class, () -> read(threePoints(index), 10000), "a response missing an entry");

        mgetAnswer = request -> {
            final List<String> ids = request.get(index);
            return mgetResponse(Map.of(index, List.of(ids.get(0), ids.get(1), ids.get(1))),
                                TimeSeriesReaderTest::missingDocument);
        };
        assertThrows(IOException.class, () -> read(threePoints(index), 10000), "a response missing an ID");
    }

    @Test
    void searchMatchesTheGranularitySeriesAndTimestampOfEveryPoint() throws Exception {
        final String index = "sw_reader_search_filters-20261218";
        searched(index);
        final List<String> series = List.of(MISSING_SERIES, SERIES_B, SERIES_C);
        final List<Point> points = new ArrayList<>();
        // Documents that must not be found come first, so a search ignoring a filter returns them for a point.
        final List<SearchHit> stored = new ArrayList<>();
        for (final String s : series) {
            final SearchHit otherGranularity = storedHit(index, s, 0, "hour", TIMESTAMP);
            otherGranularity.getSource().put("read_by", "other granularity");
            stored.add(otherGranularity);
            final SearchHit otherTimestamp = storedHit(index, s, 0, "minute", TIMESTAMP + 30 * 60000L);
            otherTimestamp.getSource().put("read_by", "other timestamp");
            stored.add(otherTimestamp);
        }
        for (final String s : series) {
            for (int t = 0; t < 3; t++) {
                points.add(new Point(index, s + "_" + t, s, TIME_BUCKET + t, TIMESTAMP + t * 60000L));
                stored.add(storedHit(index, s, t, "minute", TIMESTAMP + t * 60000L));
            }
        }
        searchAnswer = search -> searchResponse(false, 0, matching(search, stored));

        final Map<String, Map<String, Object>> result = read(points, 6);
        assertEquals(2, searches.size());
        final List<List<String>> searchedSeries = new ArrayList<>();
        for (final Search search : searches) {
            final JsonNode must = mapper.valueToTree(search).path("query").path("bool").path("must");
            assertEquals(3, must.size(), must.toString());
            assertEquals("minute", must.get(0).path("term").path(IndexController.TS_GRANULARITY).asText());
            assertEquals(
                List.of(String.valueOf(TIMESTAMP), String.valueOf(TIMESTAMP + 60000L),
                        String.valueOf(TIMESTAMP + 120000L)),
                terms(search, IndexController.TS_TIMESTAMP));
            searchedSeries.add(terms(search, IndexController.TS_SERIES_ID));
            assertEquals(terms(search, IndexController.TS_SERIES_ID).size() * 3, search.getSize());
        }
        assertEquals(List.of(List.of(MISSING_SERIES, SERIES_B), List.of(SERIES_C)), searchedSeries);
        assertEquals(9, result.size());
        for (final Point point : points) {
            final Map<String, Object> source = result.get(point.getDocId());
            assertEquals("search", source.get("read_by"), point.getDocId());
            assertEquals(point.getSeriesId(), source.get(IndexController.TS_SERIES_ID));
            assertEquals(point.getTimeBucket(), source.get("time_bucket"));
            assertEquals(point.getTimestamp(), source.get(IndexController.TS_TIMESTAMP));
        }
    }

    private Map<String, Map<String, Object>> read(final List<Point> points,
                                                  final int resultWindowMaxSize) throws IOException {
        return TimeSeriesReader.read(client, METRIC, DownSampling.Minute, points, resultWindowMaxSize);
    }

    /**
     * Makes the layout of the index TSID_HASH the way writes do, by a bulk item of its {@code _id}.
     */
    private void known(final String index) {
        verifier.verify(succeeded(NAMESPACE + index, TSID_HASH_ID), writtenDoc());
        assertEquals(List.of(TimeSeriesIds.Layout.TSID_HASH), verifier.layouts(NAMESPACE + index));
    }

    /**
     * Makes the index read by search the way writes do, by a bulk item of an {@code _id} of no layout.
     */
    private void searched(final String index) {
        verifier.verify(succeeded(NAMESPACE + index, OTHER_ID), writtenDoc());
        assertEquals(SEARCH, verifier.layouts(NAMESPACE + index));
    }

    private void clearRequests() {
        mgets.clear();
        searches.clear();
        searchedIndices.clear();
    }

    /**
     * Answers a search the way Elasticsearch does: a strict one fails when an index is {@link #unavailable}, the
     * other one skips the index. A strict one fails as the client does, with the error response in the cause. The
     * hits are the ones the query matches, up to the size, and the total counts all of them.
     */
    private SearchResponse search(final InvocationOnMock invocation, final boolean strict) throws Exception {
        final Object argument = invocation.getArgument(0);
        final String[] indices = argument instanceof String[] ? (String[]) argument : new String[] {(String) argument};
        searchedIndices.add(indices);
        final Search search = invocation.getArgument(1);
        searches.add(search);
        if (!strict) {
            lenientSearches.incrementAndGet();
        }
        final Set<String> available = new HashSet<>();
        for (final String index : indices) {
            final String error = unavailable.get(index);
            if (error == null) {
                available.add(NAMESPACE + index);
            } else if (strict) {
                throw new ExecutionException(new RuntimeException(
                    "{\"error\":{\"root_cause\":[{\"type\":\"" + error + "\",\"index\":\"" + NAMESPACE + index
                        + "\"}],\"type\":\"" + error + "\",\"index\":\"" + NAMESPACE + index + "\"},\"status\":404}"));
            }
        }
        final SearchResponse response = searchAnswer.apply(search);
        final List<SearchHit> hits = matching(search, response.getHits().getHits().stream()
                                                              .filter(hit -> available.contains(hit.getIndex()))
                                                              .collect(Collectors.toList()));
        response.getHits().setTotal(hits.size());
        response.getHits().setHits(new ArrayList<>(hits.subList(0, Math.min(hits.size(), search.getSize()))));
        return response;
    }

    /**
     * @return the search of each index, after checking that every search is of one index searched once
     */
    private Map<String, Search> searchesByIndex() {
        final Map<String, Search> byIndex = new HashMap<>();
        for (int i = 0; i < searches.size(); i++) {
            assertEquals(1, searchedIndices.get(i).length, Arrays.toString(searchedIndices.get(i)));
            assertTrue(byIndex.put(searchedIndices.get(i)[0], searches.get(i)) == null,
                       searchedIndices.get(i)[0] + " is searched twice");
        }
        return byIndex;
    }

    /**
     * @return the values of a terms clause of the search
     */
    private List<String> terms(final Search search, final String field) {
        for (final JsonNode clause : mapper.valueToTree(search).path("query").path("bool").path("must")) {
            final JsonNode values = clause.path("terms").path(field);
            if (values.isArray()) {
                final List<String> result = new ArrayList<>();
                values.forEach(value -> result.add(value.asText()));
                return result;
            }
        }
        return fail("No terms of " + field);
    }

    /**
     * @return the stored documents every term and terms clause of the search matches
     */
    private List<SearchHit> matching(final Search search, final List<SearchHit> stored) {
        final JsonNode must = mapper.valueToTree(search).path("query").path("bool").path("must");
        return stored.stream().filter(hit -> {
            for (final JsonNode clause : must) {
                final boolean term = clause.has("term");
                final Map.Entry<String, JsonNode> condition = clause.path(term ? "term" : "terms").fields().next();
                final String value = String.valueOf(hit.getSource().get(condition.getKey()));
                final Set<String> accepted = new HashSet<>();
                if (term) {
                    accepted.add(condition.getValue().asText());
                } else {
                    condition.getValue().forEach(v -> accepted.add(v.asText()));
                }
                if (!accepted.contains(value)) {
                    return false;
                }
            }
            return true;
        }).collect(Collectors.toList());
    }

    /**
     * @return which of the series the search asks for
     */
    private Set<String> searchedSeries(final int search, final String... series) throws Exception {
        final String json = mapper.writeValueAsString(searches.get(search));
        return Arrays.stream(series).filter(s -> json.contains("\"" + s + "\"")).collect(Collectors.toSet());
    }

    /**
     * @return the number of series each search asks for, after checking that every series is searched once and
     * that a search returns all the points it asks for, within the result window
     */
    private List<Integer> seriesPerSearch(final String[] series, final int resultWindowMaxSize) throws Exception {
        final List<Integer> counts = new ArrayList<>();
        final Set<String> all = new HashSet<>();
        for (int i = 0; i < searches.size(); i++) {
            final Set<String> searched = searchedSeries(i, series);
            for (final String s : searched) {
                assertTrue(all.add(s), s + " is searched twice");
            }
            final Integer size = searches.get(i).getSize();
            assertTrue(size != null && size >= searched.size() * 501 && size <= resultWindowMaxSize,
                       "size " + size + " for " + searched.size() + " series");
            counts.add(searched.size());
        }
        assertEquals(series.length, all.size());
        return counts;
    }

    private static void assertCausedBy(final Throwable expected, final Throwable thrown) {
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t == expected) {
                return;
            }
        }
        fail("Expected to be caused by " + expected, thrown);
    }

    private static List<Point> threePoints(final String index) {
        return List.of(point(index, MISSING_SERIES), point(index, SERIES_B), point(index, SERIES_C));
    }

    private static Point point(final String index, final String series) {
        return new Point(index, docId(series), series, TIME_BUCKET, TIMESTAMP);
    }

    private static String docId(final String series) {
        return TIME_BUCKET + "_" + series;
    }

    private static Optional<Documents> mgetResponse(final Map<String, List<String>> request,
                                                    final Function<String, Document> document) {
        final Documents documents = new Documents();
        documents.setDocs(request.values().stream().flatMap(List::stream).map(document).collect(Collectors.toList()));
        return Optional.of(documents);
    }

    private static Document foundDocument(final String id) {
        final Document document = new Document();
        document.setId(id);
        document.setFound(true);
        final Map<String, Object> source = new HashMap<>();
        source.put("read_by", "mget");
        document.setSource(source);
        return document;
    }

    private static Document missingDocument(final String id) {
        final Document document = new Document();
        document.setId(id);
        document.setFound(false);
        return document;
    }

    private static Document failedDocument(final String id, final String errorType) {
        final Document document = missingDocument(id);
        document.setError(Map.of("type", errorType));
        return document;
    }

    private static SearchHit hit(final String index, final String series) {
        final Map<String, Object> source = new HashMap<>();
        source.put(IndexController.TS_SERIES_ID, series);
        source.put(IndexController.TS_GRANULARITY, "minute");
        source.put(IndexController.TS_TIMESTAMP, TIMESTAMP);
        source.put("time_bucket", TIME_BUCKET);
        source.put("entity_id", series.substring("service_cpm_".length()));
        source.put("read_by", "search");
        final SearchHit hit = new SearchHit();
        hit.setIndex(NAMESPACE + index);
        hit.setId(series);
        hit.setSource(source);
        return hit;
    }

    private static SearchHit storedHit(final String index, final String series, final int minute,
                                       final String granularity, final long timestamp) {
        final SearchHit hit = hit(index, series);
        hit.getSource().put(IndexController.TS_GRANULARITY, granularity);
        hit.getSource().put(IndexController.TS_TIMESTAMP, timestamp);
        hit.getSource().put("time_bucket", TIME_BUCKET + minute);
        return hit;
    }

    private static final class CapturingAppender extends AbstractAppender {
        private final List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());

        private CapturingAppender() {
            super("time-series-reader-capture", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(final LogEvent event) {
            events.add(event.toImmutable());
        }
    }
}
