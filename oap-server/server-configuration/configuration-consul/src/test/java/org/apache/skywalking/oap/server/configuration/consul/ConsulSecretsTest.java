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

package org.apache.skywalking.oap.server.configuration.consul;

import com.google.common.io.BaseEncoding;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.Test;
import org.kiwiproject.consul.cache.ConsulCache;
import org.kiwiproject.consul.cache.KVCache;
import org.kiwiproject.consul.model.kv.ImmutableValue;
import org.kiwiproject.consul.model.kv.Value;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

public class ConsulSecretsTest {
    private static final String KEY = "alarm.default.alarm-settings";

    @Test
    @SuppressWarnings("unchecked")
    public void shouldNotLogTheConfigValue() throws Exception {
        final ConsulConfigurationWatcherRegister register = mock(
            ConsulConfigurationWatcherRegister.class, CALLS_REAL_METHODS);
        final Map<String, Optional<String>> items = new ConcurrentHashMap<>();
        setField(register, "cachesByKey", new ConcurrentHashMap<>());
        setField(register, "configItemKeyedByName", items);
        final KVCache cache = mock(KVCache.class);
        final ArgumentCaptor<ConsulCache.Listener<String, Value>> listener = ArgumentCaptor.forClass(
            ConsulCache.Listener.class);

        try (MockedStatic<KVCache> caches = mockStatic(KVCache.class)) {
            caches.when(() -> KVCache.newCache(any(), eq(KEY))).thenReturn(cache);
            register.readConfig(Set.of(KEY));
        }
        verify(cache).addListener(listener.capture());

        final String logs = logsOf(() -> {
            listener.getValue().notify(Map.of(KEY, valueOf("https://hooks.example/s3cret")));
            assertEquals("https://hooks.example/s3cret", items.get(KEY).orElse(null));
            listener.getValue().notify(Map.of());
        });

        assertFalse(logs.contains("s3cret"), logs);
        assertTrue(logs.contains(KEY + ", has value: true"), logs);
        assertTrue(logs.contains(KEY + ", has value: false"), logs);
    }

    private static Value valueOf(final String value) {
        return ImmutableValue.builder()
                             .createIndex(0)
                             .modifyIndex(0)
                             .lockIndex(0)
                             .key(KEY)
                             .flags(0)
                             .value(BaseEncoding.base64().encode(value.getBytes(StandardCharsets.UTF_8)))
                             .build();
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        final Field field = ConsulConfigurationWatcherRegister.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static String logsOf(final Runnable action) {
        final Logger logger = (Logger) LogManager.getLogger(ConsulConfigurationWatcherRegister.class);
        final Level originalLevel = logger.getLevel();
        final StringWriter logs = new StringWriter();
        final WriterAppender appender = WriterAppender.createAppender(
            PatternLayout.newBuilder().withPattern("%level %msg%n%throwable").build(), null, logs, "logs", false, true);
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(logger.getName(), Level.INFO);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(logger.getName(), originalLevel);
        }
        return logs.toString();
    }
}
