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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base;

import com.google.common.base.Strings;
import java.nio.charset.StandardCharsets;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class IndexControllerTest {

    @Test
    public void keepDocIdWithinLimit() {
        assertEquals("table_id", IndexController.INSTANCE.generateDocId("table", "id"));

        final String id = Strings.repeat("a", IndexController.MAX_DOC_ID_BYTES - "table_".length());
        assertEquals("table_" + id, IndexController.INSTANCE.generateDocId("table", id));
    }

    @Test
    public void shortenDocIdOverLimit() {
        final String id = Strings.repeat("a", IndexController.MAX_DOC_ID_BYTES - "table_".length() + 1);
        final String docId = IndexController.INSTANCE.generateDocId("table", id);

        assertWithinLimit(docId);
        assertTrue(docId.startsWith("table_aaa"));
        assertEquals(docId, IndexController.INSTANCE.generateDocId("table", id));
        assertNotEquals(docId, IndexController.INSTANCE.generateDocId("table", id + "b"));
    }

    @Test
    public void shortenDocIdByUtf8Bytes() {
        // 200 chars, but 600 bytes in UTF-8.
        assertWithinLimit(IndexController.INSTANCE.generateDocId("table", Strings.repeat("\u4e2d", 200)));
        // Surrogate pairs must not be split at the prefix boundary.
        final String docId = IndexController.INSTANCE.generateDocId("ta", Strings.repeat("\ud83d\ude00", 200));
        assertWithinLimit(docId);
        assertEquals(docId, new String(docId.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
    }

    @Test
    public void shortenDocIdWithoutTablePrefix() {
        final Model model = mock(Model.class);
        when(model.isTimeSeries()).thenReturn(true);
        when(model.isRecord()).thenReturn(true);
        when(model.isSuperDataset()).thenReturn(true);

        final String id = Strings.repeat("a", IndexController.MAX_DOC_ID_BYTES + 1);
        assertWithinLimit(IndexController.INSTANCE.generateDocId(model, id));
        assertEquals("id", IndexController.INSTANCE.generateDocId(model, "id"));
    }

    private static void assertWithinLimit(String docId) {
        assertTrue(docId.getBytes(StandardCharsets.UTF_8).length <= IndexController.MAX_DOC_ID_BYTES, docId);
    }
}
