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

import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Services of one name are merged into one result with all their layers, and the merge must not change the cached
 * services that every later query reads.
 */
class MetadataQueryServiceTest {

    @Test
    void mergingByNameLeavesTheCachedServicesUnchanged() throws Exception {
        final Service real = service("svc", true, "MESH");
        final Service conjectural = service("svc", false, "GENERAL");
        final MetadataQueryService query = query(List.of(real, conjectural));

        final List<Service> all = query.listServices(null, null);

        assertEquals(1, all.size());
        assertEquals(Set.of("MESH", "GENERAL"), all.get(0).getLayers());
        assertEquals(Set.of("MESH"), real.getLayers());
        assertEquals(Set.of("GENERAL"), conjectural.getLayers());

        // Before the fix, the real service kept GENERAL from the merge above, so this query matched it as well and
        // could return its id instead of the conjectural one.
        final List<Service> general = query.listServices("GENERAL", null);
        assertEquals(1, general.size());
        assertEquals(conjectural.getId(), general.get(0).getId());
        assertEquals(Set.of("GENERAL"), general.get(0).getLayers());
    }

    @Test
    void mergingTheLayersOfOneIdLeavesTheCachedServicesUnchanged() throws Exception {
        final Service mesh = service("svc", true, "MESH");
        final Service k8s = service("svc", true, "K8S_SERVICE");
        final MetadataQueryService query = query(List.of(mesh, k8s));

        final Service merged = query.getService(mesh.getId());

        assertEquals(mesh.getId(), merged.getId());
        assertEquals("svc", merged.getName());
        assertEquals(Set.of("MESH", "K8S_SERVICE"), merged.getLayers());
        assertEquals(Set.of("MESH"), mesh.getLayers());
        assertEquals(Set.of("K8S_SERVICE"), k8s.getLayers());
    }

    @Test
    void aLayerQueryReturnsEveryLayerOfTheService() throws Exception {
        final Service mesh = service("svc", true, "MESH");
        final Service k8s = service("svc", true, "K8S_SERVICE");
        final Service other = service("other", true, "K8S_SERVICE");
        final MetadataQueryService query = query(List.of(mesh, k8s, other));

        // The same answer on a fresh cache and after other queries have merged the service.
        for (int i = 0; i < 2; i++) {
            final List<Service> meshServices = query.listServices("MESH", null);
            assertEquals(1, meshServices.size());
            assertEquals(mesh.getId(), meshServices.get(0).getId());
            assertEquals(Set.of("MESH", "K8S_SERVICE"), meshServices.get(0).getLayers());
            query.listServices(null, null);
            query.getService(mesh.getId());
        }
        assertEquals(Set.of("MESH"), mesh.getLayers());
        assertEquals(Set.of("K8S_SERVICE"), k8s.getLayers());
    }

    private static MetadataQueryService query(final List<Service> services) throws Exception {
        final IMetadataQueryDAO dao = mock(IMetadataQueryDAO.class);
        when(dao.listServices()).thenReturn(services);
        final ModuleManager manager = mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(manager.find(StorageModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(IMetadataQueryDAO.class)).thenReturn(dao);
        return new MetadataQueryService(manager, new CoreModuleConfig());
    }

    private static Service service(final String name, final boolean real, final String layer) {
        final Service service = new Service();
        service.setId(IDManager.ServiceID.buildId(name, real));
        service.setName(name);
        service.setShortName(name);
        service.setGroup("");
        service.setLayers(new HashSet<>(Set.of(layer)));
        return service;
    }
}
