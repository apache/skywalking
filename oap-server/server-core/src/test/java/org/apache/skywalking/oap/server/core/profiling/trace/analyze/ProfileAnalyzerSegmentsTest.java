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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.apm.network.language.profile.v3.ThreadStack;
import org.apache.skywalking.oap.server.core.profiling.trace.ProfileLanguageType;
import org.apache.skywalking.oap.server.core.profiling.trace.ProfileThreadSnapshotRecord;
import org.apache.skywalking.oap.server.core.query.input.SegmentProfileAnalyzeQuery;
import org.apache.skywalking.oap.server.core.query.type.ProfileAnalyzation;
import org.apache.skywalking.oap.server.core.query.type.ProfileAnalyzeTimeRange;
import org.apache.skywalking.oap.server.core.query.type.ProfileStackElement;
import org.apache.skywalking.oap.server.core.storage.profiling.trace.IProfileThreadSnapshotQueryDAO;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An agent counts the snapshots of every segment from zero, so the sequences of two segments are the same.
 */
class ProfileAnalyzerSegmentsTest {
    private final List<ProfileThreadSnapshotRecord> snapshots = new ArrayList<>();

    @Test
    void keepsTheSnapshotsOfEverySegment() throws Exception {
        addJavaSnapshots("request", 1_000, "Controller.handle-Dao.query", 3);
        addJavaSnapshots("async", 1_005, "Worker.run-Client.send", 3);

        final ProfileAnalyzation analyzation = analyze(query("request", 0, 9_999), query("async", 0, 9_999));

        assertEquals(
            Arrays.asList("Controller.handle count=3 duration=20", "Dao.query count=3 duration=20"),
            describeTreeOf("Controller.handle", analyzation)
        );
        assertEquals(
            Arrays.asList("Worker.run count=3 duration=20", "Client.send count=3 duration=20"),
            describeTreeOf("Worker.run", analyzation)
        );
        assertEquals(2, analyzation.getTrees().size());
    }

    @Test
    void addsUpTheSegmentsWithTheSameStack() throws Exception {
        addJavaSnapshots("first", 1_000, "Controller.handle-Dao.query", 3);
        addJavaSnapshots("second", 5_000, "Controller.handle-Dao.query", 5);

        final ProfileAnalyzation analyzation = analyze(query("first", 0, 9_999), query("second", 0, 9_999));

        assertEquals(1, analyzation.getTrees().size());
        // 20 ms in the first segment and 40 ms in the second one, without the time between them.
        assertEquals(
            Arrays.asList("Controller.handle count=8 duration=60", "Dao.query count=8 duration=60"),
            describeTreeOf("Controller.handle", analyzation)
        );
    }

    /**
     * The time range of the second segment leaves out its first two snapshots, so its sequences go on where the first
     * segment ends.
     */
    @Test
    void doesNotCountTheTimeBetweenTwoSegments() throws Exception {
        addJavaSnapshots("first", 1_000, "Controller.handle", 2);
        addJavaSnapshots("second", 5_000, "Controller.handle", 4);

        final ProfileAnalyzation analyzation = analyze(query("first", 0, 9_999), query("second", 5_020, 9_999));

        assertEquals(
            Arrays.asList("Controller.handle count=4 duration=20"),
            describeTreeOf("Controller.handle", analyzation)
        );
    }

    @Test
    void countsASnapshotInTwoTimeRangesOnce() throws Exception {
        addJavaSnapshots("first", 1_000, "Controller.handle", 4);
        addJavaSnapshots("second", 5_000, "Controller.handle", 2);

        final ProfileAnalyzation analyzation = analyze(
            query("first", 1_000, 1_020), query("first", 1_010, 1_030), query("second", 0, 9_999));

        assertEquals(
            Arrays.asList("Controller.handle count=6 duration=40"),
            describeTreeOf("Controller.handle", analyzation)
        );
    }

    /**
     * The UI asks for several time ranges of one segment to leave out the child spans of a span.
     */
    @Test
    void analyzesAGoSegmentOnceForSeveralTimeRanges() throws Exception {
        addGoProfile("go-segment", 1_000, "main", 5);

        final ProfileAnalyzation analyzation = analyze(
            query("go-segment", 1_000, 1_020), query("go-segment", 1_040, 1_060));

        assertNull(analyzation.getTip());
        assertEquals(1, analyzation.getTrees().size());
        assertEquals(Arrays.asList("main:10 count=5 duration=50"), describeTreeOf("main:10", analyzation));
    }

    private ProfileAnalyzation analyze(final SegmentProfileAnalyzeQuery... queries) throws Exception {
        final ProfileAnalyzer analyzer = new ProfileAnalyzer(null, 2, 100);
        analyzer.profileThreadSnapshotQueryDAO = new SnapshotDAO();
        return analyzer.analyze(Arrays.asList(queries));
    }

    private static SegmentProfileAnalyzeQuery query(final String segmentId, final long start, final long end) {
        final ProfileAnalyzeTimeRange range = new ProfileAnalyzeTimeRange();
        range.setStart(start);
        range.setEnd(end);
        return SegmentProfileAnalyzeQuery.builder().segmentId(segmentId).timeRange(range).build();
    }

    private static List<String> describeTreeOf(final String root, final ProfileAnalyzation analyzation) {
        return analyzation.getTrees()
                          .stream()
                          .map(tree -> tree.getElements())
                          .filter(elements -> root.equals(elements.get(0).getCodeSignature()))
                          .flatMap(List::stream)
                          .map(ProfileAnalyzerSegmentsTest::describe)
                          .collect(Collectors.toList());
    }

    private static String describe(final ProfileStackElement element) {
        return element.getCodeSignature() + " count=" + element.getCount() + " duration=" + element.getDuration();
    }

    /**
     * Adds a snapshot every 10 ms.
     */
    private void addJavaSnapshots(final String segmentId, final long startTime, final String stack, final int count) {
        final byte[] stackBinary =
            ThreadStack.newBuilder().addAllCodeSignatures(Arrays.asList(stack.split("-"))).build().toByteArray();
        for (int sequence = 0; sequence < count; sequence++) {
            addSnapshot(segmentId, startTime + sequence * 10L, sequence, stackBinary, ProfileLanguageType.JAVA);
        }
    }

    private void addGoProfile(final String segmentId, final long time, final String function, final int samples) {
        final ProfileProto.Profile profile =
            ProfileProto.Profile.newBuilder()
                                .setPeriod(10_000_000L)
                                .addStringTable("")
                                .addStringTable(function)
                                .addStringTable("segment_id")
                                .addStringTable(segmentId)
                                .addFunction(ProfileProto.Function.newBuilder().setId(1).setName(1))
                                .addLocation(ProfileProto.Location.newBuilder().setId(1).addLine(
                                    ProfileProto.Line.newBuilder().setFunctionId(1).setLine(10)))
                                .addSample(ProfileProto.Sample.newBuilder().addValue(samples).addLocationId(1).addLabel(
                                    ProfileProto.Label.newBuilder().setKey(2).setStr(3)))
                                .build();
        addSnapshot(segmentId, time, 0, profile.toByteArray(), ProfileLanguageType.GO);
    }

    private void addSnapshot(final String segmentId, final long time, final int sequence, final byte[] stackBinary,
                             final ProfileLanguageType language) {
        final ProfileThreadSnapshotRecord snapshot = new ProfileThreadSnapshotRecord();
        snapshot.setSegmentId(segmentId);
        snapshot.setDumpTime(time);
        snapshot.setSequence(sequence);
        snapshot.setStackBinary(stackBinary);
        snapshot.setLanguage(language);
        snapshots.add(snapshot);
    }

    private class SnapshotDAO implements IProfileThreadSnapshotQueryDAO {
        @Override
        public List<ProfileThreadSnapshotRecord> queryRecords(final String taskId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int queryMinSequence(final String segmentId, final long start, final long end) {
            return snapshots.stream()
                            .filter(it -> isInRange(it, segmentId, start, end))
                            .mapToInt(ProfileThreadSnapshotRecord::getSequence)
                            .min()
                            .orElse(-1);
        }

        @Override
        public int queryMaxSequence(final String segmentId, final long start, final long end) {
            return snapshots.stream()
                            .filter(it -> isInRange(it, segmentId, start, end))
                            .mapToInt(ProfileThreadSnapshotRecord::getSequence)
                            .max()
                            .orElse(-1);
        }

        @Override
        public List<ProfileThreadSnapshotRecord> queryRecords(final String segmentId, final int minSequence,
                                                              final int maxSequence) {
            return snapshots.stream()
                            .filter(it -> it.getSegmentId().equals(segmentId))
                            .filter(it -> it.getSequence() >= minSequence && it.getSequence() < maxSequence)
                            .collect(Collectors.toList());
        }

        private boolean isInRange(final ProfileThreadSnapshotRecord snapshot, final String segmentId,
                                  final long start, final long end) {
            return snapshot.getSegmentId().equals(segmentId)
                && snapshot.getDumpTime() >= start
                && snapshot.getDumpTime() <= end;
        }
    }
}
