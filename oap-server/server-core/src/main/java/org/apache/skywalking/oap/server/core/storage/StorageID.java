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

import com.google.common.base.Joiner;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.oap.server.core.Const;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * StorageID represents an identification for the metric or the record.
 * Typically, an ID is composited by two parts
 * 1. Time bucket based on downsampling.
 * 2. The encoded entity ID, such as Service ID.
 *
 * In the SQL database and ElasticSearch, the string ID is preferred.
 * In the BanyanDB, time series and entity ID(series ID) would be treated separately.
 *
 * @since 9.4.0 StorageID replaced the `string id()` method in the StorageData. An object-oriented ID provides a more
 * friendly interface for various database implementation.
 */
public class StorageID {
    private static final byte STRING = 1;
    private static final byte LONG = 2;
    private static final byte INT = 3;

    /*
     * Most metrics IDs are two fragments, the time bucket and the entity ID, and OAP holds one ID per metrics row. So
     * the first two fragments live in these fields rather than in a list of Fragment objects with a boxed Long: an
     * ID is one object (56 bytes) instead of six (about 140). Any further fragments go to the overflow list.
     */
    private String name0;
    private String string0;
    private long number0;
    private byte kind0;
    private String name1;
    private String string1;
    private long number1;
    private byte kind1;
    private List<Fragment> overflow;
    /**
     * Once the storage ID was {@link #build()} or {@link #read()},
     * this object would switch to the sealed status, no more append is allowed.
     */
    private boolean sealed = false;
    /**
     * The string ID would only be built once.
     */
    private String builtID;

    public StorageID append(String value) {
        if (sealed) {
            throw new IllegalStateException("The storage ID is sealed. Can't append a new fragment");
        }
        return add(null, STRING, value, 0);
    }

    public StorageID append(long value) {
        if (sealed) {
            throw new IllegalStateException("The storage ID is sealed. Can't append a new fragment, name=");
        }
        return add(null, LONG, null, value);
    }

    public StorageID append(String name, String value) {
        checkAppendable(name);
        return add(name, STRING, value, 0);
    }

    public StorageID append(String name, long value) {
        checkAppendable(name);
        return add(name, LONG, null, value);
    }

    public StorageID append(String name, int value) {
        checkAppendable(name);
        return add(name, INT, null, value);
    }

    private void checkAppendable(String name) {
        if (StringUtil.isBlank(name)) {
            throw new IllegalArgumentException("The name of storage ID should not be null or empty.");
        }
        if (sealed) {
            throw new IllegalStateException("The storage ID is sealed. Can't append a new fragment, name=" + name);
        }
    }

    private StorageID add(String name, byte kind, String string, long number) {
        if (kind0 == 0) {
            name0 = name;
            kind0 = kind;
            string0 = string;
            number0 = number;
        } else if (kind1 == 0) {
            name1 = name;
            kind1 = kind;
            string1 = string;
            number1 = number;
        } else {
            if (overflow == null) {
                overflow = new ArrayList<>(1);
            }
            overflow.add(fragment(name, kind, string, number));
        }
        return this;
    }

    /**
     * @return the string ID concatenating the values of the fragments by the underline(_).
     */
    public String build() {
        sealed = true;
        if (builtID == null) {
            builtID = Joiner.on(Const.ID_CONNECTOR).join(fragments());
        }
        return builtID;
    }

    /**
     * @return a read-only list to avoid unexpected change for metric ID.
     */
    public List<Fragment> read() {
        sealed = true;
        return Collections.unmodifiableList(fragments());
    }

    private List<Fragment> fragments() {
        final List<Fragment> fragments = new ArrayList<>(2 + (overflow == null ? 0 : overflow.size()));
        if (kind0 != 0) {
            fragments.add(fragment(name0, kind0, string0, number0));
        }
        if (kind1 != 0) {
            fragments.add(fragment(name1, kind1, string1, number1));
        }
        if (overflow != null) {
            fragments.addAll(overflow);
        }
        return fragments;
    }

    private static Fragment fragment(String name, byte kind, String string, long number) {
        switch (kind) {
            case LONG:
                return new Fragment(name, Long.class, number);
            case INT:
                return new Fragment(name, Integer.class, (int) number);
            default:
                return new Fragment(name, String.class, string);
        }
    }

    /**
     * Equal when the fragments are equal in order, by name and value, as when the fragments were held in a list: a
     * long and an int of the same number differ, as a Long and an Integer do.
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof StorageID)) {
            return false;
        }
        final StorageID that = (StorageID) o;
        return kind0 == that.kind0 && number0 == that.number0
            && Objects.equals(name0, that.name0) && Objects.equals(string0, that.string0)
            && kind1 == that.kind1 && number1 == that.number1
            && Objects.equals(name1, that.name1) && Objects.equals(string1, that.string1)
            && Objects.equals(overflow, that.overflow);
    }

    @Override
    public int hashCode() {
        int result = Objects.hashCode(name0);
        result = 31 * result + Objects.hashCode(string0);
        result = 31 * result + Objects.hashCode(name1);
        result = 31 * result + Objects.hashCode(string1);
        result = 31 * result + Objects.hashCode(overflow);
        result = 31 * result + Long.hashCode(number0);
        result = 31 * result + Long.hashCode(number1);
        return 31 * result + kind0 * 4 + kind1;
    }

    @Override
    public String toString() {
        return build();
    }

    @RequiredArgsConstructor
    @Getter
    @EqualsAndHashCode(of = {
        "name",
        "value"
    }, doNotUseGetters = true)
    public static class Fragment {
        /**
         * The column name of the value, or the original column names of the mutate value.
         *
         * The names could be
         * 1. Always one column if this is from a certain persistent column.
         * 2. Be null if no relative column, such as the original value is not in the persistence.
         */
        private final String name;
        /**
         * Represent the class type of the {@link #value}.
         */
        private final Class<?> type;

        private final Object value;

        public Optional<String> getName() {
            return Optional.ofNullable(name);
        }

        @Override
        public String toString() {
            return value.toString();
        }
    }
}
