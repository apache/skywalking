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

package org.apache.skywalking.oap.server.starter.envoygateway;

import com.google.common.collect.ImmutableMap;
import java.io.File;
import java.io.FileReader;
import java.io.Reader;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import javassist.ClassPool;
import org.apache.skywalking.apm.network.common.v3.KeyStringValuePair;
import org.apache.skywalking.apm.network.logging.v3.LogData;
import org.apache.skywalking.apm.network.logging.v3.LogTags;
import org.apache.skywalking.oap.log.analyzer.v2.compiler.LALClassGenerator;
import org.apache.skywalking.oap.log.analyzer.v2.dsl.ExecutionContext;
import org.apache.skywalking.oap.log.analyzer.v2.dsl.LalExpression;
import org.apache.skywalking.oap.log.analyzer.v2.dsl.spec.filter.FilterSpec;
import org.apache.skywalking.oap.log.analyzer.v2.module.LogAnalyzerModule;
import org.apache.skywalking.oap.log.analyzer.v2.provider.LogAnalyzerModuleConfig;
import org.apache.skywalking.oap.log.analyzer.v2.provider.LogAnalyzerModuleProvider;
import org.apache.skywalking.oap.log.analyzer.v2.provider.log.listener.LogSinkListener;
import org.apache.skywalking.oap.log.analyzer.v2.provider.log.listener.LogSinkListenerFactory;
import org.apache.skywalking.oap.meter.analyzer.v2.MetricConvert;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.MALClassGenerator;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterWindow;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.CoreModuleConfig;
import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.config.HierarchyDefinitionService;
import org.apache.skywalking.oap.server.core.config.HierarchyDefinitionService.MatchingRule;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.query.type.Service;
import org.apache.skywalking.oap.server.core.source.LogBuilder;
import org.apache.skywalking.oap.server.core.source.LogMetadata;
import org.apache.skywalking.oap.server.library.module.ApplicationConfiguration;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.library.module.TerminalFriendlyTable;
import org.apache.skywalking.oap.server.starter.config.ApplicationConfigLoader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EnvoyGatewayMonitoringRulesTest {

    private static final String[] POSSIBLE_RESOURCES_PATHS = {
        "oap-server/server-starter/src/main/resources/",
        "../server-starter/src/main/resources/",
        "src/main/resources/"
    };

    private static File RESOURCES_DIR;

    @BeforeAll
    static void setUpAll() {
        RESOURCES_DIR = resolveResourcesDir();
        assertNotNull(RESOURCES_DIR, "Cannot find server-starter resources directory");
        MeterEntity.setNamingControl(new NamingControl(512, 512, 512, new EndpointNameGrouping()));
    }

    @AfterAll
    static void tearDownAll() {
        MeterEntity.setNamingControl(null);
    }

    @BeforeEach
    void resetCounterWindowBefore() {
        CounterWindow.INSTANCE.reset();
    }

    @AfterEach
    void resetCounterWindowAfter() {
        CounterWindow.INSTANCE.reset();
    }

    @Test
    void malRulesCompileAndEvaluateMultiPodDataAndControlPlaneInputs() throws Exception {
        final Map<String, Integer> expectedRuleCounts = new LinkedHashMap<>();
        expectedRuleCounts.put("controlplane-service.yaml", 26);
        expectedRuleCounts.put("controlplane-instance.yaml", 26);
        expectedRuleCounts.put("proxy-service.yaml", 24);
        expectedRuleCounts.put("proxy-instance.yaml", 28);
        expectedRuleCounts.put("proxy-endpoint.yaml", 14);

        final MALClassGenerator malGen = new MALClassGenerator(new ClassPool(true));
        final Map<String, Map<String, MalExpression>> compiledByFile = new HashMap<>();

        for (final Map.Entry<String, Integer> entry : expectedRuleCounts.entrySet()) {
            final String fileName = entry.getKey();
            final File yamlFile = new File(RESOURCES_DIR, "otel-rules/envoy-gateway/" + fileName);
            assertTrue(yamlFile.isFile(), "Missing MAL rule file: " + yamlFile);

            final Map<String, Object> config = loadYaml(yamlFile);
            final String expPrefix = (String) config.get("expPrefix");
            final String expSuffix = (String) config.get("expSuffix");
            final String metricPrefix = (String) config.get("metricPrefix");
            final String filterText = (String) config.get("filter");
            assertNotNull(malGen.compileFilter(filterText), fileName + " filter");

            @SuppressWarnings("unchecked")
            final List<Map<String, String>> rules = (List<Map<String, String>>) config.get("metricsRules");
            assertEquals(entry.getValue().intValue(), rules.size(), fileName + " rule count");

            final Map<String, MalExpression> compiledRules = new HashMap<>();
            for (final Map<String, String> rule : rules) {
                final String name = rule.get("name");
                final String fullExp = MetricConvert.formatExp(expPrefix, expSuffix, rule.get("exp"));
                final MalExpression compiled = malGen.compile(metricPrefix + "_" + name, fullExp);
                assertNotNull(compiled, fileName + "/" + name);
                compiledRules.put(name, compiled);
            }
            compiledByFile.put(fileName, compiledRules);
        }

        // Scalar REGULAR_VALUE metrics must not carry residual labels (prevents LABELED_VALUE registration)
        final Map<String, List<String>> scalarMetricsByFile = new LinkedHashMap<>();
        scalarMetricsByFile.put("controlplane-service.yaml", Arrays.asList(
            "k8s_client_latency_avg", "reconcile_debounce_pending", "wasm_cache_entries"));
        scalarMetricsByFile.put("controlplane-instance.yaml", Arrays.asList(
            "k8s_client_latency_avg", "reconcile_debounce_pending", "wasm_cache_entries"));
        scalarMetricsByFile.put("proxy-service.yaml", Arrays.asList(
            "downstream_http_latency_avg", "xds_connected_state", "warming_clusters",
            "tls_cert_expire_remaining_days"));
        scalarMetricsByFile.put("proxy-instance.yaml", Arrays.asList(
            "downstream_http_latency_avg", "ratelimit_limited_rate", "xds_update_rejected_rate",
            "xds_connected_state", "warming_clusters", "tls_cert_expire_remaining_days",
            "server_live", "server_uptime", "memory_allocated", "memory_heap_size", "worker_threads"));
        scalarMetricsByFile.put("proxy-endpoint.yaml", Arrays.asList(
            "upstream_latency_avg", "membership_total", "membership_healthy",
            "membership_degraded", "outlier_ejections_active"));
        for (final Map.Entry<String, List<String>> entry : scalarMetricsByFile.entrySet()) {
            final Map<String, MalExpression> rules = compiledByFile.get(entry.getKey());
            for (final String metricName : entry.getValue()) {
                final MalExpression expr = rules.get(metricName);
                assertNotNull(expr, "Missing scalar metric: " + entry.getKey() + "/" + metricName);
                assertFalse(expr.metadata().isHistogram(),
                    entry.getKey() + "/" + metricName + " must not be a histogram");
                assertTrue(expr.metadata().getLabels().isEmpty(),
                    entry.getKey() + "/" + metricName + " must be unlabeled REGULAR_VALUE, got labels: "
                        + expr.metadata().getLabels());
            }
        }

        // Service/endpoint rate counters summed across branches keep service_instance_id for multi-pod safety
        assertEquals(Set.of("service_instance_id"),
            new HashSet<>(compiledByFile.get("proxy-service.yaml").get("ratelimit_limited_rate").metadata().getLabels()));
        assertEquals(Set.of("service_instance_id"),
            new HashSet<>(compiledByFile.get("proxy-service.yaml").get("xds_update_rejected_rate").metadata().getLabels()));
        assertEquals(Set.of("service_instance_id"),
            new HashSet<>(compiledByFile.get("proxy-endpoint.yaml").get("circuit_breaker_overflow_rate").metadata().getLabels()));

        // Data-plane service: internal HCM excluded, multi-pod instance labels preserved
        final Map<String, MalExpression> proxySvc = compiledByFile.get("proxy-service.yaml");
        final Map<String, SampleFamily> hcmT1 = Collections.singletonMap(
            "envoy_http_downstream_rq_total",
            SampleFamilyBuilder.newBuilder(
                sample("envoy_http_downstream_rq_total", 100, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "ingress_http"),
                sample("envoy_http_downstream_rq_total", 200, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-2",
                    "envoy_http_conn_manager_prefix", "ingress_http"),
                sample("envoy_http_downstream_rq_total", 999, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "admin"),
                sample("envoy_http_downstream_rq_total", 888, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "eg-ready-http"),
                sample("envoy_http_downstream_rq_total", 777, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "eg-stats-http")
            ).build()
        );
        final Map<String, SampleFamily> hcmT2 = Collections.singletonMap(
            "envoy_http_downstream_rq_total",
            SampleFamilyBuilder.newBuilder(
                sample("envoy_http_downstream_rq_total", 160, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "ingress_http"),
                sample("envoy_http_downstream_rq_total", 320, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-2",
                    "envoy_http_conn_manager_prefix", "ingress_http"),
                sample("envoy_http_downstream_rq_total", 5000, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "admin"),
                sample("envoy_http_downstream_rq_total", 4000, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "eg-ready-http"),
                sample("envoy_http_downstream_rq_total", 3000, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "eg-stats-http")
            ).build()
        );
        proxySvc.get("downstream_http_rps").run(hcmT1);
        final SampleFamily rpsResult = proxySvc.get("downstream_http_rps").run(hcmT2);
        assertEquals(2, rpsResult.samples.length);
        final Map<String, Double> rpsByPod = new HashMap<>();
        for (final Sample s : rpsResult.samples) {
            assertFalse(s.getLabels().containsKey("envoy_http_conn_manager_prefix"));
            assertEquals("envoy-gateway::eg.default", s.getLabels().get("service_name"));
            rpsByPod.put(s.getLabels().get("service_instance_id"), s.getValue());
        }
        assertEquals(1.0, rpsByPod.get("pod-1"), 0.001);
        assertEquals(2.0, rpsByPod.get("pod-2"), 0.001);

        // Verify expPrefix is idempotent when service_name already carries envoy-gateway::
        final SampleFamily alreadyPrefixed = executeTwoPoints(
            proxySvc.get("downstream_http_rps"),
            "envoy_http_downstream_rq_total",
            new Sample[] {
                sample("envoy_http_downstream_rq_total", 10, 60_000L,
                    "service_name", "envoy-gateway::eg.default", "service_instance_id", "pod-prefixed",
                    "envoy_http_conn_manager_prefix", "ingress_http")
            },
            new Sample[] {
                sample("envoy_http_downstream_rq_total", 70, 120_000L,
                    "service_name", "envoy-gateway::eg.default", "service_instance_id", "pod-prefixed",
                    "envoy_http_conn_manager_prefix", "ingress_http")
            }
        );
        assertEquals(1, alreadyPrefixed.samples.length);
        assertEquals("envoy-gateway::eg.default", alreadyPrefixed.samples[0].getLabels().get("service_name"));

        // Data-plane service: TLS certificate expiry takes minimum across pods
        final SampleFamily certResult = proxySvc.get("tls_cert_expire_remaining_days").run(
            Collections.singletonMap(
                "envoy_server_days_until_first_cert_expiring",
                SampleFamilyBuilder.newBuilder(
                    sample("envoy_server_days_until_first_cert_expiring", 15, 60_000L,
                        "service_name", "eg.default", "service_instance_id", "pod-1"),
                    sample("envoy_server_days_until_first_cert_expiring", 42, 60_000L,
                        "service_name", "eg.default", "service_instance_id", "pod-2")
                ).build()
            )
        );
        assertEquals(1, certResult.samples.length);
        assertEquals(15.0, certResult.samples[0].getValue(), 0.001);

        // Data-plane service: millisecond histogram buckets are NOT multiplied by 1000
        final SampleFamily dpHist = executeTwoPoints(
            proxySvc.get("downstream_http_latency_percentile"),
            "envoy_http_downstream_rq_time",
            new Sample[] {
                sample("envoy_http_downstream_rq_time", 1, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "ingress_http", "le", "10"),
                sample("envoy_http_downstream_rq_time", 2, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "ingress_http", "le", "50"),
                sample("envoy_http_downstream_rq_time", 3, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "ingress_http", "le", "+Inf"),
                sample("envoy_http_downstream_rq_time", 100, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "admin", "le", "10")
            },
            new Sample[] {
                sample("envoy_http_downstream_rq_time", 5, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "ingress_http", "le", "10"),
                sample("envoy_http_downstream_rq_time", 12, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "ingress_http", "le", "50"),
                sample("envoy_http_downstream_rq_time", 15, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "ingress_http", "le", "+Inf"),
                sample("envoy_http_downstream_rq_time", 500, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_http_conn_manager_prefix", "admin", "le", "10")
            }
        );
        final Map<String, Double> dpBuckets = byLabel(dpHist, "le");
        assertEquals(4.0, dpBuckets.get("10"), 0.001);
        assertEquals(10.0, dpBuckets.get("50"), 0.001);
        assertEquals(12.0, dpBuckets.get(String.valueOf(Long.MAX_VALUE)), 0.001);
        assertNull(dpBuckets.get("10000"));

        // Data-plane endpoint, service, and instance: internal clusters (including bare "tracing") excluded;
        // endpoint additionally excludes empty envoy_cluster_name.
        final Sample[] internalClustersT1 = new Sample[] {
            clusterSample(10, 60_000L, "pod-1", "httproute/default/backend/rule/0"),
            clusterSample(10, 60_000L, "pod-1", "default/backend-svc"),
            clusterSample(50, 60_000L, "pod-1", "default/eg"),
            clusterSample(50, 60_000L, "pod-1", "xds_cluster"),
            clusterSample(50, 60_000L, "pod-1", "prometheus_stats"),
            clusterSample(50, 60_000L, "pod-1", "wasm_cluster"),
            clusterSample(50, 60_000L, "pod-1", "ratelimit_cluster"),
            clusterSample(50, 60_000L, "pod-1", "EmptyCluster"),
            clusterSample(50, 60_000L, "pod-1", "sds_cert"),
            clusterSample(50, 60_000L, "pod-1", "otel_metric_sink_0"),
            clusterSample(50, 60_000L, "pod-1", "metrics_otel_sink"),
            clusterSample(50, 60_000L, "pod-1", "accesslog_otel"),
            clusterSample(50, 60_000L, "pod-1", "tracing"),
            clusterSample(50, 60_000L, "pod-1", "tracing/otel")
        };
        final Sample[] internalClustersT2 = new Sample[] {
            clusterSample(70, 120_000L, "pod-1", "httproute/default/backend/rule/0"),
            clusterSample(40, 120_000L, "pod-1", "default/backend-svc"),
            clusterSample(500, 120_000L, "pod-1", "default/eg"),
            clusterSample(500, 120_000L, "pod-1", "xds_cluster"),
            clusterSample(500, 120_000L, "pod-1", "prometheus_stats"),
            clusterSample(500, 120_000L, "pod-1", "wasm_cluster"),
            clusterSample(500, 120_000L, "pod-1", "ratelimit_cluster"),
            clusterSample(500, 120_000L, "pod-1", "EmptyCluster"),
            clusterSample(500, 120_000L, "pod-1", "sds_cert"),
            clusterSample(500, 120_000L, "pod-1", "otel_metric_sink_0"),
            clusterSample(500, 120_000L, "pod-1", "metrics_otel_sink"),
            clusterSample(500, 120_000L, "pod-1", "accesslog_otel"),
            clusterSample(500, 120_000L, "pod-1", "tracing"),
            clusterSample(500, 120_000L, "pod-1", "tracing/otel")
        };
        final Sample[] epClustersT1 = Arrays.copyOf(internalClustersT1, internalClustersT1.length + 1);
        epClustersT1[internalClustersT1.length] = clusterSample(50, 60_000L, "pod-1", "");
        final Sample[] epClustersT2 = Arrays.copyOf(internalClustersT2, internalClustersT2.length + 1);
        epClustersT2[internalClustersT2.length] = clusterSample(500, 120_000L, "pod-1", "");

        final Map<String, MalExpression> proxyEp = compiledByFile.get("proxy-endpoint.yaml");
        final SampleFamily epRps = executeTwoPoints(
            proxyEp.get("upstream_rq_rps"),
            "envoy_cluster_upstream_rq_total",
            epClustersT1,
            epClustersT2
        );
        final Map<String, Double> epByCluster = byLabel(epRps, "envoy_cluster_name");
        assertEquals(2, epByCluster.size());
        assertEquals(1.0, epByCluster.get("httproute/default/backend/rule/0"), 0.001);
        assertEquals(0.5, epByCluster.get("default/backend-svc"), 0.001);
        assertFalse(epByCluster.containsKey("default/eg"));

        final SampleFamily svcUpstreamRps = executeTwoPoints(
            proxySvc.get("upstream_rq_rps"),
            "envoy_cluster_upstream_rq_total",
            internalClustersT1,
            internalClustersT2
        );
        assertEquals(1, svcUpstreamRps.samples.length);
        assertEquals(1.5, svcUpstreamRps.samples[0].getValue(), 0.001);

        // Data-plane service & instance: downstream_cx_active excludes internal listeners on 19001 and 19003
        final Map<String, SampleFamily> listenerBatch = Collections.singletonMap(
            "envoy_listener_downstream_cx_active",
            SampleFamilyBuilder.newBuilder(
                sample("envoy_listener_downstream_cx_active", 3, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_listener_address", "0.0.0.0_10080"),
                sample("envoy_listener_downstream_cx_active", 2, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_listener_address", "0.0.0.0_19001"),
                sample("envoy_listener_downstream_cx_active", 1, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_listener_address", "0.0.0.0_19003"),
                sample("envoy_listener_downstream_cx_active", 4, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_listener_address", "::_19001"),
                sample("envoy_listener_downstream_cx_active", 5, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-1",
                    "envoy_listener_address", "::_19003")
            ).build()
        );
        final SampleFamily svcCxActive = proxySvc.get("downstream_cx_active").run(listenerBatch);
        assertEquals(1, svcCxActive.samples.length);
        assertEquals(3.0, svcCxActive.samples[0].getValue(), 0.001);

        // Data-plane instance: includes per-pod runtime metrics and excludes bare "tracing" cluster
        final Map<String, MalExpression> proxyIns = compiledByFile.get("proxy-instance.yaml");
        for (final String metric : Arrays.asList("server_uptime", "memory_allocated", "memory_heap_size", "worker_threads")) {
            assertTrue(proxyIns.containsKey(metric), "Missing instance metric: " + metric);
        }
        final SampleFamily insCxActive = proxyIns.get("downstream_cx_active").run(listenerBatch);
        assertEquals(1, insCxActive.samples.length);
        assertEquals(3.0, insCxActive.samples[0].getValue(), 0.001);
        final SampleFamily insUpstreamRps = executeTwoPoints(
            proxyIns.get("upstream_rq_rps"),
            "envoy_cluster_upstream_rq_total",
            internalClustersT1,
            internalClustersT2
        );
        assertEquals(1, insUpstreamRps.samples.length);
        assertEquals(1.5, insUpstreamRps.samples[0].getValue(), 0.001);

        // mergeGateways: true — service_name="eg" excludes local cluster "eg" across ep/svc/ins
        // while keeping mergeBackends ("default/backend-svc") and route clusters.
        final Sample[] mergedT1 = new Sample[] {
            sample("envoy_cluster_upstream_rq_total", 10, 60_000L,
                "service_name", "eg", "service_instance_id", "pod-1", "envoy_cluster_name", "eg"),
            sample("envoy_cluster_upstream_rq_total", 10, 60_000L,
                "service_name", "eg", "service_instance_id", "pod-1", "envoy_cluster_name", "default/backend-svc"),
            sample("envoy_cluster_upstream_rq_total", 10, 60_000L,
                "service_name", "eg", "service_instance_id", "pod-1", "envoy_cluster_name", "httproute/default/backend/rule/0")
        };
        final Sample[] mergedT2 = new Sample[] {
            sample("envoy_cluster_upstream_rq_total", 500, 120_000L,
                "service_name", "eg", "service_instance_id", "pod-1", "envoy_cluster_name", "eg"),
            sample("envoy_cluster_upstream_rq_total", 40, 120_000L,
                "service_name", "eg", "service_instance_id", "pod-1", "envoy_cluster_name", "default/backend-svc"),
            sample("envoy_cluster_upstream_rq_total", 70, 120_000L,
                "service_name", "eg", "service_instance_id", "pod-1", "envoy_cluster_name", "httproute/default/backend/rule/0")
        };
        final SampleFamily mergedEpRps = executeTwoPoints(
            proxyEp.get("upstream_rq_rps"), "envoy_cluster_upstream_rq_total", mergedT1, mergedT2);
        final Map<String, Double> mergedEpByCluster = byLabel(mergedEpRps, "envoy_cluster_name");
        assertEquals(2, mergedEpByCluster.size());
        assertFalse(mergedEpByCluster.containsKey("eg"));
        assertEquals(0.5, mergedEpByCluster.get("default/backend-svc"), 0.001);
        assertEquals(1.0, mergedEpByCluster.get("httproute/default/backend/rule/0"), 0.001);

        final SampleFamily mergedSvcRps = executeTwoPoints(
            proxySvc.get("upstream_rq_rps"), "envoy_cluster_upstream_rq_total", mergedT1, mergedT2);
        assertEquals(1, mergedSvcRps.samples.length);
        assertEquals(1.5, mergedSvcRps.samples[0].getValue(), 0.001);

        final SampleFamily mergedInsRps = executeTwoPoints(
            proxyIns.get("upstream_rq_rps"), "envoy_cluster_upstream_rq_total", mergedT1, mergedT2);
        assertEquals(1, mergedInsRps.samples.length);
        assertEquals(1.5, mergedInsRps.samples[0].getValue(), 0.001);

        // Multi-instance asymmetric aggregation: leader-elected CP debounce uses MAX,
        // DP endpoint health uses MIN, degraded/ejection counts use MAX.
        final Map<String, MalExpression> cpSvcMulti = compiledByFile.get("controlplane-service.yaml");
        final SampleFamily debouncePending = cpSvcMulti.get("reconcile_debounce_pending").run(
            Collections.singletonMap(
                "reconcile_debounce_pending",
                SampleFamilyBuilder.newBuilder(
                    sample("reconcile_debounce_pending", 5, 60_000L,
                        "service_name", "envoy-gateway.envoy-gateway-system", "service_instance_id", "cp-pod-1"),
                    sample("reconcile_debounce_pending", 0, 60_000L,
                        "service_name", "envoy-gateway.envoy-gateway-system", "service_instance_id", "cp-pod-2")
                ).build()
            )
        );
        assertEquals(1, debouncePending.samples.length);
        assertEquals(5.0, debouncePending.samples[0].getValue(), 0.001);

        final SampleFamily memHealthy = proxyEp.get("membership_healthy").run(
            Collections.singletonMap(
                "envoy_cluster_membership_healthy",
                SampleFamilyBuilder.newBuilder(
                    sample("envoy_cluster_membership_healthy", 0, 60_000L,
                        "service_name", "eg.default", "service_instance_id", "pod-1",
                        "envoy_cluster_name", "httproute/default/backend/rule/0"),
                    sample("envoy_cluster_membership_healthy", 1, 60_000L,
                        "service_name", "eg.default", "service_instance_id", "pod-2",
                        "envoy_cluster_name", "httproute/default/backend/rule/0")
                ).build()
            )
        );
        assertEquals(1, memHealthy.samples.length);
        assertEquals(0.0, memHealthy.samples[0].getValue(), 0.001);

        final SampleFamily memDegraded = proxyEp.get("membership_degraded").run(
            Collections.singletonMap(
                "envoy_cluster_membership_degraded",
                SampleFamilyBuilder.newBuilder(
                    sample("envoy_cluster_membership_degraded", 2, 60_000L,
                        "service_name", "eg.default", "service_instance_id", "pod-1",
                        "envoy_cluster_name", "httproute/default/backend/rule/0"),
                    sample("envoy_cluster_membership_degraded", 0, 60_000L,
                        "service_name", "eg.default", "service_instance_id", "pod-2",
                        "envoy_cluster_name", "httproute/default/backend/rule/0")
                ).build()
            )
        );
        assertEquals(1, memDegraded.samples.length);
        assertEquals(2.0, memDegraded.samples[0].getValue(), 0.001);

        final SampleFamily outlierEjections = proxyEp.get("outlier_ejections_active").run(
            Collections.singletonMap(
                "envoy_cluster_outlier_detection_ejections_active",
                SampleFamilyBuilder.newBuilder(
                    sample("envoy_cluster_outlier_detection_ejections_active", 2, 60_000L,
                        "service_name", "eg.default", "service_instance_id", "pod-1",
                        "envoy_cluster_name", "httproute/default/backend/rule/0"),
                    sample("envoy_cluster_outlier_detection_ejections_active", 0, 60_000L,
                        "service_name", "eg.default", "service_instance_id", "pod-2",
                        "envoy_cluster_name", "httproute/default/backend/rule/0")
                ).build()
            )
        );
        assertEquals(1, outlierEjections.samples.length);
        assertEquals(2.0, outlierEjections.samples[0].getValue(), 0.001);

        // Rate-limit sum across heterogeneous raw labels:
        // (1) single pod with both branches present simultaneously,
        // (2) two pods reported as separate ResourceMetrics (pod-rl-1 local-only, pod-rl-2 global-only).
        final MalExpression svcRateLimit = proxySvc.get("ratelimit_limited_rate");
        final Map<String, SampleFamily> rlSameT1 = new HashMap<>();
        rlSameT1.put("envoy_http_local_rate_limit_rate_limited", SampleFamilyBuilder.newBuilder(
            sample("envoy_http_local_rate_limit_rate_limited", 10, 60_000L,
                "service_name", "eg.default", "service_instance_id", "pod-rl-same",
                "envoy_local_http_ratelimit_prefix", "http_local_rate_limiter")
        ).build());
        rlSameT1.put("envoy_cluster_ratelimit_over_limit", SampleFamilyBuilder.newBuilder(
            sample("envoy_cluster_ratelimit_over_limit", 5, 60_000L,
                "service_name", "eg.default", "service_instance_id", "pod-rl-same",
                "envoy_cluster_name", "httproute/default/backend/rule/0")
        ).build());
        final Map<String, SampleFamily> rlSameT2 = new HashMap<>();
        rlSameT2.put("envoy_http_local_rate_limit_rate_limited", SampleFamilyBuilder.newBuilder(
            sample("envoy_http_local_rate_limit_rate_limited", 14, 120_000L,
                "service_name", "eg.default", "service_instance_id", "pod-rl-same",
                "envoy_local_http_ratelimit_prefix", "http_local_rate_limiter")
        ).build());
        rlSameT2.put("envoy_cluster_ratelimit_over_limit", SampleFamilyBuilder.newBuilder(
            sample("envoy_cluster_ratelimit_over_limit", 11, 120_000L,
                "service_name", "eg.default", "service_instance_id", "pod-rl-same",
                "envoy_cluster_name", "httproute/default/backend/rule/0")
        ).build());
        svcRateLimit.run(rlSameT1);
        final SampleFamily rlSameOut = svcRateLimit.run(rlSameT2);
        assertEquals(1, rlSameOut.samples.length);
        assertEquals("envoy-gateway::eg.default", rlSameOut.samples[0].getLabels().get("service_name"));
        assertEquals("pod-rl-same", rlSameOut.samples[0].getLabels().get("service_instance_id"));
        assertEquals(10.0, rlSameOut.samples[0].getValue(), 0.001);

        final MalExpression svcRateLimitLocalOnly = compileRule(malGen, "proxy-service.yaml", "ratelimit_limited_rate");
        final SampleFamily rlLocalOut = executeTwoPoints(
            svcRateLimitLocalOnly,
            "envoy_http_local_rate_limit_rate_limited",
            new Sample[] {
                sample("envoy_http_local_rate_limit_rate_limited", 2, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-rl-1",
                    "envoy_local_http_ratelimit_prefix", "http_local_rate_limiter")
            },
            new Sample[] {
                sample("envoy_http_local_rate_limit_rate_limited", 5, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-rl-1",
                    "envoy_local_http_ratelimit_prefix", "http_local_rate_limiter")
            }
        );
        assertEquals(1, rlLocalOut.samples.length);
        assertEquals("pod-rl-1", rlLocalOut.samples[0].getLabels().get("service_instance_id"));
        assertEquals(3.0, rlLocalOut.samples[0].getValue(), 0.001);

        final MalExpression svcRateLimitGlobalOnly = compileRule(malGen, "proxy-service.yaml", "ratelimit_limited_rate");
        final SampleFamily rlGlobalOut = executeTwoPoints(
            svcRateLimitGlobalOnly,
            "envoy_cluster_ratelimit_over_limit",
            new Sample[] {
                sample("envoy_cluster_ratelimit_over_limit", 1, 60_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-rl-2",
                    "envoy_cluster_name", "httproute/default/backend/rule/0")
            },
            new Sample[] {
                sample("envoy_cluster_ratelimit_over_limit", 8, 120_000L,
                    "service_name", "eg.default", "service_instance_id", "pod-rl-2",
                    "envoy_cluster_name", "httproute/default/backend/rule/0")
            }
        );
        assertEquals(1, rlGlobalOut.samples.length);
        assertEquals("pod-rl-2", rlGlobalOut.samples[0].getLabels().get("service_instance_id"));
        assertEquals(7.0, rlGlobalOut.samples[0].getValue(), 0.001);

        final MalExpression insRateLimit = proxyIns.get("ratelimit_limited_rate");
        final Map<String, SampleFamily> insRlT1 = new HashMap<>();
        insRlT1.put("envoy_http_local_rate_limit_rate_limited", SampleFamilyBuilder.newBuilder(
            sample("envoy_http_local_rate_limit_rate_limited", 10, 60_000L,
                "service_name", "eg.default", "service_instance_id", "pod-rl-ins",
                "envoy_local_http_ratelimit_prefix", "http_local_rate_limiter")
        ).build());
        insRlT1.put("envoy_cluster_ratelimit_over_limit", SampleFamilyBuilder.newBuilder(
            sample("envoy_cluster_ratelimit_over_limit", 5, 60_000L,
                "service_name", "eg.default", "service_instance_id", "pod-rl-ins",
                "envoy_cluster_name", "httproute/default/backend/rule/0")
        ).build());
        final Map<String, SampleFamily> insRlT2 = new HashMap<>();
        insRlT2.put("envoy_http_local_rate_limit_rate_limited", SampleFamilyBuilder.newBuilder(
            sample("envoy_http_local_rate_limit_rate_limited", 12, 120_000L,
                "service_name", "eg.default", "service_instance_id", "pod-rl-ins",
                "envoy_local_http_ratelimit_prefix", "http_local_rate_limiter")
        ).build());
        insRlT2.put("envoy_cluster_ratelimit_over_limit", SampleFamilyBuilder.newBuilder(
            sample("envoy_cluster_ratelimit_over_limit", 9, 120_000L,
                "service_name", "eg.default", "service_instance_id", "pod-rl-ins",
                "envoy_cluster_name", "httproute/default/backend/rule/0")
        ).build());
        insRateLimit.run(insRlT1);
        final SampleFamily insRlOut = insRateLimit.run(insRlT2);
        assertEquals(1, insRlOut.samples.length);
        assertEquals("envoy-gateway::eg.default", insRlOut.samples[0].getLabels().get("service_name"));
        assertEquals("pod-rl-ins", insRlOut.samples[0].getLabels().get("service_instance_id"));
        assertEquals(6.0, insRlOut.samples[0].getValue(), 0.001);

        // Control-plane service: strips nodeID and name, rescales seconds histogram to ms, sums watchable_depth
        final Map<String, MalExpression> cpSvc = compiledByFile.get("controlplane-service.yaml");
        final SampleFamily xdsUpdate = executeTwoPoints(
            cpSvc.get("xds_snapshot_update_rate"),
            "xds_snapshot_update_total",
            new Sample[] {
                sample("xds_snapshot_update_total", 10, 60_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "status", "success", "nodeID", "proxy-a"),
                sample("xds_snapshot_update_total", 20, 60_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "status", "success", "nodeID", "proxy-b")
            },
            new Sample[] {
                sample("xds_snapshot_update_total", 40, 120_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "status", "success", "nodeID", "proxy-a"),
                sample("xds_snapshot_update_total", 50, 120_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "status", "success", "nodeID", "proxy-b")
            }
        );
        assertEquals(1, xdsUpdate.samples.length);
        assertFalse(xdsUpdate.samples[0].getLabels().containsKey("nodeID"));
        assertEquals(1.0, xdsUpdate.samples[0].getValue(), 0.001);

        final SampleFamily resApply = executeTwoPoints(
            cpSvc.get("resource_apply_rate"),
            "resource_apply_total",
            new Sample[] {
                sample("resource_apply_total", 1, 60_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "kind", "Service", "status", "success", "name", "svc-a"),
                sample("resource_apply_total", 2, 60_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "kind", "Service", "status", "success", "name", "svc-b")
            },
            new Sample[] {
                sample("resource_apply_total", 31, 120_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "kind", "Service", "status", "success", "name", "svc-a"),
                sample("resource_apply_total", 32, 120_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "kind", "Service", "status", "success", "name", "svc-b")
            }
        );
        assertEquals(1, resApply.samples.length);
        assertFalse(resApply.samples[0].getLabels().containsKey("name"));
        assertEquals(1.0, resApply.samples[0].getValue(), 0.001);

        final SampleFamily cpHist = executeTwoPoints(
            cpSvc.get("xds_endpoint_refresh_latency_percentile"),
            "xds_endpoint_refresh_duration_seconds",
            new Sample[] {
                sample("xds_endpoint_refresh_duration_seconds", 0, 60_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "le", "0.05"),
                sample("xds_endpoint_refresh_duration_seconds", 0, 60_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "le", "0.25"),
                sample("xds_endpoint_refresh_duration_seconds", 0, 60_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "le", "+Inf")
            },
            new Sample[] {
                sample("xds_endpoint_refresh_duration_seconds", 3, 120_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "le", "0.05"),
                sample("xds_endpoint_refresh_duration_seconds", 8, 120_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "le", "0.25"),
                sample("xds_endpoint_refresh_duration_seconds", 10, 120_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "le", "+Inf")
            }
        );
        final Map<String, Double> cpBuckets = byLabel(cpHist, "le");
        assertEquals(3.0, cpBuckets.get("50"), 0.001);
        assertEquals(8.0, cpBuckets.get("250"), 0.001);
        assertEquals(10.0, cpBuckets.get(String.valueOf(Long.MAX_VALUE)), 0.001);

        final SampleFamily xdsPublish = executeTwoPoints(
            cpSvc.get("xds_snapshot_publish_rate"),
            "xds_snapshot_publications_total",
            new Sample[] {
                sample("xds_snapshot_publications_total", 5, 60_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "path", "full", "status", "success")
            },
            new Sample[] {
                sample("xds_snapshot_publications_total", 65, 120_000L,
                    "service_name", "envoy-gateway.envoy-gateway-system",
                    "service_instance_id", "cp-1", "path", "full", "status", "success")
            }
        );
        assertEquals(1, xdsPublish.samples.length);
        assertEquals(1.0, xdsPublish.samples[0].getValue(), 0.001);
        assertFalse(cpSvc.containsKey("watchable_depth"));
        assertFalse(compiledByFile.get("controlplane-instance.yaml").containsKey("watchable_depth"));
    }

    @Test
    void multiPodIdleReplicaDoesNotDiluteAverageLatency() throws Exception {
        final MALClassGenerator malGen = new MALClassGenerator(new ClassPool(true));

        // 1. Control-plane service: active pod 40ms, idle pod rate=0, restarted pod negative delta
        final MalExpression cpSvcAvg = compileRule(malGen, "controlplane-service.yaml", "k8s_client_latency_avg");
        assertIdleAndRestartReturnEmpty(cpSvcAvg, "rest_client_request_duration_seconds_sum",
            "rest_client_request_duration_seconds_count", "envoy-gateway.envoy-gateway-system", 0.04, 40.0);

        // 2. Control-plane instance: idle pod returns EMPTY
        final MalExpression cpInsAvg = compileRule(malGen, "controlplane-instance.yaml", "k8s_client_latency_avg");
        assertIdleAndRestartReturnEmpty(cpInsAvg, "rest_client_request_duration_seconds_sum",
            "rest_client_request_duration_seconds_count", "envoy-gateway.envoy-gateway-system", 0.04, 40.0);

        // 3. Data-plane service: active pod 25ms, idle pod rate=0
        final MalExpression dpSvcAvg = compileRule(malGen, "proxy-service.yaml", "downstream_http_latency_avg");
        assertIdleAndRestartReturnEmpty(dpSvcAvg, "envoy_http_downstream_rq_time_sum",
            "envoy_http_downstream_rq_time_count", "eg.default", 25.0, 25.0,
            "envoy_http_conn_manager_prefix", "ingress_http");

        // 4. Data-plane instance: active pod 25ms, idle pod rate=0
        final MalExpression dpInsAvg = compileRule(malGen, "proxy-instance.yaml", "downstream_http_latency_avg");
        assertIdleAndRestartReturnEmpty(dpInsAvg, "envoy_http_downstream_rq_time_sum",
            "envoy_http_downstream_rq_time_count", "eg.default", 25.0, 25.0,
            "envoy_http_conn_manager_prefix", "ingress_http");

        // 5. Data-plane endpoint: active pod 15ms, idle pod rate=0
        final MalExpression dpEpAvg = compileRule(malGen, "proxy-endpoint.yaml", "upstream_latency_avg");
        assertIdleAndRestartReturnEmpty(dpEpAvg, "envoy_cluster_upstream_rq_time_sum",
            "envoy_cluster_upstream_rq_time_count", "eg.default", 15.0, 15.0,
            "envoy_cluster_name", "httproute/default/backend/rule/0");
    }

    @Test
    void lalRuleSamplesAbnormalAndSlowAccessLogsFrom24Attributes() throws Exception {
        final File lalFile = new File(RESOURCES_DIR, "lal/envoy-gateway.yaml");
        final Map<String, Object> config = loadYaml(lalFile);
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> rules = (List<Map<String, Object>>) config.get("rules");
        assertEquals(1, rules.size());
        final Map<String, Object> rule = rules.get(0);
        assertEquals("envoy-gateway-access-log", rule.get("name"));
        assertEquals("ENVOY_GATEWAY", rule.get("layer"));

        final LALClassGenerator generator = new LALClassGenerator(new ClassPool(true));
        generator.setClassNameHint("envoy-gateway-access-log");
        generator.setOutputType(LogBuilder.class);
        final LalExpression compiled = generator.compile((String) rule.get("dsl"));

        final int[] saved = {0};
        final FilterSpec filterSpec = buildFilterSpec(saved);

        // 1. Fast 200 without flags -> aborted
        final ExecutionContext fastOk = executeLal(
            compiled, filterSpec, "", accessLog("200", "-", "-", "-", "12",
                "httproute/default/backend/rule/0", "eg-route", "envoy-pod-1"));
        assertTrue(fastOk.shouldAbort());
        assertEquals(0, saved[0]);

        // 2. 503 with empty serviceInstance -> kept, service prefixed, instance from k8s.pod.name,
        //    endpoint from upstream_cluster
        final ExecutionContext err503 = executeLal(
            compiled, filterSpec, "", accessLog("503", "-", "-", "-", "45",
                "httproute/default/backend/rule/0", "eg-route", "envoy-pod-1"));
        assertFalse(err503.shouldAbort());
        assertEquals(1, saved[0]);
        final LogBuilder err503Out = (LogBuilder) err503.output();
        assertEquals("envoy-gateway::eg.default", readField(err503Out, "service"));
        assertEquals("envoy-pod-1", readField(err503Out, "serviceInstance"));
        assertEquals("httproute/default/backend/rule/0", readField(err503Out, "endpoint"));
        final Map<String, String> err503Tags = readTags(err503Out);
        assertEquals("503", err503Tags.get("http.status_code"));
        assertFalse(err503Tags.containsKey("response.flag"));

        // 3. 200 with response_flags=UF and "-" upstream_cluster -> endpoint is NOT populated from route_name
        final ExecutionContext flagged = executeLal(
            compiled, filterSpec, "existing-pod", accessLog("200", "UF", "-", "-", "25",
                "-", "eg-fallback-route", "envoy-pod-2"));
        assertFalse(flagged.shouldAbort());
        assertEquals(2, saved[0]);
        final LogBuilder flaggedOut = (LogBuilder) flagged.output();
        assertEquals("envoy-gateway::eg.default", readField(flaggedOut, "service"));
        assertEquals("existing-pod", readField(flaggedOut, "serviceInstance"));
        assertNull(readField(flaggedOut, "endpoint"));
        final Map<String, String> flaggedTags = readTags(flaggedOut);
        assertEquals("200", flaggedTags.get("http.status_code"));
        assertEquals("UF", flaggedTags.get("response.flag"));

        // 4. Slow 200 (duration=1500) -> kept with slow rate-limit bucket
        final ExecutionContext slow = executeLal(
            compiled, filterSpec, "", accessLog("200", "-", "-", "-", "1500",
                "httproute/default/backend/rule/0", "eg-route", "envoy-pod-3"));
        assertFalse(slow.shouldAbort());
        assertEquals(3, saved[0]);

        // 5. Upstream transport failure with 200 -> kept with failure rate-limit bucket
        final ExecutionContext upFail = executeLal(
            compiled, filterSpec, "", accessLog("200", "-", "TLS handshake failure", "-", "10",
                "httproute/default/backend/rule/0", "eg-route", "envoy-pod-4"));
        assertFalse(upFail.shouldAbort());
        assertEquals(4, saved[0]);

        // 6. Unstructured text-only log (all 5 filter tags empty) -> kept in :unstructured bucket
        final ExecutionContext unstructured = executeLal(
            compiled, filterSpec, "", accessLogWithService("envoy-gateway::eg.default", "", "", "", "", "",
                "", "", "envoy-pod-5"));
        assertFalse(unstructured.shouldAbort());
        assertEquals(5, saved[0]);
        final LogBuilder unstructuredOut = (LogBuilder) unstructured.output();
        assertEquals("envoy-gateway::eg.default", readField(unstructuredOut, "service"));
        assertNull(readField(unstructuredOut, "endpoint"));

        // 7. Fast HTTP response_code=0 (no HTTP response sent before abort/disconnect) -> NOT aborted, enters :0 bucket
        final ExecutionContext zeroFast = executeLal(
            compiled, filterSpec, "", accessLog("0", "-", "-", "-", "12",
                "httproute/default/backend/rule/0", "eg-route", "envoy-pod-6"));
        assertFalse(zeroFast.shouldAbort());
        assertEquals(6, saved[0]);
        final LogBuilder zeroFastOut = (LogBuilder) zeroFast.output();
        assertEquals("0", readTags(zeroFastOut).get("http.status_code"));

        // 8. Slow HTTP response_code=0 (duration=1500, flags="-") -> enters :0 error bucket, not :slow
        final ExecutionContext zeroSlow = executeLal(
            compiled, filterSpec, "", accessLogWithService("envoy-gateway::eg-zero-slow.default",
                "0", "-", "-", "-", "1500", "httproute/default/backend/rule/0", "eg-route", "envoy-pod-7"));
        assertFalse(zeroSlow.shouldAbort());
        assertEquals(7, saved[0]);
        final LogBuilder zeroSlowOut = (LogBuilder) zeroSlow.output();
        assertEquals("0", readTags(zeroSlowOut).get("http.status_code"));

        // 9. Healthy TCP/TLS connections (response_code=0, protocol="-", no flags/failure) -> aborted (fast & long-lived)
        final ExecutionContext tcpHealthyFast = executeLal(
            compiled, filterSpec, "", accessLogWithProtocol("envoy-gateway::eg.default", "0", "-",
                "-", "-", "-", "12", "tcproute/default/eg-tcp/rule/0", "-", "envoy-pod-8"));
        assertTrue(tcpHealthyFast.shouldAbort());
        final ExecutionContext tcpHealthyLong = executeLal(
            compiled, filterSpec, "", accessLogWithProtocol("envoy-gateway::eg.default", "0", "-",
                "-", "-", "-", "60000", "tcproute/default/eg-tcp/rule/0", "-", "envoy-pod-9"));
        assertTrue(tcpHealthyLong.shouldAbort());
        assertEquals(7, saved[0]);

        // 10. Failed TCP/TLS connection (response_code=0, protocol="-", response_flags="UF") -> kept, no http.status_code=0
        final ExecutionContext tcpFailed = executeLal(
            compiled, filterSpec, "", accessLogWithProtocol("envoy-gateway::eg.default", "0", "-",
                "UF", "-", "-", "25", "tcproute/default/eg-tcp/rule/0", "-", "envoy-pod-10"));
        assertFalse(tcpFailed.shouldAbort());
        assertEquals(8, saved[0]);
        final LogBuilder tcpFailedOut = (LogBuilder) tcpFailed.output();
        final Map<String, String> tcpFailedTags = readTags(tcpFailedOut);
        assertFalse(tcpFailedTags.containsKey("http.status_code"));
        assertEquals("UF", tcpFailedTags.get("response.flag"));

        final Set<String> samplerIds = readSamplerIds(filterSpec);
        assertTrue(samplerIds.contains("envoy-gateway::eg.default:503"));
        assertTrue(samplerIds.contains("envoy-gateway::eg.default:UF"));
        assertTrue(samplerIds.contains("envoy-gateway::eg.default:slow"));
        assertTrue(samplerIds.contains("envoy-gateway::eg.default:failure"));
        assertTrue(samplerIds.contains("envoy-gateway::eg.default:unstructured"));
        assertTrue(samplerIds.contains("envoy-gateway::eg.default:0"));
        assertTrue(samplerIds.contains("envoy-gateway::eg-zero-slow.default:0"));
        assertFalse(samplerIds.contains("envoy-gateway::eg-zero-slow.default:slow"));
    }

    @Test
    void hierarchyDefinitionLinksEnvoyGatewayLayersAndMatchesServices() {
        final CoreModuleConfig coreConfig = new CoreModuleConfig();
        coreConfig.setEnableHierarchy(true);
        final HierarchyDefinitionService service = new HierarchyDefinitionService(coreConfig);

        final Map<String, Integer> levels = service.getLayerLevels();
        assertEquals(Integer.valueOf(3), levels.get("OTLP_GENERAL"));
        assertEquals(Integer.valueOf(3), levels.get("ENVOY_AI_GATEWAY"));
        assertEquals(Integer.valueOf(2), levels.get("ENVOY_GATEWAY"));
        assertEquals(Integer.valueOf(2), levels.get("ENVOY_GATEWAY_CP"));
        assertEquals(Integer.valueOf(0), levels.get("K8S_SERVICE"));

        final Map<String, Map<String, MatchingRule>> hierarchy = service.getHierarchyDefinition();
        final MatchingRule otlpToEg = hierarchy.get("OTLP_GENERAL").get("ENVOY_GATEWAY");
        final MatchingRule otlpToK8s = hierarchy.get("OTLP_GENERAL").get("K8S_SERVICE");
        final MatchingRule aigwToEg = hierarchy.get("ENVOY_AI_GATEWAY").get("ENVOY_GATEWAY");
        final MatchingRule aigwToK8s = hierarchy.get("ENVOY_AI_GATEWAY").get("K8S_SERVICE");
        final MatchingRule egToK8s = hierarchy.get("ENVOY_GATEWAY").get("K8S_SERVICE");
        final MatchingRule cpToK8s = hierarchy.get("ENVOY_GATEWAY_CP").get("K8S_SERVICE");

        assertNotNull(otlpToEg);
        assertNull(otlpToK8s);
        assertNotNull(aigwToEg);
        assertNotNull(aigwToK8s);
        assertNotNull(egToK8s);
        assertNotNull(cpToK8s);

        assertTrue(otlpToEg.match(svc("eg.default"), svc("eg.default")));
        assertFalse(otlpToEg.match(svc("eg.default"), svc("other.default")));
        assertTrue(aigwToEg.match(svc("eg"), svc("eg.default")));
        assertTrue(aigwToK8s.match(svc("eg"), svc("eg.default")));
        assertTrue(egToK8s.match(svc("eg.default"), svc("eg.default")));
        assertTrue(cpToK8s.match(
            svc("envoy-gateway.envoy-gateway-system"),
            svc("envoy-gateway.envoy-gateway-system")));
    }

    @Test
    void applicationYmlEnablesEnvoyGatewayRulesAndSearchableTags() throws Exception {
        final ApplicationConfigLoader loader = new ApplicationConfigLoader(new TerminalFriendlyTable("test"));
        final ApplicationConfiguration configuration = loader.load();

        final Properties otelConfig = configuration.getModuleConfiguration("receiver-otel")
                                                   .getProviderConfiguration("default");
        final String enabledRules = (String) otelConfig.get("enabledOtelMetricsRules");
        final List<String> malList = Arrays.asList(enabledRules.split(","));
        assertTrue(malList.contains("envoy-gateway/*"), "Missing envoy-gateway/* in: " + enabledRules);

        final String logTags = (String) otelConfig.get("otlpLogSearchableTags");
        assertEquals("level,severity,ai_route_type", logTags);

        final Properties logConfig = configuration.getModuleConfiguration("log-analyzer")
                                                  .getProviderConfiguration("default");
        final String lalFiles = (String) logConfig.get("lalFiles");
        final List<String> lalList = Arrays.asList(lalFiles.split(","));
        final int egIdx = lalList.indexOf("envoy-gateway");
        final int defaultIdx = lalList.indexOf("default");
        assertTrue(egIdx >= 0, "Missing envoy-gateway in: " + lalFiles);
        assertTrue(egIdx < defaultIdx, "envoy-gateway must appear before default in: " + lalFiles);
    }

    private static MalExpression compileRule(final MALClassGenerator malGen,
                                             final String fileName,
                                             final String ruleName) throws Exception {
        final File yamlFile = new File(RESOURCES_DIR, "otel-rules/envoy-gateway/" + fileName);
        final Map<String, Object> config = loadYaml(yamlFile);
        final String expPrefix = (String) config.get("expPrefix");
        final String expSuffix = (String) config.get("expSuffix");
        final String metricPrefix = (String) config.get("metricPrefix");
        @SuppressWarnings("unchecked")
        final List<Map<String, String>> rules = (List<Map<String, String>>) config.get("metricsRules");
        for (final Map<String, String> rule : rules) {
            if (ruleName.equals(rule.get("name"))) {
                return malGen.compile(
                    metricPrefix + "_" + ruleName,
                    MetricConvert.formatExp(expPrefix, expSuffix, rule.get("exp")));
            }
        }
        throw new AssertionError("Rule not found: " + fileName + "/" + ruleName);
    }

    private static void assertIdleAndRestartReturnEmpty(final MalExpression expr,
                                                        final String sumMetric,
                                                        final String countMetric,
                                                        final String serviceName,
                                                        final double activeSumDelta,
                                                        final double expectedLatency,
                                                        final String... extraLabels) {
        CounterWindow.INSTANCE.reset();
        final long t1 = 60_000L;
        final long t2 = 120_000L;

        // Pod A active: delta count=10, sum=10*activeSumDelta
        expr.run(latencyBatch(sumMetric, countMetric, serviceName, "pod-a", t1, 100.0, 50.0, extraLabels));
        final SampleFamily active = expr.run(
            latencyBatch(sumMetric, countMetric, serviceName, "pod-a", t2,
                100.0 + 10.0 * activeSumDelta, 60.0, extraLabels));
        assertEquals(1, active.samples.length);
        assertEquals(expectedLatency, active.samples[0].getValue(), 0.001);

        // Pod B idle: rate==0 -> EMPTY (must not emit 0 and dilute service avg)
        expr.run(latencyBatch(sumMetric, countMetric, serviceName, "pod-b", t1, 200.0, 50.0, extraLabels));
        final SampleFamily idle = expr.run(
            latencyBatch(sumMetric, countMetric, serviceName, "pod-b", t2, 200.0, 50.0, extraLabels));
        assertEquals(SampleFamily.EMPTY, idle);

        // Pod C restarted: counters reset lower -> negative delta -> EMPTY
        expr.run(latencyBatch(sumMetric, countMetric, serviceName, "pod-c", t1, 200.0, 50.0, extraLabels));
        final SampleFamily restarted = expr.run(
            latencyBatch(sumMetric, countMetric, serviceName, "pod-c", t2, 10.0, 5.0, extraLabels));
        assertEquals(SampleFamily.EMPTY, restarted);
    }

    private static Map<String, SampleFamily> latencyBatch(final String sumMetric,
                                                          final String countMetric,
                                                          final String serviceName,
                                                          final String pod,
                                                          final long timestamp,
                                                          final double sumVal,
                                                          final double countVal,
                                                          final String... extraLabels) {
        final String[] kvs = new String[4 + extraLabels.length];
        kvs[0] = "service_name";
        kvs[1] = serviceName;
        kvs[2] = "service_instance_id";
        kvs[3] = pod;
        System.arraycopy(extraLabels, 0, kvs, 4, extraLabels.length);
        final Map<String, SampleFamily> batch = new HashMap<>();
        batch.put(sumMetric, SampleFamilyBuilder.newBuilder(sample(sumMetric, sumVal, timestamp, kvs)).build());
        batch.put(countMetric, SampleFamilyBuilder.newBuilder(sample(countMetric, countVal, timestamp, kvs)).build());
        return batch;
    }

    private static SampleFamily executeTwoPoints(final MalExpression expr,
                                                 final String metricName,
                                                 final Sample[] t1,
                                                 final Sample[] t2) {
        expr.run(Collections.singletonMap(metricName, SampleFamilyBuilder.newBuilder(t1).build()));
        return expr.run(Collections.singletonMap(metricName, SampleFamilyBuilder.newBuilder(t2).build()));
    }

    private static Sample clusterSample(final double value,
                                        final long timestamp,
                                        final String pod,
                                        final String cluster) {
        return sample("envoy_cluster_upstream_rq_total", value, timestamp,
            "service_name", "eg.default", "service_instance_id", pod, "envoy_cluster_name", cluster);
    }

    private static Sample sample(final String name,
                                 final double value,
                                 final long timestamp,
                                 final String... kvs) {
        final ImmutableMap.Builder<String, String> labels = ImmutableMap.builder();
        for (int i = 0; i < kvs.length; i += 2) {
            labels.put(kvs[i], kvs[i + 1]);
        }
        return Sample.builder()
                     .name(name)
                     .labels(labels.build())
                     .value(value)
                     .timestamp(timestamp)
                     .build();
    }

    private static Map<String, Double> byLabel(final SampleFamily family, final String label) {
        return Arrays.stream(family.samples)
                     .collect(Collectors.toMap(s -> s.getLabels().get(label), Sample::getValue));
    }

    private static Service svc(final String name) {
        final Service service = new Service();
        service.setName(name);
        service.setShortName(name);
        return service;
    }

    private static LogData accessLog(final String status,
                                     final String flags,
                                     final String upFail,
                                     final String termDetails,
                                     final String duration,
                                     final String cluster,
                                     final String route,
                                     final String podName) {
        return accessLogWithService("eg.default", status, flags, upFail, termDetails, duration,
            cluster, route, podName);
    }

    private static LogData accessLogWithService(final String serviceName,
                                                final String status,
                                                final String flags,
                                                final String upFail,
                                                final String termDetails,
                                                final String duration,
                                                final String cluster,
                                                final String route,
                                                final String podName) {
        return accessLogWithProtocol(serviceName, status, "HTTP/1.1", flags, upFail, termDetails,
            duration, cluster, route, podName);
    }

    private static LogData accessLogWithProtocol(final String serviceName,
                                                 final String status,
                                                 final String protocol,
                                                 final String flags,
                                                 final String upFail,
                                                 final String termDetails,
                                                 final String duration,
                                                 final String cluster,
                                                 final String route,
                                                 final String podName) {
        final Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("start_time", "2026-12-25T03:00:00.000Z");
        attrs.put("method", "GET");
        attrs.put("x-envoy-origin-path", "/api/v1/items");
        attrs.put("protocol", protocol);
        attrs.put("response_code", status);
        attrs.put("response_flags", flags);
        attrs.put("response_code_details", "via_upstream");
        attrs.put("connection_termination_details", termDetails);
        attrs.put("upstream_transport_failure_reason", upFail);
        attrs.put("bytes_received", "0");
        attrs.put("bytes_sent", "128");
        attrs.put("duration", duration);
        attrs.put("x-envoy-upstream-service-time", "10");
        attrs.put("x-forwarded-for", "10.0.0.1");
        attrs.put("user-agent", "curl/8.0");
        attrs.put("x-request-id", "req-123");
        attrs.put(":authority", "api.example.com");
        attrs.put("upstream_host", "10.244.0.5:8080");
        attrs.put("upstream_cluster", cluster);
        attrs.put("upstream_local_address", "10.244.0.2:41234");
        attrs.put("downstream_local_address", "10.244.0.2:8080");
        attrs.put("downstream_remote_address", "10.0.0.1:51234");
        attrs.put("requested_server_name", "-");
        attrs.put("route_name", route);
        attrs.put("k8s.namespace.name", "default");
        attrs.put("k8s.pod.name", podName);

        final LogTags.Builder tags = LogTags.newBuilder();
        attrs.forEach((k, v) -> tags.addData(KeyStringValuePair.newBuilder().setKey(k).setValue(v).build()));
        return LogData.newBuilder()
                      .setService(serviceName)
                      .setTimestamp(1_700_000_000_000L)
                      .setTags(tags.build())
                      .build();
    }

    private static ExecutionContext executeLal(final LalExpression expr,
                                               final FilterSpec filterSpec,
                                               final String serviceInstance,
                                               final LogData logData) {
        final LogMetadata metadata = LogMetadata.builder()
                                                .service(logData.getService())
                                                .serviceInstance(serviceInstance)
                                                .layer(Layer.ENVOY_GATEWAY.name())
                                                .timestamp(logData.getTimestamp())
                                                .build();
        final ExecutionContext ctx = new ExecutionContext().init(metadata, logData.toBuilder());
        expr.execute(filterSpec, ctx);
        return ctx;
    }

    private static FilterSpec buildFilterSpec(final int[] saved) throws Exception {
        final ModuleManager manager = mock(ModuleManager.class);
        setField(manager, "isInPrepareStage", false);
        when(manager.find(anyString())).thenReturn(mock(ModuleProviderHolder.class));

        final ModuleProviderHolder logHolder = mock(ModuleProviderHolder.class);
        final LogAnalyzerModuleProvider logProvider = mock(LogAnalyzerModuleProvider.class);
        when(logProvider.getMetricConverts()).thenReturn(Collections.emptyList());
        when(logHolder.provider()).thenReturn(logProvider);
        when(manager.find(LogAnalyzerModule.NAME)).thenReturn(logHolder);

        final ModuleProviderHolder coreHolder = mock(ModuleProviderHolder.class);
        when(coreHolder.provider()).thenReturn(mock(ModuleServiceHolder.class));
        when(manager.find(CoreModule.NAME)).thenReturn(coreHolder);

        final FilterSpec spec = new FilterSpec(manager, new LogAnalyzerModuleConfig());
        final LogSinkListenerFactory recording = () -> new LogSinkListener() {
            @Override
            public LogSinkListener parse(final LogMetadata metadata, final Object input, final ExecutionContext ctx) {
                return this;
            }

            @Override
            public void build() {
                saved[0]++;
            }
        };
        setField(spec, "sinkListenerFactories", new ArrayList<>(Collections.singletonList(recording)));
        return spec;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> readTags(final LogBuilder builder) throws Exception {
        final List<String[]> raw = (List<String[]>) readField(builder, "lalTags");
        final Map<String, String> map = new HashMap<>();
        for (final String[] entry : raw) {
            map.put(entry[0], entry[1]);
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> readSamplerIds(final FilterSpec filterSpec) throws Exception {
        final Map<String, ?> map = (Map<String, ?>) readField(filterSpec.sampler(), "rateLimitSamplersByString");
        return new HashSet<>(map.keySet());
    }

    private static Object readField(final Object target, final String name) throws Exception {
        Class<?> clazz = target.getClass();
        while (clazz != null) {
            try {
                final Field field = clazz.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (final NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        Class<?> clazz = target.getClass();
        while (clazz != null) {
            try {
                final Field field = clazz.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (final NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadYaml(final File file) throws Exception {
        try (Reader reader = new FileReader(file)) {
            return new Yaml().load(reader);
        }
    }

    private static File resolveResourcesDir() {
        for (final String path : POSSIBLE_RESOURCES_PATHS) {
            final File dir = new File(path);
            if (dir.isDirectory() && new File(dir, "oal").isDirectory()) {
                return dir;
            }
        }
        return null;
    }
}
