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

package org.apache.skywalking.oap.server.core.analysis.data;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.PriorityQueue;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.topn.TopN;

/**
 * LimitedSizeBufferedData is a thread no safe implementation of {@link BufferedData}. It collects limited records of
 * each {@link TopN} which grouped by entityId and timeBucket.
 */
public class LimitedSizeBufferedData<STORAGE_DATA extends TopN> implements BufferedData<STORAGE_DATA> {
    private final HashMap<String, PriorityQueue<STORAGE_DATA>> data;
    private final int limitedSize;

    public LimitedSizeBufferedData(int limitedSize) {
        this.data = new HashMap<>();
        this.limitedSize = limitedSize;
    }

    @Override
    public void accept(final STORAGE_DATA data) {
        if (limitedSize <= 0) {
            return;
        }
        final String topGroupKey = data.getEntityId() + TimeBucket.getMinuteTimeBucket(data.getTimestamp());
        final PriorityQueue<STORAGE_DATA> records = this.data.computeIfAbsent(topGroupKey, key -> new PriorityQueue<>());
        if (records.size() < limitedSize) {
            records.offer(data);
        } else if (data.compareTo(records.peek()) > 0) {
            records.poll();
            records.offer(data);
        }
    }

    @Override
    public List<STORAGE_DATA> read() {
        try {
            List<STORAGE_DATA> collection = new ArrayList<>();
            data.values().forEach(collection::addAll);
            return collection;
        } finally {
            data.clear();
        }
    }
}
