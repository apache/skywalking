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

package org.apache.skywalking.oap.server.receiver.runtimerule.apply;

import java.util.Locale;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class MalShapeExtractorTest {

    /**
     * The function name must be the one the meter system registers, whatever the JVM's default locale is.
     */
    @Test
    void functionNameInTurkishLocale() {
        final Locale original = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            final MalShapeExtractor.MalShape shape = MalShapeExtractor.extractShape(
                "http_requests.sum(['service']).service(['service'], Layer.GENERAL).downsampling(SUM_PER_MIN)");
            assertNotNull(shape);
            assertEquals("sumPerMin", shape.getFunctionName());
        } finally {
            Locale.setDefault(original);
        }
    }
}
