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
 */

package org.apache.skywalking.library.elasticsearch.response;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.skywalking.library.elasticsearch.requests.factory.Codec;
import org.apache.skywalking.library.elasticsearch.requests.factory.v7plus.codec.V78Codec;
import org.apache.skywalking.library.elasticsearch.response.search.SearchResponse;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PartialFailureResponseTest {
    private static final Codec CODEC = V78Codec.INSTANCE;

    @Test
    public void readsTheErrorTimeoutAndShardFields() throws Exception {
        final String mget = "{\"docs\":["
            + "{\"_id\":\"a\",\"found\":true,\"_source\":{\"v\":1}},"
            + "{\"_id\":\"b\",\"found\":false},"
            + "{\"_id\":\"c\",\"error\":{\"type\":\"illegal_argument_exception\",\"reason\":\"r\"}}"
            + "]}";
        final Documents documents = CODEC.decode(
            new ByteArrayInputStream(mget.getBytes(StandardCharsets.UTF_8)), Documents.class);

        final List<Document> docs = documents.getDocs();
        assertEquals(3, docs.size());
        assertEquals("a", docs.get(0).getId());
        assertTrue(docs.get(0).isFound());
        assertEquals(1, docs.get(0).getSource().get("v"));
        assertNull(docs.get(0).getError());
        assertEquals("b", docs.get(1).getId());
        assertFalse(docs.get(1).isFound());
        assertNull(docs.get(1).getError());
        assertEquals("c", docs.get(2).getId());
        assertFalse(docs.get(2).isFound());
        assertEquals("illegal_argument_exception", docs.get(2).getError().get("type"));
        assertEquals("r", docs.get(2).getError().get("reason"));
        final List<String> foundIds = new ArrayList<>();
        documents.forEach(doc -> foundIds.add(doc.getId()));
        assertEquals(List.of("a"), foundIds);

        final String search = "{\"took\":3,\"timed_out\":true,"
            + "\"_shards\":{\"total\":5,\"successful\":4,\"skipped\":0,\"failed\":1},"
            + "\"hits\":{\"hits\":[]}}";
        final SearchResponse response = CODEC.decode(
            new ByteArrayInputStream(search.getBytes(StandardCharsets.UTF_8)), SearchResponse.class);

        assertTrue(response.isTimedOut());
        assertEquals(1, response.getShards().getFailed());
    }
}
