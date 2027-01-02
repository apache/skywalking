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

package org.apache.skywalking.oap.server.admin.server.cluster;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.cluster.ClusterNodesQuery;
import org.apache.skywalking.oap.server.core.cluster.RemoteInstance;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(60)
public class AdminClusterChannelManagerImplTest {
    @Test
    public void shouldStartWhenTheFirstReadOfTheNodesFails() throws Exception {
        final ClusterNodesQuery nodesQuery = mock(ClusterNodesQuery.class);
        when(nodesQuery.queryRemoteNodes())
            .thenThrow(new IllegalStateException("no answer"))
            .thenReturn(List.of(new RemoteInstance(new Address("10.0.0.1", 11800, true))));
        final AdminClusterChannelManagerImpl manager = new AdminClusterChannelManagerImpl(
            () -> nodesQuery, 17129, 5000, null, 1024);
        try {
            assertDoesNotThrow(manager::start);
            assertTrue(manager.getPeers().isEmpty());

            while (manager.getPeers().isEmpty()) {
                TimeUnit.MILLISECONDS.sleep(100);
            }
            assertEquals(1, manager.getPeers().size());
        } finally {
            manager.shutdown();
        }
    }
}
