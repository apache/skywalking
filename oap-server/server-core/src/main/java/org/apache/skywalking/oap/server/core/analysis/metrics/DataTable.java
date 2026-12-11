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

import com.google.gson.JsonObject;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import org.apache.skywalking.oap.server.core.Const;
import org.apache.skywalking.oap.server.core.dsl.debug.ToJson;
import org.apache.skywalking.oap.server.core.storage.type.StorageDataComplexObject;
import org.apache.skywalking.oap.server.library.util.StringUtil;

import static org.apache.skywalking.oap.server.core.analysis.metrics.DataLabel.GENERAL_LABEL_NAME;

/**
 * DataTable maps string keys to long values. It enhanced the serialization capability.
 *
 * <p>Metrics rows hold millions of small tables, so the entries live in two parallel arrays sorted by key rather
 * than a HashMap, which costs a table, a node per entry and a boxed value.
 *
 * <p>Not thread-safe for writers. Alarm and export read a row's tables while the persistence worker may still merge
 * into them, so a change that moves entries publishes new {@link Entries} instead of shifting them in place: a reader
 * sees a consistent snapshot, possibly a stale one, never one key paired with another key's value.
 */
public class DataTable implements StorageDataComplexObject<DataTable>, ToJson {
    private static final Entries EMPTY = new Entries(new String[0], new long[0], 0);
    private static final int MAX_PRESIZED_CAPACITY = 8;

    private Entries entries;

    public DataTable() {
        entries = EMPTY;
    }

    /**
     * @param initialCapacity the entries to make room for up front, when it is small; a larger value (callers pass
     *                        30 for tables that usually hold a few buckets) is ignored and the table grows instead
     */
    public DataTable(int initialCapacity) {
        entries = initialCapacity > 0 && initialCapacity <= MAX_PRESIZED_CAPACITY
            ? new Entries(new String[initialCapacity], new long[initialCapacity], 0)
            : EMPTY;
    }

    public DataTable(String data) {
        this();
        toObject(data);
    }

    public Long get(String key) {
        final Entries e = entries;
        final int i = e.indexOf(key);
        return i >= 0 ? e.values[i] : null;
    }

    /**
     * A key the table doesn't hold yet costs a copy of the table, so load many keys with {@link #putAll} instead.
     */
    public void put(String key, Long value) {
        Objects.requireNonNull(key, "DataTable key");
        final long v = value;
        final Entries e = entries;
        final int i = e.indexOf(key);
        if (i >= 0) {
            e.values[i] = v;
        } else {
            insert(e, -i - 1, key, v);
        }
    }

    public void put(DataLabel labels, Long value) {
        put(labels.toString(), value);
    }

    /**
     * Put many entries at once, sorting them once; a key given twice keeps its last value. Use it instead of a loop
     * of {@link #put(String, Long)} for tables that can hold thousands of keys.
     *
     * @throws NullPointerException     if a key is null; the table is left unchanged
     * @throws IllegalArgumentException if the arrays differ in length; the table is left unchanged
     */
    public void putAll(String[] keys, long[] values) {
        if (keys.length != values.length) {
            throw new IllegalArgumentException("keys and values differ in length");
        }
        for (final String key : keys) {
            Objects.requireNonNull(key, "DataTable key");
        }
        replaceFrom(sorted(keys.clone(), values.clone(), keys.length));
    }

    /**
     * Accumulate the value with existing value in the same given key.
     */
    public void valueAccumulation(String key, Long value) {
        this.valueAccumulation(key, value, 0);
    }

    /**
     * Accumulate the value with existing value in the same given key, and limit the data size.
     */
    public void valueAccumulation(String key, Long value, int maxDataSize) {
        Objects.requireNonNull(key, "DataTable key");
        final long v = value;
        final Entries e = entries;
        final int i = e.indexOf(key);
        if (i >= 0) {
            e.values[i] += v;
        } else if (maxDataSize <= 0 || e.size < maxDataSize) {
            insert(e, -i - 1, key, v);
        }
    }

    /**
     * @return the sum of all values.
     */
    public long sumOfValues() {
        final Entries e = entries;
        long sum = 0;
        for (int i = 0; i < e.size; i++) {
            sum += e.values[i];
        }
        return sum;
    }

    public boolean keysEqual(DataTable that) {
        final Entries e = entries;
        final Entries other = that.entries;
        return Arrays.equals(e.keys, 0, e.size, other.keys, 0, other.size);
    }

    public List<String> sortedKeys(Comparator<String> keyComparator) {
        final Entries e = entries;
        final List<String> sorted = new ArrayList<>(Arrays.asList(e.keys).subList(0, e.size));
        sorted.sort(keyComparator);
        return sorted;
    }

    public List<Long> sortedValues(Comparator<String> keyComparator) {
        final Entries e = entries;
        final Integer[] order = new Integer[e.size];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> keyComparator.compare(e.keys[a], e.keys[b]));
        final List<Long> sortedValues = new ArrayList<>(order.length);
        for (final Integer i : order) {
            sortedValues.add(e.values[i]);
        }
        return sortedValues;
    }

    /**
     * @return a read-only snapshot of the keys in key order, as the table held them when this was called
     */
    public Set<String> keys() {
        return new KeyView(entries);
    }

    public boolean hasData() {
        return entries.size > 0;
    }

    public boolean hasKey(String key) {
        return entries.indexOf(key) >= 0;
    }

    public int size() {
        return entries.size;
    }

    @Override
    public String toStorageData() {
        final Entries e = entries;
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < e.size; i++) {
            if (i > 0) {
                builder.append(Const.ARRAY_SPLIT);
            }
            builder.append(e.keys[i]).append(Const.KEY_VALUE_SPLIT).append(e.values[i]);
        }
        return builder.toString();
    }

    /**
     * Read entries in any order, as older versions wrote them in HashMap order; a key given twice keeps its last
     * value.
     */
    @Override
    public void toObject(String data) {
        if (data.isEmpty()) {
            return;
        }
        String[] keyValues = data.split(Const.ARRAY_PARSER_SPLIT);
        final String[] keys = new String[keyValues.length];
        final long[] values = new long[keyValues.length];
        int n = 0;
        for (String keyValue : keyValues) {
            int i = keyValue.lastIndexOf(Const.KEY_VALUE_SPLIT);
            if (i > 0) {
                String key = DataTableKeys.canonical(keyValue.substring(0, i));
                String value = keyValue.substring(i + 1);
                if (StringUtil.isNotEmpty(key) && StringUtil.isNotEmpty(value)) {
                    keys[n] = key;
                    values[n] = Long.parseLong(value);
                    n++;
                }
            }
        }
        replaceFrom(sorted(keys, values, n));
    }

    @Override
    public void copyFrom(final DataTable source) {
        this.append(source);
    }

    public DataTable append(DataTable dataTable) {
        return this.append(dataTable, 0);
    }

    public DataTable append(DataTable dataTable, int maxDataSize) {
        merge(dataTable.entries, maxDataSize, MergeOp.SUM);
        return this;
    }

    public DataTable setMaxValue(DataTable dataTable) {
        return setMaxValue(dataTable, 0);
    }

    /**
     * @param maxDataSize the most keys this table holds; a key beyond it is not added. 0 for no limit
     */
    public DataTable setMaxValue(DataTable dataTable, int maxDataSize) {
        merge(dataTable.entries, maxDataSize, MergeOp.MAX);
        return this;
    }

    public DataTable setMinValue(DataTable dataTable) {
        return setMinValue(dataTable, 0);
    }

    /**
     * @param maxDataSize the most keys this table holds; a key beyond it is not added. 0 for no limit
     */
    public DataTable setMinValue(DataTable dataTable, int maxDataSize) {
        merge(dataTable.entries, maxDataSize, MergeOp.MIN);
        return this;
    }

    public Map<String, Set<String>> buildLabelIndex() {
        final Entries e = entries;
        Map<String, Set<String>> labelIndex = new HashMap<>();
        for (int k = 0; k < e.size; k++) {
            final String key = e.keys[k];
            if (key.startsWith(Const.LEFT_BRACE)) {
                String labels = key.substring(1, key.length() - 1);
                if (StringUtil.isNotEmpty(labels)) {
                    String[] labelsArr = labels.split(Const.COMMA);
                    for (String label : labelsArr) {
                        labelIndex.computeIfAbsent(label, ignored -> new HashSet<>()).add(key);
                    }
                }
            } else {
                labelIndex.computeIfAbsent(GENERAL_LABEL_NAME + Const.EQUAL + key, ignored -> new HashSet<>()).add(key);
            }
        }
        return labelIndex;
    }

    @Override
    public String toJson() {
        final Entries e = entries;
        final JsonObject json = new JsonObject();
        for (int i = 0; i < e.size; i++) {
            json.addProperty(e.keys[i], e.values[i]);
        }
        return json.toString();
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DataTable)) {
            return false;
        }
        final Entries e = entries;
        final Entries other = ((DataTable) o).entries;
        return Arrays.equals(e.keys, 0, e.size, other.keys, 0, other.size)
            && Arrays.equals(e.values, 0, e.size, other.values, 0, other.size);
    }

    @Override
    public int hashCode() {
        final Entries e = entries;
        int result = 1;
        for (int i = 0; i < e.size; i++) {
            result = 31 * result + e.keys[i].hashCode();
            result = 31 * result + Long.hashCode(e.values[i]);
        }
        return result;
    }

    @Override
    public String toString() {
        final Entries e = entries;
        final StringBuilder builder = new StringBuilder("DataTable(data={");
        for (int i = 0; i < e.size; i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append(e.keys[i]).append('=').append(e.values[i]);
        }
        return builder.append("})").toString();
    }

    /**
     * @param owned sorted entries whose arrays no other table holds
     */
    private void replaceFrom(Entries owned) {
        if (entries.size == 0) {
            entries = owned;
        } else {
            merge(owned, 0, MergeOp.REPLACE);
        }
    }

    private void insert(Entries e, int index, String key, long value) {
        final int size = e.size;
        if (index == size && size < e.keys.length) {
            // Past the published size, so no reader of e looks at these slots.
            e.keys[size] = key;
            e.values[size] = value;
            entries = new Entries(e.keys, e.values, size + 1);
            return;
        }
        final int capacity = size < e.keys.length ? e.keys.length : grownCapacity(e.keys.length, size + 1);
        final String[] keys = new String[capacity];
        final long[] values = new long[capacity];
        System.arraycopy(e.keys, 0, keys, 0, index);
        System.arraycopy(e.values, 0, values, 0, index);
        keys[index] = key;
        values[index] = value;
        System.arraycopy(e.keys, index, keys, index + 1, size - index);
        System.arraycopy(e.values, index, values, index + 1, size - index);
        entries = new Entries(keys, values, size + 1);
    }

    /**
     * Merge sorted entries into this table. A key both hold gets {@code op} of the two values; a key only
     * {@code in} holds is added, in key order, while this table has fewer than {@code maxDataSize} keys.
     */
    private void merge(Entries in, int maxDataSize, MergeOp op) {
        final Entries e = entries;
        int added = 0;
        // A binary search per incoming key, from where the previous one landed: L1 merges a one-entry table per span
        // or log line into a row's table, which must not cost a walk of the whole row.
        int from = 0;
        for (int j = 0; j < in.size; j++) {
            final int i = Arrays.binarySearch(e.keys, from, e.size, in.keys[j]);
            if (i >= 0) {
                e.values[i] = op.apply(e.values[i], in.values[j]);
                from = i + 1;
            } else {
                from = -i - 1;
                if (maxDataSize <= 0 || e.size + added < maxDataSize) {
                    added++;
                }
            }
        }
        if (added == 0) {
            return;
        }
        final int size = e.size + added;
        final String[] keys = new String[size];
        final long[] values = new long[size];
        int toAdd = added;
        int k = 0;
        int i = 0;
        int j = 0;
        while (i < e.size || j < in.size) {
            final int c = i >= e.size ? 1 : j >= in.size ? -1 : e.keys[i].compareTo(in.keys[j]);
            if (c <= 0) {
                keys[k] = e.keys[i];
                values[k++] = e.values[i++];
                if (c == 0) {
                    j++;
                }
            } else {
                if (toAdd > 0) {
                    keys[k] = in.keys[j];
                    values[k++] = in.values[j];
                    toAdd--;
                }
                j++;
            }
        }
        entries = new Entries(keys, values, size);
    }

    /**
     * @return the first {@code n} entries sorted by key, keeping the last value of a key given twice
     */
    private static Entries sorted(String[] keys, long[] values, int n) {
        if (n == 0) {
            return EMPTY;
        }
        boolean ascending = true;
        for (int i = 1; i < n && ascending; i++) {
            ascending = keys[i - 1].compareTo(keys[i]) < 0;
        }
        if (ascending) {
            return new Entries(keys, values, n);
        }
        final Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        // Stable, so the last of equal keys stays last.
        Arrays.sort(order, (a, b) -> keys[a].compareTo(keys[b]));
        final String[] sortedKeys = new String[n];
        final long[] sortedValues = new long[n];
        int m = 0;
        for (final Integer i : order) {
            if (m > 0 && sortedKeys[m - 1].equals(keys[i])) {
                sortedValues[m - 1] = values[i];
            } else {
                sortedKeys[m] = keys[i];
                sortedValues[m++] = values[i];
            }
        }
        return new Entries(sortedKeys, sortedValues, m);
    }

    private static int grownCapacity(int capacity, int needed) {
        // Grow by half: most tables stop at a few entries, so doubling would mostly hold empty slots.
        return Math.max(Math.max(needed, capacity + (capacity >> 1)), 2);
    }

    private enum MergeOp {
        SUM {
            @Override
            long apply(long current, long incoming) {
                return current + incoming;
            }
        },
        MAX {
            @Override
            long apply(long current, long incoming) {
                return Math.max(current, incoming);
            }
        },
        MIN {
            @Override
            long apply(long current, long incoming) {
                return Math.min(current, incoming);
            }
        },
        REPLACE {
            @Override
            long apply(long current, long incoming) {
                return incoming;
            }
        };

        abstract long apply(long current, long incoming);
    }

    /**
     * The first {@code size} slots of the two arrays, sorted by key. The fields are final, so a reader on another
     * thread that sees an Entries sees its slots as they were written before it was made. Values change in place;
     * keys never move within published slots.
     */
    private static final class Entries {
        private final String[] keys;
        private final long[] values;
        private final int size;

        private Entries(String[] keys, long[] values, int size) {
            this.keys = keys;
            this.values = values;
            this.size = size;
        }

        /**
         * @return the key's index, or {@code -(insertion point) - 1} when the table doesn't hold it
         */
        private int indexOf(String key) {
            return Arrays.binarySearch(keys, 0, size, key);
        }
    }

    private static final class KeyView extends AbstractSet<String> {
        private final Entries e;

        private KeyView(Entries e) {
            this.e = e;
        }

        @Override
        public Iterator<String> iterator() {
            return new Iterator<String>() {
                private int next;

                @Override
                public boolean hasNext() {
                    return next < e.size;
                }

                @Override
                public String next() {
                    if (next >= e.size) {
                        throw new NoSuchElementException();
                    }
                    return e.keys[next++];
                }
            };
        }

        @Override
        public int size() {
            return e.size;
        }

        @Override
        public boolean contains(Object o) {
            return o instanceof String && e.indexOf((String) o) >= 0;
        }
    }
}
