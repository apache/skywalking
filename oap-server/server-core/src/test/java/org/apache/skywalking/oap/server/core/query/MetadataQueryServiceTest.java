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

package org.apache.skywalking.oap.server.core.query;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.skywalking.oap.server.core.CoreModuleConfig;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.query.type.Service;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.query.IMetadataQueryDAO;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MetadataQueryServiceTest {

    @Test
    public void aReloadDoesNotBlockTheCallerThatTripsIt() throws Exception {
        final CountDownLatch reloadStarted = new CountDownLatch(1);
        final CountDownLatch releaseReload = new CountDownLatch(1);
        final AtomicInteger loads = new AtomicInteger();
        final IMetadataQueryDAO dao = mock(IMetadataQueryDAO.class);
        when(dao.listServices()).thenAnswer(invocation -> {
            if (loads.getAndIncrement() == 0) {
                return List.of(service("a"));
            }
            reloadStarted.countDown();
            releaseReload.await();
            return List.of(service("a"), service("b"));
        });
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(services.getService(IMetadataQueryDAO.class)).thenReturn(dao);
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        when(provider.provider()).thenReturn(services);
        final ModuleManager moduleManager = mock(ModuleManager.class);
        when(moduleManager.find(StorageModule.NAME)).thenReturn(provider);
        final CoreModuleConfig config = new CoreModuleConfig();
        config.setServiceCacheRefreshInterval(1);
        final MetadataQueryService service = new MetadataQueryService(moduleManager, config);

        try {
            final Map<String, List<Service>> first = service.listAllServices();
            assertEquals(1, first.size());

            TimeUnit.MILLISECONDS.sleep(1100);
            final Map<String, List<Service>> duringReload =
                CompletableFuture.supplyAsync(service::listAllServices).get(2, TimeUnit.SECONDS);
            assertSame(first, duringReload);
            assertTrue(reloadStarted.await(5, TimeUnit.SECONDS));
        } finally {
            releaseReload.countDown();
        }

        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!service.listAllServices().containsKey(IDManager.ServiceID.buildId("b", true)) && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertEquals(2, service.listAllServices().size());
    }

    private static Service service(final String name) {
        final Service service = new Service();
        service.setId(IDManager.ServiceID.buildId(name, true));
        service.setName(name);
        return service;
    }
}
