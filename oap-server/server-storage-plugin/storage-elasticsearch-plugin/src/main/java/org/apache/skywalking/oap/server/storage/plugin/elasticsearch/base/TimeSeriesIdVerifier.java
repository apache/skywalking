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

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.library.elasticsearch.response.bulk.BulkItemResult;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;

/**
 * Learns the {@code _id} layout of each time series index from the {@code _id}s Elasticsearch answers with, so the
 * points of the index are looked up by the {@code _id} {@link TimeSeriesIds} computes. An index whose {@code _id}
 * matches no layout is read by search.
 */
@Slf4j
public final class TimeSeriesIdVerifier {
    private static final int MAX_INDICES = 10_000;
    private static final List<TimeSeriesIds.Layout> UNKNOWN = List.of(TimeSeriesIds.Layout.values());
    private static final LoadingCache<ElasticSearchClient, TimeSeriesIdVerifier> BY_CLIENT =
        CacheBuilder.newBuilder().weakKeys().build(CacheLoader.from(TimeSeriesIdVerifier::new));

    /**
     * The layout of each index by its name with the namespace, none for an index read by search. An index evicted
     * is unknown again.
     */
    private final ConcurrentMap<String, List<TimeSeriesIds.Layout>> layouts =
        CacheBuilder.newBuilder().maximumSize(MAX_INDICES).<String, List<TimeSeriesIds.Layout>>build().asMap();

    TimeSeriesIdVerifier() {
    }

    /**
     * @return the verifier of the indices the client writes and reads
     */
    public static TimeSeriesIdVerifier of(final ElasticSearchClient client) {
        return BY_CLIENT.getUnchecked(client);
    }

    /**
     * @return the layouts to look up the points of the index by: one when the layout is known, all of them when it
     * isn't, none when the index is read by search
     */
    List<TimeSeriesIds.Layout> layouts(final String concreteIndex) {
        return layouts.getOrDefault(concreteIndex, UNKNOWN);
    }

    /**
     * Records the layout of the index, or with no layout that the index is read by search. A layout other than the
     * one known makes the index read by search, for good.
     *
     * @param id the {@code _id} Elasticsearch gave, which the conclusion comes from
     */
    void learn(final String concreteIndex, final List<TimeSeriesIds.Layout> layout, final String id) {
        final AtomicBoolean toSearch = new AtomicBoolean();
        layouts.compute(concreteIndex, (name, known) -> {
            final List<TimeSeriesIds.Layout> learned = known == null || known.equals(layout) ? layout : List.of();
            toSearch.set(learned.isEmpty() && (known == null || !known.isEmpty()));
            return learned;
        });
        if (toSearch.get()) {
            log.error("OAP can't compute the _id Elasticsearch generates in index {}, such as {}. OAP reads the metrics "
                          + "of the index by search, which sees the documents of the last refresh only.",
                      concreteIndex, id);
        }
    }

    void forget(final String concreteIndex) {
        layouts.remove(concreteIndex);
    }

    /**
     * Learns the layout of the index of a bulk item from its {@code _id}, unless the layout is known.
     */
    public void verify(final BulkItemResult item, final Map<String, ?> doc) {
        final String id = item.getId();
        if (item.getError() != null || id == null || layouts.containsKey(item.getIndex())) {
            return;
        }
        final Map<String, String> dimensions = new HashMap<>();
        for (final String name : IndexController.TS_DIMENSIONS) {
            final Object value = doc.get(name);
            if (value != null) {
                dimensions.put(name, String.valueOf(value));
            }
        }
        // @timestamp is always present: MetricsEsDAO calls IndexController#appendTimeSeriesColumns on every such doc.
        final long timestamp = ((Number) doc.get(IndexController.TS_TIMESTAMP)).longValue();
        learn(item.getIndex(), UNKNOWN.stream()
                                      .filter(layout -> id.equals(TimeSeriesIds.id(layout, dimensions, timestamp)))
                                      .collect(Collectors.toList()), id);
    }
}
