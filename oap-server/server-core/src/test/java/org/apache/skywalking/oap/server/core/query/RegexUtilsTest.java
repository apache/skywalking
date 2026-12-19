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

package org.apache.skywalking.oap.server.core.query;

import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegexUtilsTest {

    @Test
    void compilesValidRegex() {
        Pattern pattern = RegexUtils.compile("service-.*\\(prod\\)");
        assertTrue(pattern.matcher("service-a(prod)").matches());
        assertNotNull(RegexUtils.compile("[a-z]+\\d{2}"));
    }

    @Test
    void rejectsInvalidRegex() {
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile("("));
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile("["));
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile(null));
    }

    @Test
    void rejectsOversizedRegex() {
        String regex = IntStream.range(0, RegexUtils.MAX_REGEX_LENGTH + 1)
                                .mapToObj(i -> "a")
                                .collect(Collectors.joining());
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile(regex));
    }

    @Test
    void rejectsNestedQuantifiers() {
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile("(a+)+$"));
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile("(a*)*"));
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile("([a-z0-9/_-]+)+$"));
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile("((a+))+"));
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile("(a+){2,}"));
        assertThrows(IllegalArgumentException.class, () -> RegexUtils.compile("(a{1,5}){2,}"));
    }

    @Test
    void allowsNonNestedQuantifiersAndEscapes() {
        assertNotNull(RegexUtils.compile("(a+)(b*)"));
        assertNotNull(RegexUtils.compile("a\\+"));
        assertNotNull(RegexUtils.compile("[()+*?]"));
        assertNotNull(RegexUtils.compile("(?:abc)+"));
        assertNotNull(RegexUtils.compile("(?i)abc"));
    }

    @Test
    void allowsOptionalGroupsAndNonRepeatingBraces() {
        assertNotNull(RegexUtils.compile("service(-v[0-9]+)?"));
        assertNotNull(RegexUtils.compile("(/[a-z]+)?"));
        assertNotNull(RegexUtils.compile("(foo.*)?"));
        assertNotNull(RegexUtils.compile("(?:a|b)+"));
        assertNotNull(RegexUtils.compile("a+?"));
        assertNotNull(RegexUtils.compile("[a-z]{1,10}"));
        assertNotNull(RegexUtils.compile("[]a]+"));
    }
}
