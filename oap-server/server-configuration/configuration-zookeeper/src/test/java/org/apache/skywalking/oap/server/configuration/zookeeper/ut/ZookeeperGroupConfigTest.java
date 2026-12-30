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

package org.apache.skywalking.oap.server.configuration.zookeeper.ut;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.framework.api.GetChildrenBuilder;
import org.apache.curator.retry.RetryOneTime;
import org.apache.curator.test.TestingServer;
import org.apache.skywalking.oap.server.configuration.api.GroupConfigTable;
import org.apache.skywalking.oap.server.configuration.zookeeper.ZookeeperConfigWatcherRegister;
import org.apache.skywalking.oap.server.configuration.zookeeper.ZookeeperServerSettings;
import org.apache.zookeeper.KeeperException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

public class ZookeeperGroupConfigTest {
    private static final String GROUP = "core.default.endpoint-name-grouping-openapi";
    private static final String GROUP_PATH = "/default/" + GROUP;

    private TestingServer server;
    private CuratorFramework client;
    private ZookeeperConfigWatcherRegister register;

    @BeforeEach
    public void setUp() throws Exception {
        server = new TestingServer(true);
        client = CuratorFrameworkFactory.newClient(server.getConnectString(), new RetryOneTime(100));
        client.start();
        final ZookeeperServerSettings settings = new ZookeeperServerSettings();
        settings.setNamespace("/default");
        settings.setHostPort(server.getConnectString());
        settings.setBaseSleepTimeMs(100);
        settings.setMaxRetries(1);
        register = new ZookeeperConfigWatcherRegister(settings);
    }

    @AfterEach
    public void tearDown() throws Exception {
        client.close();
        server.close();
    }

    @Test
    public void readsTheItemsOfAGroup() throws Exception {
        createItem("customerAPI-v1", "customers");
        createItem("productAPI-v1", "products");

        assertEquals(Map.of("customerAPI-v1", "customers", "productAPI-v1", "products"), readGroup());
    }

    @Test
    public void readsAGroupThatIsNotConfiguredAsEmpty() {
        assertEquals(Map.of(), readGroup());
    }

    /**
     * An empty group would delete the items in use.
     */
    @Test
    public void failsToReadAGroupWhileZookeeperIsDown() throws Exception {
        createItem("customerAPI-v1", "customers");
        assertEquals(Map.of("customerAPI-v1", "customers"), readGroup());

        server.stop();
        assertThrows(KeeperException.class, this::readGroup);

        server.restart();
        assertEquals(Map.of("customerAPI-v1", "customers"), readGroup());
    }

    @Test
    public void readsTheOtherItemsWhenOneIsDeletedMeanwhile() throws Exception {
        createItem("productAPI-v1", "products");
        final GetChildrenBuilder itemNames = mock(GetChildrenBuilder.class);
        when(itemNames.forPath(GROUP_PATH)).thenReturn(List.of("customerAPI-v1", "productAPI-v1"));
        final CuratorFramework staleNames = spy(client);
        doReturn(itemNames).when(staleNames).getChildren();
        final Field clientField = ZookeeperConfigWatcherRegister.class.getDeclaredField("client");
        clientField.setAccessible(true);
        clientField.set(register, staleNames);

        final Map<String, String> expected = new HashMap<>();
        expected.put("customerAPI-v1", null);
        expected.put("productAPI-v1", "products");
        assertEquals(expected, readGroup());
    }

    private void createItem(final String name, final String value) throws Exception {
        client.create()
              .creatingParentsIfNeeded()
              .forPath(GROUP_PATH + "/" + name, value.getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, String> readGroup() {
        final List<GroupConfigTable.GroupConfigItems> groups =
            register.readGroupConfig(Set.of(GROUP)).orElseThrow().getGroupItems();
        assertEquals(1, groups.size());
        assertEquals(GROUP, groups.get(0).getName());
        final Map<String, String> values = new HashMap<>();
        groups.get(0).getItems().forEach((name, item) -> values.put(name, item.getValue()));
        return values;
    }
}
