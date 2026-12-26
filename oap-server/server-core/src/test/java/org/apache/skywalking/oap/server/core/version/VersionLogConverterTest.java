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

package org.apache.skywalking.oap.server.core.version;

import java.util.List;
import org.apache.logging.log4j.core.pattern.PatternConverter;
import org.apache.logging.log4j.core.pattern.PatternFormatter;
import org.apache.logging.log4j.core.pattern.PatternParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

public class VersionLogConverterTest {
    /**
     * Log4j finds the converter only through Log4j2Plugins.dat, which log4j-core's annotation processor writes when
     * this module is compiled. Without that file the build still passes, and the error logs print `%swversion` as is.
     */
    @Test
    public void shouldBeFoundByItsPatternKey() {
        final List<PatternFormatter> formatters = new PatternParser(PatternConverter.CATEGORY).parse("%swversion");

        assertEquals(1, formatters.size());
        assertInstanceOf(VersionLogConverter.class, formatters.get(0).getConverter());
    }
}
