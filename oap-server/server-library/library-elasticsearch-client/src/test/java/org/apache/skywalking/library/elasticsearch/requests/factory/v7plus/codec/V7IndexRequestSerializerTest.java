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

package org.apache.skywalking.library.elasticsearch.requests.factory.v7plus.codec;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.apache.skywalking.library.elasticsearch.requests.IndexRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class V7IndexRequestSerializerTest {
    @Test
    void omitsTheIdOfARequestWithoutOne() throws Exception {
        final Map<String, Object> doc = Map.of("f", 1);

        final IndexRequest withoutId = IndexRequest.builder().index("i").doc(doc).build();
        final IndexRequest withId = IndexRequest.builder().index("i").id("a").doc(doc).build();

        assertEquals("{\"index\":{\"_index\":\"i\"}}\n{\"f\":1}", encode(withoutId));
        assertEquals("{\"index\":{\"_index\":\"i\",\"_id\":\"a\"}}\n{\"f\":1}", encode(withId));
    }

    private static String encode(final IndexRequest request) throws Exception {
        return new String(V78Codec.INSTANCE.encode(request), StandardCharsets.UTF_8);
    }
}
