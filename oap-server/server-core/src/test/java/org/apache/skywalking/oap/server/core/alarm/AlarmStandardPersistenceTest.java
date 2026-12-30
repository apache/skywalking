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

package org.apache.skywalking.oap.server.core.alarm;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.source.TagAutocomplete;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AlarmStandardPersistenceTest {
    /**
     * {@code env} is a part of the configured {@code env_name}, but not a configured key.
     */
    @Test
    void onlyTheConfiguredTagKeysAreSearchable() {
        final ConfigService configService = mock(ConfigService.class);
        when(configService.getSearchableAlarmTags()).thenReturn("level, env_name");
        final Set<String> searchable = new HashSet<>();
        final SourceReceiver receiver = mock(SourceReceiver.class);
        doAnswer(inv -> searchable.add(((TagAutocomplete) inv.getArgument(0)).getTagKey())).when(receiver).receive(any());

        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(services.getService(ConfigService.class)).thenReturn(configService);
        when(services.getService(SourceReceiver.class)).thenReturn(receiver);
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        when(provider.provider()).thenReturn(services);
        final ModuleManager manager = mock(ModuleManager.class);
        when(manager.find(CoreModule.NAME)).thenReturn(provider);

        final AlarmMessage message = new AlarmMessage();
        message.setStartTime(System.currentTimeMillis());
        message.setTags(List.of(new Tag("level", "WARNING"), new Tag("env_name", "prod"), new Tag("env", "test")));
        new AlarmStandardPersistence(manager).doAlarm(List.of(message));

        assertEquals(Set.of("level", "env_name"), searchable);
    }
}
