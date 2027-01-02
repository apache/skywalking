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

package org.apache.skywalking.oap.server.core.analysis.metrics.expression;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LikeMatchTest {
    @Test
    public void testLike() {
        assertTrue(new LikeMatch().match("MaxBlack", "%Black"));
        assertTrue(new LikeMatch().match("MaxBlack", "Max%"));
        assertTrue(new LikeMatch().match("MaxBlack", "%axBl%"));

        assertFalse(new LikeMatch().match("CarolineChanning", "Max%"));
        assertFalse(new LikeMatch().match("CarolineChanning", "%Max"));

        assertTrue(new LikeMatch().match("MaxBlack", "\"%Black\""));
        assertFalse(new LikeMatch().match("CarolineChanning", "\"Max%\""));
    }

    @Test
    public void testEdgeCases() {
        // Single % should return false (matches everything, meaningless)
        assertFalse(new LikeMatch().match("anything", "%"));
        
        // Single quote should return false
        assertFalse(new LikeMatch().match("anything", "\""));
        
        // Double %% should return false (empty string pattern)
        assertFalse(new LikeMatch().match("", "%%"));
        assertFalse(new LikeMatch().match("text", "%%"));
        
        // Empty string after quote removal
        assertFalse(new LikeMatch().match("text", "\"\""));
    }
}
