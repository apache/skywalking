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

package org.apache.skywalking.oap.query.promql.handler;

import java.util.HashSet;
import java.util.Set;
import org.apache.skywalking.oap.server.core.query.type.Service;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A service stored in several layers is labelled with the layer the series query asked for.
 */
class PromQLApiHandlerLayerLabelTest {

    @Test
    void theRequestedLayerIsTheLabel() {
        // In a HashSet, MESH iterates before K8S_SERVICE, so asking for either one checks that the request wins.
        final Service service = service(Set.of("MESH", "K8S_SERVICE"));

        assertEquals("K8S_SERVICE", PromQLApiHandler.layerLabel(service, "K8S_SERVICE"));
        assertEquals("MESH", PromQLApiHandler.layerLabel(service, "MESH"));
    }

    @Test
    void withoutAMatchingRequestAnyLayerOfTheServiceIsTheLabel() {
        final Service service = service(Set.of("MESH", "K8S_SERVICE"));

        for (final String requested : new String[] {null, "GENERAL"}) {
            assertEquals(service.getLayers().iterator().next(), PromQLApiHandler.layerLabel(service, requested));
        }
    }

    private static Service service(final Set<String> layers) {
        final Service service = new Service();
        service.setName("svc");
        service.setLayers(new HashSet<>(layers));
        return service;
    }
}
