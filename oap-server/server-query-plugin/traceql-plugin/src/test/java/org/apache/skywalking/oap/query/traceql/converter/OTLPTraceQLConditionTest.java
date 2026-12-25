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

package org.apache.skywalking.oap.query.traceql.converter;

import java.util.stream.Collectors;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLParseResult;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLQueryParser;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class OTLPTraceQLConditionTest {
    @Test
    void shouldSearchEachFieldInItsColumnAndTheOthersAsTags() {
        final OTLPTraceQueryCondition condition = condition(
            "{ resource.service.name = \"checkout\" && resource.service.instance.id = \"checkout-1\" && name = \"POST /pay\""
                + " && span.peer.service = \"bank\" && span.otel.scope.name = \"http\" && duration > 1ms && duration <= 2s"
                + " && span.http.route = \"/pay\" && resource.region = \"eu\" && .tier = \"gold\" }");

        assertEquals("checkout", condition.getServiceName());
        assertEquals("checkout-1", condition.getServiceInstance());
        assertEquals("POST /pay", condition.getSpanName());
        assertEquals("bank", condition.getPeerService());
        assertEquals("http", condition.getScopeName());
        assertEquals(1_001_000L, condition.getMinDurationNanos());
        assertEquals(2_000_000_000L, condition.getMaxDurationNanos());
        assertEquals("resource.region=eu,span.http.route=/pay,tier=gold",
                     condition.getTags().stream().map(Tag::toString).sorted().collect(Collectors.joining(",")));
    }

    @ParameterizedTest
    @CsvSource({"unspecified,0", "internal,1", "server,2", "client,3", "producer,4", "consumer,5"})
    void shouldSearchAKindByItsNumber(final String kind, final int number) {
        assertEquals(number, condition("{ kind = " + kind + " }").getKind());
    }

    @ParameterizedTest
    @CsvSource({"unset,0", "ok,1", "error,2"})
    void shouldSearchAStatusByItsNumber(final String status, final int number) {
        assertEquals(number, condition("{ status = " + status + " }").getStatusCode());
    }

    @Test
    void shouldSearchEverythingWithoutAFilter() {
        final OTLPTraceQueryCondition condition = condition("{}");

        assertNull(condition.getServiceName());
        assertNull(condition.getKind());
        assertNull(condition.getStatusCode());
        assertEquals(0, condition.getTags().size());
    }

    private static OTLPTraceQueryCondition condition(final String query) {
        final TraceQLParseResult parsed = TraceQLQueryParser.extractParams(query);
        assertFalse(parsed.hasError(), parsed.getErrorInfo());
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        OTLPTraceQLCondition.apply(parsed.getParams(), condition);
        return condition;
    }
}
