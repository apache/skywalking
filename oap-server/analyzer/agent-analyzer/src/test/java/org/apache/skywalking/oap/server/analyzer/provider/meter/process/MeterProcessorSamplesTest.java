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

package org.apache.skywalking.oap.server.analyzer.provider.meter.process;

import com.google.common.collect.ImmutableMap;
import java.util.Arrays;
import org.apache.skywalking.apm.network.language.agent.v3.MeterData;
import org.apache.skywalking.apm.network.language.agent.v3.MeterSingleValue;
import org.apache.skywalking.oap.meter.analyzer.v2.MetricConvert;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MeterProcessorSamplesTest {

    @Test
    @SuppressWarnings("unchecked")
    void allRuleFilesReadTheSameSamples() {
        final MetricConvert first = mock(MetricConvert.class);
        final MetricConvert second = mock(MetricConvert.class);
        final MeterProcessService processService = mock(MeterProcessService.class);
        when(processService.converts()).thenReturn(Arrays.asList(first, second));
        final MeterProcessor processor = new MeterProcessor(processService);
        processor.read(MeterData.newBuilder()
                                .setService("service")
                                .setServiceInstance("instance")
                                .setTimestamp(1_700_000_040_000L)
                                .setSingleValue(MeterSingleValue.newBuilder().setName("requests").setValue(1))
                                .build());
        processor.process();

        final ArgumentCaptor<ImmutableMap<String, SampleFamily>> families = ArgumentCaptor.forClass(ImmutableMap.class);
        verify(first).toMeter(families.capture());
        verify(second).toMeter(families.capture());
        assertEquals(1, families.getAllValues().get(0).size());
        assertSame(families.getAllValues().get(0), families.getAllValues().get(1));
    }
}
