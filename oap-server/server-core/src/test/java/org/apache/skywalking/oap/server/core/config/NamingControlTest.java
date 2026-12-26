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

package org.apache.skywalking.oap.server.core.config;

import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class NamingControlTest {
    /** One character of two UTF-16 units. */
    private static final String EMOJI = "\uD83D\uDE00";

    private final NamingControl namingControl = new NamingControl(5, 6, 7, new EndpointNameGrouping());

    @Test
    public void cutsANameToItsMaxLength() {
        assertEquals("abcde", namingControl.formatServiceName("abcdefgh"));
        assertEquals("abcdef", namingControl.formatInstanceName("abcdefgh"));
        assertEquals("abcdefg", namingControl.formatEndpointName("service", "abcdefgh"));
    }

    @Test
    public void doesNotCutACharacterInHalf() {
        assertEquals("abcd", namingControl.formatServiceName("abcd" + EMOJI));
        assertEquals("abcde", namingControl.formatInstanceName("abcde" + EMOJI));
        assertEquals("abcdef", namingControl.formatEndpointName("service", "abcdef" + EMOJI));
    }

    @Test
    public void keepsANameWithinItsMaxLength() {
        assertEquals("abc" + EMOJI, namingControl.formatServiceName("abc" + EMOJI));
        assertEquals("abcd" + EMOJI, namingControl.formatInstanceName("abcd" + EMOJI));
        assertEquals("abcde" + EMOJI, namingControl.formatEndpointName("service", "abcde" + EMOJI));
    }
}
