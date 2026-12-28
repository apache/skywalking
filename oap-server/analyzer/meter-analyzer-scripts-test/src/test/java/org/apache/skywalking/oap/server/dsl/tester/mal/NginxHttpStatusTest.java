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

package org.apache.skywalking.oap.server.dsl.tester.mal;

import com.google.common.collect.ImmutableMap;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.MALClassGenerator;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterWindow;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalRuleLoader;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalTestRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs the shipped 4xx and 5xx rules of {@code otel-rules/nginx} over two scrapes of one NGINX, a minute apart. They
 * count every status of their class, including the ones only NGINX uses, such as 499, and no other status.
 */
class NginxHttpStatusTest {
    /**
     * The requests of the minute by status. Each count is a power of two, so a sum tells which statuses are in it.
     */
    private static final Map<String, Integer> REQUESTS = ImmutableMap.<String, Integer>builder()
        .put("400", 1)
        .put("404", 2)
        .put("413", 4)
        .put("429", 8)
        .put("499", 16)
        .put("500", 32)
        .put("501", 64)
        .put("502", 128)
        .put("507", 256)
        .put("200", 512)
        .put("302", 1024)
        .build();

    private static Map<String, List<MalTestRule>> RULES;

    @BeforeAll
    static void loadShippedRules() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatEndpointName(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(1));
        MeterEntity.setNamingControl(namingControl);

        RULES = MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/nginx"));
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        "nginx-service.yaml, http_4xx_requests_increment, 31",
        "nginx-service.yaml, http_5xx_requests_increment, 480",
        "nginx-instance.yaml, http_4xx_requests_increment, 31",
        "nginx-instance.yaml, http_5xx_requests_increment, 480",
        "nginx-endpoint.yaml, http_4xx_requests_increment_by_instance, 31",
        "nginx-endpoint.yaml, http_5xx_requests_increment_by_instance, 480"
    })
    void countsEveryStatusOfItsClass(final String file, final String name, final double expected) throws Exception {
        final MalExpression rule = compile(file, name);
        final long start = System.currentTimeMillis();
        CounterWindow.INSTANCE.reset();

        rule.run(scrape(start, 1));
        final SampleFamily result = rule.run(scrape(start + 60_000, 2));

        assertEquals(1, result.samples.length);
        assertEquals(expected, result.samples[0].getValue(), 0);
    }

    private static MalExpression compile(final String file, final String name) throws Exception {
        final MalTestRule rule = RULES.values().stream()
            .flatMap(List::stream)
            .filter(r -> r.getSourceFile().getName().equals(file))
            .filter(r -> r.getName().equals(name))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(name + " not found in " + file));
        return new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());
    }

    /**
     * The counters after the given number of minutes with {@link #REQUESTS}.
     */
    private static Map<String, SampleFamily> scrape(final long timestamp, final int minutes) {
        return ImmutableMap.of(
            "nginx_http_requests_total",
            SampleFamilyBuilder.newBuilder(
                REQUESTS.entrySet().stream()
                        .map(requests -> Sample.builder()
                                               .name("nginx_http_requests_total")
                                               .labels(ImmutableMap.of(
                                                   "service", "test-service",
                                                   "service_instance_id", "test-instance",
                                                   "route", "/test/**",
                                                   "status", requests.getKey()))
                                               .value(requests.getValue() * minutes)
                                               .timestamp(timestamp)
                                               .build())
                        .toArray(Sample[]::new)
            ).build());
    }
}
