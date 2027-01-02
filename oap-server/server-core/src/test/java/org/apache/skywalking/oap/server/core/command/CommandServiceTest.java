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

package org.apache.skywalking.oap.server.core.command;

import com.google.gson.Gson;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.apache.skywalking.apm.network.common.v3.Command;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTargetType;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTaskRecord;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTriggerType;
import org.apache.skywalking.oap.server.core.query.input.EBPFNetworkDataCollectingSettings;
import org.apache.skywalking.oap.server.core.query.input.EBPFNetworkSamplingRule;
import org.apache.skywalking.oap.server.core.query.type.EBPFProfilingTaskExtension;
import org.apache.skywalking.oap.server.network.trace.component.command.EBPFProfilingTaskExtensionConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class CommandServiceTest {
    private static final Gson GSON = new Gson();

    @Test
    public void shouldSendThe4xxAnd5xxChoicesOfANetworkSamplingRuleSeparately() {
        final List<EBPFProfilingTaskExtensionConfig.NetworkSamplingRule> rules = sentRules(
            new EBPFNetworkSamplingRule("/only-4xx", 100, true, false, settings()),
            new EBPFNetworkSamplingRule("/only-5xx", 200, false, true, settings())
        );

        assertEquals(2, rules.size());

        assertEquals("/only-4xx", rules.get(0).getUriRegex());
        assertEquals(100, rules.get(0).getMinDuration());
        assertTrue(rules.get(0).isWhen4xx());
        assertFalse(rules.get(0).isWhen5xx());

        assertEquals("/only-5xx", rules.get(1).getUriRegex());
        assertEquals(200, rules.get(1).getMinDuration());
        assertFalse(rules.get(1).isWhen4xx());
        assertTrue(rules.get(1).isWhen5xx());
    }

    private static EBPFNetworkDataCollectingSettings settings() {
        return new EBPFNetworkDataCollectingSettings(true, 1024, true, 2048);
    }

    /**
     * @param rules the sampling rules of a network profiling task, as the user sets them
     * @return the sampling rules in the command that Rover receives for this task
     */
    private static List<EBPFProfilingTaskExtensionConfig.NetworkSamplingRule> sentRules(
        final EBPFNetworkSamplingRule... rules) {
        final EBPFProfilingTaskRecord task = new EBPFProfilingTaskRecord();
        task.setLogicalId("task");
        task.setTriggerType(EBPFProfilingTriggerType.FIXED_TIME.value());
        task.setTargetType(EBPFProfilingTargetType.NETWORK.value());
        task.setExtensionConfigJson(GSON.toJson(new EBPFProfilingTaskExtension(Arrays.asList(rules))));

        final Command command = new CommandService(null)
            .newEBPFProfilingTaskCommand(task, Collections.singletonList("process"))
            .serialize()
            .build();
        final String extensionConfig = command.getArgsList().stream()
                                              .filter(arg -> "ExtensionConfigJSON".equals(arg.getKey()))
                                              .findFirst()
                                              .orElseThrow()
                                              .getValue();
        return GSON.fromJson(extensionConfig, EBPFProfilingTaskExtensionConfig.class).getNetworkSamplings();
    }
}
