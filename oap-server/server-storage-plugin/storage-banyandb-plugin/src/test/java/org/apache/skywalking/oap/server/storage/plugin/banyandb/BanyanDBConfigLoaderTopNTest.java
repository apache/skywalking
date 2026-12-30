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

package org.apache.skywalking.oap.server.storage.plugin.banyandb;

import java.io.StringReader;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.library.module.ModuleProvider;
import org.apache.skywalking.oap.server.library.util.ResourceUtils;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

public class BanyanDBConfigLoaderTopNTest {
    @Test
    public void shouldLoadEachSizeOfATopNRule() throws Exception {
        final BanyanDBStorageConfig.TopN rule = load(
            "    countersNumber: 5000\n    lruSizeMinute: 7\n    lruSizeHourDay: 3\n");

        assertEquals(5000, rule.getCountersNumber());
        assertEquals(7, rule.getLruSizeMinute());
        assertEquals(3, rule.getLruSizeHourDay());
    }

    @Test
    public void shouldKeepTheDefaultsOfTheOtherSizes() throws Exception {
        final BanyanDBStorageConfig.TopN rule = load("    countersNumber: 5000\n");

        assertEquals(5000, rule.getCountersNumber());
        assertEquals(10, rule.getLruSizeMinute());
        assertEquals(2, rule.getLruSizeHourDay());
    }

    private static BanyanDBStorageConfig.TopN load(final String sizes) throws Exception {
        final ModuleProvider provider = mock(ModuleProvider.class);
        when(provider.getModule()).thenReturn(new StorageModule());
        when(provider.name()).thenReturn("banyandb");
        try (MockedStatic<ResourceUtils> resources = mockStatic(ResourceUtils.class, CALLS_REAL_METHODS)) {
            resources.when(() -> ResourceUtils.read("bydb-topn.yml"))
                     .thenReturn(new StringReader("TopN-Rules:\n  - name: rule\n    metricName: metric\n" + sizes));
            return new BanyanDBConfigLoader(provider).loadConfig().getTopNConfigs().get("metric").get("rule");
        }
    }
}
