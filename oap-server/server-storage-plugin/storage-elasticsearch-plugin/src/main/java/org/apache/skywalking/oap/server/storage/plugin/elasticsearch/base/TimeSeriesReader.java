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

import com.google.common.collect.Lists;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.library.elasticsearch.requests.search.BoolQueryBuilder;
import org.apache.skywalking.library.elasticsearch.requests.search.Query;
import org.apache.skywalking.library.elasticsearch.requests.search.Search;
import org.apache.skywalking.library.elasticsearch.response.Document;
import org.apache.skywalking.library.elasticsearch.response.Documents;
import org.apache.skywalking.library.elasticsearch.response.search.SearchHit;
import org.apache.skywalking.library.elasticsearch.response.search.SearchResponse;
import org.apache.skywalking.oap.server.core.Const;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;

/**
 * Reads metric points from time series indices. The points of an index are looked up by the {@code _id}
 * {@link TimeSeriesIds} computes in the layout {@link TimeSeriesIdVerifier} knows, by the {@code _id} of every layout
 * when it knows none, and searched by their dimensions and {@code @timestamp} when the index is read by search. The
 * points of an index of no known layout found by no {@code _id} are searched too; a search sees the documents of the
 * last refresh only. An index that doesn't exist, such as one of a day without data or one deleted by TTL, has no
 * points. A document that can't be got leaves its point out of the read, and a search that fails or is partial leaves
 * out the points it is for.
 */
@Slf4j
public final class TimeSeriesReader {
    private static final String INDEX_NOT_FOUND = "index_not_found_exception";

    /**
     * A point to read.
     */
    @Getter
    @RequiredArgsConstructor
    public static final class Point {
        /**
         * The index name without the namespace.
         */
        private final String index;
        /**
         * The OAP document ID.
         */
        private final String docId;
        private final String seriesId;
        private final long timeBucket;
        private final long timestamp;
    }

    /**
     * An {@code _id} computed for a point, and the layout to learn when the document is found, null when the layout
     * of the index is known.
     */
    @RequiredArgsConstructor
    private static final class Candidate {
        private final Point point;
        private final String id;
        private final TimeSeriesIds.Layout layout;
    }

    /**
     * A search that fails or is partial, which leaves out the points it is for.
     */
    private static final class SearchFailure extends Exception {
        private SearchFailure(final String message) {
            super(message);
        }
    }

    private TimeSeriesReader() {
    }

    /**
     * @return the {@code _source} of every point found, by its OAP document ID, without the points whose document
     * is answered with an error other than {@code index_not_found_exception} and found by no other {@code _id}, and
     * without the points of an index whose search fails or is partial
     * @throws IOException when the {@code _mget} request fails or its response leaves out an ID, a search response
     * has more hits than points asked for, or a point is found by two {@code _id}s
     */
    public static Map<String, Map<String, Object>> read(final ElasticSearchClient client,
                                                        final String metricName,
                                                        final DownSampling downSampling,
                                                        final List<Point> points,
                                                        final int resultWindowMaxSize) throws IOException {
        final TimeSeriesIdVerifier verifier = TimeSeriesIdVerifier.of(client);
        final Map<String, String> dimensions = new HashMap<>();
        dimensions.put(IndexController.TS_GRANULARITY, downSampling.getName());
        if (IndexController.LogicIndicesRegister.isMergedTable(metricName)) {
            dimensions.put(IndexController.LogicIndicesRegister.METRIC_TABLE_NAME, metricName);
        }

        final Map<String, List<Point>> indexPoints = new HashMap<>();
        points.forEach(point -> indexPoints.computeIfAbsent(point.getIndex(), index -> new ArrayList<>()).add(point));

        final Map<String, List<String>> mgetIds = new HashMap<>();
        final Map<String, Candidate> candidates = new HashMap<>();
        final List<Point> searchIfMissing = new ArrayList<>();
        final List<Point> toSearch = new ArrayList<>();
        final Map<TimeSeriesIds.Layout, Map<String, TimeSeriesIds.SeriesIds>> seriesIds =
            new EnumMap<>(TimeSeriesIds.Layout.class);
        for (final Map.Entry<String, List<Point>> entry : indexPoints.entrySet()) {
            final List<TimeSeriesIds.Layout> layouts = verifier.layouts(client.formatIndexName(entry.getKey()));
            if (layouts.isEmpty()) {
                toSearch.addAll(entry.getValue());
                continue;
            }
            final boolean unknown = layouts.size() > 1;
            final List<String> ids = new ArrayList<>(entry.getValue().size() * layouts.size());
            for (final TimeSeriesIds.Layout layout : layouts) {
                final Map<String, TimeSeriesIds.SeriesIds> layoutSeriesIds =
                    seriesIds.computeIfAbsent(layout, unused -> new HashMap<>());
                for (final Point point : entry.getValue()) {
                    final String id = layoutSeriesIds.computeIfAbsent(point.getSeriesId(), series -> {
                        final Map<String, String> seriesDimensions = new HashMap<>(dimensions);
                        seriesDimensions.put(IndexController.TS_SERIES_ID, series);
                        return TimeSeriesIds.SeriesIds.of(layout, seriesDimensions);
                    }).id(point.getTimestamp());
                    ids.add(id);
                    candidates.put(id, new Candidate(point, id, unknown ? layout : null));
                }
            }
            mgetIds.put(entry.getKey(), ids);
            if (unknown) {
                searchIfMissing.addAll(entry.getValue());
            }
        }

        final Map<String, Map<String, Object>> result = new HashMap<>();
        final Map<Point, Candidate> found = new HashMap<>();
        final Set<String> deletedIndices = new HashSet<>();
        final Set<Point> failed = new HashSet<>();
        final Set<String> failedIndices = new LinkedHashSet<>();
        long failures = 0;
        String firstFailure = null;
        if (!mgetIds.isEmpty()) {
            final List<Document> documents = mget(client, mgetIds);
            for (final Document document : documents) {
                final Candidate candidate = candidates.get(document.getId());
                if (document.getError() != null) {
                    // The index doesn't exist, such as one of a day without data or one deleted by TTL.
                    if (candidate != null && INDEX_NOT_FOUND.equals(document.getError().get("type"))) {
                        verifier.forget(client.formatIndexName(candidate.point.getIndex()));
                        deletedIndices.add(candidate.point.getIndex());
                        continue;
                    }
                    // Such as no_shard_available_action_exception: failing the read would lose the points read on the
                    // other shards, as the caller writes the points it reads none of as new ones.
                    if (candidate != null) {
                        failed.add(candidate.point);
                        failedIndices.add(client.formatIndexName(candidate.point.getIndex()));
                    }
                    if (failures++ == 0) {
                        firstFailure = "document " + document.getId() + ": " + document.getError();
                    }
                    continue;
                }
                if (candidate == null || !document.isFound()) {
                    continue;
                }
                final Candidate other = found.put(candidate.point, candidate);
                if (other != null && other != candidate) {
                    throw new IOException("Point " + candidate.point.getDocId() + " in index "
                                              + client.formatIndexName(candidate.point.getIndex())
                                              + " is found by both _id " + other.id + " and " + candidate.id);
                }
                result.put(candidate.point.getDocId(), document.getSource());
            }
        }
        for (final Candidate candidate : found.values()) {
            if (candidate.layout != null) {
                verifier.learn(
                    client.formatIndexName(candidate.point.getIndex()), List.of(candidate.layout), candidate.id);
            }
        }
        searchIfMissing.stream()
                       .filter(point -> !result.containsKey(point.getDocId()))
                       .filter(point -> !deletedIndices.contains(point.getIndex()))
                       // A search would fail on the shard the document is failed on.
                       .filter(point -> !failed.contains(point))
                       .forEach(toSearch::add);
        for (final Map.Entry<String, List<Point>> entry
            : toSearch.stream().collect(Collectors.groupingBy(Point::getIndex)).entrySet()) {
            try {
                search(client, dimensions, entry.getKey(), entry.getValue(), resultWindowMaxSize, result);
            } catch (SearchFailure e) {
                // As for a document that can't be got: failing the read would lose the points read elsewhere.
                final long leftOut = entry.getValue().stream().filter(point -> !result.containsKey(point.getDocId()))
                                          .count();
                failedIndices.add(client.formatIndexName(entry.getKey()));
                if (failures == 0) {
                    firstFailure = e.getMessage();
                }
                failures += leftOut;
            }
        }
        if (failures > 0) {
            log.warn("Failed to get {} documents of metric {} from indices {}, their points found by no other _id"
                         + " are left out; first error: {}",
                     failures, metricName, failedIndices, firstFailure);
        }
        return result;
    }

    /**
     * @return one document for every ID requested
     * @throws IOException when the response leaves out a requested ID
     */
    private static List<Document> mget(final ElasticSearchClient client,
                                       final Map<String, List<String>> mgetIds) throws IOException {
        final Optional<Documents> documents = client.ids(mgetIds);
        final List<String> requested = new ArrayList<>();
        mgetIds.values().forEach(requested::addAll);
        final List<Document> docs = documents.isPresent() ? documents.get().getDocs() : List.of();
        final Set<String> returned = new HashSet<>();
        docs.forEach(document -> returned.add(document.getId()));
        if (docs.size() != requested.size() || !returned.containsAll(requested)) {
            throw new IOException("Incomplete _mget response of indices " + mgetIds.keySet() + ": "
                                      + docs.size() + " documents for " + requested.size() + " IDs");
        }
        return docs;
    }

    /**
     * Splits the timestamps, then the series, so that a search never asks for more points than the result window.
     */
    private static void search(final ElasticSearchClient client,
                               final Map<String, String> dimensions,
                               final String index,
                               final List<Point> points,
                               final int resultWindowMaxSize,
                               final Map<String, Map<String, Object>> result) throws IOException, SearchFailure {
        // 10000 is the default index.max_result_window of Elasticsearch.
        final int window = Math.min(resultWindowMaxSize, 10000);
        final Map<String, Point> keyPoints = new HashMap<>();
        final Map<Point, String> foundIds = new HashMap<>();
        final Set<String> seriesIds = new LinkedHashSet<>();
        final Set<Long> timestamps = new LinkedHashSet<>();
        for (final Point point : points) {
            keyPoints.put(key(point.getSeriesId(), point.getTimeBucket()), point);
            seriesIds.add(point.getSeriesId());
            timestamps.add(point.getTimestamp());
        }
        for (final List<Long> timestampBatch : Lists.partition(new ArrayList<>(timestamps), window)) {
            final int seriesPerSearch = Math.max(1, window / timestampBatch.size());
            for (final List<String> seriesBatch : Lists.partition(new ArrayList<>(seriesIds), seriesPerSearch)) {
                final BoolQueryBuilder query = Query.bool();
                dimensions.forEach((name, value) -> query.must(Query.term(name, value)));
                query.must(Query.terms(IndexController.TS_SERIES_ID, seriesBatch));
                query.must(Query.terms(IndexController.TS_TIMESTAMP, timestampBatch));
                final int size = seriesBatch.size() * timestampBatch.size();
                final Optional<SearchResponse> response = searchExisting(
                    client, index, Search.builder().size(size).query(query).build());
                if (response.isEmpty()) {
                    return;
                }
                // The search asks for at most one document of every series and timestamp, so more hits than that
                // are of a point found by two _ids, which the hits returned may leave out.
                if (response.get().getHits().getTotal() > size) {
                    throw new IOException("Search of index " + client.formatIndexName(index) + " has "
                                              + response.get().getHits().getTotal() + " hits for " + size
                                              + " points, so a point is found by more than one _id");
                }
                for (final SearchHit hit : response.get().getHits()) {
                    final Map<String, Object> source = hit.getSource();
                    final Point point = keyPoints.get(key(source.get(IndexController.TS_SERIES_ID),
                                                          ((Number) source.get(Metrics.TIME_BUCKET)).longValue()));
                    if (point == null) {
                        continue;
                    }
                    final String other = foundIds.putIfAbsent(point, hit.getId());
                    if (other != null && !other.equals(hit.getId())) {
                        throw new IOException("Point " + point.getDocId() + " in index " + client.formatIndexName(index)
                                                  + " is found by both _id " + other + " and " + hit.getId());
                    }
                    result.putIfAbsent(point.getDocId(), source);
                }
            }
        }
    }

    private static String key(final Object seriesId, final long timeBucket) {
        return seriesId + Const.ID_CONNECTOR + timeBucket;
    }

    /**
     * Searches the index, forgetting its layout when the search finds it deleted.
     *
     * @return the response, empty when the index is deleted
     * @throws SearchFailure when the search fails otherwise or its response is partial
     */
    private static Optional<SearchResponse> searchExisting(final ElasticSearchClient client,
                                                           final String index,
                                                           final Search search) throws SearchFailure {
        final SearchResponse response;
        try {
            response = client.search(index, search);
        } catch (Exception e) {
            if (!indexNotFound(e)) {
                throw new SearchFailure("Failed to search index " + client.formatIndexName(index) + ": " + e);
            }
            TimeSeriesIdVerifier.of(client).forget(client.formatIndexName(index));
            return Optional.empty();
        }
        if (response.isTimedOut() || response.getShards().getFailed() > 0) {
            throw new SearchFailure("Partial search response of index " + client.formatIndexName(index)
                                      + ": timed out " + response.isTimedOut() + ", failed shards "
                                      + response.getShards().getFailed());
        }
        return Optional.of(response);
    }

    /**
     * @return whether the message of the failure or of one of its causes is an {@code index_not_found_exception}
     * error response
     */
    private static boolean indexNotFound(final Throwable failure) {
        // The client rethrows the ExecutionException of the request, whose cause holds the error response.
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t.getMessage() == null) {
                continue;
            }
            try {
                final JsonObject error = JsonParser.parseString(t.getMessage()).getAsJsonObject()
                                                   .getAsJsonObject("error");
                if (INDEX_NOT_FOUND.equals(error.get("type").getAsString())) {
                    return true;
                }
            } catch (RuntimeException e) {
                // Not an error response of Elasticsearch.
            }
        }
        return false;
    }
}
