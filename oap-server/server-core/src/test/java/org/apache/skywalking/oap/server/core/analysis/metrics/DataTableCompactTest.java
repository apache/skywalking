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
 */

package org.apache.skywalking.oap.server.core.analysis.metrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DataTableCompactTest {

    @Test
    public void storesEntriesInKeyOrderWhateverTheInsertionOrder() {
        final DataTable table = new DataTable();
        table.put("{p=99}", 9L);
        table.put("100", 3L);
        table.put("2", 4L);
        table.put("{p=50}", 5L);
        table.put("10", 1L);

        assertEquals("10,1|100,3|2,4|{p=50},5|{p=99},9", table.toStorageData());
        assertEquals(List.of("10", "100", "2", "{p=50}", "{p=99}"), new ArrayList<>(table.keys()));
    }

    @Test
    public void readsAStringWrittenInAnyOrder() {
        // Rows stored by an older OAP keep HashMap order; they read back the same.
        final DataTable table = new DataTable("{p=99},9|2,4|100,3|10,1");

        assertEquals(4, table.size());
        assertEquals(9L, table.get("{p=99}"));
        assertEquals(4L, table.get("2"));
        assertEquals(3L, table.get("100"));
        assertEquals(1L, table.get("10"));
        assertEquals("10,1|100,3|2,4|{p=99},9", table.toStorageData());
    }

    @Test
    public void putReplacesTheValueOfAKeyItAlreadyHolds() {
        final DataTable table = new DataTable();
        table.put("a", 1L);
        table.put("a", 7L);

        assertEquals(1, table.size());
        assertEquals(7L, table.get("a"));
        assertNull(table.get("b"));
    }

    @Test
    public void refusesANullValueOrKey() {
        final DataTable table = new DataTable("a,1");
        assertThrows(NullPointerException.class, () -> table.put("b", null));
        assertThrows(NullPointerException.class, () -> table.put("a", null));
        assertThrows(NullPointerException.class, () -> table.valueAccumulation("a", null));
        assertThrows(NullPointerException.class, () -> new DataTable().put((String) null, 1L));
        assertThrows(NullPointerException.class, () -> new DataTable().valueAccumulation(null, 1L));
        assertEquals("a,1", table.toStorageData());
    }

    @Test
    public void tablesWithTheSameEntriesAreEqualWhateverTheInsertionOrder() {
        final DataTable first = new DataTable();
        first.put("b", 2L);
        first.put("a", 1L);
        final DataTable second = new DataTable(8);
        second.put("a", 1L);
        second.put("b", 2L);

        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());

        second.put("b", 3L);
        assertNotEquals(first, second);
        second.put("b", 2L);
        second.put("c", 0L);
        assertNotEquals(first, second);

        final DataTable sameSizeOtherKeys = new DataTable("a,1|c,2");
        assertFalse(first.keysEqual(sameSizeOtherKeys));
        assertNotEquals(first, sameSizeOtherKeys);
    }

    @Test
    public void keysIsAReadOnlySortedViewThatAnswersContains() {
        final DataTable table = new DataTable("b,2|a,1|c,3");
        final Set<String> keys = table.keys();

        assertEquals(3, keys.size());
        assertTrue(keys.contains("b"));
        assertFalse(keys.contains("d"));
        assertTrue(table.hasKey("c"));
        assertFalse(table.hasKey("d"));
        assertEquals(List.of("a", "b", "c"), new ArrayList<>(keys));
        assertThrows(UnsupportedOperationException.class, () -> keys.remove("a"));
        assertThrows(UnsupportedOperationException.class, () -> keys.iterator().remove());
    }

    @Test
    public void valueAccumulationAddsToAKeyAndLeavesOutNewKeysOnceFull() {
        final DataTable table = new DataTable();
        table.valueAccumulation("a", 1L, 2);
        table.valueAccumulation("b", 2L, 2);
        table.valueAccumulation("c", 3L, 2);
        table.valueAccumulation("a", 10L, 2);

        assertEquals("a,11|b,2", table.toStorageData());
    }

    @Test
    public void appendAddsAndLeavesOutNewKeysOnceFull() {
        final DataTable table = new DataTable("a,1|b,2");
        table.append(new DataTable("b,5|c,7|d,9"), 3);

        assertEquals("a,1|b,7|c,7", table.toStorageData());

        table.append(new DataTable("d,1|e,1"));
        assertEquals("a,1|b,7|c,7|d,1|e,1", table.toStorageData());
    }

    @Test
    public void setMaxAndMinKeepTheLargerAndSmallerValue() {
        final DataTable max = new DataTable("a,5|b,5");
        max.setMaxValue(new DataTable("a,3|b,8|c,1|d,2"), 3);
        assertEquals("a,5|b,8|c,1", max.toStorageData());

        final DataTable min = new DataTable("a,5|b,5");
        min.setMinValue(new DataTable("a,3|b,8|c,1|d,2"), 3);
        assertEquals("a,3|b,5|c,1", min.toStorageData());
    }

    @Test
    public void sortedValuesFollowTheComparatorNotTheStorageOrder() {
        final DataTable table = new DataTable("10,1|2,2|1,3");

        assertEquals(List.of("1", "2", "10"), table.sortedKeys(Comparator.comparingInt(Integer::parseInt)));
        assertEquals(List.of(3L, 2L, 1L), table.sortedValues(Comparator.comparingInt(Integer::parseInt)));
    }

    @Test
    public void anEmptyTableHasNoDataAndWritesAnEmptyString() {
        final DataTable table = new DataTable("");

        assertFalse(table.hasData());
        assertEquals(0, table.size());
        assertEquals("", table.toStorageData());
        assertEquals(0L, table.sumOfValues());
    }

    @Test
    public void aLargeTableBuiltInRandomOrderMatchesAMap() {
        final List<String> keys = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            keys.add("{service=s" + i + "}");
        }
        Collections.shuffle(keys, new Random(42));

        final DataTable table = new DataTable();
        final Map<String, Long> expected = new HashMap<>();
        long sum = 0;
        for (int i = 0; i < keys.size(); i++) {
            table.valueAccumulation(keys.get(i), (long) i);
            table.valueAccumulation(keys.get(i), 1L);
            expected.put(keys.get(i), i + 1L);
            sum += i + 1L;
        }

        assertEquals(expected.size(), table.size());
        expected.forEach((key, value) -> assertEquals(value, table.get(key)));
        assertEquals(sum, table.sumOfValues());
        final List<String> sorted = new ArrayList<>(expected.keySet());
        Collections.sort(sorted);
        assertEquals(sorted, new ArrayList<>(table.keys()));
        assertEquals(table, new DataTable(table.toStorageData()));
    }

    @Test
    public void readingSkipsMalformedEntriesSplitsOnTheLastCommaAndKeepsTheLastOfADuplicate() {
        final DataTable table = new DataTable("b,1|a|,5|c,|x,y,7|b,9");

        assertEquals("b,9|x,y,7", table.toStorageData());
    }

    @Test
    public void readingIntoATableThatHoldsEntriesReplacesTheirValues() {
        final DataTable table = new DataTable("a,1|c,3");
        table.toObject("c,30|b,20");

        assertEquals("a,1|b,20|c,30", table.toStorageData());
    }

    @Test
    public void putAllSortsOnceAndKeepsTheLastValueOfAKeyGivenTwice() {
        final DataTable table = new DataTable("b,2");
        table.putAll(new String[] {"c", "a", "b", "a"}, new long[] {3, 1, 20, 10});

        assertEquals("a,10|b,20|c,3", table.toStorageData());
        assertThrows(NullPointerException.class, () -> table.putAll(new String[] {"d", null}, new long[] {1, 2}));
        final DataTable empty = new DataTable();
        assertThrows(NullPointerException.class, () -> empty.putAll(new String[] {null}, new long[] {1}));
        assertFalse(empty.hasData());
        assertThrows(IllegalArgumentException.class, () -> table.putAll(new String[] {"d"}, new long[] {1, 2}));
        assertEquals("a,10|b,20|c,3", table.toStorageData());
    }

    @Test
    public void anIteratorWalksTheKeysTheTableHeldWhenItWasCreated() {
        final DataTable table = new DataTable("a,1|c,3");
        final Iterator<String> keys = table.keys().iterator();
        final Long before = table.get("c");

        table.put("b", 2L);
        table.put("d", 4L);

        final List<String> walked = new ArrayList<>();
        keys.forEachRemaining(walked::add);
        assertEquals(List.of("a", "c"), walked);
        assertEquals(3L, before);
        assertEquals(List.of("a", "b", "c", "d"), new ArrayList<>(table.keys()));
    }

    @Test
    public void copyFromAddsIntoATableThatHoldsEntriesAndAppendingItselfDoublesIt() {
        final DataTable table = new DataTable("a,1|b,2");
        table.copyFrom(new DataTable("b,3|c,4"));
        assertEquals("a,1|b,5|c,4", table.toStorageData());

        table.append(table);
        assertEquals("a,2|b,10|c,8", table.toStorageData());
    }

    @Test
    public void aMergeAddsNewKeysInKeyOrderUntilTheLimit() {
        final DataTable table = new DataTable("b,1|d,1");
        table.append(new DataTable("e,1|a,1|c,1|d,1"), 3);

        assertEquals("a,1|b,1|d,2", table.toStorageData());
    }

    @Test
    public void theCapacityHintNeverChangesWhatTheTableHolds() {
        for (final int hint : new int[] {-1, 0, 1, 8, 9, 30}) {
            final DataTable table = new DataTable(hint);
            table.put("b", 2L);
            table.put("a", 1L);
            table.put("c", 3L);
            assertEquals("a,1|b,2|c,3", table.toStorageData(), "hint " + hint);
        }
    }

    @Test
    public void toStringToJsonAndTheLabelIndexListEveryEntry() {
        final DataTable table = new DataTable("{status=500,method=GET},2|{status=200,method=GET},1|p99,7");

        assertEquals("DataTable(data={p99=7, {status=200,method=GET}=1, {status=500,method=GET}=2})", table.toString());
        assertEquals("{\"p99\":7,\"{status=200,method=GET}\":1,\"{status=500,method=GET}\":2}", table.toJson());
        final Map<String, Set<String>> index = table.buildLabelIndex();
        assertEquals(Set.of("{status=200,method=GET}", "{status=500,method=GET}"), index.get("method=GET"));
        assertEquals(Set.of("{status=500,method=GET}"), index.get("status=500"));
        assertEquals(Set.of("p99"), index.get(DataLabel.GENERAL_LABEL_NAME + "=p99"));
    }

    @Test
    public void largeTablesReadAndMergeInAnyOrderLikeAMap() {
        final List<String> keys = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            keys.add("{pod=p" + i + "}");
        }
        Collections.shuffle(keys, new Random(7));
        final StringBuilder unsorted = new StringBuilder();
        final Map<String, Long> expected = new HashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                unsorted.append('|');
            }
            unsorted.append(keys.get(i)).append(',').append(i);
            expected.put(keys.get(i), (long) i);
        }

        final DataTable table = new DataTable(unsorted.toString());
        assertEquals(expected.size(), table.size());
        expected.forEach((key, value) -> assertEquals(value, table.get(key)));

        final DataTable other = new DataTable();
        other.putAll(keys.subList(0, 10_000).toArray(new String[0]), new long[10_000]);
        other.put("{pod=new}", 5L);
        table.append(other);
        assertEquals(expected.size() + 1, table.size());
        assertEquals(5L, table.get("{pod=new}"));
        expected.forEach((key, value) -> assertEquals(value, table.get(key)));
    }

    @Test
    public void anInsertWithRoomToSpareLeavesAHeldSnapshotAsItWas() {
        final DataTable table = new DataTable(8);
        table.put("a", 1L);
        table.put("c", 3L);
        final Set<String> keys = table.keys();
        final Iterator<String> walk = keys.iterator();

        table.put("b", 2L);

        final List<String> walked = new ArrayList<>();
        walk.forEachRemaining(walked::add);
        assertEquals(List.of("a", "c"), walked);
        assertEquals(List.of("a", "c"), new ArrayList<>(keys));
        assertEquals(2, keys.size());
        assertFalse(keys.contains("b"));
        assertEquals("a,1|b,2|c,3", table.toStorageData());
    }

    @Test
    public void aKeyGivenTwiceInARowKeepsItsLastValue() {
        assertEquals("a,2", new DataTable("a,1|a,2").toStorageData());
        assertEquals("a,2|b,3", new DataTable("a,1|a,2|b,3").toStorageData());

        final DataTable table = new DataTable();
        table.putAll(new String[] {"a", "a", "b"}, new long[] {1, 2, 3});
        assertEquals("a,2|b,3", table.toStorageData());
    }

    @Test
    public void mergingOneKeyIntoALargeTableUpdatesOrAddsJustThatKey() {
        final String[] keys = new String[5_000];
        final long[] values = new long[keys.length];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = String.format("{route=r%05d}", i * 2);
            values[i] = i;
        }
        final DataTable table = new DataTable();
        table.putAll(keys, values);

        final DataTable existing = new DataTable();
        existing.put("{route=r04000}", 10L);
        table.append(existing);
        table.setMaxValue(existing);
        assertEquals(2_000L + 10L, table.get("{route=r04000}"));

        final DataTable added = new DataTable();
        added.put("{route=r04001}", 7L);
        table.setMinValue(added);
        assertEquals(5_001, table.size());
        assertEquals(7L, table.get("{route=r04001}"));
        assertEquals(2_001L, table.get("{route=r04002}"));
    }
}
