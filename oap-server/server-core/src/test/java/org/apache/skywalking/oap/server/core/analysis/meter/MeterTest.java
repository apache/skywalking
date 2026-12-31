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

package org.apache.skywalking.oap.server.core.analysis.meter;

import com.google.common.reflect.ClassPath;
import java.util.ArrayList;
import java.util.List;
import org.apache.skywalking.oap.server.core.analysis.meter.function.MeterFunction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class MeterTest {
    /**
     * A function with a remoteHashCode() of its own would send its metrics to another OAP node than the other metrics
     * of the same entity.
     */
    @Test
    public void everyMeterFunctionUsesTheRemoteHashCodeOfMeter() throws Exception {
        final List<Class<?>> functions = new ArrayList<>();
        for (final ClassPath.ClassInfo info : ClassPath.from(Meter.class.getClassLoader())
                                                       .getTopLevelClassesRecursive(Meter.class.getPackageName())) {
            final Class<?> type = info.load();
            if (type.isAnnotationPresent(MeterFunction.class)) {
                functions.add(type);
            }
        }
        assertFalse(functions.isEmpty());
        for (final Class<?> function : functions) {
            assertEquals(Meter.class, function.getMethod("remoteHashCode").getDeclaringClass(), function.getName());
        }
    }
}
