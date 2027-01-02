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

import java.time.Clock;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.manual.instance.InstanceTraffic;
import org.apache.skywalking.oap.server.core.analysis.manual.service.ServiceTraffic;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.analysis.worker.MetricStreamKind;
import org.apache.skywalking.oap.server.core.analysis.worker.MetricsPersistentWorker;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.type.Service;
import org.apache.skywalking.oap.server.core.query.type.ServiceInstance;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.type.StorageBuilder;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.joda.time.DateTime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.JdbcDatabaseContainer;

import static org.apache.skywalking.oap.server.storage.plugin.jdbc.common.dao.JDBCQueryITSupport.METRICS_TTL_DAYS;
import static org.apache.skywalking.oap.server.storage.plugin.jdbc.common.dao.JDBCQueryITSupport.MIDNIGHT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A service and an instance that never stop reporting are still listed after the history deletion dropped the day
 * table their rows were in. They were first seen in the last minute of the day that is dropped today, which is less
 * than the TTL in hours ago for nearly the whole day. A subclass names the server.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class JDBCMetadataExpiryITBase {
    private static final long FIRST_SEEN =
        new DateTime(MIDNIGHT).minusDays(METRICS_TTL_DAYS - 1).minusMinutes(1).getMillis();
    private static final long SESSION_TIMEOUT = 70_000;
    private static final String SERVICE = "checkout";
    private static final String SERVICE_ID = IDManager.ServiceID.buildId(SERVICE, true);
    private static final String INSTANCE = "checkout-1";

    private final JdbcDatabaseContainer<?> server;
    private final JDBCQueryITSupport.Target target;
    private JDBCQueryITSupport support;
    private JDBCMetadataQueryDAO metadataDAO;

    JDBCMetadataExpiryITBase(final JdbcDatabaseContainer<?> server, final JDBCQueryITSupport.Target target) {
        this.server = server;
        this.target = target;
    }

    @BeforeAll
    public void connect() {
        support = JDBCQueryITSupport.connect(server, target);
        metadataDAO = new JDBCMetadataQueryDAO(support.getClient(), 5000, support.getModuleManager());
    }

    @AfterAll
    public void close() {
        support.close();
    }

    @Test
    public void reportingServiceIsListedAfterItsDayTableIsDropped() throws Exception {
        final Model model = support.install(
            ServiceTraffic.class, DefaultScopeDefine.SERVICE, ServiceTraffic.INDEX_NAME, DownSampling.Minute);
        reportWhileTheDayTableIsDropped(
            model, new ServiceTraffic.Builder(), false, service(FIRST_SEEN), service(System.currentTimeMillis()));

        assertEquals(
            List.of(SERVICE),
            metadataDAO.listServices().stream().map(Service::getName).collect(Collectors.toList()));
    }

    @Test
    public void reportingInstanceIsListedAfterItsDayTableIsDropped() throws Exception {
        final Model model = support.install(
            InstanceTraffic.class, DefaultScopeDefine.SERVICE_INSTANCE, InstanceTraffic.INDEX_NAME,
            DownSampling.Minute);
        final long now = System.currentTimeMillis();
        reportWhileTheDayTableIsDropped(
            model, new InstanceTraffic.Builder(), true, instance(FIRST_SEEN), instance(now));

        assertEquals(
            List.of(INSTANCE),
            metadataDAO.listInstances(JDBCQueryITSupport.duration(now, now, Step.MINUTE), SERVICE_ID)
                       .stream().map(ServiceInstance::getName).collect(Collectors.toList()));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void reportWhileTheDayTableIsDropped(final Model model, final StorageBuilder<? extends Metrics> builder,
                                                 final boolean supportUpdate, final Metrics firstSeen,
                                                 final Metrics current) throws Exception {
        support.installer().createTable(model, JDBCQueryITSupport.day(FIRST_SEEN));
        support.writeMetrics(model, builder, List.of(firstSeen));

        final MetricsPersistentWorker worker = new MetricsPersistentWorker(
            telemetry(), model, new JDBCMetricsDAO(support.getClient(), (StorageBuilder) builder), null, null, null,
            supportUpdate, SESSION_TIMEOUT, METRICS_TTL_DAYS, MetricStreamKind.OAL) {
        };
        persist(worker, current);
        new JDBCHistoryDeleteDAO(
            support.getClient(), support.getTableHelper(), support.installer(), Clock.systemDefaultZone())
            .deleteHistory(model, Metrics.TIME_BUCKET, METRICS_TTL_DAYS);
        persist(worker, current);
        persist(worker, current);
    }

    private void persist(final MetricsPersistentWorker worker, final Metrics metrics) throws Exception {
        worker.in(metrics);
        support.flush(worker.buildBatchRequests());
        worker.endOfRound();
    }

    private static ModuleManager telemetry() {
        final ModuleManager manager = mock(ModuleManager.class);
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(manager.find(anyString())).thenReturn(provider);
        when(provider.provider()).thenReturn(services);
        when(services.getService(MetricsCreator.class)).thenReturn(new MetricsCreatorNoop());
        return manager;
    }

    private static ServiceTraffic service(final long time) {
        final ServiceTraffic service = new ServiceTraffic();
        service.setName(SERVICE);
        service.setShortName(SERVICE);
        service.setServiceId(SERVICE_ID);
        service.setLayer(Layer.GENERAL);
        service.setTimeBucket(TimeBucket.getMinuteTimeBucket(time));
        return service;
    }

    private static InstanceTraffic instance(final long time) {
        final InstanceTraffic instance = new InstanceTraffic();
        instance.setServiceId(SERVICE_ID);
        instance.setName(INSTANCE);
        instance.setLastPingTimestamp(TimeBucket.getMinuteTimeBucket(time));
        instance.setTimeBucket(TimeBucket.getMinuteTimeBucket(time));
        return instance;
    }
}
