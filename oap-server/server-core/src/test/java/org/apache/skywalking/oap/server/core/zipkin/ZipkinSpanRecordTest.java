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

package org.apache.skywalking.oap.server.core.zipkin;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

public class ZipkinSpanRecordTest {
    @Test
    public void spansSharingASpanIdHaveTheirOwnStorageIds() {
        final String client = storageId("CLIENT", "frontend", "10.0.0.1", null);
        final String server = storageId("SERVER", "backend", "10.0.0.2", null);

        assertNotEquals(client, server);
        assertNotEquals(server, storageId("SERVER", "backend-canary", "10.0.0.2", null));
        assertNotEquals(server, storageId("SERVER", "backend", "10.0.0.3", null));
        assertNotEquals(storageId("SERVER", "backend", null, "2001:db8::1"),
                        storageId("SERVER", "backend", null, "2001:db8::2"));
    }

    @Test
    public void aSpanReportedTwiceHasOneStorageId() {
        assertEquals(storageId("SERVER", "backend", "10.0.0.2", null),
                     storageId("SERVER", "backend", "10.0.0.2", null));
    }

    @Test
    public void aSpanWithoutKindAndEndpointHasAStorageId() {
        assertEquals("trace_span___", storageId(null, null, null, null));
    }

    private static String storageId(final String kind, final String service, final String ipv4, final String ipv6) {
        final ZipkinSpanRecord span = new ZipkinSpanRecord();
        span.setTraceId("trace");
        span.setSpanId("span");
        span.setKind(kind);
        span.setLocalEndpointServiceName(service);
        span.setLocalEndpointIPV4(ipv4);
        span.setLocalEndpointIPV6(ipv6);
        return span.id().build();
    }
}
