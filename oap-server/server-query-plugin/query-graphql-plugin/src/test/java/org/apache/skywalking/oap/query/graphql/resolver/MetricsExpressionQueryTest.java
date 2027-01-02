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

package org.apache.skywalking.oap.query.graphql.resolver;

import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.query.MetricsQueryService;
import org.apache.skywalking.oap.server.core.query.PointOfTime;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.Entity;
import org.apache.skywalking.oap.server.core.query.input.MetricsCondition;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValue;
import org.apache.skywalking.oap.server.core.query.type.IntValues;
import org.apache.skywalking.oap.server.core.query.type.KVInt;
import org.apache.skywalking.oap.server.core.query.type.MetricsValues;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MetricsExpressionQueryTest {
    private static final String TEST_METRIC = "mqe_concurrent_format_test_cpm";

    @Test
    public void concurrentExecExpressionFormattingProducesExactValues() throws Exception {
        final int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        final CyclicBarrier barrier = new CyclicBarrier(threads);
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            TEST_METRIC, "value", Column.ValueDataType.COMMON_VALUE, 0, Scope.Service.getScopeId());
        try {
            final MetricsQueryService queryService = mock(MetricsQueryService.class);
            final Duration duration = new Duration();
            duration.setStep(Step.MINUTE);
            duration.setStart("2026-01-01 0000");
            duration.setEnd("2026-01-01 0059");
            final List<PointOfTime> points = duration.assembleDurationPoints();

            final List<String[]> expectedFormatted = new ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                final DecimalFormat fmt = new DecimalFormat();
                fmt.setGroupingUsed(false);
                final String[] formatted = new String[points.size()];
                for (int i = 0; i < points.size(); i++) {
                    formatted[i] = fmt.format((double) ((t + 1) * 1000L + i));
                }
                expectedFormatted.add(formatted);
            }

            when(queryService.readMetricsValues(any(MetricsCondition.class), any(Duration.class)))
                .thenAnswer(invocation -> {
                    final MetricsCondition condition = invocation.getArgument(0);
                    final int idx = Integer.parseInt(condition.getEntity().getServiceName());
                    final MetricsValues metricsValues = new MetricsValues();
                    final IntValues intValues = new IntValues();
                    for (int i = 0; i < points.size(); i++) {
                        final KVInt kv = new KVInt();
                        kv.setId(String.valueOf(points.get(i).getPoint()));
                        kv.setValue((idx + 1) * 1000L + i);
                        intValues.addKVInt(kv);
                    }
                    metricsValues.setValues(intValues);
                    barrier.await(5, TimeUnit.SECONDS);
                    return metricsValues;
                });

            final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
            when(serviceHolder.getService(MetricsQueryService.class)).thenReturn(queryService);
            final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
            when(providerHolder.provider()).thenReturn(serviceHolder);
            final ModuleManager moduleManager = mock(ModuleManager.class);
            when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);

            final MetricsExpressionQuery query = new MetricsExpressionQuery(moduleManager);
            final List<CompletableFuture<Void>> futures = new ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                final int idx = t;
                final Entity entity = new Entity();
                entity.setScope(Scope.Service);
                entity.setServiceName(String.valueOf(idx));
                entity.setNormal(true);
                final String[] expected = expectedFormatted.get(idx);
                futures.add(query.execExpression(TEST_METRIC, entity, duration, false, false)
                                 .thenAccept(result -> {
                                     assertNull(result.getError());
                                     final List<MQEValue> values = result.getResults().get(0).getValues();
                                     assertEquals(expected.length, values.size());
                                     for (int i = 0; i < expected.length; i++) {
                                         assertEquals(expected[i], values.get(i).getValue());
                                     }
                                 }));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get();
        } finally {
            ValueColumnMetadata.INSTANCE.remove(TEST_METRIC);
        }
    }
}
