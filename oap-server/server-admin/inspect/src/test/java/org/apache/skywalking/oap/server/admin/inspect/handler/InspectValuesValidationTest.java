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

package org.apache.skywalking.oap.server.admin.inspect.handler;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpStatus;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class InspectValuesValidationTest {
    private static final String ENTITY =
        "\"entity\":{\"scope\":\"Service\",\"serviceName\":\"svc\",\"normal\":true}";
    private static final String FOREIGN =
        "\"foreignMetrics\":[{\"name\":\"unknown_metric\",\"valueColumn\":\"value\",\"valueType\":\"DOUBLE\"}]";
    private static final String RANGE_LIMIT_MESSAGE =
        "Duration data error, the range between the start time and the end time can't exceed 500 minutes";

    @Test
    void missingStartEndAndNullForeignMetricAreBadRequests() throws Exception {
        final InspectRestHandler handler = new InspectRestHandler(mock(ModuleManager.class));
        assertBadRequest(handler, "null", "request body is required");
        assertBadRequest(handler, "{\"expression\":\"unknown_metric\"," + ENTITY
            + ",\"step\":\"MINUTE\"," + FOREIGN + "}", "start and end are required");
        assertBadRequest(handler, "{\"expression\":\"unknown_metric\"," + ENTITY
            + ",\"start\":\"bad\",\"end\":\"bad\",\"step\":\"MINUTE\"," + FOREIGN + "}",
            "start / end must follow the step's date format");
        assertBadRequest(handler, "{\"expression\":\"unknown_metric\"," + ENTITY
            + ",\"start\":\"2024-01-01 0000\",\"end\":\"2024-01-01 0001\",\"step\":\"MINUTE\","
            + "\"foreignMetrics\":[null]}", "each foreignMetrics entry needs a name");
    }

    @Test
    void rangeLongerThanStepLimitIsBadRequest() throws Exception {
        final InspectRestHandler handler = new InspectRestHandler(mock(ModuleManager.class));
        assertBadRequest(handler, "{\"expression\":\"unknown_metric\"," + ENTITY
            + ",\"start\":\"2026-12-30 2000\",\"end\":\"2026-12-31 0800\",\"step\":\"MINUTE\","
            + FOREIGN + "}", RANGE_LIMIT_MESSAGE);
    }

    @Test
    void startAfterEndIsBadRequest() throws Exception {
        final InspectRestHandler handler = new InspectRestHandler(mock(ModuleManager.class));
        assertBadRequest(handler, "{\"expression\":\"unknown_metric\"," + ENTITY
            + ",\"start\":\"2026-12-31 0800\",\"end\":\"2026-12-30 2000\",\"step\":\"MINUTE\","
            + FOREIGN + "}", RANGE_LIMIT_MESSAGE);
    }

    private static void assertBadRequest(final InspectRestHandler handler,
                                         final String body,
                                         final String message) {
        final AggregatedHttpResponse response = handler.listValues(HttpData.ofUtf8(body)).aggregate().join();
        assertEquals(HttpStatus.BAD_REQUEST, response.status(), response.contentUtf8());
        assertTrue(response.contentUtf8().contains(message), response.contentUtf8());
    }
}
