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

package org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;

/**
 * Identity of a received series: the metric name and the labels as the receiver built them. The hash is kept, because
 * the samples of one push are looked up in the windows of many rules.
 */
public final class SeriesKey {
    private final String name;
    private final ImmutableMap<String, String> labels;
    private final int hash;

    public SeriesKey(final String name, final ImmutableMap<String, String> labels) {
        this.name = name;
        this.labels = labels;
        this.hash = 31 * labels.hashCode() + (name == null ? 0 : name.hashCode());
    }

    @Override
    public boolean equals(final Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof SeriesKey)) {
            return false;
        }
        final SeriesKey that = (SeriesKey) other;
        return hash == that.hash
            && (name == null ? that.name == null : name.equals(that.name))
            && labels.equals(that.labels);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    /**
     * @param label the name of a label
     * @return the key of all series that differ in this label only, or null if the series does not have it
     */
    public SeriesKey without(final String label) {
        if (!labels.containsKey(label)) {
            return null;
        }
        return new SeriesKey(name, ImmutableMap.copyOf(Maps.filterKeys(labels, key -> !label.equals(key))));
    }

    @Override
    public String toString() {
        return name + labels;
    }
}
