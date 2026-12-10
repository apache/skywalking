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
 */

package org.apache.skywalking.oap.meter.analyzer.v2;

import com.google.common.collect.ImmutableMap;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterSystem;
import org.apache.skywalking.oap.server.core.analysis.meter.function.AcceptableValue;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataLabel;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataTable;
import org.apache.skywalking.oap.server.core.analysis.worker.MetricsStreamProcessor;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import static com.google.common.collect.ImmutableMap.of;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Analyzer building a labeled meter: one table entry per sample, keyed by the sample's labels in {@link DataLabel}
 * form.
 */
@ExtendWith(MockitoExtension.class)
public class AnalyzerLabeledTest {

    @Mock
    private MeterSystem meterSystem;

    @BeforeAll
    public static void setUp() {
        MeterEntity.setNamingControl(new NamingControl(512, 512, 512, new EndpointNameGrouping()));
    }

    @AfterAll
    public static void tearDown() {
        MeterEntity.setNamingControl(null);
    }

    @Test
    void analyseLabeledKeysEachSampleByItsLabels() {
        final AcceptableValue<DataTable> sink = mock(AcceptableValue.class);
        when(meterSystem.buildMetrics(anyString(), eq(DataTable.class))).thenReturn(sink);
        doNothing().when(meterSystem).create(anyString(), anyString(), any());

        final Analyzer analyzer = Analyzer.build(
            "http_requests_by_status",
            null,
            "http_requests.sum(['service', 'status', 'method']).service(['service'], Layer.GENERAL)",
            meterSystem
        );

        final ImmutableMap<String, SampleFamily> input = of(
            "http_requests",
            SampleFamilyBuilder.newBuilder(
                sample("500", "POST", 3),
                sample("200", "GET", 40),
                sample("404", "GET", 5)
            ).build()
        );

        try (MockedStatic<MetricsStreamProcessor> ignored = mockStatic(MetricsStreamProcessor.class)) {
            final MetricsStreamProcessor processor = mock(MetricsStreamProcessor.class);
            ignored.when(MetricsStreamProcessor::getInstance).thenReturn(processor);
            assertDoesNotThrow(() -> analyzer.analyse(input));
        }

        final ArgumentCaptor<DataTable> captor = ArgumentCaptor.forClass(DataTable.class);
        verify(sink).accept(any(MeterEntity.class), captor.capture());
        final DataTable table = captor.getValue();
        assertEquals(3, table.size());
        assertEquals(40L, table.get(label("200", "GET")));
        assertEquals(5L, table.get(label("404", "GET")));
        assertEquals(3L, table.get(label("500", "POST")));
    }

    private static String label(final String status, final String method) {
        final DataLabel label = new DataLabel();
        label.putAll(of("status", status, "method", method));
        return label.toString();
    }

    private static Sample sample(final String status, final String method, final double value) {
        return Sample.builder()
                     .name("http_requests")
                     .labels(of("service", "ds-api", "status", status, "method", method))
                     .value(value)
                     .timestamp(1_700_000_000_000L)
                     .build();
    }
}
