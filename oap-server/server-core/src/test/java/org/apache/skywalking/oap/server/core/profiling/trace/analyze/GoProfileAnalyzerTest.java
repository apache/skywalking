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

package org.apache.skywalking.oap.server.core.profiling.trace.analyze;

import com.google.perftools.profiles.ProfileProto;
import java.util.List;
import org.apache.skywalking.oap.server.core.query.type.ProfileAnalyzation;
import org.apache.skywalking.oap.server.core.query.type.ProfileStackElement;
import org.apache.skywalking.oap.server.library.pprof.parser.PprofParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class GoProfileAnalyzerTest {

    @Test
    public void analyzeHandlesNonContiguousAndOutOfRangeIds() {
        ProfileProto.Profile profile = ProfileProto.Profile.newBuilder()
            .setPeriod(10_000_000L)
            .addStringTable("")
            .addStringTable("main")
            .addStringTable("worker")
            .addStringTable("segment_id")
            .addStringTable("seg-1")
            .addStringTable("seg-2")
            .addFunction(ProfileProto.Function.newBuilder().setId(100).setName(1))
            .addFunction(ProfileProto.Function.newBuilder().setId(200).setName(2))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(100)
                                              .addLine(ProfileProto.Line.newBuilder()
                                                                       .setFunctionId(100)
                                                                       .setLine(10)))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(200)
                                              .addLine(ProfileProto.Line.newBuilder()
                                                                       .setFunctionId(200)
                                                                       .setLine(20)))
            .addSample(ProfileProto.Sample.newBuilder()
                                          .addValue(2)
                                          .addLocationId(100)
                                          .addLocationId(200)
                                          .addLocationId(999)
                                          .addLabel(ProfileProto.Label.newBuilder().setKey(3).setStr(4)))
            .addSample(ProfileProto.Sample.newBuilder()
                                          .addValue(3)
                                          .addLocationId(100)
                                          .addLocationId(200)
                                          .addLabel(ProfileProto.Label.newBuilder().setKey(3).setStr(4)))
            .addSample(ProfileProto.Sample.newBuilder()
                                          .addValue(5)
                                          .addLocationId(100)
                                          .addLabel(ProfileProto.Label.newBuilder().setKey(3).setStr(5)))
            .build();

        GoProfileAnalyzer analyzer = new GoProfileAnalyzer();
        ProfileAnalyzation analyzation = analyzer.analyze("seg-1", profile);

        assertEquals(1, analyzation.getTrees().size());
        List<ProfileStackElement> elements = analyzation.getTrees().get(0).getElements();
        assertEquals(3, elements.size());

        assertEquals("main:10", elements.get(0).getCodeSignature());
        assertEquals(-1, elements.get(0).getParentId());
        assertEquals(50, elements.get(0).getDuration());
        assertEquals(0, elements.get(0).getDurationChildExcluded());
        assertEquals(5, elements.get(0).getCount());

        assertEquals("worker:20", elements.get(1).getCodeSignature());
        assertEquals(0, elements.get(1).getParentId());
        assertEquals(50, elements.get(1).getDuration());
        assertEquals(30, elements.get(1).getDurationChildExcluded());
        assertEquals(5, elements.get(1).getCount());

        assertEquals(PprofParser.UNKNOWN_SIGNATURE, elements.get(2).getCodeSignature());
        assertEquals(1, elements.get(2).getParentId());
        assertEquals(20, elements.get(2).getDuration());
        assertEquals(20, elements.get(2).getDurationChildExcluded());
        assertEquals(2, elements.get(2).getCount());
    }
}
