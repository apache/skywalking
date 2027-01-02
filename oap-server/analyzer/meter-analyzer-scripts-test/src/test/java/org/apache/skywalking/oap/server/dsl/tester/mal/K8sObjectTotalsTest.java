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

package org.apache.skywalking.oap.server.dsl.tester.mal;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import com.google.common.collect.ImmutableMap;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.MALClassGenerator;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalRuleLoader;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalTestRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs the shipped totals of {@code otel-rules/k8s/k8s-cluster.yaml} over the series that kube-state-metrics sends with
 * its default settings. Since 2.10.0 these have no {@code kube_*_labels}.
 */
class K8sObjectTotalsTest {

    /** The value of these series: when the object was created, in seconds. */
    private static final double CREATED_AT = 1798895692;

    private static Map<String, List<MalTestRule>> RULES;

    @BeforeAll
    static void loadShippedRules() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        RULES = MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/k8s"));
    }

    @Test
    void namespaces() throws Exception {
        assertTotal(3, "namespace_total", SampleFamilyBuilder.newBuilder(
            created("kube_namespace_created", ImmutableMap.of("namespace", "shop")),
            created("kube_namespace_created", ImmutableMap.of("namespace", "shop-staging")),
            created("kube_namespace_created", ImmutableMap.of("namespace", "billing"))
        ).build());
    }

    @Test
    void deploymentsOfOneNameInTwoNamespacesAreTwo() throws Exception {
        assertTotalOfWorkloads("deployment_total", "kube_deployment_created", "deployment");
    }

    @Test
    void statefulSetsOfOneNameInTwoNamespacesAreTwo() throws Exception {
        assertTotalOfWorkloads("statefulset_total", "kube_statefulset_created", "statefulset");
    }

    @Test
    void daemonSetsOfOneNameInTwoNamespacesAreTwo() throws Exception {
        assertTotalOfWorkloads("daemonset_total", "kube_daemonset_created", "daemonset");
    }

    /**
     * A scrape job that sets its own {@code namespace} label, and doesn't honor the scraped ones, renames the label of
     * the object to {@code exported_namespace}.
     */
    @Test
    void objectsAreCountedWhenTheScrapeJobSetsTheNamespace() throws Exception {
        assertTotal(2, "namespace_total", SampleFamilyBuilder.newBuilder(
            created("kube_namespace_created", ImmutableMap.of(
                "namespace", "kube-system", "exported_namespace", "shop")),
            created("kube_namespace_created", ImmutableMap.of(
                "namespace", "kube-system", "exported_namespace", "billing"))
        ).build());
        assertTotal(2, "deployment_total", SampleFamilyBuilder.newBuilder(
            created("kube_deployment_created", ImmutableMap.of(
                "namespace", "kube-system", "exported_namespace", "shop", "deployment", "web")),
            created("kube_deployment_created", ImmutableMap.of(
                "namespace", "kube-system", "exported_namespace", "billing", "deployment", "web"))
        ).build());
    }

    private static void assertTotalOfWorkloads(final String rule, final String metric,
                                               final String kind) throws Exception {
        assertTotal(3, rule, SampleFamilyBuilder.newBuilder(
            created(metric, ImmutableMap.of("namespace", "shop", kind, "web")),
            created(metric, ImmutableMap.of("namespace", "shop-staging", kind, "web")),
            created(metric, ImmutableMap.of("namespace", "shop", kind, "cart"))
        ).build());
    }

    private static void assertTotal(final double expected, final String rule,
                                    final SampleFamily received) throws Exception {
        final MalTestRule shipped = RULES.values().stream()
            .flatMap(List::stream)
            .filter(r -> r.getSourceFile().getName().equals("k8s-cluster.yaml"))
            .filter(r -> r.getName().equals(rule))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(rule + " not found"));
        final MalExpression expression = new MALClassGenerator()
            .compile(shipped.getName(), shipped.getFullExpression());
        // Any label here makes it a labeled metric, which the storage of an existing deployment refuses.
        assertEquals(List.of(), expression.metadata().getLabels());
        final SampleFamily result = expression.run(ImmutableMap.of(received.samples[0].getName(), received));
        assertEquals(1, result.samples.length, () -> rule + ": " + Arrays.toString(result.samples));
        assertEquals(expected, result.samples[0].getValue(), 0);
    }

    private static Sample created(final String metric, final Map<String, String> labels) {
        return Sample.builder()
                     .name(metric)
                     .labels(ImmutableMap.<String, String>builder().put("cluster", "test").putAll(labels).build())
                     .value(CREATED_AT)
                     .timestamp(System.currentTimeMillis())
                     .build();
    }
}
