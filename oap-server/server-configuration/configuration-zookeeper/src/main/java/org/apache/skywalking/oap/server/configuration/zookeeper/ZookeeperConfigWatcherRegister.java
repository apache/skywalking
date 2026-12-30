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

package org.apache.skywalking.oap.server.configuration.zookeeper;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.SneakyThrows;
import org.apache.curator.RetryPolicy;
import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.framework.recipes.cache.ChildData;
import org.apache.curator.framework.recipes.cache.PathChildrenCache;
import org.apache.curator.retry.ExponentialBackoffRetry;
import org.apache.skywalking.oap.server.configuration.api.ConfigTable;
import org.apache.skywalking.oap.server.configuration.api.FetchingConfigWatcherRegister;
import org.apache.skywalking.oap.server.configuration.api.GroupConfigTable;
import org.apache.zookeeper.KeeperException;

public class ZookeeperConfigWatcherRegister extends FetchingConfigWatcherRegister {
    private final CuratorFramework client;
    private final PathChildrenCache childrenCache;
    private final String prefix;

    public ZookeeperConfigWatcherRegister(ZookeeperServerSettings settings) throws Exception {
        super(settings.getPeriod());
        prefix = settings.getNamespace() + "/";
        RetryPolicy retryPolicy = new ExponentialBackoffRetry(settings.getBaseSleepTimeMs(), settings.getMaxRetries());
        this.client = CuratorFrameworkFactory.newClient(settings.getHostPort(), retryPolicy);
        client.start();
        this.childrenCache = new PathChildrenCache(client, settings.getNamespace(), true);
        this.childrenCache.start();
    }

    @Override
    public Optional<ConfigTable> readConfig(Set<String> keys) {
        ConfigTable table = new ConfigTable();
        keys.forEach(s -> {
            ChildData data = this.childrenCache.getCurrentData(this.prefix + s);
            String itemValue = null;
            if (data != null && data.getData() != null) {
                itemValue = new String(data.getData(), StandardCharsets.UTF_8);
            }
            table.add(new ConfigTable.ConfigItem(s, itemValue));
        });
        return Optional.of(table);
    }

    /**
     * A failed read fails the sync, as the items missing from a returned group are deleted.
     */
    @Override
    @SneakyThrows
    public Optional<GroupConfigTable> readGroupConfig(final Set<String> keys) {
        final GroupConfigTable table = new GroupConfigTable();
        for (final String key : keys) {
            final String groupPath = this.prefix + key;
            final GroupConfigTable.GroupConfigItems groupConfigItems = new GroupConfigTable.GroupConfigItems(key);
            for (final String itemName : readItemNames(groupPath)) {
                final byte[] data = readItemData(groupPath + "/" + itemName);
                groupConfigItems.add(
                    new ConfigTable.ConfigItem(
                        itemName, data == null ? null : new String(data, StandardCharsets.UTF_8)));
            }
            table.addGroupConfigItems(groupConfigItems);
        }
        return Optional.of(table);
    }

    private List<String> readItemNames(final String groupPath) throws Exception {
        try {
            return client.getChildren().forPath(groupPath);
        } catch (KeeperException.NoNodeException e) {
            // The group isn't configured.
            return Collections.emptyList();
        }
    }

    private byte[] readItemData(final String itemPath) throws Exception {
        try {
            return client.getData().forPath(itemPath);
        } catch (KeeperException.NoNodeException e) {
            // The item was deleted after its name was read.
            return null;
        }
    }
}
