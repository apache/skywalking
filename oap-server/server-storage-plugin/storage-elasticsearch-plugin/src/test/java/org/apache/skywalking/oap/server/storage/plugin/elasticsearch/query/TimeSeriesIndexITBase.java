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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.query;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.skywalking.library.elasticsearch.requests.search.BoolQueryBuilder;
import org.apache.skywalking.library.elasticsearch.requests.search.Query;
import org.apache.skywalking.library.elasticsearch.requests.search.Search;
import org.apache.skywalking.library.elasticsearch.response.Document;
import org.apache.skywalking.library.elasticsearch.response.IndexTemplate;
import org.apache.skywalking.library.elasticsearch.response.bulk.BulkItemResult;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.manual.service.ServiceTraffic;
import org.apache.skywalking.oap.server.core.analysis.metrics.LongAvgMetrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.storage.IMetricsDAO;
import org.apache.skywalking.oap.server.core.storage.SessionCacheCallback;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.type.StorageBuilder;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.apache.skywalking.oap.server.library.client.request.PrepareRequest;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.ElasticSearchQueryITSupport;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.StorageModuleElasticsearchConfig;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.BatchProcessEsDAO;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.BatchProcessEsDAOITExt;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.ElasticSearchConverter;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.IndexController;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.IndexNames;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.StorageEsDAO;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesIdVerifier;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.TimeSeriesIds;
import org.joda.time.DateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.testcontainers.elasticsearch.ElasticsearchContainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.testcontainers.shaded.org.awaitility.Awaitility.await;

/**
 * Writes and reads metric points of time series indices the way the metrics workers do, through the metrics DAO and
 * the batch DAO: the overwrite of a point written again, the {@code _id} Elasticsearch generates against the one OAP
 * computes, the reads of an index where they differ, and the index settings the installer's template gives.
 * A nested class of a server's IT names the server and the time series mode.
 *
 * <p>Each test connects anew, so the tables registered and the layouts learned start empty, and writes into daily
 * indices of its own.
 */
abstract class TimeSeriesIndexITBase {
    private static final String RESP_TIME = "service_resp_time";
    private static final String SERVICE = IDManager.ServiceID.buildId("checkout", true);

    private final ElasticsearchContainer server;
    private final ElasticSearchQueryITSupport.Mode mode;
    private final List<ElasticSearchQueryITSupport> supports = new ArrayList<>();
    private ElasticSearchQueryITSupport support;
    private Model respTime;
    private Model traffic;
    private StorageBuilder<Metrics> respTimeBuilder;

    TimeSeriesIndexITBase(final ElasticsearchContainer server, final ElasticSearchQueryITSupport.Mode mode) {
        this.server = server;
        this.mode = mode;
    }

    @BeforeEach
    public void install() throws Exception {
        support = connect(false);
        respTime = support.installMetrics(OALTestMetrics.metricsClass(RESP_TIME));
        traffic = support.installMetrics(ServiceTraffic.class);
        respTimeBuilder = OALTestMetrics.builder(OALTestMetrics.metricsClass(RESP_TIME));
    }

    @AfterEach
    public void close() {
        supports.forEach(ElasticSearchQueryITSupport::close);
        supports.clear();
    }

    @Test
    public void writingAPointAgainOverwritesIt() throws Exception {
        final long timeBucket = minute(1);
        final IMetricsDAO dao = dao(support);
        persist(support.getClient(), Collections.singletonList(
            dao.prepareBatchInsert(respTime, respTime(SERVICE, timeBucket, 10L), null)));
        persist(support.getClient(), Collections.singletonList(
            dao.prepareBatchUpdate(respTime, respTime(SERVICE, timeBucket, 25L), null)));

        assertEquals(1, documentsOf(respTime(SERVICE, timeBucket, 0L)));
        assertStored(dao, Collections.singletonList(respTime(SERVICE, timeBucket, 25L)));
    }

    @Test
    public void updateOfAPointMissingInElasticsearchCreatesIt() throws Exception {
        final long timeBucket = minute(2);
        final IMetricsDAO dao = dao(support);
        final SessionCacheCallback callback = mock(SessionCacheCallback.class);
        persist(support.getClient(), Collections.singletonList(
            dao.prepareBatchUpdate(respTime, respTime(SERVICE, timeBucket, 10L), callback)));

        assertStored(dao, Collections.singletonList(respTime(SERVICE, timeBucket, 10L)));
        verify(callback, never()).onUpdateFailure();
    }

    /**
     * Two persistence batches write the same point one after the other, and the later one wins.
     */
    @Test
    public void theLastOfTwoWritersWins() throws Exception {
        final long timeBucket = minute(3);
        final IMetricsDAO first = dao(support);
        final IMetricsDAO second = dao(support);
        persist(support.getClient(), Collections.singletonList(
            first.prepareBatchInsert(respTime, respTime(SERVICE, timeBucket, 1L), null)));
        persist(support.getClient(), Collections.singletonList(
            second.prepareBatchInsert(respTime, respTime(SERVICE, timeBucket, 2L), null)));

        assertEquals(1, documentsOf(respTime(SERVICE, timeBucket, 0L)));
        assertStored(first, Collections.singletonList(respTime(SERVICE, timeBucket, 2L)));
    }

    /**
     * An index whose {@code _id} differs from the computed one is read by search, which sees the documents of the
     * last refresh only: a point written again stays at its value of the last refresh until the next one. The
     * differing {@code _id} is reported for a bulk item only, before the first write teaches the layout, so the
     * documents keep the {@code _id} OAP computes.
     */
    @Test
    public void pointsOfAMismatchedIndexAreReadBySearch() throws Exception {
        final long timeBucket = minute(4);
        final IMetricsDAO dao = dao(support);
        final Metrics point = respTime(SERVICE, timeBucket, 10L);
        final BulkItemResult differentId = new BulkItemResult();
        differentId.setIndex(concreteIndex(support, timeBucket));
        differentId.setId("a-different-id");
        differentId.setStatus(201);
        TimeSeriesIdVerifier.of(support.getClient()).verify(differentId, document(point));

        persist(support.getClient(), Collections.singletonList(dao.prepareBatchInsert(respTime, point, null)));
        support.refresh();
        persist(support.getClient(), Collections.singletonList(
            dao.prepareBatchUpdate(respTime, respTime(SERVICE, timeBucket, 25L), null)));
        assertStored(dao, Collections.singletonList(point));

        support.refresh();
        assertStored(dao, Collections.singletonList(respTime(SERVICE, timeBucket, 25L)));
    }

    /**
     * A point written and not refreshed is read by a client that has not written it, as after a restart of OAP: the
     * lookup by the {@code _id}s of every layout finds it, where a search doesn't.
     */
    @Test
    public void coldReadFindsAPointNotRefreshed() throws Exception {
        final long timeBucket = minute(6);
        final Metrics point = respTime(SERVICE, timeBucket, 10L);
        persist(support.getClient(), Collections.singletonList(
            dao(support).prepareBatchInsert(respTime, point, null)));

        final ElasticSearchQueryITSupport restarted = connect(false);
        restarted.installMetrics(OALTestMetrics.metricsClass(RESP_TIME));
        restarted.installMetrics(ServiceTraffic.class);
        assertStored(dao(restarted), Collections.singletonList(point));
        assertEquals(0, searchDocumentsOf(point));
    }

    /**
     * The bulk response of a write teaches the layout of the index, so a read of the index looks a point up by one
     * {@code _id}. The point read is one not written, which a read can't learn the layout from.
     */
    @Test
    public void aWriteTeachesTheLayoutOfItsIndex() throws Exception {
        final long timeBucket = minute(7);
        final ElasticSearchClient client = spy(support.getClient());
        final IMetricsDAO dao = new StorageEsDAO(client).newMetricsDao(respTimeBuilder);
        persist(client, Collections.singletonList(
            dao.prepareBatchInsert(respTime, respTime(SERVICE, timeBucket, 10L), null)));

        final String index = IndexNames.writeIndex(respTime, timeBucket);
        final Metrics notWritten = respTime(IDManager.ServiceID.buildId("absent", true), timeBucket, 0L);
        // The bulk response reaches the verifier after the write completes, in no given order.
        await().atMost(30, TimeUnit.SECONDS).untilAsserted(() -> {
            clearInvocations(client);
            assertEquals(Collections.emptyList(), dao.multiGet(respTime, Collections.singletonList(notWritten)));
            final ArgumentCaptor<Map<String, List<String>>> mget = ArgumentCaptor.forClass(Map.class);
            verify(client).ids(mget.capture());
            assertEquals(1, mget.getValue().get(index).size(), mget.getValue().toString());
        });
    }

    /**
     * The points are read back right after they are written, without a refresh: only a lookup by {@code _id} sees
     * them, so the {@code _id} OAP computes in one layout must be the one Elasticsearch generated for every point, and
     * the document found by the {@code _id} computed for a point must hold that point's entity and time bucket, which
     * its storage ID is made of, and its value.
     */
    @Test
    public void generatedIdEqualsTheComputedId() throws Exception {
        final long timeBucket = minute(5);
        final IMetricsDAO dao = dao(support);
        final List<Metrics> points = Arrays.asList(
            respTime(SERVICE, timeBucket, 10L),
            respTime("\u4e2d\u6587\u670d\u52a1.1", timeBucket, 20L),
            respTime("long-entity-".repeat(50) + ".1", timeBucket, 30L));
        final List<PrepareRequest> requests = new ArrayList<>();
        for (final Metrics point : points) {
            requests.add(dao.prepareBatchInsert(respTime, point, null));
        }
        persist(support.getClient(), requests);

        final Map<String, Metrics> computed = new HashMap<>();
        final Map<String, TimeSeriesIds.Layout> layouts = new HashMap<>();
        for (final Metrics point : points) {
            final Map<String, Object> document = document(point);
            final Map<String, String> dimensions = new HashMap<>();
            for (final String dimension : IndexController.TS_DIMENSIONS) {
                if (document.containsKey(dimension)) {
                    dimensions.put(dimension, String.valueOf(document.get(dimension)));
                }
            }
            for (final TimeSeriesIds.Layout layout : TimeSeriesIds.Layout.values()) {
                final String id = TimeSeriesIds.id(
                    layout, dimensions, ((Number) document.get(IndexController.TS_TIMESTAMP)).longValue());
                computed.put(id, point);
                layouts.put(id, layout);
            }
        }
        final Set<String> found = new HashSet<>();
        for (final Document document : support.getClient().ids(Collections.singletonMap(
            IndexNames.writeIndex(respTime, timeBucket), new ArrayList<>(computed.keySet()))).orElseThrow()) {
            found.add(document.getId());
            final LongAvgMetrics expected = (LongAvgMetrics) computed.get(document.getId());
            final LongAvgMetrics stored = (LongAvgMetrics) respTimeBuilder.storage2Entity(
                new ElasticSearchConverter.ToEntity(respTime.getName(), document.getSource()));
            assertEquals(expected.id().build(), stored.id().build(), document.getId());
            assertEquals(expected.getValue(), stored.getValue(), document.getId());
        }
        assertEquals(points.size(), found.size(), found::toString);
        // The ITs run on Elasticsearch 8.18.8 and 9.6.0, where the synthetic _id is on only when OAP leaves it on.
        final TimeSeriesIds.Layout expectedLayout = mode == ElasticSearchQueryITSupport.Mode.TIME_SERIES_SYNTHETIC_ID
            ? TimeSeriesIds.Layout.SYNTHETIC : TimeSeriesIds.Layout.TSID_HASH;
        assertEquals(Set.of(expectedLayout), found.stream().map(layouts::get).collect(Collectors.toSet()),
                     found::toString);
        assertStored(dao, points);
    }

    /**
     * The installer's template makes the metrics index of the day a time series index, and the metadata index a plain
     * one. From Elasticsearch 9.4 on, a change of {@code enableTimeSeriesSyntheticId} changes the template, so the
     * indices created after it, and leaves the indices already created as they are.
     */
    @Test
    public void settingsOfTheIndices() throws Exception {
        final long now = System.currentTimeMillis();
        final long today = TimeBucket.getMinuteTimeBucket(now);
        final long tomorrow = TimeBucket.getMinuteTimeBucket(new DateTime(now).plusDays(1).getMillis());
        final ElasticSearchClient client = support.getClient();
        final boolean syntheticId = mode == ElasticSearchQueryITSupport.Mode.TIME_SERIES_SYNTHETIC_ID;
        final Map<String, Object> todaySettings = settings(client, respTime, today);
        assertEquals("time_series", todaySettings.get("index.mode"));
        assertFalse(templateSettings(client, traffic).containsKey("index.mode"));
        assertNotEquals("time_series", settings(client, traffic, today).get("index.mode"));
        if (client.version().isEarlierThan(9, 4)) {
            return;
        }
        assertEquals(syntheticId, syntheticId(todaySettings));
        assertTemplateSyntheticId(syntheticId, templateSettings(client, respTime));
        persist(support.getClient(), Collections.singletonList(
            dao(support).prepareBatchInsert(respTime, respTime(SERVICE, today, 10L), null)));

        final ElasticSearchQueryITSupport flipped = connect(true);
        final Model flippedRespTime = flipped.installMetrics(OALTestMetrics.metricsClass(RESP_TIME));
        flipped.installMetrics(ServiceTraffic.class);
        final ElasticSearchClient flippedClient = flipped.getClient();
        final IMetricsDAO flippedDAO = dao(flipped);
        persist(flipped.getClient(), Collections.singletonList(
            flippedDAO.prepareBatchInsert(flippedRespTime, respTime(SERVICE, tomorrow, 20L), null)));

        assertTemplateSyntheticId(!syntheticId, templateSettings(flippedClient, flippedRespTime));
        assertEquals(todaySettings, settings(flippedClient, flippedRespTime, today));
        final Map<String, Object> tomorrowSettings = settings(flippedClient, flippedRespTime, tomorrow);
        assertEquals("time_series", tomorrowSettings.get("index.mode"));
        assertEquals(!syntheticId, syntheticId(tomorrowSettings));
        assertEquals(valuesById(Arrays.asList(respTime(SERVICE, today, 10L), respTime(SERVICE, tomorrow, 20L))),
                     valuesById(flippedDAO.multiGet(flippedRespTime, Arrays.asList(
                         respTime(SERVICE, today, 0L), respTime(SERVICE, tomorrow, 0L)))));
    }

    /**
     * A namespace holding the metrics indices of the other mode fails the start of the installer, before it puts a
     * template: the time series indices of this namespace fail a start with the switch off, and the plain metrics
     * indices of another namespace fail a start with it on.
     */
    @Test
    public void metricsIndicesOfTheOtherModeFailTheStart() throws Exception {
        final IllegalStateException timeSeries = assertThrows(IllegalStateException.class, () ->
            ElasticSearchQueryITSupport.connect(server, ElasticSearchQueryITSupport.Mode.DEFAULT, getClass()));
        assertTrue(timeSeries.getMessage().contains("enableMetricsTimeSeries is false"), timeSeries.getMessage());
        assertTrue(timeSeries.getMessage().contains(
            support.getClient().formatIndexName(IndexController.METRICS_LOGIC_TABLE_NAME) + "-"),
                   timeSeries.getMessage());

        final ElasticSearchQueryITSupport plain = ElasticSearchQueryITSupport.connect(
            server, ElasticSearchQueryITSupport.Mode.DEFAULT, PlainNamespace.class);
        supports.add(plain);
        plain.installMetrics(OALTestMetrics.metricsClass(RESP_TIME));
        final ElasticSearchClient plainClient = plain.getClient();
        final String plainTable = plainClient.formatIndexName(IndexController.METRICS_LOGIC_TABLE_NAME);
        try {
            final IllegalStateException plainIndices = assertThrows(IllegalStateException.class, () ->
                ElasticSearchQueryITSupport.connect(server, mode, PlainNamespace.class));
            assertTrue(plainIndices.getMessage().contains("enableMetricsTimeSeries is true"),
                       plainIndices.getMessage());
            assertTrue(plainIndices.getMessage().contains(plainTable + "-"), plainIndices.getMessage());
        } finally {
            plainClient.getIndexModes(List.of(plainTable + "-*")).keySet().forEach(plainClient::deleteByIndexName);
            plainClient.deleteTemplate(IndexController.METRICS_LOGIC_TABLE_NAME);
        }
    }

    /**
     * With enableMetricsTimeSeries auto, an OAP keeps the plain metrics indices of a namespace plain, so the indices
     * created after them too, and keeps the time series ones time series.
     */
    @Test
    public void autoFollowsTheMetricsIndicesOfTheNamespace() throws Exception {
        final ElasticSearchQueryITSupport plain = ElasticSearchQueryITSupport.connect(
            server, ElasticSearchQueryITSupport.Mode.DEFAULT, AutoNamespace.class);
        supports.add(plain);
        plain.installMetrics(OALTestMetrics.metricsClass(RESP_TIME));
        try {
            final ElasticSearchQueryITSupport auto = connectAuto(AutoNamespace.class, false);
            final Model autoRespTime = auto.installMetrics(OALTestMetrics.metricsClass(RESP_TIME));
            final long tomorrow = TimeBucket.getMinuteTimeBucket(
                new DateTime(System.currentTimeMillis()).plusDays(1).getMillis());
            persist(auto.getClient(), Collections.singletonList(
                dao(auto).prepareBatchInsert(autoRespTime, respTime(SERVICE, tomorrow, 20L), null)));
            assertNotEquals("time_series", settings(auto.getClient(), autoRespTime, tomorrow).get("index.mode"));
        } finally {
            deleteNamespace(plain.getClient());
        }

        connectAuto(getClass(), true);
    }

    /**
     * With enableMetricsTimeSeries auto, metrics indices of both modes in the namespace fail the start.
     */
    @Test
    public void autoFailsTheStartOnMetricsIndicesOfBothModes() throws Exception {
        final ElasticSearchClient client = support.getClient();
        final String plainIndex = "meter-avg-20000101";
        assertTrue(client.createIndex(plainIndex));
        try {
            final IllegalStateException e = assertThrows(
                IllegalStateException.class, () -> connectAuto(getClass(), true));
            assertTrue(e.getMessage().contains("metrics indices of both modes"), e.getMessage());
            assertTrue(e.getMessage().contains(client.formatIndexName(plainIndex)), e.getMessage());
        } finally {
            client.deleteByIndexName(client.formatIndexName(plainIndex));
        }
    }

    /**
     * With enableMetricsTimeSeries auto, a closed plain metrics index beside the open time series ones fails the start.
     */
    @Test
    public void autoFailsTheStartOnAClosedMetricsIndexOfTheOtherMode() throws Exception {
        final ElasticSearchClient client = support.getClient();
        final String plainIndex = "meter-avg-20000101";
        assertTrue(client.createIndex(plainIndex));
        try {
            support.closeIndex(client.formatIndexName(plainIndex));
            final IllegalStateException e = assertThrows(
                IllegalStateException.class, () -> connectAuto(getClass(), true));
            assertTrue(e.getMessage().contains("metrics indices of both modes"), e.getMessage());
            assertTrue(e.getMessage().contains(client.formatIndexName(plainIndex)), e.getMessage());
        } finally {
            client.deleteByIndexName(client.formatIndexName(plainIndex));
        }
    }

    /**
     * With enableMetricsTimeSeries auto, an OAP keeps a namespace with only a closed plain metrics index plain.
     */
    @Test
    public void autoFollowsAClosedMetricsIndex() throws Exception {
        final String plainIndex = "meter-avg-20000101";
        final ElasticSearchQueryITSupport closed = ElasticSearchQueryITSupport.connect(
            server, ElasticSearchQueryITSupport.Mode.DEFAULT, ClosedNamespace.class);
        supports.add(closed);
        final ElasticSearchClient closedClient = closed.getClient();
        try {
            assertTrue(closedClient.createIndex(plainIndex));
            closed.closeIndex(closedClient.formatIndexName(plainIndex));
            connectAuto(ClosedNamespace.class, false);
        } finally {
            deleteNamespace(closedClient);
        }
    }

    /**
     * With enableMetricsTimeSeries auto, an OAP stores the metrics of a new namespace in time series indices.
     */
    @Test
    public void autoStoresTheMetricsOfANewNamespaceInTimeSeriesIndices() throws Exception {
        final ElasticSearchQueryITSupport auto = connectAuto(NewNamespace.class, true);
        try {
            final Model autoRespTime = auto.installMetrics(OALTestMetrics.metricsClass(RESP_TIME));
            assertEquals("time_series", settings(
                auto.getClient(), autoRespTime, TimeBucket.getMinuteTimeBucket(System.currentTimeMillis()))
                .get("index.mode"));
        } finally {
            deleteNamespace(auto.getClient());
        }
    }

    /**
     * Connects with enableMetricsTimeSeries auto, and asserts the connection decides the mode, starting from the other
     * one.
     */
    private ElasticSearchQueryITSupport connectAuto(final Class<?> namespace,
                                                    final boolean timeSeries) throws Exception {
        IndexController.INSTANCE.setEnableMetricsTimeSeries(!timeSeries);
        final ElasticSearchQueryITSupport connected = ElasticSearchQueryITSupport.connect(
            server, mode, namespace, config -> config.setEnableMetricsTimeSeries("auto"));
        supports.add(connected);
        assertEquals(timeSeries, IndexController.INSTANCE.isEnableMetricsTimeSeries());
        return connected;
    }

    private static void deleteNamespace(final ElasticSearchClient client) {
        client.getIndexNames().forEach(name -> client.deleteByIndexName(client.formatIndexName(name)));
        client.getTemplates().keySet().forEach(client::deleteTemplate);
    }

    /**
     * Names the namespace of the plain metrics indices.
     */
    private static final class PlainNamespace {
    }

    /**
     * Names the namespace an auto OAP finds plain metrics indices in.
     */
    private static final class AutoNamespace {
    }

    /**
     * Names the namespace an auto OAP finds empty.
     */
    private static final class NewNamespace {
    }

    /**
     * Names the namespace an auto OAP finds only a closed plain metrics index in.
     */
    private static final class ClosedNamespace {
    }

    /**
     * @param flipSyntheticId connects with {@code enableTimeSeriesSyntheticId} the other way round from the mode's
     */
    private ElasticSearchQueryITSupport connect(final boolean flipSyntheticId) throws Exception {
        final ElasticSearchQueryITSupport connected = ElasticSearchQueryITSupport.connect(
            server, mode, getClass(), config -> {
                if (flipSyntheticId) {
                    config.setEnableTimeSeriesSyntheticId(!config.isEnableTimeSeriesSyntheticId());
                }
            });
        supports.add(connected);
        return connected;
    }

    private IMetricsDAO dao(final ElasticSearchQueryITSupport writer) {
        return new StorageEsDAO(writer.getClient()).newMetricsDao(respTimeBuilder);
    }

    /**
     * One persistence round of one OAP node, without a refresh: the flush, the end of the round, and the wait for
     * the answer, which fails when an item of the bulk is rejected.
     */
    private void persist(final ElasticSearchClient client, final List<PrepareRequest> requests) throws Exception {
        final StorageModuleElasticsearchConfig config = support.getConfig();
        final BatchProcessEsDAO batchDAO = new BatchProcessEsDAO(
            client, config.getBulkActions(), config.getFlushInterval(), config.getConcurrentRequests(),
            config.getBatchOfBytes());
        try {
            final CompletableFuture<Void> answered = batchDAO.flush(requests);
            batchDAO.endOfFlush();
            answered.get(30, TimeUnit.SECONDS);
        } finally {
            BatchProcessEsDAOITExt.close(batchDAO);
        }
    }

    /**
     * The documents of the point's series and {@code @timestamp}, after a refresh.
     */
    private long documentsOf(final Metrics point) throws Exception {
        support.refresh();
        return searchDocumentsOf(point);
    }

    /**
     * The documents of the point's series and {@code @timestamp} a search finds.
     */
    private long searchDocumentsOf(final Metrics point) {
        final Map<String, Object> document = document(point);
        final BoolQueryBuilder query = Query.bool();
        for (final String dimension : IndexController.TS_DIMENSIONS) {
            if (document.containsKey(dimension)) {
                query.must(Query.term(dimension, document.get(dimension)));
            }
        }
        query.must(Query.term(IndexController.TS_TIMESTAMP, document.get(IndexController.TS_TIMESTAMP)));
        return support.getClient().search(
            IndexNames.writeIndex(respTime, point.getTimeBucket()), Search.builder().size(10).query(query).build())
                      .getHits().getHits().size();
    }

    /**
     * The document the metrics DAO writes for the point.
     */
    private Map<String, Object> document(final Metrics point) {
        final ElasticSearchConverter.ToStorage columns = new ElasticSearchConverter.ToStorage(respTime.getName());
        respTimeBuilder.entity2Storage(point, columns);
        return IndexController.INSTANCE.appendTimeSeriesColumns(
            respTime, point, IndexController.INSTANCE.appendTableColumn(respTime, columns.obtain()));
    }

    private String concreteIndex(final ElasticSearchQueryITSupport writer, final long timeBucket) {
        return writer.getClient().formatIndexName(IndexNames.writeIndex(respTime, timeBucket));
    }

    /**
     * The settings of the model's index of the time bucket, as flat keys.
     */
    private static Map<String, Object> settings(final ElasticSearchClient client, final Model model,
                                                final long timeBucket) {
        return flatten("", client.getIndex(IndexNames.writeIndex(model, timeBucket)).orElseThrow().getSettings());
    }

    /**
     * Whether the index uses synthetic {@code _id}: its {@code index.mapping.synthetic_id}, or when the index doesn't
     * set it, the default of a time series index created by Elasticsearch 9.4 ({@code 9_093_000}) or later.
     */
    private static boolean syntheticId(final Map<String, Object> settings) {
        final Object syntheticId = settings.get("index.mapping.synthetic_id");
        if (syntheticId != null) {
            return Boolean.parseBoolean(String.valueOf(syntheticId));
        }
        return Long.parseLong(String.valueOf(settings.get("index.version.created"))) >= 9_093_000L;
    }

    /**
     * With {@code enableTimeSeriesSyntheticId} on, the template leaves {@code index.mapping.synthetic_id} to the
     * Elasticsearch default; with it off, the template sets it false.
     */
    private static void assertTemplateSyntheticId(final boolean syntheticId, final Map<String, Object> template) {
        if (syntheticId) {
            assertFalse(template.containsKey("index.mapping.synthetic_id"), template::toString);
        } else {
            assertEquals("false", String.valueOf(template.get("index.mapping.synthetic_id")), template::toString);
        }
    }

    /**
     * The settings of the model's template, as flat keys.
     */
    private static Map<String, Object> templateSettings(final ElasticSearchClient client, final Model model) {
        final IndexTemplate template = client.getTemplate(IndexController.INSTANCE.getTableName(model)).orElseThrow();
        return flatten("", template.getSettings());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> flatten(final String prefix, final Map<String, Object> settings) {
        final Map<String, Object> flat = new HashMap<>();
        settings.forEach((key, value) -> {
            if (value instanceof Map) {
                flat.putAll(flatten(prefix + key + ".", (Map<String, Object>) value));
            } else {
                flat.put(prefix + key, value);
            }
        });
        return flat;
    }

    /**
     * A minute of a day of the test's own, so each test writes into indices no other test writes into.
     */
    private static long minute(final int day) {
        return TimeBucket.getMinuteTimeBucket(new DateTime(2026, 2, day, 10, 30).getMillis());
    }

    private static Metrics respTime(final String entityId, final long timeBucket,
                                    final long latency) throws Exception {
        final LongAvgMetrics metrics = (LongAvgMetrics) OALTestMetrics.newMetrics(
            OALTestMetrics.metricsClass(RESP_TIME), "entityId", entityId, "timeBucket", timeBucket);
        metrics.combine(latency, 1);
        metrics.calculate();
        return metrics;
    }

    /**
     * The metrics DAO reads back each of the points, and nothing else, with the point's value.
     */
    private void assertStored(final IMetricsDAO dao, final List<Metrics> points) throws Exception {
        assertEquals(valuesById(points), valuesById(dao.multiGet(respTime, points)));
    }

    /**
     * The values by the storage ID, which holds the entity and the time bucket.
     */
    private static Map<String, Long> valuesById(final List<Metrics> metrics) {
        return metrics.stream().collect(Collectors.toMap(
            metric -> metric.id().build(), metric -> ((LongAvgMetrics) metric).getValue()));
    }
}
