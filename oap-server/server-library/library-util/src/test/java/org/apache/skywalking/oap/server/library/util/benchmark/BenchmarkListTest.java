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

package org.apache.skywalking.oap.server.library.util.benchmark;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.runner.BenchmarkList;

import static org.junit.jupiter.api.Assertions.assertNotNull;

public class BenchmarkListTest {
    /**
     * JMH finds the benchmarks of this module only through META-INF/BenchmarkList, which its annotation processor
     * writes when the tests are compiled. Without that file the build still passes, and no benchmark starts.
     */
    @Test
    public void shouldBeGenerated() {
        assertNotNull(getClass().getResource(BenchmarkList.BENCHMARK_LIST));
    }
}
