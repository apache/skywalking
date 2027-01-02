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

package org.apache.skywalking.oap.server.configuration.nacos;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;

import com.google.common.collect.Sets;
import org.apache.skywalking.oap.server.configuration.api.ConfigTable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class NacosConfigWatcherRegisterTest {
    @Test
    public void shouldReadConfigs() throws Exception {
        final String group = "skywalking";
        final String testKey1 = "agent-analyzer.default.slowDBAccessThreshold";
        final String testVal1 = "test";
        final String testKey2 = "testKey";
        final String testVal2 = "testVal";

        final NacosServerSettings mockSettings = mock(NacosServerSettings.class);
        when(mockSettings.getGroup()).thenReturn(group);
        when(mockSettings.getNamespace()).thenReturn("");

        final NacosConfigWatcherRegister mockRegister = spy(new NacosConfigWatcherRegister(mockSettings));
        final ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(testKey1, group, 1000)).thenReturn(testVal1);
        when(mockConfigService.getConfig(testKey2, group, 1000)).thenReturn(testVal2);

        Field configServiceField = NacosConfigWatcherRegister.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(mockRegister, mockConfigService);

        final ConfigTable configTable = mockRegister.readConfig(Sets.newHashSet(testKey1, testKey2)).get();

        assertEquals(2, configTable.getItems().size());
        Map<String, String> kvs = new HashMap<>();
        for (ConfigTable.ConfigItem item : configTable.getItems()) {
            kvs.put(item.getName(), item.getValue());
        }
        assertEquals(testVal1, kvs.get(testKey1));
        assertEquals(testVal2, kvs.get(testKey2));
    }

    /**
     * An empty group, or an item without a value, would delete the items in use.
     */
    @Test
    public void failsToReadAGroupWhenNacosRefusesAccess() throws Exception {
        final String group = "skywalking";
        final String key = "core.default.endpoint-name-grouping-openapi";
        final String item = "customerAPI-v1";
        final NacosServerSettings settings = mock(NacosServerSettings.class);
        when(settings.getGroup()).thenReturn(group);
        when(settings.getNamespace()).thenReturn("");
        final NacosConfigWatcherRegister register = new NacosConfigWatcherRegister(settings);
        final ConfigService configService = mock(ConfigService.class);
        final Field configServiceField = NacosConfigWatcherRegister.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(register, configService);
        final NacosException refused = new NacosException(NacosException.NO_RIGHT, "no right");

        when(configService.getConfig(key, group, 1000)).thenThrow(refused);
        assertThrows(IllegalStateException.class, () -> register.readGroupConfig(Set.of(key)));

        doReturn(item).when(configService).getConfig(key, group, 1000);
        when(configService.getConfig(item, group, 1000)).thenThrow(refused);
        assertThrows(IllegalStateException.class, () -> register.readGroupConfig(Set.of(key)));
    }

    @Test
    public void skipsTheBlankLinesOfAGroup() throws Exception {
        assertEquals(
            Map.of("customerAPI-v1", "customers", "productAPI-v1", "products"),
            readGroup("customerAPI-v1\n\n  \r\nproductAPI-v1\n")
        );
    }

    @Test
    public void readsTheOtherItemsOfAGroupWhenTheClientRefusesAName() throws Exception {
        final Map<String, String> expected = new HashMap<>();
        expected.put("customerAPI-v1", "customers");
        expected.put("my shop", null);
        expected.put("productAPI-v1", "products");

        assertEquals(expected, readGroup("customerAPI-v1\nmy shop\nproductAPI-v1"));
    }

    /**
     * Only the names stubbed here are answered. Any other name reaches the check of the real Nacos client.
     */
    private Map<String, String> readGroup(final String itemNames) throws Exception {
        final String group = "skywalking";
        final String key = "core.default.endpoint-name-grouping-openapi";
        final NacosServerSettings settings = mock(NacosServerSettings.class);
        when(settings.getGroup()).thenReturn(group);
        when(settings.getNamespace()).thenReturn("");
        final NacosConfigWatcherRegister register = new NacosConfigWatcherRegister(settings);
        final Field configServiceField = NacosConfigWatcherRegister.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        final ConfigService configService = spy((ConfigService) configServiceField.get(register));
        doReturn(itemNames).when(configService).getConfig(key, group, 1000);
        doReturn("customers").when(configService).getConfig("customerAPI-v1", group, 1000);
        doReturn("products").when(configService).getConfig("productAPI-v1", group, 1000);
        configServiceField.set(register, configService);

        final Map<String, String> values = new HashMap<>();
        register.readGroupConfig(Set.of(key)).orElseThrow().getGroupItems().get(0).getItems()
                .forEach((name, item) -> values.put(name, item.getValue()));
        return values;
    }

    @Test
    public void retriesListenerRegistrationAfterAddListenerFails() throws Exception {
        final String group = "skywalking";
        final String key = "agent-analyzer.default.slowDBAccessThreshold";
        final NacosServerSettings settings = mock(NacosServerSettings.class);
        when(settings.getGroup()).thenReturn(group);
        when(settings.getNamespace()).thenReturn("");
        final NacosConfigWatcherRegister register = new NacosConfigWatcherRegister(settings);
        final ConfigService configService = mock(ConfigService.class);
        final Field configServiceField = NacosConfigWatcherRegister.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(register, configService);

        doThrow(new NacosException(NacosException.SERVER_ERROR, "unavailable"))
            .doNothing()
            .when(configService).addListener(eq(key), eq(group), any(Listener.class));
        when(configService.getConfig(key, group, 1000)).thenReturn("500");

        assertTrue(register.readConfig(Set.of(key)).orElseThrow().getItems().isEmpty());

        final ConfigTable secondRead = register.readConfig(Set.of(key)).orElseThrow();
        assertEquals(1, secondRead.getItems().size());
        assertEquals(key, secondRead.getItems().get(0).getName());
        assertEquals("500", secondRead.getItems().get(0).getValue());
        verify(configService, times(2)).addListener(eq(key), eq(group), any(Listener.class));
    }

    @Test
    public void removesListenerAndRetriesAfterInitialReadFails() throws Exception {
        final String group = "skywalking";
        final String key = "agent-analyzer.default.slowDBAccessThreshold";
        final NacosServerSettings settings = mock(NacosServerSettings.class);
        when(settings.getGroup()).thenReturn(group);
        when(settings.getNamespace()).thenReturn("");
        final NacosConfigWatcherRegister register = new NacosConfigWatcherRegister(settings);
        final ConfigService configService = mock(ConfigService.class);
        final Field configServiceField = NacosConfigWatcherRegister.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(register, configService);

        doNothing().when(configService).addListener(eq(key), eq(group), any(Listener.class));
        when(configService.getConfig(key, group, 1000))
            .thenThrow(new NacosException(NacosException.HTTP_CLIENT_ERROR_CODE, "timeout"))
            .thenReturn("500");

        assertTrue(register.readConfig(Set.of(key)).orElseThrow().getItems().isEmpty());
        verify(configService, times(1)).removeListener(eq(key), eq(group), any(Listener.class));

        final ConfigTable secondRead = register.readConfig(Set.of(key)).orElseThrow();
        assertEquals(1, secondRead.getItems().size());
        assertEquals(key, secondRead.getItems().get(0).getName());
        assertEquals("500", secondRead.getItems().get(0).getValue());
        verify(configService, times(2)).addListener(eq(key), eq(group), any(Listener.class));
    }
}
