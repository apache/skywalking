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

package org.apache.skywalking.oap.server.core.config.group;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping.ABANDONED_ENDPOINT_NAME;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class EndpointNameGroupingTest {
    private static final int MAX_HTTP_URIS_NUMBER_PER_SERVICE = 3;

    private EndpointNameGrouping grouping;

    @BeforeEach
    public void setUp() {
        grouping = new EndpointNameGrouping();
        grouping.prepareForHTTPUrlRecognition(null, 10, 60, MAX_HTTP_URIS_NUMBER_PER_SERVICE);
    }

    @Test
    public void shouldKeepKnownEndpointsWhenLimitIsReached() {
        assertEquals("/login", format("shop", "/login"));
        assertEquals("/product/1", format("shop", "/product/1"));
        assertEquals("/product/2", format("shop", "/product/2"));

        assertEquals(ABANDONED_ENDPOINT_NAME, format("shop", "/product/3"));
        assertEquals("/login", format("shop", "/login"));
        assertEquals("/product/1", format("shop", "/product/1"));
        assertEquals("/product/2", format("shop", "/product/2"));
        assertEquals(ABANDONED_ENDPOINT_NAME, format("shop", "/product/3"));
    }

    @Test
    public void shouldCountRepeatedEndpointOnce() {
        for (int i = 0; i < MAX_HTTP_URIS_NUMBER_PER_SERVICE * 2; i++) {
            assertEquals("/login", format("shop", "/login"));
        }

        assertEquals("/product/1", format("shop", "/product/1"));
        assertEquals("/product/2", format("shop", "/product/2"));
        assertEquals(ABANDONED_ENDPOINT_NAME, format("shop", "/product/3"));
    }

    @Test
    public void shouldLimitEachServiceSeparately() {
        for (int i = 0; i < MAX_HTTP_URIS_NUMBER_PER_SERVICE; i++) {
            format("shop", "/product/" + i);
        }

        assertEquals(ABANDONED_ENDPOINT_NAME, format("shop", "/login"));
        assertEquals("/login", format("account", "/login"));
    }

    private String format(final String serviceName, final String endpointName) {
        return grouping.format(serviceName, endpointName)._1();
    }
}
