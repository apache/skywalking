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
import java.util.List;
import org.apache.skywalking.library.elasticsearch.requests.search.Search;
import org.apache.skywalking.library.elasticsearch.response.search.SearchResponse;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.TagType;
import org.apache.skywalking.oap.server.core.query.enumeration.Order;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.TopNCondition;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.query.zipkin.ZipkinQueryEsDAO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import zipkin2.storage.QueryRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Elasticsearch adds up to 10 whole documents to the answer of a search that sets no size, so a read that takes only the
 * aggregation has to ask for none.
 */
@ExtendWith(MockitoExtension.class)
class EsAggregationReadSizeTest {

    @Mock
    private ElasticSearchClient client;

    private Duration duration;

    @BeforeEach
    void setUp() {
        when(client.search(any(String[].class), any(Search.class))).thenReturn(new SearchResponse());
        duration = new Duration();
        duration.setStart("2020-08-09 1010");
        duration.setEnd("2020-08-09 1020");
        duration.setStep(Step.MINUTE);
    }

    @Test
    void sortMetrics_asksForNoDocument() {
        final TopNCondition condition = new TopNCondition();
        condition.setName("service_resp_time");
        condition.setTopN(10);
        condition.setOrder(Order.DES);

        new AggregationQueryEsDAO(client).sortMetrics(condition, "value", duration, Collections.emptyList());

        assertEquals(0, searchSize());
    }

    @Test
    void queryTagAutocompleteKeys_asksForNoDocument() throws Exception {
        new TagAutoCompleteQueryDAO(client).queryTagAutocompleteKeys(List.of(TagType.TRACE.name()), 10, duration);

        assertEquals(0, searchSize());
    }

    @Test
    void getTraces_asksForNoZipkinSpanDocument() {
        final long end = duration.getEndTimestamp();
        final QueryRequest request = QueryRequest.newBuilder()
                                                 .endTs(end)
                                                 .lookback(end - duration.getStartTimestamp())
                                                 .limit(10)
                                                 .build();

        new ZipkinQueryEsDAO(client).getTraces(request, duration);

        assertEquals(0, searchSize());
    }

    private Integer searchSize() {
        final ArgumentCaptor<Search> search = ArgumentCaptor.forClass(Search.class);
        verify(client).search(any(String[].class), search.capture());
        return search.getValue().getSize();
    }
}
