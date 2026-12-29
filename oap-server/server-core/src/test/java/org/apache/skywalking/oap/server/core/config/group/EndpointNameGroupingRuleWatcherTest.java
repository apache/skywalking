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

package org.apache.skywalking.oap.server.core.config.group;

import org.apache.skywalking.oap.server.configuration.api.ConfigChangeWatcher;
import org.apache.skywalking.oap.server.configuration.api.ConfigTable;
import org.apache.skywalking.oap.server.configuration.api.ConfigWatcherRegister;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.apache.skywalking.oap.server.library.module.ModuleProvider;
import org.apache.skywalking.oap.server.library.module.ModuleStartException;
import org.apache.skywalking.oap.server.library.module.ServiceNotProvidedException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.FileNotFoundException;

public class EndpointNameGroupingRuleWatcherTest {
    @Test
    public void testWatcher() throws FileNotFoundException {
        EndpointNameGrouping endpointNameGrouping = new EndpointNameGrouping();

        EndpointNameGroupingRuleWatcher watcher = new EndpointNameGroupingRuleWatcher(
            new ModuleProvider() {
                @Override
                public String name() {
                    return "test";
                }

                @Override
                public Class<? extends ModuleDefine> module() {
                    return CoreModule.class;
                }

                @Override
                public ConfigCreator newConfigCreator() {
                    return null;
                }

                @Override
                public void prepare() throws ServiceNotProvidedException, ModuleStartException {

                }

                @Override
                public void start() throws ServiceNotProvidedException, ModuleStartException {

                }

                @Override
                public void notifyAfterCompleted() throws ServiceNotProvidedException, ModuleStartException {

                }

                @Override
                public String[] requiredModules() {
                    return new String[0];
                }
            }, endpointNameGrouping);
        Assertions.assertEquals("/prod/{var}", endpointNameGrouping.format("serviceA", "/prod/123")._1());

        watcher.notify(new ConfigChangeWatcher.ConfigChangeEvent(
                "grouping:\n" +
                "  # Endpoint of the service would follow the following rules\n" +
                "  - service-name: serviceA\n" +
                "    rules:\n" +
                "      - /prod/{var}\n" +
                "      - /prod/{var}/info\n"
            , ConfigChangeWatcher.EventType.MODIFY
        ));

        Assertions.assertEquals("/prod/{var}/info", endpointNameGrouping.format("serviceA", "/prod/123/info")._1());

        watcher.notify(new ConfigChangeWatcher.ConfigChangeEvent("", ConfigChangeWatcher.EventType.DELETE));
        Assertions.assertEquals("/prod/123", endpointNameGrouping.format("serviceA", "/prod/123")._1());
    }

    @Test
    public void shouldKeepStaticRulesWhenDynamicConfigurationHasNoRules() throws FileNotFoundException {
        final EndpointNameGrouping grouping = new EndpointNameGrouping();
        final EndpointNameGroupingRuleWatcher watcher = new EndpointNameGroupingRuleWatcher(
            Mockito.mock(ModuleProvider.class), grouping);
        final SyncedConfigRegister register = new SyncedConfigRegister();

        register.sync(watcher, null);
        Assertions.assertEquals("/prod/{var}", grouping.format("serviceA", "/prod/123")._1());

        register.sync(
            watcher,
            "grouping:\n" +
                "  - service-name: serviceA\n" +
                "    rules:\n" +
                "      - /order/{var}\n"
        );
        Assertions.assertEquals("/order/{var}", grouping.format("serviceA", "/order/123")._1());
        Assertions.assertEquals("/prod/123", grouping.format("serviceA", "/prod/123")._1());
    }

    /**
     * Hands a watcher the value read from the configuration center, null when the center doesn't have the key.
     */
    private static class SyncedConfigRegister extends ConfigWatcherRegister {
        private void sync(final ConfigChangeWatcher watcher, final String value) {
            notifySingleValue(watcher, new ConfigTable.ConfigItem("core.default.endpoint-name-grouping", value));
        }

        @Override
        public void registerConfigChangeWatcher(final ConfigChangeWatcher watcher) {
        }

        @Override
        public void start() {
        }
    }
}
