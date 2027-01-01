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

package org.apache.skywalking.oap.query.promql.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linecorp.armeria.common.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.apache.skywalking.oap.query.promql.PromQLConfig;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.query.MetadataQueryService;
import org.apache.skywalking.oap.server.core.query.MetricDefinition;
import org.apache.skywalking.oap.server.core.query.MetricsMetadataQueryService;
import org.apache.skywalking.oap.server.core.query.MetricsQueryService;
import org.apache.skywalking.oap.server.core.query.PointOfTime;
import org.apache.skywalking.oap.server.core.query.enumeration.MetricsType;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.MetricsCondition;
import org.apache.skywalking.oap.server.core.query.type.KVInt;
import org.apache.skywalking.oap.server.core.query.type.MetricsValues;
import org.apache.skywalking.oap.server.core.query.type.Service;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PromQLApiHandlerValidationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private ModuleManager moduleManager;
    private ModuleProvider moduleProvider;
    private MetadataQueryService metadataQueryService;
    private MetricsQueryService metricsQueryService;
    private PromQLApiHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        moduleManager = mock(ModuleManager.class);
        ModuleDefine moduleDefine = mock(ModuleDefine.class);
        moduleProvider = mock(ModuleProvider.class);
        metadataQueryService = mock(MetadataQueryService.class);
        metricsQueryService = mock(MetricsQueryService.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(moduleDefine);
        when(moduleDefine.provider()).thenReturn(moduleProvider);
        when(moduleProvider.getService(MetricsMetadataQueryService.class))
            .thenReturn(new MetricsMetadataQueryService());
        when(moduleProvider.getService(MetadataQueryService.class)).thenReturn(metadataQueryService);
        when(moduleProvider.getService(MetricsQueryService.class)).thenReturn(metricsQueryService);
        ValueColumnMetadata.INSTANCE.putIfAbsent("service_cpm", "value", Column.ValueDataType.COMMON_VALUE,
                                                0, DefaultScopeDefine.SERVICE);
        ValueColumnMetadata.INSTANCE.putIfAbsent("http_requests_total", "value", Column.ValueDataType.LABELED_VALUE,
                                                0, DefaultScopeDefine.SERVICE);
        handler = new PromQLApiHandler(moduleManager, new PromQLConfig());
    }

    @Test
    void metadataRejectsInvalidLimitAndRegex() throws Exception {
        assertBadData(handler.metadata(Optional.of("-1"), Optional.empty()));
        assertBadData(handler.metadata(Optional.of("abc"), Optional.empty()));
        assertBadData(handler.metadata(Optional.of("10"), Optional.of("[")));
    }

    @Test
    void metadataAcceptsNestedQuantifierRegex() throws Exception {
        JsonNode body = body(handler.metadata(Optional.empty(), Optional.of("(a+)+")));
        assertEquals("success", body.path("status").asText());
    }

    @Test
    void metadataZeroLimitReturnsNothing() throws Exception {
        MetricsMetadataQueryService metadataService = mock(MetricsMetadataQueryService.class);
        when(metadataService.listMetrics("")).thenReturn(Arrays.asList(
            new MetricDefinition("metric_a", MetricsType.REGULAR_VALUE, "service"),
            new MetricDefinition("metric_b", MetricsType.REGULAR_VALUE, "service")
        ));
        when(moduleProvider.getService(MetricsMetadataQueryService.class)).thenReturn(metadataService);
        handler = new PromQLApiHandler(moduleManager, new PromQLConfig());

        JsonNode emptyBody = body(handler.metadata(Optional.of("0"), Optional.empty()));
        assertEquals("success", emptyBody.path("status").asText());
        assertTrue(emptyBody.path("data").isEmpty());

        JsonNode limitedBody = body(handler.metadata(Optional.of("1"), Optional.empty()));
        assertEquals(1, limitedBody.path("data").size());
    }

    @Test
    void labelsRejectsInvalidLimitAndTimestamp() throws Exception {
        assertBadData(handler.labels(Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("-1")));
        assertBadData(handler.labels(Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("abc")));
        assertBadData(handler.labels(Optional.empty(), Optional.empty(), Optional.of("not-a-timestamp"), Optional.empty()));
        assertBadData(handler.labels(Optional.empty(), Optional.empty(), Optional.of("NaN"), Optional.empty()));
    }

    @Test
    void labelValuesRejectsInvalidLimitAndTimestamp() throws Exception {
        assertBadData(handler.labelValues("service", Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("-5")));
        assertBadData(handler.labelValues("service", Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("abc")));
        assertBadData(handler.labelValues("service", Optional.empty(), Optional.empty(), Optional.of("1e309"), Optional.empty()));
    }

    @Test
    void labelValuesOmitMissingLabelsAndPreserveEmptyValues() throws Exception {
        final String metricName = "promql_label_values_test_metric";
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            metricName, "value", Column.ValueDataType.LABELED_VALUE, 0, Scope.Service.getScopeId());
        try {
            MetricsQueryService metricsQueryService = mock(MetricsQueryService.class);
            when(moduleProvider.getService(MetricsQueryService.class)).thenReturn(metricsQueryService);
            when(metricsQueryService.readLabeledMetricsValuesWithoutEntity(eq(metricName), anyList(), any(Duration.class)))
                .thenReturn(Arrays.asList(metricsValues("{service=svc-a}"), metricsValues("{other=value}"),
                    metricsValues("{service=}"), metricsValues("{service=svc-a}")));
            handler = new PromQLApiHandler(moduleManager, new PromQLConfig());

            JsonNode body = body(handler.labelValues(
                "service", Optional.of(metricName), Optional.empty(), Optional.empty(), Optional.empty()));

            assertEquals("success", body.path("status").asText());
            assertEquals(2, body.path("data").size());
            assertEquals("svc-a", body.path("data").get(0).asText());
            assertEquals("", body.path("data").get(1).asText());
        } finally {
            ValueColumnMetadata.INSTANCE.remove(metricName);
        }
    }

    @Test
    void seriesRejectsInvalidLimitTimestampAndRegex() throws Exception {
        assertBadData(handler.series("service_traffic", "bad", "100", Optional.empty()));
        assertBadData(handler.series("service_traffic", "100", "200", Optional.of("-1")));
        assertBadData(handler.series("service_traffic", "100", "200", Optional.of("abc")));
        assertBadData(handler.series(
            "service_traffic{layer='GENERAL', service=~'['}", "100", "200", Optional.empty()));
        assertBadData(handler.series(
            "service_traffic{layer='GENERAL', limit='abc'}", "100", "200", Optional.empty()));
    }

    @Test
    void seriesPreservesErrorStatus() throws Exception {
        JsonNode body = body(handler.series("service_traffic", "100", "200", Optional.empty()));
        assertEquals("error", body.path("status").asText());
        assertEquals("bad_data", body.path("errorType").asText());
    }

    @Test
    void largeLimitIsAccepted() throws Exception {
        JsonNode body = body(handler.metadata(Optional.of("10001"), Optional.empty()));
        assertEquals("success", body.path("status").asText());
    }

    @Test
    void zeroLimitIsDisabledForLabelsAndLabelValues() throws Exception {
        JsonNode labelsBody = body(handler.labels(
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("0")));
        assertEquals("success", labelsBody.path("status").asText());
        assertTrue(labelsBody.path("data").size() > 1);

        JsonNode limitedLabelsBody = body(handler.labels(
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("1")));
        assertEquals(1, limitedLabelsBody.path("data").size());

        JsonNode scopeValuesBody = body(handler.labelValues(
            "scope", Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("0")));
        assertEquals("success", scopeValuesBody.path("status").asText());
        assertEquals(Scope.values().length, scopeValuesBody.path("data").size());
    }

    @Test
    void seriesTrafficLimitFromParameterAndLabel() throws Exception {
        List<Service> services = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            Service service = new Service();
            service.setName("service-" + i);
            service.setLayers(Collections.singleton("GENERAL"));
            services.add(service);
        }
        when(metadataQueryService.listServices("GENERAL", null)).thenReturn(services);

        assertEquals(100, seriesDataSize("service_traffic{layer='GENERAL'}", Optional.empty()));
        assertEquals(100, seriesDataSize("service_traffic{layer='GENERAL'}", Optional.of("0")));
        assertEquals(10, seriesDataSize("service_traffic{layer='GENERAL'}", Optional.of("10")));
        assertEquals(120, seriesDataSize("service_traffic{layer='GENERAL', limit='120'}", Optional.of("0")));
        assertEquals(0, seriesDataSize("service_traffic{layer='GENERAL', limit='0'}", Optional.empty()));
    }

    @Test
    void queryRejectsInvalidTimestamp() throws Exception {
        assertBadData(handler.query("up", Optional.of("NaN"), Optional.empty()));
        assertBadData(handler.query_range("up", "bad", "200", Optional.empty(), Optional.empty()));
        assertBadData(handler.query_range("up", "200", "100", Optional.empty(), Optional.empty()));
    }

    @Test
    void queryRangeReturnsBadDataForMismatchedMatrixSeriesCounts() throws Exception {
        final String singleMetric = "promql_single_series_metric";
        final String twoMetric = "promql_two_series_metric";
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            singleMetric, "value", Column.ValueDataType.LABELED_VALUE, 0, DefaultScopeDefine.SERVICE);
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            twoMetric, "value", Column.ValueDataType.LABELED_VALUE, 0, DefaultScopeDefine.SERVICE);
        try {
            when(metricsQueryService.readLabeledMetricsValues(
                any(MetricsCondition.class), anyList(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    final MetricsCondition condition = invocation.getArgument(0);
                    final Duration d = invocation.getArgument(2);
                    final MetricsValues first = metricValues(d, 1);
                    first.setLabel("{service_instance_id=a}");
                    if (singleMetric.equals(condition.getName())) {
                        return List.of(first);
                    }
                    final MetricsValues second = metricValues(d, 2);
                    second.setLabel("{service_instance_id=b}");
                    return List.of(first, second);
                });

            final JsonNode response = body(handler.query_range(
                twoMetric + "{service='serviceA', layer='GENERAL'} + "
                    + singleMetric + "{service='serviceA', layer='GENERAL'}",
                "2023-02-20T12:00:00Z", "2023-02-20T12:02:00Z", Optional.empty(), Optional.empty()));
            assertEquals("error", response.path("status").asText());
            assertEquals("bad_data", response.path("errorType").asText());
            assertEquals("Left and right metric series counts do not match.", response.path("error").asText());
        } finally {
            ValueColumnMetadata.INSTANCE.remove(singleMetric);
            ValueColumnMetadata.INSTANCE.remove(twoMetric);
        }
    }

    @Test
    void comparisonAfterArithmeticKeepsFinalResponseFormatting() throws Exception {
        when(metricsQueryService.readMetricsValues(any(MetricsCondition.class), any(Duration.class)))
            .thenAnswer(invocation -> metricValues(invocation.getArgument(1), 1));

        JsonNode response = body(handler.query(
            "service_cpm{service='serviceA', layer='GENERAL'} / 3 > 0.1",
            Optional.of("2023-02-20T12:00:00Z"), Optional.empty()));

        assertEquals("success", response.path("status").asText());
        assertEquals("0.33", response.path("data").path("result").get(0).path("value").get(1).asText());
    }

    @Test
    void comparisonUsesTheExactValue() throws Exception {
        when(metricsQueryService.readMetricsValues(any(MetricsCondition.class), any(Duration.class)))
            .thenAnswer(invocation -> metricValues(invocation.getArgument(1), 1));

        JsonNode response = body(handler.query(
            "service_cpm{service='serviceA', layer='GENERAL'} / 3 > 0.33",
            Optional.of("2023-02-20T12:00:00Z"), Optional.empty()));

        assertEquals("success", response.path("status").asText());
        assertEquals("0.33", response.path("data").path("result").get(0).path("value").get(1).asText());
    }

    @Test
    void rangeResponseIsRounded() throws Exception {
        when(metricsQueryService.readMetricsValues(any(MetricsCondition.class), any(Duration.class)))
            .thenAnswer(invocation -> metricValues(invocation.getArgument(1), 1));

        JsonNode response = body(handler.query_range(
            "service_cpm{service='serviceA', layer='GENERAL'} / 3",
            "2023-02-20T12:00:00Z", "2023-02-20T12:02:00Z", Optional.empty(), Optional.empty()));

        assertEquals("success", response.path("status").asText());
        JsonNode values = response.path("data").path("result").get(0).path("values");
        assertEquals(3, values.size(), response.toString());
        for (JsonNode value : values) {
            assertEquals("0.33", value.get(1).asText());
        }
    }

    @Test
    void aggregationAfterArithmeticKeepsFinalResponseFormatting() throws Exception {
        when(metricsQueryService.readLabeledMetricsValues(
            any(MetricsCondition.class), anyList(), any(Duration.class)))
            .thenAnswer(invocation -> {
                MetricsValues first = metricValues(invocation.getArgument(2), 1);
                first.setLabel("{service_instance_id=instance-a}");
                MetricsValues second = metricValues(invocation.getArgument(2), 1);
                second.setLabel("{service_instance_id=instance-b}");
                return List.of(first, second);
            });

        JsonNode response = body(handler.query(
            "sum(http_requests_total{service='serviceA', layer='GENERAL'} / 3)",
            Optional.of("2023-02-20T12:00:00Z"), Optional.empty()));

        assertEquals("success", response.path("status").asText());
        assertEquals("0.67", response.path("data").path("result").get(0).path("value").get(1).asText());
    }

    @Test
    void ordinaryAggregationKeepsExistingResponseFormatting() throws Exception {
        when(metricsQueryService.readMetricsValues(any(MetricsCondition.class), any(Duration.class)))
            .thenAnswer(invocation -> metricValues(invocation.getArgument(1), 1));

        JsonNode response = body(handler.query(
            "avg(service_cpm{service='serviceA', layer='GENERAL'})",
            Optional.of("2023-02-20T12:00:00Z"), Optional.empty()));

        assertEquals("success", response.path("status").asText());
        assertEquals("1.0", response.path("data").path("result").get(0).path("value").get(1).asText());
    }

    @Test
    void infiniteValuesAreWrittenAsPrometheusDoes() throws Exception {
        when(metricsQueryService.readMetricsValues(any(MetricsCondition.class), any(Duration.class)))
            .thenAnswer(invocation -> metricValues(invocation.getArgument(1), 1));

        assertEquals("+Inf", instantValue("service_cpm{service='serviceA', layer='GENERAL'} / 0"));
        assertEquals("-Inf", instantValue("(0 - service_cpm{service='serviceA', layer='GENERAL'}) / 0"));
        assertEquals("NaN", instantValue("service_cpm{service='serviceA', layer='GENERAL'} * 0 / 0"));
    }

    private String instantValue(String query) throws Exception {
        final JsonNode response = body(
            handler.query(query, Optional.of("2023-02-20T12:00:00Z"), Optional.empty()));
        assertEquals("success", response.path("status").asText(), response.toString());
        return response.path("data").path("result").get(0).path("value").get(1).asText();
    }

    private static MetricsValues metricValues(Duration duration, int value) {
        MetricsValues metricsValues = new MetricsValues();
        for (PointOfTime pointOfTime : duration.assembleDurationPoints()) {
            KVInt kvInt = new KVInt();
            kvInt.setId(String.valueOf(pointOfTime.getPoint()));
            kvInt.setValue(value);
            metricsValues.getValues().addKVInt(kvInt);
        }
        return metricsValues;
    }

    @Test
    void formatQueryPreservesWhitespaceInsideQuotedValues() throws Exception {
        JsonNode body = body(handler.format_query("metric { label = \"value with spaces and \\\"quotes\\\"\" }"));
        assertEquals("metric{label=\"value with spaces and \\\"quotes\\\"\"}", body.path("data").asText());
    }

    @Test
    void formatQueryPreservesWhitespaceInsideBacktickQuotedValues() throws Exception {
        JsonNode body = body(handler.format_query("metric { label = `value with spaces` }"));
        assertEquals("metric{label=`value with spaces`}", body.path("data").asText());
    }

    @Test
    void formatQueryPreservesBackslashesInsideBacktickQuotedValues() throws Exception {
        JsonNode body = body(handler.format_query("metric { label = `path\\to\\file name` }"));
        assertEquals("metric{label=`path\\to\\file name`}", body.path("data").asText());
    }

    @Test
    void formatQueryRemovesWhitespaceOutsideQuotedValues() throws Exception {
        JsonNode body = body(handler.format_query("  metric { label = \"value with spaces\" }  "));
        assertEquals("metric{label=\"value with spaces\"}", body.path("data").asText());
    }

    @Test
    void formatQueryPreservesWhitespaceBetweenWordCharactersInAggregation() throws Exception {
        JsonNode body = body(handler.format_query("sum by (service) (service_cpm)"));
        assertEquals("sum by(service)(service_cpm)", body.path("data").asText());
    }

    @Test
    void formatQueryPreservesWhitespaceBetweenWordCharactersInBooleanModifier() throws Exception {
        JsonNode body = body(handler.format_query("service_cpm > bool 1"));
        assertEquals("service_cpm>bool 1", body.path("data").asText());
    }

    private int seriesDataSize(String match, Optional<String> limit) throws Exception {
        JsonNode body = body(handler.series(match, "100", "200", limit));
        assertEquals("success", body.path("status").asText());
        return body.path("data").size();
    }

    private static MetricsValues metricsValues(String label) {
        MetricsValues metricsValues = new MetricsValues();
        metricsValues.setLabel(label);
        return metricsValues;
    }

    private static void assertBadData(HttpResponse response) throws Exception {
        JsonNode body = body(response);
        assertEquals("error", body.path("status").asText());
        assertEquals("bad_data", body.path("errorType").asText());
    }

    private static JsonNode body(HttpResponse response) throws Exception {
        return MAPPER.readTree(response.aggregate().join().contentUtf8());
    }
}
