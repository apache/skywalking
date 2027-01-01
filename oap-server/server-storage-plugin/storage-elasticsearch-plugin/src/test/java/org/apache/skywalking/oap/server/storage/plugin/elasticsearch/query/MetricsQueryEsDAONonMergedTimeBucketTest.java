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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.query;

import java.util.Collections;
import org.apache.skywalking.library.elasticsearch.requests.search.BoolQuery;
import org.apache.skywalking.library.elasticsearch.requests.search.RangeQuery;
import org.apache.skywalking.library.elasticsearch.requests.search.Search;
import org.apache.skywalking.library.elasticsearch.response.search.SearchResponse;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MetricsQueryEsDAONonMergedTimeBucketTest {

    private static final String NON_MERGED_METRIC = "non_merged_time_bucket_test_metric";

    @Mock
    private ElasticSearchClient client;

    @BeforeEach
    void setUp() {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            NON_MERGED_METRIC, "value", Column.ValueDataType.COMMON_VALUE, 0, 1
        );
    }

    @AfterEach
    void tearDown() {
        ValueColumnMetadata.INSTANCE.remove(NON_MERGED_METRIC);
    }

    @Test
    void attachesTimeBucketRangeQueryForNonMergedMetricIndex() {
        when(client.search(any(String[].class), any(Search.class))).thenReturn(new SearchResponse());

        final Duration duration = new Duration();
        duration.setStep(Step.HOUR);
        duration.setStart("2020-08-08 12");
        duration.setEnd("2020-08-08 15");

        new MetricsQueryEsDAO(client).readLabeledMetricsValuesWithoutEntity(
            NON_MERGED_METRIC, "value", Collections.emptyList(), duration
        );

        final ArgumentCaptor<Search> searchCaptor = ArgumentCaptor.forClass(Search.class);
        verify(client).search(any(String[].class), searchCaptor.capture());

        final Search search = searchCaptor.getValue();
        assertNotNull(search.getQuery(), "Non-merged index search must attach TIME_BUCKET range query");
        final BoolQuery boolQuery = assertInstanceOf(BoolQuery.class, search.getQuery());
        assertEquals(1, boolQuery.getMust().size());
        final RangeQuery rangeQuery = assertInstanceOf(RangeQuery.class, boolQuery.getMust().get(0));
        assertEquals(Metrics.TIME_BUCKET, rangeQuery.getName());
        assertEquals(duration.getStartTimeBucket(), rangeQuery.getGte());
        assertEquals(duration.getEndTimeBucket(), rangeQuery.getLte());
    }
}
