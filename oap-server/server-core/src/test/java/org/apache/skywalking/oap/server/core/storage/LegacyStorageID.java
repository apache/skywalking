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
import lombok.EqualsAndHashCode;
import org.apache.skywalking.oap.server.core.Const;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * A copy of StorageID before its fragments moved into fields, kept to check the compact one against.
 *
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
@EqualsAndHashCode(of = {
    "fragments"
})
class LegacyStorageID {
    private final List<StorageID.Fragment> fragments;
    /**
     * Once the storage ID was {@link #build()} or {@link #read()},
     * this object would switch to the sealed status, no more append is allowed.
     */
    private boolean sealed = false;
    /**
     * The string ID would only be built once.
     */
    private String builtID;

    LegacyStorageID() {
        fragments = new ArrayList<>(2);
    }

    public LegacyStorageID append(String value) {
        if (sealed) {
            throw new IllegalStateException("The storage ID is sealed. Can't append a new fragment");
        }
        fragments.add(new StorageID.Fragment(null, String.class, value));
        return this;
    }

    public LegacyStorageID append(long value) {
        if (sealed) {
            throw new IllegalStateException("The storage ID is sealed. Can't append a new fragment, name=");
        }
        fragments.add(new StorageID.Fragment(null, Long.class, value));
        return this;
    }

    public LegacyStorageID append(String name, String value) {
        if (StringUtil.isBlank(name)) {
            throw new IllegalArgumentException("The name of storage ID should not be null or empty.");
        }
        if (sealed) {
            throw new IllegalStateException("The storage ID is sealed. Can't append a new fragment, name=" + name);
        }
        fragments.add(new StorageID.Fragment(name, String.class, value));
        return this;
    }

    public LegacyStorageID append(String name, long value) {
        if (StringUtil.isBlank(name)) {
            throw new IllegalArgumentException("The name of storage ID should not be null or empty.");
        }
        if (sealed) {
            throw new IllegalStateException("The storage ID is sealed. Can't append a new fragment, name=" + name);
        }
        fragments.add(new StorageID.Fragment(name, Long.class, value));
        return this;
    }

    public LegacyStorageID append(String name, int value) {
        if (StringUtil.isBlank(name)) {
            throw new IllegalArgumentException("The name of storage ID should not be null or empty.");
        }
        if (sealed) {
            throw new IllegalStateException("The storage ID is sealed. Can't append a new fragment, name=" + name);
        }
        fragments.add(new StorageID.Fragment(name, Integer.class, value));
        return this;
    }

    /**
     * @return the string ID concatenating the values of {@link #fragments} by the underline(_).
     */
    public String build() {
        sealed = true;
        if (builtID == null) {
            builtID = Joiner.on(Const.ID_CONNECTOR).join(fragments);
        }
        return builtID;
    }

    /**
     * @return a read-only list to avoid unexpected change for metric ID.
     */
    public List<StorageID.Fragment> read() {
        sealed = true;
        return Collections.unmodifiableList(fragments);
    }

    @Override
    public String toString() {
        return build();
    }
}
