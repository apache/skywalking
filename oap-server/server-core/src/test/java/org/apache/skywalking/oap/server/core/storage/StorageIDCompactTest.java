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

package org.apache.skywalking.oap.server.core.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * StorageID holds its first two fragments in fields. It must still build the same string, read back the same
 * fragments and compare the same way as when it held a list of fragments (LegacyStorageID).
 */
public class StorageIDCompactTest {
    private static final String[] NAMES = {"time_bucket", "entity_id", "service_id", "dest_id"};
    private static final String[] STRINGS = {"c3ZjLW5zLWMx.1", "c3ZjLW5zLWMx.1-YWJj.0", "5", ""};

    /**
     * One append, applied to both classes.
     */
    private static final class Step {
        private final Consumer<StorageID> now;
        private final Consumer<LegacyStorageID> old;

        private Step(Consumer<StorageID> now, Consumer<LegacyStorageID> old) {
            this.now = now;
            this.old = old;
        }

        void apply(StorageID id) {
            now.accept(id);
        }

        void apply(LegacyStorageID id) {
            old.accept(id);
        }
    }

    @Test
    public void buildsReadsAndComparesLikeTheListOfFragments() {
        final Random random = new Random(20261210L);
        final List<List<Step>> sequences = new ArrayList<>();
        for (int i = 0; i < 3_000; i++) {
            sequences.add(randomSteps(random));
        }
        // Equal pairs are rare at random; add copies so equality is exercised in both directions.
        for (int i = 0; i < 500; i++) {
            sequences.add(sequences.get(random.nextInt(sequences.size())));
        }
        final List<StorageID> ids = new ArrayList<>();
        final List<LegacyStorageID> legacy = new ArrayList<>();
        for (List<Step> steps : sequences) {
            final StorageID id = new StorageID();
            final LegacyStorageID old = new LegacyStorageID();
            steps.forEach(step -> {
                step.apply(id);
                step.apply(old);
            });
            ids.add(id);
            legacy.add(old);
        }

        for (int i = 0; i < ids.size(); i++) {
            assertEquals(legacy.get(i).read(), ids.get(i).read());
            for (int f = 0; f < ids.get(i).read().size(); f++) {
                assertEquals(legacy.get(i).read().get(f).getType(), ids.get(i).read().get(f).getType());
            }
            if (!legacy.get(i).read().isEmpty()) {
                assertEquals(legacy.get(i).build(), ids.get(i).build());
            }
        }
        int equalPairs = 0;
        for (int i = 0; i < ids.size(); i++) {
            for (int j = 0; j < ids.size(); j += 7) {
                final boolean expected = legacy.get(i).equals(legacy.get(j));
                assertEquals(expected, ids.get(i).equals(ids.get(j)), "pair " + i + ", " + j);
                if (expected && i != j) {
                    equalPairs++;
                }
                if (expected) {
                    assertEquals(ids.get(i).hashCode(), ids.get(j).hashCode());
                }
            }
        }
        assertEquals(true, equalPairs > 100, "too few distinct equal pairs to check equality: " + equalPairs);
    }

    @Test
    public void aLongAndAnIntOfTheSameNumberAreDifferentIds() {
        assertEquals(false, new StorageID().append("a", 5L).equals(new StorageID().append("a", 5)));
        assertEquals(false, new StorageID().append("a", "5").equals(new StorageID().append("a", 5L)));
    }

    @Test
    public void anIdIsSealedOnceBuiltOrRead() {
        final StorageID built = new StorageID().append("time_bucket", 202612100700L);
        built.build();
        assertThrows(IllegalStateException.class, () -> built.append("entity_id", "x"));
        assertThrows(IllegalStateException.class, () -> built.append("x"));

        final StorageID read = new StorageID().append("time_bucket", 202612100700L).append("entity_id", "x");
        read.read();
        assertThrows(IllegalStateException.class, () -> read.append(3L));
        assertThrows(UnsupportedOperationException.class, () -> read.read().clear());
        assertThrows(IllegalArgumentException.class, () -> new StorageID().append(" ", "x"));
    }

    @Test
    public void buildingOrReadingAnIdDoesNotChangeItsEquality() {
        final StorageID fresh = new StorageID().append("time_bucket", 202612100700L).append("entity_id", "x");
        final StorageID built = new StorageID().append("time_bucket", 202612100700L).append("entity_id", "x");
        final StorageID read = new StorageID().append("time_bucket", 202612100700L).append("entity_id", "x");
        final int hash = fresh.hashCode();
        built.build();
        read.read();
        assertEquals(fresh, built);
        assertEquals(fresh, read);
        assertEquals(hash, built.hashCode());
        assertEquals(hash, read.hashCode());
    }

    @Test
    public void aNullStringValueReadsAndFailsToBuildAsBefore() {
        final StorageID id = new StorageID().append("time_bucket", 202612100700L).append("entity_id", (String) null);
        final LegacyStorageID old = new LegacyStorageID().append("time_bucket", 202612100700L)
                                                         .append("entity_id", (String) null);
        assertEquals(old.read(), id.read());
        assertThrows(NullPointerException.class, old::build);
        assertThrows(NullPointerException.class, id::build);
        assertEquals(new StorageID().append("time_bucket", 202612100700L).append("entity_id", (String) null), id);
    }

    private static List<Step> randomSteps(Random random) {
        final List<Step> steps = new ArrayList<>();
        final int count = random.nextInt(5);
        for (int s = 0; s < count; s++) {
            final String name = NAMES[random.nextInt(NAMES.length)];
            final String string = STRINGS[random.nextInt(STRINGS.length)];
            final long number = random.nextInt(4) == 0 ? 5 : 202612100700L + random.nextInt(3);
            switch (random.nextInt(5)) {
                case 0:
                    steps.add(new Step(id -> id.append(name, string), id -> id.append(name, string)));
                    break;
                case 1:
                    steps.add(new Step(id -> id.append(name, number), id -> id.append(name, number)));
                    break;
                case 2:
                    steps.add(new Step(id -> id.append(name, (int) number), id -> id.append(name, (int) number)));
                    break;
                case 3:
                    steps.add(new Step(id -> id.append(string), id -> id.append(string)));
                    break;
                default:
                    steps.add(new Step(id -> id.append(number), id -> id.append(number)));
                    break;
            }
        }
        return steps;
    }

}
