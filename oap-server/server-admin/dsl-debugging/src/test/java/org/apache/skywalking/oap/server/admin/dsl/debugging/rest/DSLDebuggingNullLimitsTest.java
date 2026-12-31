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

package org.apache.skywalking.oap.server.admin.dsl.debugging.rest;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import org.apache.skywalking.oap.server.admin.dsl.debugging.module.DSLDebuggingModuleConfig;
import org.apache.skywalking.oap.server.admin.dsl.debugging.session.DebugSessionRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DSLDebuggingNullLimitsTest {
    @Test
    void jsonNullAndMalformedLimitsAreInvalidLimitsBadRequest() throws Exception {
        final DSLDebuggingRestHandler handler = new DSLDebuggingRestHandler(
            new DSLDebuggingModuleConfig(), new DebugSessionRegistry(), null, "self");
        for (final String body : new String[] {
            "{\"recordCap\":null}",
            "{\"retentionMillis\":null}",
            "{\"granularity\":null}",
            "{\"recordCap\":{}}",
            "{\"recordCap\":[]}",
            "{\"recordCap\":\"abc\"}",
            "{\"recordCap\":1.5}",
            "{\"retentionMillis\":{}}",
            "{\"retentionMillis\":\"abc\"}",
            "{\"granularity\":123}",
            "{\"granularity\":{}}",
            "{\"granularity\":[]}",
            "{\"recordCap\":0}",
            "{"
        }) {
            final HttpResponse response = handler.createSession(
                "lal", "x", "y", "c", "", HttpData.ofUtf8(body));
            final AggregatedHttpResponse aggregated = response.aggregate().join();
            assertEquals(HttpStatus.BAD_REQUEST, aggregated.status(), body);
            assertTrue(aggregated.contentUtf8().contains("invalid_limits"), aggregated.contentUtf8());
        }
    }
}
