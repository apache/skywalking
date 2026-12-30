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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.skywalking.library.elasticsearch.response.Document;
import org.apache.skywalking.library.elasticsearch.response.Documents;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.manual.relation.service.ServiceRelationServerSideMetrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.type.StorageBuilder;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MetricsEsDAOTimeSeriesTest {
    private static final String NAMESPACE = "dao_ts_ns_";
    private static final String ENTITY_ID = "c3ZjLTAwMDE=.1-c3ZjLTAwMDI=.1";

    @AfterEach
    void turnOff() {
        IndexController.INSTANCE.setEnableMetricsTimeSeries(false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedReadReachesTheCaller() {
        IndexController.INSTANCE.setEnableMetricsTimeSeries(true);
        final Model model = new Model("metrics_es_dao_ts_test", List.of(), 0, DownSampling.Minute, false,
                                      ServiceRelationServerSideMetrics.class, true, null, null, null);
        final List<Metrics> metrics = List.of(metrics(202612181030L), metrics(202612191030L));

        final ElasticSearchClient client = mock(ElasticSearchClient.class);
        when(client.formatIndexName(anyString())).thenAnswer(invocation -> NAMESPACE + invocation.getArgument(0));
        final IllegalStateException failure = new IllegalStateException("500 Internal Server Error");
        when(client.ids(any())).thenThrow(failure);

        final MetricsEsDAO dao = new MetricsEsDAO(
            client, (StorageBuilder<Metrics>) (StorageBuilder<?>) new ServiceRelationServerSideMetrics.Builder());
        final Exception thrown = assertThrows(Exception.class, () -> dao.multiGet(model, metrics));
        for (Throwable t = thrown; t != failure; t = t.getCause()) {
            if (t == null) {
                throw new AssertionError("Expected to be caused by " + failure, thrown);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void readsAPointWithoutAnEntityAlongWithTheOthers() throws Exception {
        IndexController.INSTANCE.setEnableMetricsTimeSeries(true);
        final Model model = new Model("metrics_es_dao_ts_null_entity_test", List.of(), 0, DownSampling.Minute, false,
                                      ServiceRelationServerSideMetrics.class, true, null, null, null);
        final List<Metrics> metrics = List.of(metrics(202612181030L), metrics(null, 202612181030L));
        final String index = IndexNames.writeIndex(model, 202612181030L);
        // Elasticsearch generates the _id of each point from its dimensions and @timestamp.
        final Map<String, Document> documentsById = new HashMap<>();
        for (final Metrics metric : metrics) {
            final Map<String, Object> columns =
                IndexController.INSTANCE.appendTimeSeriesColumns(model, metric, new HashMap<>());
            final String id = TimeSeriesIds.id(TimeSeriesIds.Layout.TSID_HASH, Map.of(
                IndexController.TS_SERIES_ID, (String) columns.get(IndexController.TS_SERIES_ID),
                IndexController.TS_GRANULARITY, (String) columns.get(IndexController.TS_GRANULARITY)
            ), (Long) columns.get(IndexController.TS_TIMESTAMP));
            documentsById.put(id, foundDocument(id, ((ServiceRelationServerSideMetrics) metric).getEntityId()));
        }

        final ElasticSearchClient client = mock(ElasticSearchClient.class);
        when(client.formatIndexName(anyString())).thenAnswer(invocation -> NAMESPACE + invocation.getArgument(0));
        final List<Map<String, List<String>>> mgets = new ArrayList<>();
        when(client.ids(any())).thenAnswer(invocation -> {
            final Map<String, List<String>> request = invocation.getArgument(0);
            mgets.add(request);
            final Documents documents = new Documents();
            documents.setDocs(request.values().stream()
                                     .flatMap(List::stream)
                                     .map(id -> documentsById.getOrDefault(id, missingDocument(id)))
                                     .collect(Collectors.toList()));
            return Optional.of(documents);
        });

        final MetricsEsDAO dao = new MetricsEsDAO(
            client, (StorageBuilder<Metrics>) (StorageBuilder<?>) new ServiceRelationServerSideMetrics.Builder());
        final List<Metrics> read = dao.multiGet(model, metrics);
        assertEquals(1, mgets.size());
        assertTrue(mgets.get(0).get(index).containsAll(documentsById.keySet()));
        final List<String> entityIds = new ArrayList<>();
        read.forEach(metric -> entityIds.add(((ServiceRelationServerSideMetrics) metric).getEntityId()));
        entityIds.sort(Comparator.nullsFirst(Comparator.naturalOrder()));
        assertEquals(Arrays.asList(null, ENTITY_ID), entityIds);
    }

    /**
     * The points of an index whose shard isn't available are left out, and those of the other index are read.
     */
    @Test
    @SuppressWarnings("unchecked")
    void partialFailureReturnsThePointsRead() throws Exception {
        IndexController.INSTANCE.setEnableMetricsTimeSeries(true);
        final Model model = new Model("metrics_es_dao_ts_partial_test", List.of(), 0, DownSampling.Minute, false,
                                      ServiceRelationServerSideMetrics.class, true, null, null, null);
        final List<Metrics> metrics = List.of(metrics(202612181030L), metrics(202612191030L));
        final String readable = IndexNames.writeIndex(model, 202612181030L);

        final ElasticSearchClient client = mock(ElasticSearchClient.class);
        when(client.formatIndexName(anyString())).thenAnswer(invocation -> NAMESPACE + invocation.getArgument(0));
        when(client.ids(any())).thenAnswer(invocation -> {
            final Map<String, List<String>> request = invocation.getArgument(0);
            final List<Document> docs = new ArrayList<>();
            request.forEach((index, ids) -> ids.forEach(id -> {
                if (!index.equals(readable)) {
                    final Document failed = missingDocument(id);
                    failed.setError(Map.of("type", "no_shard_available_action_exception"));
                    docs.add(failed);
                } else {
                    docs.add(ids.indexOf(id) == 0 ? foundDocument(id, ENTITY_ID) : missingDocument(id));
                }
            }));
            final Documents documents = new Documents();
            documents.setDocs(docs);
            return Optional.of(documents);
        });

        final MetricsEsDAO dao = new MetricsEsDAO(
            client, (StorageBuilder<Metrics>) (StorageBuilder<?>) new ServiceRelationServerSideMetrics.Builder());
        final List<Metrics> read = dao.multiGet(model, metrics);
        assertEquals(1, read.size());
        assertEquals(202612181030L, read.get(0).getTimeBucket());
    }

    private static ServiceRelationServerSideMetrics metrics(final long timeBucket) {
        return metrics(ENTITY_ID, timeBucket);
    }

    private static ServiceRelationServerSideMetrics metrics(final String entityId, final long timeBucket) {
        final ServiceRelationServerSideMetrics metrics = new ServiceRelationServerSideMetrics();
        metrics.setEntityId(entityId);
        metrics.setSourceServiceId("c3ZjLTAwMDE=.1");
        metrics.setDestServiceId("c3ZjLTAwMDI=.1");
        metrics.setTimeBucket(timeBucket);
        return metrics;
    }

    private static Document missingDocument(final String id) {
        final Document document = new Document();
        document.setId(id);
        document.setFound(false);
        return document;
    }

    /**
     * A document of the readable index, complete enough to be converted back to the metrics.
     */
    private static Document foundDocument(final String id, final String entityId) {
        final Map<String, Object> source = new HashMap<>();
        source.put(ServiceRelationServerSideMetrics.ENTITY_ID, entityId);
        source.put(ServiceRelationServerSideMetrics.SOURCE_SERVICE_ID, "c3ZjLTAwMDE=.1");
        source.put(ServiceRelationServerSideMetrics.DEST_SERVICE_ID, "c3ZjLTAwMDI=.1");
        source.put(ServiceRelationServerSideMetrics.COMPONENT_IDS, "");
        source.put(Metrics.TIME_BUCKET, 202612181030L);
        final Document document = new Document();
        document.setId(id);
        document.setFound(true);
        document.setSource(source);
        return document;
    }
}
