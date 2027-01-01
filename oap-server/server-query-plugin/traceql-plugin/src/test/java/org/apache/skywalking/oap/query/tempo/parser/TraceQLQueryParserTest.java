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

package org.apache.skywalking.oap.query.tempo.parser;

import org.apache.skywalking.oap.query.traceql.exception.IllegalExpressionException;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLParseResult;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLQueryParams;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLQueryParser;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLQueryVisitor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test TraceQL parser.
 */
public class TraceQLQueryParserTest {

    @Test
    public void testUnscopedServiceName() {
        String query = "{.service.name=\"frontend\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("frontend", params.getServiceName());
    }

    @Test
    public void testScopedServiceName() {
        String query = "{resource.service.name=\"backend\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("backend", params.getServiceName());
    }

    @Test
    public void testScopeRemoteService() {
        String query = "{resource.remote.service=\"backend\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("backend", params.getRemoteServiceName());
    }

    @Test
    public void testScopeServiceInstance() {
        String query = "{resource.instance=\"backend_instance\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("backend_instance", params.getServiceInstance());
    }

    @Test
    public void testDurationFilter() {
        String query = "{duration > 100ms}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals(100001L, params.getMinDuration()); // > 100ms: at least 100000 + 1 microseconds
    }

    @Test
    public void testRepeatedDurationBoundsKeepTheTightestRangeInEitherOrder() {
        assertDurationRange("{duration>500ms && duration>100ms && duration<1s && duration<2s}", 500_001L, 999_999L);
        assertDurationRange("{duration<2s && duration<1s && duration>100ms && duration>500ms}", 500_001L, 999_999L);
    }

    @Test
    public void testRepeatedDurationBoundsCompareInclusiveMicroseconds() {
        assertDurationRange("{duration>100ms && duration>=100000us && duration<1s && duration<=1000ms}", 100_001L, 999_999L);
        assertDurationRange("{duration>=500ms && duration>100ms && duration<=1s && duration<2s}", 500_000L, 1_000_000L);
    }

    private static void assertDurationRange(final String query, final long min, final long max) {
        final TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), result.getErrorInfo());
        assertEquals(min, result.getParams().getMinDuration(), query);
        assertEquals(max, result.getParams().getMaxDuration(), query);
    }

    @Test
    public void testComplexQuery() {
        String query = "{.service.name=\"myservice\" && duration > 1s && .http.status_code=\"200\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("myservice", params.getServiceName());
        assertEquals(1000001L, params.getMinDuration()); // > 1s: at least 1000000 + 1 microseconds
        assertEquals("200", params.getHttpStatusCode());
    }

    @Test
    public void testHttpAttributes() {
        String query = "{.http.method=\"GET\" && .http.url=\"/api/test\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("GET", params.getTags().get("http.method"));
        assertEquals("/api/test", params.getTags().get("http.url"));
    }

    @Test
    public void testEscapesInStringValues() {
        assertTagValue("SELECT \"id\" FROM t", "\"SELECT \\\"id\\\" FROM t\"");
        assertTagValue("it's", "'it\\'s'");
        assertTagValue("C:\\new", "\"C:\\\\new\"");
        assertTagValue("a\nb\tc", "\"a\\nb\\tc\"");
        // Not an escape, so the backslash stays.
        assertTagValue("\\d+", "\"\\d+\"");
    }

    private static void assertTagValue(final String expected, final String literal) {
        final TraceQLParseResult result = TraceQLQueryParser.extractParams("{span.db.statement=" + literal + "}");
        assertFalse(result.hasError(), result.getErrorInfo());
        assertEquals(expected, result.getParams().getTags().get("span.db.statement"), literal);
    }

    @Test
    public void testScopedHttpAttributes() {
        // the scope is kept, the datasources without scopes read the flattened view
        String query = "{span.http.method=\"POST\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("POST", params.getTags().get("span.http.method"));
        assertEquals("POST", params.flatTags().get("http.method"));
    }

    @Test
    public void testResourceAndSpanScopesStayApart() {
        TraceQLParseResult result = TraceQLQueryParser.extractParams("{resource.env=\"prod\" && span.env=\"dev\" && .region=\"eu\"}");
        assertFalse(result.hasError(), result.getErrorInfo());
        TraceQLQueryParams params = result.getParams();
        assertEquals("prod", params.getTags().get("resource.env"));
        assertEquals("dev", params.getTags().get("span.env"));
        assertEquals("eu", params.getTags().get("region"));
        assertEquals(3, params.getTags().size());
        // flattened, the two scopes collapse onto one key: the last one written wins, which is why the OTLP
        // datasource reads the scoped map instead
        assertEquals("eu", params.flatTags().get("region"));
    }

    @Test
    public void testIntrinsicScopedAttributeIsASyntaxError() {
        // `intrinsic` is a scope token of the tag-name endpoints only; as an attribute prefix it never parses
        TraceQLParseResult result = TraceQLQueryParser.extractParams("{intrinsic.name=\"GET /\"}");
        assertTrue(result.hasError());
        assertTrue(result.getErrorInfo().startsWith("Invalid TraceQL"), result.getErrorInfo());
    }

    @Test
    public void testNameIntrinsicField() {
        String query = "{name=\"HTTP GET\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("HTTP GET", params.getSpanName());
    }

    @Test
    public void testSpanName() {
        String query = "{span.name=\"HTTP GET\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);
        assertEquals("HTTP GET", params.getSpanName());
    }

    @Test
    public void testComplexQueryWithAllFields() {
        // Test the exact query from user:
        // {span.http.method="GET" && resource.service.name="frontend" && duration>100ms && name="HTTP GET" && duration<10ms && status="ok"}
        String query = "{span.http.method=\"GET\" && resource.service.name=\"frontend\" && duration>100ms && name=\"HTTP GET\" && duration<10ms && status=\"ok\"}";
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertFalse(result.hasError(), "Parse should succeed");
        TraceQLQueryParams params = result.getParams();
        assertNotNull(params);

        // Check service name
        assertEquals("frontend", params.getServiceName());

        // Check span name
        assertEquals("HTTP GET", params.getSpanName());

        // Check duration (both min and max should be set)
        assertEquals(100001L, params.getMinDuration()); // > 100ms
        assertEquals(9999L, params.getMaxDuration()); // < 10ms

        // Check status
        assertEquals("ok", params.getStatus());

        // Check http.method tag, scope kept
        assertEquals("GET", params.getTags().get("span.http.method"));
    }

    @Test
    public void testScopedSpanIntrinsics() {
        TraceQLParseResult result = TraceQLQueryParser.extractParams("{span:kind=server && span:duration>100ms && span:name=\"GET /\"}");
        assertFalse(result.hasError(), "Parse should succeed: " + result.getErrorInfo());
        TraceQLQueryParams params = result.getParams();
        assertEquals("server", params.getKind());
        assertEquals(100_001L, params.getMinDuration());
        assertEquals("GET /", params.getSpanName());
    }

    @Test
    public void testOtherScopedIntrinsicsAreRejected() {
        TraceQLParseResult result = TraceQLQueryParser.extractParams("{trace:duration>1s}");
        assertTrue(result.hasError(), "trace: intrinsics have no column to filter on");
        assertTrue(result.getErrorInfo().contains("trace:duration"), result.getErrorInfo());
    }

    @Test
    public void testKeywordLiteralsForKindAndStatus() {
        TraceQLParseResult result = TraceQLQueryParser.extractParams("{kind=server && status=error}");
        assertFalse(result.hasError(), result.getErrorInfo());
        assertEquals("server", result.getParams().getKind());
        assertEquals("error", result.getParams().getStatus());
        result = TraceQLQueryParser.extractParams("{status=\"OK\"}");
        assertFalse(result.hasError(), result.getErrorInfo());
        assertEquals("ok", result.getParams().getStatus());
    }

    @Test
    public void testAllWildcardOnStatusAndKindIsNoFilter() {
        // The query Grafana's Tempo builder sends for a dashboard whose variables are all set to All.
        TraceQLParseResult result = TraceQLQueryParser.extractParams(
            "{resource.instance=\"*\" && resource.service.name=\"*\" && name=\"*\" && status=\"*\"}");
        assertFalse(result.hasError(), result.getErrorInfo());
        assertNull(result.getParams().getStatus());
        assertEquals("*", result.getParams().getServiceName());
        assertEquals("*", result.getParams().getSpanName());

        result = TraceQLQueryParser.extractParams("{kind=\"*\"}");
        assertFalse(result.hasError(), result.getErrorInfo());
        assertNull(result.getParams().getKind());

        assertRefused("{rootName=\"*\"}", "Unsupported intrinsic rootName");
    }

    @Test
    public void testBooleanLiteralTrueIsNoFilter() {
        TraceQLParseResult result = TraceQLQueryParser.extractParams("{true}");
        assertFalse(result.hasError(), result.getErrorInfo());
        TraceQLQueryParams params = result.getParams();
        assertNull(params.getServiceName());
        assertNull(params.getSpanName());
        assertNull(params.getMinDuration());
        assertNull(params.getMaxDuration());
        assertNull(params.getStatus());
        assertNull(params.getKind());
        assertTrue(params.getTags().isEmpty());

        result = TraceQLQueryParser.extractParams("{(true) && resource.service.name=\"frontend\" && true}");
        assertFalse(result.hasError(), result.getErrorInfo());
        assertEquals("frontend", result.getParams().getServiceName());
        assertTrue(result.getParams().getTags().isEmpty());

        result = TraceQLQueryParser.extractParams("{((true))}");
        assertFalse(result.hasError(), result.getErrorInfo());
        assertTrue(result.getParams().getTags().isEmpty());

        // Boolean attribute values (StaticValue: TrueLiteral / FalseLiteral) must remain unaffected by FalseExpr.
        result = TraceQLQueryParser.extractParams("{true && span.cache_hit=true && span.error=false}");
        assertFalse(result.hasError(), result.getErrorInfo());
        assertEquals("true", result.getParams().getTags().get("span.cache_hit"));
        assertEquals("false", result.getParams().getTags().get("span.error"));
    }

    @Test
    public void testSyntaxErrorsAreRefusedInsteadOfRecovered() {
        // every one of these used to parse "successfully" with the offending part dropped (#14093)
        String[] queries = {
            "{(resource.service.name=\"a\" || resource.service.name=\"b\")}",
            "{resource.service.name=\"a\" || resource.service.name=\"b\"}",
            "{span.http.method=~\"G.*\"}",
            "{http.method=\"NOPE\"}",
            "{service.name=\"skywalking\"}",
            "{event.name=\"nope\"}",
            "{true=true}",
            "{TRUE}",
            "{ this is not traceql"
        };
        for (String query : queries) {
            TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
            assertTrue(result.hasError(), query);
            assertTrue(result.getErrorInfo().startsWith("Invalid TraceQL: line 1:"), result.getErrorInfo());
        }
    }

    @Test
    public void testOrInsideASpansetNamesTheConstruct() {
        TraceQLParseResult result = TraceQLQueryParser.extractParams(
            "{(resource.service.name=\"songs\" || resource.service.name=\"rating\")}");
        assertTrue(result.hasError());
        assertTrue(result.getErrorInfo().contains("OR (||) is not supported"), result.getErrorInfo());
    }

    @Test
    public void testUnsupportedConstructsAreRefused() {
        assertRefused("{span.http.method!=\"GET\"}", "Unsupported operator !=");
        assertRefused("{status!=error}", "Unsupported operator !=");
        assertRefused("{name>\"a\"}", "Unsupported operator >");
        assertRefused("{duration=99999ms}", "Unsupported operator = on duration");
        assertRefused("{status=\"STATUS_CODE_ERROR\"}", "Unsupported status value");
        assertRefused("{kind=SERVERISH}", "Unsupported kind value");
        assertRefused("{rootName=\"x\"}", "Unsupported intrinsic rootName");
        assertRefused("{false}", "false matches no span");
        assertRefused("{(false)}", "false matches no span");
        assertRefused("{false && resource.service.name=\"frontend\"}", "false matches no span");
        assertRefused("{span.cache_hit=true && false}", "false matches no span");
        assertRefused("{!true}", "Negation");
        assertRefused("{!false}", "Negation");
        assertRefused("{!(span.http.method=\"GET\")}", "Negation");
        assertRefused("{span.nonexistent.tag}", "existence");
        assertRefused("{resource.service.name=\"a\"} && {span.http.method=\"NOPE\"}", "Multiple spansets");
        assertRefused("{resource.service.name=\"a\"} || {resource.service.name=\"b\"}", "Multiple spansets");
    }

    private static void assertRefused(String query, String reason) {
        TraceQLParseResult result = TraceQLQueryParser.extractParams(query);
        assertTrue(result.hasError(), query + " should be refused");
        assertTrue(result.getErrorInfo().contains(reason), query + " -> " + result.getErrorInfo());
    }

    @Test
    public void testScientificNotationDurations() throws IllegalExpressionException {
        assertDurationRange("{duration>=1e3ms && duration<=1.5e2s}", 1_000_000L, 150_000_000L);
        assertDurationRange("{duration>=1e-3s && duration<=1E+2ms}", 1_000L, 100_000L);
        assertEquals(1_000_000L, TraceQLQueryVisitor.parseDuration("1e3ms"));
        assertEquals(150_000L, TraceQLQueryVisitor.parseDuration("1.5e2ms"));
        assertEquals(1_000L, TraceQLQueryVisitor.parseDuration("1e-3s"));
        assertEquals(100_000_000L, TraceQLQueryVisitor.parseDuration("1E+2s"));
        assertEquals(500L, TraceQLQueryVisitor.parseDuration("500"));
        assertEquals(1L, TraceQLQueryVisitor.parseDuration("1.5us"));
        assertEquals(0L, TraceQLQueryVisitor.parseDuration("1e-1000000s"));
        assertEquals(Long.MAX_VALUE, TraceQLQueryVisitor.parseDuration("9223372036854775807"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("9223372036854775808"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("10d"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("500ns"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("1e400ms"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("1e1000000ms"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("-1s"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("1e"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("1."));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration(".5s"));
        assertThrows(IllegalExpressionException.class, () -> TraceQLQueryVisitor.parseDuration("1foo"));
        assertRefused("{duration>9223372036854775807us}", "matches no span");
    }

    @Test
    public void testAnExpressionNestedTooDeeplyIsAnError() {
        final int depth = 100_000;

        assertTrue(TraceQLQueryParser.extractParams(
            "{" + "(".repeat(depth) + "name = \"a\"" + ")".repeat(depth) + "}").hasError());
    }
}
