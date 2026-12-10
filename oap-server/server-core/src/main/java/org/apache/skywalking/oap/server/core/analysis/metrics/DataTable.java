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
 */
public class DataTable implements StorageDataComplexObject<DataTable>, ToJson {
    private static final String[] NO_KEYS = new String[0];
    private static final long[] NO_VALUES = new long[0];
    private static final int MAX_PRESIZED_CAPACITY = 8;

    private String[] keys;
    private long[] values;
    private int size;

    public DataTable() {
        keys = NO_KEYS;
        values = NO_VALUES;
    }

    /**
     * @param initialCapacity the entries to make room for up front, when it is small; a larger value (callers pass
     *                        30 for tables that usually hold a few buckets) is ignored and the table grows instead
     */
    public DataTable(int initialCapacity) {
        this();
        if (initialCapacity > 0 && initialCapacity <= MAX_PRESIZED_CAPACITY) {
            keys = new String[initialCapacity];
            values = new long[initialCapacity];
        }
    }

    public DataTable(String data) {
        this();
        toObject(data);
    }

    public Long get(String key) {
        final int i = indexOf(key);
        return i >= 0 ? values[i] : null;
    }

    public void put(String key, Long value) {
        final int i = indexOf(key);
        if (i >= 0) {
            values[i] = value;
        } else {
            insertAt(-i - 1, key, value);
        }
    }

    public void put(DataLabel labels, Long value) {
        put(labels.toString(), value);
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
        final int i = indexOf(key);
        if (i >= 0) {
            values[i] += value;
        } else if (maxDataSize <= 0 || size < maxDataSize) {
            insertAt(-i - 1, key, value);
        }
    }

    /**
     * @return the sum of all values.
     */
    public long sumOfValues() {
        long sum = 0;
        for (int i = 0; i < size; i++) {
            sum += values[i];
        }
        return sum;
    }

    public boolean keysEqual(DataTable that) {
        if (this.size != that.size) {
            return false;
        }
        for (int i = 0; i < size; i++) {
            if (!keys[i].equals(that.keys[i])) {
                return false;
            }
        }
        return true;
    }

    public List<String> sortedKeys(Comparator<String> keyComparator) {
        final List<String> sorted = new ArrayList<>(Arrays.asList(keys).subList(0, size));
        sorted.sort(keyComparator);
        return sorted;
    }

    public List<Long> sortedValues(Comparator<String> keyComparator) {
        final List<String> sorted = sortedKeys(keyComparator);
        final List<Long> sortedValues = new ArrayList<>(sorted.size());
        sorted.forEach(key -> sortedValues.add(get(key)));
        return sortedValues;
    }

    /**
     * @return a read-only view of the keys, in key order
     */
    public Set<String> keys() {
        return new KeyView();
    }

    public boolean hasData() {
        return size > 0;
    }

    public boolean hasKey(String key) {
        return indexOf(key) >= 0;
    }

    public int size() {
        return size;
    }

    @Override
    public String toStorageData() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < size; i++) {
            if (i > 0) {
                builder.append(Const.ARRAY_SPLIT);
            }
            builder.append(keys[i]).append(Const.KEY_VALUE_SPLIT).append(values[i]);
        }
        return builder.toString();
    }

    @Override
    public void toObject(String data) {
        if (data.isEmpty()) {
            return;
        }
        String[] keyValues = data.split(Const.ARRAY_PARSER_SPLIT);
        ensureCapacity(size + keyValues.length);
        for (String keyValue : keyValues) {
            int i = keyValue.lastIndexOf(Const.KEY_VALUE_SPLIT);
            if (i > 0) {
                String key = DataTableKeys.canonical(keyValue.substring(0, i));
                String value = keyValue.substring(i + 1);
                if (StringUtil.isNotEmpty(key) && StringUtil.isNotEmpty(value)) {
                    put(key, Long.parseLong(value));
                }
            }
        }
    }

    @Override
    public void copyFrom(final DataTable source) {
        this.append(source);
    }

    public DataTable append(DataTable dataTable) {
        return this.append(dataTable, 0);
    }

    public DataTable append(DataTable dataTable, int maxDataSize) {
        for (int j = 0; j < dataTable.size; j++) {
            valueAccumulation(dataTable.keys[j], dataTable.values[j], maxDataSize);
        }
        return this;
    }

    public DataTable setMaxValue(DataTable dataTable) {
        return setMaxValue(dataTable, 0);
    }

    /**
     * @param maxDataSize the most keys this table holds; a key beyond it is not added. 0 for no limit
     */
    public DataTable setMaxValue(DataTable dataTable, int maxDataSize) {
        for (int j = 0; j < dataTable.size; j++) {
            final long value = dataTable.values[j];
            final int i = indexOf(dataTable.keys[j]);
            if (i >= 0) {
                if (values[i] < value) {
                    values[i] = value;
                }
            } else if (maxDataSize <= 0 || size < maxDataSize) {
                insertAt(-i - 1, dataTable.keys[j], value);
            }
        }
        return this;
    }

    public DataTable setMinValue(DataTable dataTable) {
        return setMinValue(dataTable, 0);
    }

    /**
     * @param maxDataSize the most keys this table holds; a key beyond it is not added. 0 for no limit
     */
    public DataTable setMinValue(DataTable dataTable, int maxDataSize) {
        for (int j = 0; j < dataTable.size; j++) {
            final long value = dataTable.values[j];
            final int i = indexOf(dataTable.keys[j]);
            if (i >= 0) {
                if (values[i] > value) {
                    values[i] = value;
                }
            } else if (maxDataSize <= 0 || size < maxDataSize) {
                insertAt(-i - 1, dataTable.keys[j], value);
            }
        }
        return this;
    }

    public Map<String, Set<String>> buildLabelIndex() {
        Map<String, Set<String>> labelIndex = new HashMap<>();
        for (int k = 0; k < size; k++) {
            final String key = keys[k];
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
        final JsonObject json = new JsonObject();
        for (int i = 0; i < size; i++) {
            json.addProperty(keys[i], values[i]);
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
        final DataTable that = (DataTable) o;
        return keysEqual(that) && Arrays.equals(values, 0, size, that.values, 0, that.size);
    }

    @Override
    public int hashCode() {
        int result = 1;
        for (int i = 0; i < size; i++) {
            result = 31 * result + keys[i].hashCode();
            result = 31 * result + Long.hashCode(values[i]);
        }
        return result;
    }

    @Override
    public String toString() {
        final StringBuilder builder = new StringBuilder("DataTable(data={");
        for (int i = 0; i < size; i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append(keys[i]).append('=').append(values[i]);
        }
        return builder.append("})").toString();
    }

    /**
     * @return the key's index, or {@code -(insertion point) - 1} when the table doesn't hold it
     */
    private int indexOf(String key) {
        return Arrays.binarySearch(keys, 0, size, key);
    }

    private void insertAt(int index, String key, long value) {
        ensureCapacity(size + 1);
        if (index < size) {
            System.arraycopy(keys, index, keys, index + 1, size - index);
            System.arraycopy(values, index, values, index + 1, size - index);
        }
        keys[index] = key;
        values[index] = value;
        size++;
    }

    private void ensureCapacity(int capacity) {
        if (capacity <= keys.length) {
            return;
        }
        // Grow by half: most tables stop at a few entries, so doubling would mostly hold empty slots.
        final int grown = Math.max(Math.max(capacity, keys.length + (keys.length >> 1)), 2);
        keys = Arrays.copyOf(keys, grown);
        values = Arrays.copyOf(values, grown);
    }

    private final class KeyView extends AbstractSet<String> {
        @Override
        public Iterator<String> iterator() {
            return new Iterator<String>() {
                private int next;

                @Override
                public boolean hasNext() {
                    return next < size;
                }

                @Override
                public String next() {
                    if (next >= size) {
                        throw new NoSuchElementException();
                    }
                    return keys[next++];
                }
            };
        }

        @Override
        public int size() {
            return size;
        }

        @Override
        public boolean contains(Object o) {
            return o instanceof String && hasKey((String) o);
        }
    }
}
